package com.hydrogenclaw.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 氢Claw 无障碍操作服务 (v0.0.3).
 *
 * 这是"让点击真正生效"的一层: 网关判定允许 + 用户确认后, 由它调用系统
 * Accessibility API 读取控件树、点击、输入、启动应用、滑动。
 *
 * 权限边界: 本服务只响应氢Claw 自己 App 发来的动作请求 (通过 companion 单例),
 * 不自主监听事件执行操作, 避免变成后台自动点击器; 通知事件仅被动缓存文本供模型按需读取。
 */
class HclawAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected.set(true)
        instance = this
        loadNotifications()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不做自主操作: 只被动记录最后一次事件, 并缓存最近通知供 read_notification 读取
        lastEvent = event?.eventType ?: 0
        if (event?.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            recordNotification(event)
        }
    }

    /** 被动缓存通知文本, 不点通知、不自动处理、不外传. */
    private fun recordNotification(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString().orEmpty()
        val parts = event.text?.map { it?.toString()?.trim().orEmpty() }
            ?.filter { it.isNotEmpty() }.orEmpty()
        var title = ""
        var body = parts.joinToString(" · ")
        // 部分 ROM 的 event.text 为空, 从 parcelableData(Notification) 补标题与正文
        val notification = event.parcelableData as? android.app.Notification
        if (notification != null) {
            val extras = notification.extras
            val t = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            // v0.25.6: Android 17 / 大文本通知的 event.text 常只给截短片段，
            // 需补读 EXTRA_BIG_TEXT / EXTRA_TEXT_LINES，否则通知正文会丢尾巴。
            val text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            val big = extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
            val lines = extras.getCharSequenceArray(android.app.Notification.EXTRA_TEXT_LINES)
                ?.joinToString(" ") { it?.toString()?.trim().orEmpty() }?.trim().orEmpty()
            val b = listOf(text, big, lines).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
            if (t.isNotEmpty()) title = t
            body = when {
                b.isEmpty() -> body
                body.isEmpty() -> b
                body.contains(b) -> body
                b.contains(body) -> b
                else -> "$body · $b"
            }
        }
        val content = listOf(title, body).filter { it.isNotEmpty() }.distinct().joinToString("：")
            .ifEmpty { "(无文本通知)" }
        val now = System.currentTimeMillis()
        synchronized(notifLock) {
            val last = notifications.lastOrNull()
            if (last != null && last.pkg == pkg && last.content == content && now - last.ts < 1500) return
            notifications.addLast(NotifItem(now, pkg, content.take(400)))
            while (notifications.size > 30) notifications.removeFirst()
            saveNotifications()
        }
    }

    /** 通知缓存落盘到应用私有目录, 服务重启后仍可读取最近通知 (零新增权限). */
    private fun saveNotifications() {
        try {
            val arr = org.json.JSONArray()
            synchronized(notifLock) {
                notifications.forEach { item ->
                    arr.put(org.json.JSONObject().apply {
                        put("ts", item.ts)
                        put("pkg", item.pkg)
                        put("content", item.content)
                    })
                }
            }
            File(filesDir, "recent_notifications.jsonl").writeText(arr.toString(), Charsets.UTF_8)
        } catch (_: Exception) { /* 落盘失败不影响内存缓存 */ }
    }

    private fun loadNotifications() {
        try {
            val f = File(filesDir, "recent_notifications.jsonl")
            if (!f.isFile) return
            val arr = org.json.JSONArray(f.readText(Charsets.UTF_8))
            synchronized(notifLock) {
                notifications.clear()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    notifications.addLast(NotifItem(o.optLong("ts"), o.optString("pkg"), o.optString("content")))
                }
                while (notifications.size > 30) notifications.removeFirst()
            }
        } catch (_: Exception) { /* 首次运行或文件损坏时忽略 */ }
    }

    override fun onInterrupt() {}

    /** 用户在系统设置里关闭/重新绑定服务时, 系统不一定回调 onDestroy, 这里同步清掉状态. */
    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected.set(false)
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected.set(false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    /* ==================== 对外状态 ==================== */

    fun describe(): String = buildString {
        append("无障碍服务已连接")
        append(" · 窗口=${rootInActiveWindow?.packageName ?: "无"}")
        append(" · 事件=#$lastEvent")
    }

    /* ==================== 只读操作 ==================== */

    /**
     * 取当前窗口根节点, 带短重试.
     * 确认弹窗 dismiss 的瞬间 rootInActiveWindow 可能短暂为 null,
     * 直接取会误判"无可操作窗口". 等待系统切换完成后再取.
     */
    private fun acquireRoot(): AccessibilityNodeInfo? {
        for (i in 0 until 12) {
            rootInActiveWindow?.let { return it }
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
        return null
    }

    /** 读取当前窗口控件树, 输出精简可读文本 (对齐 Python read_ui). */
    @Synchronized
    fun dumpUi(): Pair<Boolean, String> {
        val root = acquireRoot() ?: return false to "当前无可读取窗口，可能服务刚启动或界面是系统桌面"
        val sb = StringBuilder()
        var count = 0
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 12 || count >= 120) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val id = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
            val label = text.ifEmpty { desc }.ifEmpty { id }
            if (label.isNotEmpty() && (node.isVisibleToUser || node.isClickable)) {
                val flags = buildString {
                    if (node.isClickable) append(" [可点]")
                    if (node.isEditable) append(" [输入]")
                    if (node.isChecked) append(" [已选]")
                }
                sb.append("  ".repeat(depth)).append("• ").append(label.take(60)).append(flags).append('\n')
                count++
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        val out = sb.toString().ifEmpty { "（控件树为空）" }
        return true to out
    }

    /* ==================== 写操作 ==================== */

    /** 点击: target 支持控件文本 / content-desc / resource-id 片段, 或 "x,y" 坐标. */
    @Synchronized
    fun tap(target: String): Pair<Boolean, String> {
        val t = target.trim()
        val coord = Regex("^(\\d+)\\s*[,，]\\s*(\\d+)$").find(t)
        if (coord != null) {
            val x = coord.groupValues[1].toFloat()
            val y = coord.groupValues[2].toFloat()
            return tapCoordinate(x, y)
        }
        val root = acquireRoot() ?: return false to "当前无可操作窗口"
        // 精确文本优先, 再模糊包含
        val found = findNode(root, t, exact = true) ?: findNode(root, t, exact = false)
            ?: return false to "当前界面找不到「$t」"
        val clickable = climbToClickable(found)
            ?: return false to "找到「$t」但它不可点击"
        val ok = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return if (ok) true to "已点击「$t」" else false to "点击未生效：「$t」"
    }

    /** 向当前焦点输入框写文本. */
    @Synchronized
    fun inputText(text: String): Pair<Boolean, String> {
        val root = acquireRoot() ?: return false to "当前无可操作窗口"
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false to "当前界面没有焦点输入框"
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return if (ok) true to "已输入「$text」" else false to "输入未生效"
    }

    /** 启动应用包名. */
    fun launchApp(pkg: String): Pair<Boolean, String> {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?: return false to "未安装 $pkg"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return true to "已启动 $pkg"
    }

    /** 最近一次截屏保存的路径 (供界面显示缩略图). */
    @Volatile
    var lastScreenshotPath: String? = null
        private set

    /**
     * 截取当前屏幕并存为 PNG (Android 11+ 无障碍服务 takeScreenshot).
     * 只读动作, 不需要用户确认; 截图存在应用私有目录, 不会外传.
     */
    @Synchronized
    fun screenshot(): Pair<Boolean, String> {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            return false to "截屏需要 Android 11 及以上（当前系统版本过低，可改用「读取屏幕」）"
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        var detail = "截屏超时（系统未回调）"
        try {
            takeScreenshot(
            android.view.Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hb = result.hardwareBuffer
                        val bmp = android.graphics.Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                            ?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        hb.close()
                        if (bmp == null) {
                            detail = "截屏结果解码失败"
                        } else {
                            val dir = java.io.File(filesDir, "screenshots").apply { mkdirs() }
                            val f = java.io.File(dir, "screen_${System.currentTimeMillis()}.png")
                            f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                            bmp.recycle()
                            lastScreenshotPath = f.absolutePath
                            pruneScreenshots(dir)
                            ok = true
                            detail = "已截屏并保存（${(f.length() / 1024).coerceAtLeast(1)} KB）：${f.name}"
                        }
                    } catch (e: Exception) {
                        detail = "保存截屏失败：${e.message}"
                    }
                    latch.countDown()
                }

                override fun onFailure(errorCode: Int) {
                    detail = "系统拒绝截屏（错误码 $errorCode）"
                    latch.countDown()
                }
            }
        )
        } catch (e: Exception) {
            return false to "系统未授予截屏能力：${e.message ?: e.javaClass.simpleName}（重新开关一次无障碍服务可刷新生效）"
        }
        latch.await(8, java.util.concurrent.TimeUnit.SECONDS)
        return ok to detail
    }

    /** v0.25.7: 截图目录只保留最近 20 张, 避免长期占用私有存储. */
    private fun pruneScreenshots(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("screen_") && f.name.endsWith(".png") }
            ?: return
        if (files.size <= 20) return
        files.sortedByDescending { it.lastModified() }.drop(20).forEach { runCatching { it.delete() } }
    }

    /** 滑动: up/down/left/right, 在屏幕中心附近划一段. */
    fun swipe(direction: String): Pair<Boolean, String> {
        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "up" -> quad(0.5f, 0.75f, 0.5f, 0.25f)
            "down" -> quad(0.5f, 0.25f, 0.5f, 0.75f)
            "left" -> quad(0.8f, 0.5f, 0.2f, 0.5f)
            "right" -> quad(0.2f, 0.5f, 0.8f, 0.5f)
            else -> return false to "方向必须是 up/down/left/right"
        }
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        return if (ok) true to "已滑动 $direction" else false to "系统拒绝手势"
    }

    /* ==================== 内部工具 ==================== */

    private fun quad(x1: Float, y1: Float, x2: Float, y2: Float): FloatArray {
        val m = resources.displayMetrics
        return floatArrayOf(x1 * m.widthPixels, y1 * m.heightPixels,
                            x2 * m.widthPixels, y2 * m.heightPixels)
    }

    private fun tapCoordinate(x: Float, y: Float): Pair<Boolean, String> {
        val path = Path().apply { moveTo(x, y); lineTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return if (dispatchGesture(gesture, null, null)) true to "已点击坐标 ($x,$y)" else false to "坐标点击失败"
    }

    private fun findNode(root: AccessibilityNodeInfo, target: String, exact: Boolean): AccessibilityNodeInfo? {
        val text = root.text?.toString()?.trim().orEmpty()
        val desc = root.contentDescription?.toString()?.trim().orEmpty()
        val id = root.viewIdResourceName?.substringAfterLast('/').orEmpty()
        val hit = listOf(text, desc, id).any {
            if (exact) it.equals(target, ignoreCase = true)
            else it.contains(target, ignoreCase = true)
        }
        if (hit) return root
        for (i in 0 until root.childCount) {
            findNode(root.getChild(i) ?: continue, target, exact)?.let { return it }
        }
        return null
    }

    private fun climbToClickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var guard = 0
        while (cur != null && guard++ < 8) {
            if (cur.isClickable) return cur
            cur = cur.parent
        }
        return null
    }

    private fun findFirstEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (root.isEditable && root.isVisibleToUser) return root
        for (i in 0 until root.childCount) {
            findFirstEditable(root.getChild(i) ?: continue)?.let { return it }
        }
        return null
    }

    /** 读取最近通知 (只读, 来自无障碍通知事件; 需重新开启服务后事件类型才生效). */
    fun recentNotifications(limit: Int = 10): Pair<Boolean, String> {
        val n = limit.coerceIn(1, 30)
        val items = synchronized(notifLock) { notifications.toList().takeLast(n) }
        if (items.isEmpty()) {
            return true to "最近没有收到通知（若从未读到，请重新开关一次无障碍服务以刷新通知事件监听）"
        }
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val body = items.joinToString("\n") { item ->
            val app = appLabel(item.pkg)
            "- ${fmt.format(Date(item.ts))} [$app] ${item.content}"
        }
        return true to "=== 最近 ${items.size} 条通知 ===\n$body"
    }

    private fun appLabel(pkg: String): String = try {
        val pm = packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString().ifEmpty { pkg }
    } catch (_: Exception) { pkg.ifEmpty { "未知应用" } }

    /* ==================== companion ==================== */

    private data class NotifItem(val ts: Long, val pkg: String, val content: String)

    companion object {
        @Volatile
        var instance: HclawAccessibilityService? = null
            private set
        private val connected = AtomicBoolean(false)
        private var lastEvent: Int = 0
        private val notifLock = Any()
        private val notifications = ArrayDeque<NotifItem>()

        val isConnected: Boolean get() = connected.get()

        /** 供 MainActivity 在读取通知时调用; 服务未连接时如实说明. */
        fun readRecentNotifications(limit: Int): Pair<Boolean, String> {
            val svc = instance
            if (!connected.get() || svc == null) {
                return false to "无障碍服务未连接，无法读取通知（请到「设置 → 无障碍」开启氢Claw 操作服务）"
            }
            return svc.recentNotifications(limit)
        }
    }
}
