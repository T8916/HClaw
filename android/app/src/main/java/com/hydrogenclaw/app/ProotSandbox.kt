package com.hydrogenclaw.app

import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * proot 嵌入式 Linux (v0.12.0).
 *
 * 目的: 让氢Claw 在**不依赖 PC**的情况下拥有一个可用的 Linux 用户态 ——
 * 有 adb 客户端、有 sh/coreutils，才谈得上「adb 本地回环自连」形成自包含控制闭环
 * (见 [AdbLoopback] 与根目录 README.md)。
 *
 * 这里只解决三件事:
 *  1. **定位**: proot 二进制与 rootfs 到底在哪、能不能执行;
 *  2. **自检**: 真跑一次 `proot --version` 与 `uname -m`，用结果说话，不猜;
 *  3. **固定命令执行**: 只放行自检与 adb 的少数动词，**不对外暴露任意 shell**
 *     (项目红线: 不开放任意 shell；[run] 是 private，公开入口只有 selfCheck / adb)。
 *
 * Android 10 (API 29) 起的 W^X 限制: **应用私有目录里的文件不能 execve**。
 * 所以 proot 二进制只有两种合法位置:
 *   a) 随 APK 打包成 `libproot.so` 放进 lib 目录 (nativeLibraryDir，可执行) —— 推荐;
 *   b) 由 root/Shizuku 拷到 /data/local/tmp 后执行 —— 极客路径，需专家模式。
 * 把 proot 直接 push 到 /data/data/.../files/proot/bin 是**跑不起来**的，[status] 会明说这一点。
 */
data class ProotStatus(
    /** 找到的 proot 二进制 (null = 没找到) */
    val bin: File?,
    /** 来源: apk-lib / app-files / tmp-copy / 无 */
    val binSource: String,
    /** rootfs 目录是否就绪 (有 /bin 或 /usr/bin) */
    val rootfsReady: Boolean,
    /** rootfs 里是否有 adb 客户端 */
    val adbInside: Boolean,
    /** 二进制位置是否满足 API 29+ 的 exec 限制 (仅静态判断，真跑以 selfCheck 为准) */
    val execLikely: Boolean,
    val note: String,
) {
    val ready: Boolean get() = bin != null && rootfsReady
}

object ProotSandbox {

    /** 与网关/文档共用的固定 adb 动词白名单 (不接受任意参数拼接). */
    private val ADB_VERBS = setOf("connect", "pair", "devices", "disconnect", "kill-server", "start-server")

    fun base(ctx: Context): File = File(ctx.filesDir, "proot")
    fun binDir(ctx: Context): File = File(base(ctx), "bin")
    fun rootfs(ctx: Context): File = File(base(ctx), "rootfs")
    fun homeDir(ctx: Context): File = File(base(ctx), "home")
    fun tmpDir(ctx: Context): File = File(ctx.cacheDir, "proot-tmp")

    /**
     * rootfs 里的 `bin/sh`、`usr/bin/xxx` 大多是**绝对软链**（→ /bin/busybox）。
     * 在宿主视角看它们是悬空的，`File.exists()` 会返回 false —— 但在 proot 里是好的。
     * 所以判断"在不在"必须用不跟随软链的语义。
     */
    fun present(f: File): Boolean = f.exists() || try {
        java.nio.file.Files.isSymbolicLink(f.toPath())
    } catch (_: Throwable) { false }

    private fun nativeLibProot(ctx: Context): File? = try {
        val dir = ctx.applicationInfo.nativeLibraryDir
        if (dir.isNullOrBlank()) null
        else listOf("libproot.so", "libproot-bin.so", "proot")
            .map { File(dir, it) }
            .firstOrNull { it.isFile }
    } catch (_: Throwable) { null }

    private fun appFilesProot(ctx: Context): File? =
        binDir(ctx).listFiles()?.firstOrNull { it.isFile && (it.name == "proot" || it.name.startsWith("proot")) }

    /** 是否有可用的 rootfs (只看目录结构，不执行). */
    private fun rootfsLooksReady(ctx: Context): Boolean {
        val r = rootfs(ctx)
        return present(File(r, "bin/sh")) || present(File(r, "usr/bin/sh")) || present(File(r, "bin/busybox"))
    }

    private fun adbLooksPresent(ctx: Context): Boolean {
        val r = rootfs(ctx)
        return listOf("usr/bin/adb", "usr/local/bin/adb", "bin/adb", "usr/bin/adb.bin")
            .any { present(File(r, it)) }
    }

    /**
     * 当前状态. 注意 [ProotStatus.execLikely] 只是一个静态判断:
     * 私有目录 + targetSdk>=29 时 Android 会拒绝 execve，真跑一次 [selfCheck] 才算数.
     */
    fun status(ctx: Context): ProotStatus {
        val lib = nativeLibProot(ctx)
        val files = if (lib == null) appFilesProot(ctx) else null
        val bin = lib ?: files
        val source = when {
            lib != null -> "apk-lib"
            files != null -> "app-files"
            else -> "无"
        }
        val rootfsOk = rootfsLooksReady(ctx)
        val adbOk = adbLooksPresent(ctx)
        val targetSdk = ctx.applicationInfo.targetSdkVersion
        val execLikely = when {
            lib != null -> true                       // nativeLibraryDir 允许执行
            files != null && targetSdk < Build.VERSION_CODES.Q -> true
            files != null -> false                    // API 29+ W^X: 私有目录不可执行
            else -> false
        }
        val note = when {
            bin == null ->
                "未找到 proot 二进制。两种放法：① 打包成 libproot.so 放进 jniLibs（推荐，可执行为 native lib）；② 用 root/Shizuku 拷到 /data/local/tmp 执行。"
            !execLikely ->
                "proot 在应用私有目录，但本机 targetSdk=$targetSdk ≥ 29，Android 会拒绝执行该目录下的文件（W^X）。请改打包为 libproot.so，或用 root 拷到 /data/local/tmp。"
            !rootfsOk ->
                "proot 已就位（$source），但 rootfs 未就绪：需要把 Alpine/Debian 的 minirootfs 解到 ${rootfs(ctx).absolutePath}（内含 bin/sh）。"
            !adbOk ->
                "proot + rootfs 已就绪，但 rootfs 里没有 adb 客户端；在 rootfs 内装 android-tools 后才能做回环自连。"
            else -> "proot + rootfs + adb 就绪，可以尝试回环自连。"
        }
        return ProotStatus(bin, source, rootfsOk, adbOk, execLikely, note)
    }

    /**
     * 自检: 真跑 proot.
     * 返回 (成功?, 可读结果) —— 失败时给出"下一步该干什么"，不含堆栈.
     */
    fun selfCheck(ctx: Context): Pair<Boolean, String> {
        val st = status(ctx)
        val bin = st.bin ?: return false to st.note
        val r = run(ctx, bin, listOf("--version"), 8000)
        if (!r.ok) {
            val err = r.err.ifBlank { r.out }.trim().take(200)
            return false to "proot 执行失败：${err.ifEmpty { "退出码 ${r.code}" }}\n\n${st.note}"
        }
        val ver = r.out.lineSequence().map { it.trim() }.firstOrNull { (it.contains("PRoot", true) || it.contains("proot", true)) && !it.contains("http") }?.trim().orEmpty()
        if (!st.rootfsReady) {
            return false to "proot 可用（$ver），但 rootfs 未就绪。\n${st.note}"
        }
        // rootfs 能起来才算真通
        val probe = runInRoot(ctx, bin, "echo hclaw-proot-ok; uname -m; id -u", 12000)
        return if (probe.ok && probe.out.contains("hclaw-proot-ok")) {
            val lines = probe.out.trim().lines().filter { it.isNotBlank() }
            true to "proot 自检通过：${ver}\nrootfs 可启动（arch=${lines.getOrNull(1) ?: "?"} · uid=${lines.getOrNull(2) ?: "?"}）" +
                if (st.adbInside) "\nadb 客户端：已安装" else "\nadb 客户端：未安装（回环自连前需在 rootfs 内装 android-tools）"
        } else {
            val err = probe.err.ifBlank { probe.out }.trim().take(240)
            false to "proot 能启动但 rootfs 起不来：${err.ifEmpty { "退出码 ${probe.code}" }}\n${st.note}"
        }
    }

    /**
     * 在 rootfs 内执行 adb 的固定动词 (供 [AdbLoopback] 使用).
     * 参数在调用方已做数字/长度校验, 这里再做一次动词白名单兜底 —— 双保险, 与网关同一原则.
     */
    fun adb(ctx: Context, args: List<String>, timeoutMs: Long = 20000): ShellResult {
        val verb = args.firstOrNull()?.lowercase().orEmpty()
        if (verb !in ADB_VERBS) return ShellResult(2, "", "不允许的 adb 动词：$verb")
        args.drop(1).forEach {
            if (!it.matches(Regex("^[0-9A-Za-z.:_\\-]{1,64}$")))
                return ShellResult(3, "", "参数含非法字符：$it")
        }
        val st = status(ctx)
        val bin = st.bin ?: return ShellResult(4, "", st.note)
        if (!st.rootfsReady) return ShellResult(5, "", st.note)
        val script = (listOf("adb") + args).joinToString(" ")
        return runInRoot(ctx, bin, script, timeoutMs)
    }

    /**
     * v0.20.0 嵌入式 Linux 控制台入口: 在 Alpine rootfs 内执行用户输入的命令。
     *
     * 与宿主 Android 安全边界的区别（必须讲清）:
     *  - `GeekSkills.run_shell` 走的是**宿主 Android shell**，严格白名单，绝不开放任意 shell；
     *  - 本方法跑在 proot 的**独立 guest rootfs** 内（uid 映射为 root，但宿主只是应用私有目录），
     *    只挂载 /dev /proc /sys 与 /host-files；这里拒绝访问 /host-files、挂载/提权/逃逸类命令，
     *    所以命令只作用于应用私有 rootfs，不会改动宿主系统。
     *
     * [cwd] 为 guest 内工作目录（默认 /root），[script] 支持管道/重定向到 guest 内文件。
     * 返回 (输出文本, 执行后的 cwd, 是否被拒绝)。
     */
    fun console(ctx: Context, script: String, cwd: String = "/root", timeoutMs: Long = 15000):
            Triple<String, String, Boolean> {
        val cmd = script.trim()
        if (cmd.isEmpty()) return Triple("", cwd, false)
        if (cmd.length > 400) return Triple("命令过长（上限 400 字符）", cwd, true)
        val danger = Regex(
            "(?i)(/host-files|\\b(mount|umount|chroot|proot|ptrace|setuid|setgid|mkfs|dd|su|sudo|reboot|halt|poweroff)\\b|" +
                ":\\(\\)|\\{.*\\}\\s*:|/dev/(block|sd|mmcblk)|/system/|/vendor/|/data/(data|local/tmp))"
        )
        if (danger.containsMatchIn(cmd))
            return Triple("已拦截：控制台仅允许操作应用私有 Linux rootfs，不能访问宿主目录或做挂载/提权。", cwd, true)
        val safeCwd = if (cwd.startsWith("/") && !cwd.contains("..") && !cwd.contains("/host-files"))
            cwd.take(120) else "/root"
        val st = status(ctx)
        val bin = st.bin ?: return Triple(st.note, safeCwd, false)
        if (!st.rootfsReady) return Triple(st.note, safeCwd, false)
        val quotedCwd = "'" + safeCwd.replace("'", "'\\''") + "'"
        // 末尾追加 pwd 以同步会话目录；宿主脚本里的 cd 只影响 guest 进程
        val wrapped = "cd $quotedCwd 2>/dev/null || cd /root; $cmd; printf '\\n__HCLAW_CWD__'; pwd"
        val r = runInRoot(ctx, bin, wrapped, timeoutMs)
        val text = (r.out + (if (r.err.isNotBlank()) "\n" + r.err else "")).trimEnd()
        val marker = "__HCLAW_CWD__"
        val pos = text.lastIndexOf(marker)
        val out = if (pos >= 0) text.substring(0, pos).trimEnd() else text
        val nextCwd = if (pos >= 0) text.substring(pos + marker.length).trim().lines().lastOrNull()?.trim().orEmpty() else ""
        val finalCwd = if (nextCwd.startsWith("/") && !nextCwd.contains("..")) nextCwd else safeCwd
        val suffix = when {
            r.timedOut -> "\n[超时 ${timeoutMs / 1000}s，已终止]"
            r.code != 0 -> "\n[退出码 ${r.code}]"
            else -> ""
        }
        return Triple(out + suffix, finalCwd, false)
    }

    /* ---------------- 内部执行 (不对外) ---------------- */

    private fun commonArgs(ctx: Context, bin: File): List<String> = listOf(
        bin.absolutePath,
        "--link2symlink", "-0",
        "-r", rootfs(ctx).absolutePath,
        "-b", "/dev", "-b", "/proc", "-b", "/sys",
        "-b", "${ctx.filesDir.absolutePath}:/host-files",
        "-w", "/root",
    )

    /** proot 直接跑 rootfs 里的 /bin/sh -lc <script>. */
    private fun runInRoot(ctx: Context, bin: File, script: String, timeoutMs: Long): ShellResult {
        // 宿主 PATH 指向 /system/bin，进 rootfs 后必须换回 Linux 常规 PATH，否则 adb/sh 找不到
        val wrapped = "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; $script"
        val args = commonArgs(ctx, bin) + listOf("/bin/sh", "-lc", wrapped)
        return run(ctx, bin, args.drop(1), timeoutMs)
    }

    /**
     * 在 rootfs 内装 adb 客户端（固定命令，不接受外部输入）。
     * Alpine 的 android-tools 依赖闭包含 python3/libssl，装完约 +34MB，且**需要联网**。
     *
     * v0.25.10: 内置 rootfs 原默认源 cdn.alpinelinux.org（Fastly dualstack）在部分
     * Android + proot 环境下 apk update 会 forever 卡住（宿主 curl 正常，proot 内
     * busybox wget 直连该域同样卡住）。改为临时切到国内可达的 USTC 镜像，装完恢复
     * 原 repositories（不永久改动用户源配置）；失败或超时时由 [killProcessTree] 清理
     * 残留 apk 子进程，避免锁死数据库。
     */
    fun installAdbClient(ctx: Context, timeoutMs: Long = 300000): Pair<Boolean, String> {
        val st = status(ctx)
        val bin = st.bin ?: return false to st.note
        if (!st.rootfsReady) return false to st.note
        val script = """
            cp -f /etc/apk/repositories /etc/apk/repositories.hclaw-bak 2>/dev/null
            ver=$(sed -n 's#.*/v\([0-9.]*\)/.*#\1#p' /etc/apk/repositories.hclaw-bak 2>/dev/null | head -n 1)
            ver=${'$'}{ver:-3.25}
            printf 'https://mirrors.ustc.edu.cn/alpine/v%s/main\nhttps://mirrors.ustc.edu.cn/alpine/v%s/community\n' "${'$'}ver" "${'$'}ver" > /etc/apk/repositories
            apk update 2>&1 && (apk add --no-cache android-tools-adb 2>&1 || apk add --no-cache android-tools 2>&1)
            rc=$?
            cp -f /etc/apk/repositories.hclaw-bak /etc/apk/repositories 2>/dev/null
            exit ${'$'}rc
        """.trimIndent().replace("\n", "; ")
        val r = runInRoot(ctx, bin, script, timeoutMs)
        val out = (r.out + r.err).trim()
        if (r.ok && adbLooksPresent(ctx)) {
            val v = runInRoot(ctx, bin, "adb version 2>&1 | head -n 2", 20000)
            return true to "adb 客户端已装好（USTC 镜像）：\n${v.out.trim().ifEmpty { out.takeLast(400) }}"
        }
        val hint = if (r.timedOut) "（已清理残留 apk 进程与锁，可重试）" else ""
        return false to "adb 安装未成功（退出码 ${r.code}）$hint：\n${out.takeLast(600)}"
    }

    /** 兼容 minSdk 24 获取 Java Process 的 pid（API 26+ 才有 Process.pid()）。 */
    private fun javaPid(proc: Process): Int = try {
        (proc.javaClass.getMethod("pid").invoke(proc) as? Number)?.toInt() ?: -1
    } catch (_: Throwable) {
        Regex("pid=(\\d+)").find(proc.toString())?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }

    /** 递归杀掉 proot 拖起的整个子进程树（必须在 destroy 父进程前调用）。 */
    private fun killProcessTree(rootPid: Int) {
        if (rootPid <= 0) return
        try {
            val children = HashMap<Int, MutableList<Int>>()
            File("/proc").listFiles { f -> f.name.toIntOrNull() != null }?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                try {
                    val stat = File(dir, "stat").readText()
                    val rp = stat.lastIndexOf(')')
                    if (rp < 0) return@forEach
                    val fields = stat.substring(rp + 2).trim().split(' ')
                    val ppid = fields.getOrNull(1)?.toIntOrNull() ?: return@forEach
                    children.getOrPut(ppid) { mutableListOf() }.add(pid)
                } catch (_: Throwable) { }
            }
            val queue = ArrayDeque<Int>().apply { add(rootPid) }
            val tree = mutableListOf<Int>()
            while (queue.isNotEmpty() && tree.size < 64) {
                val p = queue.removeFirst()
                tree.add(p)
                children[p]?.let { queue.addAll(it) }
            }
            for (p in tree.asReversed()) {
                try {
                    ProcessBuilder("/system/bin/kill", "-9", p.toString())
                        .start().waitFor(500, TimeUnit.MILLISECONDS)
                } catch (_: Throwable) { }
            }
        } catch (_: Throwable) { }
    }

    /** 统一进程执行: 工作目录、临时目录、PATH 都显式给，避免 proot 在 app 环境下找不到 tmp。 */
    private fun run(ctx: Context, bin: File, args: List<String>, timeoutMs: Long): ShellResult {
        val tmp = tmpDir(ctx).apply { mkdirs() }
        File(rootfs(ctx), "root").mkdirs()
        File(rootfs(ctx), "tmp").mkdirs()
        val libDir = ctx.applicationInfo.nativeLibraryDir
        return try {
            val pb = ProcessBuilder(listOf(bin.absolutePath) + args)
            pb.directory(ctx.filesDir)
            pb.environment().apply {
                put("PROOT_TMP_DIR", tmp.absolutePath)
                put("PROOT_NO_SECCOMP", "1")       // 部分机型 seccomp 会拦 proot 的 ptrace
                put("HOME", "/root")                       // guest 内的 HOME；adb 会在 $HOME/.android 下建目录
                put("PATH", "/system/bin:/system/xbin")
                // guest 内的临时目录：宿主 cacheDir 在 rootfs 里不存在，adb 会写到不存在的路径然后崩
                put("TMPDIR", "/tmp")
                // proot 是 bionic 动态链接的：libtalloc.so / libandroid-shmem.so 就在 lib 目录里
                if (!libDir.isNullOrBlank()) {
                    val old = get("LD_LIBRARY_PATH")
                    put("LD_LIBRARY_PATH", if (old.isNullOrBlank()) libDir else "$libDir:$old")
                    // proot 靠一个独立 loader 去 exec 目标程序；默认路径是 Termux 的前缀，
                    // 不指过来会表现成 "execve(...): No such file or directory"
                    val loader = File(libDir, "libproot-loader.so")
                    if (loader.isFile) put("PROOT_LOADER", loader.absolutePath)
                }
            }
            val proc = pb.start()
            val out = StringBuilder()
            val err = StringBuilder()
            val tOut = Thread {
                try { proc.inputStream.bufferedReader().use { out.append(it.readText()) } } catch (_: Throwable) { }
            }
            val tErr = Thread {
                try { proc.errorStream.bufferedReader().use { err.append(it.readText()) } } catch (_: Throwable) { }
            }
            tOut.start(); tErr.start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                // v0.25.10: 必须先杀子进程再 destroy 父进程 —— proot 会 fork /bin/sh → apk，
                // 只 destroy() 会让 apk 变孤儿继续占 /lib/apk/db/lock，下次安装报
                // "Unable to lock database: Resource temporarily unavailable"。
                killProcessTree(javaPid(proc))
                proc.destroyForcibly()
                return ShellResult(-1, out.toString(), "执行超时（${timeoutMs / 1000}s）", timedOut = true)
            }
            tOut.join(1500); tErr.join(1500)
            ShellResult(proc.exitValue(), out.toString(), err.toString())
        } catch (e: Exception) {
            ShellResult(-2, "", "${e.javaClass.simpleName}: ${e.message}")
        }
    }
}




