package com.hydrogenclaw.app

import android.content.Context

/** 控制通道偏好 (v0.10.0): 无障碍 / root / Shizuku / ADB 统一入口. */
enum class ControlPref(val key: String, val label: String, val desc: String) {
    AUTO("auto", "自动（推荐）", "无障碍可用时优先无障碍；不可用或执行失败自动切到 ADB 通道——注意 ADB 属于极客配置，需专家模式（root/Shizuku）"),
    A11Y("a11y", "仅无障碍服务（普通用户推荐）", "只用系统无障碍服务；服务被系统解绑/受限时会失败并按本机 ROM 给出保活步骤，不要求 root/Shizuku"),
    ADB("adb", "ADB 优先（极客配置 · 需 root/Shizuku）", "绕过无障碍，直接用提权执行 input/uiautomator 等 ADB 等价命令（需专家模式）");

    companion object {
        fun from(key: String?): ControlPref = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/** 控制通道总览与自检: 供「控制通道中心」面板和 channel_info/channel_test 技能共用. */
object ControlCenter {
    const val K_PREF = "control_pref"

    fun pref(context: Context): ControlPref =
        ControlPref.from(context.getSharedPreferences("hclaw_prefs", Context.MODE_PRIVATE).getString(K_PREF, ControlPref.AUTO.key))

    fun describe(context: Context, expertEnabled: Boolean, expertKind: PrivKind): String {
        val a11y = HclawAccessibilityService.isConnected
        val root = Privileged.rootAvailable
        val shAlive = Privileged.shizukuAlive
        val shGranted = Privileged.shizukuGranted
        val adbReady = expertEnabled && expertKind != PrivKind.NONE
        val pref = pref(context)
        val minimal = try {
            context.getSharedPreferences("hclaw_prefs", Context.MODE_PRIVATE)
                .getBoolean("minimal_permission_mode", false)
        } catch (_: Throwable) { false }
        // v0.25.6: 非 root 设备上旧配置可能残留 control_pref=adb, ADB 通道实际不可用;
        // 必须如实标出「实际生效通道」与自动降级, 不能让 UI/模型误以为当前走 ADB。
        val adbDowngraded = pref == ControlPref.ADB && !adbReady
        val effective = when {
            pref == ControlPref.A11Y -> if (a11y) "仅无障碍服务" else "无（无障碍未连接）"
            pref == ControlPref.ADB && adbReady -> "ADB 通道（${expertKind.label}）"
            a11y -> "无障碍服务${if (adbDowngraded) "（ADB 通道不可用，已自动降级）" else ""}"
            adbReady -> "ADB 通道（${expertKind.label}）"
            else -> "无（无障碍未连接且 ADB 通道不可用）"
        }
        return buildString {
            append("【当前控制通道】优先：${pref.label}${if (adbDowngraded) "（当前不可用）" else ""}\n")
            append("• 实际生效通道：$effective\n")
            if (minimal) append("• 最小权限模式：已开启 ✓（仅无障碍 + 只读诊断；专家模式/ADB 已禁用）\n")
            append("• 无障碍服务：${if (a11y) "已连接 ✓" else "未连接 ✗（普通用户请先按 ROM 保活步骤修复）"}\n")
            append("• 专家模式：${if (expertEnabled) "已开启（${expertKind.label}）✓" else "关闭 ✗"}\n")
            append("• Root：${if (root) "可用 ✓" else "未检测到 / 不可用 ✗"}\n")
            append("• Shizuku：${when { !shAlive -> "未运行 ✗"; shGranted -> "已运行且已授权 ✓"; else -> "已运行，等待授权" }}\n")
            append("• ADB 通道（极客配置）：${if (adbReady) "可用（经 ${expertKind.label}）✓" else "不可用（需 root/Shizuku 专家模式，普通用户可忽略）✗"}\n")
            // v0.12.0 自包含闭环: proot Linux + 本机 adb 回环
            val proot = ProotSandbox.status(context)
            append("• proot 嵌入式 Linux：${if (proot.ready) "就绪 ✓（${proot.binSource}${if (proot.adbInside) " · 含 adb" else " · 无 adb"}）" else "未就绪 ✗（${proot.note.take(60)}…）"}\n")
            append("• ${AdbLoopback.summaryLine(context)}\n")
            append("说明：普通用户走「无障碍 + 只读诊断」即可；无障碍受限时先看本机 ROM 保活步骤；ADB 通道是给已 root / Shizuku 的极客回退；proot + 回环是「不依赖 PC 的自包含闭环」，需自己放进 proot 与 rootfs。")
        }
    }

    /** 实测各通道 (会尝试 su / Shizuku ping / ADB 只读命令). 请放在后台线程调用. */
    fun selfTest(context: Context, expertEnabled: Boolean, expertKind: PrivKind): Pair<Boolean, String> {
        val sb = StringBuilder("=== 控制通道自检 ===\n")
        val a11y = HclawAccessibilityService.isConnected
        sb.append("【无障碍】${if (a11y) "已连接 ✓" else "未连接 ✗（可在系统设置→无障碍开启）"}\n")
        val root = try { Privileged.detectRoot() } catch (_: Throwable) { false }
        sb.append("【Root】${if (root) "可用 ✓（su 返回 uid=0）" else "不可用 ✗（未 root 或未授予 su）"}\n")
        val alive = try { Privileged.refreshShizuku() } catch (_: Throwable) { false }
        val granted = Privileged.shizukuGranted
        sb.append("【Shizuku】${when { !alive -> "未运行 ✗"; granted -> "已运行且已授权 ✓"; else -> "已运行但未授权（请在 Shizuku 里授权）" }}\n")
        // v0.25.9: 自检做深度回环探测（mDNS 发现随机高端口 + adb devices 确认已连通），
        // 否则回环连上后自检仍报「没发现 adbd 监听端口」/「没有 adb」。
        val loopLine = AdbLoopback.summaryLine(context, deep = true)
        val loopConnected = loopLine.startsWith("回环：已连通")
        val kind = if (expertEnabled) expertKind else PrivKind.NONE
        if (kind == PrivKind.NONE) {
            val hint = if (loopConnected)
                "回环已连通 ✓，但仅用于回环状态管理，不作为动作执行通道"
            else "adb 回环也未连通"
            sb.append("【ADB 通道】未启用 ✗（先开启专家模式 root/Shizuku；$hint）\n")
        } else {
            val (ok, msg) = AdbSkills.selfTest(kind)
            sb.append("【ADB 通道】${if (ok) "正常 ✓ " else "异常 ✗ "}$msg\n")
        }
        val allOk = a11y || kind != PrivKind.NONE
        // v0.12.0 proot 自检: 真跑一次 proot --version / uname, 不通就明说缺什么
        val (pOk, pMsg) = try { ProotSandbox.selfCheck(context) } catch (e: Throwable) {
            false to "自检异常：${e.javaClass.simpleName}"
        }
        sb.append("【proot】${if (pOk) "通过 ✓ " else "未通过 ✗ "}${pMsg.lineSequence().firstOrNull() ?: ""}\n")
        sb.append("【adb 回环】$loopLine\n")
        val effective = if (a11y) "无障碍服务" else if (kind != PrivKind.NONE) "ADB 通道（${expertKind.label}）" else "无"
        val downgraded = if (pref(context) == ControlPref.ADB && kind == PrivKind.NONE) "；ADB 偏好不可用，已自动降级" else ""
        val loopNote = if (loopConnected) "；adb 回环已连通 ✓（仅回环状态，动作通道仍按专家模式门禁）" else ""
        sb.append("结论：${if (allOk) "至少有一条可用控制通道 ✓（偏好：${pref(context).label}；实际生效：$effective$downgraded$loopNote）" else "目前没有可用控制通道，请开启无障碍或专家模式（root/Shizuku）$loopNote"}")
        return allOk to sb.toString()
    }
}
