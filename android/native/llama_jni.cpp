// 氢Claw 端侧推理 JNI 封装 (llama.cpp, 静态链接进 libhclaw_llama.so)
// 对应 Kotlin: com.hydrogenclaw.app.NativeEngine
//
// 设计说明:
//  - 只依赖 llama.cpp 核心 C API (llama.h), 不依赖 common/ 目录
//  - 采样自己做 (而不是 llama_sampler_sample): 直接取 logits -> 用 GBNF grammar
//    sampler 过滤非法 token -> 贪心/温度采样. 这样每一步都透明可控, 也能统计
//    "grammar 屏蔽了多少 token", 用来验证约束解码真的生效.
#include <jni.h>
#include <android/log.h>
#include <sys/stat.h>

#include "llama.h"
#include "ggml-backend.h"
#ifdef HCLAW_HAS_OPENCL
#include <CL/cl.h>
#endif

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <random>
#include <string>
#include <vector>

#include <signal.h>
#include <fcntl.h>
#include <unistd.h>

#define LOG_TAG "HclawLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifndef HCLAW_ABI
#define HCLAW_ABI "unknown"
#endif

/* ==================== 错误 / 工具 ==================== */

static thread_local std::string g_last_error;

/* v0.18.0 原生崩溃兜底：Vulkan 驱动在部分机型（尤其 8 Gen 2 for Galaxy 等超频版）
 * 会在推理中途把进程打崩（SIGSEGV/SIGABRT），Kotlin 的 try/catch 抓不到 native 崩溃。
 * 这里装一个最小 signal handler，把信号写到应用私有 cache 目录的崩溃日志里，
 * 下次启动 App 读出来告诉用户"是 GPU 驱动崩的，不是模型文件坏"，然后建议回退 CPU。
 * 只用 async-signal-safe 的 open/write，写完转回默认 handler 让系统照常生成 tombstone。 */
static volatile sig_atomic_t g_crash_sig = 0;
static char g_crash_log_path[256] = { 0 };

static void crash_handler(int sig) {
    g_crash_sig = sig;
    if (g_crash_log_path[0]) {
        char buf[192];
        int n = snprintf(buf, sizeof(buf),
                         "native-crash signal=%d pid=%d\n", sig, (int)getpid());
        int fd = open(g_crash_log_path, O_WRONLY | O_CREAT | O_APPEND, 0600);
        if (fd >= 0) { (void)write(fd, buf, (size_t)n); close(fd); }
    }
    __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "native crash signal=%d", sig);
    signal(sig, SIG_DFL);
    raise(sig);
}

static void install_crash_handler(JNIEnv* env, jobject thiz) {
    // 从 Kotlin 拿 app 私有 cache 目录（例如 /data/user/0/<pkg>/cache），只写这个文件
    jclass cls = env->GetObjectClass(thiz);
    if (cls) {
        jmethodID mid = env->GetMethodID(cls, "crashLogPath", "()Ljava/lang/String;");
        if (mid) {
            jstring js = (jstring)env->CallObjectMethod(thiz, mid);
            if (js) {
                const char* p = env->GetStringUTFChars(js, nullptr);
                if (p) {
                    snprintf(g_crash_log_path, sizeof(g_crash_log_path), "%s", p);
                    env->ReleaseStringUTFChars(js, p);
                }
            }
        }
        env->DeleteLocalRef(cls);
    }
    if (!g_crash_log_path[0]) {
        snprintf(g_crash_log_path, sizeof(g_crash_log_path), "/data/data/com.hydrogenclaw.app/cache/native-crash.log");
    }
    signal(SIGSEGV, crash_handler);
    signal(SIGABRT, crash_handler);
    signal(SIGBUS, crash_handler);
}

static void set_error(const char* fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    g_last_error = buf;
    LOGE("%s", buf);
}

static std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* p = env->GetStringUTFChars(s, nullptr);
    std::string out = p ? p : "";
    if (p) env->ReleaseStringUTFChars(s, p);
    return out;
}

// UTF-8 -> Java String, 正确支持 4 字节字符 (emoji 等)
static jstring new_jstring(JNIEnv* env, const std::string& s) {
    std::vector<jchar> u16;
    u16.reserve(s.size());
    const unsigned char* p = (const unsigned char*)s.data();
    const unsigned char* end = p + s.size();
    while (p < end) {
        unsigned int cp = 0;
        int extra = 0;
        if (*p < 0x80) { cp = *p; extra = 0; }
        else if ((*p & 0xE0) == 0xC0) { cp = *p & 0x1F; extra = 1; }
        else if ((*p & 0xF0) == 0xE0) { cp = *p & 0x0F; extra = 2; }
        else if ((*p & 0xF8) == 0xF0) { cp = *p & 0x07; extra = 3; }
        else { p++; u16.push_back(0xFFFD); continue; }
        p++;
        bool ok = true;
        for (int i = 0; i < extra; i++) {
            if (p >= end || (*p & 0xC0) != 0x80) { ok = false; break; }
            cp = (cp << 6) | (*p & 0x3F);
            p++;
        }
        if (!ok) { u16.push_back(0xFFFD); continue; }
        if (cp <= 0xFFFF) {
            u16.push_back((jchar)cp);
        } else {
            cp -= 0x10000;
            u16.push_back((jchar)(0xD800 + (cp >> 10)));
            u16.push_back((jchar)(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(u16.data(), (jsize)u16.size());
}

/* ==================== 推理引擎 ==================== */

struct Engine {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    int n_ctx = 2048;
    int n_batch = 512;
    int n_gpu_layers = 0;
    std::string backend;            // "CPU" / "Vulkan GPU"
    std::string tmpl;               // 模型自带 chat template
    bool reasoning = false;         // v0.18.0: 推理型模型（DeepSeek-R1 / QwQ 等），输出含思考段
    std::mutex mu;                  // 串行化 generate
    std::atomic<bool> abort{false};
    // 最近一次生成的计时统计 (v0.5.0: 右下角状态指示)
    double last_tok_s = 0.0;
    double last_prefill_ms = 0.0;
    double last_decode_ms = 0.0;
    int last_prompt_tokens = 0;
    int last_gen_tokens = 0;
};

static bool abort_callback(void* data) {
    auto* e = (Engine*)data;
    return e ? e->abort.load() : false;
}

static std::once_flag g_backend_once;

/**
 * 采样下一个 token:
 *   1. 取最后一步的 logits (n_vocab 个)
 *   2. 若 grammar 存在, 用它把所有不符合语法的 token logit 置为 -inf
 *   3. temperature<=0 贪心取最大; >0 按 softmax(logit/T) 抽样
 *   4. 把选中的 token 告诉 grammar (推进语法状态机)
 * 返回 -1 表示无可用 token (grammar 拒绝全部, 或 logits 取不到).
 */
static llama_token sample_next(Engine* e, llama_sampler* grammar, float temperature,
                               int* allowed_out, int* total_out,
                               const std::vector<llama_token>* recent = nullptr) {
    const int n_vocab = llama_vocab_n_tokens(e->vocab);
    const float* logits = llama_get_logits_ith(e->ctx, -1);
    if (!logits) return -1;

    std::vector<llama_token_data> cur((size_t)n_vocab);
    for (int i = 0; i < n_vocab; i++) {
        cur[(size_t)i] = llama_token_data{ (llama_token)i, logits[i], 0.0f };
    }
    // 对话自由生成 (temperature>0) 时对最近出现过的 token 施加重复惩罚, 防止小模型车轱辘话
    if (temperature > 0.0f && recent) {
        for (llama_token t : *recent) {
            if (t >= 0 && t < n_vocab) {
                float& l = cur[(size_t)t].logit;
                if (l > 0.0f) l /= 1.15f; else l *= 1.15f;
            }
        }
    }
    llama_token_data_array arr = { cur.data(), cur.size(), -1, false };

    if (grammar) {
        llama_sampler_apply(grammar, &arr);
    }

    int allowed = 0;
    llama_token best_id = -1;
    float best_logit = -INFINITY;
    for (size_t i = 0; i < arr.size; i++) {
        const float l = arr.data[i].logit;
        if (l > -INFINITY) {
            allowed++;
            if (l > best_logit) { best_logit = l; best_id = arr.data[i].id; }
        }
    }
    if (allowed_out) *allowed_out = allowed;
    if (total_out) *total_out = n_vocab;
    if (allowed == 0 || best_id < 0) {
        return -1; // grammar 无法继续 (不应发生, 除非 grammar 与词表不匹配)
    }

    llama_token selected = best_id;
    if (temperature > 0.0f) {
        // 温度 softmax -> top-k(40) -> top-p(0.9) 核采样: 砍掉长尾胡话, 只保留主要概率质量
        std::vector<int> order;
        order.reserve((size_t)allowed);
        for (size_t i = 0; i < arr.size; i++) {
            if (arr.data[i].logit > -INFINITY) order.push_back((int)i);
        }
        const size_t topk = std::min<size_t>(order.size(), 40);
        std::partial_sort(order.begin(), order.begin() + (ptrdiff_t)topk, order.end(),
            [&](int a, int b) { return arr.data[a].logit > arr.data[b].logit; });
        order.resize(topk);
        std::vector<double> w(order.size());
        double sum = 0.0;
        for (size_t j = 0; j < order.size(); j++) {
            w[j] = std::exp((double)(arr.data[order[j]].logit - best_logit) / (double)temperature);
            sum += w[j];
        }
        if (sum > 0.0) {
            size_t keep = order.size();
            double acc_p = 0.0;
            for (size_t j = 0; j < order.size(); j++) {
                acc_p += w[j] / sum;
                if (acc_p >= 0.9) { keep = j + 1; break; }
            }
            double mass = 0.0;
            for (size_t j = 0; j < keep; j++) mass += w[j];
            if (mass > 0.0) {
                static thread_local std::mt19937 rng{ std::random_device{}() };
                std::uniform_real_distribution<double> dist(0.0, mass);
                double r = dist(rng);
                double acc = 0.0;
                for (size_t j = 0; j < keep; j++) {
                    acc += w[j];
                    if (acc >= r) { selected = arr.data[order[j]].id; break; }
                }
            }
        }
    }

    if (grammar) {
        llama_sampler_accept(grammar, selected);
    }
    return selected;
}

extern "C" {

/** 手机 GPU (Adreno / Mali / Immortalis) 的 Vulkan 类型常为 INTEGRATED_GPU:
 *  llama.cpp 1.2+ 把这类设备标成 GGML_BACKEND_DEVICE_TYPE_IGPU, 而不是 GPU.
 *  v0.9.0 修复: 之前只认 GPU 类型, 真机上 Vulkan 设备全部被跳过 → 报「未检测到 Vulkan GPU 设备」. */
static bool is_gpu_dev(ggml_backend_dev_t dev) {
    enum ggml_backend_dev_type t = ggml_backend_dev_type(dev);
    return t == GGML_BACKEND_DEVICE_TYPE_GPU || t == GGML_BACKEND_DEVICE_TYPE_IGPU;
}

/** v0.18.6: 同时识别 Vulkan 与 OpenCL 设备; prefer 可强制指定其中一种后端. */
static ggml_backend_dev_t find_gpu_dev(const char* prefer, bool* is_vulkan, bool* is_opencl) {
    ggml_backend_dev_t fallback = nullptr;
    ggml_backend_dev_t vk = nullptr;
    ggml_backend_dev_t ocl = nullptr;
    for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (!is_gpu_dev(dev)) continue;
        const char* name = ggml_backend_dev_name(dev);
        const char* desc = ggml_backend_dev_description(dev);
        ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(dev);
        const char* regname = reg ? ggml_backend_reg_name(reg) : "";
        LOGI("gpu device: name=%s desc=%s reg=%s", name ? name : "?", desc ? desc : "?", regname ? regname : "?");
        bool v = (name && strstr(name, "Vulkan")) || (desc && strstr(desc, "Vulkan")) ||
                 (regname && strstr(regname, "Vulkan"));
        bool o = (name && strstr(name, "OpenCL")) || (desc && strstr(desc, "OpenCL")) ||
                 (regname && strstr(regname, "OpenCL"));
        if (v && !vk) vk = dev;
        if (o && !ocl) ocl = dev;
        if (!fallback) fallback = dev;
    }
#ifdef HCLAW_HAS_OPENCL
    // 诊断厂商 OpenCL 栈（Mali / Adreno）：区分「无平台」与「有平台无设备」，
    // 避免把 ICD 加载失败误判成"没有可用 GPU 后端"。
    {
        cl_platform_id plats[8] = {};
        cl_uint nplat = 0;
        cl_int rc = clGetPlatformIDs(8, plats, &nplat);
        LOGI("opencl probe: clGetPlatformIDs=%d platforms=%u", (int)rc, nplat);
        for (cl_uint i = 0; i < nplat && i < 8; i++) {
            char pname[128] = {};
            cl_int prc = clGetPlatformInfo(plats[i], CL_PLATFORM_NAME, sizeof(pname), pname, nullptr);
            cl_device_id devs[8] = {};
            cl_uint ndev = 0;
            cl_int drc = clGetDeviceIDs(plats[i], CL_DEVICE_TYPE_ALL, 8, devs, &ndev);
            LOGI("opencl probe: platform[%u]=%s (info=%d) clGetDeviceIDs=%d devices=%u",
                 i, pname, (int)prc, (int)drc, ndev);
        }
    }
#endif
    if (is_vulkan) *is_vulkan = false;
    if (is_opencl) *is_opencl = false;
    if (prefer && strcmp(prefer, "vulkan") == 0) {
        if (is_vulkan) *is_vulkan = (vk != nullptr);
        return vk;
    }
    if (prefer && strcmp(prefer, "opencl") == 0) {
        if (is_opencl) *is_opencl = (ocl != nullptr);
        return ocl;
    }
    if (vk) {
        if (is_vulkan) *is_vulkan = true;
        return vk;
    }
    if (ocl) {
        if (is_opencl) *is_opencl = true;
        return ocl;
    }
    return fallback;
}

static jlong load_model_internal(const std::string& path, int n_ctx_in, int n_threads_in,
                                 int n_gpu_layers_in, const std::string& backend_pref,
                                 int n_batch_in, int n_ubatch_in) {
    g_last_error.clear();
    const int64_t t_load0 = llama_time_us();   // v0.18.0: 加载耗时（排查"等 20 秒才开始跑"）

    struct stat st {};
    if (stat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) {
        set_error("模型文件不存在或不可读: %s", path.c_str());
        return 0;
    }
    if (st.st_size < 1024 * 1024) {
        set_error("模型文件太小 (%lld 字节), 不是有效的 GGUF 文件", (long long)st.st_size);
        return 0;
    }

    std::call_once(g_backend_once, []() { llama_backend_init(); });

    ggml_backend_dev_t cpu_dev = nullptr;
    for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (ggml_backend_dev_type(dev) == GGML_BACKEND_DEVICE_TYPE_CPU) { cpu_dev = dev; break; }
    }

    bool want_gpu = (backend_pref == "gpu" || backend_pref == "auto" ||
                     backend_pref == "vulkan" || backend_pref == "opencl");
    const char* prefer = (backend_pref == "opencl") ? "opencl" :
                         ((backend_pref == "vulkan") ? "vulkan" : nullptr);
    bool gpu_is_vk = false;
    bool gpu_is_ocl = false;
    ggml_backend_dev_t gpu_dev = nullptr;
    if (want_gpu) {
        gpu_dev = find_gpu_dev(prefer, &gpu_is_vk, &gpu_is_ocl);
        if ((backend_pref == "gpu" || backend_pref == "vulkan" || backend_pref == "opencl") && !gpu_dev) {
            if (backend_pref == "opencl") {
                set_error("本机 OpenCL 驱动不受支持（ggml-opencl 仅适配高通 Adreno；联发科 Mali 在 clCreateContext 会崩溃）；请在设置里改用「通用 GPU · Vulkan」或「只用 CPU」方案");
            } else {
                set_error("没有可用的 Vulkan GPU 推理后端；请在设置里切回「通用/CPU」方案");
            }
            return 0;
        }
        if (!gpu_dev) want_gpu = false;   // auto 下无 GPU 自动回退 CPU
    }

    llama_model_params mp = llama_model_default_params();
    std::vector<llama_model_tensor_buft_override> moe_overrides;
    std::vector<ggml_backend_dev_t> devs;
    if (want_gpu && gpu_dev) {
        mp.n_gpu_layers = (n_gpu_layers_in < 0) ? -1 : n_gpu_layers_in;
        if (mp.n_gpu_layers == 0) mp.n_gpu_layers = -1;   // GPU 模式下 0 视为全部层
        // 只列 GPU 设备: 未卸载的层 (n_gpu_layers 不足时) llama.cpp 会自动放回 CPU;
        // 不能把 CPU 设备也放进 devices 列表, 否则会参与层切分 (见 llama-model.cpp)
        devs.push_back(gpu_dev);
        devs.push_back(nullptr);
        mp.devices = devs.data();
        // v0.22.0 CPU/GPU 异构 MoE: 把专家 FFN 权重固定在 CPU (CPU_REPACK),
        // 其余层/注意力/KV 留在 GPU。稠密模型没有 *exps 张量, 此覆盖自动无效。
        // SM-F731N (8 Gen 2) 实测 OLMoE-1B-7B Q4_K_M: 全 GPU 0.42 tok/s、
        // 纯 CPU 0.07 tok/s、异构 7~8 tok/s (ubatch<=128)。
        moe_overrides.push_back({ "\\.ffn_(up|down|gate|gate_up)_(ch|)exps",
                                  ggml_backend_cpu_buffer_type() });
        moe_overrides.push_back({ nullptr, nullptr });
        mp.tensor_buft_overrides = moe_overrides.data();
    } else {
        mp.n_gpu_layers = 0;
        if (cpu_dev) {
            devs.push_back(cpu_dev);
            devs.push_back(nullptr);
            mp.devices = devs.data();
        }
    }

    llama_model* model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) {
        set_error("加载模型失败: 文件损坏/量化格式不支持/内存不足 (文件 %lld MB)",
                  (long long)(st.st_size >> 20));
        return 0;
    }
    const int64_t t_model_loaded = llama_time_us();   // 只统计权重加载（不含上下文/KV 分配）

    // v0.22.0: 从 GGUF 元数据识别 MoE (<arch>.expert_count), 并压低 batch/ubatch。
    // 真机实测默认 ubatch=512 会让 ggml 调度器为专家张量分配过大计算缓冲,
    // OLMoE-1B-7B decode 从 8.2 tok/s 掉到 0.34 tok/s; ubatch<=128 才能吃到异构收益。
    bool is_moe = false;
    const int32_t n_meta = llama_model_meta_count(model);
    char mkey[128] = { 0 };
    for (int32_t i = 0; i < n_meta; ++i) {
        if (llama_model_meta_key_by_index(model, i, mkey, sizeof(mkey)) > 0 &&
            std::strstr(mkey, ".expert_count") != nullptr) {
            is_moe = true;
            break;
        }
    }
    int n_batch = n_batch_in > 0 ? n_batch_in : 512;
    int n_ubatch = n_ubatch_in > 0 ? n_ubatch_in : n_batch;
    if (is_moe) {
        if (n_batch > 128) n_batch = 128;
        if (n_ubatch > 128) n_ubatch = 128;
        LOGI("MoE model detected (expert_count metadata): cap n_batch/n_ubatch to 128");
    }
    if (n_ubatch > n_batch) n_ubatch = n_batch;
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t)(n_ctx_in > 0 ? n_ctx_in : 2048);
    cp.n_batch = (uint32_t)n_batch;
    cp.n_ubatch = (uint32_t)n_ubatch;
    cp.n_threads = n_threads_in > 0 ? n_threads_in : 4;
    cp.n_threads_batch = n_threads_in > 0 ? n_threads_in : 4;
    cp.no_perf = true;
    // v0.18.0: 移动 GPU（Adreno/Mali）上显式 AUTO 会让 llama.cpp 尝试 Flash Attention，
    // 部分驱动（尤其骁龙 8 Gen 2 for Galaxy 等超频 SKU）跑几轮后 SIGSEGV —— 这是真机"跑一会闪退"的头号嫌疑。
    // 移动端显存共享、带宽紧，Flash Attention 收益极小，稳定性优先：直接 DISABLED。
    cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;

    llama_context* ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        set_error("创建推理上下文失败 (n_ctx=%d, 可用内存可能不足)", (int)cp.n_ctx);
        return 0;
    }

    auto* e = new Engine();
    e->model = model;
    e->ctx = ctx;
    e->vocab = llama_model_get_vocab(model);
    e->n_ctx = (int)llama_n_ctx(ctx);
    e->n_batch = (int)llama_n_batch(ctx);
    e->n_gpu_layers = want_gpu ? mp.n_gpu_layers : 0;
    if (want_gpu && gpu_dev) {
        const char* dn = ggml_backend_dev_description(gpu_dev);
        e->backend = gpu_is_vk ? "Vulkan GPU" : (gpu_is_ocl ? "OpenCL GPU" : "GPU");
        if (dn && dn[0]) { e->backend += " ("; e->backend += dn; e->backend += ")"; }
        if (is_moe) e->backend += " + CPU MoE 异构";
    } else {
        e->backend = "CPU";
    }
    e->tmpl.clear();
    const char* t = llama_model_chat_template(model, nullptr);
    if (t) {
        e->tmpl = t;
        LOGI("chat template found (%zu bytes)", e->tmpl.size());
    } else {
        LOGI("no chat template in GGUF, will use raw prompt");
    }
    char desc[128];
    llama_model_desc(model, desc, sizeof(desc));
    // v0.18.0: 判定是不是推理型模型（DeepSeek-R1 蒸馏 / QwQ 等）。这类模型输出形如
    //   \n思考过程\n答案
    // 以前把思考段当正文吐出来 → 用户看到"回复没逻辑、还不完整"。
    // 这里按模型名/模板双路识别，后面 generate 只吐答案段，并把思考烧掉的 token 预算补给答案。
    {
        char mname[256] = { 0 };
        std::string probe;
        if (llama_model_meta_val_str(model, "general.name", mname, sizeof(mname)) > 0) probe += mname;
        probe += " ";
        probe += desc;
        probe += " ";
        probe += path;
        std::string low = probe;
        std::transform(low.begin(), low.end(), low.begin(), [](unsigned char c) { return (char)tolower(c); });
        bool by_name = low.find("deepseek") != std::string::npos || low.find("r1-distill") != std::string::npos ||
                       low.find("-r1") != std::string::npos || low.find("qwq") != std::string::npos ||
                       low.find("qwen3") != std::string::npos;
        bool by_tmpl = e->tmpl.find("think") != std::string::npos;
        e->reasoning = by_name || by_tmpl;
        if (e->reasoning) LOGI("reasoning model detected: %s", probe.c_str());
    }
    llama_set_abort_callback(ctx, abort_callback, e);
    const int64_t t_end_load = llama_time_us();
    LOGI("model loaded: %s | backend=%s | n_ctx=%d n_batch=%d n_ubatch=%d threads=%d n_gpu_layers=%d",
         desc, e->backend.c_str(), e->n_ctx, n_batch, n_ubatch, (int)cp.n_threads, e->n_gpu_layers);
    LOGI("load timing: weights=%.0f ms, ctx+rest=%.0f ms, total=%.0f ms, reasoning=%d",
         (t_model_loaded - t_load0) / 1000.0,
         (t_end_load - t_model_loaded) / 1000.0,
         (t_end_load - t_load0) / 1000.0, (int)e->reasoning);
    return (jlong)(uintptr_t)e;
}

JNIEXPORT jlong JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeLoadModel(
    JNIEnv* env, jobject thiz, jstring jpath, jint n_ctx, jint n_threads) {
    install_crash_handler(env, thiz);
    // 旧签名: 纯 CPU 推理 (向后兼容)
    return load_model_internal(jstr(env, jpath), n_ctx, n_threads, 0, "cpu", 512, 512);
}

JNIEXPORT jlong JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeLoadModelEx(
    JNIEnv* env, jobject thiz, jstring jpath, jint n_ctx, jint n_threads,
    jint n_gpu_layers, jstring jbackend, jint n_batch, jint n_ubatch) {
    install_crash_handler(env, thiz);
    return load_model_internal(jstr(env, jpath), n_ctx, n_threads, n_gpu_layers,
                               jstr(env, jbackend), n_batch, n_ubatch);
}

JNIEXPORT void JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeFree(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* e = (Engine*)(uintptr_t)handle;
    if (!e) return;
    {
        std::lock_guard<std::mutex> lk(e->mu);
        if (e->ctx) { llama_free(e->ctx); e->ctx = nullptr; }
        if (e->model) { llama_model_free(e->model); e->model = nullptr; }
    }
    delete e;
}

static jstring generate_impl(JNIEnv* env, jlong handle, jstring jprompt, jstring jgrammar,
                             jint max_tokens, jfloat temperature, jboolean use_chat_template,
                             jobject listener) {

    auto* e = (Engine*)(uintptr_t)handle;
    if (!e || !e->ctx) {
        set_error("模型尚未加载");
        return new_jstring(env, "");
    }

    // v0.10.0 流式: 缓存 TokenSink.onToken(String) 方法, 每生成一个 token 片段回调一次
    jmethodID on_token_mid = nullptr;
    if (listener) {
        jclass lcls = env->GetObjectClass(listener);
        if (lcls) {
            on_token_mid = env->GetMethodID(lcls, "onToken", "(Ljava/lang/String;)V");
            env->DeleteLocalRef(lcls);
            if (!on_token_mid && env->ExceptionCheck()) env->ExceptionClear();
        }
    }

    std::string prompt = jstr(env, jprompt);
    std::string grammar = jstr(env, jgrammar);
    g_last_error.clear();

    std::lock_guard<std::mutex> lk(e->mu);
    e->abort.store(false);
    const int64_t t_start = llama_time_us();

    // ---- 1. chat template ----
    std::string text;
    if (use_chat_template && !e->tmpl.empty()) {
        llama_chat_message msg{ "user", prompt.c_str() };
        std::vector<char> buf(prompt.size() * 2 + e->tmpl.size() + 4096);
        int32_t n = llama_chat_apply_template(e->tmpl.c_str(), &msg, 1, true, buf.data(), (int32_t)buf.size());
        if (n > (int32_t)buf.size()) {
            buf.resize((size_t)n);
            n = llama_chat_apply_template(e->tmpl.c_str(), &msg, 1, true, buf.data(), (int32_t)buf.size());
        }
        if (n > 0) {
            text.assign(buf.data(), (size_t)n);
        } else {
            LOGI("chat template apply failed (%d), fallback to raw prompt", n);
            text = prompt;
        }
    } else {
        text = prompt;
    }

    // ---- 2. tokenize ----
    const int32_t n_text = (int32_t)text.size();
    int32_t n_tok = -llama_tokenize(e->vocab, text.c_str(), n_text, nullptr, 0, true, true);
    if (n_tok <= 0) {
        set_error("prompt 分词失败 (%d)", n_tok);
        return new_jstring(env, "");
    }
    std::vector<llama_token> tokens((size_t)n_tok);
    if (llama_tokenize(e->vocab, text.c_str(), n_text, tokens.data(), n_tok, true, true) < 0) {
        set_error("prompt 分词缓冲区不足");
        return new_jstring(env, "");
    }

    const int n_ctx = e->n_ctx;
    const int want_out = max_tokens > 0 ? (int)max_tokens : 128;
    int max_out = want_out;
    if ((int)tokens.size() + 8 > n_ctx) {
        set_error("prompt 太长 (%zu tokens), 超过上下文 %d", tokens.size(), n_ctx);
        return new_jstring(env, "");
    }
    if ((int)tokens.size() + max_out > n_ctx - 1) {
        max_out = n_ctx - 1 - (int)tokens.size();
    }
    if (max_out < 4) max_out = 4;

    // ---- 3. 清 KV, 建 grammar 采样器 ----
    llama_memory_clear(llama_get_memory(e->ctx), true);

    llama_sampler* grammar_smpl = nullptr;
    bool grammar_on = false;
    if (!grammar.empty()) {
        const int64_t t_g0 = llama_time_us();
        grammar_smpl = llama_sampler_init_grammar(e->vocab, grammar.c_str(), "root");
        LOGI("grammar init: %.0f ms (%zu bytes)", (llama_time_us() - t_g0) / 1000.0, grammar.size());
        if (grammar_smpl) {
            grammar_on = true;
        } else {
            LOGI("grammar parse failed, fallback to unconstrained sampling");
        }
    }

    llama_batch_ext* batch = llama_batch_ext_init(e->ctx);
    std::string out;
    std::string err;
    bool ok = true;
    int n_past = 0;

    // ---- 4. prefill (按 n_batch 分块) ----
    const int n_batch = e->n_batch > 0 ? e->n_batch : 512;
    for (int off = 0; off < (int)tokens.size() && ok; off += n_batch) {
        const int n = std::min(n_batch, (int)tokens.size() - off);
        llama_batch_ext_clear(batch);
        for (int i = 0; i < n; i++) {
            int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[(size_t)(off + i)]);
            if (idx < 0) { ok = false; err = "batch 添加 token 失败"; break; }
            llama_pos pos = n_past + i;
            llama_batch_ext_set_pos(batch, idx, &pos);
        }
        if (!ok) break;
        llama_batch_ext_set_output_logits(batch, n - 1, true);
        int32_t rc = llama_process(e->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        if (rc != 0) {
            ok = false;
            err = (rc == 1) ? "KV 缓存不足 (prefill)" : "前向计算失败 (prefill)";
            break;
        }
        n_past += n;
        if (e->abort.load()) { ok = false; err = "已取消"; break; }
    }

    const int64_t t_prefill = llama_time_us();
    int n_generated = 0;

    // ---- 5. 自回归解码 (grammar 约束 + 贪心/温度采样) ----
    std::vector<llama_token> recent;   // 最近生成的 token, 供温度采样做重复惩罚
    // v0.18.0 推理型模型（DeepSeek-R1 蒸馏 / QwQ / Qwen3）：
    // 输出形如 "<think 标记>思考段<answer 标记>答案"。以前把思考段当正文吐给用户，
    // 不但"没逻辑"，思考还把 max_out 预算烧光 → 答案被截断。
    // 策略：answer 标记出现前先攒在 think_buf、不回调 UI；看到标记后只把标记之后的当正文，
    //       并把思考烧掉的 token 数补进 max_out，让答案拿到完整预算。
    // 非白名单模型（探测失败时）也用前缀启发式兜底：开头是 '\' 或 '<' 才当思考缓冲，否则立刻正常输出。
    std::string think_buf;
    bool thinking = e->reasoning && !grammar_on;
    bool answer_started = !thinking;
    int think_tokens = 0;
    auto emit = [&](const std::string& s) {
        if (s.empty() || !listener || !on_token_mid) return;
        jstring jp = new_jstring(env, s);
        env->CallVoidMethod(listener, on_token_mid, jp);
        env->DeleteLocalRef(jp);
        if (env->ExceptionCheck()) env->ExceptionClear();   // UI 回调异常不能中断生成
    };
    for (int i = 0; i < max_out && ok; i++) {
        if (e->abort.load()) { ok = false; err = "已取消"; break; }

        int allowed = 0, total = 0;
        llama_token id = sample_next(e, grammar_smpl, temperature, &allowed, &total, &recent);
        if (i == 0 && grammar_on) {
            LOGI("grammar active: first step allowed %d / %d tokens", allowed, total);
        }
        if (id < 0) {
            ok = false;
            err = grammar_on ? "grammar 拒绝全部候选 token (语法与词表不匹配)" : "采样失败";
            break;
        }
        if (llama_vocab_is_eog(e->vocab, id)) break;

        std::string piece;
        char buf[512];
        int32_t np = llama_token_to_piece(e->vocab, id, buf, sizeof(buf), 0, false);
        if (np > 0) {
            piece.assign(buf, (size_t)np);
        } else if (np < 0 && -np <= (int32_t)sizeof(buf)) {
            std::vector<char> big((size_t)(-np));
            np = llama_token_to_piece(e->vocab, id, big.data(), (int32_t)big.size(), 0, false);
            if (np > 0) piece.assign(big.data(), (size_t)np);
        }
        if (!piece.empty()) {
            if (answer_started) {
                out += piece;
                emit(piece);
            } else {
                think_buf += piece;
                static const char* kMarks[] = { "\\n", "</think>", "<｜end▁of▁answer｜>", "<｜end▁of▁thinking｜>" };
                size_t hit = std::string::npos, hit_len = 0;
                for (const char* m : kMarks) {
                    size_t p2 = think_buf.find(m);
                    if (p2 != std::string::npos && (hit == std::string::npos || p2 < hit)) {
                        hit = p2; hit_len = strlen(m);
                    }
                }
                if (hit != std::string::npos) {
                    answer_started = true;
                    think_tokens = n_generated;
                    int cap = n_ctx - 1 - (int)tokens.size() - max_out;
                    int give = std::min(think_tokens, cap);
                    if (give > 0) max_out += give;
                    std::string tail = think_buf.substr(hit + hit_len);
                    think_buf.clear();
                    // 去掉 answer 标记之后紧跟的换行 / 空白 / 重复的字面 "\n"
                    while (!tail.empty()) {
                        if (tail[0] == '\n' || tail[0] == '\r' || tail[0] == ' ') { tail.erase(0, 1); continue; }
                        if (tail.size() >= 2 && tail[0] == '\\' && tail[1] == 'n') { tail.erase(0, 2); continue; }
                        break;
                    }
                    out = tail;
                    emit(tail);
                    LOGI("reasoning: answer started at token %d (think=%d tok, budget +%d)", i, think_tokens, give);
                } else if (think_buf.size() >= 16 && think_buf.find('\\') == std::string::npos &&
                           think_buf.find('<') == std::string::npos) {
                    // 不像思考段（没有标记前缀）→ 按普通模型正常流式输出
                    answer_started = true;
                    out = think_buf;
                    emit(think_buf);
                    think_buf.clear();
                }
            }
        }
        n_generated++;
        if (recent.size() >= 32) recent.erase(recent.begin());
        recent.push_back(id);

        llama_batch_ext_clear(batch);
        int32_t idx = llama_batch_ext_add_token(batch, 0, id);
        if (idx < 0) { ok = false; err = "batch 添加 token 失败"; break; }
        llama_pos pos = n_past;
        llama_batch_ext_set_pos(batch, idx, &pos);
        llama_batch_ext_set_output_logits(batch, idx, true);
        int32_t rc = llama_process(e->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        if (rc != 0) {
            // 已生成的内容仍然保留返回 (可能已被 grammar 补全)
            LOGI("decode stopped early at token %d rc=%d", i, rc);
            break;
        }
        n_past++;
    }

    const int64_t t_end = llama_time_us();

    // 计时统计 (v0.5.0): 供 Kotlin 读取 token 速度等状态
    e->last_prefill_ms = (t_prefill - t_start) / 1000.0;
    e->last_decode_ms = (t_end - t_prefill) / 1000.0;
    e->last_prompt_tokens = (int)tokens.size();
    e->last_gen_tokens = n_generated;
    e->last_tok_s = e->last_decode_ms > 0.5 ? (n_generated / (e->last_decode_ms / 1000.0)) : 0.0;

    llama_batch_ext_free(batch);
    if (grammar_smpl) llama_sampler_free(grammar_smpl);

    LOGI("generate: prompt=%zu tok, out=%d tok, prefill=%.0f ms, decode=%.0f ms (%.1f tok/s), grammar=%s, ok=%d",
         tokens.size(), n_generated,
         (t_prefill - t_start) / 1000.0,
         (t_end - t_prefill) / 1000.0,
         (t_end - t_prefill) > 0 ? (n_generated / ((t_end - t_prefill) / 1e6)) : 0.0,
         grammar_on ? "on" : "off", (int)ok);
    LOGI("raw out: %.240s", out.c_str());
    if (thinking && !answer_started) {
        LOGI("reasoning: only thinking produced (%d tok, budget exhausted before answer marker)", n_generated);
    }

    if (!ok && !err.empty() && out.empty()) {
        set_error("%s", err.c_str());
    }
    return new_jstring(env, out);
}

// 兼容旧调用: 非流式
JNIEXPORT jstring JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeGenerate(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jprompt, jstring jgrammar,
    jint max_tokens, jfloat temperature, jboolean use_chat_template) {
    return generate_impl(env, handle, jprompt, jgrammar, max_tokens, temperature, use_chat_template, nullptr);
}

// v0.10.0 流式生成: 通过 TokenSink.onToken(片段) 逐 token 回调
JNIEXPORT jstring JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeGenerateStream(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jprompt, jstring jgrammar,
    jint max_tokens, jfloat temperature, jboolean use_chat_template, jobject sink) {
    return generate_impl(env, handle, jprompt, jgrammar, max_tokens, temperature, use_chat_template, sink);
}

JNIEXPORT jstring JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeLastError(JNIEnv* env, jobject /*thiz*/) {
    return new_jstring(env, g_last_error);
}

JNIEXPORT jstring JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeBackendInfo(JNIEnv* env, jobject /*thiz*/) {
    std::string info = std::string("llama.cpp · ") + HCLAW_ABI + " · CPU";
#ifdef HCLAW_HAS_VULKAN
    info += "+Vulkan";
#endif
    return new_jstring(env, info);
}

JNIEXPORT jstring JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeDevices(JNIEnv* env, jobject /*thiz*/) {
    std::call_once(g_backend_once, []() { llama_backend_init(); });
    std::string out;
    for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        int tp = (int)ggml_backend_dev_type(dev);
        const char* nm = ggml_backend_dev_name(dev);
        const char* ds = ggml_backend_dev_description(dev);
        // IGPU (手机核显) 同样按 GPU 类输出, 供设置页/状态显示识别
        const char* kind = is_gpu_dev(dev) ? "GPU" :
                           tp == GGML_BACKEND_DEVICE_TYPE_CPU ? "CPU" : "ACCEL";
        out += kind; out += "|"; out += nm ? nm : ""; out += "|"; out += ds ? ds : ""; out += "\n";
    }
    return new_jstring(env, out);
}

JNIEXPORT jstring JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeLastStats(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* e = (Engine*)(uintptr_t)handle;
    if (!e) return new_jstring(env, "");
    char buf[256];
    snprintf(buf, sizeof(buf),
             "tokS=%.2f;prefillMs=%.0f;decodeMs=%.0f;genTokens=%d;promptTokens=%d;backend=%s;gpuLayers=%d",
             e->last_tok_s, e->last_prefill_ms, e->last_decode_ms, e->last_gen_tokens,
             e->last_prompt_tokens, e->backend.c_str(), e->n_gpu_layers);
    return new_jstring(env, buf);
}

JNIEXPORT void JNICALL
Java_com_hydrogenclaw_app_NativeEngine_nativeCancel(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* e = (Engine*)(uintptr_t)handle;
    if (e) e->abort.store(true);
}

} // extern "C"
