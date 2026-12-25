package com.hydrogenclaw.app

import android.os.Build

/**
 * GPU 本地推理装配方案 (v0.5.0 引入, v0.19.0 收敛为通用档).
 *
 * 历史: v0.8.0 曾按芯片系列设 8 个「特调」档, 但它们与通用 Vulkan 的后端选择、全层卸载
 * 完全一致 (backendPref="vulkan", gpuLayers=-1), 只差 nCtx/nUbatch 等未逐机标定的初版预设,
 * 实际效果无区别, 反而让设置页臃肿。v0.19.0 删除特调档, 用户自行在 Vulkan / OpenCL 间选择。
 *
 * 当前档位:
 *  - AUTO: 识别为骁龙/天玑 → 通用 Vulkan; 其它平台 (如 Exynos / 模拟器) → CPU
 *  - VULKAN: llama.cpp Vulkan 全层卸载 (Adreno / Mali 通用)
 *  - OPENCL: 厂商 OpenCL 备选路径 (仅高通 Adreno, 绕开部分机型的 Vulkan 驱动崩溃)
 *  - CPU: 纯 CPU 兜底, 所有机型可用
 *
 * 芯片系列识别表 (CHIP_FAMILIES) 保留给设备信息 / NPU 诊断显示市售名, 不再影响 GPU 档位。
 */
enum class GpuMode(val key: String, val title: String) {
    AUTO("auto", "自动（按芯片选择，推荐）"),
    VULKAN("vulkan", "通用 GPU · Vulkan（高通 Adreno / 联发科 Mali）"),
    OPENCL("opencl", "通用 GPU · OpenCL（Adreno 备选，绕开 Vulkan 驱动问题）"),
    CPU("cpu", "只用 CPU（兼容性最好）");

    companion object {
        fun fromKey(k: String?): GpuMode = entries.firstOrNull { it.key == k } ?: AUTO
        fun fromPref(v: String?): GpuMode = entries.firstOrNull { it.key == v } ?: AUTO
    }
}

data class GpuPlan(
    val mode: GpuMode,
    val backendPref: String,   // "vulkan" / "opencl" / "cpu"
    val gpuLayers: Int,        // -1 = 全部层
    val nCtx: Int,
    val nThreads: Int,
    val nBatch: Int,
    val nUbatch: Int,
    val label: String,
    val note: String,
) {
    val usesGpu: Boolean get() = backendPref != "cpu"

    /** 加载/推理失败时的 CPU 兜底方案 (上下文与线程沿用当前). */
    fun asCpu(): GpuPlan = copy(
        mode = GpuMode.CPU, backendPref = "cpu", gpuLayers = 0,
        label = "CPU 兜底", note = "GPU 方案不可用，已自动回退 CPU",
    )

    companion object {
        private fun cores(): Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        /** 市售芯片系列识别项 (仅供设备名显示, 不参与 GPU 档位选择). */
        data class ChipFamily(val id: String, val family: String, val regex: Regex)

        private val CHIP_FAMILIES: List<ChipFamily> = listOf(
            ChipFamily("sd8elite", "骁龙 8 Elite 系列", Regex("SM8750|SM8850|\\bSUN\\b|\\bSUNRISE\\b")),
            ChipFamily("sd8g3", "骁龙 8 Gen 3 系列", Regex("SM8650|SM8635|PINEAPPLE|\\bCROW\\b")),
            ChipFamily("sd8g2", "骁龙 8 Gen 2 系列", Regex("SM8550|KALAMA")),
            ChipFamily("sd865", "骁龙 865 系列", Regex("SM8250|KONA")),
            // 部分 Redmi/ROM 把天玑 9500s 的 Build.SOC_MODEL 报成 MT8799 (而非 MT6991Z)
            ChipFamily("d9500s", "天玑 9500s", Regex("MT6991Z|K6991Z|MT8799|K8799")),
            ChipFamily("d9400", "天玑 9400 系列", Regex("MT6991(?!Z)|K6991(?!Z)")),
            ChipFamily("d9300", "天玑 9300 系列", Regex("MT6989|K6989")),
            ChipFamily("d84008500", "天玑 8400 / 8500 系列", Regex("MT6899|K6899")),
        )

        fun cpuDefault(): GpuPlan = GpuPlan(
            mode = GpuMode.CPU, backendPref = "cpu", gpuLayers = 0,
            nCtx = 4096, nThreads = cores().coerceIn(2, 6), nBatch = 512, nUbatch = 512,
            label = "CPU 推理", note = "全机型可用，兼容性最好",
        )

        fun vulkanGeneric(): GpuPlan = GpuPlan(
            mode = GpuMode.VULKAN, backendPref = "vulkan", gpuLayers = -1,
            nCtx = 4096, nThreads = cores().coerceIn(2, 6), nBatch = 512, nUbatch = 512,
            label = "通用 GPU · Vulkan",
            note = "全层卸载到 GPU（高通 Adreno / 联发科 Mali 通用）；驱动不支持时自动回退 CPU",
        )

        fun openclGeneric(): GpuPlan = vulkanGeneric().copy(
            mode = GpuMode.OPENCL, backendPref = "opencl",
            label = "通用 GPU · OpenCL",
            note = "Adreno OpenCL 备选路径；用于 Vulkan 驱动 shader 链接失败的机型（如部分 8 Gen 2 for Galaxy），速度未必快于 CPU",
        )

        /** 芯片识别 (Build 属性, 无需 Context). */
        fun socModel(): String = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Build.SOC_MODEL?.trim().orEmpty().ifEmpty { Build.HARDWARE }
            } else Build.HARDWARE
        } catch (_: Exception) { Build.HARDWARE }

        fun socMaker(): String = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER?.trim().orEmpty()
            else ""
        } catch (_: Exception) { "" }

        private fun chipHaystack(): String =
            (socModel() + " " + Build.HARDWARE + " " + Build.BOARD + " " + socMaker()).uppercase()

        fun isSnapdragon(): Boolean {
            val s = chipHaystack()
            // 注意: SUN 必须带词边界, 否则 "SAMSUNG" 会被误判成骁龙 (三星 Exynos 被错当高通)
            return Regex("\\bSM\\d|\\bSDM\\d|\\bMSM\\d|\\bAPQ\\d|QCOM|QUALCOMM|KALAMA|KONA|TARO|PINEAPPLE|\\bSUN\\b|\\bSUNRISE\\b|\\bPARROT\\b")
                .containsMatchIn(s)
        }

        fun isMediaTek(): Boolean =
            Regex("\\bMT\\d|MTK|MEDIATEK|DIMENSITY|K698|K69\\d").containsMatchIn(chipHaystack()) &&
                !isSnapdragon()

        /** 当前芯片所属系列名 (命中识别表时返回系列名, 否则通用厂商名). */
        fun chipFamilyLabel(): String {
            val s = CHIP_FAMILIES.firstOrNull { it.regex.containsMatchIn(chipHaystack()) }
            val model = socModel().ifEmpty { Build.HARDWARE }
            return when {
                s != null -> "${s.family}（${model}）"
                isSnapdragon() -> "高通骁龙（${model}）"
                isMediaTek() -> "联发科天玑（${model}）"
                else -> "${socMaker().ifEmpty { "未知厂商" }} ${model}".trim()
            }
        }

        /** 根据模式与当前芯片决定实际方案. */
        fun resolve(mode: GpuMode): GpuPlan = when (mode) {
            // v0.25.6: 联发科 Mali 上 Vulkan 全层卸载实测是性能/内存陷阱 ——
            // MT8799 (天玑 9500s / Mali-G925-Immortalis MC12) 跑 Qwen3-1.7B Q4_K_M:
            // Vulkan prefill 77.6s / decode 1.0 tok/s / PSS 3.02GB (Graphics 2.84GB);
            // 同机 CPU: prefill 86.7s / decode 8.1 tok/s / PSS 1.87GB。AUTO 默认 CPU，
            // 用户仍可在设置里手动选 Vulkan 尝试新驱动。
            GpuMode.AUTO -> if (isSnapdragon()) vulkanGeneric() else cpuDefault()
            GpuMode.VULKAN -> vulkanGeneric()
            GpuMode.OPENCL -> openclGeneric()
            GpuMode.CPU -> cpuDefault()
        }

        fun resolveKey(key: String?): GpuPlan = resolve(GpuMode.fromPref(key))

        /** 当前方案在芯片上的可用性提示 (给设置页展示用). */
        fun modeHint(mode: GpuMode): String = when (mode) {
            GpuMode.AUTO -> "当前芯片：${chipFamilyLabel()} → 自动选用「${resolve(GpuMode.AUTO).label}」" +
                if (isMediaTek()) "（联发科 Mali 的 Vulkan 全层卸载实测极慢且显存占用约 3GB，默认 CPU；可手动切 Vulkan 尝试，或连外部 HTTP 模型）" else ""
            GpuMode.VULKAN -> if (isSnapdragon()) "当前芯片 ${chipFamilyLabel()} 支持 Vulkan 通用 GPU 方案"
                else if (isMediaTek()) "联发科 Mali 上 Vulkan 可能极慢且显存占用高（MT8799/Mali-G925 实测 1.0 tok/s、PSS 3.02GB）；卡顿请改「CPU 推理」或外部 HTTP 模型"
                else "当前芯片 ${chipFamilyLabel()} 未识别为骁龙/天玑；仍可手动尝试（模拟器为 SwiftShader 软件 Vulkan）"
            GpuMode.OPENCL -> "厂商 OpenCL 备选路径（仅高通 Adreno，需 /vendor/lib64/libOpenCL.so）；用于绕开 Vulkan 驱动崩溃，实测速度未必快于 CPU。联发科 Mali 不支持，会自动回退 CPU"
            GpuMode.CPU -> "关闭 GPU 加速，全部在 CPU 上推理"
        }
    }
}
