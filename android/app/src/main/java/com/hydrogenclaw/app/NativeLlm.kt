package com.hydrogenclaw.app

import android.content.Context
import java.io.File
import java.io.InputStream

/**
 * 端侧原生推理后端 (v0.0.5 新增).
 *
 * 通过 JNI 调用打进 APK 的 libhclaw_llama.so (llama.cpp 静态编译产物):
 * GGUF 模型完全在手机本地加载、推理, 不联网、不依赖外部服务.
 * 仍实现统一的 LLM 接口, 与 OnnxLlm / HttpLlm 一样可插拔.
 */

/** v0.10.0 原生流式回调: JNI 每生成一个 token 片段调用一次 (在调用 nativeGenerateStream 的线程上). */
fun interface TokenSink {
    fun onToken(text: String)
}

/* ==================== 1. JNI 桥 (libhclaw_llama.so) ==================== */

object NativeEngine {
    init {
        System.loadLibrary("hclaw_llama")
    }

    /**
     * v0.18.0: 原生层崩溃日志路径（由 MainActivity 在启动时写好，供 JNI 崩溃信号处理器写盘）。
     * 见 llama_jni.cpp 的 crash_handler：SIGSEGV/SIGABRT 时把 "native-crash signal=…" 追加进这个文件，
     * 下次启动读出来 → 自动把 GPU 方案降回 CPU，避免用户"每次都崩"。
     */
    @Volatile
    var crashLogFile: String = ""

    /** JNI 回调：拿崩溃日志路径 */
    fun crashLogPath(): String = crashLogFile

    /** 读并消费上次原生崩溃记录（启动时调用一次）；没有则返回 null。 */
    fun consumeCrashLog(): String? = try {
        val f = java.io.File(crashLogFile)
        if (!f.isFile || f.length() == 0L) null
        else {
            val text = f.readText().trim().lineSequence().lastOrNull() ?: ""
            try { f.delete() } catch (_: Throwable) { }
            if (text.isBlank()) null else text.take(120)
        }
    } catch (_: Throwable) { null }

    /** 旧签名: 纯 CPU 推理 (向后兼容). */
    external fun nativeLoadModel(path: String, nCtx: Int, nThreads: Int): Long

    /**
     * v0.5.0 GPU/CPU 装配加载:
     *  @param backend "cpu" / "vulkan" (GPU, 通用 Vulkan 后端) / "auto"
     *  @param nGpuLayers -1 = 全部层卸载到 GPU; 0 = 不卸载
     */
    external fun nativeLoadModelEx(
        path: String, nCtx: Int, nThreads: Int, nGpuLayers: Int,
        backend: String, nBatch: Int, nUbatch: Int,
    ): Long

    external fun nativeFree(handle: Long)

    /** 同步生成: chat template(可选) -> 前向 -> 采样 (带 GBNF grammar 约束). 出错返回空串 (原因见 lastError). */
    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        grammar: String,
        maxTokens: Int,
        temperature: Float,
        useChatTemplate: Boolean,
    ): String

    /** v0.10.0 流式生成: 同样的参数, 每生成一个 token 片段回调 sink.onToken(片段); 返回完整文本. */
    external fun nativeGenerateStream(
        handle: Long,
        prompt: String,
        grammar: String,
        maxTokens: Int,
        temperature: Float,
        useChatTemplate: Boolean,
        sink: TokenSink,
    ): String

    external fun nativeLastError(): String

    /** 后端/CPU 特性信息, 例如 "llama.cpp · arm64-v8a · CPU+Vulkan". */
    external fun nativeBackendInfo(): String

    /** 已编译后端枚举到的设备列表, 每行: TYPE|NAME|DESC */
    external fun nativeDevices(): String

    /** 最近一次生成的计时统计: tokS=..;prefillMs=..;decodeMs=..;genTokens=..;backend=..;gpuLayers=.. */
    external fun nativeLastStats(handle: Long): String

    /** 请求中止当前生成 (下一 token 生效). */
    external fun nativeCancel(handle: Long)

    private data class Loaded(val path: String, val planKey: String, val handle: Long)
    private var loaded: Loaded? = null

    /** 最近一次加载是否发生 GPU→CPU 回退 (设置页展示用); null 表示没回退. */
    @Volatile var lastFallbackNote: String? = null

    private fun planKey(plan: GpuPlan): String =
        "${plan.backendPref}|ctx=${plan.nCtx}|th=${plan.nThreads}|gl=${plan.gpuLayers}|b=${plan.nBatch}|ub=${plan.nUbatch}"

    /** 按装配方案加载/复用模型. 配置变化 (路径/后端/上下文/GPU 层数/批大小) 会卸载重载. */
    @Synchronized
    fun ensureLoaded(path: String, plan: GpuPlan): Long {
        val key = planKey(plan)
        loaded?.let { if (it.path == path && it.planKey == key) return it.handle }
        if (loaded != null) {
            nativeFree(loaded!!.handle)
            loaded = null
        }
        val f = File(path)
        if (!f.isFile) throw RuntimeException("模型文件不存在: $path")
        val h = nativeLoadModelEx(
            path, plan.nCtx, plan.nThreads, plan.gpuLayers, plan.backendPref, plan.nBatch, plan.nUbatch
        )
        if (h == 0L) throw RuntimeException("本地模型加载失败: ${nativeLastError()}")
        loaded = Loaded(path, key, h)
        updateStatsFromNative(h)
        return h
    }

    /** 便捷重载: 纯 CPU. */
    @Synchronized
    fun ensureLoaded(path: String, nCtx: Int, nThreads: Int): Long =
        ensureLoaded(path, GpuPlan.cpuDefault().copy(nCtx = nCtx, nThreads = nThreads))

    @Synchronized
    fun unload() {
        loaded?.let { nativeFree(it.handle) }
        loaded = null
    }

    fun isLoaded(): Boolean = loaded != null

    fun loadedPathOrNull(): String? = loaded?.path

    /** 解析原生统计并写入 SystemStats (右下角悬浮指示读取). */
    fun updateStatsFromNative(handle: Long) {
        try {
            val raw = nativeLastStats(handle)
            if (raw.isBlank()) return
            val kv = raw.split(';').mapNotNull {
                val i = it.indexOf('=')
                if (i > 0) it.substring(0, i) to it.substring(i + 1) else null
            }.toMap()
            val tokS = kv["tokS"]?.toDoubleOrNull() ?: 0.0
            val decodeMs = kv["decodeMs"]?.toDoubleOrNull()?.toLong() ?: 0L
            val gen = kv["genTokens"]?.toIntOrNull() ?: 0
            val backend = kv["backend"] ?: "CPU"
            SystemStats.updateFromNative(tokS, backend, gen, decodeMs)
        } catch (_: Throwable) { }
    }

    /** 设备列表 (Vulkan/CPU ...), 每行 TYPE|NAME|DESC. */
    fun deviceList(): List<String> = try {
        nativeDevices().split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    } catch (_: Throwable) { emptyList() }

    fun hasVulkanDevice(): Boolean = deviceList().any {
        it.startsWith("GPU|") && it.contains("Vulkan", ignoreCase = true)
    }
}

/* ==================== 2. 本地模型后端 ==================== */

class NativeLlm(
    private val modelPath: String,
    /** GPU/CPU 装配方案 (v0.19.0); 默认 CPU, 设置里可选通用 Vulkan / 通用 OpenCL. */
    private val plan: GpuPlan = GpuPlan.cpuDefault(),
    private val maxTokens: Int = 160,
    private val temperature: Float = 0.0f,
    private val useGrammar: Boolean = true,
) : LLM {

    @Volatile
    var lastUsedGrammar: Boolean = false
        private set

    /** 是否已自动回退到 CPU (GPU 方案在本机加载失败). */
    @Volatile
    var fellBackToCpu: Boolean = false
        private set

    private fun ensureHandle(): Long {
        return try {
            val h = NativeEngine.ensureLoaded(modelPath, plan)
            if (plan.usesGpu) { NativeEngine.lastFallbackNote = null }
            h
        } catch (e: Exception) {
            if (!plan.usesGpu || fellBackToCpu) throw e
            // GPU 方案加载失败 (驱动不支持/显存不足): 自动回退 CPU, 保证还能用
            android.util.Log.w("HclawLlama", "GPU 方案加载失败，回退 CPU: ${e.message}")
            fellBackToCpu = true
            val cpu = plan.asCpu()
            NativeEngine.lastFallbackNote = "GPU 方案（${plan.label}）加载失败，已自动回退 CPU：${e.message?.take(120)}"
            SystemStats.updateFromNative(0.0, "CPU", 0, 0)
            NativeEngine.ensureLoaded(modelPath, cpu)
        }
    }

    override fun generate(prompt: String, grammar: String): String {
        val h = ensureHandle()
        lastUsedGrammar = useGrammar && grammar.isNotEmpty()
        val out = NativeEngine.nativeGenerate(
            h, prompt, if (useGrammar) grammar else "", maxTokens, temperature,
            true, // 按模型自带 chat template 包装 (Qwen/MiniCPM 等 instruct 模型必须)
        )
        NativeEngine.updateStatsFromNative(h)
        if (out.isEmpty()) {
            val err = NativeEngine.nativeLastError()
            if (err.isNotEmpty()) throw RuntimeException("本地模型推理失败: $err")
        }
        return out
    }

    /** 自由文本对话 (v0.2.0): 空 grammar = 不约束解码, 稍高温度让回话更自然. maxTokens 来自设置 (v0.10.0 可见可调). */
    override fun chat(prompt: String): String {
        val h = ensureHandle()
        lastUsedGrammar = false
        val out = NativeEngine.nativeGenerate(
            h, prompt, "", maxTokens, 0.7f,
            true, // 走模型自带 chat template (instruct 模型必须)
        )
        NativeEngine.updateStatsFromNative(h)
        if (out.isEmpty()) {
            val err = NativeEngine.nativeLastError()
            if (err.isNotEmpty()) throw RuntimeException("本地模型推理失败: $err")
        }
        return out
    }

    /** v0.10.0 真流式自由对话: 逐 token 回调 onDelta, 供对话气泡动态输出 + 实时 tok/s. */
    override fun chatStream(prompt: String, maxTokens: Int, onDelta: (String) -> Unit): String {
        val h = ensureHandle()
        lastUsedGrammar = false
        val out = NativeEngine.nativeGenerateStream(h, prompt, "", maxTokens, 0.7f, true,
            TokenSink { piece -> if (piece.isNotEmpty()) onDelta(piece) })
        NativeEngine.updateStatsFromNative(h)
        if (out.isEmpty()) {
            val err = NativeEngine.nativeLastError()
            if (err.isNotEmpty()) throw RuntimeException("本地模型推理失败: $err")
        }
        return out
    }

    /**
     * 长文本创作 (v0.6.2): 用更大的上下文 + token 预算, 不约束解码.
     * 上下文不足时按 maxTokens 临时重载模型到大 ctx (planKey 变化触发), 之后保持大 ctx
     * (普通对话也够用, 避免反复重载). 生成上限受 JNI 层 n_ctx 限制 (toks + max_out <= n_ctx-1).
     */
    override fun chatLong(prompt: String, maxTokens: Int): String {
        val needCtx = (maxTokens + 512).coerceAtLeast(2048)
        val h = try {
            if (needCtx > plan.nCtx) {
                val big = plan.copy(nCtx = needCtx)
                NativeEngine.ensureLoaded(modelPath, big)
            } else ensureHandle()
        } catch (e: Exception) {
            // 大 ctx 加载失败 (内存不足): 退回当前 plan, 用当前 ctx 能容纳的上限生成
            android.util.Log.w("HclawLlama", "长创作扩上下文失败，退回默认: ${e.message}")
            ensureHandle()
        }
        lastUsedGrammar = false
        val out = NativeEngine.nativeGenerate(h, prompt, "", maxTokens, 0.85f, true)
        NativeEngine.updateStatsFromNative(h)
        if (out.isEmpty()) {
            val err = NativeEngine.nativeLastError()
            if (err.isNotEmpty()) throw RuntimeException("本地模型推理失败: $err")
        }
        return out
    }

    override fun describe(): String =
        "native(${File(modelPath).name}, ${if (fellBackToCpu) "CPU 兜底" else plan.label}, grammar=${if (useGrammar) "on" else "off"})"
}

/* ==================== 3. 本地模型文件管理 ==================== */

object LocalModelStore {
    /** 应用私有目录 (adb 可 push 到外部 files 目录, 无需存储权限). */
    fun dirs(ctx: Context): List<File> = listOfNotNull(
        File(ctx.filesDir, "models"),
        ctx.getExternalFilesDir(null)?.let { File(it, "models") },
    )

    /** 扫描两处目录里的 .gguf 模型文件. */
    fun list(ctx: Context): List<File> =
        dirs(ctx).flatMap { d ->
            d.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".gguf") }?.toList() ?: emptyList()
        }.sortedBy { it.name.lowercase() }

    /** 把外部 InputStream (SAF 选中的文件) 拷进应用私有目录, 返回目标文件. */
    fun import(ctx: Context, displayName: String, input: InputStream, onProgress: (Long) -> Unit = {}): File {
        val safe = displayName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            .ifEmpty { "model.gguf" }
            .let { if (it.lowercase().endsWith(".gguf")) it else "$it.gguf" }
        val dir = File(ctx.filesDir, "models").apply { mkdirs() }
        val dst = File(dir, safe)
        val tmp = File(dir, "$safe.part")
        var total = 0L
        input.use { ins ->
            tmp.outputStream().use { outs ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    outs.write(buf, 0, n)
                    total += n
                    onProgress(total)
                }
            }
        }
        if (dst.exists()) dst.delete()
        if (!tmp.renameTo(dst)) throw RuntimeException("无法写入模型文件: ${dst.absolutePath}")
        return dst
    }

    fun humanSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.2f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format("%.0f MB", bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> String.format("%.0f KB", bytes / (1L shl 10).toDouble())
        else -> "$bytes B"
    }
}
