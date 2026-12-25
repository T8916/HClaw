package com.hydrogenclaw.app

import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.EnumSet

/**
 * NNAPI 下沉审计 + 配置阶梯（v0.15.1）
 *
 * **为什么需要这个文件**：会话建在 NNAPI EP 上 ≠ 有节点真的跑在 NPU 上。
 * ORT 的 NNAPI EP 会把驱动接不住的节点留在 CPU —— 会话照样创建成功、`providers` 照样列出 NNAPI，
 * 于是界面上写着"NNAPI 已启用"，实测却 100% 在 CPU 上跑。天玑（NeuroPilot NNAPI）上这极其常见：
 *  1. 4bit 权重（`MatMulNBits`）NNAPI 没有对应算子 → 整条 transformer 回 CPU；
 *  2. 驱动只接 **FP16** 或 **int8(QDQ)** + **静态形状**（动态 batch / 动态 KV 长度直接拒）；
 *  3. `USE_NCHW` 这类 flag 会改变驱动的 `GetCapabilities` 判断，不同厂商结果不同
 *     —— 同一张图在骁龙上 FP16 能沉，在天玑上可能只有 FP16+NCHW 能沉，反之亦然。
 *
 * **做法**（不猜、只量）：打开 ORT profiling，跑一次极小的前向（1 token），
 * 用真实的执行记录数节点 —— 每条 Node 事件带 `args.provider`，含 `Nnapi` 的就是真下沉。
 * 对几组 NNAPI flag 逐组实测，选沉得最多的那组；一组都沉不下去就退回 CPU，并把原因写清楚。
 */

object NnapiAudit {

    /** 一组 NNAPI flag。`flags == null` 表示 `addNnapi()` 不指定任何 flag。 */
    data class Cfg(val key: String, val label: String, val flags: EnumSet<NNAPIFlags>?)

    /**
     * 配置阶梯，顺序即尝试顺序。
     * **不开 CPU_DISABLED**：一开就等于要求"整图必须都能下沉"，任何一张真实 LLM 图都建不出会话，
     * 那不是"用上 NPU"，那是"把模型跑挂"。
     */
    val CFGS: List<Cfg> = listOf(
        Cfg("fp16_nchw", "FP16 + NCHW", EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.USE_NCHW)),
        Cfg("fp16", "FP16", EnumSet.of(NNAPIFlags.USE_FP16)),
        Cfg("plain", "默认", null),
        Cfg("nchw", "NCHW", EnumSet.of(NNAPIFlags.USE_NCHW)),
    )

    /** 审计结论。`nodeNpu == 0` 表示"这张图在这台机器上根本没跑上 NPU"。 */
    data class Verdict(
        val modelId: String,
        val cfgKey: String,
        val cfgLabel: String,
        val nodeNpu: Int,
        val nodeTotal: Int,
        val attempts: Int,
        val unsupported: List<String>,
        val note: String,
        /** 静态形状探测结果（把 symbolic dim 钉死再量一次）。0 表示静态下也沉不下去。 */
        val staticNpu: Int = 0,
        val staticTotal: Int = 0,
        /** 图里带 `use_cache_branch`（merged 导出，内含 If 控制流）。 */
        val merged: Boolean = false,
        /** 同模型「非 merged KV 图」上的下沉能力上限（证明控制流是不是墙）。 */
        val altNpu: Int = 0,
        val altTotal: Int = 0,
        /** v0.18.3: 模型的图输入里有 FLOAT16 —— 即 fp16 导出图。ORT 的 NNAPI EP 对此一律判不支持。 */
        val fp16Graph: Boolean = false,
    ) {
        val ok: Boolean get() = nodeNpu > 0
        val ratio: Int get() = if (nodeTotal <= 0) 0 else nodeNpu * 100 / nodeTotal

        fun line(): String = when {
            nodeTotal <= 0 -> "NPU 下沉：未测出（profiling 没有节点记录）"
            ok -> "NPU 下沉：$nodeNpu/$nodeTotal 节点（$ratio% · $cfgLabel）"
            altTotal > 0 && altNpu > 0 ->
                "NPU 下沉：merged 图 0/$nodeTotal；非 merged 图 $altNpu/$altTotal（${altNpu * 100 / altTotal}%）—— 控制流是硬墙，拆掉后也只剩个位数"
            staticNpu > 0 ->
                "NPU 下沉：动态图 0/$nodeTotal 节点；静态形状试测 $staticNpu/$staticTotal —— 挡路的是动态 KV，不是 flag"
            else -> "NPU 下沉：0/$nodeTotal 节点（试了 $attempts 组配置都接不住，实际全在 CPU）"
        }
    }

    /*
     * 静态形状探测用的 dim 名（实现在 OnnxEngine.staticProbeOnce）：
     * transformers.js / Xenova 导出的 decoder 用 `batch_size` / `sequence_length` /
     * `attention_mask_sequence_length` / `past_sequence_length`（已核对 distilgpt2 的 ONNX），
     * 名字对不上不会报错（ORT 只记一条 warning），所以实现里多写几个别名一起钉。
     */

    private const val PREFS = "hclaw_prefs"
    private const val PREFIX = "onnx_nnapi_audit"

    /** 排障开关：真机抓 profiling 原文时临时置 true（默认 false，正常使用会把文件删掉）。 */
    private const val KEEP_PROFILE_FOR_DEBUG = false

    fun cached(ctx: Context, modelId: String): Verdict? = try {
        val raw = ctx.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("$PREFIX:$modelId", null)
        if (raw.isNullOrBlank()) null else {
            val o = JSONObject(raw)
            Verdict(
                modelId = modelId,
                cfgKey = o.optString("cfgKey"),
                cfgLabel = o.optString("cfgLabel"),
                nodeNpu = o.optInt("nodeNpu"),
                nodeTotal = o.optInt("nodeTotal"),
                attempts = o.optInt("attempts"),
                unsupported = (o.optJSONArray("unsupported")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }
                } ?: emptyList()),
                note = o.optString("note"),
                staticNpu = o.optInt("staticNpu"),
                staticTotal = o.optInt("staticTotal"),
                merged = o.optBoolean("merged", false),
                altNpu = o.optInt("altNpu"),
                altTotal = o.optInt("altTotal"),
                fp16Graph = o.optBoolean("fp16Graph", false),
            )
        }
    } catch (t: Throwable) {
        null
    }

    fun save(ctx: Context, v: Verdict) {
        try {
            val o = JSONObject()
                .put("cfgKey", v.cfgKey)
                .put("cfgLabel", v.cfgLabel)
                .put("nodeNpu", v.nodeNpu)
                .put("nodeTotal", v.nodeTotal)
                .put("attempts", v.attempts)
                .put("unsupported", org.json.JSONArray(v.unsupported))
                .put("note", v.note)
                .put("staticNpu", v.staticNpu)
                .put("staticTotal", v.staticTotal)
                .put("merged", v.merged)
                .put("altNpu", v.altNpu)
                .put("altTotal", v.altTotal)
                .put("fp16Graph", v.fp16Graph)
            ctx.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString("$PREFIX:${v.modelId}", o.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    fun forget(ctx: Context, modelId: String) {
        try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove("$PREFIX:$modelId").apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 定位真正的 profiling 文件。ORT 的 `EnableProfiling(prefix)` 收的是**前缀**，
     * 真正落盘的是 `<prefix>_<timestamp>.json`（C API 会把这个路径回给 `endProfiling()`）。
     * 只按前缀读会读到一个不存在的文件 → 节点数恒为 0，看起来像"审计失效"。
     */
    fun profileFile(prefix: File, reported: String?): File? {
        if (!reported.isNullOrBlank()) {
            val f = File(reported)
            if (f.isFile && f.length() > 2) return f
        }
        val parent = prefix.parentFile ?: return null
        val cands = parent.listFiles { f -> f.isFile && f.name.startsWith(prefix.name) && f.name.endsWith(".json") }
        return cands?.maxByOrNull { it.lastModified() }?.takeIf { it.length() > 2 }
    }

    /** 清掉本次审计产生的所有 profiling 文件（前缀匹配），别把缓存目录塞满。 */
    fun cleanProfiles(prefix: File) {
        if (KEEP_PROFILE_FOR_DEBUG) return
        try {
            prefix.parentFile?.listFiles { f -> f.isFile && f.name.startsWith(prefix.name) }?.forEach {
                try { it.delete() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 从 ORT profiling 的 JSON 里数节点。
     *
     * **格式踩坑（v0.15.1 实测）**：ORT 写出来的是**顶层 JSON 数组**（`[ {...}, {...} ]`），
     * 不是 `{"traceEvents":[...]}` 那种 Chrome 包壳；字段还带空格（`"cat" : "Node"`）。
     * 早先按 `JSONObject` + `cat=="Node"` 解析 → 必然解析失败、节点数恒 0，
     * 看起来像"审计没生效"，其实是把 2.8MB 的有效记录读废了。
     *
     * **性能踩坑**：用 `"cat"\s*:\s*"Node"[\s\S]{0,600}?"provider"...` 这种惰性正则扫 2.8MB 要 20+ 秒
     * （回溯太狠）。改成 indexOf 单遍扫描，同一份文件 <100ms。
     *
     * @return (真正落在 NNAPI 上的节点数, 总节点数)
     */
    fun countProfile(file: File): Pair<Int, Int> = try {
        if (!file.isFile || file.length() <= 2) 0 to 0
        else {
            val text = file.readText()
            var total = 0
            var npu = 0
            var i = text.indexOf("\"cat\"")
            while (i >= 0) {
                val colon = text.indexOf(':', i)
                var next = i + 5
                if (colon > 0) {
                    val vStart = text.indexOf('"', colon)
                    val vEnd = if (vStart > 0) text.indexOf('"', vStart + 1) else -1
                    val isNode = vEnd == vStart + 5 && vStart > 0 &&
                        text.regionMatches(vStart + 1, "Node", 0, 4)
                    if (isNode) {
                        total++
                        // provider 在同一个事件的 args 里，几百字符内
                        val pIdx = text.indexOf("\"provider\"", i)
                        if (pIdx > 0 && pIdx - i < 900) {
                            val pc = text.indexOf(':', pIdx)
                            val ps = if (pc > 0) text.indexOf('"', pc) else -1
                            val pe = if (ps > 0) text.indexOf('"', ps + 1) else -1
                            if (pe > ps) {
                                if (text.substring(ps + 1, pe).contains("nnapi", ignoreCase = true)) npu++
                            }
                        }
                    }
                    next = maxOf(next, colon + 1)
                }
                i = text.indexOf("\"cat\"", next)
            }
            if (total <= 0) 0 to 0 else npu to total
        }
    } catch (_: Throwable) {
        0 to 0
    }

    /** 这些算子在 NNAPI 上没有对应实现（或驱动普遍不支持），出现即意味着大片图回 CPU。 */
    private val RISKY_OPS = listOf(
        "MatMulNBits",                     // 4bit 权重：NNAPI 完全没有这个算子
        "GroupQueryAttention",             // ORT 融合的 GQA（多半在 contrib，NNAPI 不认）
        "MultiHeadAttention",
        "RotaryEmbedding",
        "SimplifiedLayerNormalization",
        "SkipSimplifiedLayerNormalization",
        "DynamicQuantizeLinear",
        "MatMulIntegerToFloat",
        "QAttention",
    )

    /**
     * 扫模型文件里出现的"风险算子名"。ONNX 是 protobuf，`op_type` 是明文字符串，
     * 所以直接按字节找就够了（不引 onnx protobuf 解析器，省 3MB 包体）。
     * 说明：字符串出现在文件里不等于一定被用到，但作为"为什么沉不下去"的解释已足够准。
     */
    fun scanOps(file: File): List<String> {
        if (!file.isFile) return emptyList()
        val hits = LinkedHashSet<String>()
        // v0.18.1: 4MB 块 + 复用同一数组（以前 2MB 块每块都 copy 一次 carry 再 new 一个 chunk，1.5GB 文件跑 10+ 秒）
        val CH = 4 * 1024 * 1024
        val buf = ByteArray(CH + 64)
        var carry = 0
        try {
            file.inputStream().use { ins ->
                while (true) {
                    val n = ins.read(buf, carry, CH)
                    if (n <= 0) break
                    val total = carry + n
                    val s = String(buf, 0, total, Charsets.ISO_8859_1)
                    for (needle in RISKY_OPS) if (s.contains(needle)) hits.add(needle)
                    if (hits.size >= RISKY_OPS.size) break
                    carry = minOf(64, total)
                    System.arraycopy(buf, total - carry, buf, 0, carry)
                }
            }
        } catch (_: Throwable) {
        }
        return hits.toList()
    }

    /**
     * 把"0 下沉"翻译成人能直接照做的话。
     * 用户要的是"为什么没上 NPU、怎么才能上"，不是"已启用 NNAPI"这种自我安慰。
     */
    fun explain(
        unsupported: List<String>,
        nodeNpu: Int,
        nodeTotal: Int,
        attempts: Int,
        lastError: String,
        dynamicShapes: Boolean = false,
        merged: Boolean = false,
        staticNpu: Int = 0,
        staticTotal: Int = 0,
        altNpu: Int = 0,
        altTotal: Int = 0,
        fp16Graph: Boolean = false,
    ): String {
        if (nodeTotal <= 0) {
            return if (lastError.isNotBlank()) "NNAPI 会话建起来了但没跑出 profiling（$lastError），按未生效处理"
            else "NNAPI 会话建起来了却没有节点记录，按未生效处理"
        }
        if (nodeNpu > 0) {
            val pct = nodeNpu * 100 / nodeTotal
            return buildString {
                append("真下沉 $nodeNpu/$nodeTotal 节点（$pct%）")
                if (nodeNpu < nodeTotal) {
                    append("；其余在 CPU。")
                    if (unsupported.contains("MatMulNBits")) {
                        append("图里是 4bit（MatMulNBits），这部分 NNAPI 永远接不住。")
                    }
                    append("想要更高比例就换 int8(QDQ) 档。")
                }
            }
        }
        return buildString {
            append("试了 $attempts 组 NNAPI 配置，没有任何节点被 NNAPI 接走 —— 这张图在你这台机器上就是纯 CPU。")
            if (altTotal > 0) {
                val pct = altNpu * 100 / altTotal
                append("\n实测拆解（同一份权重、同一台设备）：")
                append("\n· merged 图（带 If 控制流）：0/$nodeTotal 节点")
                append("\n· 非 merged KV 图（去掉 If）：$altNpu/$altTotal 节点（$pct%）")
                if (staticTotal > 0) {
                    append("\n· 再把 symbolic dim 钉死（batch=1、seq=1、past=0/1）：$staticNpu/$staticTotal 节点" +
                        "（静态图上 ORT 会先做常量折叠，节点总数变少，所以看绝对数字不要看比例）")
                }
                append("\n结论：**merged 的控制流是硬墙**（它把整图挡在外面），拆掉之后 NNAPI 也只接下二十来个节点 —— " +
                    "仍然是 int8 动态量化（DynamicQuantizeLinear + MatMulInteger）和成片的 Reshape/Transpose/Slice/Split，" +
                    "NNAPI 的算子表里没有对应实现，无法连成可下沉的子图。")
                append("\n这条路（ORT + NNAPI）对 LLM decoder 的实际上限就是这么高，换档/换 flag/开开发者选项都改不了。" +
                    "真要吃 NPU 得走厂商自己的 LLM 运行时（天玑是 NeuroPilot，高通是 QNN/Genie），那是另一条集成路线。")
            } else if (staticTotal > 0 && staticNpu > 0) {
                append("\n实测定位：把形状钉死（batch=1、seq=1、past=0、mask=1）后，NNAPI 接走了 ${staticNpu}/${staticTotal} 个节点。" +
                    "说明通道是通的、flags 也没问题，**卡点是动态 KV 长度**：ORT 的 NNAPI EP 只把静态形状的子图交给驱动。")
                if (merged) {
                    append("\n另外这张图是 merged 导出（带 `use_cache_branch`，内部是 If 控制流），控制流本身也会挡下沉。")
                }
                append("\n实测：钉死形状的会话里 NNAPI 分区是被 NeuroPilot 真执行了的（不只是规划阶段能接）；但钉死形状的会话只认那一个形状，" +
                    "每生成一个 token 都得重建会话（2GB 级 fp32 模型建一次 ~30 秒），动态导出的图没法直接拿来生成。")
                append("\n可选动作：仓库 17 档 ONNX 全是动态导出，换档没有用；要上 NPU 得用静态形状导出的图（固定窗口、每步整窗重算，速度未实测）。")
            } else if (fp16Graph && staticTotal > 0) {
                // v0.18.3: 真机抓到 ORT verbose 日志后的定论（天玑 9500s / MT8799 / Android 17，ORT 1.32.0）：
                //   [V: base_op_builder.cc:109 HasSupportedInputOutputsImpl] [Gather] Input type: [10] is not supported for now
                //   [V: base_op_builder.cc:70 operator()] Dynamic shape is not supported for now, for input:input_ids
                //   [V: binary_op_builder.cc:196] Pow only supports fp32 inputs, actual input type, Input type 1: 10, Input type 2: 10
                // 即：NNAPI 驱动本身好的（最小 ADD 模型在 mtk-neuron_shim 上能编译执行），是 ORT 的 NNAPI EP 不接 fp16 图。
                append("\n静态形状也试过了（钉死 batch/seq/past 后重测）：仍然 ${staticNpu}/${staticTotal} 个节点。")
                append("\n真因（已抓到 ORT 的 VERBOSE 日志）：**ORT 的 NNAPI EP 不接受 fp16 导出的 ONNX 图**。")
                append("\n它要求 ONNX 图本身按 fp32 走（再靠 USE_FP16 标志让驱动内部用半精度跑）；fp16 图里凡是 fp16 输入的节点一律被拒，" +
                    "实测日志：`[Gather] Input type: [10] is not supported for now`、`Pow only supports fp32 inputs, actual input type 1: 10`、" +
                    "`[ReduceMean]/[Sqrt] Input type: [10] is not supported`。和驱动、flag、形状都无关。")
                append("\n结论：ORT + NNAPI 这条路上，fp16 档（包括刚才加的 3 档）永远沉不下去 —— 换 flag/换档都没用。")
                append("\n可选动作：① 用 fp32 导出的 ONNX 图再测（仓库目前没有这一档）；② 天玑真要吃 NPU 得走厂商自己的 LLM 运行时（NeuroPilot / Genie），那是另一条集成路线。")
            } else if (staticTotal > 0) {
                append("\n静态形状也试过了（钉死 batch/seq/past 后重测）：仍然 ${staticNpu}/${staticTotal} 个节点。" +
                    "那就不是形状问题，而是**算子/量化格式不被驱动接受**。")
                if (unsupported.contains("MatMulNBits")) {
                    append("\n图里是 4bit（MatMulNBits），NNAPI 没有这个算子 —— 这一项就足以让整条 transformer 回 CPU。换 int8(QDQ) 档再测。")
                } else if (unsupported.isNotEmpty()) {
                    append("\n图里的 ${unsupported.take(3).joinToString("、")} 在 NNAPI 上没有对应实现（或驱动未声明支持）。")
                } else {
                    append("\n图的算子看起来不特殊，那更像是驱动侧拒绝：跑 `adb logcat -s NeuroPilot NNAPI` 看具体原因。")
                }
            } else if (fp16Graph) {
                append("\n主因：**ORT 的 NNAPI EP 不接 fp16 导出的 ONNX 图**（它只吃 fp32 图内部再转半精度）；" +
                    "另外这张图还是动态形状（past/seq 轴是 -1），ORT 的 NNAPI EP 也只接静态形状子图。两个条件一起把整图挡在 CPU。")
            } else if (dynamicShapes) {
                append("\n主因：**模型是动态形状**（past / seq 轴是 -1）。ORT 的 NNAPI EP 只能把静态形状的子图交给驱动，" +
                    "而 LLM decoder 的 KV 长度天然是动态的 → 驱动拒绝，整图回 CPU。这是 ONNX Runtime 的固有限制，" +
                    "不是 flags 或手机设置问题。")
            } else if (unsupported.contains("MatMulNBits")) {
                append("\n主因：图是 4bit 权重（MatMulNBits），NNAPI 没有这个算子。换 **int8(QDQ)** 档（onnx-community 的 *-int8 / *-q8）才可能下沉。")
            } else if (unsupported.isNotEmpty()) {
                append("\n主因：图里有 NNAPI 不支持的融合算子（${unsupported.take(3).joinToString("、")}）。")
            } else {
                append("\n可能原因：驱动只接静态形状 / 只接 FP16 或 int8 量化图；动态 KV 长度的 decoder 常被整图拒绝。")
            }
            // fp16 分支已给出针对性的动作，不再追加通用的"换 int8 档"套话
            if (!fp16Graph) append("\n可选动作：① 换成 int8 档再试（对 4bit 档有意义）；② 跑 `adb logcat -s NeuroPilot NNAPI` 看驱动拒绝原因。")
        }
    }
}
