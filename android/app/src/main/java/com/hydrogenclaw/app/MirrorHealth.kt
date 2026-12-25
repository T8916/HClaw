package com.hydrogenclaw.app

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 镜像源健康记录 (v0.11.0): 每个源最近一次成功 / 失败时间, 供模型仓库 UI 标注源健康度.
 * 数据只在本地 SharedPreferences, 不联网探测 (避免下载前额外请求); 下载尝试时更新.
 */
object MirrorHealth {
    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("hclaw_prefs", Context.MODE_PRIVATE)

    private fun okKey(label: String) = "mirror_ok_$label"
    private fun failKey(label: String) = "mirror_fail_$label"

    fun recordOk(ctx: Context, label: String) {
        try { prefs(ctx).edit().putLong(okKey(label), System.currentTimeMillis()).apply() } catch (_: Throwable) { }
    }

    fun recordFail(ctx: Context, label: String) {
        try { prefs(ctx).edit().putLong(failKey(label), System.currentTimeMillis()).apply() } catch (_: Throwable) { }
    }

    private fun fmt(ts: Long): String =
        if (ts <= 0) "—" else SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ts))

    /** 每个源一行的健康摘要, 如 "HF-Mirror（上次成功 12-20 21:30） / 魔搭 ModelScope（上次失败 12-20 21:10）". */
    fun summary(ctx: Context, labels: List<String>): String {
        val p = prefs(ctx)
        return labels.joinToString(" / ") { l ->
            val ok = p.getLong(okKey(l), 0L)
            val fail = p.getLong(failKey(l), 0L)
            when {
                ok <= 0L && fail <= 0L -> "$l（待首次下载验证）"
                ok >= fail -> "$l（上次成功 ${fmt(ok)} ✓）"
                else -> "$l（上次失败 ${fmt(fail)} ✗，将自动回退其它源）"
            }
        }
    }
}
