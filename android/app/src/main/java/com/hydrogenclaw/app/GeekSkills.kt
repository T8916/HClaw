package com.hydrogenclaw.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import java.io.File
import java.util.Locale

/**
 * 极客诊断技能集 (v0.7.0): 帮极客用户掌握自己的手机.
 *
 * 收录「刷机/玩机玩家真正会用、但小模型做不好」的确定性能力:
 *  - deviceProbe()        一键体检: 型号/系统/芯片/内存/存储/电池/温度/网络/提权状态 汇总
 *  - flashInfo(kind)      刷机信息: bootloader 锁状态 / A-B 槽位 / 当前槽 / 分区布局 / 解锁状态
 *  - perfInfo(kind)       性能状态: CPU 型号/核心/在线频率/governor + GPU 频率/负载 + 温控
 *  - batteryHealth(kind)  电池健康: 健康度/循环次数/电压/温度/充满剩余 (需提权读 sysfs)
 *  - procTop(kind)        进程占用: CPU / 内存 top N (需提权读全量进程)
 *  - logcat(kind, n)      最近日志: 抓 error/warning 级 (需提权)
 *  - runShell(kind, cmd)  白名单只读 shell: getprop / dumpsys / wm / df / pm list ... (需提权)
 *  - rebootTo(kind, target) 重启到 recovery / bootloader / fastboot (危险, 需强确认)
 *
 * 安全边界 (延续项目「不开放任意 shell」原则):
 *  - 绝大多数能力无提权即可通过 /proc + sysfs + Android API 完成;
 *  - 需要提权的深度信息只走白名单命令 (见 SHELL_WHITELIST), 逐条校验, 拒绝一切注入字符;
 *  - 模型永不能直接拼 shell —— runShell 的 cmd 必须是白名单内的固定命令形态.
 */
object GeekSkills {

    /* ==================== 无提权基础读取 ==================== */

    private fun readFile(path: String): String = try {
        val f = File(path)
        if (f.exists() && f.canRead()) f.readText().trim() else ""
    } catch (_: Exception) { "" }

    private fun fmtGb(bytes: Long): String = String.format(Locale.US, "%.1fGB", bytes / 1024.0 / 1024.0 / 1024.0)
    private fun fmtMb(kb: Long): String = String.format(Locale.US, "%.0fMB", kb / 1024.0)

    private fun statFs(path: String): Pair<Long, Long> = try {
        val sf = StatFs(path)
        sf.totalBytes to sf.availableBytes
    } catch (_: Exception) { 0L to 0L }

    /** 电池即时状态 (无提权, BatteryManager 广播). */
    private fun batteryNow(context: Context): BatteryNow = try {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (intent == null) BatteryNow()
        else {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
            val tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
            val voltMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
            BatteryNow(pct, charging, tempC, voltMv)
        }
    } catch (_: Exception) { BatteryNow() }

    private data class BatteryNow(
        val pct: Int = -1, val charging: Boolean = false,
        val tempC: Double = 0.0, val voltMv: Int = 0,
    )

    private fun networkName(context: Context): String = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        when {
            caps == null -> "离线"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
            else -> "其他"
        }
    } catch (_: Exception) { "未知" }

    /* ==================== 1. 一键体检 ==================== */

    /** 无提权也能跑; 提权可用时自动补充 bootloader / 电池健康 / 温度. */
    fun deviceProbe(context: Context, kind: PrivKind): Pair<Boolean, String> {
        val sb = StringBuilder("=== 氢Claw 手机体检 ===\n")
        sb.append("【机型】${Build.MANUFACTURER} ${Build.MODEL}（代号 ${Build.DEVICE}，${Build.BRAND}）\n")
        sb.append("【系统】Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）· 构建 ${Build.DISPLAY}\n")
        sb.append("【芯片】${chipName()} · ${Runtime.getRuntime().availableProcessors()} 核\n")
        val (memTotal, memAvail) = DeviceInfo.memPair(context)
        if (memTotal > 0) sb.append("【内存】总 ${fmtMb(memTotal.toLong() * 1024)} / 可用 ${fmtMb(memAvail.toLong() * 1024)}\n")
        // 存储: 与 DeviceInfo 同口径 (用户数据总容量, 失败回退 StatFs — 不在体检里再误报分区大小)
        val (intTotal, intFree) = DeviceInfo.storagePair(context)
        if (intTotal > 0) sb.append("【存储】内部 ${fmtGb(intFree)} 可用 / ${fmtGb(intTotal)} 总\n")
        // 电池
        val b = batteryNow(context)
        if (b.pct >= 0) sb.append("【电池】${b.pct}%${if (b.charging) "（充电中）" else ""}" +
            (if (b.tempC > 0) " · ${String.format(Locale.US, "%.1f", b.tempC)}℃" else "") + "\n")
        // 屏幕: 真实像素 (长边×短边), 不用 app 窗口口径
        val (sw, sh, dpi) = DeviceInfo.screenTriple(context)
        sb.append("【屏幕】${sw}×${sh} @${dpi}dpi\n")
        DeviceInfo.gpuRenderer().takeIf { it.isNotEmpty() }?.let { sb.append("【GPU】$it\n") }
        sb.append("【网络】${networkName(context)}\n")
        sb.append("【提权】${if (kind == PrivKind.NONE) "未开启（深度信息不可用）" else kind.label + " 已开启"}\n")
        // 提权补充
        if (kind != PrivKind.NONE) {
            val (okFlash, flash) = flashInfo(kind)
            if (okFlash) sb.append("\n").append(flash.replaceFirst("=== 刷机信息 ===\n", ""))
        }
        return true to sb.toString().trimEnd()
    }

    /* ==================== 2. 刷机信息 ==================== */

    /** bootloader 锁状态 / A-B 槽位 / 当前槽 / 分区布局 / 解锁状态. 需提权. */
    fun flashInfo(kind: PrivKind): Pair<Boolean, String> {
        if (kind == PrivKind.NONE) return false to "刷机信息需要专家模式（root/Shizuku）读取 getprop / 分区节点"
        val sb = StringBuilder("=== 刷机信息 ===\n")
        // getprop 关键项
        val propKeys = listOf(
            "ro.boot.slot_suffix" to "当前槽位",
            "ro.boot.verifiedbootstate" to "验证启动",
            "ro.boot.flash.locked" to "Bootloader锁",
            "ro.boot.vbmeta.device_state" to "vbmeta状态",
            "ro.build.type" to "构建类型",
            "ro.build.display.id" to "构建号",
            "ro.build.version.security_patch" to "安全补丁",
            "ro.product.device" to "设备代号",
        )
        val props = privilegedGetprops(kind, propKeys.map { it.first })
        propKeys.forEach { (key, label) ->
            props[key]?.let { v -> if (v.isNotBlank()) sb.append("【$label】$v（$key）\n") }
        }
        // 未解锁推断
        val locked = props["ro.boot.flash.locked"] ?: props["ro.boot.vbmeta.device_state"] ?: ""
        val vbState = props["ro.boot.verifiedbootstate"] ?: ""
        val unlockHint = when {
            locked == "1" || locked.equals("locked", true) -> "🔒 Bootloader 未解锁"
            locked == "0" || locked.equals("unlocked", true) -> "🔓 Bootloader 已解锁"
            vbState.equals("orange", true) -> "🔓 校验为 orange，通常已解锁"
            vbState.equals("green", true) -> "🔒 校验为 green，通常未解锁"
            else -> "（无法从属性判定，进 fastboot 用 fastboot getvar unlocked 确认）"
        }
        sb.append("【解锁推断】$unlockHint\n")
        // A/B 槽
        val slot = props["ro.boot.slot_suffix"]?.trim()
        if (!slot.isNullOrBlank()) sb.append("【A/B】动态分区设备，当前槽 ${slot.trim('_')}\n")
        // 分区布局
        val parts = Privileged.exec("ls /dev/block/by-name 2>/dev/null | head -40", kind, 8000)
        if (parts.ok && parts.out.isNotBlank()) {
            val names = parts.out.lines().filter { it.isNotBlank() }
            sb.append("【分区】共读到 ${names.size} 个：${names.take(24).joinToString(" ")}${if (names.size > 24) " …" else ""}\n")
        } else {
            sb.append("【分区】本设备无 by-name 节点或非 A/B 设备（常见于老机型）\n")
        }
        sb.append("【提示】真正刷机在 PC 端 fastboot 执行；此处仅查询手机侧状态，不执行写分区。\n")
        return true to sb.toString().trimEnd()
    }

    private fun privilegedGetprops(kind: PrivKind, keys: List<String>): Map<String, String> {
        if (keys.isEmpty()) return emptyMap()
        val r = Privileged.exec("getprop", kind, 8000)
        if (!r.ok && r.out.isBlank()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (line in r.out.lines()) {
            val m = Regex("^\\[([^\\]]+)\\]:\\s*\\[([^\\]]*)\\]").find(line.trim()) ?: continue
            out[m.groupValues[1]] = m.groupValues[2]
        }
        return out
    }

    /* ==================== 3. 性能状态 ==================== */

    /** CPU/GPU 频率、governor、温度、负载. 无提权读 sysfs, 提权可补充全量. */
    fun perfInfo(kind: PrivKind): Pair<Boolean, String> {
        val sb = StringBuilder("=== 性能状态 ===\n")
        sb.append("【芯片】${chipName()}\n")
        // CPU 每核频率 + governor
        val cpuDir = File("/sys/devices/system/cpu")
        val cores = (cpuDir.listFiles() ?: emptyArray())
            .filter { it.name.matches(Regex("cpu\\d+")) }
            .sortedBy { it.name.removePrefix("cpu").toIntOrNull() ?: 999 }
        if (cores.isNotEmpty()) {
            val lines = cores.map { core ->
                val n = core.name.removePrefix("cpu")
                val online = readFile("${core.path}/online").let { it.isEmpty() || it == "1" }
                val freqKhz = readFile("${core.path}/cpufreq/scaling_cur_freq")
                    .ifEmpty { readFile("${core.path}/cpufreq/cpuinfo_cur_freq") }
                val gov = readFile("${core.path}/cpufreq/scaling_governor")
                val mhz = freqKhz.toLongOrNull()?.let { "${it / 1000}MHz" } ?: "—"
                "cpu$n ${if (online) mhz else "离线"}${if (gov.isNotBlank()) " ($gov)" else ""}"
            }
            sb.append("【CPU 核心】${lines.joinToString(" · ")}\n")
        }
        val maxFreq = readFile("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq").toLongOrNull()
        if (maxFreq != null) sb.append("【CPU 大核最高】${maxFreq / 1000}MHz（设计值）\n")
        // GPU (复用 SystemStats 的节点探测)
        val (gpuPct, gpuFreq, gpuName) = try { gpuSnapshot() } catch (_: Exception) { Triple(-1, -1, "GPU") }
        sb.append("【GPU】$gpuName · ${if (gpuFreq > 0) "${gpuFreq}MHz" else "频率不可读"}" +
            " · ${if (gpuPct >= 0) "负载 $gpuPct%" else "负载不可读"}\n")
        // 温控
        val thermals = thermalSnapshot()
        if (thermals.isNotEmpty()) sb.append("【温度】${thermals.joinToString(" · ")}\n")
        // CPU 即时占用 (两次采样)
        val cpuPct = SystemStats.cpuPercent()
        if (cpuPct >= 0) sb.append("【CPU 占用】$cpuPct%\n")
        return true to sb.toString().trimEnd()
    }

    private fun gpuSnapshot(): Triple<Int, Int, String> {
        val kgsl = File("/sys/class/kgsl/kgsl-3d0")
        if (kgsl.exists()) {
            var pct = readFile("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage").toIntOrNull() ?: -1
            val freqRaw = readFile("/sys/class/kgsl/kgsl-3d0/gpuclk")
                .ifEmpty { readFile("/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq") }
            val freq = freqRaw.toLongOrNull()?.let { (it / 1_000_000).toInt() } ?: -1
            return Triple(pct, freq, "Adreno")
        }
        val mali = listOf("/sys/class/misc/mali0/device/utilization", "/sys/kernel/debug/mali0/gpu_utilization")
            .firstOrNull { File(it).exists() && File(it).canRead() }
        if (mali != null) {
            val v = readFile(mali).toIntOrNull() ?: -1
            return Triple(if (v in 0..100) v else -1, -1, "Mali")
        }
        return Triple(-1, -1, "GPU")
    }

    private fun thermalSnapshot(): List<String> {
        val dir = File("/sys/class/thermal")
        val zones = (dir.listFiles() ?: emptyArray()).filter { it.name.startsWith("thermal_zone") }
        if (zones.isEmpty()) return emptyList()
        return zones.mapNotNull { z ->
            val type = readFile("${z.path}/type").ifEmpty { z.name }
            val temp = readFile("${z.path}/temp").toIntOrNull() ?: return@mapNotNull null
            val c = if (temp in -100..1000) temp / 1000.0 else temp / 100.0
            "$type ${String.format(Locale.US, "%.0f", c)}℃"
        }.take(8)
    }

    /* ==================== 4. 电池健康 ==================== */

    /** 健康度/循环次数/电压/温度. 需提权读 sysfs (不同机型节点不一, 读不到就说明). */
    fun batteryHealth(context: Context, kind: PrivKind): Pair<Boolean, String> {
        val b = batteryNow(context)
        val sb = StringBuilder("=== 电池健康 ===\n")
        if (b.pct >= 0) sb.append("【电量】${b.pct}%${if (b.charging) "（充电中）" else ""}\n")
        if (b.tempC > 0) sb.append("【温度】${String.format(Locale.US, "%.1f", b.tempC)}℃\n")
        if (b.voltMv > 0) sb.append("【电压】${b.voltMv}mV（${String.format(Locale.US, "%.2f", b.voltMv / 1000.0)}V）\n")
        if (kind == PrivKind.NONE) {
            sb.append("【深度信息】健康度/循环次数需专家模式读取电池 sysfs，请在设置开启。\n")
            return true to sb.toString().trimEnd()
        }
        // 提权读 sysfs (Android 标准 power_supply 节点, 各厂商路径略有差异)
        val base = listOf("/sys/class/power_supply/battery", "/sys/class/power_supply/Battery")
            .firstOrNull { File(it).exists() }
        if (base == null) {
            sb.append("【深度信息】未找到电池 sysfs 节点，本机型可能不开放健康度。\n")
            return true to sb.toString().trimEnd()
        }
        val health = readFile("$base/health").ifEmpty { readPriv("cat $base/health", kind) }
        val cycles = readPriv("cat $base/cycle_count", kind)
        val chargeFull = readPriv("cat $base/charge_full", kind)
        val chargeFullD = readPriv("cat $base/charge_full_design", kind)
        val tech = readFile("$base/technology").ifEmpty { readPriv("cat $base/technology", kind) }
        if (health.isNotBlank()) sb.append("【健康状态】$health\n")
        if (tech.isNotBlank()) sb.append("【电池类型】$tech\n")
        if (cycles.isNotBlank() && cycles != "0") sb.append("【循环次数】$cycles 次\n")
        if (chargeFull.isNotBlank() && chargeFullD.isNotBlank()) {
            val cur = chargeFull.toLongOrNull(); val design = chargeFullD.toLongOrNull()
            if (cur != null && design != null && design > 0) {
                val pct = cur * 100 / design
                sb.append("【健康度】约 $pct%（当前 ${cur}µAh / 设计 ${design}µAh）\n")
            }
        }
        if (sb.lines().size <= 5) sb.append("【深度信息】本机型电池节点不提供健康度/循环次数（厂商未暴露）。\n")
        return true to sb.toString().trimEnd()
    }

    private fun readPriv(cmd: String, kind: PrivKind): String {
        val r = Privileged.exec(cmd, kind, 6000)
        return if (r.ok) r.out.trim() else ""
    }

    /* ==================== 5. 进程占用 ==================== */

    /** top N 进程 (CPU/内存). 需提权读全量进程. */
    fun procTop(kind: PrivKind, n: Int = 12): Pair<Boolean, String> {
        if (kind == PrivKind.NONE) return false to "进程占用排名需要专家模式（root/Shizuku）读取全量进程"
        val lim = n.coerceIn(3, 30)
        val r = Privileged.exec("top -n 1 -m $lim 2>/dev/null || ps -A -o pid,pcpu,pmem,comm --sort=-pcpu | head -$lim", kind, 10000)
        if (!r.ok && r.out.isBlank()) return false to "读取进程失败：${r.err.trim().ifEmpty { "退出码 ${r.code}" }}"
        // v0.21.0: Android toybox top 会输出终端 ANSI 光标/清屏序列, 清掉再进对话与模型上下文
        val clean = r.out.replace(Regex("\\u001B\\[[0-9;?]*[A-Za-z]"), "")
            .replace(Regex("[\\u001B\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
        val body = clean.trim().lines().filter { it.isNotBlank() }.take(lim + 3).joinToString("\n")
        return true to "=== 进程占用 TOP$lim ===\n$body"
    }

    /* ==================== 6. 日志抓取 ==================== */

    /** 最近 error/warning 日志. 需提权. */
    fun logcat(kind: PrivKind, lines: Int = 80): Pair<Boolean, String> {
        if (kind == PrivKind.NONE) return false to "抓日志需要专家模式（root/Shizuku）读取 logcat"
        val lim = lines.coerceIn(20, 300)
        val r = Privileged.exec("logcat -d -v brief -t $lim 2>/dev/null | grep -iE 'E/|F/|W/|error|fail|crash' | tail -40", kind, 12000)
        if (!r.ok && r.out.isBlank()) return false to "抓日志失败：${r.err.trim().ifEmpty { "退出码 ${r.code}" }}"
        val body = r.out.trim().ifEmpty { "（最近没有 error/warning 级日志）" }
        return true to "=== 最近日志（error/warning）===\n$body"
    }

    /* ==================== 7. 白名单只读 shell ==================== */

    /** 拒绝一切注入字符与危险命令; 只放行预定义的只读命令形态. */
    // 单引号不全局禁: -iname 'pattern' 需要; 由严格全匹配白名单兜底, 不在白名单里的引号命令一律拒绝
    private val SHELL_INJECTION = Regex("[;\"`&|$\\n\\r<>\\\\]")
    /** v0.25.1: 目录边界不能只靠正则字符类兜底 —— .. 会让 /data/.../files/../../.. 逃出根目录 */
    private val SHELL_TRAVERSAL = Regex("(^|/)\\.\\.($|/)")
    private val SHELL_WHITELIST: List<Regex> = listOf(
        Regex("^getprop(\\s+[A-Za-z0-9._\\-]+)?$"),
        Regex("^getprop\\s+\\*$"),
        Regex("^dumpsys\\s+(battery|meminfo|cpuinfo|display|window|wifi|activity|package|network)((\\s+[A-Za-z0-9._\\-]+){0,2})?$"),
        Regex("^wm\\s+(size|density|size\\s+-d)$"),
        Regex("^df(\\s+-h)?$"),
        Regex("^free(\\s+-[mkg])?$"),
        Regex("^uptime$"),
        Regex("^cat\\s+/proc/(cpuinfo|meminfo|version|cmdline|uptime|loadavg|stat)$"),
        Regex("^cat\\s+/sys/class/kgsl/kgsl-3d0/(gpuclk|gpu_busy_percentage|devfreq/cur_freq)$"),
        Regex("^pm\\s+list\\s+packages(\\s+-[a-z])?$"),
        Regex("^settings\\s+get\\s+(system|secure|global)\\s+[a-z0-9_]+$"),
        Regex("^ip\\s+addr(\\s+show)?$"),
        Regex("^ifconfig$"),
        Regex("^ls\\s+/dev/block/by-name/?$"),
        Regex("^id$"),
        Regex("^uname\\s+-a$"),
        Regex("^pm\\s+path\\s+[A-Za-z0-9._]+$"),
        // v0.25.0 B 组: 工作目录与下载目录的只读文件查询 (仍不开放任意 shell, 禁止一切注入字符)
        Regex("^ls(\\s+-[alh]+)?\\s+/sdcard/Download(/[A-Za-z0-9._\\- ]+)?/?$"),
        Regex("^ls(\\s+-[alh]+)?\\s+/data/user/0/com\\.hydrogenclaw\\.app/files(/[A-Za-z0-9._\\- ]+)?/?$"),
        Regex("^cat\\s+/sdcard/Download/[A-Za-z0-9._\\- ]+$"),
        Regex("^cat\\s+/data/user/0/com\\.hydrogenclaw\\.app/files/[A-Za-z0-9._\\-/]+$"),
        Regex("^find\\s+/sdcard/Download(\\s+-maxdepth\\s+[1-6])?(\\s+-iname\\s+'?[A-Za-z0-9._?*\\-]+'?)$"),
        Regex("^find\\s+/data/user/0/com\\.hydrogenclaw\\.app/files(\\s+-maxdepth\\s+[1-6])?(\\s+-iname\\s+'?[A-Za-z0-9._?*\\-]+'?)$"),
        Regex("^wc\\s+-[lwc]\\s+(/sdcard/Download/[A-Za-z0-9._\\- ]+|/data/user/0/com\\.hydrogenclaw\\.app/files/[A-Za-z0-9._\\-/]+)$"),
        Regex("^head\\s+-n\\s+[0-9]{1,3}\\s+(/sdcard/Download/[A-Za-z0-9._\\- ]+|/data/user/0/com\\.hydrogenclaw\\.app/files/[A-Za-z0-9._\\-/]+)$"),
        Regex("^tail\\s+-n\\s+[0-9]{1,3}\\s+(/sdcard/Download/[A-Za-z0-9._\\- ]+|/data/user/0/com\\.hydrogenclaw\\.app/files/[A-Za-z0-9._\\-/]+)$"),
    )

    /** 白名单只读 shell: 命令必须完全匹配白名单正则, 否则拒绝. 需提权. */
    fun runShell(kind: PrivKind, cmdRaw: String): Pair<Boolean, String> {
        if (kind == PrivKind.NONE) return false to "执行查询命令需要专家模式（root/Shizuku）"
        val cmd = cmdRaw.trim()
        if (cmd.isEmpty()) return false to "没有给出命令。可说：用 getprop 查 ro.boot.slot_suffix / 跑 df / 查 wm size 等"
        if (SHELL_INJECTION.containsMatchIn(cmd)) return false to "命令含被禁止的字符（; | & 引号 变量 重定向等），已拒绝"
        if (SHELL_TRAVERSAL.containsMatchIn(cmd)) return false to "命令含路径穿越（..），已拒绝；只允许访问白名单目录内的文件"
        if (SHELL_WHITELIST.none { it.matches(cmd) }) {
            return false to "「$cmd」不在只读白名单内。支持：getprop / dumpsys(battery,meminfo,cpuinfo...) / wm size|density / df / free / uptime / cat /proc/... / pm list|path / settings get / ip addr / ls /dev/block/by-name / id / uname -a；" +
                "以及工作目录与 /sdcard/Download 下的只读 ls / cat / find / wc / head / tail（禁止一切注入字符与写操作）"
        }
        val r = Privileged.exec(cmd, kind, 15000, maxOutBytes = 64 * 1024)
        if (!r.ok && r.out.isBlank()) return false to "执行失败：${r.err.trim().ifEmpty { "退出码 ${r.code}" }}"
        val body = r.out.trim().ifEmpty { r.err.trim() }.ifEmpty { "（命令无输出）" }
        val cut = (body.length > 4000 || r.truncated)
        return true to "$ $cmd\n${body.take(4000)}" + (if (cut) "\n…（输出过大，已截断）" else "")
    }

    /* ==================== 8. 重启到 recovery / bootloader ==================== */

    /** 危险操作: 重启到 recovery / bootloader / fastboot. 需提权 + 网关强确认. */
    fun rebootTo(kind: PrivKind, targetRaw: String): Pair<Boolean, String> {
        if (kind == PrivKind.NONE) return false to "重启到 $targetRaw 需要专家模式（root/Shizuku）"
        val t = targetRaw.trim().lowercase(Locale.US)
        val arg = when {
            t.contains("recovery") -> "recovery"
            t.contains("bootloader") || t.contains("fastboot") -> "bootloader"
            t.contains("download") || t.contains("edl") -> "bootloader"
            else -> return false to "不支持的重启目标：$targetRaw（支持 recovery / bootloader / fastboot）"
        }
        // 不等待 reboot 结果: 成功后连接会断开, 提权进程可能被杀, 拿不到 exit code —— 视为已发送
        Privileged.exec("reboot $arg", kind, 8000)
        return true to "已发送「reboot $arg」指令（${kind.label}）。手机即将重启进入 $arg；若卡住请长按电源键。"
    }

    /* ==================== 工具: 芯片名 ==================== */

    /** 芯片名: 统一走 DeviceInfo (市售系列名, 如 天玑 9500s（MT6991Z）). */
    private fun chipName(): String = DeviceInfo.chipLabel()
}
