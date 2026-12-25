package com.hydrogenclaw.app

import android.os.Build
import android.os.SystemClock
import java.io.File

/**
 * NPU 负载采样 (v0.16.0)。
 *
 * 为什么需要它: ONNX/NNAPI 只告诉我们「提交给 NNAPI 了」，不告诉我们「真的跑在 NPU 上」。
 * 用户要求能自己判断，所以这里做两件事:
 *  1) 尽量读出 NPU/DSP 的硬件占用 (百分比或频率档位) —— 有就是硬证据；
 *  2) 读不到时明确返回 -1，界面显示「—（无公开接口）」，绝不编造数字。
 *
 * 采样顺序 (先无权限也能读的，再 root 兜底):
 *  a. 常见 busy/utilisation 节点 (kgsl-cdsp / msm_npu / mtk apu / mali 一般不覆盖 NPU)
 *  b. /sys/class/devfreq 下名字含 cdsp/npu/apu/dsp/hexagon/neuron 的调频节点
 *     → 用 cur_freq/max_freq 当「活跃度代理」(不是真实占用率，界面会标注)
 *  c. root 可用时，一次性 dump debugfs 节点 (每 4s 最多一次 su，避免拖慢采样)
 *
 * 已知边界: 8 Gen 2 的 Hexagon HTP 由 cDSP 承载，部分 ROM 不导出任何 NPU 占用节点；
 * 此时唯一可信的判据是 OnnxEngine 的「下沉节点数」(NnapiAudit)，界面里两者并列展示。
 */
data class NpuSample(
    /** 硬件占用百分比 0~100；-1 = 读不到 */
    val pct: Int,
    /** 当前频率 MHz；-1 = 读不到 */
    val freqMhz: Int,
    /** 芯片侧名字，如 Hexagon HTP / APU(NeuroPilot) */
    val name: String,
    /** 数据来源说明 (sysfs 路径 / 频率代理 / root dump / 无) */
    val source: String,
) {
    val readable: Boolean get() = pct >= 0
}

object NpuMonitor {

    /** devfreq 名字匹配: 覆盖高通 cDSP/Hexagon、MTK APU、Exynos NPU、通用 npu/dsp 命名. */
    private val DEV_NAME = Regex("(cdsp|adsp|npu|apu|dsp|hexagon|neuron|vpu)", RegexOption.IGNORE_CASE)

    /** 直接给出百分比的节点 (按可信度排序). */
    private val PCT_PATHS = listOf(
        "/sys/class/kgsl/kgsl-cdsp/gpu_busy_percentage",
        "/sys/class/kgsl/kgsl-cdsp/gpubusy",
        "/sys/kernel/debug/msm_npu/npu_busy_percentage",
        "/sys/kernel/debug/msm_npu/busy_percentage",
        "/sys/kernel/debug/mtk_npu/npu_busy_percentage",
        "/sys/kernel/debug/mtk_npu/utilization",
        "/sys/kernel/debug/apu/busy_rate",
        "/sys/kernel/debug/apu/utilization",
        "/proc/mtk_npu/utilization",
        "/sys/kernel/npu/npu_utilization",
    )

    /** 只在 root 下可能存在的 debugfs 节点 (无权限读会静默失败). */
    private val ROOT_EXTRA = listOf(
        "/sys/kernel/debug/msm_npu/npu_busy",
        "/sys/kernel/debug/msm_npu/load",
        "/sys/kernel/debug/mtk_npu/load",
        "/sys/kernel/debug/apu/load",
    )

    @Volatile private var devfreqDirs: List<File> = emptyList()
    @Volatile private var scannedAt = 0L
    @Volatile private var rootDump: Map<String, String> = emptyMap()
    @Volatile private var rootDumpAt = 0L

    /** 芯片侧的 NPU 名字 (仅用于展示，不影响采样). */
    fun socNpuName(): String {
        val man = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else Build.MANUFACTURER
        }.getOrDefault("")
        val model = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE
        }.getOrDefault("")
        val all = "$man $model".lowercase()
        return when {
            all.contains("qualcomm") || all.contains("qcom") || all.contains("sm8") ||
                all.contains("kalama") || all.contains("taro") -> "Hexagon HTP"
            all.contains("mediatek") || all.contains("mtk") || all.startsWith("mt") ||
                all.contains("dimensity") -> "MTK APU"
            all.contains("exynos") || all.contains("samsung") -> "Exynos NPU"
            all.contains("kirin") || all.contains("hisilicon") -> "达芬奇 NPU"
            all.contains("unisoc") || all.contains("spreadtrum") -> "UniSoC NPU"
            else -> "NPU"
        }
    }

    /** 采样一次；任何异常都降级成「读不到」而不是抛给 UI. */
    fun sample(): NpuSample {
        val name = socNpuName()
        return try {
            sampleInner(name)
        } catch (_: Throwable) {
            NpuSample(-1, -1, name, "读取异常")
        }
    }

    private fun sampleInner(name: String): NpuSample {
        // ---- a. 直接百分比节点 (免权限) ----
        for (p in PCT_PATHS) {
            val txt = readDirect(p) ?: continue
            val pct = pctFromText(p, txt) ?: continue
            return NpuSample(pct, devfreqFreqOfFamily(), name, p)
        }

        // ---- b. devfreq 频率档位 ----
        refreshDevfreq()
        val matched = devfreqDirs.firstOrNull { d ->
            val n = readDirect("${d.absolutePath}/name") ?: d.name
            DEV_NAME.containsMatchIn(n)
        }
        var freq = -1
        var proxyPct = -1
        var src = "无公开接口"
        if (matched != null) {
            val cur = readNum("${matched.absolutePath}/cur_freq")
            val max = readNum("${matched.absolutePath}/max_freq")
            if (cur > 0) {
                freq = toMhz(cur)
                if (max > 0 && max >= cur) {
                    proxyPct = ((cur * 100) / max).toInt().coerceIn(0, 100)
                    src = "频率代理 ${matched.name} ${freq}/${toMhz(max)}MHz"
                } else {
                    src = "频率 ${matched.name} ${freq}MHz"
                }
            }
        }

        // ---- c. root 兜底 (debugfs) ----
        val dump = rootDumpCached()
        if (dump.isNotEmpty()) {
            for ((p, txt) in dump) {
                val pct = pctFromText(p, txt) ?: continue
                return NpuSample(pct, if (freq > 0) freq else devfreqFreqOfFamily(), name, "root: $p")
            }
        }
        return NpuSample(proxyPct, freq, name, src)
    }

    /** 无权限读文件；不存在/不可读返回 null (不抛异常). */
    private fun readDirect(path: String): String? = try {
        val f = File(path)
        if (f.exists() && f.canRead() && f.isFile) f.readText().trim().ifBlank { null } else null
    } catch (_: Throwable) { null }

    private fun readNum(path: String): Long = readDirect(path)?.let {
        Regex("-?\\d+").find(it)?.value?.toLongOrNull() ?: -1L
    } ?: -1L

    private fun toMhz(v: Long): Int = when {
        v >= 100_000_000L -> (v / 1_000_000L).toInt()
        v >= 100_000L -> (v / 1_000L).toInt()
        else -> v.toInt()
    }

    /** 把 "12 %" / "12 34" / "0x1f" 这类节点内容解析成百分比. */
    private fun pctFromText(path: String, text: String): Int? {
        val low = path.lowercase()
        if (!(low.contains("busy") || low.contains("util") || low.contains("load") ||
                low.contains("rate") || low.contains("percent"))) return null
        val nums = Regex("\\d+").findAll(text).mapNotNull { it.value.toLongOrNull() }.toList()
        if (nums.isEmpty()) return null
        // "busy total" 形式: 前两个数是分子/分母
        if (nums.size >= 2 && nums[1] > nums[0] && nums[1] > 100) {
            return ((nums[0] * 100) / nums[1]).toInt().coerceIn(0, 100)
        }
        val v = nums[0]
        return when {
            v in 0..100 -> v.toInt()
            v in 101..1000 -> (v / 10).coerceAtMost(100).toInt()
            v in 1001..100_000 -> (v / 1000).coerceAtMost(100).toInt()
            else -> null
        }
    }

    /** 刷新 devfreq 目录列表 (30s 一次，目录结构不会频繁变). */
    private fun refreshDevfreq() {
        val now = SystemClock.elapsedRealtime()
        // v0.25.6: 空列表也要遵守 30s 退避 —— Android 17 SELinux 拒绝读 devfreq 时
        // 原先会每秒重试并刷一条 avc denied，改为 30s 内不再重试。
        if (now - scannedAt < 30_000) return
        scannedAt = now
        devfreqDirs = try {
            File("/sys/class/devfreq").listFiles()?.filter { it.isDirectory } ?: emptyList()
        } catch (_: Throwable) { emptyList() }
    }

    /** 与 NPU 同族的 devfreq 频率 (a 分支只拿到百分比时补一个频率). */
    private fun devfreqFreqOfFamily(): Int {
        refreshDevfreq()
        val d = devfreqDirs.firstOrNull { DEV_NAME.containsMatchIn(readDirect("${it.absolutePath}/name") ?: it.name) }
            ?: return -1
        val cur = readNum("${d.absolutePath}/cur_freq")
        return if (cur > 0) toMhz(cur) else -1
    }

    /**
     * root dump: 只用一条 su 命令把候选节点全部读出来，结果缓存 4s。
     * 这样 1.5s 一次的状态刷新不会变成「每次一个 su 进程」。
     */
    private fun rootDumpCached(): Map<String, String> {
        val now = SystemClock.elapsedRealtime()
        if (now - rootDumpAt < 4_000) return rootDump
        rootDumpAt = now
        if (!Privileged.rootAvailable) return emptyMap()
        val paths = (PCT_PATHS + ROOT_EXTRA).distinct()
        val cmd = buildString {
            append("for f in ")
            paths.forEach { append("'").append(it).append("' ") }
            append("; do echo \"@@\$f\"; cat \"\$f\" 2>/dev/null; echo; done")
        }
        return try {
            val r = Privileged.exec(cmd, PrivKind.ROOT, 2000)
            if (!r.ok) return emptyMap()
            val map = LinkedHashMap<String, String>()
            var cur: String? = null
            val sb = StringBuilder()
            fun flush() {
                val k = cur ?: return
                val v = sb.toString().trim()
                if (v.isNotEmpty()) map[k] = v
                sb.setLength(0)
            }
            r.out.lineSequence().forEach { line ->
                if (line.startsWith("@@")) { flush(); cur = line.removePrefix("@@").trim() }
                else if (cur != null) { if (sb.isNotEmpty()) sb.append(' '); sb.append(line.trim()) }
            }
            flush()
            rootDump = map
            map
        } catch (_: Throwable) {
            emptyMap()
        }
    }
}
