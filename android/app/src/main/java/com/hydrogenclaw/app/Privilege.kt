package com.hydrogenclaw.app

import android.content.Context
import android.content.pm.PackageManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/** 提权通道类型. */
enum class PrivKind(val label: String) { NONE("未开启"), ROOT("root"), SHIZUKU("Shizuku") }

/** 一次 shell 执行结果. */
data class ShellResult(
    val code: Int,
    val out: String,
    val err: String = "",
    val timedOut: Boolean = false,
    /** v0.25.5: 输出超过 maxOutBytes 时已截断, 防止大文件/大 dumpsys 撑爆内存. */
    val truncated: Boolean = false,
) {
    val ok: Boolean get() = !timedOut && code == 0
}

/**
 * 提权执行层 (专家模式): 用 root (su) 或 Shizuku (ADB 调试权限) 执行受限 shell 命令.
 *
 * 权限边界 (与网关配合):
 *  - 只有用户在「模型设置 → 专家模式」里明确开启后才可用; 默认关闭.
 *  - 走这里的每个动作仍然要经网关校验 + 用户确认 + 全量审计.
 *  - 只暴露白名单化的具体能力: 截屏 / 坐标点击 / 系统按键 / 强停应用 / 白名单设置 /
 *    启动应用 / 读取控件树; 不向模型开放任意 shell 命令.
 *
 * 通道探测:
 *  - root: 依次尝试 `su -c id` (Magisk / 常见 root) 与 `su 0 sh -c id` (AOSP su 语法).
 *  - Shizuku: Shizuku.pingBinder() + checkSelfPermission() == GRANTED.
 */
object Privileged {

    private lateinit var appCtx: Context

    @Volatile var rootAvailable: Boolean = false
        private set
    @Volatile var shizukuAlive: Boolean = false
        private set
    @Volatile var shizukuGranted: Boolean = false
        private set

    /** 当前生效的提权通道 (由专家模式开关设置). */
    @Volatile var activeKind: PrivKind = PrivKind.NONE

    /** 最近一次提权截屏保存的文件路径. */
    @Volatile var lastShotPath: String? = null
        private set

    /** 应用缓存目录 (供安装 skill 下载临时 APK 用). */
    fun appCacheDir(): File = appCtx.cacheDir

    /** 可用的 su 调用形式: ["-c"] 或 ["0","sh","-c"] 等. */
    @Volatile private var suArgs: List<String>? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    /* ==================== 探测 ==================== */

    /** 探测 root: 找到一种能返回 uid=0 的 su 调用方式即视为可用. */
    @Synchronized
    fun detectRoot(): Boolean {
        if (rootAvailable && suArgs != null) return true
        val styles = listOf(listOf("-c"), listOf("0", "sh", "-c"), listOf("root", "sh", "-c"))
        for (style in styles) {
            val r = runRaw(arrayOf("su") + style + "id", 4000)
            if (!r.timedOut && r.code == 0 &&
                r.out.toString(Charsets.UTF_8).contains("uid=0")) {
                suArgs = style
                rootAvailable = true
                return true
            }
        }
        rootAvailable = false
        suArgs = null
        return false
    }

    /** 探测 Shizuku 服务是否在运行、是否已授权. */
    fun refreshShizuku(): Boolean {
        return try {
            val alive = rikka.shizuku.Shizuku.pingBinder()
            shizukuAlive = alive
            shizukuGranted = alive && rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            alive
        } catch (e: Throwable) {
            shizukuAlive = false
            shizukuGranted = false
            false
        }
    }

    /* ==================== 执行 ==================== */

    /** 在指定通道执行一条 shell 命令 (命令字符串会交给 `sh -c` 解析). */
    fun exec(cmd: String, kind: PrivKind = activeKind, timeoutMs: Long = 8000,
             maxOutBytes: Int = DEFAULT_MAX_OUT): ShellResult {
        val r = runRaw(cmd, kind, timeoutMs, maxOutBytes)
        return ShellResult(r.code, r.out.toString(Charsets.UTF_8), r.err, r.timedOut, r.truncated)
    }

    private const val DEFAULT_MAX_OUT = 256 * 1024
    private const val MAX_ERR_OUT = 64 * 1024

    private class ProcOut(val code: Int, val out: ByteArray, val err: String,
                          val timedOut: Boolean, val truncated: Boolean = false)

    private fun runRaw(cmd: String, kind: PrivKind, timeoutMs: Long,
                       maxOutBytes: Int = DEFAULT_MAX_OUT): ProcOut {
        when (kind) {
            PrivKind.ROOT -> {
                val style = suArgs ?: return ProcOut(-1, ByteArray(0), "root 不可用：未检测到可用的 su", false)
                return runRaw(arrayOf("su") + style + cmd, timeoutMs, maxOutBytes)
            }
            PrivKind.SHIZUKU -> {
                if (!refreshShizuku() || !shizukuGranted) {
                    return ProcOut(-1, ByteArray(0), "Shizuku 未运行或未授权", false)
                }
                val p: Process = try {
                    rikka.shizuku.HclawShizuku.newProcess(arrayOf("sh", "-c", cmd))
                } catch (e: Throwable) {
                    return ProcOut(-1, ByteArray(0), "Shizuku 执行失败：${e.message ?: e.javaClass.simpleName}", false)
                }
                return waitAndRead(p, timeoutMs, maxOutBytes)
            }
            PrivKind.NONE -> return ProcOut(-1, ByteArray(0), "专家模式未开启", false)
        }
    }

    private fun runRaw(cmd: Array<String>, timeoutMs: Long,
                       maxOutBytes: Int = DEFAULT_MAX_OUT): ProcOut {
        val p: Process = try {
            ProcessBuilder(*cmd).start()
        } catch (e: Exception) {
            // 常见: su 不存在 / app 无权执行 su (DAC) → 视为不可用, 不抛崩
            return ProcOut(-1, ByteArray(0), e.message ?: e.javaClass.simpleName, false)
        }
        return waitAndRead(p, timeoutMs, maxOutBytes)
    }

    /** 流式限量读取 stdout/stderr: 超过上限立即停读并终止子进程, 避免大输出把内存撑爆. */
    private fun waitAndRead(p: Process, timeoutMs: Long, maxOutBytes: Int): ProcOut {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val truncated = java.util.concurrent.atomic.AtomicBoolean(false)
        fun drain(input: java.io.InputStream?, buf: ByteArrayOutputStream, limit: Int, killOnLimit: Boolean) {
            if (input == null) return
            try {
                input.use { s ->
                    val tmp = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = s.read(tmp)
                        if (n < 0) break
                        val take = minOf(n, (limit - total).coerceAtLeast(0))
                        if (take > 0) { buf.write(tmp, 0, take); total += take }
                        if (total >= limit) {
                            truncated.set(true)
                            if (killOnLimit) try { p.destroyForcibly() } catch (_: Exception) { }
                            break
                        }
                    }
                }
            } catch (_: Exception) { }
        }
        val tOut = Thread { drain(p.inputStream, outBuf, maxOutBytes, true) }
        val tErr = Thread { drain(p.errorStream, errBuf, MAX_ERR_OUT, false) }
        // 坑: ShizukuRemoteProcess 没重写 waitFor(long, TimeUnit), 继承的默认实现会立刻返回 false
        // (还会把进程当超时杀掉). 改为在独立线程里阻塞调用 waitFor(), 主线程 join 限时.
        val waiter = Thread { try { p.waitFor() } catch (_: Throwable) { } }
        listOf(tOut, tErr, waiter).forEach { it.isDaemon = true; it.start() }
        try { waiter.join(timeoutMs) } catch (_: InterruptedException) { }
        val finished = !waiter.isAlive
        if (!finished) {
            try { p.destroyForcibly() } catch (_: Exception) { }
        }
        try { tOut.join(1500) } catch (_: Exception) { }
        try { tErr.join(1500) } catch (_: Exception) { }
        val code = if (finished) try { p.exitValue() } catch (_: Throwable) { -1 } else -1
        android.util.Log.i("HclawPriv", "proc finished=$finished code=$code out=${outBuf.size()}B err=${errBuf.size()}B truncated=${truncated.get()} timeout=${timeoutMs}ms")
        return ProcOut(code, outBuf.toByteArray(), errBuf.toString("UTF-8"), !finished, truncated.get())
    }

    private fun failMsg(r: ShellResult): String = r.err.trim().ifEmpty { r.out.trim() }
        .ifEmpty { if (r.timedOut) "执行超时" else "退出码 ${r.code}" }.take(140)

    private fun failMsg(r: ProcOut): String = r.err.trim().ifEmpty { r.out.toString(Charsets.UTF_8).trim() }
        .ifEmpty { if (r.timedOut) "执行超时" else "退出码 ${r.code}" }.take(140)

    /* ==================== 能力 (全部白名单化) ==================== */

    /**
     * 提权截屏: `screencap -p` 直接从 stdout 读 PNG 字节, 存到应用私有目录.
     * 不依赖无障碍服务; 只读动作, 不走确认.
     */
    fun screenshot(kind: PrivKind): Pair<File?, String> {
        val r = runRaw("screencap -p", kind, 12000, 24 * 1024 * 1024)
        if (r.timedOut) return null to "提权截屏超时"
        if (r.code != 0) return null to "提权截屏失败：${failMsg(r)}"
        val b = r.out
        val isPng = b.size > 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
        if (!isPng) return null to "提权截屏返回的不是 PNG（${b.size} 字节）：${r.err.trim().take(80)}"
        return try {
            val dir = File(appCtx.filesDir, "screenshots").apply { mkdirs() }
            val f = File(dir, "screen_${System.currentTimeMillis()}.png")
            f.writeBytes(b)
            lastShotPath = f.absolutePath
            f to "已截屏并保存（${(b.size / 1024).coerceAtLeast(1)} KB）：${f.name}（${kind.label} 提权截图）"
        } catch (e: Exception) {
            null to "保存截屏失败：${e.message}"
        }
    }

    /** 提权坐标点击: `input tap x y`. */
    fun tapXY(kind: PrivKind, x: Int, y: Int): Pair<Boolean, String> {
        val r = exec("input tap $x $y", kind, 6000)
        return if (r.ok) true to "已点击坐标 ($x,$y)（${kind.label} 提权）"
        else false to "坐标点击失败：${failMsg(r)}"
    }

    /** 系统按键: home / back / recents / enter. */
    fun pressKey(kind: PrivKind, key: String): Pair<Boolean, String> {
        val code = when (key.trim().lowercase()) {
            "home" -> 3
            "back" -> 4
            "recents" -> 187
            "enter" -> 66
            else -> return false to "不支持的按键：$key（支持 home/back/recents/enter）"
        }
        val r = exec("input keyevent $code", kind, 6000)
        return if (r.ok) true to "已按下系统键「$key」"
        else false to "按键失败：${failMsg(r)}"
    }

    private val PKG_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    /** 强行停止应用: `am force-stop` + 回读 pidof 确认. */
    fun forceStop(kind: PrivKind, pkg: String): Pair<Boolean, String> {
        if (!PKG_RE.matches(pkg)) return false to "包名不合法：$pkg"
        val r = exec("am force-stop $pkg", kind, 8000)
        if (!r.ok) return false to "强行停止失败：${failMsg(r)}"
        val pid = exec("pidof $pkg", kind, 4000)
        val alive = pid.out.trim().isNotEmpty()
        return if (alive) true to "已发送强行停止 $pkg（回读：进程仍在 ${pid.out.trim()}）"
        else true to "已强行停止 $pkg（回读确认进程已退出）"
    }

    /** 白名单系统设置: 仅亮度与息屏时间, 值做范围校验, 写后回读比对. */
    private val SETTING_NS = mapOf(
        "screen_brightness" to "system",
        "screen_off_timeout" to "system",
    )

    fun setSetting(kind: PrivKind, key: String, value: String): Pair<Boolean, String> {
        val ns = SETTING_NS[key] ?: return false to
            "不支持的设置项：$key（专家模式仅支持 ${SETTING_NS.keys.joinToString(" / ")}）"
        val v = value.trim()
        when (key) {
            "screen_brightness" -> if (v.toIntOrNull()?.let { it in 0..255 } != true)
                return false to "screen_brightness 取值必须是 0~255 的整数"
            "screen_off_timeout" -> if (v.toIntOrNull()?.let { it in 5000..1800000 } != true)
                return false to "screen_off_timeout 取值必须是 5000~1800000 之间的毫秒整数"
        }
        val r = exec("settings put $ns $key $v", kind, 6000)
        if (!r.ok) return false to "修改设置失败：${failMsg(r)}"
        val back = exec("settings get $ns $key", kind, 4000)
        val got = back.out.trim()
        return if (got == v) true to "已修改 $key=$v（回读一致）"
        else false to "修改 $key=$v 后回读为 $got，不一致"
    }

    /** 提权启动应用 (monkey 发 LAUNCHER intent). */
    fun launchApp(kind: PrivKind, pkg: String): Pair<Boolean, String> {
        if (!PKG_RE.matches(pkg)) return false to "包名不合法：$pkg"
        val r = exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1", kind, 8000)
        return if (r.ok && (r.out.contains("Events injected: 1") || r.err.contains("Events injected: 1")))
            true to "已启动 $pkg（${kind.label} 提权）"
        else false to "启动失败：${failMsg(r)}"
    }

    /* ==================== APK 静默安装 (v0.5.1) ==================== */

    /** 路径安全校验: 拒绝引号/分号/管道/变量展开等注入字符. */
    private val APK_PATH_SAFE = Regex("^[^'\"`;|&$\\n\\r]+$")

    /** pm install 常见错误码 -> 人话 + 用户可操作的修复指引. */
    private fun installFailReason(code: String): String = when {
        code.contains("USER_RESTRICTED") ->
            "系统限制了安装：小米/红米请到 开发者选项 打开「USB 调试（安全设置）」；OPPO/一加请关闭「权限监控」；并到 设置→应用→本应用 确认「安装未知应用」已允许"
        code.contains("INSUFFICIENT_STORAGE") -> "存储空间不足，请清理后重试"
        code.contains("INVALID_APK") || code.contains("PARSE_FAILED") -> "APK 文件损坏或不是有效安装包"
        code.contains("UPDATE_INCOMPATIBLE") -> "与已安装应用签名冲突，需先卸载旧版再安装"
        code.contains("VERSION_DOWNGRADE") -> "版本号低于已装版本，需先卸载旧版"
        code.contains("ALREADY_EXISTS") -> "应用已存在"
        code.contains("ABORTED") -> "安装被取消或被系统中断"
        code.contains("NO_MATCHING_ABIS") -> "APK 与本机 CPU 架构不兼容（如 arm64 包装到 x86 模拟器）"
        else -> "系统拒绝安装"
    }

    /** 解析 pm install 输出: Success / Failure [INSTALL_FAILED_XXX: msg] / 非标准异常文本. */
    private fun parsePmInstall(out: String, err: String): Pair<Boolean, String> {
        val t = (out + "\n" + err).trim()
        return when {
            t.contains("Success") -> true to "安装成功"
            else -> {
                val m = Regex("Failure \\[([A-Z_]+)(?::\\s*([^\\]]*))?\\]").find(t)
                    ?: Regex("INSTALL_(?:FAILED|PARSE_FAILED)_[A-Z_]+").find(t)
                if (m != null) {
                    val c = if (m.groupValues.size > 1 && m.groupValues[1].isNotEmpty()) m.groupValues[1] else m.value
                    val detail = if (m.groupValues.size > 2) m.groupValues[2].trim() else ""
                    false to "安装失败：${installFailReason(c)}（错误码 $c${if (detail.isNotEmpty()) "：$detail" else ""}）"
                } else if (t.contains("Failed to parse") || t.contains("parse APK") || t.contains("not a valid APK")) {
                    false to "安装失败：${installFailReason("PARSE_FAILED")}（文件损坏、不是 APK，或扩展名与内容不符）"
                } else if (t.contains("Can't open file") || t.contains("Unable to open file") || t.contains("no access to")) {
                    false to "安装失败：系统无法读取该文件（存储权限/SELinux 限制）。请把 APK 放到 /sdcard/Download/ 后重试"
                } else false to "安装失败：${t.take(140).ifEmpty { "pm install 无输出" }}"
            }
        }
    }

    /**
     * 静默安装 shell 可读路径上的 APK.
     * 两步法而非直接 `pm install <path>`: pm 运行在 system_server, 读不了 /sdcard (FUSE,
     * SELinux avc denied); 也避免 `cat | pm` 管道在 Shizuku 远端 sh 下的解析不一致.
     * 先 cp 到 /data/local/tmp (system_server 可读), 再 pm install, 最后清理.
     */
    fun installApk(kind: PrivKind, apkPath: String): Pair<Boolean, String> {
        val p = apkPath.trim()
        if (p.isEmpty()) return false to "缺少 APK 路径"
        if (!p.endsWith(".apk", ignoreCase = true)) return false to "不是 .apk 文件：$p"
        if (!APK_PATH_SAFE.matches(p)) return false to "路径含非法字符，已拒绝执行"
        val chk = exec("[ -f '$p' ] && stat -c %s '$p'", kind, 6000)
        val size = chk.out.trim().toLongOrNull()
        if (!chk.ok || size == null) return false to "找不到 APK 文件或不可读：$p（${failMsg(chk)}）"
        if (size < 1024) return false to "文件太小（$size 字节），不是有效 APK"
        val tmp = "/data/local/tmp/hclaw_install.apk"
        val cp = exec("cp '$p' $tmp", kind, 60_000)
        if (!cp.ok) return false to "复制 APK 到安装暂存区失败：${failMsg(cp)}"
        try {
            val r = exec("pm install -r $tmp", kind, 120_000)
            val (ok, msg) = parsePmInstall(r.out, r.err)
            val sizeLabel = if (size >= 1024 * 1024) "${size / 1024 / 1024}MB" else "${size / 1024}KB"
            return ok to "$msg（$p，$sizeLabel）"
        } finally {
            exec("rm -f $tmp", kind, 5000)
        }
    }

    /**
     * 静默安装应用私有目录里的 APK 文件 (shell 读不到 app 私有目录时走 stdin 流):
     * `pm install -r -S <size>` 从 stdin 灌入 APK 字节流 —— 与 adb install 同机制.
     */
    fun installApkFile(kind: PrivKind, file: File): Pair<Boolean, String> {
        if (!file.exists()) return false to "APK 文件不存在：${file.name}"
        val size = file.length()
        if (size < 1024) return false to "APK 文件太小（$size 字节）"
        val head = ByteArray(4)
        file.inputStream().use { it.read(head) }
        // ZIP/APK magic: 'P' 'K' 0x03 0x04
        if (head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) {
            return false to "文件不是 APK/ZIP 格式：${file.name}"
        }
        return installApkStream(kind, size) { out -> file.inputStream().use { it.copyTo(out) } }
    }

    private fun installApkStream(
        kind: PrivKind, size: Long, writer: (java.io.OutputStream) -> Unit
    ): Pair<Boolean, String> {
        val cmd = "pm install -r -S $size"
        val p: Process = try {
            when (kind) {
                PrivKind.ROOT -> {
                    val style = suArgs ?: return false to "root 不可用：未检测到可用的 su"
                    ProcessBuilder(*arrayOf("su") + style + cmd).start()
                }
                PrivKind.SHIZUKU -> {
                    if (!refreshShizuku() || !shizukuGranted) return false to "Shizuku 未运行或未授权"
                    rikka.shizuku.HclawShizuku.newProcess(arrayOf("sh", "-c", cmd))
                }
                PrivKind.NONE -> return false to "专家模式未开启"
            }
        } catch (e: Throwable) {
            return false to "启动安装进程失败：${e.message ?: e.javaClass.simpleName}"
        }
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val tOut = Thread { try { p.inputStream.use { it.copyTo(outBuf) } } catch (_: Exception) { } }
        val tErr = Thread { try { p.errorStream.use { it.copyTo(errBuf) } } catch (_: Exception) { } }
        // stdin 灌 APK 字节流; 写完必须关流, pm 才会开始安装
        val tIn = Thread {
            try { p.outputStream.use { writer(it); it.flush() } } catch (_: Exception) { }
        }
        listOf(tOut, tErr, tIn).forEach { it.isDaemon = true; it.start() }
        val waiter = Thread { try { p.waitFor() } catch (_: Throwable) { } }
        waiter.isDaemon = true; waiter.start()
        try { waiter.join(120_000) } catch (_: InterruptedException) { }
        val finished = !waiter.isAlive
        if (!finished) { try { p.destroyForcibly() } catch (_: Exception) { } }
        try { tOut.join(1500) } catch (_: Exception) { }
        try { tErr.join(1500) } catch (_: Exception) { }
        if (!finished) return false to "安装超时（120s），大 APK 或系统卡顿时可稍后查应用列表确认"
        return parsePmInstall(outBuf.toString(Charsets.UTF_8), errBuf.toString(Charsets.UTF_8))
    }

    /**
     * 按关键词在公共下载目录找 APK (shell find, 不受应用 scoped storage 限制).
     * 返回 (找到的路径或 null, 说明). 关键词已过滤, 无注入风险.
     */
    fun findApk(kind: PrivKind, keyword: String): Pair<String?, String> {
        val safe = keyword.replace(Regex("[^A-Za-z0-9_\\u4e00-\\u9fa5\\-]"), "").trim()
        if (safe.isEmpty()) return null to "文件名关键词为空，无法搜索 APK"
        val r = exec(
            "find /sdcard/Download /sdcard/Downloads /storage/emulated/0/Download /sdcard -maxdepth 3 -name '*$safe*.apk' 2>/dev/null | head -3",
            kind, 12_000
        )
        val lines = r.out.trim().lines().filter { it.startsWith("/") }
        return if (lines.isEmpty()) null to "没找到文件名含「$safe」的 APK（已搜 /sdcard/Download 等目录）。请给出完整路径或下载链接"
        else lines.first() to "找到 ${lines.size} 个候选 APK，使用：${lines.first()}"
    }

    /** 提权读取控件树: uiautomator dump 后解析节点文本与 [可点]/[输入]. */
    fun dumpUi(kind: PrivKind): Pair<Boolean, String> {
        val path = "/data/local/tmp/hclaw_ui.xml"
        val r = exec("uiautomator dump $path >/dev/null 2>&1 && cat $path", kind, 15000)
        val xml = r.out
        if (!r.ok || !xml.contains("<hierarchy")) return false to "提权读取控件树失败：${failMsg(r)}"
        val lines = ArrayList<String>()
        for (m in Regex("<node\\b[^>]*>").findAll(xml)) {
            val tag = m.value
            val text = unescape(attr(tag, "text"))
            val desc = unescape(attr(tag, "content-desc"))
            val id = attr(tag, "resource-id").substringAfterLast('/')
            val label = text.ifEmpty { desc }.ifEmpty { id }
            if (label.isEmpty()) continue
            val flags = buildString {
                if (attr(tag, "clickable") == "true") append(" [可点]")
                if (attr(tag, "editable") == "true" || attr(tag, "class").contains("EditText")) append(" [输入]")
            }
            lines.add("• ${label.take(60)}$flags")
            if (lines.size >= 120) break
        }
        return true to lines.joinToString("\n").ifEmpty { "（控件树为空）" }
    }

    private fun attr(tag: String, name: String): String =
        Regex("$name=\"([^\"]*)\"").find(tag)?.groupValues?.get(1).orEmpty()

    private fun unescape(s: String): String = s
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}
