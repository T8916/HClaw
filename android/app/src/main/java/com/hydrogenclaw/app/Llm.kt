package com.hydrogenclaw.app

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 可插拔 LLM 后端 — Kotlin 镜像, 对齐 Python 版 hclaw/llm.py.
 *
 * 设计目标 (v0.25.0 起完全去掉内置规则):
 *  - 所有意图识别与工具选择都交给真实模型 (NativeLlm / OnnxLlm / HttpLlm);
 *  - 软件只提供工具表、GBNF/JSON 契约与安全网关 (风险分级、白名单、确认弹窗、审计);
 *  - HttpLlm: 走 OpenAI 兼容 /chat/completions 或 Ollama 原生 /api/chat, 连 PC/本机的 llama-server / Ollama.
 */

interface LLM {
    /** 根据 prompt (含工具表 + 用户指令) 与 GBNF grammar 生成原始文本 (期望是 action JSON). */
    fun generate(prompt: String, grammar: String): String
    /** 自由文本对话生成 (v0.2.0 日常对话用): 不带 JSON / grammar 约束, 模型直接说人话. */
    fun chat(prompt: String): String = generate(prompt, "")
    /** 长文本创作 (v0.6.2): 如写长篇故事, 需要更大的 token 预算与上下文. 默认退化为 chat. */
    fun chatLong(prompt: String, maxTokens: Int): String = chat(prompt)
    /**
     * v0.10.0 流式输出: 逐段回调 onDelta(token片段), 返回完整文本.
     * 原生后端覆写为真流式 (JNI callback); 其它后端默认一次性返回并回调一次.
     */
    fun chatStream(prompt: String, maxTokens: Int, onDelta: (String) -> Unit): String {
        val out = chat(prompt)
        if (out.isNotEmpty()) onDelta(out)
        return out
    }
    fun describe(): String
}

/* ==================== 1. HTTP 后端 (OpenAI 兼容, 标准库) ==================== */

class HttpLlm(
    private val baseUrl: String,
    private val model: String,
    private val supportsGrammar: Boolean = true,
    private val apiKey: String = "",
    private val temperature: Double = 0.0,
    private val maxTokens: Int = 160,
    private val timeoutMs: Int = 180000,
    /** v0.23.0: Ollama 原生 /api/chat (think=false + format=json), 避开思考模型在 OpenAI 兼容端点空 content. */
    private val ollamaNative: Boolean = false,
) : LLM {

    /** 最近一次请求是否真的带了 grammar 字段 (真约束解码). */
    @Volatile
    var lastUsedGrammar: Boolean = false
        private set

    @Volatile
    var calls: Int = 0
        private set

    override fun generate(prompt: String, grammar: String): String = request(prompt, grammar)

    /** 自由文本对话 (v0.2.0): 不传 grammar / response_format, 让模型直接说人话. */
    override fun chat(prompt: String): String = request(prompt, null)

    private fun request(prompt: String, grammar: String?, retryForThinking: Boolean = false): String {
        calls++
        val endpoint = if (ollamaNative) {
            baseUrl.trimEnd('/').removeSuffix("/v1").trimEnd('/') + "/api/chat"
        } else baseUrl.trimEnd('/') + "/chat/completions"
        // v0.23.0: 决策步预算需兼容 Ollama 思考模型 (qwen3 / deepseek-r1) ——
        // 它们会先消耗数百 token 做推理, 96 会让 content 直接为空;
        // llama-server 在 GBNF 约束下通常几十 token 即收尾, 不会跑满预算.
        val stepBudget = if (grammar == null) maxTokens else if (retryForThinking) 1536 else 512
        val body = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", prompt)
            }))
            put("stream", false)
            if (ollamaNative) {
                // Ollama 原生端点: /v1/chat/completions 在 0.12.x 忽略 think=false 且把 reasoning 与
                // content 分开计 token, 长思考会直接返回空 content; 原生 /api/chat 的 think=false 可真禁用.
                put("think", false)
                // 不传 format: Ollama 0.12.x 的 JSON/schema 约束与 qwen3 模板组合会在后续步
                // 偶发残缺 JSON + 尾随 </think><|endoftext|>Human:... 续写; 由客户端提取首个完整 JSON 对象.
                put("options", JSONObject().apply {
                    put("temperature", if (grammar == null) 0.7 else temperature)
                    put("num_predict", stepBudget)
                })
                lastUsedGrammar = false  // 不是 GBNF 约束解码, 不冒充
            } else {
                put("temperature", if (grammar == null) 0.7 else temperature)
                put("max_tokens", stepBudget)
                when {
                    grammar == null -> lastUsedGrammar = false   // 自由对话: 两个字段都不传
                    supportsGrammar && grammar.isNotEmpty() -> {
                        put("grammar", grammar) // llama-server 接受顶层 GBNF 字段; Ollama / vLLM 会忽略未知字段
                        lastUsedGrammar = true
                    }
                    else -> {
                        put("response_format", JSONObject().put("type", "json_object"))
                        lastUsedGrammar = false
                    }
                }
            }
        }
        val conn = try {
            (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = timeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (apiKey.isNotEmpty()) setRequestProperty("Authorization", "Bearer $apiKey")
            }
        } catch (e: Exception) {
            throw RuntimeException("模型服务地址无效 ($endpoint): ${e.message}")
        }

        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                throw RuntimeException("模型服务返回 HTTP $code: ${raw.take(200)}")
            }
            val payload = JSONObject(raw)
            val content = if (ollamaNative) {
                payload.optJSONObject("message")?.optString("content", "") ?: ""
            } else {
                val choices = payload.optJSONArray("choices")
                    ?: throw RuntimeException("模型服务响应缺少 choices 字段")
                if (choices.length() == 0) throw RuntimeException("模型服务返回空 choices")
                choices.getJSONObject(0).optJSONObject("message")?.optString("content", "") ?: ""
            }
            if (content.isBlank() && grammar != null && !retryForThinking) {
                // Ollama 思考模型偶发长思考吃光首轮预算, 仅决策步放宽一次重试;
                // 正常 GBNF 后端不会走到这里.
                return request(prompt, grammar, retryForThinking = true)
            }
            if (content.isBlank()) throw RuntimeException("模型服务返回空内容")
            return if (ollamaNative && grammar != null) firstJsonObject(content) else content
        } catch (e: IOException) {
            throw RuntimeException("无法连接模型服务 $endpoint: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    /** 取第一个括号平衡的 JSON 对象, 丢弃 Ollama 偶发尾随续写, 并修空对象悬空引号. */
    private fun firstJsonObject(s: String): String {
        val start = s.indexOf('{')
        if (start < 0) return s
        var depth = 0
        var inStr = false
        var esc = false
        var obj = s
        for (i in start until s.length) {
            val ch = s[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    ch == '\\' -> esc = true
                    ch == '"' -> inStr = false
                }
            } else when (ch) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        obj = s.substring(start, i + 1)
                        break
                    }
                }
                else -> Unit
            }
        }
        // Ollama 0.12.x + Qwen3-8B 无 format 约束实测确定性输出 `"params": {"}}`
        // (空对象多打一个悬空引号); 合法 JSON 不可能出现 {"}}, 故零误伤.
        return obj.replace(Regex("""\{\"\s*\}\}"""), "{}}")
    }

    override fun describe(): String =
        "http(model=$model, grammar=${if (supportsGrammar) "on" else "off"}, calls=$calls)"
}

/* ==================== 3. 配置 (SharedPreferences 持久化) ==================== */

data class LlmConfig(
    val mode: String = MODE_NATIVE,
    val baseUrl: String = "http://127.0.0.1:8080/v1",
    val model: String = "local",
    val supportsGrammar: Boolean = true,
    /** 本地模型 .gguf 的绝对路径 (原生推理模式使用) */
    val localModelPath: String = "",
    /** GPU 装配方案 (v0.19.0): auto / vulkan / opencl / cpu */
    val gpuMode: String = GpuMode.AUTO.key,
    /** v0.20.0 推理后端偏好: auto(GPU→CPU) / gpu / cpu; 与 gpuMode 正交, 无 NPU 执行档 */
    val inferPref: String = InferPref.AUTO.key,
    /** v0.10.0 模型单次回复上限 (token), 可选 128~4096; 界面可见可改 */
    val replyMaxTokens: Int = 256,
    /** v0.14.0 ONNX 模型档位 id (见 [OnnxCatalog]); 空 = 未选 */
    val onnxModelId: String = "",
    /** v0.23.0 HTTP 后端走 Ollama 原生 /api/chat (think=false + format=json) */
    val httpOllamaNative: Boolean = false,
    /** v0.24.0 当前 HTTP 后端由本机独立 MoE 进程提供 (127.0.0.1:8081)，仅作诚实标识 */
    val moeRuntime: Boolean = false,
) {
    val isHttp: Boolean get() = mode == MODE_HTTP
    val isNative: Boolean get() = mode == MODE_NATIVE
    val isOnnx: Boolean get() = mode == MODE_ONNX

    fun summary(): String = when (mode) {
        MODE_HTTP -> (if (moeRuntime) "本机 MoE · $model" else "HTTP · $model") + " · ≤${replyMaxTokens}tok"
        MODE_NATIVE -> "本地 · ${java.io.File(localModelPath).name.ifEmpty { "未选模型" }} · ${GpuMode.fromPref(gpuMode).title.substringBefore("（")}" +
            backendSuffix() + " · ≤${replyMaxTokens}tok"
        MODE_ONNX -> "ONNX · ${OnnxCatalog.byId(onnxModelId)?.name?.substringBefore("（") ?: "未选档位"}" +
            onnxBackendSuffix() + " · ≤${replyMaxTokens}tok"
        else -> "未配置模型"
    }

    /** 一键纯净模式用：只报模型身份，不暴露 GPU/OpenCL/tok 等技术参数。 */
    fun simpleSummary(): String = when (mode) {
        MODE_HTTP -> (if (moeRuntime) "本机 MoE · $model" else "云端模型 · $model")
        MODE_NATIVE -> java.io.File(localModelPath).name.ifEmpty { "未选模型" }
        MODE_ONNX -> OnnxCatalog.byId(onnxModelId)?.name?.substringBefore("（") ?: "未选档位"
        else -> "未选模型"
    }

    /**
     * v0.20.0: ONNX 一律 CPU 执行；NNAPI 仅作诊断/对照基准，审计数字如实报，
     * 不再拿 provider 列表或节点数冒充「跑在 NPU 上」。
     */
    private fun onnxBackendSuffix(): String = when {
        !OnnxRuntimeProbe.hasNnapi() -> " · CPU"
        else -> {
            val v = OnnxPool.lastVerdict()
            when {
                v == null -> " · CPU"
                v.nodeTotal <= 0 -> " · CPU"
                v.ok -> " · CPU（NNAPI ${v.nodeNpu}/${v.nodeTotal} 节点）"
                else -> " · CPU（NNAPI 0 节点）"
            }
        }
    }

    /** 只在用户显式锁了后端时提示, AUTO 不啰嗦 */
    private fun backendSuffix(): String = when (InferPref.fromKey(inferPref)) {
        InferPref.GPU_ONLY -> " · 仅GPU"
        InferPref.CPU_ONLY -> " · 仅CPU"
        else -> ""
    }

    companion object {
        const val MODE_HTTP = "http"
        const val MODE_NATIVE = "native"
        const val MODE_ONNX = "onnx"
        private const val K_MODE = "llm_mode"
        private const val K_URL = "llm_base_url"
        private const val K_MODEL = "llm_model"
        private const val K_GRAMMAR = "llm_supports_grammar"
        private const val K_LOCAL_PATH = "llm_local_path"
        private const val K_GPU_MODE = "gpu_mode"
        private const val K_INFER_PREF = "infer_pref"
        private const val K_REPLY_MAX = "reply_max_tokens"
        private const val K_ONNX_MODEL = "onnx_model_id"
        private const val K_HTTP_OLLAMA_NATIVE = "http_ollama_native"
        private const val K_MOE_RUNTIME = "moe_runtime"

        fun load(prefs: SharedPreferences): LlmConfig = LlmConfig(
            mode = prefs.getString(K_MODE, MODE_NATIVE) ?: MODE_NATIVE,
            baseUrl = prefs.getString(K_URL, "http://127.0.0.1:8080/v1") ?: "http://127.0.0.1:8080/v1",
            model = prefs.getString(K_MODEL, "local") ?: "local",
            supportsGrammar = prefs.getBoolean(K_GRAMMAR, true),
            localModelPath = prefs.getString(K_LOCAL_PATH, "") ?: "",
            gpuMode = prefs.getString(K_GPU_MODE, GpuMode.AUTO.key) ?: GpuMode.AUTO.key,
            inferPref = prefs.getString(K_INFER_PREF, InferPref.AUTO.key) ?: InferPref.AUTO.key,
            replyMaxTokens = prefs.getInt(K_REPLY_MAX, 256).coerceIn(128, 4096),
            onnxModelId = prefs.getString(K_ONNX_MODEL, "") ?: "",
            httpOllamaNative = prefs.getBoolean(K_HTTP_OLLAMA_NATIVE, false),
            moeRuntime = prefs.getBoolean(K_MOE_RUNTIME, false),
        )

        fun save(prefs: SharedPreferences, cfg: LlmConfig) {
            prefs.edit()
                .putString(K_MODE, cfg.mode)
                .putString(K_URL, cfg.baseUrl)
                .putString(K_MODEL, cfg.model)
                .putBoolean(K_GRAMMAR, cfg.supportsGrammar)
                .putString(K_LOCAL_PATH, cfg.localModelPath)
                .putString(K_GPU_MODE, cfg.gpuMode)
                .putString(K_INFER_PREF, cfg.inferPref)
                .putInt(K_REPLY_MAX, cfg.replyMaxTokens)
                .putString(K_ONNX_MODEL, cfg.onnxModelId)
                .putBoolean(K_HTTP_OLLAMA_NATIVE, cfg.httpOllamaNative)
                .putBoolean(K_MOE_RUNTIME, cfg.moeRuntime)
                .apply()
        }
    }
}

/** 可选回复上限档位 (v0.10.0): 界面上可见可选, 存进 LlmConfig. */
val REPLY_TOKEN_CHOICES = listOf(128, 256, 512, 1024, 2048, 4096)

/**
 * 构造可插拔 LLM.
 * [planOverride] 由 [InferResolver] 算好的装配方案 (v0.12.0): 后端偏好可能把 GPU 换成 CPU,
 * 传进来后 NativeLlm 就不必自己再按 gpuMode 猜一遍.
 */
fun buildLlm(cfg: LlmConfig, planOverride: GpuPlan? = null, ctx: android.content.Context? = null): LLM = when (cfg.mode) {
    LlmConfig.MODE_HTTP -> HttpLlm(baseUrl = cfg.baseUrl, model = cfg.model, supportsGrammar = cfg.supportsGrammar,
        maxTokens = cfg.replyMaxTokens, ollamaNative = cfg.httpOllamaNative)
    LlmConfig.MODE_NATIVE -> {
        if (cfg.localModelPath.isEmpty()) throw RuntimeException("还没有选择本地模型文件（点右上角「模型」→ 选一个 GGUF 文件）")
        NativeLlm(modelPath = cfg.localModelPath,
            plan = planOverride ?: GpuPlan.resolve(GpuMode.fromPref(cfg.gpuMode)),
            maxTokens = cfg.replyMaxTokens)
    }
    LlmConfig.MODE_ONNX -> {
        val c = ctx ?: throw RuntimeException("ONNX 后端需要 Context")
        if (cfg.onnxModelId.isEmpty()) throw RuntimeException("还没有选 ONNX 档位（设置 → 模型 → ONNX 实验后端）")
        OnnxLlm(
            appCtx = c.applicationContext,
            modelId = cfg.onnxModelId,
            // v0.20.0: 只有 AUTO 才在会话探测时尝试 NNAPI（仅作诊断/对照）；实际执行按 CPU 口径声明
            preferNnapi = InferPref.fromKey(cfg.inferPref) != InferPref.CPU_ONLY,
            maxTokens = cfg.replyMaxTokens,
            threads = planOverride?.nThreads ?: 4,
        )
    }
    else -> throw RuntimeException("没有可用的模型后端，请在「模型」中下载/启用 GGUF、ONNX 或配置 HTTP 模型服务")
}

/* ==================== 4. Prompt / 解析 ==================== */

/** prompt 里用户指令的分隔标记; 单一来源. */
const val USER_MARKER = "用户指令: "

/** 拼装单步 agent prompt: 系统指令 + 当前权限下的全量工具表 + 少量示例 + 最近对话 + 用户指令.
 *  v0.25.0: 内置关键词规则与粗筛全部移除; 意图与工具选择完全交给模型; 安全网关与最小权限仍生效.
 *  expert=true (专家模式已开启) 时才列出提权工具; 默认模式连 grammar 都不暴露, 避免模型误选后被网关拒绝. */
fun buildAgentPrompt(
    registry: ToolRegistry,
    userText: String,
    expert: Boolean = false,
    chatHistory: List<Pair<String, String>> = emptyList(),
    deviceSummary: String = "",
): String = buildString {
    appendLine("你是手机助手氢Claw，通过工具真实感知并操作这台手机。软件没有内置关键词规则，所有意图都由你判断。规则：")
    appendLine("- 闲聊、问候、常识问答、概念解释、意见建议 -> 用 reply(text=你的回答)；不要为了聊天去调设备工具。")
    appendLine("- 只要用户要查看/确认/获取手机上的真实信息或操作手机，就必须输出对应工具调用，禁止只回「好的，我将…」这类空承诺，也禁止凭本机摘要编造实时结果。")
    if (expert) {
        appendLine("- 已开启专家模式：无障碍之外，root / Shizuku / ADB 通道可用（flash_info、device_probe、perf_info、battery_health、proc_top、logcat、run_shell 只读白名单、set_setting、install_apk、adb_tap/adb_swipe/adb_key/adb_text/adb_open/adb_dump 等）；先用 channel_test 自检再选可用通道。")
    } else {
        appendLine("- 专家模式未开启：只能使用下方工具表里的无障碍/普通工具（如 tap、swipe、input_text、ui_dump、screenshot、list_apps、launch_app 等）；不要调用 adb_*、flash_info、run_shell、set_setting 等提权工具，它们不在你的可用列表里。")
    }
    appendLine("- 文件操作：list_dir / read_file / find_file / write_file / copy_file 以工作目录为根（填相对路径如 note.txt）；/sdcard/Download/... 仅专家模式只读；写与复制会逐次确认。")
    appendLine("- 最近通知用 read_notification 读取（来自无障碍通知事件，不自动处理通知）。")
    appendLine("- 用户逐项列出多个信息/操作时，每项都要有对应的真实工具结果才算完成；只查到一部分就继续调用下一项工具，不要提前 done。")
    appendLine("- 用户没要求动手时不要主动改设置、点击或执行危险动作；写操作会由用户逐次确认，安全网关始终生效。")
    appendLine("每次只输出一行合法 JSON，格式: {\"action\": \"<工具名>\", \"params\": {...}}，不要解释。")
    if (deviceSummary.isNotBlank()) {
        appendLine("本机真实信息（回答本机/设备相关问题时引用，不要编造或说不知道）：")
        appendLine(deviceSummary.trim())
    }
    appendLine()
    appendLine(registry.visiblePrompt(includeExpert = expert))
    appendLine("参考示例:")
    appendLine("用户: 你好 -> {\"action\": \"reply\", \"params\": {\"text\": \"你好！我是氢Claw，可以陪你聊天，也能帮你操作手机。\"}}")
    appendLine("用户: 你是谁 -> {\"action\": \"reply\", \"params\": {\"text\": \"我是氢Claw，住在你手机里的本地 AI 助手。\"}}")
    appendLine("用户: 今天好累啊 -> {\"action\": \"reply\", \"params\": {\"text\": \"辛苦了，先歇会儿吧。\"}}")
    appendLine("用户: 天空为什么是蓝的 -> {\"action\": \"reply\", \"params\": {\"text\": \"阳光被空气散射，蓝光散射得最多，所以天空看起来是蓝的。\"}}")
    appendLine("用户: 北京今天天气怎么样 -> {\"action\": \"weather\", \"params\": {\"city\": \"北京\"}}")
    appendLine("用户: 明天会下雨吗 -> {\"action\": \"weather\", \"params\": {\"city\": \"北京\"}}")
    appendLine("用户: 我手机里装了什么软件 -> {\"action\": \"list_apps\", \"params\": {}}")
    appendLine("用户: 搜一下DeepSeek最新消息 -> {\"action\": \"web_search\", \"params\": {\"query\": \"DeepSeek 最新消息\"}}")
    appendLine("用户: 帮我看看 https://example.com 写了什么 -> {\"action\": \"fetch_url\", \"params\": {\"url\": \"https://example.com\"}}")
    appendLine("用户: 看看当前屏幕 -> {\"action\": \"ui_dump\", \"params\": {}}")
    appendLine("用户: 截个图/截屏/screenshot -> {\"action\": \"screenshot\", \"params\": {}}")
    appendLine("用户: 点一下测试靶 -> {\"action\": \"tap\", \"params\": {\"target\": \"测试靶\"}}")
    appendLine("用户: 打开设置 -> {\"action\": \"launch_app\", \"params\": {\"package\": \"com.android.settings\"}}")
    if (expert) {
        appendLine("已开启专家模式(提权)，额外可用: force_stop(package) 强行停止应用; set_setting(key,value) 改系统设置 (key 仅 screen_brightness 或 screen_off_timeout); install_apk(path) 静默安装 APK")
        appendLine("用户: 回到桌面 -> {\"action\": \"press_key\", \"params\": {\"key\": \"home\"}}")
        appendLine("用户: 关掉设置 -> {\"action\": \"force_stop\", \"params\": {\"package\": \"com.android.settings\"}}")
        appendLine("用户: 把亮度调到一半 -> {\"action\": \"set_setting\", \"params\": {\"key\": \"screen_brightness\", \"value\": \"128\"}}")
        appendLine("用户: 安装 /sdcard/Download/test.apk -> {\"action\": \"install_apk\", \"params\": {\"path\": \"/sdcard/Download/test.apk\"}}")
        appendLine("用户: 帮我装个微信 -> {\"action\": \"install_apk\", \"params\": {\"path\": \"微信\"}}")
    }
    if (chatHistory.isNotEmpty()) {
        appendLine("最近对话 (供理解上下文):")
        chatHistory.forEach { (u, a) ->
            appendLine("用户: ${u.replace('\n', ' ')}")
            appendLine("氢Claw: ${a.replace('\n', ' ')}")
        }
    }
    appendLine("（选择：闲聊/常识 -> reply；要查手机真相或动手 -> 对应工具；全部完成 -> done(summary)）")
    append(USER_MARKER)
    append(userText.replace('\n', ' ').trim())
}

/** 日常对话的自由文本 prompt: 不带工具表/JSON 约束, 让模型按用户原话自由作答.
 *  两段式: 第 1 段用 buildAgentPrompt + grammar 决定「该回话还是该干活」, 选了 reply 后
 *  第 2 段用这个 prompt 自由生成真正的回复. v0.25.0 起不再按关键词切换「创作模板」等内置规则. */
fun buildChatPrompt(
    userText: String,
    chatHistory: List<Pair<String, String>> = emptyList(),
    deviceSummary: String = "",
    strictNoEcho: Boolean = false,
): String = buildString {
    appendLine("你是氢Claw，住在用户手机里的本地 AI 助手。请直接、真诚地回应用户这句话，按用户要求决定篇幅与语气，用自然简体中文作答。只输出回复本身，不要输出 JSON，不要复述用户原话，不要加「好的我将…」这类空承诺。")
    // v0.9.0 技能培训: 让模型知道实际具备的能力边界, 用户问「你能干什么」时按真实能力回答
    appendLine("你会的能力：无障碍读屏/点击/输入/截屏；专家模式下可用 root / Shizuku / ADB 通道做刷机信息、A/B 槽位、性能/电池健康/进程/日志/只读白名单命令、系统设置白名单、按名打开或安装应用；联网搜索与读网页。所有设备动作都要走安全网关与用户确认，软件没有内置关键词规则。")
    if (strictNoEcho) {
        appendLine("重要：直接回应这句话的意思（安慰 / 回答 / 聊天），用你自己的话，绝对不要重复或照搬用户原话。")
    }
    if (deviceSummary.isNotBlank()) {
        appendLine("你所在的本机真实信息（被问到型号/系统/内存等本机问题时据此如实回答，不要编造）：${deviceSummary.trim()}")
    }
    if (chatHistory.isNotEmpty()) {
        appendLine()
        appendLine("之前的聊天（供参考）：")
        chatHistory.forEach { (u, a) ->
            appendLine("用户：${u.replace('\n', ' ')}")
            appendLine("氢Claw：${a.replace('\n', ' ')}")
        }
    }
    appendLine()
    append("用户对你说：${userText.replace('\n', ' ').trim()}")
    appendLine()
    append("请直接写出你的回复：")
}

/** 回复是否只是把用户的话原样复述回去 (小模型常见偷懒输出, 例如用户「那你说说怎么放松」回复「那你说说怎么放松？」).
 *  归一化去掉标点空白后: 完全相等, 或一方包含另一方且被包含部分占长串 60% 以上, 视为复读. */
fun looksLikeEcho(candidate: String, userText: String): Boolean {
    fun norm(s: String) = s.replace(Regex("[\\s，。！？、,.!?~～…\"“”'‘’:：;；()（）]"), "")
    val c = norm(candidate)
    val u = norm(userText)
    if (c.isEmpty() || u.isEmpty()) return false
    if (c == u) return true
    if (c.length >= u.length && c.contains(u)) return u.length * 10 >= c.length * 6
    if (u.length > c.length && u.contains(c)) return c.length * 10 >= u.length * 6 && c.length >= 4
    return false
}

/** 清理模型自由生成的对话文本: 去掉复读的前缀/引号/对话模板停止符, 压缩空行. */
/**
 * v0.18.0: 剥离推理型模型（DeepSeek-R1 蒸馏 / QwQ / Qwen3）输出的思考段。
 *
 * 这类模型会把推理过程打印在正文前面：
 *  - DeepSeek-R1（GGUF/HTTP 常见）：字面量 `\n思考…\n答案`（是反斜杠+n 两个字符，不是换行）；
 *  - Qwen3 / 部分导出：` thinking…`，或 `<｜end▁of▁thinking｜>` 结尾。
 *
 * 规则：找到「答案开始」标记就只保留其后内容（取最后一个标记，答案总在最后）；
 * 找不到标记、但开头就是思考标记 → 说明答案被截断在思考里，返回空串（上层会提示，而不是把思考当回答）。
 * 普通模型（不含任何标记）原样返回，不受影响。
 */
fun stripThinking(raw: String): String {
    if (raw.isEmpty()) return ""
    val answerMarks = listOf("\\n", "</think>", "<｜end▁of▁answer｜>", "<｜end▁of▁thinking｜>")
    var best = -1
    var bestLen = 0
    for (m in answerMarks) {
        val i = raw.lastIndexOf(m)
        if (i > best) { best = i; bestLen = m.length }
    }
    if (best >= 0) {
        var s = raw.substring(best + bestLen)
        while (true) {
            val t = s.trimStart()
            if (t.startsWith("\\n")) s = t.substring(2) else { s = t; break }
        }
        return s.trim()
    }
    val head = raw.trimStart()
    val thinkHeads = listOf("\\n", "<think>", " thinking", "<｜begin▁of▁thought｜>")
    if (thinkHeads.any { head.startsWith(it) }) return ""
    return raw.trim()
}

fun cleanupChatText(raw: String): String {
    var t = stripThinking(raw).trim()
    for (stop in listOf("<|im_end|>", "<|endoftext|>", "<|im_start|>")) {
        val i = t.indexOf(stop)
        if (i >= 0) t = t.substring(0, i).trim()
    }
    Regex("^(氢Claw|Claw|助手|assistant)\\s*[:：]\\s*", RegexOption.IGNORE_CASE).find(t)?.let {
        t = t.substring(it.range.last + 1).trim()
    }
    if (t.length >= 2 && ((t.startsWith("“") && t.endsWith("”")) || (t.startsWith("\"") && t.endsWith("\"")))) {
        t = t.substring(1, t.length - 1).trim()
    }
    return t.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n").take(400)
}

/**
 * 多步任务的下一步 prompt: 带上已执行步骤与结果, 让模型选择下一个工具或输出 done 结束.
 * 给所有真实模型后端用 (多步闭环).
 * 小模型 (0.5B) 对 few-shot 敏感: 明确给出「已完成 -> done」与「未完成 -> 下一动作」两类示例.
 */
fun buildNextStepPrompt(
    registry: ToolRegistry,
    userText: String,
    history: List<String>,
    expert: Boolean = false,
): String = buildString {
    appendLine("你是手机操作助手氢Claw。你在执行一个多步任务，需要根据已完成步骤决定下一步。")
    appendLine("只输出一行合法 JSON，不要解释:")
    appendLine("- 任务已完成 -> {\"action\": \"done\", \"params\": {\"summary\": \"一句话总结\"}}")
    appendLine("- 还没完成 -> {\"action\": \"<工具名>\", \"params\": {...}}")
    appendLine()
    appendLine(registry.visiblePrompt(includeExpert = expert))
    appendLine("- done(summary:string) - 任务已完成时输出，结束任务")
    appendLine()
    appendLine("参考示例:")
    appendLine("用户: 点一下测试靶 ; 已完成: 1. tap 测试靶 -> 成功: 已点击「测试靶」")
    appendLine("下一步: {\"action\": \"done\", \"params\": {\"summary\": \"已点击测试靶\"}}")
    appendLine("用户: 点一下测试靶再截个图 ; 已完成: 1. tap 测试靶 -> 成功: 已点击「测试靶」")
    appendLine("下一步: {\"action\": \"screenshot\", \"params\": {}}")
    if (expert) {
        appendLine("用户: 打开设置再回到桌面 ; 已完成: 1. launch_app com.android.settings -> 成功: 已启动设置")
        appendLine("下一步: {\"action\": \"press_key\", \"params\": {\"key\": \"home\"}}")
    }
    appendLine()
    append(USER_MARKER)
    append(userText.replace('\n', ' ').trim())
    appendLine()
    appendLine("已完成步骤:")
    history.forEachIndexed { i, h -> appendLine("${i + 1}. $h") }
    appendLine("请逐项核对用户指令：凡逗号/顿号/「先…再…」列出的信息或操作，每一项都要有真实结果才算完成；缺项就继续输出下一个工具调用，全部齐了才输出 done（params 只放一句话 summary，禁止照抄原始输出或编造未查到的结果）。")
    append("你的下一步:")
}

/**
 * v0.21.0 HTTP 后端专用 Agent prompt.
 *
 * v0.25.0: 内置规则已全部移除，所有后端统一使用完整工具表 + 模型自主决策；
 * 这里保留 HTTP 专用措辞（禁空承诺、强调 root/Shizuku/ADB 通道）。
 * 安全边界不变: 专家门禁 / 参数校验 / 用户确认 / 全量审计全部仍在网关执行。
 */
fun buildHttpAgentPrompt(
    registry: ToolRegistry,
    userText: String,
    names: List<String>,
    expert: Boolean = false,
    chatHistory: List<Pair<String, String>> = emptyList(),
    deviceSummary: String = "",
): String = buildString {
    appendLine("你是手机助手氢Claw，通过 HTTP 模型执行任务。规则：")
    appendLine("- 只有闲聊、问候、常识问答、概念解释才用 reply(text=你的回答)；用户要你查/看/确认/操作手机时必须输出工具调用 JSON。")
    appendLine("- 禁止只回「好的，我将…」「请稍等」「我来帮你查」这类空承诺：要动手就直接调工具，每次只调一个。")
    appendLine("- 软件没有内置关键词规则：所有请求都由你自己判断并直接调用下方工具表完成。")
    appendLine("- 用户逐项列出多个信息/操作时，每项都要有对应的真实工具结果才算完成；只查到一部分就继续调用下一项工具，不要提前 done。")
    if (expert) {
        appendLine("- 已开启专家模式（root/Shizuku 可用）：查 BL 锁/槽位/分区/属性用 flash_info 或 run_shell；" +
            "确认通道能否用用 channel_test / channel_info；ADB 点击/滑动/按键/输入/读屏/打开应用用 adb_tap / adb_swipe / adb_key / adb_text / adb_dump / adb_open；静默安装用 install_apk。")
        appendLine("- run_shell 仅放行白名单只读命令（getprop / dumpsys / wm / df / free / pm list，以及工作目录与 /sdcard/Download 下的只读 ls / cat / find / wc / head / tail）；写操作会弹确认由用户把关，不要拼危险命令。")
    } else {
        appendLine("- 专家模式未开启：下方工具表里没有 root/Shizuku/ADB 提权工具；读屏与点击用 ui_dump / tap / swipe / screenshot，不要输出 adb_tap / adb_dump / flash_info / run_shell 等不存在的工具名。")
    }
    appendLine("- 文件操作：list_dir / read_file / find_file / write_file / copy_file 以工作目录为根（填相对路径如 note.txt）；/sdcard/Download/... 仅专家模式只读；写与复制会逐次确认。")
    appendLine("- 最近通知用 read_notification 读取（来自无障碍通知事件，不自动处理通知）。")
    appendLine("每次只输出一行合法 JSON：{\"action\": \"<工具名>\", \"params\": {...}}，不要解释、不要代码块。")
    if (deviceSummary.isNotBlank()) {
        appendLine("本机真实信息（回答本机/设备相关问题时引用，不要编造或说不知道）：")
        appendLine(deviceSummary.trim())
    }
    appendLine()
    appendLine(promptForNames(registry, names))
    appendLine("- done(summary:string) - 任务全部完成后输出，结束任务")
    appendLine("参考示例:")
    appendLine("用户: 你好 -> {\"action\": \"reply\", \"params\": {\"text\": \"你好！我是氢Claw，可以陪你聊天，也能帮你操作手机。\"}}")
    appendLine("用户: 读一下当前屏幕上的控件 -> {\"action\": \"ui_dump\", \"params\": {}}")
    if ("set_setting" in names) appendLine("用户: 把亮度调到 100 再截个图 -> {\"action\": \"set_setting\", \"params\": {\"key\": \"screen_brightness\", \"value\": \"100\"}}")
    if ("flash_info" in names) appendLine("用户: 如果 root 可用，就查一下当前 A/B 槽位 -> {\"action\": \"flash_info\", \"params\": {}}")
    if ("channel_test" in names) appendLine("用户: 确认 root 和 adb 哪个能用 -> {\"action\": \"channel_test\", \"params\": {}}")
    if ("adb_dump" in names) appendLine("用户: 用 adb 读一下当前界面 -> {\"action\": \"adb_dump\", \"params\": {}}")
    if ("run_shell" in names) appendLine("用户: 用 root 查一下 getprop ro.boot.flash.locked -> {\"action\": \"run_shell\", \"params\": {\"cmd\": \"getprop ro.boot.flash.locked\"}}")
    if (chatHistory.isNotEmpty()) {
        appendLine("最近对话 (供理解上下文):")
        chatHistory.forEach { (u, a) ->
            appendLine("用户: ${u.replace('\n', ' ')}")
            appendLine("氢Claw: ${a.replace('\n', ' ')}")
        }
    }
    append("（选择：闲聊/常识 -> reply；本机诊断/root/ADB/通道 -> 对应工具；全部做完 -> done(summary)）")
    appendLine()
    append(USER_MARKER)
    append(userText.replace('\n', ' ').trim())
}

/** HTTP 后端多步任务的后续步 prompt: 与首步同口径给完整工具表, 明确不许空承诺 reply. */
fun buildHttpNextStepPrompt(
    registry: ToolRegistry,
    userText: String,
    names: List<String>,
    history: List<String>,
): String = buildString {
    appendLine("你是手机助手氢Claw，正在执行多步任务。根据已完成步骤决定下一步，每次只输出一行合法 JSON。")
    appendLine("- 还有操作没做 -> {\"action\": \"<工具名>\", \"params\": {...}}")
    appendLine("- 全部完成 -> {\"action\": \"done\", \"params\": {\"summary\": \"一句话总结实际结果\"}}")
    appendLine("禁止空承诺：不要只回话说「我将…」，要动手就输出工具调用；禁止重复已成功执行的同一动作。")
    appendLine()
    appendLine(promptForNames(registry, names))
    appendLine("- done(summary:string) - 任务已完成时输出，结束任务")
    appendLine()
    append(USER_MARKER)
    append(userText.replace('\n', ' ').trim())
    appendLine()
    appendLine("已完成步骤:")
    history.forEachIndexed { i, h -> appendLine("${i + 1}. $h") }
    appendLine("请逐项核对用户指令：用户列出的每一项信息/操作是否都已在「已完成步骤」里出现真实结果？" +
        "只要还有一项没查（包括逗号/顿号并列的清单），就必须继续输出对应工具调用，不能提前 done；" +
        "全部齐了才输出 done，summary 用一句话概括真实结果，禁止编造或整段照抄原始输出。")
    append("你的下一步:")
}

data class ParsedAction(val action: String, val params: JSONObject)

/**
 * 从模型输出里提取 action JSON.
 * 不能用非贪婪正则: params 里的嵌套 {} 会在第一个 } 截断 (Python 版踩过);
 * 这里做括号平衡 + 字符串/转义跟踪.
 */
fun extractJsonObject(raw: String): JSONObject? {
    val start = raw.indexOf('{')
    if (start < 0) return null
    var depth = 0
    var inStr = false
    var esc = false
    for (i in start until raw.length) {
        val c = raw[i]
        if (inStr) {
            when {
                esc -> esc = false
                c == '\\' -> esc = true
                c == '"' -> inStr = false
            }
        } else {
            when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return try {
                            JSONObject(raw.substring(start, i + 1))
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }
        }
    }
    return null
}

fun parseActionOutput(raw: String): ParsedAction? {
    val obj = extractJsonObject(raw) ?: return null
    val action = obj.optString("action", "").trim()
    if (action.isEmpty()) return null
    val params = obj.optJSONObject("params") ?: JSONObject()
    return ParsedAction(action, params)
}

/* ==================== 5. 模型档位推荐 (按可用内存, v0.1.0) ==================== */

/**
 * 按本机可用内存推荐 GGUF 模型大小档位 — 对齐 Python 版 hclaw/llm.py recommend_model_size.
 * 经验规则: 权重文件 ≤ 可用内存的一半 (其余留给系统 / KV cache / 应用), 下限 600MB.
 * 例: 可用 6.5GB → 上限 3.2GB (3B~4B 级 Q4); 可用 4.5GB → 2.2GB (1.5B~2B 级); 可用 1.8GB → 900MB (0.5B 级).
 */
object ModelAdvisor {
    fun recommendedMaxMb(availMemMb: Int): Int = (availMemMb * 0.5).toInt().coerceAtLeast(600)

    fun tierLabel(maxMb: Int): String = when {
        maxMb < 1000 -> "0.5B 级"
        maxMb < 1900 -> "1.5B~2B 级"
        maxMb < 4000 -> "3B~4B 级"
        else -> "7B 级"
    }

    fun summary(availMemMb: Int): String {
        val max = recommendedMaxMb(availMemMb)
        return "本机可用内存 ${availMemMb}MB → 推荐模型文件 ≤ ${max}MB（${tierLabel(max)}）"
    }

    /** 单个 GGUF 文件是否适合当前内存. 返回 (是否适合, 说明). */
    fun verdict(fileBytes: Long, availMemMb: Int): Pair<Boolean, String> {
        val sizeMb = (fileBytes / 1024 / 1024).toInt()
        val max = recommendedMaxMb(availMemMb)
        return if (sizeMb <= max) true to "适合（${sizeMb}MB）"
        else false to "偏大（${sizeMb}MB > 推荐 ${max}MB，可能卡顿/被杀）"
    }
}
