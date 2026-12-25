package com.hydrogenclaw.app

import android.content.Context
import android.os.Build
import java.io.File

/**
 * NPU 硬件识别与审计层 (v0.20.0：NPU 执行路线暂搁置).
 *
 * 这个模块现在**只做识别与事实审计**，不再宣称任何 NPU 执行能力:
 *  1. **识别**: 从 SoC 型号判断这颗芯片有没有 NPU、是哪一代、需要哪个运行时 (SPECS 表);
 *  2. **探测**: 记录系统 NNAPI 特性 / 包内库 / ORT NNAPI EP 是否存在（仅作线索）;
 *  3. **自证**: 设置页诊断卡把硬件、驱动、审计结论与真实后端暴露出来，用户截图即可反馈。
 *
 * 为什么搁置 (真机证据见 docs/CHANGELOG.md 与 docs/evidence 目录下的原始日志):
 *  - GGUF 走 llama.cpp，主线没有可用的 NPU 后端；高通 ggml-hexagon v73 PoC 虽在裸机跑通，
 *    但 IDL ABI 与主线不符、本机无 Hexagon SDK/Docker 重编 skel、App 侧加载未验，收益不足以接主线；
 *  - ORT + NNAPI 在 SM8550 / MT8799 双机对动态 KV 生成实测 **0 节点下沉**（fp16 图被分区器拒、
 *    4bit MatMulNBits 不被接；fp32 静态形状虽能接 85% 节点，但每 token 重建会话 ~30s，不可生成用）；
 *  - 因此本包实际推理后端**只有 GPU（Vulkan / OpenCL）与 CPU**，[NpuProbe.usable] 恒为 false，
 *    [InferBackend] 不再包含 NPU，所有界面文案不得再写「通用 NPU」「已真实下沉」。
 */

/** NPU 厂商/运行时阵营. */
enum class NpuVendor(val label: String) {
    QUALCOMM("高通 Hexagon"),
    MEDIATEK("联发科 APU"),
    UNKNOWN("未识别厂商"),
}

/** NPU 定位 (用于展示"这颗芯片的 NPU 值不值得接"). */
enum class NpuTier(val label: String) {
    FLAGSHIP("旗舰级"),
    HIGH("高端"),
    MID("中端"),
    LEGACY("旧旗舰"),
}

/**
 * 一颗芯片的 NPU 规格.
 * [unit] 写厂商公开的单元名; [runtimeApi] 写运行时接口口径 (QNN HTP 版本等), 便于对照 QNN 文档;
 * [runtime] 是「要跑起来必须有的东西」, 不是「已经有了」——是否具备由 [NpuProbe] 判断.
 */
data class NpuSpec(
    val family: String,
    val vendor: NpuVendor,
    val unit: String,
    val tier: NpuTier,
    val runtime: String,
    val runtimeApi: String,
    val note: String,
)

/** 一次 NPU 探测的结果. [usable] 只有在「识别到 NPU + 运行时真的在包里」时才为 true. */
data class NpuProbe(
    val spec: NpuSpec?,
    val nnapi: Boolean,
    val runtimeBundled: Boolean,
    val bundledLibs: List<String>,
    val reason: String,
    /** APK 内是否带 onnxruntime，且其中是否含 NNAPI EP（仅为运行时线索，不代表可生成用） */
    val onnxRuntime: Boolean = false,
    val onnxNnapi: Boolean = false,
) {
    val hardware: Boolean get() = spec != null

    /** v0.20.0: NPU 执行路线已搁置 —— 本包没有任何可生成用的 NPU 通道，恒为 false。 */
    val usable: Boolean get() = false
    val viaOnnx: Boolean get() = false
    val unitLabel: String get() = spec?.unit ?: "无（未识别到 NPU）"
    val runtimeLabel: String get() = spec?.runtime ?: "—"
}

object NpuProfile {

    /**
     * 与 GpuPlan 芯片系列识别表 (CHIP_FAMILIES) 一一对应的 NPU 表 (同样的芯片系列, 不同的加速单元).
     * 顺序与 GpuProfile.kt 的 CHIP_FAMILIES 一致; regex 与那边保持同口径, 避免「设备信息认出来了、NPU 没认出来」.
     */
    private data class Entry(val regex: Regex, val spec: NpuSpec)

    private val SPECS: List<Entry> = listOf(
        Entry(
            Regex("SM8750|SM8850|\\bSUN\\b|\\bSUNRISE\\b"),
            NpuSpec(
                family = "骁龙 8 Elite 系列", vendor = NpuVendor.QUALCOMM,
                unit = "Hexagon NPU（HTP v79）", tier = NpuTier.FLAGSHIP,
                runtime = "QNN（Qualcomm AI Engine Direct / Genie）", runtimeApi = "QNN HTP v79",
                note = "SM8750 / SM8850（含 for Galaxy 变体）：NPU 与 GPU 共享大内存，跑 1.5B~3B 量级模型最有价值的一档",
            ),
        ),
        Entry(
            Regex("SM8650|SM8635|PINEAPPLE|\\bCROW\\b"),
            NpuSpec(
                family = "骁龙 8 Gen 3 系列", vendor = NpuVendor.QUALCOMM,
                unit = "Hexagon NPU（HTP v75）", tier = NpuTier.HIGH,
                runtime = "QNN（Qualcomm AI Engine Direct / Genie）", runtimeApi = "QNN HTP v75",
                note = "SM8650 / SM8635：主流存量旗舰，QNN 工具链成熟度好",
            ),
        ),
        Entry(
            Regex("SM8550|KALAMA"),
            NpuSpec(
                family = "骁龙 8 Gen 2 系列", vendor = NpuVendor.QUALCOMM,
                unit = "Hexagon NPU（HTP v73）", tier = NpuTier.HIGH,
                runtime = "QNN（Qualcomm AI Engine Direct / Genie）", runtimeApi = "QNN HTP v73",
                note = "SM8550：可用 QNN，但 HTP 版本较旧，部分新算子需回退 CPU",
            ),
        ),
        Entry(
            Regex("SM8250|KONA"),
            NpuSpec(
                family = "骁龙 865 系列", vendor = NpuVendor.QUALCOMM,
                unit = "Hexagon 698（HTP v66）", tier = NpuTier.LEGACY,
                runtime = "QNN / SNPE", runtimeApi = "QNN HTP v66",
                note = "SM8250：老驱动 + 老 HTP，接入收益低于成本，仅登记不推荐",
            ),
        ),
        Entry(
            Regex("MT6991Z|K6991Z|MT8799|K8799"),
            NpuSpec(
                family = "天玑 9500s", vendor = NpuVendor.MEDIATEK,
                unit = "APU 890（NeuroPilot）", tier = NpuTier.FLAGSHIP,
                runtime = "MediaTek NeuroPilot", runtimeApi = "NeuroPilot Gen-AI / APU 890",
                note = "MT6991Z / MT8799（9400+ 同源）：与 9400 同档 APU，运行时与模型转换流程见 NeuroPilot SDK",
            ),
        ),
        Entry(
            Regex("MT6991(?!Z)|K6991(?!Z)"),
            NpuSpec(
                family = "天玑 9400 系列", vendor = NpuVendor.MEDIATEK,
                unit = "APU 890（NeuroPilot）", tier = NpuTier.FLAGSHIP,
                runtime = "MediaTek NeuroPilot", runtimeApi = "NeuroPilot Gen-AI / APU 890",
                note = "MT6991（9400 / 9400+）：联发科旗舰 APU，需 NeuroPilot 转换后的模型产物",
            ),
        ),
        Entry(
            Regex("MT6989|K6989"),
            NpuSpec(
                family = "天玑 9300 系列", vendor = NpuVendor.MEDIATEK,
                unit = "APU 790（NeuroPilot）", tier = NpuTier.HIGH,
                runtime = "MediaTek NeuroPilot", runtimeApi = "NeuroPilot / APU 790",
                note = "MT6989（9300 / 9300+）：APU 790 主打生成式，但公开可用的 LLM 部署样例少于高通",
            ),
        ),
        Entry(
            Regex("MT6899|K6899"),
            NpuSpec(
                family = "天玑 8400 / 8500 系列", vendor = NpuVendor.MEDIATEK,
                unit = "APU（8400 / 8500 系列，具体型号以厂商为准）", tier = NpuTier.MID,
                runtime = "MediaTek NeuroPilot", runtimeApi = "NeuroPilot（型号口径未核实）",
                note = "MT6899 / MT6899Z：中高端 APU，优先级低于旗舰档；型号名不做臆测",
            ),
        ),
    )

    /** 未命中 SPECS 时的厂商级兜底 (只说明阵营, 不编型号). */
    private fun fallbackSpec(isSnapdragon: Boolean, isMediaTek: Boolean): NpuSpec? = when {
        isSnapdragon -> NpuSpec(
            family = "高通骁龙（未细分系列）", vendor = NpuVendor.QUALCOMM,
            unit = "Hexagon NPU（型号未识别）", tier = NpuTier.MID,
            runtime = "QNN（Qualcomm AI Engine Direct）", runtimeApi = "QNN HTP（版本待探测）",
            note = "按厂商判定为骁龙但未匹配到系列，NPU 具体代际需真机诊断卡确认",
        )
        isMediaTek -> NpuSpec(
            family = "联发科天玑（未细分系列）", vendor = NpuVendor.MEDIATEK,
            unit = "APU（型号未识别）", tier = NpuTier.MID,
            runtime = "MediaTek NeuroPilot", runtimeApi = "NeuroPilot（版本待探测）",
            note = "按厂商判定为天玑但未匹配到系列，APU 具体代际需真机诊断卡确认",
        )
        else -> null
    }

    private fun haystack(): String =
        (GpuPlan.socModel() + " " + Build.HARDWARE + " " + Build.BOARD + " " + GpuPlan.socMaker()).uppercase()

    /** 当前设备的 NPU 规格 (只做识别, 不代表运行时可用). */
    fun spec(): NpuSpec? {
        val hay = haystack()
        SPECS.firstOrNull { it.regex.containsMatchIn(hay) }?.let { return it.spec }
        return fallbackSpec(GpuPlan.isSnapdragon(), GpuPlan.isMediaTek())
    }

    /** APK 里是否已经有 NPU 运行库 (QNN / NeuroPilot). 现在是空列表 —— 说明还没打进包. */
    private fun bundledRuntimeLibs(ctx: Context): List<String> = try {
        val dir = ctx.applicationInfo.nativeLibraryDir ?: ""
        File(dir).listFiles()?.map { it.name.lowercase() }?.filter { n ->
            n.contains("qnn") || n.contains("htp") || n.contains("neuropilot") || n.contains("apu")
        } ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    /** 系统级 NNAPI 驱动是否存在 (有也不等于能跑 GGUF, 仅作能力线索). */
    private fun hasNnapi(ctx: Context): Boolean = try {
        Build.VERSION.SDK_INT >= 27 && ctx.packageManager.hasSystemFeature("android.hardware.neuralnetworks")
    } catch (_: Throwable) { false }

    /** 完整探测: 识别 + 运行时 + 结论. 结论要能直接读给用户听. */
    fun probe(ctx: Context): NpuProbe {
        val s = spec()
        val libs = bundledRuntimeLibs(ctx)
        val nnapi = hasNnapi(ctx)
        val bundled = libs.isNotEmpty()
        val ort = OnnxRuntimeProbe.available()
        val ortNnapi = ort && OnnxRuntimeProbe.hasNnapi() && OnnxRuntimeProbe.nnapiSupportedByDevice()
        val tail = "NPU 执行已搁置（v0.20.0）：双机实测动态 KV 生成 0 节点下沉，当前只走 GPU/CPU；详见 docs/CHANGELOG.md"
        val reason = when {
            s == null -> "未识别到 NPU（${GpuPlan.chipFamilyLabel()} 不在识别表内）。$tail"
            ortNnapi -> "已识别 ${s.unit}；ORT 的 NNAPI EP 在包内但只接 fp32+静态形状图，动态 KV 生成不可用。$tail"
            bundled -> "已识别 ${s.unit}；包内有专用运行库（${libs.joinToString("、")}），但未接入执行器。$tail"
            !ort -> "已识别 ${s.unit}；本 APK 未内置 onnxruntime。$tail"
            else -> "已识别 ${s.unit}；本机无 NNAPI（API ${Build.VERSION.SDK_INT} < 27）。$tail"
        }
        return NpuProbe(s, nnapi, bundled, libs, reason, onnxRuntime = ort, onnxNnapi = ortNnapi)
    }

    /** 设置页一行摘要（只报硬件与「未接入执行」事实）. */
    fun summaryLine(ctx: Context): String {
        val p = probe(ctx)
        val tier = p.spec?.tier?.label
        return if (p.spec == null) "NPU：未识别 · 未接入执行"
        else "NPU：${p.spec.unit} · $tier · 未接入执行（GPU/CPU）"
    }

    /**
     * 推理诊断卡: 一张图能说清「这台机器是什么、我打算怎么跑、为什么这么选、上次为什么回退」.
     * 只含硬件与推理参数, 不含账号/位置/应用列表, 用户可以肉眼检查后再贴出去.
     */
    fun diagnosticText(ctx: Context, plan: GpuPlan, decision: InferDecision, modelName: String): String {
        val p = probe(ctx)
        val mem = DeviceInfo.memPair(ctx)
        val devices = NativeEngine.deviceList()
        return buildString {
            appendLine("【氢Claw 推理诊断卡】v${AppMeta.VERSION}")
            appendLine("· 机型：${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("· 芯片：${GpuPlan.chipFamilyLabel()} · SoC=${GpuPlan.socModel()} · HARDWARE=${Build.HARDWARE} · BOARD=${Build.BOARD}")
            appendLine("· GPU 渲染器：${DeviceInfo.gpuRenderer()}")
            appendLine("· 内存：可用 ${mem.first} MB / 总 ${mem.second} MB")
            appendLine("· NPU：${p.unitLabel} · ${p.spec?.tier?.label ?: "—"} · 需要 ${p.runtimeLabel}")
            appendLine("· NNAPI 驱动：${if (p.nnapi) "有" else "无/未探测到"} · 包内专用库：${if (p.runtimeBundled) p.bundledLibs.joinToString("、") else "无"}")
            appendLine("· ONNX Runtime：${if (p.onnxRuntime) OnnxRuntimeProbe.providers().joinToString("/") else "未内置"} · NNAPI EP：${if (p.onnxNnapi) "可用" else "不可用"}")
            appendLine("· NPU 结论：${p.reason}")
            appendLine("· 推理后端：${decision.backend.label}（偏好 ${localizedPref(decision.pref)}）")
            decision.chain.forEach { appendLine("   - $it") }
            appendLine("· GPU 方案：${plan.mode.title} · backend=${plan.backendPref} · gpuLayers=${plan.gpuLayers} · ctx=${plan.nCtx} · threads=${plan.nThreads} · batch=${plan.nBatch}/${plan.nUbatch}")
            appendLine("· 原生设备列表：${if (devices.isEmpty()) "空（未加载或后端未枚举）" else devices.joinToString(" | ")}")
            appendLine("· 模型：${modelName.ifBlank { "未选择" }}")
            appendLine("· 上次加载回退：${NativeEngine.lastFallbackNote ?: "无"}")
            appendLine("· 上次生成：${if (SystemStats.lastTokSpeed > 0) String.format("%.1f tok/s", SystemStats.lastTokSpeed) else "无记录"} · backend=${SystemStats.lastBackend}")
        }
    }

    private fun localizedPref(p: InferPref): String = p.label
}

/** 推理后端偏好 (设置 → 推理与加速). v0.20.0 起不再有 NPU 档. */
enum class InferPref(val key: String, val label: String) {
    AUTO("auto", "自动（GPU → CPU，NPU 未接入）"),
    GPU_ONLY("gpu", "只用 GPU（Vulkan / OpenCL）"),
    CPU_ONLY("cpu", "只用 CPU（最省电、最兼容）");

    companion object {
        fun fromKey(k: String?): InferPref = entries.firstOrNull { it.key == k } ?: AUTO
    }
}

/** 实际生效的后端。v0.20.0: NPU 执行已搁置，只保留 GPU / CPU。 */
enum class InferBackend(val key: String, val label: String) {
    GPU("gpu", "GPU · Vulkan / OpenCL"),
    CPU("cpu", "CPU"),
}

/**
 * 一次后端决策: 用哪个后端、降级链怎么走的、为什么.
 * [chain] 按顺序记录每一步判定, 直接进诊断卡与思考轨迹 —— 出问题时不用猜.
 */
data class InferDecision(
    val pref: InferPref,
    val backend: InferBackend,
    val plan: GpuPlan,
    val chain: List<String>,
)

object InferResolver {

    /**
     * 解析最终后端与 GPU 计划 (v0.20.0: 仅 GPU / CPU).
     *  1. 偏好 CPU → CPU;
     *  2. 偏好 GPU → 沿用 GPU 方案（Vulkan / OpenCL），若方案=CPU 则按 CPU;
     *  3. 自动 → 沿用 GPU 自动档，失败由 NativeLlm 回退 CPU。
     */
    fun resolve(ctx: Context, prefKey: String?, gpuModeKey: String?): InferDecision {
        val pref = InferPref.fromKey(prefKey)
        val probe = NpuProfile.probe(ctx)
        val chain = ArrayList<String>()
        chain.add("芯片识别：${GpuPlan.chipFamilyLabel()}")
        chain.add("NPU 审计：${probe.reason}")

        if (pref == InferPref.CPU_ONLY) {
            chain.add("偏好=只用 CPU → 关闭 GPU")
            return InferDecision(pref, InferBackend.CPU, GpuPlan.cpuDefault(), chain)
        }
        if (pref == InferPref.GPU_ONLY) {
            // v0.18.5: 「仅 GPU」不能再无视 GPU 方案=只用 CPU —— 以前这里写死 vulkanGeneric()，
            // 用户在设置里把 GPU 方案改成 CPU 也照样走 Vulkan（8 Gen 2 上仍会闪退）。
            val gpuPlan = GpuPlan.resolve(GpuMode.fromPref(gpuModeKey))
            if (!gpuPlan.usesGpu) {
                chain.add("偏好=只用 GPU，但 GPU 方案=只用 CPU（冲突）→ 按 CPU 方案执行")
                return InferDecision(pref, InferBackend.CPU, GpuPlan.cpuDefault(), chain)
            }
            chain.add("偏好=只用 GPU → ${gpuPlan.label}")
            return InferDecision(pref, InferBackend.GPU, gpuPlan, chain)
        }
        chain.add("NPU 已搁置 → 进入 GPU 自动档")
        val gpuPlan = GpuPlan.resolve(GpuMode.fromPref(gpuModeKey))
        val backend = if (gpuPlan.usesGpu) InferBackend.GPU else InferBackend.CPU
        chain.add(
            if (backend == InferBackend.GPU) "GPU 自动档命中：${gpuPlan.label}"
            else "GPU 档位落 CPU（芯片未识别或已选 CPU）：${gpuPlan.label}"
        )
        return InferDecision(pref, backend, gpuPlan, chain)
    }

    /** 便于把决策压成一行显示. */
    fun oneLine(d: InferDecision): String = "后端 ${d.backend.label} · ${d.plan.label}"

    /**
     * v0.20.0: ONNX 后端专用决策链。
     * 真机审计证明 ORT 的 NNAPI EP 对动态 KV LLM 0 节点下沉，因此这里**不判 NPU**，
     * 一律如实标 CPU；NNAPI 只作为诊断/对照基准的可选开关，且不宣称 NPU 加速。
     */
    fun resolveOnnx(ctx: Context, prefKey: String?, gpuModeKey: String?): InferDecision {
        val pref = InferPref.fromKey(prefKey)
        val p = NpuProfile.probe(ctx)
        val chain = ArrayList<String>()
        chain.add("芯片识别：${GpuPlan.chipFamilyLabel()} · ${p.unitLabel}")
        chain.add("ONNX 运行时：${OnnxRuntimeProbe.summaryLine()}")
        val gpuPlan = GpuPlan.resolve(GpuMode.fromPref(gpuModeKey))

        if (pref == InferPref.GPU_ONLY) {
            chain.add("偏好=只用 GPU：ONNX 侧无 GPU EP，实际仍是 CPU（想要 GPU 请切 GGUF 后端）")
            return InferDecision(pref, InferBackend.CPU, gpuPlan, chain)
        }
        if (pref == InferPref.CPU_ONLY) {
            chain.add("偏好=只用 CPU → 不加载 NNAPI EP（省电，也方便做对照基准）")
            return InferDecision(pref, InferBackend.CPU, GpuPlan.cpuDefault(), chain)
        }
        if (!p.onnxRuntime) {
            chain.add("包里没有 onnxruntime → 本次无法用 ONNX 后端")
            return InferDecision(pref, InferBackend.CPU, gpuPlan, chain)
        }
        chain.add("NPU 执行已搁置：动态 KV 图实测 0 节点下沉 → ONNX 本次按 CPU 执行")
        return InferDecision(pref, InferBackend.CPU, gpuPlan, chain)
    }
}
