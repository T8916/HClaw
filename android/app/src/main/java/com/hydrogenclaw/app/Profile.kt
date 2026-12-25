package com.hydrogenclaw.app

/**
 * 设备能力定级 — Kotlin 镜像, 行为对齐 Python 版 hclaw/profile.py.
 * 多维短板 + 双档位 (prefill/decode) + 理论档/实测档分离.
 */

enum class Tier(val value: String, val level: Int) {
    C("C", 0), B("B", 1), A("A", 2), S("S", 3);

    fun lower(): Tier = when (this) {
        S -> A
        A -> B
        B -> C
        C -> C
    }

    companion object {
        fun minimum(vararg tiers: Tier): Tier = tiers.minBy { it.level }
    }
}

enum class Bandwidth(val value: String) {
    LPDDR4X("LPDDR4X"), LPDDR5("LPDDR5"), LPDDR5X("LPDDR5X"), LPDDR6("LPDDR6")
}

enum class UFS(val value: String) {
    V31("3.1"), V40("4.0"), V41("4.1"), V50("5.0")
}

/** 静态规格 + 实测数据. Android 层从系统 API 读取, 此处为数据容器. */
data class DeviceSpec(
    val soc: String,
    val availMemMb: Int,
    val bandwidth: Bandwidth = Bandwidth.LPDDR4X,
    val ufs: UFS = UFS.V31,
    val npuGen: Int = 0,
    val gpuMatrixUnit: Boolean = false,
)

data class RuntimeSample(
    val cpuPp: Float = 0f,
    val cpuTg: Float = 0f,
    val gpuPp: Float = 0f,
    val gpuTg: Float = 0f,
    val gpuOom: Boolean = false,
)

data class RunConfig(
    val tier: Tier,
    val model: String?,
    val quant: String,
    val ctx: Int,
    val kvQuant: String,
    val backend: String,
    val threads: Int,
    val ngl: Int,
    val npuAux: Boolean,
    val moeStreaming: Boolean,
    val maxOutputTokens: Int,
)

data class DeviceProfile(
    val spec: DeviceSpec,
    val tierCapability: Tier,
    val tierEffective: Tier,
    val tierPrefill: Tier,
    val tierDecode: Tier,
    val config: RunConfig,
    val sample: RuntimeSample = RuntimeSample(),
)

object Profiler {
    /** 硬门槛: 空闲可用内存 (不是标称总内存). */
    private fun memTier(availMb: Int): Tier = when {
        availMb < 2500 -> Tier.C
        availMb < 4500 -> Tier.B
        availMb < 7000 -> Tier.A
        else -> Tier.S
    }

    /** 预填档: 算力瓶颈, 走 NPU/GPU 中较强的那条路. */
    fun gradePrefill(spec: DeviceSpec): Tier {
        val npu = spec.npuGen
        val gpu = if (spec.gpuMatrixUnit) 3 else 1
        return when (maxOf(npu, gpu)) {
            0 -> Tier.B
            3 -> Tier.S
            else -> Tier.A
        }
    }

    /** 生成档: 硬门槛由可用内存决定, 带宽只做同档软修正. */
    fun gradeDecode(spec: DeviceSpec): Tier {
        val mem = memTier(spec.availMemMb)
        return if (spec.bandwidth == Bandwidth.LPDDR6 && mem == Tier.A) Tier.S else mem
    }

    private fun defaultConfig(tier: Tier, model: String?): RunConfig = when (tier) {
        Tier.S -> RunConfig(tier, model, "Q4_K_M", 8192, "q8", "gpu-prefill", 6, 99, true, false, 512)
        Tier.A -> RunConfig(tier, model, "Q4_K_M", 4096, "q8", "gpu-prefill", 4, 99, true, false, 256)
        Tier.B -> RunConfig(tier, model, "Q4_K_M", 2048, "q8", "cpu", 4, 0, false, false, 128)
        Tier.C -> RunConfig(tier, null, "Q4_K_M", 0, "q8", "cloud", 0, 0, false, false, 128)
    }

    private fun modelByTier(tier: Tier): String? = when (tier) {
        Tier.S, Tier.A -> "MiniCPM5-2B"
        Tier.B -> "Qwen3.5-0.8B"
        Tier.C -> null
    }

    /** 主入口: 规格 -> 双档位 -> 短板总档 -> 配置. */
    fun profileDevice(spec: DeviceSpec, sample: RuntimeSample? = null): DeviceProfile {
        val prefill = gradePrefill(spec)
        val decode = gradeDecode(spec)
        val capability = Tier.minimum(prefill, decode, memTier(spec.availMemMb))
        var effective = capability
        if (sample != null && sample.cpuTg > 0f && sample.cpuTg < 8f) {
            effective = capability.lower()
        }

        val cfgOriginal = defaultConfig(effective, modelByTier(effective))
        var config = cfgOriginal
        val hasAccel = spec.npuGen >= 1 || spec.gpuMatrixUnit

        // GPU offload 决策: OOM / tg 明显变慢则回退 CPU (C 档 cloud 保留)
        if (sample != null && config.backend != "cloud") {
            if (sample.gpuOom || (sample.gpuTg > 0f && sample.cpuTg > 0f && sample.gpuTg < sample.cpuTg * 0.9f)) {
                config = config.copy(backend = "cpu", ngl = 0)
            }
        } else if (!hasAccel && config.backend != "cloud") {
            config = config.copy(backend = "cpu", ngl = 0)
        } else if (prefill.level > decode.level && config.backend == "cpu") {
            config = config.copy(backend = "gpu-prefill", ngl = 99)
        }

        // MoE streaming: LPDDR6 + UFS5.0 + S 档
        val moe = spec.bandwidth == Bandwidth.LPDDR6 && spec.ufs == UFS.V50 && effective == Tier.S
        config = config.copy(moeStreaming = moe)

        return DeviceProfile(spec, capability, effective, prefill, decode, config, sample ?: RuntimeSample())
    }
}
