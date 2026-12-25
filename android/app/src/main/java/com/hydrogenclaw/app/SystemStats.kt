package com.hydrogenclaw.app

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import java.io.File

/** 一次状态采样快照 (v0.5.0): 右下角悬浮指示的数据源. */
data class StatsSnapshot(
    val tokSpeed: Double,
    val backend: String,
    val cpuPct: Int,
    val memAvailMb: Int,
    val memTotalMb: Int,
    val pssMb: Int,
    val gpuPct: Int,
    val gpuFreqMhz: Int,
    val gpuName: String,
    /** v0.16.0: NPU 硬件占用率 (-1 = 读不到，界面显示 — 并说明原因) */
    val npuPct: Int = -1,
    val npuFreqMhz: Int = -1,
    val npuName: String = "NPU",
    /** NPU 数据来源 (sysfs 路径 / 频率代理 / 无公开接口) */
    val npuSource: String = "无公开接口",
    /** v0.16.0: 本应用 CPU 占用（多核合计，100 = 一个核占满；-1 = 采不到） */
    val cpuSelfPct: Int = -1,
    /** v0.16.0: 系统 CPU 数字的来源（/proc/stat 等），显示在诊断弹窗 */
    val cpuSource: String = "",
)

/**
 * 系统状态采样:
 *  - Token 速度: 由原生推理层 (llama.cpp timings) 在每次生成后写入.
 *  - CPU 使用率: /proc/stat 两次采样差值.
 *  - 内存: ActivityManager.MemoryInfo (可用/总) + Debug.MemoryInfo (本进程 PSS).
 *  - GPU: 读取 Adreno (kgsl) / Mali / MediaTek 的 sysfs 节点; 无权限或不存在时返回 -1 (界面显示 —).
 */
object SystemStats {
    @Volatile var lastTokSpeed: Double = -1.0
    @Volatile var lastBackend: String = "CPU"
    @Volatile var lastGenTokens: Int = 0
    @Volatile var lastDecodeMs: Long = 0
    /** v0.11.0 流式生成中的预计剩余秒数 (-1 = 不在生成 / 无法估算) */
    @Volatile var liveEtaSec: Int = -1

    private var prevTotal: Long = 0
    private var prevIdle: Long = 0

    /** v0.16.0 诊断: 这一帧 CPU 数字是从哪来的（弹窗里直接显示，避免"看不到也不知道为什么"） */
    @Volatile var lastCpuSource: String = "未采样"
    @Volatile var lastCpuError: String = ""
    /** v0.25.6: SELinux 拒绝读 /proc/loadavg 时短暂退避，避免每秒刷 avc denied 日志 */
    @Volatile private var loadAvgFailAt: Long = 0L

    fun updateFromNative(tokS: Double, backend: String, genTokens: Int, decodeMs: Long) {
        if (tokS > 0) lastTokSpeed = tokS
        if (backend.isNotBlank()) lastBackend = backend
        if (genTokens > 0) lastGenTokens = genTokens
        if (decodeMs > 0) lastDecodeMs = decodeMs
    }

    /** v0.10.0 流式生成中实时刷新速度 (每个片段回调按已用时间估算); v0.11.0 附带预计剩余秒数. */
    fun setLiveSpeed(tokS: Double, etaSec: Int = -1) {
        if (tokS > 0) lastTokSpeed = tokS
        liveEtaSec = etaSec
    }

    fun clearEta() { liveEtaSec = -1 }

    fun resetSpeed() {
        lastTokSpeed = -1.0
        lastGenTokens = 0
        lastDecodeMs = 0
        liveEtaSec = -1
    }

    /**
     * /proc/stat 两次采样间的 CPU 总占用率 (0~100); 采样间隔太短或读不到返回 -1.
     *
     * v0.16.0 修复: 旧实现先把 prevTotal 赋成 total，再判断 `prevTotal == total`，
     * 该条件恒为真 → 永远返回 -1，界面 CPU 一直是「—」（与 root/机型/SELinux 无关）。
     * 现在先拿上一次的旧值算差值，再更新 prev。
     */
    @Synchronized
    fun cpuPercent(): Int {
        val line = readProcStatLine()
        if (line == null) {
            // /proc/stat 读不到（Android 高版本 SELinux / 厂商裁剪）→ 退到负载均值。
            // 注意：**不用调频比例冒充占用率** —— 空载也可能满频，那样只会给出"永远 100%"的假数字。
            // 系统占用拿不到时，界面改显示「本应用 CPU」（selfCpuPercent），那是真数字。
            val load = loadAvgProxy()
            if (load >= 0) {
                lastCpuSource = "负载均值代理（/proc/loadavg ÷ ${Runtime.getRuntime().availableProcessors()} 核）"
                return load
            }
            lastCpuSource = "不可读（${lastCpuError.ifBlank { "未知" }}），改显示本应用 CPU"
            return -1
        }
        return try {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 5 || parts[0] != "cpu") return -1
            val nums = parts.drop(1).mapNotNull { it.toLongOrNull() }
            if (nums.size < 4) return -1
            val idle = nums[3] + (nums.getOrNull(4) ?: 0)   // idle + iowait
            val total = nums.sum()
            val oldTotal = prevTotal
            val oldIdle = prevIdle
            prevTotal = total
            prevIdle = idle
            val dTotal = total - oldTotal
            val dIdle = idle - oldIdle
            // 首次采样 (oldTotal == 0) 没有参照 → -1；下一次刷新即正常
            if (oldTotal <= 0 || dTotal <= 0 || dIdle < 0) -1
            else {
                if (lastCpuSource != "root:/proc/stat") lastCpuSource = "/proc/stat"
                (((dTotal - dIdle).coerceAtLeast(0) * 100) / dTotal).toInt().coerceIn(0, 100)
            }
        } catch (_: Exception) { -1 }
    }

    /** 读 /proc/stat 第一行；普通应用读不到时用 root 兜底（用户给了 root 就应该能看见负载）。 */
    private fun readProcStatLine(): String? {
        try {
            val f = File("/proc/stat")
            if (f.exists() && f.canRead()) {
                f.bufferedReader().use { r -> return r.readLine() }
            } else {
                lastCpuError = "节点不可读"
            }
        } catch (e: Throwable) {
            lastCpuError = e.message ?: e.javaClass.simpleName
        }
        if (Privileged.rootAvailable) {
            try {
                val r = Privileged.exec("cat /proc/stat", PrivKind.ROOT, 1500)
                if (r.ok) {
                    lastCpuSource = "root:/proc/stat"
                    return r.out.lineSequence().firstOrNull()
                }
                lastCpuError = r.err.ifBlank { "su 执行失败" }
            } catch (e: Throwable) {
                lastCpuError = e.message ?: e.javaClass.simpleName
            }
        }
        return null
    }

    /**
     * 负载均值代理: /proc/loadavg 的 1 分钟负载 ÷ 核心数。
     * 它不是"利用率"（含不可中断睡眠），但能可靠回答"CPU 是不是在忙"，且普通应用读得到。
     */
    private fun loadAvgProxy(): Int {
        if (SystemClock.elapsedRealtime() - loadAvgFailAt < 10_000) return -1
        return try {
            val f = File("/proc/loadavg")
            if (!f.exists() || !f.canRead()) {
                loadAvgFailAt = SystemClock.elapsedRealtime()
                return -1
            }
            val raw = f.readText().trim()
            val load = raw.split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull() ?: return -1
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            (load / cores * 100).toInt().coerceIn(0, 100)
        } catch (_: Throwable) {
            loadAvgFailAt = SystemClock.elapsedRealtime()
            -1
        }
    }

    private fun readLong(path: String): Long = try {
        val f = File(path)
        if (!f.exists() || !f.canRead()) -1L
        else Regex("\\d+").find(f.readText())?.value?.toLongOrNull() ?: -1L
    } catch (_: Throwable) { -1L }

    /* ==================== 本进程 CPU（系统 /proc/stat 读不到时的兜底） ==================== */

    private var prevSelfTicks: Long = -1
    private var prevSelfAt: Long = 0

    /**
     * 本应用 CPU 占用（多核合计，100 = 占满一个核）。
     *
     * 这是**判断"是不是 CPU 在跑模型"的最直接证据**：同样的 tok/s 下，
     * 本应用 CPU 300% ⇒ 三个核在算（离线/纯 CPU）；个位数 ⇒ 计算交给了别的单元。
     * /proc/self/stat 对应用永远可读，不受 SELinux 抢 /proc/stat 的影响。
     */
    @Synchronized
    fun selfCpuPercent(): Int {
        return try {
            val raw = File("/proc/self/stat").readText()
            val close = raw.lastIndexOf(')')
            if (close < 0) return -1
            // 跳过 "pid (comm) "，剩下的字段里 utime=第14、stime=第15（1 基）→ 下标 11、12
            val f = raw.substring(close + 2).trim().split(Regex("\\s+"))
            val utime = f.getOrNull(11)?.toLongOrNull() ?: return -1
            val stime = f.getOrNull(12)?.toLongOrNull() ?: return -1
            val ticks = utime + stime
            val now = SystemClock.elapsedRealtime()
            val oldTicks = prevSelfTicks
            val oldAt = prevSelfAt
            prevSelfTicks = ticks
            prevSelfAt = now
            val dt = now - oldAt
            if (oldTicks < 0 || oldAt <= 0 || dt <= 0) return -1
            val dTicks = ticks - oldTicks
            if (dTicks < 0) return -1
            // 100 Hz: dTicks*10ms / dt ms * 100 = dTicks*1000/dt
            (dTicks * 1000L / dt).toInt().coerceIn(0, 100 * Runtime.getRuntime().availableProcessors())
        } catch (_: Throwable) { -1 }
    }

    private fun readInt(path: String): Int = try {
        val f = File(path)
        if (!f.exists() || !f.canRead()) -1 else {
            val raw = f.readText().trim()
            // 有些节点是 "12 %" 或 "12 34" 或 "1200000"
            Regex("-?\\d+").find(raw)?.value?.toIntOrNull() ?: -1
        }
    } catch (_: Exception) { -1 }

    private fun gpuSnapshot(): Triple<Int, Int, String> {
        // Adreno (高通 kgsl)
        val kgsl = File("/sys/class/kgsl/kgsl-3d0")
        if (kgsl.exists()) {
            var pct = readInt("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage")
            if (pct < 0) {
                val busy = File("/sys/class/kgsl/kgsl-3d0/gpubusy")
                if (busy.exists() && busy.canRead()) {
                    val two = Regex("\\d+").findAll(busy.readText()).map { it.value.toLongOrNull() ?: 0L }.toList()
                    if (two.size >= 2 && two[1] > 0) pct = ((two[0] * 100) / two[1]).toInt().coerceIn(0, 100)
                }
            }
            var freq = -1
            for (p in listOf("/sys/class/kgsl/kgsl-3d0/gpuclk", "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq", "/sys/class/kgsl/kgsl-3d0/clock_mhz")) {
                val v = readInt(p)
                if (v > 0) {
                    freq = if (v > 1_000_000) (v / 1_000_000) else if (p.endsWith("clock_mhz")) v else (v / 1_000)
                    break
                }
            }
            return Triple(pct.coerceAtMost(100), freq, "Adreno")
        }
        // Mali (联发科/三星等) — 常见节点; 读不到就显示 —
        val maliUtil = listOf(
            "/sys/class/misc/mali0/device/utilization",
            "/sys/kernel/debug/mali0/gpu_utilization",
        ).firstOrNull { File(it).exists() && File(it).canRead() }
        if (maliUtil != null) {
            val v = readInt(maliUtil)
            val pct = if (v in 0..100) v else if (v > 100) (v / 10).coerceAtMost(100) else -1
            return Triple(pct, -1, "Mali")
        }
        val mtk = readInt("/sys/kernel/gpu/gpu_utilization")
        if (mtk >= 0 || File("/proc/mtk_gpu").exists()) {
            return Triple(if (mtk in 0..100) mtk else -1, -1, "GPU")
        }
        return Triple(-1, -1, "GPU")
    }

    fun sample(context: Context): StatsSnapshot {
        var avail = 0; var total = 0
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            total = (mi.totalMem / 1024 / 1024).toInt()
            avail = (mi.availMem / 1024 / 1024).toInt()
        } catch (_: Exception) { }
        var pss = 0
        try {
            val pi = Debug.MemoryInfo()
            Debug.getMemoryInfo(pi)
            pss = pi.totalPss / 1024
        } catch (_: Exception) { }
        val (gpuPct, gpuFreq, gpuName) = try { gpuSnapshot() } catch (_: Exception) { Triple(-1, -1, "GPU") }
        val npu = try { NpuMonitor.sample() } catch (_: Throwable) { NpuSample(-1, -1, "NPU", "无公开接口") }
        val sysCpu = cpuPercent()
        return StatsSnapshot(
            tokSpeed = lastTokSpeed,
            backend = lastBackend,
            cpuPct = sysCpu,
            memAvailMb = avail,
            memTotalMb = total,
            pssMb = pss,
            gpuPct = gpuPct,
            gpuFreqMhz = gpuFreq,
            gpuName = gpuName,
            npuPct = npu.pct,
            npuFreqMhz = npu.freqMhz,
            npuName = npu.name,
            npuSource = npu.source,
            cpuSelfPct = selfCpuPercent(),
            cpuSource = lastCpuSource,
        )
    }
}
