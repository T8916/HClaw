package com.hydrogenclaw.app

/**
 * 权限与通道引导 (v0.11.0):
 *  - 无障碍被 ROM 杀掉/限制时给出本机 ROM 的保活步骤 (不再直接把人推到 ADB);
 *  - Shizuku 分步向导文案;
 *  - 权限清单表 (README 同步维护).
 *
 * 普通用户路径: 纯无障碍 + 只读诊断 (最小权限模式). ADB 通道属于极客配置 (需 root/Shizuku).
 */
object PermissionGuide {

    /** 尽力识别 ROM 家族 (只用于给出保活路径文案, 不参与任何权限判定). */
    fun romName(): String = try {
        val m = (android.os.Build.MANUFACTURER ?: "").lowercase()
        val b = (android.os.Build.BRAND ?: "").lowercase()
        when {
            m.contains("xiaomi") || m.contains("redmi") || b.contains("xiaomi") || b.contains("redmi") || m.contains("blackshark") -> "MIUI / HyperOS"
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") || b.contains("realme") || b.contains("oneplus") -> "ColorOS / Realme UI"
            m.contains("vivo") || m.contains("iqoo") || b.contains("iqoo") -> "OriginOS"
            m.contains("huawei") -> "HarmonyOS / EMUI"
            m.contains("honor") -> "MagicOS"
            m.contains("samsung") -> "One UI"
            m.contains("meizu") -> "Flyme"
            else -> "原生 Android"
        }
    } catch (_: Throwable) { "Android" }

    /** 本机 ROM 的无障碍保活步骤. */
    fun keepAliveSteps(): String = when (romName()) {
        "MIUI / HyperOS" -> """
            ${romName()} 无障碍保活步骤：
            1. 设置 → 应用 → 应用管理 → 氢Claw → 开启「自启动」；
            2. 设置 → 应用 → 应用管理 → 氢Claw → 省电策略 → 选「无限制」；
            3. 最近任务卡片下拉氢Claw → 点右上角锁头（锁定后台）；
            4. 设置 → 更多设置 → 无障碍 → 已下载的应用 → 氢Claw → 开启；
            5. 若仍被关闭：设置 → 开发者选项 → 关闭「MIUI 优化」仅作排查（新版可能没有此项），或每次重启后手动重开无障碍。
            """.trimIndent()
        "ColorOS / Realme UI" -> """
            ${romName()} 无障碍保活步骤：
            1. 设置 → 电池 → 更多设置 → 应用耗电管理 → 氢Claw → 允许后台活动 / 允许自启动；
            2. 设置 → 应用 → 应用管理 → 氢Claw → 耗电管理 → 全部允许；
            3. 最近任务 → 长按氢Claw 卡片 → 锁定；
            4. 设置 → 系统设置 → 无障碍 → 已下载的应用 → 氢Claw → 开启。
            """.trimIndent()
        "OriginOS" -> """
            ${romName()} 无障碍保活步骤：
            1. 设置 → 电池 → 后台耗电管理 → 氢Claw → 允许后台高耗电；
            2. 设置 → 应用与权限 → 权限管理 → 自启动 → 氢Claw 开启；
            3. i管家 → 应用管理 → 权限管理 → 自启动 / 后台运行 放行；
            4. 设置 → 快捷与辅助 → 无障碍 → 已下载的应用 → 氢Claw → 开启。
            """.trimIndent()
        "HarmonyOS / EMUI", "MagicOS" -> """
            ${romName()} 无障碍保活步骤：
            1. 设置 → 应用 → 应用启动管理 → 氢Claw → 关闭「自动管理」→ 允许自启动/关联启动/后台活动；
            2. 设置 → 电池 → 更多电池设置 → 休眠时始终保持网络连接（可选）；
            3. 设置 → 辅助功能 → 无障碍 → 已安装的服务 → 氢Claw → 开启；
            4. 多任务界面下拉氢Claw 卡片加锁。
            """.trimIndent()
        "One UI" -> """
            ${romName()} 无障碍保活步骤：
            1. 设置 → 电池 → 后台使用限制 → 从不休眠的应用 → 添加氢Claw；
            2. 设置 → 应用 → 氢Claw → 电池 → 不受限制；
            3. 设置 → 辅助功能 → 已安装的应用 → 氢Claw → 开启。
            """.trimIndent()
        else -> """
            ${romName()} 无障碍保活步骤：
            1. 设置 → 应用 → 氢Claw → 电池 → 选择「不受限制 / 不优化」；
            2. 允许氢Claw 自启动 / 后台运行（部分厂商在手机管家的自启动管理里）；
            3. 设置 → 无障碍 → 已下载的应用 → 氢Claw → 开启；
            4. 多任务卡片加锁，避免一键清理时被杀。
            """.trimIndent()
    } + "\n\n开启后回到氢Claw 点顶栏「通道」→「测试无障碍：读当前界面」确认服务真连上。若该 ROM 彻底禁用无障碍，才需要极客配置（root / Shizuku → ADB 通道）。"

    /** Shizuku 分步向导. */
    fun shizukuSteps(): String = """
        Shizuku 配置向导（无需 root，但属极客配置）：
        1. 安装 Shizuku（应用商店或 GitHub 官方发布），打开 Shizuku App；
        2. 按 Shizuku 内引导开启「无线调试 / ADB 调试」并启动服务（Android 11+ 可配对无线调试；重启手机后需重新启动）；
        3. 回到氢Claw → 顶栏「通道」→「Shizuku：请求授权 / 重新检测」，在弹窗点「允许」；
        4. 授权成功后专家模式自动开启（Shizuku 提权），此时「ADB 通道自检」应显示正常；
        5. 重启或系统升级后 Shizuku 会失效：回到本面板点「Shizuku 配置向导 / 重新检测」，重新启动 Shizuku 即可。

        测试：用 adb 读取界面 / 用 adb 点击 500 800 / adb 向上滑动 / adb 按返回。
        注意：Shizuku 是 ADB 级权限，仍受网关确认与审计约束，不开放任意 shell。
    """.trimIndent()

    /** 权限清单 (与 AndroidManifest.xml 和 README「权限清单」逐项对齐). */
    fun permissionTable(): String = """
        本应用在 AndroidManifest.xml 自身声明的系统权限（共 4 项）：
        • BIND_ACCESSIBILITY_SERVICE（系统绑定权限，需到「设置 → 无障碍」手动开启）：
          读取当前界面控件树、点击、输入文本、滑动、截屏、读取通知。
          不开启 → 无法直接操作屏幕；可改用专家模式下的 root / Shizuku / ADB 通道，或只做只读诊断与聊天。
        • INTERNET：下载 GGUF / ONNX 模型、查天气、联网搜索/读网页、连接 HTTP 模型服务（含本机 llama-server / Ollama）。
          不授予 → 只能离线用本地模型，web_search / fetch_url / weather / 模型下载失败。
        • ACCESS_NETWORK_STATE：读取当前网络类型与连通状态，写进设备信息与诊断卡。
          不授予 → 网络类型显示为未知，不影响联网请求本身。
        • QUERY_ALL_PACKAGES：列出已安装应用、按名称打开/停止应用、安装 APK 前定位包名。
          不授予 → list_apps / 按名字打开应用不可用（仍需无障碍或专家模式执行）。

        合并清单里的另外两项非用户权限：moe.shizuku.manager.permission.API_V23（Shizuku SDK 声明，
        仅用于与 Shizuku App 通信，需用户另行授权）；com.hydrogenclaw.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
        （AndroidX 自动生成的私有广播保护权限，不是向用户申请的能力）。

        非安装权限、由用户主动授权的能力：
        • Root（su，设备已 root 才有）：仅在专家模式开启后用于 flash_info、run_shell、adb_*、install_apk、set_setting 等，全部经网关与确认弹窗。
        • Shizuku（rikka.shizuku.ShizukuProvider，需单独安装 Shizuku App 并授权 INTERACT_ACROSS_USERS_FULL）：无 root 的 ADB 级提权通道，能力同上。
        • 自启动 / 后台保活（厂商系统设置）：防止无障碍服务被 ROM 清理；不设置 → 久置后可能被解绑，需手动重开。

        明确没有申请的权限：没有 REQUEST_INSTALL_PACKAGES（安装 APK 走 root/Shizuku 的 pm install，不弹系统安装器）、
        没有 SYSTEM_ALERT_WINDOW（悬浮窗）、没有 READ/WRITE_EXTERNAL_STORAGE（模型放 App 私有目录）、
        没有 READ_SMS / CALL_PHONE / ACCESS_FINE_LOCATION（不提供短信、电话与定位能力，也没有对应工具）。
        安全推荐：设置 → 隐私与权限 → 开启「最小权限模式」，自动关闭专家模式与提权动作，只留无障碍 + 只读诊断。
    """.trimIndent()
}
