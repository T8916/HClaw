package com.hydrogenclaw.app

import android.content.Context
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * adb 本地回环自连 (v0.12.0, v0.15.0 重写配对/端口发现).
 *
 * 目标: 在 proot Linux 里跑**真的 adb 客户端**，连 **127.0.0.1** 上本机的 adbd，
 * 形成「App → proot adb → 本机 adbd → 系统」的自包含闭环，PC 可完全退出。
 *
 * v0.15.0 修的三件事（都是真机反馈）:
 *  1. **配对成功却报失败**: `adb pair` 成功后会继续等一段日志（"Connecting to …"），
 *     旧实现只看退出码 + 25s 超时 → 表现成「超时失败」。现在: 25s→60s，
 *     且**输出里出现 "Successfully paired" 即算成功**，超时不再覆盖成功结论。
 *  2. **二次连接被强制要求配对码**: 配对端口与连接端口是**两个不同的端口**
 *     （配对用弹出框里的端口，连接用「无线调试」主页那个端口），旧实现共用一个
 *     `adb_loop_port`，配完就把配对端口记成连接端口 → 连不上 → 又提示去配对。
 *     现在两个端口分开存，配对结果单独落盘（[pairedAt]），已配对就不再逼你输码。
 *  3. **端口探测扫不到**: 无线调试的端口是 30000~65535 的随机值，旧实现只扫 20 个固定端口。
 *     现在主通道是**系统 mDNS**（`_adb-tls-connect._tcp` / `_adb-tls-pairing._tcp`，见 [AdbMdns]）——
 *     Android 10+ 的 SELinux 禁止应用读 `/proc/net/tcp`，靠读它找端口在真机上必然空；
 *     `/proc` 扫描与固定端口段只作为 root / 老系统的兜底。全程只连 127.0.0.1，不触外网。
 *
 * 安全边界不变: 只放行 adb 的 connect/pair/devices/disconnect/kill-server/start-server 六个动词，
 * 参数只允许数字/点/冒号; 不做 `adb shell`，因此拿不到任意 shell。
 */
data class LoopStatus(
    val port: Int,
    /** 127.0.0.1:port 是否可连 (说明 adbd 在监听) */
    val portOpen: Boolean,
    val prootReady: Boolean,
    val adbInside: Boolean,
    /** `adb devices` 里看到的 127.0.0.1:port 状态行 (null = 未连接) */
    val connectedDevice: String?,
    val note: String,
    /** 是否配对过（Android 11+ 无线调试；root/tcpip 场景为 null） */
    val paired: Boolean = false,
    /** 上次配对时间（毫秒），未配对为 0 */
    val pairedAt: Long = 0L,
    /** 自动发现到的可用端口（null = 没发现） */
    val discoveredPort: Int? = null,
) {
    val closedLoop: Boolean get() = portOpen && connectedDevice != null

    /** 一句给人看的结论 + 下一步该点哪。 */
    fun hint(): String = when {
        !prootReady -> "先装 rootfs（控制通道中心 →「安装 / 修复 Alpine rootfs」）"
        !adbInside -> "rootfs 里还没有 adb 客户端，点「安装 rootfs 内 adb」"
        connectedDevice != null && connectedDevice.contains("\tdevice") -> "已连通，可直接用；重启手机后需重新配对"
        connectedDevice != null && connectedDevice.contains("unauthorized") ->
            "手机端弹窗点「允许 USB 调试」；没弹窗就关掉「无线调试」再开一次"
        portOpen && paired -> "端口通且已配对 → 点「回环连接」即可（不用再输配对码）"
        portOpen && !paired -> "端口通但未配对 → 点「配对并连接」输一次配对码"
        !portOpen && discoveredPort == null ->
            "没发现 adbd 监听端口 → 先在系统里打开「无线调试」再点「自动发现端口」；仍不行就在「配对并连接」里手填主页端口"
        else -> "点「回环连接」"
    }
}

object AdbLoopback {

    const val DEFAULT_PORT = 5555
    private const val K_PORT = "adb_loop_port"
    private const val K_PAIR_PORT = "adb_pair_port"
    private const val K_PAIRED_AT = "adb_paired_at"

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("hclaw_prefs", Context.MODE_PRIVATE)

    fun savedPort(ctx: Context): Int = try {
        prefs(ctx).getInt(K_PORT, DEFAULT_PORT)
    } catch (_: Throwable) { DEFAULT_PORT }

    fun savePort(ctx: Context, port: Int) {
        try { prefs(ctx).edit().putInt(K_PORT, port).apply() } catch (_: Throwable) { }
    }

    fun savedPairPort(ctx: Context): Int = try {
        prefs(ctx).getInt(K_PAIR_PORT, 0)
    } catch (_: Throwable) { 0 }

    fun savePairPort(ctx: Context, port: Int) {
        try { prefs(ctx).edit().putInt(K_PAIR_PORT, port).apply() } catch (_: Throwable) { }
    }

    fun pairedAt(ctx: Context): Long = try {
        prefs(ctx).getLong(K_PAIRED_AT, 0L)
    } catch (_: Throwable) { 0L }

    private fun markPaired(ctx: Context) {
        try { prefs(ctx).edit().putLong(K_PAIRED_AT, System.currentTimeMillis()).apply() } catch (_: Throwable) { }
    }

    fun clearPairing(ctx: Context) {
        try { prefs(ctx).edit().remove(K_PAIRED_AT).apply() } catch (_: Throwable) { }
    }

    /** 单端口探活: 默认 400ms 超时, 只连 127.0.0.1，不触外网. */
    fun probePort(port: Int, timeoutMs: Int = 400): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            true
        }
    } catch (_: Throwable) { false }

    /**
     * 从 /proc/net/tcp{,6} 读本机 LISTEN 端口（十六进制）。
     *
     * 注意（v0.15.0 实测）：Android 10+ 上 SELinux 禁止普通应用读这两个文件
     * （`avc: denied { read }`），所以**这个方法在真机上大概率返回空**，
     * 只有 root / permissive / 老系统 / 模拟器（借 adb root）才有效。
     * 真机的端口发现走 [AdbMdns]（系统 mDNS 广播），这里只当兜底。
     */
    private fun listeningPorts(): List<Int> {
        val ports = LinkedHashSet<Int>()
        listOf("/proc/net/tcp", "/proc/net/tcp6").forEach { path ->
            try {
                File(path).useLines { lines ->
                    lines.drop(1).forEach { line ->
                        val f = line.trim().split(Regex("\\s+"))
                        if (f.size < 4) return@forEach
                        if (f[3] != "0A") return@forEach          // 0A = TCP_LISTEN
                        val local = f[1]                              // 0100007F:9C41
                        val hex = local.substringAfterLast(':', "")
                        val p = hex.toIntOrNull(16) ?: return@forEach
                        if (p > 1024) ports.add(p)
                    }
                }
            } catch (_: Throwable) { }
        }
        // 常见系统服务端口先排除，减少无谓探测（adbd 无线端口都在 30000+，不受影响）
        val sys = setOf(5037, 5555, 6466, 6467, 8888, 1080, 8118, 9090)
        return ports.filter { it !in sys || it == DEFAULT_PORT }.sorted()
    }

    /** 候选端口: 先已存端口，再 /proc 里的 LISTEN（优先高位），最后老式固定候选。 */
    private fun candidates(ctx: Context): List<Int> {
        val out = LinkedHashSet<Int>()
        out.add(savedPort(ctx))
        listeningPorts().sortedDescending().forEach { out.add(it) }
        (30000..30019).forEach { out.add(it) }
        out.add(DEFAULT_PORT)
        return out.toList()
    }

    /** 扫候选端口，返回第一个能连上的（没扫到返回 null）。 */
    fun scanForPort(ctx: Context): Int? =
        candidates(ctx).firstOrNull { it in 1..65535 && probePort(it, 150) }

    /** 只探测不跑 adb（面板用，避免卡住）：返回可用端口 + 是否在监听。 */
    fun probe(ctx: Context, port: Int = savedPort(ctx)): Pair<Int?, Boolean> {
        if (port in 1..65535 && probePort(port)) return port to true
        val found = scanForPort(ctx)
        if (found != null && found != port) savePort(ctx, found)
        return found to (found != null)
    }

    fun parseLoopDevice(out: String, port: Int): String? =
        out.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("127.0.0.1:$port") && it.contains("\t") }
            ?.trim()

    /** 从 `adb devices` 输出解析任意回环设备行，返回 (端口, 原始行). */
    private fun parseAnyLoopDevice(out: String): Pair<Int, String>? =
        out.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("127.0.0.1:") && it.contains("\t") }
            ?.let { line ->
                val p = line.substringAfter("127.0.0.1:").substringBefore('\t').toIntOrNull()
                if (p != null && p in 1..65535) p to line else null
            }

    /**
     * v0.25.9: [deep=true] 时先用系统 mDNS 发现 adbd 真实端口（无线调试随机高端口，
     * Android 10+ 读不到 /proc/net/tcp），再回读 `adb devices` 确认是否已连通。
     * 通道自检走 deep；面板摘要走默认（不阻塞 UI）。
     */
    fun status(ctx: Context, port: Int = savedPort(ctx), deep: Boolean = false): LoopStatus {
        val ps = ProotSandbox.status(ctx)
        var target = port
        // 1. 以 `adb devices` 的真实连接行优先: 回环连上后 probePort 在部分 ROM 上会
        //    因 SELinux/adbd 状态抖动返回 false, 不能据此否认已建立的回环连接。
        var device: String? = null
        if (ps.adbInside && ps.execLikely) {
            val r = ProotSandbox.adb(ctx, listOf("devices"), 15000)
            if (r.ok || r.out.isNotBlank()) {
                parseAnyLoopDevice(r.out)?.let { (p, line) ->
                    target = p
                    device = line
                }
            }
        }
        var open = device != null || probePort(target)
        var discovered: Int? = if (open) target else null
        if (!open && deep) {
            val mdns = try { AdbMdns.discoverAnySync(ctx, 2000) } catch (_: Throwable) { null }
            if (mdns != null && probePort(mdns.port)) {
                target = mdns.port
                savePort(ctx, target)
                open = true
                discovered = target
            }
        }
        if (!open) discovered = try { scanForPort(ctx) } catch (_: Throwable) { null }
        val note = when {
            !ps.ready -> "proot/rootfs 未就绪：${ps.note}"
            !ps.adbInside -> "rootfs 内没有 adb 客户端（点上面的按钮安装 android-tools）"
            !open && discovered == null ->
                "没发现 adbd 监听端口：先在系统里打开「无线调试」，再用「自动发现端口」（mDNS）；" +
                    "root 用户可 `adb tcpip 5555`。已记住的端口是 $target"
            !open -> "已自动发现端口 $discovered（已记住）"
            device == null -> "127.0.0.1:$target 端口通，但 adb 还没连上"
            else -> "回环已连通：$device"
        }
        return LoopStatus(
            port = discovered ?: target,
            portOpen = open || discovered != null,
            prootReady = ps.ready,
            adbInside = ps.adbInside,
            connectedDevice = device,
            note = note,
            paired = pairedAt(ctx) > 0,
            pairedAt = pairedAt(ctx),
            discoveredPort = discovered,
        )
    }

    /** 确认 rootfs 里的 adb 客户端有没有在跑；没有就 start-server（首次要给足 60s）。 */
    private fun ensureServer(ctx: Context) {
        val ping = ProotSandbox.adb(ctx, listOf("devices"), 15000)
        if (ping.code == 0) return
        ProotSandbox.adb(ctx, listOf("kill-server"), 10000)
        ProotSandbox.adb(ctx, listOf("start-server"), 60000)
    }

    /** adb connect 127.0.0.1:<port>，成功后回读 devices 确认 device 状态. */
    fun connect(ctx: Context, port: Int = savedPort(ctx)): Pair<Boolean, String> {
        if (port !in 1..65535) return false to "端口不合法：$port"
        val ps = ProotSandbox.status(ctx)
        if (!ps.ready) return false to ps.note
        if (!ps.adbInside) return false to "rootfs 内没有 adb 客户端；先在 rootfs 里安装 android-tools"
        if (!probePort(port)) {
            // v0.25.9: 无线调试端口是随机高端口, 先走系统 mDNS 再退回 /proc 与固定段
            val mdns = try { AdbMdns.discoverAnySync(ctx, 2000) } catch (_: Throwable) { null }
            val found = if (mdns != null && probePort(mdns.port)) mdns.port else scanForPort(ctx)
            if (found == null) {
                return false to "127.0.0.1:$port 连不上，也没扫到其它监听端口。\n" +
                    "解决：系统设置 → 开发者选项 → 打开「无线调试」，看主页上的「IP 地址和端口」，" +
                    "端口填到「自动发现 / 手动填端口」里；root 用户可 `adb tcpip 5555`。"
            }
            savePort(ctx, found)
            return connect(ctx, found)
        }
        ensureServer(ctx)
        val c = ProotSandbox.adb(ctx, listOf("connect", "127.0.0.1:$port"), 45000)
        val dev = ProotSandbox.adb(ctx, listOf("devices"), 20000)
        val line = parseLoopDevice(dev.out, port)
        val raw = (c.out + c.err).trim()
        return when {
            line != null && line.contains("\tdevice") -> {
                savePort(ctx, port)
                true to "回环已连通：$line"
            }
            line != null && line.contains("unauthorized") ->
                false to "已连上但未授权：在手机弹出的「允许 USB 调试」点允许；没弹窗就关掉「无线调试」再打开。"
            line != null && line.contains("offline") ->
                false to "连接状态 offline：点「断开」后重新连接；仍不行就关掉无线调试重开。"
            raw.contains("failed to authenticate", ignoreCase = true) ||
                raw.contains("protocol fault", ignoreCase = true) ->
                false to "认证失败（这台电脑的密钥没被记住）：需要重新配对一次 → 点「配对并连接」。\n" +
                    "注意：配对端口 ≠ 连接端口。配对端口在弹出框里，连接端口在「无线调试」主页。"
            raw.contains("cannot connect", ignoreCase = true) || raw.contains("refused", ignoreCase = true) ->
                false to "连接被拒：$raw\n端口可能填成了「配对端口」。连接请用「无线调试」主页那个端口。"
            else -> false to "连接失败：${raw.ifEmpty { "adb devices 里没有 127.0.0.1:$port" }}"
        }
    }

    /**
     * 无线调试配对: adb pair 127.0.0.1:<pairPort> <6 位码>.
     *
     * 关键（v0.15.0）: `adb pair` 打完码后会继续打印 "Connecting to …" 并保持连接一段时间，
     * 退出码/超时都可能不干净。**只要输出里出现 "Successfully paired" 就算成功**。
     */
    fun pair(ctx: Context, pairPort: Int, code: String): Pair<Boolean, String> {
        if (pairPort !in 1..65535) return false to "配对端口不合法：$pairPort（填「无线调试 → 使用配对码配对设备」弹窗里的端口）"
        val c = code.trim()
        if (!c.matches(Regex("^\\d{6}$"))) return false to "配对码应为 6 位数字（手机弹窗里那 6 位）"
        val ps = ProotSandbox.status(ctx)
        if (!ps.ready) return false to ps.note
        if (!ps.adbInside) return false to "rootfs 内没有 adb 客户端；先在 rootfs 里安装 android-tools"
        ensureServer(ctx)
        val r = ProotSandbox.adb(ctx, listOf("pair", "127.0.0.1:$pairPort", c), 60000)
        val out = (r.out + r.err).trim()
        savePairPort(ctx, pairPort)
        return when {
            out.contains("Successfully paired", ignoreCase = true) -> {
                markPaired(ctx)
                true to ("配对成功 ✓（${if (r.timedOut) "adbd 收尾较慢，已按成功处理" else "退出码 ${r.code}"}）\n$out")
            }
            out.contains("failed", ignoreCase = true) || out.contains("Unable", ignoreCase = true) ->
                false to "配对失败：$out\n常见原因：配对码过期（关掉弹窗重开拿新码）、配对端口填错、手机和这台设备不在同一局域网。"
            r.timedOut ->
                false to "配对超时，且没拿到成功回执：$out\n先把手机上的配对弹窗关掉重开，再用新码重试。"
            else -> false to "配对失败：${out.ifEmpty { "退出码 ${r.code}" }}"
        }
    }

    /**
     * 一步到位: 先配对（需要时）再连接。配对端口与连接端口分开传，
     * connectPort 为 null/0 时自动发现。已配对过则跳过配对，不再逼用户输码。
     */
    fun pairAndConnect(ctx: Context, pairPort: Int, code: String, connectPort: Int): Pair<Boolean, String> {
        val log = StringBuilder()
        val needPair = code.isNotBlank() || pairedAt(ctx) == 0L
        if (needPair && code.isNotBlank()) {
            val (pok, pmsg) = pair(ctx, pairPort, code)
            log.append(pmsg).append("\n")
            if (!pok) return false to log.toString().trim()
        } else if (pairedAt(ctx) == 0L) {
            log.append("未配对：如需使用回环 adb 能力，请点「配对并连接」输一次配对码。\n")
        } else {
            log.append("已配对过（${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(pairedAt(ctx)))}），跳过配对。\n")
        }
        val target = when {
            connectPort in 1..65535 -> connectPort
            savedPort(ctx) in 1..65535 && probePort(savedPort(ctx)) -> savedPort(ctx)
            else -> scanForPort(ctx) ?: 0
        }
        if (target == 0) {
            log.append("没有可用的连接端口：请把「无线调试」主页上的端口填进来（不是配对端口）。")
            return false to log.toString().trim()
        }
        val (cok, cmsg) = connect(ctx, target)
        log.append(cmsg)
        return cok to log.toString().trim()
    }

    /** 断开回环连接（不影响 adbd 本身）. */
    fun disconnect(ctx: Context, port: Int = savedPort(ctx)): Pair<Boolean, String> {
        val r = ProotSandbox.adb(ctx, listOf("disconnect", "127.0.0.1:$port"), 15000)
        return if (r.ok || r.out.contains("disconnected", ignoreCase = true)) true to "已断开 127.0.0.1:$port"
        else false to "断开失败：${(r.err + r.out).trim().take(160)}"
    }

    /**
     * 给控制通道中心用的一行摘要.
     * v0.25.9: 复用 status —— 回环已连通时如实显示 `adb devices` 的 device 行，
     * 不再只报「端口通 / 没发现端口」；deep=true 时额外用 mDNS 发现随机高端口。
     */
    fun summaryLine(ctx: Context, deep: Boolean = false): String {
        val st = status(ctx, deep = deep)
        return when {
            !st.prootReady -> "回环：未建立（proot/rootfs 未就绪）"
            !st.adbInside -> "回环：proot 就绪，但 rootfs 缺 adb 客户端"
            st.connectedDevice != null -> "回环：已连通 ✓ ${st.connectedDevice}（adb devices 确认）"
            st.portOpen -> "回环：127.0.0.1:${st.port} 端口通${if (st.paired) " · 已配对" else " · 未配对"}，可点「回环连接」"
            else -> "回环：没发现 adbd 监听端口（先开「无线调试」或 root 后 `adb tcpip ${st.port}`）"
        }
    }
}
