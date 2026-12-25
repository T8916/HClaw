package com.hydrogenclaw.app

import android.graphics.Color

/**
 * 氢Claw 主题色板 (v0.20.0).
 *
 * 界面全部用纯代码构建 View，颜色原先散落为字面量；这里集中做「浅色 → 深色」映射，
 * 避免给上百处 `Color.parseColor` 各写一套 if/else。语义色（成功/警告/危险）在深色下提亮，
 * 面板/气泡底色压暗，保证对比度。
 */
object HclawTheme {
    @Volatile var dark: Boolean = false

    private val DARK_MAP: Map<String, String> = mapOf(
        "#F7F8FA" to "#0B1120",   // 页面底色
        "#E5E7EB" to "#263449",   // 边框 / 分割线
        "#111827" to "#E6EDF7",   // 主文字
        "#6B7280" to "#94A3B8",   // 次要文字
        "#4F46E5" to "#6366F1",   // 主色
        "#EEF2FF" to "#1E1B4B",   // 主色淡底
        "#C7D2FE" to "#3730A3",   // 主色淡底边框
        "#F1F5F9" to "#1E293B",   // 输入框 / 工具条底
        "#F8FAFC" to "#172033",   // 设置行底
        "#EEF2F7" to "#1E293B",   // 未选中标签底
        "#475569" to "#CBD5E1",   // 深灰文字
        "#94A3B8" to "#64748B",   // 输入框提示
        "#64748B" to "#CBD5E1",   // 胶囊文字
        "#E2E8F0" to "#1E293B",   // 纯对话横幅底
        "#FEF3C7" to "#3B2A0B",   // 警告底
        "#92400E" to "#FCD34D",   // 警告文字
        "#D97706" to "#F59E0B",   // 警告按钮
        "#FEE2E2" to "#3F1616",   // 危险底
        "#B91C1C" to "#FCA5A5",   // 危险文字
        "#DC2626" to "#F87171",   // 危险主色
        "#DCFCE7" to "#063B2B",   // 内存绿色胶囊底
        "#166534" to "#6EE7B7",   // 内存绿色胶囊文字
        "#059669" to "#34D399",   // 成功
        "#047857" to "#34D399",   // 成功按钮
        "#065F46" to "#A7F3D0",   // 成功深文字
        "#D1FAE5" to "#064E3B",   // 成功淡底
        "#0F766E" to "#2DD4BF",   // 青色强调
        "#0E7490" to "#22D3EE",   // 青色
        "#155E75" to "#67E8F9",   // 青色深文字
        "#CFFAFE" to "#164E63",   // 青色淡底
        "#334155" to "#3B4A61",   // 通用操作按钮
        "#3730A3" to "#4338CA",   // 靛蓝深
        "#4338CA" to "#A5B4FC",   // 靛蓝文字
        "#5B21B6" to "#C4B5FD",   // 紫色文字
        "#6D28D9" to "#A78BFA",   // 紫色强调
        "#7C3AED" to "#8B5CF6",   // 紫色按钮
        "#E0E7FF" to "#312E81",   // 靛蓝淡底
        "#EDE9FE" to "#2E1065",   // 紫色淡底
        "#B45309" to "#F59E0B",   // 琥珀按钮
        "#991B1B" to "#FCA5A5",   // 深红文字
    )

    /** 把浅色主题里的十六进制色映射成当前主题颜色。 */
    fun c(hex: String): Int {
        val key = hex.uppercase()
        if (!dark) return Color.parseColor(key)
        val target = DARK_MAP[key] ?: return adapt(hex)
        return Color.parseColor(target)
    }

    /** 未显式映射的颜色：按亮度自动翻转，保证暗色下可读。 */
    private fun adapt(hex: String): Int = try {
        val base = Color.parseColor(hex.uppercase())
        val r = Color.red(base) / 255f
        val g = Color.green(base) / 255f
        val b = Color.blue(base) / 255f
        val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
        when {
            lum > 0.78f -> Color.parseColor("#1E293B")   // 浅底 → 深底
            lum < 0.28f -> Color.parseColor("#E2E8F0")   // 深字 → 浅字
            else -> base
        }
    } catch (_: Throwable) { Color.parseColor("#E2E8F0") }
}
