package com.hydrogenclaw.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 无线调试端口发现 (v0.15.0).
 *
 * 为什么不用 `/proc/net/tcp`: Android 10 起 SELinux 禁止普通应用读 `/proc/net/tcp`、
 * `/proc/net/tcp6`（`avc: denied { read } for scontext=u:r:untrusted_app`），
 * 所以「扫 /proc 找 adbd 监听端口」在真机上必然返回空 —— 这是用户反馈
 * 「探测回环端口无效」的真正原因（模拟器 adb root 后能读，掩盖了它）。
 *
 * 正规通道是系统 mDNS（mdnsd 由 system_server 代跑，app 不需要额外权限）：
 *  Android 11+ 打开「无线调试」后，adbd 会广播两组服务：
 *    · `_adb-tls-pairing._tcp`  —— 配对端口（点「使用配对码配对设备」时出现，短时存在）
 *    · `_adb-tls-connect._tcp`  —— 连接端口（「无线调试」主页那个端口，长期存在）
 *  解析出来就是 127.0.0.1 上真实的端口，比猜端口段靠谱。
 *
 * 边界（照实说）:
 *  · 只在本机回环上发现，不连外网；
 *  · mDNS 只给端口，不给 IP（我们固定用 127.0.0.1，因为 adbd 与 app 同机）；
 *  · 部分 ROM 会限制 mDNS（企业策略 / 省电白名单），此时返回空 → 仍可手填端口。
 */
object AdbMdns {

    const val TYPE_CONNECT = "_adb-tls-connect._tcp"
    const val TYPE_PAIRING = "_adb-tls-pairing._tcp"

    data class Found(val port: Int, val name: String, val type: String)

    /**
     * 在 [timeoutMs] 内发现第一个匹配服务。
     * 必须在主线程调用（NsdManager 要求）。
     */
    fun discover(
        ctx: Context,
        type: String,
        timeoutMs: Long = 5000,
        onDone: (Found?) -> Unit,
    ) {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) { onDone(null); return }
        val main = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        var listener: NsdManager.DiscoveryListener? = null

        fun finish(hit: Found?) {
            if (!done.compareAndSet(false, true)) return
            try { listener?.let { nsd.stopServiceDiscovery(it) } } catch (_: Throwable) { }
            main.post { onDone(hit) }
        }

        listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = finish(null)
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { }
            override fun onDiscoveryStopped(serviceType: String) { }

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.contains("_adb-tls")) return
                try {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) { }

                        override fun onServiceResolved(si: NsdServiceInfo) {
                            if (si.port in 1..65535) {
                                finish(Found(si.port, si.serviceName ?: "adbd", type))
                            }
                        }
                    })
                } catch (_: Throwable) { }
            }

            override fun onServiceLost(info: NsdServiceInfo) { }
        }

        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Throwable) {
            onDone(null)
            return
        }
        main.postDelayed({ finish(null) }, timeoutMs)
    }

    /** 先找连接端口，找不到再找配对端口（首次没开配对时只有后者）。 */
    fun discoverAny(ctx: Context, timeoutMs: Long = 5000, onDone: (Found?) -> Unit) {
        discover(ctx, TYPE_CONNECT, timeoutMs) { first ->
            if (first != null) {
                onDone(first)
            } else {
                discover(ctx, TYPE_PAIRING, timeoutMs) { second -> onDone(second) }
            }
        }
    }

    /**
     * 阻塞版（给后台线程用：NsdManager 必须在主线程发起，这里 post 过去再等结果）。
     * 返回 null 表示没发现（无线调试没开 / ROM 限制 mDNS）。
     */
    fun discoverAnySync(ctx: Context, timeoutMs: Long = 5000): Found? {
        val latch = java.util.concurrent.CountDownLatch(1)
        val box = java.util.concurrent.atomic.AtomicReference<Found?>(null)
        Handler(Looper.getMainLooper()).post {
            discoverAny(ctx, timeoutMs) { f ->
                box.set(f)
                latch.countDown()
            }
        }
        return try {
            latch.await(timeoutMs * 3 / 1000 + 3, java.util.concurrent.TimeUnit.SECONDS)
            box.get()
        } catch (_: Throwable) {
            box.get()
        }
    }
}
