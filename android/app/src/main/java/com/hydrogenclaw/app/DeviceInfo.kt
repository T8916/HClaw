package com.hydrogenclaw.app

import android.app.ActivityManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * 本机信息采集 (v0.3.0 引入, v0.9.0 校正).
 *
 * v0.9.0 修正的"识别不准"点:
 *  - 芯片: 原来直接把 Build.SOC_MODEL / HARDWARE 拼出来 (如 "mt6991" / "qcom"),
 *    现在走 GpuPlan.chipFamilyLabel() → 市售名 (如 "天玑 9500s（MT6991Z）" / "骁龙 8 Gen 3 系列（SM8650）").
 *  - 屏幕: 原来用 resources.displayMetrics (app 窗口口径, 可能不含系统栏/刘海), 现在读真实显示尺寸
 *    (API30+ WindowManager.currentWindowMetrics / 旧版 Display.getRealMetrics), 并固定按长边×短边输出.
 *  - 存储: 原来只 StatFs(/data) (分区口径), 现在优先 StorageStatsManager 用户数据总容量, 失败回退 StatFs.
 *  - 新增 GPU 渲染器名 (Vulkan 设备描述, 如 Mali-G925 / Adreno (TM) 750), 需原生库可用.
 */
object DeviceInfo {

    @Volatile private var cachedGpu: String? = null

    /** 紧凑摘要 (一行, 约 60~80 token), 供 prompt 注入与回复. */
    fun summary(context: Context): String = try {
        val (memTotal, memAvail) = memPair(context)
        val (stTotal, stFree) = storagePair(context)
        val (batteryPct, charging) = batteryInfo(context)
        val (sw, sh, dpi) = screenTriple(context)
        val gpu = gpuRenderer()
        buildString {
            append("${Build.MANUFACTURER} ${Build.MODEL}")
            append("，Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
            append("，芯片 ${chipLabel()}")
            append("，CPU ${Runtime.getRuntime().availableProcessors()} 核")
            if (gpu.isNotEmpty()) append("，GPU $gpu")
            if (memTotal > 0) {
                append("，内存 总${fmtMbAsGb(memTotal)} / 可用${fmtMbAsGb(memAvail)}")
            }
            if (stTotal > 0) {
                append("，存储 总${fmtGb(stTotal)} / 可用${fmtGb(stFree)}")
            }
            append("，屏幕 ${sw}x${sh} @${dpi}dpi")
            if (batteryPct >= 0) {
                append("，电池 ${batteryPct}%")
                if (charging) append("（充电中）")
            }
            append("，网络 ${networkName(context)}")
        }
    } catch (e: Exception) {
        // 兜底: 至少给出型号与系统, 不让整条指令因采集失败而报错
        "${Build.MANUFACTURER} ${Build.MODEL}，Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）"
    }

    private fun fmtGb(bytes: Long): String = String.format("%.1fGB", bytes / 1024.0 / 1024.0 / 1024.0)

    private fun fmtMbAsGb(mb: Int): String = String.format("%.1fGB", mb / 1024.0)

    /** 芯片市售名 (如 天玑 9500s（MT6991Z）), 未识别时退回 厂商+型号. */
    fun chipLabel(): String = try { GpuPlan.chipFamilyLabel() } catch (_: Throwable) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL?.trim().orEmpty().ifEmpty { Build.HARDWARE }
        else Build.HARDWARE
    }

    /** GPU 渲染器名 (来自 Vulkan 设备描述; 无原生库/无 GPU 时返回空串). */
    fun gpuRenderer(): String {
        cachedGpu?.let { return it }
        val v = try {
            val line = NativeEngine.deviceList().firstOrNull { it.startsWith("GPU|") } ?: ""
            if (line.isEmpty()) "" else {
                val p = line.split('|')
                val desc = p.getOrNull(2)?.trim().orEmpty()
                val name = p.getOrNull(1)?.trim().orEmpty()
                desc.ifEmpty { name }
            }
        } catch (_: Throwable) { "" }
        if (v.isNotEmpty()) cachedGpu = v
        return v
    }

    /** (总内存 MB, 可用内存 MB) */
    fun memPair(context: Context): Pair<Int, Int> = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        (mi.totalMem / 1024 / 1024).toInt() to (mi.availMem / 1024 / 1024).toInt()
    } catch (_: Exception) { 0 to 0 }

    /** (总存储字节, 可用存储字节): 优先用户数据总容量 (StorageStatsManager), 失败回退 StatFs. */
    fun storagePair(context: Context): Pair<Long, Long> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val ssm = context.getSystemService(StorageStatsManager::class.java)
                if (ssm != null) {
                    val total = ssm.getTotalBytes(StorageManager.UUID_DEFAULT)
                    val free = ssm.getFreeBytes(StorageManager.UUID_DEFAULT)
                    if (total > 0) return total to free
                }
            } catch (_: Throwable) { /* 无权限或厂商限制 → 回退 StatFs */ }
        }
        // 回退: 外部共享存储分区 (用户感知容量) 优先, 再退 /data
        for (path in listOf(
            @Suppress("DEPRECATION") Environment.getExternalStorageDirectory().absolutePath,
            Environment.getDataDirectory().absolutePath,
        )) {
            try {
                val sf = StatFs(path)
                if (sf.totalBytes > 0) return sf.totalBytes to sf.availableBytes
            } catch (_: Throwable) { }
        }
        return 0L to 0L
    }

    /** 当前方向的真实屏幕像素 (宽, 高) — 供坐标换算/滑动基准. */
    fun currentScreenPx(context: Context): Pair<Int, Int> = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = context.getSystemService(WindowManager::class.java)
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    } catch (_: Throwable) {
        val dm = context.resources.displayMetrics
        dm.widthPixels to dm.heightPixels
    }

    /** 真实屏幕 (长边, 短边, dpi) — 固定口径, 不受横竖屏切换影响. */
    fun screenTriple(context: Context): Triple<Int, Int, Int> {
        val (w, h) = currentScreenPx(context)
        val dpi = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) context.resources.configuration.densityDpi
            else context.resources.displayMetrics.densityDpi
        } catch (_: Throwable) { context.resources.displayMetrics.densityDpi }
        return Triple(maxOf(w, h), minOf(w, h), dpi)
    }

    /** (电量百分比 0~100, 是否在充电) */
    private fun batteryInfo(context: Context): Pair<Int, Boolean> = try {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (intent == null) -1 to false
        else {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            pct to charging
        }
    } catch (_: Exception) { -1 to false }

    private fun networkName(context: Context): String = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        when {
            caps == null -> "离线"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
            else -> "其他网络"
        }
    } catch (_: Exception) { "未知" }
}
