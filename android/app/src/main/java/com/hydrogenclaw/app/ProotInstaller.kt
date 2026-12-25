package com.hydrogenclaw.app

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File

/**
 * rootfs 安装器 (v0.13.0)。
 *
 * 目标：**离线自包含** —— APK 里自带一份 Alpine minirootfs（asset 里的 tar.gz，
 * 每种 ABI 一份），首次使用在机内解开到 `files/proot/rootfs`，不需要电脑、不需要联网。
 *
 * 为什么必须机内解包：proot 的 `-r` 要求 rootfs 是**真实目录树**，
 * 不能直接从 apk 里读，也不能依赖外部 tar 命令（见 [TarGz] 的自研解包器）。
 *
 * 安装是「先建临时目录、再原子换入」的：中途失败不会把已有的可用 rootfs 弄坏。
 */
object ProotInstaller {

    private const val ASSET_DIR = "proot"
    private const val MARKER = ".hclaw-rootfs.json"

    /** 本机 ABI → 我们打进包里的 asset 名。null = 这个 ABI 没有内置镜像。 */
    fun abiTag(): String? = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "x86_64" }

    fun rootfsAsset(abi: String): String = "$ASSET_DIR/rootfs-$abi.tar"

    /** 兼容旧打包（.tar.gz）：aapt 会把 .tar.gz 自动 gunzip 成 .tar，两种都找一遍。 */
    private fun openRootfs(ctx: Context, abi: String): Pair<String, java.io.InputStream>? {
        for (name in listOf(rootfsAsset(abi), "$ASSET_DIR/rootfs-$abi.tar.gz")) {
            val s = try { ctx.assets.open(name) } catch (_: Throwable) { null }
            if (s != null) return name to s
        }
        return null
    }

    fun marker(ctx: Context): File = File(ProotSandbox.rootfs(ctx), MARKER)

    /** BUNDLE.json 里登记的 rootfs 元信息（版本/sha256），读不到就返回 null。 */
    fun bundleInfo(ctx: Context, abi: String): JSONObject? = try {
        val txt = ctx.assets.open("$ASSET_DIR/BUNDLE.json").bufferedReader().use { it.readText() }
        JSONObject(txt).getJSONObject("abis").optJSONObject(abi)?.optJSONObject("rootfs")
    } catch (_: Throwable) { null }

    /** 安装状态：没装 / 已装且匹配当前 ABI / 装了但 ABI 不符（比如换了设备）。 */
    data class State(val abi: String?, val installed: Boolean, val version: String?, val note: String) {
        val ready: Boolean get() = installed
    }

    fun state(ctx: Context): State {
        val abi = abiTag() ?: return State(null, false, null, "当前设备 ABI 不在内置镜像范围内（只有 arm64-v8a / x86_64）")
        val m = marker(ctx)
        val sh = ProotSandbox.present(File(ProotSandbox.rootfs(ctx), "bin/sh"))
        if (!m.isFile) {
            return State(abi, false, null, if (sh) "rootfs 目录存在但安装标记缺失（可能是旧版本），建议重新安装" else "尚未安装 rootfs")
        }
        val info = try { JSONObject(m.readText()) } catch (_: Throwable) { null }
            ?: return State(abi, false, null, "安装标记损坏，建议重新安装")
        val installedAbi = info.optString("abi")
        if (installedAbi != abi) {
            return State(abi, false, info.optString("file"), "已装 rootfs 的 ABI=$installedAbi 与当前 $abi 不符，需重新安装")
        }
        if (!sh) return State(abi, false, info.optString("file"), "rootfs 缺 bin/sh，安装不完整")
        return State(abi, true, info.optString("file"), "rootfs 已安装（$installedAbi · ${info.optString("file")}）")
    }

    /**
     * 从 APK 内置 asset 安装 rootfs。
     * @param onProgress 进度文案（在后台线程回调，调用方自行切主线程）
     * @return (成功?, 给人看的结果)
     */
    fun install(ctx: Context, onProgress: (String) -> Unit = {}): Pair<Boolean, String> {
        val abi = abiTag() ?: return false to "当前设备 ABI（${Build.SUPPORTED_ABIS.joinToString()}）没有内置镜像"
        val base = ProotSandbox.base(ctx).apply { mkdirs() }
        val staging = File(base, "rootfs.staging")
        val final = ProotSandbox.rootfs(ctx)

        val opened = openRootfs(ctx, abi) ?: return false to "APK 里找不到 $abi 的内置镜像（proot/rootfs-$abi.tar）"
        val (assetName, stream) = opened
        onProgress("准备解包 $assetName …")
        staging.deleteRecursively()
        staging.mkdirs()

        val result = try {
            stream.use { TarGz.extract(it, staging) { n -> onProgress("已解出 $n 个条目…") } }
        } catch (e: Exception) {
            staging.deleteRecursively()
            return false to "解包失败：${e.javaClass.simpleName}: ${e.message}"
        }

        val sh = File(staging, "bin/sh")
        val busybox = File(staging, "bin/busybox")
        if (!ProotSandbox.present(sh) || (!ProotSandbox.present(busybox) && !ProotSandbox.present(File(staging, "usr/bin/busybox")))) {
            staging.deleteRecursively()
            return false to "镜像不完整：解出 ${result.files} 个文件，但缺 bin/sh 或 busybox，已回滚"
        }
        if (result.symlinks > 0 && result.linkFallbacks * 2 > result.symlinks) {
            staging.deleteRecursively()
            return false to "本机拒绝创建符号链接（${result.linkFallbacks}/${result.symlinks} 退化），rootfs 无法使用"
        }

        onProgress("换入 rootfs …")
        final.deleteRecursively()
        if (!staging.renameTo(final)) {
            staging.copyRecursively(final, overwrite = true)
            staging.deleteRecursively()
        }

        val info = bundleInfo(ctx, abi)
        marker(ctx).writeText(
            JSONObject()
                .put("abi", abi)
                .put("file", info?.optString("file") ?: assetName)
                .put("sha256", info?.optString("sha256") ?: "")
                .put("installedAt", System.currentTimeMillis())
                .toString(2)
        )
        ensureNetConf(ctx)

        val msg = buildString {
            append("rootfs 安装完成（$abi）\n")
            append("文件 ${result.files} · 目录 ${result.dirs} · 软链 ${result.symlinks} · 解出 ${result.bytes / 1048576} MB")
            if (result.skipped > 0) append(" · 跳过 ${result.skipped}")
            if (result.linkFallbacks > 0) append(" · 软链退化 ${result.linkFallbacks}")
        }
        return true to msg
    }

    /** 删掉已装 rootfs（修复入口）。 */
    fun uninstall(ctx: Context): Pair<Boolean, String> {
        val ok = ProotSandbox.rootfs(ctx).deleteRecursively()
        return ok to if (ok) "已删除本机 rootfs" else "rootfs 删除失败（可能仍有进程占用）"
    }

    /**
     * Alpine minirootfs 默认没有 resolv.conf，导致 `apk add` 解析不了域名。
     * 只在缺失时写一份，不覆盖用户/系统已有配置。
     */
    fun ensureNetConf(ctx: Context) {
        val root = ProotSandbox.rootfs(ctx)
        val resolv = File(root, "etc/resolv.conf")
        if (!resolv.exists()) {
            resolv.parentFile?.mkdirs()
            runCatching {
                resolv.writeText(
                    "# 由氢Claw 写入：rootfs 内 apk/dns 解析用\n" +
                        "nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 8.8.8.8\n"
                )
            }
        }
        val hosts = File(root, "etc/hosts")
        if (!hosts.exists()) {
            runCatching {
                hosts.writeText("127.0.0.1 localhost\n::1 localhost\n")
            }
        }
    }
}

