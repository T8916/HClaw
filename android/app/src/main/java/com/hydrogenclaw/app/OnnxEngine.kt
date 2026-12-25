package com.hydrogenclaw.app

import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.providers.NNAPIFlags
import android.os.Build
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.EnumSet

/**
 * ONNX Runtime 运行时探测 (v0.14.0): 这是「NPU 通用方案」的地基.
 *
 * 注意区分两件事（v0.12.0 的 NpuProfile 只做了第一件）：
 *  1. **硬件有没有 NPU** —— 按芯片型号识别（Hexagon / APU / Exynos NPU）；
 *  2. **有没有一条能落到它上面的软件通道** —— 本文件负责这个：onnxruntime 的
 *     `NNAPIExecutionProvider` 是否存在、能否真的建出会话。
 * GGUF/llama.cpp 没有第二条通道；ONNX 有 —— 这就是为什么这条路线叫「通用」。
 */
object OnnxRuntimeProbe {

    private var providersCache: List<String>? = null

    fun providers(): List<String> = providersCache ?: try {
        OrtEnvironment.getEnvironment()
        val set: EnumSet<OrtProvider> = OrtEnvironment.getAvailableProviders()
        set.map { it.name }.also { providersCache = it }
    } catch (t: Throwable) {
        android.util.Log.w("HclawOnnx", "ORT 运行时不可用: ${t.message}")
        providersCache = emptyList()
        emptyList()
    }

    fun available(): Boolean = providers().isNotEmpty()

    fun hasNnapi(): Boolean = providers().any { it.contains("NNAPI", ignoreCase = true) }

    /** NNAPI EP 从 Android 8.1 (API 27) 才有；更低版本只能 CPU。 */
    fun nnapiSupportedByDevice(): Boolean = Build.VERSION.SDK_INT >= 27

    data class Probe(
        val runtimeOk: Boolean,
        val providers: List<String>,
        val nnapi: Boolean,
        val nnapiDeviceOk: Boolean,
        val spec: NpuSpec?,
        val note: String,
    ) {
        val npuPathReady: Boolean get() = runtimeOk && nnapi && nnapiDeviceOk
    }

    fun probe(): Probe {
        val p = providers()
        val nnapi = p.any { it.contains("NNAPI", ignoreCase = true) }
        val devOk = nnapiSupportedByDevice()
        val spec = NpuProfile.spec()
        val note = when {
            p.isEmpty() -> "onnxruntime 未加载（APK 里缺 libonnxruntime.so），ONNX 后端不可用"
            !nnapi -> "onnxruntime 已加载，但本包不含 NNAPI EP（只有 ${p.joinToString("/")}）"
            !devOk -> "NNAPI 需要 Android 8.1+；本机 API ${Build.VERSION.SDK_INT} 太老，只能用 CPU"
            spec == null -> "运行时与 NNAPI EP 均在包内，但未识别本机 NPU 型号；ONNX 按 CPU 执行"
            else -> "NNAPI EP 在包内，本机 ${spec.unit}；动态 KV 生成实测 0 节点下沉，仅留作审计/对照，ONNX 按 CPU 执行"
        }
        return Probe(p.isNotEmpty(), p, nnapi, devOk, spec, note)
    }

    fun summaryLine(): String {
        val pr = probe()
        return when {
            !pr.runtimeOk -> "ONNX 运行时：不可用"
            pr.nnapi -> "ONNX 运行时：就绪 · CPU 执行（NNAPI EP 仅审计）"
            else -> "ONNX 运行时：就绪 · 仅 CPU"
        }
    }
}

/**
 * ONNX 自回归解码引擎 (v0.14.0).
 *
 * 支持两种图结构（本工程 13 档 ONNX 全属这两类，已用 ORT 1.32 在 PC 端逐档验证）：
 *  A. 带 KV cache 的标准 decoder：
 *     inputs  = input_ids, attention_mask, position_ids?, past_key_values.N.{key,value}
 *     outputs = logits, present.N.{key,value}
 *  B. merged decoder（transformers.js / Xenova 导出）：
 *     额外一个 `use_cache_branch`(bool)：首 token 传 false + 零长度 past，之后传 true。
 *
 * 明确不支持：beam search、外部稀疏 attention 的自定义图。遇到不认识的输入名直接报错，
 * 不"猜着喂"（猜错的表现是乱码或 native 崩溃，极难排查）。
 */
class OnnxEngine(
    private val dir: File,
    private val model: OnnxModel,
    private val preferNnapi: Boolean,
    private val threads: Int,
    private val maxCtx: Int = 1024,
    private val appCtx: android.content.Context? = null,
) {

    data class Stats(
        val provider: String,
        val prefillMs: Long,
        val decodeMs: Long,
        val promptTokens: Int,
        val genTokens: Int,
        val tokS: Double,
        val ctxUsed: Int,
        val stoppedBy: String,
    )

    /** 一张图的结构（与具体会话绑定）：建 feed、做预热审计都靠它。 */
    private data class Graph(
        val inputIdName: String,
        val maskName: String?,
        val posName: String?,
        val pastInputs: List<Pair<String, Pair<Long, Long>>>,   // input 名 -> (heads, headDim)
        val presentMap: Map<String, String>,                    // past 输入名 -> present 输出名
        val useCacheBranch: Boolean,
        val vocabSizeHint: Int,
        /** 输入里有 -1 轴（动态形状）。这是 NNAPI 沉不下去的头号原因。 */
        val dynamic: Boolean,
    )

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val tok: HfTokenizer
    private val cfg: OnnxModelFiles.Config
    private val graph: Graph

    /**
     * 拆分推理的 decode 会话（v0.17.0）。
     *
     * 为什么要拆：merged 导出把两条分支塞进一张带 `If` 的图，NNAPI 接不住（实测 0/574），
     * 于是天玑/骁龙上「NPU 死活不生效」；而同一模型的 `decoder_with_past_model*.onnx`
     * （无 If、单 token 输入）能沉 22~27 个节点。**审计早就量出这个差，却只拿它做探测**。
     * 现在真正用起来：prefill 仍走 merged 图（一次吃完整 prompt，CPU 上更快），
     * 之后每个 decode step 走 with_past 图 —— 那部分才正好是 NPU 能接的形态。
     *
     * [strict] = true 表示会话是用 `NNAPIFlags.CPU_DISABLED` 建出来并成功跑过一步的：
     * 那一步**不可能**在 CPU 上执行，是"真的在 NPU 上跑"的硬证据（不是"providers 里有 NNAPI"）。
     */
    private data class Split(
        val sess: OrtSession,
        val g: Graph,
        val label: String,
        val strict: Boolean,
    )

    private var split: Split? = null

    companion object {
        /**
         * 调试/自证开关：`--ei onnx_split 1` 强制启用拆分，即使本机没有厂商 NNAPI 后端。
         * 用途：在没有天玑/骁龙真机时，验证"prefill=merged + decode=with_past"这条通路本身是通的
         * （此时 UI 会照实标"CPU 参考实现"，不会被当成 NPU）。
         */
        @Volatile
        var forceSplit: Boolean = false
    }

    /** 拆分推理的状态描述（UI/日志用）。null = 没启用拆分。 */
    var splitLabel: String? = null
        private set

    val providerLabel: String

    /**
     * NNAPI 下沉审计结论（v0.15.1）。只在请求 NNAPI 时非空。
     * `delegation.nodeNpu == 0` 就是"这台机器 / 这张图根本没跑上 NPU"——界面必须照实说，不能因为
     * `providers` 里有 NNAPI 就宣称 NPU 生效。
     */
    val delegation: NnapiAudit.Verdict?

    private val inputIdName: String
    private val maskName: String?
    private val posName: String?
    private val pastInputs: List<Pair<String, Pair<Long, Long>>>   // input 名 -> (heads, headDim)
    private val presentMap: Map<String, String>                    // past 输入名 -> present 输出名
    private val useCacheBranch: Boolean
    private val vocabSizeHint: Int

    @Volatile
    var lastStats: Stats? = null
        private set

    @Volatile
    private var cancelled = false

    private var lastToken: Int = 0

    init {
        val onnx = File(dir, model.mainOnnx)
        if (!onnx.isFile) throw RuntimeException("缺少模型图：${onnx.absolutePath}")
        val c = OnnxModelFiles.read(dir)
        cfg = c
        tok = HfTokenizer.load(File(dir, "tokenizer.json"), c)

        val wantNnapi = preferNnapi && OnnxRuntimeProbe.hasNnapi() && OnnxRuntimeProbe.nnapiSupportedByDevice()
        var pickedSess: OrtSession? = null
        var pickedGraph: Graph? = null
        var label = "CPU"
        var audit: NnapiAudit.Verdict? = null

        if (wantNnapi) {
            // 配置阶梯：先把上次量出来的最优配置排前面（命中缓存就不再重复量），其余按固定顺序兜底。
            val cached = appCtx?.let { NnapiAudit.cached(it, model.id) }
            val order = ArrayList<NnapiAudit.Cfg>(4)
            cached?.let { v -> NnapiAudit.CFGS.firstOrNull { it.key == v.cfgKey }?.let { order.add(it) } }
            NnapiAudit.CFGS.forEach { cand -> if (order.none { it.key == cand.key }) order.add(cand) }

            // 大模型建会话很贵（>1.2GB 的最多试 2 组），小的就全试一遍。
            val maxAttempts = if (model.totalBytes > 1_200_000_000L) 2 else NnapiAudit.CFGS.size

            // 上次已经量过"一个节点都沉不下去"（或压根没跑出 profiling）：直接 CPU，
            // 不再白建 4 次会话 —— 真机上每次 5~20 秒，就是用户说的"每次都要等 20 多秒才开始跑"。
            if (cached != null && !cached.ok && cached.attempts > 0) {
                label = "CPU（NNAPI 未接管任何节点）"
                audit = cached
                android.util.Log.i("HclawOnnx", "沿用上次审计：${cached.line()}")
            } else {
            // v0.18.1: scanOps 是整文件扫描（Qwen2.5-1.5B q4f16 的 merged 图 ~1.5GB，扫一遍 10+ 秒）。
            // 以前它放在缓存判断**之前** → 明明结论早就缓存了，每次还要白扫十几秒才开始跑模型（9500s 实测 15s）。
            // 现在只在真的需要重新审计时才扫。
            val riskyOps = NnapiAudit.scanOps(onnx)
            val profDir = appCtx?.cacheDir ?: dir

            var attempts = 0
            var bestNpu = 0
            var bestTotal = 0
            var anyTotal = 0
            var bestCfg = order.first()
            var lastError = ""
            var measured = false
            var dynamicShapes = false
            var mergedGraph = false
            var fp16Graph = false   // v0.18.3: 图输入里有 FLOAT16 → fp16 导出图（ORT NNAPI EP 一律不接受）

            for (cand in order) {
                if (attempts >= maxAttempts) break
                attempts++
                val prof = File(profDir, "nnapi-audit-${model.id}-$attempts.json")
                val so = baseOptions(verbose = true)
                try { so.enableProfiling(prof.absolutePath) } catch (_: Throwable) { }
                val sess = try {
                    // 刻意不开 CPU_DISABLED：开了就等于要求"整图都可下沉"，真实 LLM 图必然建不出会话。
                    if (cand.flags != null) so.addNnapi(cand.flags) else so.addNnapi()
                    env.createSession(onnx.absolutePath, so)
                } catch (t: Throwable) {
                    lastError = (t.message ?: t.javaClass.simpleName).take(80)
                    android.util.Log.w("HclawOnnx", "NNAPI 配置 ${cand.key} 建会话失败：$lastError")
                    try { prof.delete() } catch (_: Throwable) { }
                    continue
                }
                val g = try {
                    readGraph(sess)
                } catch (t: Throwable) {
                    lastError = "读图失败：${(t.message ?: "").take(60)}"
                    try { sess.close() } catch (_: Throwable) { }
                    try { prof.delete() } catch (_: Throwable) { }
                    continue
                }

                if (g.dynamic) dynamicShapes = true
                if (g.useCacheBranch) mergedGraph = true
                if (!fp16Graph) {
                    fp16Graph = try {
                        sess.inputInfo.values.any { (it.info as? TensorInfo)?.type == OnnxJavaType.FLOAT16 } ||
                            sess.outputInfo.values.any { (it.info as? TensorInfo)?.type == OnnxJavaType.FLOAT16 }
                    } catch (_: Throwable) { false }
                }

                val reuse = cached != null && cached.cfgKey == cand.key && cached.nodeTotal > 0
                val counts: Pair<Int, Int> = if (reuse) {
                    // 命中缓存：不重复量（省一次前向）；但 profiling 必须关掉，否则每次推理都写盘。
                    try { sess.endProfiling() } catch (_: Throwable) { }
                    NnapiAudit.cleanProfiles(prof)
                    cached!!.nodeNpu to cached.nodeTotal
                } else {
                    val m = try {
                        warmup(sess, g)
                        val reported = try { sess.endProfiling() } catch (_: Throwable) { null }
                        // ORT 真正写的是 `<prefix>_<ts>.json`，必须按 endProfiling() 的返回值去找
                        val pf = NnapiAudit.profileFile(prof, reported)
                        android.util.Log.i(
                            "HclawOnnx",
                            "profiling 文件=${pf?.absolutePath ?: "无"} 大小=${pf?.length() ?: 0} 回报=${reported ?: "null"}"
                        )
                        if (pf == null) 0 to 0 else NnapiAudit.countProfile(pf)
                    } catch (t: Throwable) {
                        lastError = "预热失败：${(t.message ?: "").take(60)}"
                        android.util.Log.w("HclawOnnx", "预热失败：${t.message}")
                        try { sess.endProfiling() } catch (_: Throwable) { }
                        0 to 0
                    } finally {
                        NnapiAudit.cleanProfiles(prof)
                    }
                    if (m.second > 0) measured = true
                    m
                }

                if (counts.second > 0) anyTotal = counts.second
                if (counts.first > bestNpu) {
                    bestNpu = counts.first
                    bestTotal = counts.second
                    bestCfg = cand
                }
                if (counts.first > 0) {
                    pickedSess = sess
                    pickedGraph = g
                    android.util.Log.i(
                        "HclawOnnx",
                        "NNAPI 下沉 ${counts.first}/${counts.second} 节点 · 配置 ${cand.key}（${cand.label}）"
                    )
                    break
                }
                // 0 下沉：这个会话没价值（还占内存），关掉继续试下一组。
                android.util.Log.w("HclawOnnx", "NNAPI 配置 ${cand.key} 下沉 0/${counts.second} 节点")
                try { sess.close() } catch (_: Throwable) { }
            }

            label = if (pickedSess != null) "NNAPI（$bestNpu/$bestTotal 节点在 NPU）"
            else "CPU（NNAPI 未接管任何节点）"

            // 一组都没沉下去时，做一次「静态形状探测」：把 symbolic dim 钉死再量。
            // 这是把「为什么没上 NPU」从猜测变成结论的唯一办法：
            //   · 静态下能沉 → 卡点是动态 KV 长度（ORT NNAPI 只吃静态形状子图）；
            //   · 静态下也沉不下去 → 卡点是算子/量化格式被驱动拒绝。
            var staticNpu = 0
            var staticTotal = 0
            var altNpu = 0
            var altTotal = 0
            if (bestNpu <= 0 && measured) {
                // ① 先量「非 merged KV 图」的上限：控制流是不是那堵墙，这一步给答案。
                val alt = altKvGraph()
                if (alt != null) {
                    val cap = capabilityProbe(alt, profDir)
                    altNpu = cap.first
                    altTotal = cap.second
                }
                // ② 再把 symbolic dim 钉死量一次：形状是不是第二堵墙。
                // 钉形状只在「没有 If」的图上才有意义 —— merged 图本来就 0，钉了也是 0，说明不了形状问题。
                val probe = staticProbe(alt ?: onnx, profDir)
                staticNpu = probe.first
                staticTotal = probe.second
                android.util.Log.i(
                    "HclawOnnx",
                    "静态形状探测 -> $staticNpu/$staticTotal 节点；非 merged 能力探测 -> $altNpu/$altTotal 节点"
                )
            }

            // v0.18.3: 这档 onnx-community 的 fp16 导出图 IO 是 fp32（内部 fp16），光看 inputInfo 类型判不出来 →
            // 仓库里 quant == "fp16" 的档直接认作 fp16 图。
            val fp16Model = fp16Graph || model.quant.equals("fp16", ignoreCase = true)
            val v = NnapiAudit.Verdict(
                modelId = model.id,
                cfgKey = bestCfg.key,
                cfgLabel = bestCfg.label,
                nodeNpu = bestNpu,
                nodeTotal = if (bestNpu > 0) bestTotal else anyTotal,
                attempts = attempts,
                unsupported = riskyOps,
                note = NnapiAudit.explain(
                    riskyOps, bestNpu, if (bestNpu > 0) bestTotal else anyTotal, attempts, lastError,
                    dynamicShapes, mergedGraph, staticNpu, staticTotal, altNpu, altTotal, fp16Model
                ),
                staticNpu = staticNpu,
                staticTotal = staticTotal,
                merged = mergedGraph,
                altNpu = altNpu,
                altTotal = altTotal,
                fp16Graph = fp16Model,
            )
            audit = v
            // v0.18.0: 以前只有 `measured`（profiling 里数到了节点）才落盘，
            // 真机上 profiling 文件偶尔拿不到 → 结论不保存 → 每次新建会话都重跑整套 NNAPI 阶梯（5~20 秒）。
            // 只要真的尝试过（attempts>0）就把结论记下来：下次直接 CPU，不再重复等。
            if (appCtx != null && attempts > 0) NnapiAudit.save(appCtx, v)
            android.util.Log.i("HclawOnnx", "NNAPI 审计 model=${model.id} -> ${v.line()} · 尝试=$attempts")
            }   // ← end of "没有可用缓存结论" 分支
        } else if (preferNnapi) {
            label = "CPU（本机无 NNAPI 通道）"
        }

        // ---- v0.17.0 prefill/decode 拆分：把"审计结论"变成"真的用上" ----
        // 触发条件就是审计给出的那句话：merged 图 0 个节点，非 merged 图 >0 个节点。
        // 但**必须**先有厂商 NNAPI 后端（NeuroPilot / QNN），否则 NNAPI 本身就是 AOSP 的 CPU
        // 参考实现 —— 拆过去只会更慢，还把 "CPU" 说成 "NPU"。没有后端就老实跳过。
        audit?.let { v ->
            val vd = NnapiVendor.detect()
            if (v.nodeNpu <= 0 && v.altNpu > 0 && (vd.found || forceSplit)) {
                altKvGraph()?.let { alt ->
                    val profDir = appCtx?.cacheDir ?: dir
                    val strict = buildDecodeSession(alt, profDir, strictNpu = true, npuReal = vd.found)
                    val relaxed = strict ?: buildDecodeSession(alt, profDir, strictNpu = false, npuReal = vd.found)
                    if (relaxed != null) {
                        split = relaxed
                        splitLabel = relaxed.label
                        label = "NNAPI 拆分（decode ${relaxed.label}）"
                        android.util.Log.i(
                            "HclawOnnx",
                            "启用拆分推理：prefill=merged(${model.mainOnnx})，decode=${alt.name} · ${relaxed.label}"
                        )
                    } else {
                        android.util.Log.w("HclawOnnx", "拆分推理建会话失败，保持 $label")
                    }
                }
            } else if (v.nodeNpu <= 0 && v.altNpu > 0 && !vd.found) {
                android.util.Log.i(
                    "HclawOnnx",
                    "跳过拆分推理：未找到厂商 NNAPI 后端（本机 NNAPI = AOSP CPU 参考实现），拆过去只会更慢"
                )
            } else {
                // 审计本来就没给出口（例如全图能下沉），保持单会话最省内存。
            }
        }

        session = pickedSess ?: env.createSession(onnx.absolutePath, baseOptions())
        graph = pickedGraph ?: readGraph(session)
        providerLabel = label
        delegation = audit

        inputIdName = graph.inputIdName
        maskName = graph.maskName
        posName = graph.posName
        pastInputs = graph.pastInputs
        presentMap = graph.presentMap
        useCacheBranch = graph.useCacheBranch
        vocabSizeHint = graph.vocabSizeHint

        android.util.Log.i(
            "HclawOnnx",
            "会话就绪 model=${model.id} provider=$providerLabel inputs=${session.inputInfo.size} past=${pastInputs.size} " +
                "present=${presentMap.size} branch=$useCacheBranch vocab=$vocabSizeHint"
        )
        // v0.18.3: 把图输入的符号维度名列出来 —— staticProbe 钉维度全靠这些名字，名对不上就钉了个寂寞。
        try {
            val shapes = session.inputInfo.entries.take(6).joinToString(" | ") { (k, v) ->
                val ti = v.info as? TensorInfo
                val sh = ti?.shape?.joinToString(",") { d -> if (d < 0L) "?" else d.toString() } ?: "?"
                "$k=[$sh]:${ti?.type?.name?.take(3)}"
            }
            android.util.Log.i("HclawOnnx", "输入形状 model=${model.id} $shapes")
            val outTypes = session.outputInfo.entries.take(4).joinToString(" | ") { (k, v) ->
                val ti = v.info as? TensorInfo
                "$k:${ti?.type?.name?.take(3)}"
            }
            android.util.Log.i("HclawOnnx", "输出类型 model=${model.id} $outTypes")
        } catch (_: Throwable) {
        }
    }

    /**
     * 建 decode 专用会话（v0.17.0）：非 merged 的 `decoder_with_past` 图 + NNAPI。
     *
     * [strictNpu] 时加 `NNAPIFlags.CPU_DISABLED`：ORT 会拒绝把接不住的节点留在 CPU，
     * 于是"会话建得出来 + 一步跑得通"就等价于"**整张图真的在那个 NNAPI 设备上执行**"。
     * 这是本工程里唯一一条不靠猜的 NPU 证据（profiling 只能证明"某个时刻沉了 N 个节点"）。
     *
     * 内存：双会话 = 双份权重。>900MB 的模型不开，避免中端机被 LMK 杀掉。
     */
    private fun buildDecodeSession(f: File, profDir: File, strictNpu: Boolean, npuReal: Boolean): Split? {
        if (model.totalBytes > 900_000_000L) return null
        var s: OrtSession? = null
        return try {
            val so = baseOptions()
            val flags = EnumSet.of(NNAPIFlags.USE_FP16)
            if (strictNpu) flags.add(NNAPIFlags.CPU_DISABLED)
            try { so.addNnapi(flags) } catch (_: Throwable) { so.addNnapi() }
            s = env.createSession(f.absolutePath, so)
            val g = readGraph(s)
            warmup(s, g)   // 1 token 冒烟：建得出来不等于跑得动
            // 只有"厂商后端存在 + CPU_DISABLED 通过"才能说"全图在 NPU"；
            // 否则 NNAPI 自己就是 CPU 参考实现，说成 NPU 就是骗人。
            val lbl = when {
                strictNpu && npuReal -> "全图在 ${NnapiVendor.detect().npuName()}（CPU_DISABLED 通过）"
                strictNpu -> "全图在 NNAPI（本机无厂商后端，实为 CPU 参考实现）"
                else -> "部分节点在 NNAPI"
            }
            android.util.Log.i("HclawOnnx", "decode 会话就绪 ${f.name} · $lbl")
            Split(s, g, lbl, strictNpu && npuReal)
        } catch (t: Throwable) {
            android.util.Log.w(
                "HclawOnnx",
                "decode 会话(${if (strictNpu) "CPU_DISABLED" else "普通 NNAPI"}) 建/跑失败：" +
                    (t.message ?: t.javaClass.simpleName).take(160)
            )
            try { s?.close() } catch (_: Throwable) { }
            null
        }
    }

    /**
     * 找同目录里的「非 merged KV 图」（`decoder_with_past_model*.onnx`）。
     *
     * merged 导出（`*_merged_*.onnx`）用 `If` + `use_cache_branch` 把两条分支塞进一张图，
     * 实测（模拟器 Android 15 / ORT 1.32）merged 图 NNAPI 一个节点都拿不到（0/574），
     * 换成非 merged 的 `decoder_with_past_model_quantized.onnx` 立刻能沉 27/695 —— 控制流就是那堵墙。
     *
     * **只用它做「能力探测」，不用它跑推理**：带 KV cache 的非 merged 图一次只能吃 1 个 token
     * （input_ids 形状是 `[batch, 1]`），拿它做 prefill 就得逐 token 前向，长 prompt 会明显变慢；
     * merged 图的"无缓存分支"才能一次吃完整个 prompt。要真正切过去，得做成 prefill/decode 双会话。
     */
    private fun altKvGraph(): File? {
        val altNames = listOf(
            "decoder_with_past_model_quantized.onnx",
            "decoder_with_past_model.onnx",
            "decoder_with_past_model_fp16.onnx",
        )
        return altNames.asSequence()
            .map { File(File(dir, "onnx"), it) }
            .firstOrNull { it.isFile && it.length() > 1024 }
    }

    /**
     * 能力探测：用非 merged KV 图建一次会话，量 NNAPI 能接走多少节点。
     * 这是「这台机器的 NNAPI 到底有没有用」的上限值 —— merged 图上是 0，换图后才是真实水平。
     */
    private fun capabilityProbe(alt: File, profDir: File): Pair<Int, Int> {
        val prof = File(profDir, "nnapi-cap-${model.id}.json")
        var sess: OrtSession? = null
        var res: OrtSession.Result? = null
        val self = ArrayList<OnnxTensor>(4)
        return try {
            val so = baseOptions(verbose = true)
            try { so.enableProfiling(prof.absolutePath) } catch (_: Throwable) { }
            try {
                so.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.USE_NCHW))
            } catch (_: Throwable) {
                so.addNnapi()
            }
            val s = env.createSession(alt.absolutePath, so)
            sess = s
            val g = readGraph(s)
            val feed = HashMap<String, OnnxTensor>(8 + g.pastInputs.size)
            longs(longArrayOf(1, 1), longArrayOf(1L)).also { self.add(it); feed[g.inputIdName] = it }
            g.maskName?.let { name ->
                longs(longArrayOf(1, 1), longArrayOf(1L)).also { self.add(it); feed[name] = it }
            }
            g.posName?.let { name ->
                longs(longArrayOf(1, 1), longArrayOf(0L)).also { self.add(it); feed[name] = it }
            }
            g.pastInputs.forEach { (name, hd) ->
                OnnxTensor.createTensor(env, FloatBuffer.allocate(0), longArrayOf(1, hd.first, 0, hd.second))
                    .also { self.add(it); feed[name] = it }
            }
            res = s.run(feed)
            val reported = try { s.endProfiling() } catch (_: Throwable) { null }
            val pf = NnapiAudit.profileFile(prof, reported)
            val counts = if (pf == null) 0 to 0 else NnapiAudit.countProfile(pf)
            android.util.Log.i("HclawOnnx", "能力探测[${alt.name}] -> ${counts.first}/${counts.second} 节点")
            counts
        } catch (t: Throwable) {
            android.util.Log.w("HclawOnnx", "能力探测失败：${(t.message ?: t.javaClass.simpleName).take(160)}")
            0 to 0
        } finally {
            self.forEach { try { it.close() } catch (_: Throwable) { } }
            try { res?.close() } catch (_: Throwable) { }
            try { sess?.close() } catch (_: Throwable) { }
            NnapiAudit.cleanProfiles(prof)
        }
    }

    /** 读一张图的输入/输出结构（不跑推理），供建 feed 与审计预热共用。 */
    private fun readGraph(sess: OrtSession): Graph {
        val inputs: Map<String, NodeInfo> = sess.inputInfo
        val idName = inputs.keys.firstOrNull { it == "input_ids" || it.endsWith("input_ids") }
            ?: throw RuntimeException("图里找不到 input_ids，输入只有：${inputs.keys.joinToString("、")}")
        val mask = inputs.keys.firstOrNull { it == "attention_mask" || it.endsWith("attention_mask") }
        val pos = inputs.keys.firstOrNull { it == "position_ids" || it.endsWith("position_ids") }
        val branch = inputs.keys.any { it == "use_cache_branch" }

        val past = ArrayList<Pair<String, Pair<Long, Long>>>()
        inputs.forEach { (name, info) ->
            val isPast = name.startsWith("past_key_values") || name.startsWith("past.")
            if (!isPast) return@forEach
            val shape = (info.info as? TensorInfo)?.shape ?: longArrayOf(1, 2, -1, 64)
            val heads = if (shape.size >= 4 && shape[1] > 0) shape[1] else 2
            val dim = if (shape.size >= 4 && shape[3] > 0) shape[3] else 64
            past.add(name to (heads to dim))
        }

        val outs: Set<String> = sess.outputInfo.keys
        val map = LinkedHashMap<String, String>()
        past.forEach { (inName, _) ->
            val guess = inName.replace("past_key_values", "present").replace("past.", "present.")
            if (outs.contains(guess)) map[inName] = guess
        }

        val logitsShape = (sess.outputInfo["logits"]?.info as? TensorInfo)?.shape
        val vocab = if (logitsShape != null && logitsShape.size == 3 && logitsShape[2] > 0) logitsShape[2].toInt() else 0
        val dynamic = inputs.values.any { info ->
            val sh = (info.info as? TensorInfo)?.shape ?: return@any false
            sh.any { it < 0 }
        }
        return Graph(idName, mask, pos, past, map, branch, vocab, dynamic)
    }

    /**
     * 审计用的最小前向：1 token、零长度 past。只为了让 profiling 记下一批**真实执行**的节点，
     * 不看输出、不改任何状态（`lastToken` / `lastStats` 都不碰）。
     */
    private fun warmup(sess: OrtSession, g: Graph) {
        val self = ArrayList<OnnxTensor>(4 + g.pastInputs.size)
        val feed = HashMap<String, OnnxTensor>(8 + g.pastInputs.size)
        var res: OrtSession.Result? = null
        try {
            val idT = longs(longArrayOf(1, 1), longArrayOf(1L))
            self.add(idT); feed[g.inputIdName] = idT
            g.maskName?.let { name ->
                val t = longs(longArrayOf(1, 1), longArrayOf(1L)); self.add(t); feed[name] = t
            }
            g.posName?.let { name ->
                val t = longs(longArrayOf(1, 1), longArrayOf(0L)); self.add(t); feed[name] = t
            }
            g.pastInputs.forEach { (name, hd) ->
                val t = OnnxTensor.createTensor(env, FloatBuffer.allocate(0), longArrayOf(1, hd.first, 0, hd.second))
                self.add(t); feed[name] = t
            }
            if (g.useCacheBranch) {
                val b = bool(false); self.add(b); feed["use_cache_branch"] = b
            }
            res = sess.run(feed)
        } finally {
            self.forEach { try { it.close() } catch (_: Throwable) { } }
            try { res?.close() } catch (_: Throwable) { }
        }
    }

    /**
     * v0.18.3: [verbose] = true 时把 ORT 日志级别拉到 VERBOSE（只给审计/排障会话用）。
     * ORT 在 Android 上经 `__android_log_print` 打到 logcat（tag = onnxruntime），
     * 里面会写清楚 NNAPI EP 的每个决策：目标设备、有效 feature level、
     * 「number of partitions supported by NNAPI: N」「Node supported: [false] Operator type: [MatMul]…」。
     * 普通会话保持 WARNING，避免刷屏拖慢建会话。
     */
    private fun baseOptions(verbose: Boolean = false): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(threads.coerceIn(1, 8))
        if (verbose) {
            try {
                setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_VERBOSE)
                setSessionLogVerbosityLevel(1)
            } catch (_: Throwable) {
            }
        } else {
            setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING)
        }
    }

    /**
     * 静态形状探测（v0.15.2）：把图里的 symbolic dim 全部钉成具体值，再量一次 NNAPI 下沉。
     *
     * **为什么这一步是「修复联发科 NPU 不生效」的关键**：动态形状图上，NNAPI EP 一个节点都拿不到，
     * 于是"到底是形状挡着，还是芯片/驱动挡着"永远说不清。钉死形状后：
     *   · 能沉 → 证明通道与 flags 都没问题，唯一瓶颈是 KV 长度动态（现有 13 档模型全是这种导出）；
     *   · 还是沉不下去 → 证明是算子/量化格式不支持（比如 4bit 的 MatMulNBits），换档才有意义。
     * 探测本身只用 1 个 token，跑完即关会话，不参与正常推理。
     *
     * **merged 图必须测两遍**：这类导出里 `If` 的两个分支会被一起做形状推导，
     * 只钉 past=1（走缓存分支）会和另一条分支的形状冲突，实测直接报
     * `MatMul [ShapeInferenceError] Incompatible dimensions`。所以先测「无缓存」形态
     * （past=0、mask=1、use_cache_branch=false），形状自洽；不理想再测「有缓存」形态。
     */
    private fun staticProbe(onnx: File, profDir: File): Pair<Int, Int> {
        val a = staticProbeOnce(onnx, profDir, "nocache", pastLen = 0, maskLen = 1, useCache = false)
        if (a.first > 0) return a
        val b = staticProbeOnce(onnx, profDir, "cache", pastLen = 1, maskLen = 2, useCache = true)
        return if (b.first > a.first) b else a
    }

    /** 静态探测的一次尝试：把 symbolic dim 钉死 + 喂与钉值完全一致的最小形状。 */
    private fun staticProbeOnce(
        onnx: File,
        profDir: File,
        tag: String,
        pastLen: Long,
        maskLen: Long,
        useCache: Boolean,
    ): Pair<Int, Int> {
        val prof = File(profDir, "nnapi-static-$tag-${model.id}.json")
        var sess: OrtSession? = null
        var res: OrtSession.Result? = null
        val self = ArrayList<OnnxTensor>(6)
        return try {
            val so = baseOptions(verbose = true)
            try { so.enableProfiling(prof.absolutePath) } catch (_: Throwable) { }
            try {
                so.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.USE_NCHW))
            } catch (_: Throwable) {
                so.addNnapi()
            }
            val dims = listOf(
                "batch_size" to 1L,
                "sequence_length" to 1L,
                "attention_mask_sequence_length" to maskLen,
                "total_sequence_length" to maskLen,
                "past_sequence_length" to pastLen,
                // v0.18.4: onnx-community 的 Qwen 导出把 attention_mask / present 的第二维命名成这个表达式
                // （从 fp32 模型字节里实测读出：batch_size / sequence_length / past_sequence_length / "past_sequence_length + 1"）。
                // 以前没钉它 → attention_mask 一直是符号维度，静态探测测了个寂寞。
                "past_sequence_length + 1" to maskLen,
            )
            dims.forEach { (k, v) -> try { so.setSymbolicDimensionValue(k, v) } catch (_: Throwable) { } }
            val s = env.createSession(onnx.absolutePath, so)
            sess = s
            val g = readGraph(s)
            val feed = HashMap<String, OnnxTensor>(8 + g.pastInputs.size)
            longs(longArrayOf(1, 1), longArrayOf(1L)).also { self.add(it); feed[g.inputIdName] = it }
            g.maskName?.let { name ->
                longs(longArrayOf(1, maskLen), LongArray(maskLen.toInt()) { 1L })
                    .also { self.add(it); feed[name] = it }
            }
            g.posName?.let { name ->
                longs(longArrayOf(1, 1), longArrayOf(0L)).also { self.add(it); feed[name] = it }
            }
            g.pastInputs.forEach { (name, hd) ->
                val buf = FloatBuffer.allocate((hd.first * hd.second * pastLen).toInt())
                OnnxTensor.createTensor(env, buf, longArrayOf(1, hd.first, pastLen, hd.second))
                    .also { self.add(it); feed[name] = it }
            }
            if (g.useCacheBranch) {
                bool(useCache).also { self.add(it); feed["use_cache_branch"] = it }
            }
            res = s.run(feed)
            val reported = try { s.endProfiling() } catch (_: Throwable) { null }
            val pf = NnapiAudit.profileFile(prof, reported)
            val counts = if (pf == null) 0 to 0 else NnapiAudit.countProfile(pf)
            android.util.Log.i(
                "HclawOnnx",
                "静态探测[$tag] past=$pastLen mask=$maskLen -> ${counts.first}/${counts.second} 节点（文件=${pf?.length() ?: 0}B）"
            )
            counts
        } catch (t: Throwable) {
            android.util.Log.w("HclawOnnx", "静态探测[$tag] 失败：${(t.message ?: t.javaClass.simpleName).take(160)}")
            0 to 0
        } finally {
            self.forEach { try { it.close() } catch (_: Throwable) { } }
            try { res?.close() } catch (_: Throwable) { }
            try { sess?.close() } catch (_: Throwable) { }
            NnapiAudit.cleanProfiles(prof)
        }
    }

    fun cancel() { cancelled = true }

    val tokenizer: HfTokenizer get() = tok
    val contextLimit: Int get() = minOf(maxCtx, cfg.maxPositions.coerceAtLeast(256))

    fun describe(): String =
        "${model.name} · $providerLabel · ${cfg.hiddenLayers}层/${cfg.numKvHeads}kv头 · ctx≤$contextLimit" +
            (splitLabel?.let { " · decode:$it" } ?: "")

    /**
     * 生成回复（阻塞，请放后台线程）。
     * @param prompt 已按模板拼好的完整文本（[OnnxChatTemplate.render]）
     */
    fun generate(
        prompt: String,
        maxTokens: Int,
        temperature: Float = 0.7f,
        onDelta: ((String) -> Unit)? = null,
    ): String {
        cancelled = false
        val idsIn = tok.encode(prompt)
        if (idsIn.isEmpty()) throw RuntimeException("输入被分词成空（tokenizer 与模板不匹配？）")
        var ids = idsIn
        val budget = minOf(maxTokens.coerceAtLeast(1), contextLimit - 8)
        if (ids.size > budget - 8) ids = ids.subList(ids.size - (budget - 8), ids.size)

        val stops = HashSet<Int>()
        OnnxChatTemplate.stops(model.template).forEach { s ->
            tok.encode(s).takeIf { it.size == 1 }?.let { stops.add(it[0]) }
        }
        stops.addAll(cfg.eosIds)

        var pos = 0
        val out = StringBuilder()
        var prefillMs = 0L
        var decodeMs = 0L
        var generated = 0
        var stoppedBy = "max_tokens"
        // 生成过程中用于重复惩罚 / 3-gram 阻断 / 退化检测的窗口（v0.16.1）
        val recent = ArrayList<Int>(256)
        var sameStreak = 0
        // 跨 token 的 UTF-8 字节暂存（汉字会被 byte-level BPE 切成多段）
        val pending = java.io.ByteArrayOutputStream(8)
        val decodeStart = System.currentTimeMillis()
        // v0.18.0 推理型模型（DeepSeek-R1 / QwQ / Qwen3 等）会先吐出思考段再给答案。
        // 两件事必须同时做：① 思考段不能进气泡；② 思考烧掉的 token 数要补给答案预算
        // （否则思考用完 200 token，答案被截断 → 用户看到"没逻辑、不完整"）。
        val reasoningModel = Regex("deepseek|qwq|qwen3|r1", RegexOption.IGNORE_CASE).containsMatchIn(model.id)
        var answerStarted = !reasoningModel
        val thinkBuf = StringBuilder()
        var extraBudget = 0
        var thinkTokens = 0

        // ORT Java 的 Result.close() 会关掉它持有的所有张量；所以 past 的生命周期必须由 Result 管，
        // 不能"取出张量自己 close" —— 那样下一步喂进去的就是已释放的内存。
        var hold: OrtSession.Result? = null
        try {
            for (step in 0 until 100000) {
                if (step >= budget + extraBudget) break
                if (cancelled) { stoppedBy = "cancelled"; break }
                val chunk = if (step == 0) ids else listOf(lastToken)
                if (pos + chunk.size > contextLimit) { stoppedBy = "ctx_full"; break }

                // v0.17.0: prefill 走 merged 图（一次吃完整 prompt），decode 走 with_past 图（NNAPI 能接）。
                val sp = split
                val dec = step > 0 && sp != null
                val runSess = if (dec) sp!!.sess else session
                val rg = if (dec) sp!!.g else graph

                val self = ArrayList<OnnxTensor>(4 + (if (step == 0) rg.pastInputs.size else 0))
                val feed = HashMap<String, OnnxTensor>(8 + rg.pastInputs.size)
                var newRes: OrtSession.Result? = null
                try {
                    val idT = longs(longArrayOf(1, chunk.size.toLong()), chunk.map { it.toLong() }.toLongArray())
                    self.add(idT); feed[rg.inputIdName] = idT
                    rg.maskName?.let { name ->
                        val mask = LongArray(pos + chunk.size) { 1L }
                        val t = longs(longArrayOf(1, mask.size.toLong()), mask)
                        self.add(t); feed[name] = t
                    }
                    rg.posName?.let { name ->
                        val p = LongArray(chunk.size) { (pos + it).toLong() }
                        val t = longs(longArrayOf(1, p.size.toLong()), p)
                        self.add(t); feed[name] = t
                    }
                    if (step == 0) {
                        rg.pastInputs.forEach { (name, hd) ->
                            val t = OnnxTensor.createTensor(env, FloatBuffer.allocate(0), longArrayOf(1, hd.first, 0, hd.second))
                            self.add(t); feed[name] = t
                        }
                    } else {
                        val h = hold ?: throw RuntimeException("KV cache 丢失（第 $step 步）")
                        // 输入名是 past_key_values.N.key，输出名是 present.N.key —— 必须按映射取，
                        // 直接 h.get(inName) 会查不到（Result 只按输出名索引），表现为 "Missing Input: past_..."
                        rg.presentMap.forEach { (inName, outName) ->
                            h.get(outName).ifPresent { v -> feed[inName] = v as OnnxTensor }
                        }
                    }
                    if (rg.useCacheBranch) {
                        val b = bool(step > 0)
                        self.add(b); feed["use_cache_branch"] = b
                    }

                    val t0 = System.currentTimeMillis()
                    newRes = runSess.run(feed)
                    val took = System.currentTimeMillis() - t0
                    if (step == 0) prefillMs = took else decodeMs += took

                    val logits = newRes.get("logits").orElse(null) as? OnnxTensor
                        ?: throw RuntimeException("图没有 logits 输出，输出：${runSess.outputInfo.keys.joinToString("、")}")
                    val next = pickNext(logits, lastToken, temperature, recent)
                    generated++
                    pos += chunk.size
                    lastToken = next

                    if (next in stops) {
                        stoppedBy = "stop_token"
                        newRes.close(); newRes = null
                        break
                    }
                    // v0.16.1: 逐 token 解 UTF-8 会把跨 token 的汉字字节丢掉（只剩乱码/空串）。
                    // 改成"累积字节 → 只吐完整前缀"，尾部半截留到下一个 token。
                    pending.write(tok.tokenBytes(next))
                    val (txt, rest) = tok.decodeUtf8Prefix(pending.toByteArray())
                    pending.reset()
                    if (rest.isNotEmpty()) pending.write(rest)
                    if (txt.isNotEmpty()) {
                        if (answerStarted) {
                            out.append(txt)
                            onDelta?.invoke(txt)
                        } else {
                            // 思考段暂存：看见 answer 标记前不回调 UI，避免把推理过程显示成回复
                            thinkBuf.append(txt)
                            val marks = arrayOf("\\n", "</think>", "<｜end▁of▁answer｜>", "<｜end▁of▁thinking｜>")
                            var hit = -1
                            var hitLen = 0
                            for (m in marks) {
                                val i = thinkBuf.indexOf(m)
                                if (i >= 0 && (hit < 0 || i < hit)) { hit = i; hitLen = m.length }
                            }
                            if (hit >= 0) {
                                answerStarted = true
                                thinkTokens = generated
                                val cap = contextLimit - pos - 8 - budget
                                if (cap > 0) extraBudget = minOf(thinkTokens, cap)
                                var tail = thinkBuf.substring(hit + hitLen)
                                thinkBuf.setLength(0)
                                while (true) {
                                    val t = tail.trimStart()
                                    if (t.startsWith("\\n")) tail = t.substring(2) else { tail = t; break }
                                }
                                if (tail.isNotEmpty()) { out.append(tail); onDelta?.invoke(tail) }
                                android.util.Log.i(
                                    "HclawOnnx",
                                    "reasoning: answer started at step $step (think=$thinkTokens tok, budget +$extraBudget)"
                                )
                            } else if (thinkBuf.length >= 16 && !thinkBuf.contains('\\') && !thinkBuf.contains('<')) {
                                // 不像思考段 → 按普通模型正常输出
                                answerStarted = true
                                out.append(thinkBuf)
                                onDelta?.invoke(thinkBuf.toString())
                                thinkBuf.setLength(0)
                            }
                        }
                    }

                    // v0.16.1 退化检测：字面意义上"抽风"的两种形态都要早停，
                    // 不能让它把 200 个 token 的预算全烧在复读上（3.6 tok/s 机器上那是 55 秒）。
                    recent.add(next)
                    if (recent.size > 256) recent.removeAt(0)
                    val n = recent.size
                    if (n >= 2 && next == recent[n - 2]) sameStreak++ else sameStreak = 1
                    val window = if (n >= 24) recent.subList(n - 24, n).toHashSet().size else 99
                    if (sameStreak >= 6 || (n >= 32 && window <= 3)) {
                        stoppedBy = "degenerate"
                        android.util.Log.w(
                            "HclawOnnx",
                            "检测到输出退化（连续=$sameStreak，近24token唯一=$window），提前停止"
                        )
                        newRes.close(); newRes = null
                        break
                    }

                    // 旧的 Result（内含上一步 present）这时才能放掉
                    hold?.close()
                    hold = newRes
                    newRes = null
                } finally {
                    self.forEach { try { it.close() } catch (_: Throwable) { } }
                    try { newRes?.close() } catch (_: Throwable) { }
                }
                if (out.length > 4000) { stoppedBy = "length_guard"; break }
            }
        } finally {
            try { hold?.close() } catch (_: Throwable) { }
        }

        val totalMs = System.currentTimeMillis() - decodeStart
        if (reasoningModel && !answerStarted) {
            android.util.Log.i("HclawOnnx", "reasoning: only thinking produced ($thinkTokens tok, no answer marker before budget end)")
        }
        // 尾部残留（比如最后半个字符）兜底吐出，别静默丢掉
        if (pending.size() > 0) {
            val tail = String(pending.toByteArray(), Charsets.UTF_8).replace("\uFFFD", "")
            if (tail.isNotEmpty()) out.append(tail)
        }
        val tokS = if (generated > 1 && decodeMs > 0) (generated - 1) * 1000.0 / decodeMs
        else if (totalMs > 0) generated * 1000.0 / totalMs else 0.0
        lastStats = Stats(providerLabel, prefillMs, decodeMs, ids.size, generated, tokS, pos, stoppedBy)
        SystemStats.updateFromNative(
            tokS, if (providerLabel.startsWith("NNAPI")) "NPU·NNAPI" else "CPU", generated, decodeMs
        )
        android.util.Log.i(
            "HclawOnnx",
            "生成完成 model=${model.id} gen=$generated tok/s=${String.format(java.util.Locale.US, "%.2f", tokS)} " +
                "prefill=${prefillMs}ms decode=${decodeMs}ms stop=$stoppedBy ctx=$pos provider=$providerLabel"
        )
        return OnnxChatTemplate.clean(out.toString())
    }

    /**
     * v0.18.1: 反射拿 OnnxTensor 的私有 native getBuffer()——它返回的是指向 native 张量内存的**直读** ByteBuffer
     * （ORT 的公开 getByteBuffer()/getFloatBuffer() 都会再 allocate 一份 Java 堆拷贝，所以没法直接用来读大张量）。
     */
    private val ortGetBuffer: java.lang.reflect.Method? by lazy {
        try {
            ai.onnxruntime.OnnxTensor::class.java.getDeclaredMethod("getBuffer").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * v0.18.1: 只读 logits [1, seq, vocab] 的**最后一个位置**（预测下一个 token 的那一行）。
     *
     * 旧实现 `logits.floatBuffer` 会把整个 [1, seq, vocab] 拷进 Java 堆：
     * 9500s 实机 prompt 783 token × vocab 151936 × 4B = 475,863,568 B → 超过 384MB 堆上限 →
     * `java.lang.OutOfMemoryError: Failed to allocate a 475863568 byte allocation` 直接闪退
     * （logcat crash buffer 里的 FATAL EXCEPTION: OnnxEngine.pickNext:927 → generate:812）。
     * 现在：优先走 native 直读视图（零拷贝），只取 vocab 个 float（~0.6MB heap）；
     * 反射不可用时才退回拷贝，并在拷贝前挡掉超大张量，给可读的错误而不是 OOM 崩溃。
     */
    private fun readLastLogits(logits: OnnxTensor, seq: Int, vocab: Int): FloatArray {
        val base = (seq - 1).toLong() * vocab
        val out = FloatArray(vocab)
        val m = ortGetBuffer
        if (m != null) {
            try {
                val bb = m.invoke(logits) as? java.nio.ByteBuffer
                if (bb != null) {
                    val fb = bb.order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
                    fb.position(base.toInt())
                    fb.get(out)
                    return out
                }
            } catch (t: Throwable) {
                android.util.Log.w("HclawOnnx", "native getBuffer 直读失败，退回拷贝：${t.message}")
            }
        }
        val total = seq.toLong() * vocab
        if (total > 32_000_000L) {
            throw RuntimeException("logits 张量过大（${seq}×${vocab}=${total} floats），拒绝整块拷进 Java 堆（会 OOM）")
        }
        val buf: FloatBuffer = logits.floatBuffer
        val b = base.toInt()
        for (i in 0 until vocab) out[i] = buf.get(b + i)
        return out
    }

    private fun pickNext(logits: OnnxTensor, prev: Int, temperature: Float, recent: List<Int>): Int {
        val shape = (logits.info as? TensorInfo)?.shape
        val vocab = if (shape != null && shape.size == 3 && shape[2] > 0) shape[2].toInt() else vocabSizeHint
        val seq = if (shape != null && shape.size == 3 && shape[1] > 0) shape[1].toInt() else 1
        if (vocab <= 0) throw RuntimeException("读不出 logits 维度（shape=${shape?.joinToString(",")}）")
        val scores = readLastLogits(logits, seq, vocab)

        // v0.16.1 重复惩罚：按窗口内**出现次数**扣分。
        // 旧实现只罚「上一个 token」-1.2 —— 压不住 `不 → 、 → 不 → 、` 这种两拍循环，
        // 于是 200 个 token 全在复读，看起来像"抽风"。
        if (recent.isNotEmpty()) {
            val counts = HashMap<Int, Int>(recent.size * 2)
            recent.forEach { if (it in 0 until vocab) counts[it] = (counts[it] ?: 0) + 1 }
            counts.forEach { (id, c) ->
                scores[id] -= (0.45f + 0.25f * (c - 1)).coerceAtMost(2.2f)
            }
        }
        // no-repeat 3-gram：同一对前驱 token 后面再出现同一个后继时直接禁掉。
        // 这是小模型最有效的防复读手段（比纯温度/纯频次惩罚都硬）。
        if (recent.size >= 3) {
            val a = recent[recent.size - 3]
            val b = recent[recent.size - 2]
            var blocked = 0
            for (i in 2 until recent.size) {
                if (recent[i - 2] == a && recent[i - 1] == b) {
                    val nxt = recent.getOrNull(i) ?: continue
                    if (nxt in 0 until vocab && scores[nxt] > -1e8f) {
                        scores[nxt] = -1e9f
                        blocked++
                    }
                }
            }
            // 极端情况（词表极小 / 一直重复同一段）全被禁掉时放弃这一层，别把分布清空
            if (blocked > 0 && blocked >= vocab / 2) {
                for (i in 0 until vocab) if (scores[i] <= -1e8f) scores[i] = -1e4f
            }
        }

        if (temperature <= 0.01f) {
            var best = 0
            var bestV = -Float.MAX_VALUE
            for (i in 0 until vocab) {
                val v = scores[i]
                if (v > bestV) { bestV = v; best = i }
            }
            return best
        }

        val k = 40.coerceAtMost(vocab)
        val idx = (0 until vocab).sortedByDescending { scores[it] }.take(k)
        val max = scores[idx[0]]
        val probs = DoubleArray(idx.size)
        var sum = 0.0
        idx.forEachIndexed { i, id ->
            val p = Math.exp(((scores[id] - max) / temperature).toDouble())
            probs[i] = p
            sum += p
        }
        var r = Math.random() * sum
        for (i in idx.indices) {
            r -= probs[i]
            if (r <= 0) return idx[i]
        }
        return idx.last()
    }

    private fun longs(shape: LongArray, data: LongArray): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)

    private fun bool(v: Boolean): OnnxTensor = try {
        OnnxTensor.createTensor(env, booleanArrayOf(v))
    } catch (_: Throwable) {
        val b = java.nio.ByteBuffer.allocateDirect(1)
        b.put(0, if (v) 1 else 0)
        OnnxTensor.createTensor(env, b, longArrayOf(1), ai.onnxruntime.OnnxJavaType.BOOL)
    }

    fun close() {
        try { session.close() } catch (_: Throwable) { }
        try { split?.sess?.close() } catch (_: Throwable) { }
        split = null
        splitLabel = null
    }
}

/** 已加载引擎的复用池：切换对话时不要每次重建会话（0.5B 建会话要 1~3 秒）。 */
object OnnxPool {
    private data class Loaded(val key: String, val engine: OnnxEngine)

    private var loaded: Loaded? = null

    @Volatile
    var lastError: String? = null

    fun keyOf(model: OnnxModel, preferNnapi: Boolean, threads: Int, ctx: Int) =
        "${model.id}|${preferNnapi}|th=$threads|ctx=$ctx"

    @Synchronized
    fun ensure(ctx: android.content.Context, model: OnnxModel, preferNnapi: Boolean, threads: Int, maxCtx: Int): OnnxEngine {
        val key = keyOf(model, preferNnapi, threads, maxCtx)
        loaded?.let { if (it.key == key) return it.engine }
        loaded?.engine?.close()
        loaded = null
        val engine = OnnxEngine(OnnxModels.dir(ctx, model), model, preferNnapi, threads, maxCtx, ctx.applicationContext)
        loaded = Loaded(key, engine)
        lastError = null
        return engine
    }

    @Synchronized
    fun unload() {
        loaded?.engine?.close()
        loaded = null
    }

    fun currentLabel(): String? = loaded?.engine?.describe()

    /** 当前会话的 NNAPI 下沉结论（没加载 / 没用 NNAPI 时为 null）。 */
    fun lastVerdict(): NnapiAudit.Verdict? = loaded?.engine?.delegation

    /** 拆分推理状态（v0.17.0）：null = 没启用；字符串 = decode 会话的 NPU 证据。 */
    fun currentSplit(): String? = loaded?.engine?.splitLabel
}
