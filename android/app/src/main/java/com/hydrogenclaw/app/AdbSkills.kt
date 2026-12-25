package com.hydrogenclaw.app

import android.content.Context

/**
 * ADB 通道技能 (v0.9.0): 无障碍服务在某些 ROM/机型上不可用 (被系统解绑、无法点击/输入) 时的替代控制通路.
 *
 * 本质: 用 root / Shizuku 提权执行与 `adb shell` 等价的固定命令——
 *   input tap / input swipe / input text / input keyevent / monkey 启动 / uiautomator dump.
 * 安全约束 (延续项目「不开放任意 shell」原则):
 *  - 只提供固定动作 + 强校验参数 (数字范围 / ASCII 白名单 / 应用名先解析成包名再校验);
 *  - 所有命令经 Privileged.exec 白名单通道, 仍走网关校验 + 确认 + 审计;
 *  - 仅专家模式 (root/Shizuku) 可用, 不提供任意命令拼接.
 */
object AdbSkills {

    private val PKG_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val SAFE_TEXT_RE = Regex("^[A-Za-z0-9@._+:/%,-]+$")

    private fun errOf(r: ShellResult): String =
        r.err.trim().ifEmpty { r.out.trim() }
            .ifEmpty { if (r.timedOut) "执行超时" else "退出码 ${r.code}" }
            .take(160)

    private fun needExpert(kind: PrivKind): String? =
        if (kind == PrivKind.NONE) "ADB 通道需要专家模式（root / Shizuku），请先在设置里开启专家模式" else null

    /* ---------------- 1. 点击 ---------------- */

    fun tap(kind: PrivKind, x: Int, y: Int): Pair<Boolean, String> {
        needExpert(kind)?.let { return false to it }
        if (x !in 0..10000 || y !in 0..10000) return false to "坐标超出范围：($x,$y)"
        val r = Privileged.exec("input tap $x $y", kind, 6000)
        return if (r.ok) true to "已通过 ADB 通道点击 ($x,$y)（${kind.label}）"
        else false to "ADB 点击失败：${errOf(r)}"
    }

    /* ---------------- 2. 滑动 (坐标或方向) ---------------- */

    fun swipe(context: Context, kind: PrivKind,
              direction: String, x1In: Int, y1In: Int, x2In: Int, y2In: Int, msIn: Int): Pair<Boolean, String> {
        needExpert(kind)?.let { return false to it }
        var x1 = x1In; var y1 = y1In; var x2 = x2In; var y2 = y2In
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            val (w, h) = DeviceInfo.currentScreenPx(context)
            if (w <= 0 || h <= 0) return false to "拿不到屏幕尺寸，无法按方向滑动；请给坐标"
            when (direction.trim().lowercase()) {
                "down", "下", "向下" -> { x1 = w / 2; y1 = (h * 0.25).toInt(); x2 = w / 2; y2 = (h * 0.75).toInt() }
                "left", "左", "向左" -> { x1 = (w * 0.8).toInt(); y1 = h / 2; x2 = (w * 0.2).toInt(); y2 = h / 2 }
                "right", "右", "向右" -> { x1 = (w * 0.2).toInt(); y1 = h / 2; x2 = (w * 0.8).toInt(); y2 = h / 2 }
                else -> { x1 = w / 2; y1 = (h * 0.75).toInt(); x2 = w / 2; y2 = (h * 0.25).toInt() }
            }
        }
        if (x1 !in 0..10000 || y1 !in 0..10000 || x2 !in 0..10000 || y2 !in 0..10000)
            return false to "滑动坐标超出范围"
        val ms = msIn.coerceIn(100, 2000)
        val r = Privileged.exec("input swipe $x1 $y1 $x2 $y2 $ms", kind, 8000)
        return if (r.ok) true to "已通过 ADB 通道滑动 ($x1,$y1)→($x2,$y2)，${ms}ms（${kind.label}）"
        else false to "ADB 滑动失败：${errOf(r)}"
    }

    /* ---------------- 3. 输入文字 (仅 ASCII) ---------------- */

    fun text(kind: PrivKind, raw: String): Pair<Boolean, String> {
        needExpert(kind)?.let { return false to it }
        val t = raw.trim().trim('"', '\'', '「', '」')
        if (t.isEmpty()) return false to "要输入什么文字？"
        if (t.length > 200) return false to "一次最多输入 200 个字符"
        if (t.any { it.code !in 0x20..0x7E })
            return false to "ADB input text 只支持英文/数字/ASCII 符号；中文请用无障碍的 input_text，或先复制到剪贴板再粘贴"
        val arg = t.replace(" ", "%s")
        if (!SAFE_TEXT_RE.matches(arg))
            return false to "文字含 shell 特殊字符，已拒绝；请只输入字母/数字/空格和 @._+:/%,-"
        val r = Privileged.exec("input text $arg", kind, 8000)
        return if (r.ok) true to "已通过 ADB 通道输入：$t（${kind.label}）"
        else false to "ADB 输入失败：${errOf(r)}"
    }

    /* ---------------- 4. 按键 ---------------- */

    private val KEYS: Map<String, Pair<Int, String>> = mapOf(
        "home" to (3 to "桌面"), "主页" to (3 to "桌面"), "桌面" to (3 to "桌面"), "home键" to (3 to "桌面"),
        "back" to (4 to "返回"), "返回" to (4 to "返回"), "返回键" to (4 to "返回"),
        "recents" to (187 to "最近任务"), "recent" to (187 to "最近任务"), "最近任务" to (187 to "最近任务"),
        "多任务" to (187 to "最近任务"), "任务列表" to (187 to "最近任务"),
        "enter" to (66 to "回车"), "回车" to (66 to "回车"),
        "power" to (26 to "电源"), "电源" to (26 to "电源"),
        "volume_up" to (24 to "音量+"), "音量+" to (24 to "音量+"),
        "volume_down" to (25 to "音量-"), "音量-" to (25 to "音量-"),
        "menu" to (82 to "菜单"), "菜单" to (82 to "菜单"),
        "backspace" to (67 to "退格"), "del" to (67 to "退格"), "退格" to (67 to "退格"),
        "delete" to (112 to "删除"), "删除" to (112 to "删除"),
        "search" to (84 to "搜索"), "搜索" to (84 to "搜索"),
        "wakeup" to (224 to "唤醒"), "唤醒" to (224 to "唤醒"),
    )

    fun key(kind: PrivKind, raw: String): Pair<Boolean, String> {
        needExpert(kind)?.let { return false to it }
        val rawTrim = raw.trim()
        val normalized = rawTrim.lowercase().let { if (it.endsWith("键") && it.length > 1) it.dropLast(1) else it }
        val hit = KEYS[normalized] ?: KEYS[rawTrim.lowercase()] ?: KEYS[rawTrim]
            ?: rawTrim.toIntOrNull()?.takeIf { it in 1..300 }?.let { it to "keycode $it" }
            ?: return false to "不支持的按键：$raw（支持 返回/桌面/最近任务/回车/电源/音量+/音量-/菜单/退格/删除/搜索/唤醒，或 1~300 的 keycode）"
        val r = Privileged.exec("input keyevent ${hit.first}", kind, 6000)
        return if (r.ok) true to "已通过 ADB 通道按下「${hit.second}」（${kind.label}）"
        else false to "ADB 按键失败：${errOf(r)}"
    }

    /* ---------------- 5. 启动应用 ---------------- */

    fun openApp(context: Context, kind: PrivKind, nameRaw: String): Pair<Boolean, String> {
        needExpert(kind)?.let { return false to it }
        val name = nameRaw.trim()
        if (name.isEmpty()) return false to "要打开哪个应用？"
        val pkg = if (PKG_RE.matches(name)) name else PhoneSkills.resolvePackage(context, name)?.second
        if (pkg == null) return false to "没找到「$name」这个应用；可以说包名，或先问「手机里有什么软件」"
        return Privileged.launchApp(kind, pkg)
    }

    /* ---------------- 6. 读取控件树 / 截屏 / 自检 ---------------- */

    fun dumpUi(kind: PrivKind): Pair<Boolean, String> {
        needExpert(kind)?.let { return false to it }
        return Privileged.dumpUi(kind)
    }

    /** 只读自检: 证明提权 shell 可用 (不点击/不输入). */
    fun selfTest(kind: PrivKind): Pair<Boolean, String> {
        needExpert(kind)?.let { return false to it }
        val r = Privileged.exec("echo hclaw-adb-ok; getprop ro.build.version.sdk", kind, 6000)
        return if (r.ok && r.out.contains("hclaw-adb-ok"))
            true to "（${kind.label}）已连通：SDK ${r.out.trim().lines().lastOrNull()?.trim().orEmpty()}"
        else false to "（${kind.label}）执行失败：${errOf(r)}"
    }

    /* ---------------- 7. 自动回退: 按文本/坐标点击 (uiautomator 定位) ---------------- */

    /** 原始控件树 XML (带 bounds, 供按文本定位). */
    fun dumpXml(kind: PrivKind): Pair<String?, String> {
        needExpert(kind)?.let { return null to it }
        val path = "/data/local/tmp/hclaw_ui.xml"
        val r = Privileged.exec("uiautomator dump $path >/dev/null 2>&1 && cat $path", kind, 15000)
        val xml = r.out
        return if (r.ok && xml.contains("<hierarchy")) xml to "ok"
        else null to "读取控件树失败：${errOf(r)}"
    }

    private fun xmlAttr(tag: String, name: String): String =
        Regex("$name=\"([^\"]*)\"").find(tag)?.groupValues?.get(1).orEmpty()

    private fun unesc(s: String): String = s
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    /** 在 XML 中按文本/content-desc 找节点, 返回中心坐标 (优先完全匹配/可点击节点). */
    private fun findNodeCenter(xml: String, target: String): Pair<Int, Int>? {
        data class Node(val text: String, val desc: String, val clickable: Boolean, val cx: Int, val cy: Int)
        val nodes = ArrayList<Node>()
        for (m in Regex("<node\\b[^>]*>").findAll(xml)) {
            val tag = m.value
            val text = unesc(xmlAttr(tag, "text")).trim()
            val desc = unesc(xmlAttr(tag, "content-desc")).trim()
            val b = Regex("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"").find(tag) ?: continue
            val x1 = b.groupValues[1].toIntOrNull() ?: continue
            val y1 = b.groupValues[2].toIntOrNull() ?: continue
            val x2 = b.groupValues[3].toIntOrNull() ?: continue
            val y2 = b.groupValues[4].toIntOrNull() ?: continue
            if (x2 <= x1 || y2 <= y1) continue
            nodes.add(Node(text, desc, xmlAttr(tag, "clickable") == "true", (x1 + x2) / 2, (y1 + y2) / 2))
        }
        val t = target.trim()
        return (nodes.firstOrNull { it.text == t || it.desc == t }
            ?: nodes.firstOrNull { (it.text.contains(t) || it.desc.contains(t)) && it.clickable }
            ?: nodes.firstOrNull { it.text.contains(t) || it.desc.contains(t) }
            ?: nodes.firstOrNull { t.length >= 2 && (it.text.isNotEmpty() && t.contains(it.text)) }
            )?.let { it.cx to it.cy }
    }

    /**
     * 自动回退点击: 坐标直接点; 文本则先 uiautomator dump 找节点中心再 input tap.
     * 无障碍不可用/受限时由 executeOnDevice 自动调用, 也可由「用 adb 点击 <文本或x,y>」触发.
     */
    fun tapTarget(context: Context, kind: PrivKind, target: String): Pair<Boolean, String> {
        needExpert(kind)?.let { return false to it }
        val t = target.trim()
        if (t.isEmpty()) return false to "缺少点击目标"
        Regex("^\\(?\\s*(-?\\d{1,5})\\s*[,，\\s]\\s*(-?\\d{1,5})\\s*\\)?$").find(t)?.let { m ->
            return tap(kind, m.groupValues[1].toInt(), m.groupValues[2].toInt())
        }
        val (xml, err) = dumpXml(kind)
        if (xml == null) return false to err
        val (cx, cy) = findNodeCenter(xml, t)
            ?: return false to "ADB 通道：界面里没找到「$t」（可先「用 adb 读取界面」看当前控件文本）"
        val r = Privileged.exec("input tap $cx $cy", kind, 6000)
        return if (r.ok) true to "已通过 ADB 通道点击「$t」($cx,$cy)（uiautomator 定位，${kind.label}）"
        else false to "ADB 点击「$t」失败：${errOf(r)}"
    }
}
