package com.hydrogenclaw.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

/**
 * 手机场景工具集（v0.25.0 起由模型自主选择调用，不再有前置关键词路由）.
 *
 * 提供设备侧确定性执行能力: calc / date_time / battery / copy_text / open_app /
 * stop_app / system_switch / random / list_apps / install_apk。
 */
object PhoneSkills {

    /* ---------------- 1. 计算器 ---------------- */

    /** 从中文指令里剥出算式并精确求值. */
    fun calc(exprRaw: String): Pair<Boolean, String> {
        // v0.25.5: 递归下降解析器对超长嵌套会 StackOverflowError(Error 不被 Exception 捕获, 会杀掉进程)
        if (exprRaw.length > 200) return false to "算式太长（最多 200 字符），请拆开算"
        val expr = extractExpr(exprRaw)
        if (expr.isEmpty()) {
            return false to "没识别出算式。直接说算式即可，比如「算一下 (12+3)*4」。"
        }
        if (expr.length > 200) return false to "算式太长（最多 200 字符），请拆开算"
        return try {
            val v = CalcParser(expr).parse()
            true to "$expr = ${fmtNum(v)}"
        } catch (e: ArithmeticException) {
            false to "算不出来：${e.message ?: "算术错误"}"
        } catch (e: StackOverflowError) {
            false to "算式嵌套太深，算不出来"
        } catch (e: Exception) {
            false to "算不出来：${e.message ?: "算式格式不对"}（支持 + - * / ^ 和括号）"
        }
    }

    private fun extractExpr(raw: String): String {
        var s = raw.trim()
        for (w in listOf(
            "帮我算", "算一下", "计算一下", "算算", "计算", "算", "等于多少", "是多少", "结果", "等于",
            "多少", "呢", "啊", "吗", "？", "?", "。", "，", ",", " ",
        )) s = s.replace(w, "|")
        val seg = s.split("|").filter { it.isNotBlank() }.lastOrNull() ?: s
        return seg.replace("×", "*").replace("÷", "/").replace("－", "-")
            .replace("（", "(").replace("）", ")")
            .replace(Regex("[^0-9.+\\-*/^() ]"), "")
            .replace(" ", "")
    }

    private fun fmtNum(v: Double): String {
        if (v.isNaN() || v.isInfinite()) return "结果无效"
        if (abs(v - v.toLong().toDouble()) < 1e-9) return v.toLong().toString()
        var s = String.format(Locale.US, "%.6f", v)
        while (s.contains(".") && s.endsWith("0")) s = s.dropLast(1)
        if (s.endsWith(".")) s = s.dropLast(1)
        return s
    }

    /** 递归下降算式求值: + - * / ^ 括号 一元正负号; 不用 eval, 无脚本注入面. */
    private class CalcParser(private val s: String) {
        private var i = 0

        fun parse(): Double {
            val v = addSub()
            skipWs()
            if (i != s.length) throw IllegalArgumentException("无法解析：${s.substring(i)}")
            return v
        }

        private fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun addSub(): Double {
            var v = mulDiv()
            while (true) {
                skipWs()
                val op = s.getOrNull(i) ?: break
                if (op != '+' && op != '-') break
                i++
                val r = mulDiv()
                v = if (op == '+') v + r else v - r
            }
            return v
        }

        private fun mulDiv(): Double {
            var v = power()
            while (true) {
                skipWs()
                val op = s.getOrNull(i) ?: break
                if (op != '*' && op != '/') break
                i++
                val r = power()
                if (op == '/' && r == 0.0) throw ArithmeticException("除数不能为 0")
                v = if (op == '*') v * r else v / r
            }
            return v
        }

        private fun power(): Double {
            var v = unary()
            skipWs()
            if (s.getOrNull(i) == '^') {
                i++
                v = v.pow(power()) // 右结合
            }
            return v
        }

        private fun unary(): Double {
            skipWs()
            if (s.getOrNull(i) == '-') { i++; return -unary() }
            if (s.getOrNull(i) == '+') { i++; return unary() }
            return atom()
        }

        private fun atom(): Double {
            skipWs()
            if (s.getOrNull(i) == '(') {
                i++
                val v = addSub()
                skipWs()
                if (s.getOrNull(i) != ')') throw IllegalArgumentException("括号不匹配")
                i++
                return v
            }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (start == i) throw IllegalArgumentException("位置 ${i + 1} 不是数字")
            return s.substring(start, i).toDoubleOrNull()
                ?: throw IllegalArgumentException("数字格式错误")
        }
    }

    /* ---------------- 2. 日期时间 ---------------- */

    fun dateTime(what: String): Pair<Boolean, String> {
        val now = Date()
        val d = SimpleDateFormat("yyyy年M月d日", Locale.CHINA).format(now)
        val w = SimpleDateFormat("EEEE", Locale.CHINA).format(now)
        val t = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(now)
        val answer = when {
            what.contains("星期") || what.contains("周几") || what.contains("周") -> "$d $w"
            what.contains("几点") || what.contains("时间") || what.contains("钟") -> "$d $t"
            else -> "现在是 $d $w $t"
        }
        return true to answer
    }

    /* ---------------- 3. 电量 ---------------- */

    fun battery(context: Context): Pair<Boolean, String> {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (intent == null) {
                false to "读不到电池状态（系统未广播）"
            } else {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
                val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                val src = when (plugged) {
                    BatteryManager.BATTERY_PLUGGED_AC -> "充电器"
                    BatteryManager.BATTERY_PLUGGED_USB -> "USB"
                    BatteryManager.BATTERY_PLUGGED_WIRELESS -> "无线充"
                    else -> "未充电"
                }
                val sb = StringBuilder(if (pct >= 0) "当前电量 $pct%" else "电量未知")
                sb.append(if (charging) "，正在充电（$src）" else "，未充电")
                val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
                if (temp > 0) sb.append("，电池温度 ${String.format(Locale.US, "%.1f", temp)}℃")
                true to sb.toString()
            }
        } catch (e: Exception) {
            false to "读取电量失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /* ---------------- 4. 剪贴板 ---------------- */

    fun copyText(context: Context, text: String): Pair<Boolean, String> {
        val t = text.trim()
        if (t.isEmpty()) return false to "要复制什么内容？"
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("氢Claw", t))
            true to "已复制到剪贴板：${t.take(80)}${if (t.length > 80) "…" else ""}"
        } catch (e: Exception) {
            false to "复制失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /* ---------------- 5~6. 按名称操作应用 ---------------- */

    private data class AppHit(val label: String, val pkg: String)

    private fun queryLaunchable(context: Context): List<AppHit> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = LinkedHashMap<String, AppHit>()
        for (ri in pm.queryIntentActivities(intent, 0)) {
            val pkg = ri.activityInfo?.packageName ?: continue
            val label = try { ri.loadLabel(pm).toString().trim() } catch (_: Exception) { pkg }
            if (label.isNotEmpty() && !seen.containsKey(pkg)) seen[pkg] = AppHit(label, pkg)
        }
        return seen.values.toList()
    }

    private val ALIASES = mapOf(
        "设置" to listOf("设置", "Settings"),
        "微信" to listOf("微信"),
        "相机" to listOf("相机", "Camera"),
        "电话" to listOf("电话", "拨号", "Phone"),
        "短信" to listOf("短信", "信息", "Messages"),
        "浏览器" to listOf("浏览器", "Chrome", "Browser"),
        "相册" to listOf("相册", "图库", "Gallery"),
        "音乐" to listOf("音乐", "Music"),
        "时钟" to listOf("时钟", "Clock"),
        "计算器" to listOf("计算器", "Calculator"),
    )

    private fun resolveApp(context: Context, nameRaw: String): AppHit? {
        val name = nameRaw.trim().trim('"', '\'', '「', '」', '《', '》')
        if (name.isEmpty()) return null
        val apps = queryLaunchable(context)
        val words = ALIASES[name.lowercase()] ?: listOf(name)
        return apps.firstOrNull { it.pkg.equals(name, true) || it.label.equals(name, true) }
            ?: apps.firstOrNull { a -> words.any { w -> a.label.contains(w, true) } }
            ?: apps.firstOrNull { a -> name.length >= 2 && a.label.contains(name, true) }
            ?: apps.firstOrNull { a -> a.label.length >= 2 && name.contains(a.label, true) }
    }

    /** ADB 通道用: 把应用名解析成 (显示名, 包名); 找不到返回 null. */
    fun resolvePackage(context: Context, nameRaw: String): Pair<String, String>? {
        val hit = resolveApp(context, nameRaw) ?: return null
        return hit.label to hit.pkg
    }

    /** 按名字打开应用, 免得小模型猜包名. */
    fun openApp(context: Context, nameRaw: String): Pair<Boolean, String> {
        val hit = resolveApp(context, nameRaw)
            ?: return false to "没找到「${nameRaw.trim()}」这个应用。可以说包名，或先问「手机里有什么软件」。"
        return try {
            val launch = context.packageManager.getLaunchIntentForPackage(hit.pkg)
                ?: return false to "找到 ${hit.label}（${hit.pkg}）但没有启动入口"
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            true to "已打开 ${hit.label}（${hit.pkg}）"
        } catch (e: Exception) {
            false to "打开失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * v0.18.0 系统设置页技能: 直接跳到对应 Settings 页面（不是只给路径）。
     * 以前「打开开发者选项」会被 open_app 猜成 Settings 首页并被语义护栏拦下——只能给路径；
     * 现在它是确定性技能，真的把那一页打开。找不到对应 action 的 ROM 就回退到设置首页并说明。
     */
    fun openSettingPage(context: Context, pageRaw: String): Pair<Boolean, String> {
        val page = pageRaw.trim().lowercase()
        val (action, label) = when (page) {
            "developer" -> "android.settings.APPLICATION_DEVELOPMENT_SETTINGS" to "开发者选项"
            "wifi" -> "android.settings.WIFI_SETTINGS" to "WLAN / WiFi 设置"
            "bluetooth" -> "android.settings.BLUETOOTH_SETTINGS" to "蓝牙设置"
            "sound" -> "android.settings.SOUND_SETTINGS" to "声音设置"
            "display" -> "android.settings.DISPLAY_SETTINGS" to "显示设置"
            "battery" -> "android.settings.BATTERY_SAVER_SETTINGS" to "电池设置"
            "storage" -> "android.settings.INTERNAL_STORAGE_SETTINGS" to "存储设置"
            "location" -> "android.settings.LOCATION_SOURCE_SETTINGS" to "位置信息"
            "accessibility" -> "android.settings.ACCESSIBILITY_SETTINGS" to "无障碍"
            "about" -> "android.settings.DEVICE_INFO_SETTINGS" to "关于手机"
            "apps" -> "android.settings.APPLICATION_SETTINGS" to "应用管理"
            "language" -> "android.settings.LOCALE_SETTINGS" to "语言与输入法"
            "datetime" -> "android.settings.DATE_SETTINGS" to "日期和时间"
            "network" -> "android.settings.DATA_ROAMING_SETTINGS" to "移动网络"
            "security" -> "android.settings.SECURITY_SETTINGS" to "安全设置"
            "home" -> "android.settings.HOME_SETTINGS" to "主屏幕设置"
            // 模型常按用户原话填中文别名, 与工具描述里的中文示例对齐
            "开发者选项", "开发选项" -> "android.settings.APPLICATION_DEVELOPMENT_SETTINGS" to "开发者选项"
            "wlan", "wifi", "无线网络" -> "android.settings.WIFI_SETTINGS" to "WLAN / WiFi 设置"
            "蓝牙" -> "android.settings.BLUETOOTH_SETTINGS" to "蓝牙设置"
            "声音", "音量" -> "android.settings.SOUND_SETTINGS" to "声音设置"
            "显示", "屏幕" -> "android.settings.DISPLAY_SETTINGS" to "显示设置"
            "电池" -> "android.settings.BATTERY_SAVER_SETTINGS" to "电池设置"
            "存储" -> "android.settings.INTERNAL_STORAGE_SETTINGS" to "存储设置"
            "位置", "定位" -> "android.settings.LOCATION_SOURCE_SETTINGS" to "位置信息"
            "无障碍" -> "android.settings.ACCESSIBILITY_SETTINGS" to "无障碍"
            "关于手机", "关于本机" -> "android.settings.DEVICE_INFO_SETTINGS" to "关于手机"
            "应用管理", "应用" -> "android.settings.APPLICATION_SETTINGS" to "应用管理"
            "语言", "输入法" -> "android.settings.LOCALE_SETTINGS" to "语言与输入法"
            "日期", "时间", "日期和时间" -> "android.settings.DATE_SETTINGS" to "日期和时间"
            "移动网络", "网络" -> "android.settings.DATA_ROAMING_SETTINGS" to "移动网络"
            "安全" -> "android.settings.SECURITY_SETTINGS" to "安全设置"
            "主屏幕", "桌面" -> "android.settings.HOME_SETTINGS" to "主屏幕设置"
            else -> return false to "不认识的设置页：$pageRaw（可用 key：developer/wifi/bluetooth/display/battery/about/accessibility 等，或对应中文名）"
        }
        return try {
            val i = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            true to "已打开「$label」设置页"
        } catch (e: Exception) {
            // 部分 ROM 没有该页的 action → 退回设置首页，别把失败说成成功
            try {
                context.startActivity(Intent("android.settings.SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                false to "这台 ROM 没有「$label」的直达入口（${e.message ?: e.javaClass.simpleName}），已退回设置首页。"
            } catch (_: Exception) {
                false to "打开设置页失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    fun stopApp(context: Context, nameRaw: String, kind: PrivKind): Pair<Boolean, String> {
        if (kind == PrivKind.NONE) return false to "强行停止应用需要专家模式（root/Shizuku）"
        val hit = resolveApp(context, nameRaw)
            ?: return false to "没找到「${nameRaw.trim()}」这个应用"
        return Privileged.forceStop(kind, hit.pkg)
    }

    /* ---------------- 7. 系统开关 (专家模式) ---------------- */

    fun systemSwitch(keyRaw: String, on: Boolean, value: String, kind: PrivKind): Pair<Boolean, String> {
        if (kind == PrivKind.NONE) return false to "系统开关需要专家模式（root/Shizuku）"
        when (keyRaw.trim().lowercase()) {
            "wifi" -> {
                val r = Privileged.exec(if (on) "svc wifi enable" else "svc wifi disable", kind, 10_000)
                return if (r.ok) true to "已${if (on) "开启" else "关闭"} WiFi"
                else false to "切换 WiFi 失败：${r.err.trim().ifEmpty { r.out.trim() }}"
            }
            "bluetooth", "bt" -> {
                val r = Privileged.exec(if (on) "svc bluetooth enable" else "svc bluetooth disable", kind, 10_000)
                return if (r.ok) true to "已${if (on) "开启" else "关闭"} 蓝牙"
                else false to "切换蓝牙失败：${r.err.trim().ifEmpty { r.out.trim() }}"
            }
            "gps", "定位" -> {
                val r = Privileged.exec(
                    "settings put secure location_mode ${if (on) 3 else 0}", kind, 10_000)
                return if (r.ok) true to "已${if (on) "开启" else "关闭"} 定位"
                else false to "切换定位失败：${r.err.trim().ifEmpty { r.out.trim() }}"
            }
            "brightness", "亮度" -> {
                val v = value.trim().toIntOrNull()
                    ?: return false to "亮度需要一个 0~255 的数字（如 128）"
                return Privileged.setSetting(kind, "screen_brightness", v.toString())
            }
            else -> return false to "不支持的开关：$keyRaw（支持 wifi / bluetooth / gps / brightness）"
        }
    }

    /* ---------------- 8. 随机数 ---------------- */

    fun random(specRaw: String): Pair<Boolean, String> {
        val s = specRaw.trim()
        val m = Regex("(\\d+)\\s*(?:[-~到]|至)\\s*(\\d+)").find(s)
        if (m != null) {
            val a = m.groupValues[1].toIntOrNull() ?: 1
            val b = m.groupValues[2].toIntOrNull() ?: 6
            if (b < a || b - a > 100_000) {
                return false to "范围不合法（需起点≤终点，且跨度不超过 10 万）"
            }
            return true to "随机数：${(a..b).random()}"
        }
        if (s.contains("骰") || s.isEmpty()) return true to "掷骰子：${(1..6).random()}"
        return true to "随机数：${(1..100).random()}"
    }

    /**
     * 列出手机里装的应用 (有启动入口的): 显示名 + 包名, 去重排序.
     * 用 queryIntentActivities(ACTION_MAIN/CATEGORY_LAUNCHER) 而非全量包, 避免把系统底层组件全倒出来.
     */
    fun listApps(context: Context): Pair<Boolean, String> {
        return try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(intent, 0)
            val seen = LinkedHashMap<String, String>()
            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                val label = try {
                    ri.loadLabel(pm).toString().trim()
                } catch (_: Exception) { pkg }
                if (label.isNotEmpty() && !seen.containsKey(label)) seen[label] = pkg
            }
            if (seen.isEmpty()) {
                return true to "没有读到任何有启动入口的应用（可能系统限制了应用列表查询，或当前是极简系统）。"
            }
            val lines = seen.entries.sortedBy { it.key.lowercase() }.mapIndexed { i, e ->
                "${i + 1}. ${e.key}（${e.value}）"
            }
            val head = "手机上共有 ${seen.size} 个可打开的应用：\n"
            val body = lines.take(100).joinToString("\n") + if (lines.size > 100) "\n… 还有 ${lines.size - 100} 个未列出" else ""
            true to head + body
        } catch (e: Exception) {
            false to "读取应用列表失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * 安装 APK (v0.5.1): 把「找文件 / 下载 / 调安装器 / 错误码翻译」封装成一步.
     *  - target 为 https?:// 链接  -> 下载到应用缓存后经 stdin 流安装 (shell 读不到应用私有目录)
     *  - target 为 / 开头绝对路径  -> shell 直接 pm install (如 /sdcard/Download/xx.apk)
     *  - 其它按文件名关键词在公共下载目录搜索
     * 安装本身必须走 root/Shizuku (pm install 需 shell 权限), kind=NONE 时返回明确指引.
     */
    fun installApk(targetRaw: String, kind: PrivKind): Pair<Boolean, String> {
        val t = targetRaw.trim()
        if (t.isEmpty()) {
            return false to "要安装哪个 APK？请给出：① 文件路径（如 /sdcard/Download/xx.apk）；② 下载链接（https://.../xx.apk）；③ 或文件名关键词（如 微信）"
        }
        if (kind == PrivKind.NONE) {
            return false to "安装 APK 需要 root 或 Shizuku 提权（pm install）：请先在「设置 → 专家模式」开启，并确保 Shizuku 已授权或已 root"
        }
        if (t.startsWith("http://") || t.startsWith("https://")) return downloadAndInstall(t, kind)
        if (t.startsWith("/")) return Privileged.installApk(kind, t)
        // 文件名关键词 -> 搜到第一个就装
        val (found, msg) = Privileged.findApk(kind, t.removeSuffix(".apk").removeSuffix(".APK"))
        return if (found != null) Privileged.installApk(kind, found) else false to msg
    }

    /** 下载 APK 到应用缓存目录后静默安装 (流式写入 pm install 的 stdin). */
    private fun downloadAndInstall(url: String, kind: PrivKind): Pair<Boolean, String> {
        return try {
            // v0.25.5: 与 fetch_url 同口径 SSRF 防护, 防止借 install_apk 探测内网服务
            val conn = WebTools.openPublicConnection(url)
            try {
                if (conn.responseCode !in 200..299) return false to "下载失败：HTTP ${conn.responseCode}"
                val max = 500L * 1024 * 1024
                val len = conn.contentLengthLong
                if (len > max) return false to "文件过大（${len / 1024 / 1024}MB），上限 500MB"
                val tmp = java.io.File.createTempFile("hclaw_install_", ".apk", Privileged.appCacheDir())
                try {
                    conn.inputStream.use { ins ->
                        java.io.FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(256 * 1024)
                            var total = 0L
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > max) return false to "下载超过 500MB 上限，已中止"
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    val (ok, msg) = Privileged.installApkFile(kind, tmp)
                    ok to "$msg（下载自 $url）"
                } finally {
                    tmp.delete()
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            false to "下载失败：${e.message ?: e.javaClass.simpleName}"
        }
    }
}
