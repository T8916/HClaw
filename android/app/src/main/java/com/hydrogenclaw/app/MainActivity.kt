package com.hydrogenclaw.app

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** v0.13.0 proot 验证日志标签 */
private const val TAG_PROOT = "HClawProot"
private const val TAG_ONNX = "HClawOnnx"

/** 布局常量：与 ViewGroup.LayoutParams 一致。切勿写成 dp(-1)/dp(-2)——
 *  在 density>1 的屏上会被乘成 -3/-6，Android 按 EXACTLY 负值测量导致整屏错位。 */
private const val MATCH_PARENT = android.view.ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP_CONTENT = android.view.ViewGroup.LayoutParams.WRAP_CONTENT

/**
 * 氢Claw 手机操作界面 (v0.25.0).
 * 从"纯文字报告页"改成真正的对话式操作台:
 *   顶部档位条 -> 消息列表 -> 快捷指令 -> 输入框.
 * 发送后跑完整链路: 真实模型 -> action JSON -> 网关校验 -> 确认 -> 执行 -> 回读.
 * v0.25.0: 完全移除内置关键词规则与技能前置路由；意图与工具选择全由模型决定，
 * 安全网关 (风险分级/白名单/用户确认/审计) 保持不变。
 * 模型可选: 本地 GGUF / ONNX / HTTP 外部模型 (llama-server / Ollama / 本机 MoE 独立进程).
 * 纯代码构建 View, 不依赖 XML 布局 (规避中文路径下 aapt2 的已知问题).
 */
class MainActivity : Activity() {

    private lateinit var profile: DeviceProfile
    private lateinit var registry: ToolRegistry
    private lateinit var gateway: Gateway
    private lateinit var audit: AuditLogger
    private lateinit var llmConfig: LlmConfig
    private lateinit var modelBtn: TextView
    /** v0.16.0 顶栏彩色胶囊行：运行模型类型 / 档位 / 可用内存 / NNAPI 下沉节点 */
    private lateinit var topChipsHost: LinearLayout

    private lateinit var msgList: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var sendBtn: TextView
    private lateinit var bannerHost: LinearLayout
    private lateinit var devBarHost: LinearLayout
    private lateinit var quickChipsHost: LinearLayout
    private var busy = false
    private var tapCount = 0
    private var modelDialog: AlertDialog? = null
    private var settingsDialog: AlertDialog? = null
    private var controlDialog: AlertDialog? = null
    private var controlStatusView: TextView? = null
    private var loopInfoView: TextView? = null
    /** 设置页折叠状态: 模型仓库/工程设置默认收起, 减少一屏堆满选项 */
    private var repoSectionOpen = false
    /** v0.15.0 模型仓库分类: false = GGUF（llama.cpp）, true = ONNX（onnxruntime/NNAPI） */
    private var repoTabOnnx = false
    /** 设置页滚动位置：切分类/刷新后回到原处，不再被弹回顶部 */
    private var settingsScrollY = 0
    private var devCardOpen = false
    // ---- 设置页 (v0.5.0 全屏卡片式) 与模型仓库下载状态 ----
    private var rootContainer: FrameLayout? = null
    private var settingsOverlay: View? = null

    /* ---------------- v0.17.0 返回栈（手势导航 / 返回键） ----------------
     * 之前的实现没有任何返回处理：设置页是"后加到 rootContainer 的覆盖层"，
     * 于是**系统返回手势/返回键直接把 Activity 关掉** —— 用户看到的就是"手势导航不生效、
     * 一滑就退出应用"。这里用 OnBackPressedDispatcher 维护一个层栈：
     *   · 有覆盖层 → 先收起最上面那层（设置页 / 模型弹窗等）；
     *   · 没有覆盖层 → 交回系统（预测性返回动画也走这条路径，见 Manifest 的
     *     enableOnBackInvokedCallback="true"）。
     */
    private data class BackLayer(val name: String, val close: () -> Unit)

    private val backLayers = ArrayDeque<BackLayer>()
    private var backInvokedCb: Any? = null      // android.window.OnBackInvokedCallback（API 33+ 用反射持有）

    /**
     * 注意：本 Activity 继承的是 `android.app.Activity`（不是 ComponentActivity），
     * 所以 **没有** `onBackPressedDispatcher`。两条路都要接：
     *  · API < 33 → 重写 [onBackPressed]；
     *  · API ≥ 33 + Manifest 开 `enableOnBackInvokedCallback` → 注册 [android.window.OnBackInvokedDispatcher]，
     *    这时系统不再调 onBackPressed（不注册就会走默认 finish()，正是"一滑就退出"的原因）。
     * 只有栈非空才注册回调，否则返回手势必须留给系统（否则返回彻底失效）。
     */
    private fun installBackHandler() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            try {
                backInvokedCb = android.window.OnBackInvokedCallback {
                    if (!popTopBackLayer()) { /* 栈空时不会注册，走到这里说明状态错乱，直接退出 */ finish() }
                }
            } catch (_: Throwable) { backInvokedCb = null }
        }
    }

    private fun popTopBackLayer(): Boolean {
        val top = backLayers.removeLastOrNull() ?: return false
        syncBackEnabled()
        try { top.close() } catch (_: Throwable) { }
        return true
    }

    private fun pushBackLayer(name: String, close: () -> Unit) {
        backLayers.removeAll { it.name == name }   // 同名层只保留最新（重建设置页时不叠栈）
        backLayers.addLast(BackLayer(name, close))
        syncBackEnabled()
    }

    private fun popBackLayer(name: String) {
        backLayers.removeAll { it.name == name }
        syncBackEnabled()
    }

    private fun syncBackEnabled() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val cb = backInvokedCb ?: return
        val d = onBackInvokedDispatcher
        val typed = cb as? android.window.OnBackInvokedCallback ?: return
        try {
            if (backLayers.isNotEmpty()) {
                if (!backRegistered) { d.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, typed); backRegistered = true }
            } else if (backRegistered) {
                d.unregisterOnBackInvokedCallback(typed); backRegistered = false
            }
        } catch (_: Throwable) { }
    }

    private var backRegistered = false

    @Deprecated("普通 Activity 的老通道；API 33+ 由 OnBackInvokedDispatcher 接")
    override fun onBackPressed() {
        if (popTopBackLayer()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** 当前是不是手势导航（读 Settings.Secure.navigation_mode；读不到返回 null）。 */
    private fun navigationModeLabel(): String {
        val raw = try {
            android.provider.Settings.Secure.getInt(contentResolver, "navigation_mode")
        } catch (_: Throwable) { -1 }
        return when (raw) {
            0 -> "三键导航（返回键/主屏键/最近任务）"
            1 -> "双键导航"
            2 -> "手势导航（左右边缘滑动返回、底部上滑回桌面）"
            else -> "无法读取（部分 ROM 屏蔽了 navigation_mode）"
        }
    }

    private var downloadingModelId: String? = null
    private val dlCancel = AtomicBoolean(false)
    @Volatile private var dlDone: Long = 0L
    @Volatile private var dlTotal: Long = -1L
    @Volatile private var dlSpeed: Long = 0L
    @Volatile private var dlSource: String = ""
    private var dlProgressBar: ProgressBar? = null
    private var dlProgressText: TextView? = null
    private var httpUrlEdit: EditText? = null
    private var httpModelEdit: EditText? = null
    private var httpGrammarBox: CheckBox? = null
    private var httpOllamaBox: CheckBox? = null
    private var moeStatusText: TextView? = null
    private var moeBinEdit: EditText? = null
    private var moeModelEdit: EditText? = null
    private var moeSwapBox: CheckBox? = null
    private var typingRow: View? = null

    // ---- v0.6.0 深度思考轨迹: 记录每一步决策, 界面上是一个可点开的小胶囊 ----
    private val thinkLines = ArrayList<String>()
    private var thinkView: TextView? = null

    // ---- 悬浮状态指示 (v0.5.0): 聊天区右下角显示 token 速度 + 可选 CPU/GPU/内存 ----
    private var statsView: TextView? = null
    private var statsEnabled = true
    private var statsCpu = false
    private var statsGpu = false
    private var statsMem = false
    /** v0.16.0: 是否显示 NPU 占用（默认开，读不到会明确写「— 无公开接口」） */
    private var statsNpu = true
    private val statsHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val statsRunnable = object : Runnable {
        override fun run() {
            updateStatsOverlay()
            if (!isFinishing && !isDestroyed) statsHandler.postDelayed(this, 1000)
        }
    }

    // 专家模式 (root / Shizuku 提权): 默认关闭, 用户显式开启后才开放提权工具
    private var expertEnabled = false
    private var expertKind: PrivKind = PrivKind.NONE
    private var expertStatus: TextView? = null
    private var expertToggle: Button? = null
    private var lastShotPath: String? = null

    // ---- 工程模式 (v0.4.0): 关闭限制网关 / 联网权限 / 测试靶子 & 测试向功能 ----
    private var devMode = false
    private var gatewayBypassed = false
    private var internetEnabled = true
    /** 工程工具条 / 设置弹窗里所有"测试靶（点我 N 次）"按钮, 统一刷新计数 */
    private val targetButtons = mutableListOf<TextView>()

    /** 最近几轮闲聊 (用户说的, 氢Claw 回的), 进 prompt 当上下文; 只留最近 MAX_CHAT_TURNS 轮 */
    private val chatLog = ArrayDeque<Pair<String, String>>()

    /** v0.11.0 最小权限模式: 只开无障碍 + 只读诊断 (关专家模式 / ADB 通道) */
    private var minimalMode = false
    /** v0.11.0 Shizuku 失效主动提示 (每次会话只提示一次) */
    private var shizukuWarned = false
    /** v0.11.0 本任务内已确认过的 动作+参数 签名: 相同操作不重复弹窗 */
    private val taskApprovedSigs = HashSet<String>()

    /**
     * Agent 开关: 关掉就是"纯对话"——不进工具表、不选工具、不碰设备。
     * 这是给"只想聊天/不想让它动手"的场景一个硬开关，而不是靠提示词劝模型别调工具。
     */
    private var agentEnabled = true
    private var agentPill: TextView? = null

    /** v0.20.0 界面偏好: 亮色 / 暗色 / 跟随系统；一键纯净模式；应用内上下分屏 */
    private var themeMode = "system"
    private var pureMode = false
    private var splitMode = false
    private var splitConsoleOnTop = true
    private var splitDivider: View? = null
    private var consoleOverlay: View? = null
    /** 主题切换 recreate() 后自动重开设置页，避免用户被弹回对话页 */
    private var reopenSettingsAfterRecreate = false

    /** v0.9.0 对话界面持久化: 旋转屏/被系统回收重建后不再丢消息 (之前只有内存气泡, 一转屏就没了). */
    private val convMessages = ArrayList<Triple<Boolean, String?, String>>()  // (mine, meta, text)
    private var convRestoring = false

    companion object {
        private const val REQ_PICK_MODEL = 1001
        private const val REQ_SHIZUKU = 1002
        private const val K_EXPERT_ON = "expert_mode_on"
        private const val K_EXPERT_KIND = "expert_mode_kind"
        private const val K_CHAT_LOG = "chat_log"
        /** v0.9.0 界面消息持久化 (屏幕旋转/Activity 重建恢复) */
        private const val K_CONVERSATION = "conversation_ui"
        private const val MAX_CONV_MESSAGES = 160
        private const val K_DEV_MODE = "dev_mode_on"
        private const val K_GATEWAY_BYPASS = "gateway_bypass"
        private const val K_INTERNET = "internet_enabled"
        private const val K_STATS_ON = "stats_overlay_on"
        private const val K_STATS_CPU = "stats_show_cpu"
        private const val K_STATS_GPU = "stats_show_gpu"
        private const val K_STATS_MEM = "stats_show_mem"
        private const val K_STATS_NPU = "stats_show_npu"
        private const val K_MINIMAL = "minimal_permission_mode"
        /** v0.12.0 Agent 开关 (false = 纯对话模式) */
        private const val K_AGENT_ON = "agent_mode_on"
        private const val K_THEME = "theme_mode"
        private const val K_PURE_MODE = "pure_mode_on"
        private const val K_SPLIT_MODE = "split_mode_on"
        private const val K_SPLIT_CONSOLE_TOP = "split_console_on_top"
        private const val K_SHIZUKU_GRANTED = "shizuku_was_granted"
        /** v0.25.0 首次启动简易教程是否已看过 */
        private const val K_TUTORIAL_SEEN = "tutorial_seen"
        /** 本地推理 GPU 方案 (v0.19.0): auto / vulkan / opencl / cpu */
        private const val K_GPU_MODE = "gpu_mode"
        /** 多步任务单次最大步数 (最坏情况 3 个动作 + 1 次 done 判断) */
        // v0.25.1: 4 步只能做 3 个动作 + 1 个 done, 5 项清单会截断; 与 Python 镜像 run_multi(max_steps=6) 对齐
        private const val MAX_TASK_STEPS = 6
        /** 多轮对话记忆保留的轮数 (用户+回复算一轮) */
        private const val MAX_CHAT_TURNS = 3
    }

    // v0.20.0 现代聊天应用配色: 随亮/暗主题动态取值（HclawTheme.c 统一映射）
    private val C_PRIMARY get() = HclawTheme.c("#4F46E5")
    private val C_PRIMARY_SOFT get() = HclawTheme.c("#EEF2FF")
    private val C_DARK get() = HclawTheme.c("#111827")
    private val C_MUTED get() = HclawTheme.c("#6B7280")
    private val C_BG get() = HclawTheme.c("#F7F8FA")
    private val C_SURFACE get() = HclawTheme.c("#FFFFFF")
    private val C_BORDER get() = HclawTheme.c("#E5E7EB")
    private val C_BUBBLE_BOT get() = HclawTheme.c("#FFFFFF")
    private val C_BUBBLE_ME get() = HclawTheme.c("#4F46E5")
    private val C_TRACE get() = HclawTheme.c("#64748B")
    private val C_TRACE_BG get() = HclawTheme.c("#EEF2F7")
    private val C_WHITE = Color.WHITE
    private val C_DANGER get() = HclawTheme.c("#DC2626")
    private val C_OK get() = HclawTheme.c("#059669")
    private val C_WARN get() = HclawTheme.c("#D97706")

    override fun onCreate(savedInstanceState: Bundle?) {
        // v0.20.0 黑暗模式：必须在 super.onCreate / setContentView 之前定主题，
        // 这样 AlertDialog、系统状态栏与纯代码 View 的色板才是同一套。
        themeMode = prefs().getString(K_THEME, "system") ?: "system"
        HclawTheme.dark = when (themeMode) {
            "dark" -> true
            "light" -> false
            else -> (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        setTheme(if (HclawTheme.dark) android.R.style.Theme_Material_NoActionBar
        else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        // v0.18.3 排障：`--ei ort_verbose 1` 启动时，把 ORT 的环境默认 logger 设成 VERBOSE。
        // 必须赶在任何 ORT 调用之前创建（OrtEnvironment 单例只能在首次创建时定日志级别）——
        // 这样 `LOGS_DEFAULT(VERBOSE)`（NNAPI EP 里每个节点被拒的具体原因）才会出现在 logcat。
        if (intent?.getIntExtra("ort_verbose", 0) == 1) {
            try { ai.onnxruntime.OrtEnvironment.getEnvironment(ai.onnxruntime.OrtLoggingLevel.ORT_LOGGING_LEVEL_VERBOSE) } catch (_: Throwable) { }
        }
        // v0.18.5 排障（8 Gen 2 / Adreno 740 Vulkan 着色器链接失败）：
        // `--es vk_env "GGML_VK_DISABLE_COOPMAT=1;..."` 在 llama 后端初始化之前给本进程设环境变量。
        intent?.getStringExtra("vk_env")?.split(';')?.forEach { kv ->
            val eq = kv.indexOf('=')
            if (eq > 0) try {
                val k = kv.substring(0, eq).trim(); val v = kv.substring(eq + 1).trim()
                android.system.Os.setenv(k, v, true)
                android.util.Log.i("HclawLlama", "vk_env $k=$v")
            } catch (_: Throwable) { }
        }
        installBackHandler()   // v0.17.0: 手势返回/返回键先收覆盖层，不再一滑就退出 App
        // v0.18.0: 把原生崩溃日志路径交给 JNI（SIGSEGV/SIGABRT 时写盘，下次启动能检测到）
        try { NativeEngine.crashLogFile = java.io.File(cacheDir, "native-crash.log").absolutePath } catch (_: Throwable) { }

        val availMb = readMemAvailableMb()
        val spec = DeviceSpec(
            soc = readSoc(),
            availMemMb = availMb,
            bandwidth = Bandwidth.LPDDR4X,
            ufs = UFS.V31,
            npuGen = 0,
        )
        profile = Profiler.profileDevice(spec)
        registry = ToolRegistry()
        audit = AuditLogger(this)
        Privileged.init(applicationContext)
        llmConfig = LlmConfig.load(getSharedPreferences("hclaw_prefs", MODE_PRIVATE))
        // v0.24.0: 大模型加载期间 App 可能被 LMK 回收；重启后若用户启动的 MoE 服务已就绪，自动恢复连接（不自动拉起）
        if (MoeRuntime.isPending(prefs())) Thread {
            val modelId = MoeRuntime.adoptIfReady(prefs())
            if (modelId != null) runOnUiThread {
                llmConfig = LlmConfig.load(prefs())
                refreshModelBadge()
                addBot("检测到已就绪的本机 MoE 独立进程（$modelId），已恢复连接。", "设置")
            } else {
                // App 在模型加载期间被回收且服务未起来：恢复可能残留的内核 swappiness 改动
                MoeRuntime.restoreSwappiness(prefs())
            }
        }.start()
        loadChatLog()
        minimalMode = prefs().getBoolean(K_MINIMAL, false)
        agentEnabled = prefs().getBoolean(K_AGENT_ON, true)
        pureMode = prefs().getBoolean(K_PURE_MODE, false)
        splitMode = prefs().getBoolean(K_SPLIT_MODE, false)
        splitConsoleOnTop = prefs().getBoolean(K_SPLIT_CONSOLE_TOP, true)
        expertEnabled = prefs().getBoolean(K_EXPERT_ON, false) && !minimalMode
        expertKind = try {
            PrivKind.valueOf(prefs().getString(K_EXPERT_KIND, PrivKind.NONE.name) ?: PrivKind.NONE.name)
        } catch (_: Exception) { PrivKind.NONE }
        if (expertEnabled && expertKind != PrivKind.NONE) Privileged.activeKind = expertKind
        devMode = prefs().getBoolean(K_DEV_MODE, false)
        gatewayBypassed = prefs().getBoolean(K_GATEWAY_BYPASS, false) && devMode
        internetEnabled = prefs().getBoolean(K_INTERNET, true)
        statsEnabled = prefs().getBoolean(K_STATS_ON, true)
        // v0.6.0: CPU/GPU/内存默认全部显示（用户反馈"token 速度怎么只有 CPU 的"）；可在胶囊弹窗里单独关
        statsCpu = prefs().getBoolean(K_STATS_CPU, true)
        statsGpu = prefs().getBoolean(K_STATS_GPU, true)
        statsMem = prefs().getBoolean(K_STATS_MEM, true)
        statsNpu = prefs().getBoolean(K_STATS_NPU, true)
        gateway = Gateway(profile, registry, audit,
            confirmCb = { action, params ->
                // v0.11.0 本任务内记住: 相同动作+参数只确认一次, 多步任务不反复弹窗 (下一个任务重新计算)
                val sig = action.name + "|" + params.toString()
                if (sig in taskApprovedSigs) true else {
                    val ok = askConfirm(action, params)
                    if (ok) taskApprovedSigs.add(sig)
                    ok
                }
            },
            executor = DeviceExecutor { action, params -> executeOnDevice(action, params) },
            expertEnabled = { expertEnabled },
            gatewayBypass = { gatewayBypassed },
            internetEnabled = { internetEnabled },
        )
        registerShizukuListener()

        setContentView(buildUi())
        // window.insetsController 依赖 DecorView，必须在 setContentView 之后调用（否则 NPE）
        applySystemBars()
        // v0.9.0: 先恢复上次对话气泡; 没有历史才显示欢迎语 (转屏/Activity 重建不丢对话)
        if (restoreConversation() == 0) {
            addBot("你好，我是氢Claw。可以跟我聊天、查资料，也能帮你操作手机——动手前会先说明，你同意才执行。", null)
        }
        // 顶部状态条会自动跟踪操作服务是否已连接; 未连接时点「去开启」按引导授权即可
        if (expertEnabled) restoreExpertState()
        // v0.18.0: 上次原生层（GPU）推理崩溃过 → 自动把 GPU 方案切回 CPU，并在对话流里写清楚原因
        checkNativeCrashFallback()
        if (savedInstanceState == null) {
            handleTaskIntent(intent)
            handleProotProbeIntent(intent)
            handleOnnxProbeIntent(intent)
        }
        if (reopenSettingsAfterRecreate) {
            reopenSettingsAfterRecreate = false
            showSettingsDialog(resetScroll = true)
        }
        // v0.25.0 首次启动简易教程（仅弹一次；设置页底部可随时重看）
        if (savedInstanceState == null && !prefs().getBoolean(K_TUTORIAL_SEEN, false)
            && intent?.getStringExtra("task").isNullOrBlank()) {
            rootContainer?.post { showTutorialDialog() }
        }
    }

    /** 简易教程弹窗：首次启动自动弹出，设置页底部也可手动重看。 */
    private fun showTutorialDialog() {
        if (isFinishing || isDestroyed) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        box.addView(TextView(this).apply {
            text = Guide.TUTORIAL
            textSize = 12.5f
            setTextColor(C_DARK)
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        AlertDialog.Builder(this)
            .setTitle("简易教程 · 3 步上手")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("知道了，开始选模型") { _, _ ->
                prefs().edit().putBoolean(K_TUTORIAL_SEEN, true).apply()
                if (llmConfig.localModelPath.isEmpty() && !llmConfig.isHttp && !llmConfig.isOnnx) {
                    showModelDialog()
                }
            }
            .setNeutralButton("打开设置") { _, _ ->
                prefs().edit().putBoolean(K_TUTORIAL_SEEN, true).apply()
                showSettingsDialog(resetScroll = true)
            }
            .setNegativeButton("关闭") { _, _ ->
                prefs().edit().putBoolean(K_TUTORIAL_SEEN, true).apply()
            }
            .show()
    }

    /** 系统状态栏/导航栏跟随主题；亮色时用深色图标，暗色时用浅色图标。 */
    private fun applySystemBars() {
        val bar = HclawTheme.c("#F7F8FA")
        window.statusBarColor = bar
        window.navigationBarColor = bar
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val ctrl = window.insetsController
            val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            if (HclawTheme.dark) ctrl?.setSystemBarsAppearance(0, mask)
            else ctrl?.setSystemBarsAppearance(mask, mask)
        }
    }

    /**
     * v0.18.0: 原生层崩溃兜底。
     * 8 Gen 2 for Galaxy 等超频机上 Vulkan 推理可能中途 SIGSEGV（Kotlin 的 try/catch 抓不到，进程直接被杀）。
     * JNI 的崩溃信号处理器会把信号写进 cacheDir/native-crash.log；这里读到就：
     *  ① 把 GPU 方案自动降回 CPU（持久化，保证下次还能用）；
     *  ② 在对话流里留一条 ⚠ 提示，告诉用户"是 GPU 驱动崩的，不是模型坏了"。
     */
    private fun checkNativeCrashFallback() {
        val crash = NativeEngine.consumeCrashLog() ?: return
        android.util.Log.w("HclawLlama", "检测到上次原生崩溃：$crash")
        val cur = llmConfig
        if (cur.isNative && GpuMode.fromPref(cur.gpuMode) != GpuMode.CPU) {
            llmConfig = cur.copy(gpuMode = GpuMode.CPU.key)
            LlmConfig.save(prefs(), llmConfig)
            addTrace("⚠ 上次 GPU 推理触发原生崩溃（$crash）→ 已自动把 GPU 方案切回 CPU。可在「设置 → GPU 推理方案」里手动改回。")
        } else {
            addTrace("⚠ 检测到上次原生层崩溃（$crash）。")
        }
    }

    /**
     * v0.13.0 调试入口（无人值守验证 proot 用，不影响正常使用）:
     * `adb shell am start -n com.hydrogenclaw.app/.MainActivity --ei proot_install 1 --ei proot_selfcheck 1`
     * 结果写 logcat，标签 HClawProot.
     */
    private fun handleProotProbeIntent(intent: Intent?) {
        val doInstall = intent?.getIntExtra("proot_install", 0) == 1
        val doAdb = intent?.getIntExtra("proot_adb", 0) == 1
        val doCheck = intent?.getIntExtra("proot_selfcheck", 0) == 1
        val doLoop = intent?.getIntExtra("proot_loop", 0) == 1
        if (!doInstall && !doAdb && !doCheck && !doLoop) return
        Thread {
            if (doInstall) {
                val (ok, msg) = ProotInstaller.install(this) { }
                Log.i(TAG_PROOT, "INSTALL ok=$ok\n$msg")
            }
            if (doAdb) {
                val (ok, msg) = ProotSandbox.installAdbClient(this)
                Log.i(TAG_PROOT, "ADB ok=$ok\n$msg")
            }
            if (doLoop) {
                val port = AdbLoopback.savedPort(this)
                val open = AdbLoopback.probePort(port)
                val found = if (open) port else AdbLoopback.scanForPort(this)
                if (found != null && found != port) AdbLoopback.savePort(this, found)
                Log.i(TAG_PROOT, "LOOP probe open=$open found=$found")
                val (ok, msg) = AdbLoopback.connect(this)
                Log.i(TAG_PROOT, "LOOP ok=$ok\n$msg\n" + AdbLoopback.summaryLine(this))
            }
            if (doInstall || doCheck || doAdb) {
                val (ok, msg) = ProotSandbox.selfCheck(this)
                Log.i(TAG_PROOT, "SELFCHECK ok=$ok\n$msg")
                Log.i(TAG_PROOT, "STATUS " + ProotSandbox.status(this).toString())
                runOnUiThread { if (!isFinishing) controlStatusView?.text = msg }
            }
        }.start()
    }

    /**
     * v0.14.0 调试入口（无人值守验证 ONNX/NNAPI 用）:
     * `adb shell am start -n com.hydrogenclaw.app/.MainActivity --ei onnx_selftest 1 --ei onnx_run 1 --ei onnx_bench 1`
     * 结果写 logcat，标签 HClawOnnx。
     */
    private fun handleOnnxProbeIntent(intent: Intent?) {
        val doSelf = intent?.getIntExtra("onnx_selftest", 0) == 1
        val doRun = intent?.getIntExtra("onnx_run", 0) == 1
        val doBench = intent?.getIntExtra("onnx_bench", 0) == 1
        val doAdopt = intent?.getIntExtra("onnx_adopt", 0) == 1
        val doRaw = intent?.getIntExtra("onnx_raw", 0) == 1
        val doAudit = intent?.getIntExtra("onnx_audit", 0) == 1   // v0.18.3 排障：清缓存 + 完整 NNAPI 审计（ORT VERBOSE 日志进 logcat）
        val doDl = intent?.getIntExtra("onnx_dl", 0) == 1        // v0.18.4 无人值守下载：--ei onnx_dl 1 --es onnx_model <id>（进度/结果写 logcat）
        if (intent?.getIntExtra("onnx_split", 0) == 1) {
            OnnxEngine.forceSplit = true
            Log.i(TAG_ONNX, "SPLIT 强制开启（调试自证用；本机若无厂商后端，会标成 CPU 参考实现）")
        }
        val modelId = intent?.getStringExtra("onnx_model").orEmpty()
        if (!doSelf && !doRun && !doBench && !doAdopt && !doRaw && !doAudit && !doDl) return
        Thread {
            if (doDl) {
                val m = OnnxCatalog.byId(modelId)
                if (m == null) {
                    Log.w(TAG_ONNX, "DL 跳过：--es onnx_model <id> 没对上目录里的档位")
                } else {
                    try {
                        OnnxPool.unload()
                        onnxCancel.set(false)
                        var lastDlLog = 0L
                        Log.i(TAG_ONNX, "DL 开始 ${m.id} total=${m.totalBytes}")
                        OnnxModels.download(this, m, onnxCancel) { done, total, speed, _ ->
                            val now = System.currentTimeMillis()
                            if (now - lastDlLog >= 30000L || done >= total) {
                                lastDlLog = now
                                Log.i(TAG_ONNX, "DL 进度 ${m.id} ${done * 100 / total.coerceAtLeast(1)}% $done/$total speed=${speed / 1024}KB/s")
                            }
                        }
                        Log.i(TAG_ONNX, "DL 完成 ${m.id} installed=${OnnxModels.state(this, m).installed}")
                    } catch (t: Throwable) {
                        Log.e(TAG_ONNX, "DL 失败：${t.message}", t)
                    }
                }
            }
            if (doAudit) {
                val t0 = OnnxCatalog.byId(modelId) ?: OnnxModels.installed(this).firstOrNull()
                if (t0 == null) {
                    Log.w(TAG_ONNX, "AUDIT 跳过：没有已安装的 ONNX 档位")
                } else {
                    try {
                        NnapiAudit.forget(this, t0.id)
                        OnnxPool.unload()
                        Log.i(TAG_ONNX, "AUDIT 开始 model=${t0.id} providers=${OnnxRuntimeProbe.providers()} vendor=${NnapiVendor.detect().line()} dir=${OnnxModels.dir(this, t0).absolutePath}")
                        val e = OnnxEngine(OnnxModels.dir(this, t0), t0, true, 4, 1024, applicationContext)
                        Log.i(TAG_ONNX, "AUDIT 结束 model=${t0.id} provider=${e.providerLabel} verdict=${e.delegation?.line()} note=${e.delegation?.note?.replace('\n', ' ')}")
                        e.close()
                    } catch (t: Throwable) {
                        Log.e(TAG_ONNX, "AUDIT 失败：${t.message}", t)
                    }
                }
            }
            if (doSelf) {
                val p = OnnxRuntimeProbe.probe()
                Log.i(TAG_ONNX, "SELFTEST providers=${p.providers} nnapi=${p.nnapi} deviceOk=${p.nnapiDeviceOk} note=${p.note}")
                Log.i(TAG_ONNX, "SELFTEST installed=${OnnxModels.installed(this).joinToString(",") { it.id }}")
            }
            if (doAdopt) {
                var ok = 0
                OnnxCatalog.models.forEach { m -> if (OnnxModels.adopt(this, m).first) ok++ }
                Log.i(TAG_ONNX, "ADOPT ok=$ok/${OnnxCatalog.models.size}")
            }
            val target = OnnxCatalog.byId(modelId) ?: OnnxModels.installed(this).firstOrNull()
            if ((doRun || doBench) && target == null) {
                Log.w(TAG_ONNX, "RUN 跳过：没有已安装的 ONNX 档位（先 push 或下载）")
            }
            if (doRun && target != null) {
                try {
                    val e = OnnxEngine(OnnxModels.dir(this, target), target, true, 4, 512, applicationContext)
                    Log.i(TAG_ONNX, "INIT ${e.describe()} provider=${e.providerLabel} audit=${e.delegation?.line()}")
                    val out = e.generate("你好，请用一句话介绍你自己。", 24, 0.3f, null)
                    val st = e.lastStats
                    Log.i(TAG_ONNX, "RUN text=<<$out>> tokS=${st?.tokS} gen=${st?.genTokens} prefill=${st?.prefillMs} decode=${st?.decodeMs} stop=${st?.stoppedBy}")
                    e.close()
                } catch (t: Throwable) {
                    Log.e(TAG_ONNX, "RUN 失败：${t.message}", t)
                }
            }
            // v0.16.1 调试入口：原样续写（可指定 prompt / 长度），用来单独验证分词、采样与防复读，
            // 不经过聊天模板，也不受"基座模型不许聊天"的限制。
            if (doRaw && target != null) {
                try {
                    val rawPrompt = intent?.getStringExtra("raw_prompt") ?: "你好，请用一句话介绍你自己。"
                    val rawLen = (intent?.getIntExtra("raw_len", 48) ?: 48).coerceIn(4, 256)
                    val rawTemp = intent?.getFloatExtra("raw_temp", 0.7f) ?: 0.7f
                    OnnxPool.unload()
                    val e = OnnxEngine(OnnxModels.dir(this, target), target, true, 4, 512, applicationContext)
                    val out = e.generate(rawPrompt, rawLen, rawTemp, null)
                    val st = e.lastStats
                    Log.i(
                        TAG_ONNX,
                        "RAW prompt=<<${rawPrompt.take(30)}>> text=<<$out>> gen=${st?.genTokens} " +
                            "tokS=${st?.tokS} stop=${st?.stoppedBy} provider=${e.providerLabel}"
                    )
                    e.close()
                } catch (t: Throwable) {
                    Log.e(TAG_ONNX, "RAW 失败：${t.message}", t)
                }
            }
            if (doBench && target != null) {
                listOf(false, true).forEach { nn ->
                    try {
                        OnnxPool.unload()
                        val e = OnnxEngine(OnnxModels.dir(this, target), target, nn, 4, 512)
                        val t0 = System.currentTimeMillis()
                        val txt = e.generate("你好，请用一句话介绍你自己。", 24, 0.3f, null)
                        val ms = System.currentTimeMillis() - t0
                        Log.i(TAG_ONNX, "BENCH ${if (nn) "NNAPI" else "CPU"} tokS=${e.lastStats?.tokS} ms=$ms provider=${e.providerLabel} text=${txt.take(40)}")
                        e.close()
                    } catch (t: Throwable) {
                        Log.e(TAG_ONNX, "BENCH ${if (nn) "NNAPI" else "CPU"} 失败：${t.message}", t)
                    }
                }
                OnnxPool.unload()
            }
        }.start()
    }

    /**
     * 外部触发任务 (v0.1.0): am start -n com.hydrogenclaw.app/.MainActivity --es task "打开设置再回到桌面".
     * 只把文本填进输入框并走同一套链路 —— 提示注入检查 / 网关 / 确认弹窗全部保留, 不可能绕过用户确认.
     */
    private fun handleTaskIntent(intent: android.content.Intent?) {
        val task = intent?.getStringExtra("task")?.trim().orEmpty()
        if (task.isEmpty()) return
        input.setText(task)
        scroll.post { onSend() }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTaskIntent(intent)
        handleProotProbeIntent(intent)      // v0.13.0 调试入口：singleTop 下也能再次触发
        handleOnnxProbeIntent(intent)       // v0.14.0 调试入口：ONNX / NNAPI 验证
    }

    /* ---------- 日常对话记忆 (v0.2.0): 最近几轮闲聊进 prompt, 重启后仍记得 ---------- */

    private fun loadChatLog() {
        try {
            val arr = JSONArray(prefs().getString(K_CHAT_LOG, "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val t = arr.optJSONArray(i) ?: continue
                val u = t.optString(0, "")
                val a = t.optString(1, "")
                if (u.isNotEmpty()) chatLog.addLast(u to a)
            }
            while (chatLog.size > MAX_CHAT_TURNS) chatLog.removeFirst()
        } catch (_: Exception) { }
    }

    private fun saveChatLog() {
        try {
            val arr = JSONArray()
            chatLog.forEach { arr.put(JSONArray().put(it.first).put(it.second)) }
            prefs().edit().putString(K_CHAT_LOG, arr.toString()).apply()
        } catch (_: Exception) { }
    }

    /* ---------- v0.9.0 对话气泡持久化 (修复旋转屏幕/重建丢对话) ---------- */

    private fun saveConversation() {
        try {
            val arr = JSONArray()
            convMessages.forEach { (mine, meta, text) ->
                arr.put(JSONArray().put(mine).put(meta ?: "").put(text))
            }
            prefs().edit().putString(K_CONVERSATION, arr.toString()).apply()
        } catch (_: Exception) { }
    }

    private fun restoreConversation(): Int {
        convMessages.clear()   // v0.20.0: 分屏/主题切换重建 UI 时不重复追加历史气泡
        var count = 0
        try {
            val arr = JSONArray(prefs().getString(K_CONVERSATION, "[]") ?: "[]")
            convRestoring = true
            for (i in 0 until arr.length()) {
                val t = arr.optJSONArray(i) ?: continue
                val mine = t.optBoolean(0, false)
                val meta = t.optString(1, "").ifEmpty { null }
                val text = t.optString(2, "")
                if (text.isEmpty()) continue
                convMessages.add(Triple(mine, meta, text))
                addBubble(text, mine, meta)
                count++
            }
        } catch (_: Exception) {
        } finally {
            convRestoring = false
        }
        while (convMessages.size > MAX_CONV_MESSAGES) convMessages.removeAt(0)
        if (count > 0) scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        return count
    }

    /** 记一轮对话 (用户说的 + 助手回的), 只留最近 MAX_CHAT_TURNS 轮. */
    private fun rememberTurn(userText: String, assistantText: String) {
        chatLog.addLast(
            userText.replace('\n', ' ').take(100) to assistantText.replace('\n', ' ').take(160)
        )
        while (chatLog.size > MAX_CHAT_TURNS) chatLog.removeFirst()
        saveChatLog()
    }

    /** Shizuku 授权结果回调: 允许后自动开启专家模式 (Shizuku 通道). */
    private fun registerShizukuListener() {
        try {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener(
                rikka.shizuku.Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
                    if (requestCode != REQ_SHIZUKU) return@OnRequestPermissionResultListener
                    runOnUiThread {
                        Privileged.refreshShizuku()
                        if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            setExpertMode(true, PrivKind.SHIZUKU)
                            addBot("Shizuku 已授权，专家模式已开启（${PrivKind.SHIZUKU.label} 提权）。", "专家模式")
                        } else {
                            addBot("Shizuku 授权被拒绝，专家模式保持关闭。", "专家模式")
                        }
                        refreshExpertSection()
                    }
                }
            )
        } catch (_: Throwable) { }
    }

    /** App 启动时恢复上次的专家模式: 重新验证提权通道是否还可用, 掉线则自动关闭. */
    private fun restoreExpertState() {
        Thread {
            val ok = when (expertKind) {
                PrivKind.ROOT -> Privileged.detectRoot()
                PrivKind.SHIZUKU -> {
                    Privileged.refreshShizuku()
                    Privileged.shizukuGranted
                }
                else -> false
            }
            if (!ok) {
                runOnUiThread {
                    setExpertMode(false, PrivKind.NONE)
                    addBot("专家模式已自动关闭：${expertKind.label} 提权当前不可用（重启后 Shizuku 需重新启动，或 root 授权被撤销）。", "专家模式")
                }
            } else {
                Privileged.activeKind = expertKind
            }
        }.start()
    }

    /* ==================== UI 构建 ==================== */

    /** v0.20.0: 顶层入口，普通模式单页显示；分屏模式上下半屏分别显示 Linux 控制台与对话页。 */
    private fun buildUi(): View {
        val frame = FrameLayout(this)
        rootContainer = frame
        if (!splitMode) {
            frame.addView(buildChatPane(), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } else {
            val dm = resources.displayMetrics
            val widthDp = (dm.widthPixels / dm.density).toInt()
            val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val sbH = if (sbId > 0) resources.getDimensionPixelSize(sbId) else dp(24)
            val sidePad = if (widthDp > 720) ((widthDp - 720) * dm.density / 2).toInt() else 0
            val splitRoot = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(C_BG)
                setOnApplyWindowInsetsListener { v, insets ->
                    val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                    val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
                    val gest = insets.getInsets(android.view.WindowInsets.Type.mandatorySystemGestures())
                    var cutL = 0; var cutT = 0; var cutR = 0; var cutB = 0
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                        try {
                            insets.displayCutout?.let { c ->
                                cutL = c.safeInsetLeft; cutT = c.safeInsetTop
                                cutR = c.safeInsetRight; cutB = c.safeInsetBottom
                            }
                        } catch (_: Throwable) { }
                    }
                    v.setPadding(
                        maxOf(sidePad, cutL, gest.left),
                        maxOf(sbH, cutT),
                        maxOf(sidePad, cutR, gest.right),
                        maxOf(bars.bottom, ime.bottom, cutB, gest.bottom)
                    )
                    insets
                }
            }
            val consolePane = LinuxConsoleView(this,
                onSplitToggle = { setSplitMode(false, rebuild = false); showConsoleOverlay() },
                onClose = { setSplitMode(false) },
                embedded = true)
            val chatPane = buildChatPane(applyInsets = false)
            val divider = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(C_BORDER)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                addView(TextView(this@MainActivity).apply {
                    text = "Linux 控制台"
                    textSize = 10.5f
                    setTextColor(HclawTheme.c("#475569"))
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                })
                addView(pill("⇅ 交换", C_PRIMARY_SOFT, C_PRIMARY, fontSize = 10.5f) {
                    splitConsoleOnTop = !splitConsoleOnTop
                    prefs().edit().putBoolean(K_SPLIT_CONSOLE_TOP, splitConsoleOnTop).apply()
                    rebuildUi()
                })
                addView(pill("✕ 关闭分屏", HclawTheme.c("#F1F5F9"), HclawTheme.c("#475569"),
                    C_BORDER, 10.5f) { setSplitMode(false) })
            }
            splitDivider = divider
            if (splitConsoleOnTop) {
                splitRoot.addView(consolePane, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                splitRoot.addView(divider, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                splitRoot.addView(chatPane, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            } else {
                splitRoot.addView(chatPane, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                splitRoot.addView(divider, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                splitRoot.addView(consolePane, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            }
            frame.addView(splitRoot, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        return frame
    }

    private fun rebuildUi() {
        closeSettingsPage()
        closeConsoleOverlay()
        setContentView(buildUi())
        if (restoreConversation() == 0) {
            addBot("你好，我是氢Claw。可以跟我聊天、查资料，也能帮你操作手机——动手前会先说明，你同意才执行。", null)
        }
        renderBanners()
        renderDevBar()
        renderQuickChips()
        refreshTopChips()
    }

    private fun setSplitMode(on: Boolean, rebuild: Boolean = true) {
        splitMode = on
        prefs().edit().putBoolean(K_SPLIT_MODE, on).apply()
        if (rebuild) rebuildUi()
    }

    private fun toggleSplitMode() = setSplitMode(!splitMode)

    /** 一键纯净模式：隐藏技术状态胶囊、悬浮参数、工程/诊断/通道设置，只留聊天与常用入口。 */
    private fun setPureMode(on: Boolean) {
        pureMode = on
        prefs().edit().putBoolean(K_PURE_MODE, on).apply()
        rebuildUi()
        if (settingsOverlay != null) refreshSettingsPage()
        addTrace("纯净模式：${if (on) "已开启（隐藏技术参数）" else "已关闭"}")
    }

    private fun setThemeMode(key: String) {
        themeMode = key
        prefs().edit().putString(K_THEME, key).apply()
        reopenSettingsAfterRecreate = settingsOverlay != null
        recreate()
    }

    /** 全屏打开嵌入式 Linux 控制台（设置页入口）。 */
    private fun showConsoleOverlay() {
        val host = rootContainer ?: return
        closeConsoleOverlay()
        pushBackLayer("console") { closeConsoleOverlay() }
        val view = LinuxConsoleView(this, onSplitToggle = {
            closeConsoleOverlay()
            setSplitMode(true)
        }, onClose = { closeConsoleOverlay() })
        consoleOverlay = view
        val sa = safeAreaInset()
        view.setPadding(sa[0], maxOf(sa[1], dp(0)), sa[2], sa[3])
        host.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun closeConsoleOverlay() {
        consoleOverlay?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        consoleOverlay = null
        popBackLayer("console")
    }

    private fun buildChatPane(applyInsets: Boolean = true): LinearLayout {
        val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val sbH = if (sbId > 0) resources.getDimensionPixelSize(sbId) else dp(24)
        val dm = resources.displayMetrics
        val widthDp = (dm.widthPixels / dm.density).toInt()
        // 适配多尺寸: 手机竖屏占满; 平板/横屏等宽屏收成居中列 (最大 720dp)
        val sidePad = if (widthDp > 720) ((widthDp - 720) * dm.density / 2).toInt() else 0
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_BG)
        }
        if (applyInsets) root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            val gest = insets.getInsets(android.view.WindowInsets.Type.mandatorySystemGestures())
            var cutL = 0; var cutT = 0; var cutR = 0; var cutB = 0
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                try {
                    insets.displayCutout?.let { c ->
                        cutL = c.safeInsetLeft; cutT = c.safeInsetTop
                        cutR = c.safeInsetRight; cutB = c.safeInsetBottom
                    }
                } catch (_: Throwable) { }
            }
            v.setPadding(
                maxOf(sidePad, cutL, gest.left),
                maxOf(sbH, cutT),
                maxOf(sidePad, cutR, gest.right),
                maxOf(bars.bottom, ime.bottom, cutB, gest.bottom)
            )
            insets
        }

        // ---- 顶栏 (现代聊天应用样式) ----
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(C_SURFACE)
            setPadding(dp(14), dp(10), dp(10), dp(10))
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "H₂"
                textSize = 15f
                setTextColor(C_WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = rounded(C_PRIMARY, 20)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(10) }
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
                // 第一行: 氢Claw + 彩色胶囊（运行模型类型 / 档位 / 可用内存 / NNAPI 下沉节点）
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = "氢Claw"
                        textSize = 15.5f
                        setTextColor(C_DARK)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                    })
                    topChipsHost = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(6), 0, 0, 0)
                    }
                    // 胶囊多了就横向滚，不挤压标题、不换行；纯净模式隐藏技术状态胶囊
                    addView(android.widget.HorizontalScrollView(this@MainActivity).apply {
                        isHorizontalScrollBarEnabled = false
                        isFillViewport = false
                        visibility = if (pureMode) View.GONE else View.VISIBLE
                        addView(topChipsHost)
                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    })
                })
                // 第二行: 模型名称（点开模型设置）+ Agent / 通道 / 分屏 胶囊
                val subRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, 0)
                }
                modelBtn = TextView(this@MainActivity).apply {
                    textSize = 10.5f
                    setTextColor(C_MUTED)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    isClickable = true
                    setOnClickListener { showModelDialog() }
                }
                subRow.addView(modelBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                // v0.12.0 Agent 开关胶囊: 一眼看出"此刻会不会动手", 点一下切换 (关闭 = 纯对话)
                agentPill = TextView(this@MainActivity).apply {
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    maxLines = 1
                    isClickable = true
                    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, dp(26)).apply { leftMargin = dp(6) }
                    setOnClickListener { setAgentEnabled(!agentEnabled) }
                }
                subRow.addView(agentPill)
                // v0.10.0 主界面「通道」入口: 统一管理 无障碍 / root / Shizuku / ADB（纯净模式隐藏）
                if (!pureMode) subRow.addView(TextView(this@MainActivity).apply {
                    text = "通道"
                    textSize = 11f
                    setTextColor(C_PRIMARY)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    maxLines = 1
                    isClickable = true
                    background = rounded(C_PRIMARY_SOFT, 16, HclawTheme.c("#C7D2FE"))
                    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, dp(26)).apply { leftMargin = dp(6) }
                    setOnClickListener { showControlCenter() }
                })
                // v0.20.0 应用内上下分屏开关（纯净模式隐藏）
                if (!pureMode) subRow.addView(TextView(this@MainActivity).apply {
                    text = if (splitMode) "分屏 ✓" else "分屏"
                    textSize = 11f
                    setTextColor(if (splitMode) C_PRIMARY else C_MUTED)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    maxLines = 1
                    isClickable = true
                    background = rounded(if (splitMode) C_PRIMARY_SOFT else HclawTheme.c("#F1F5F9"),
                        16, if (splitMode) HclawTheme.c("#C7D2FE") else C_BORDER)
                    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, dp(26)).apply { leftMargin = dp(6) }
                    setOnClickListener { toggleSplitMode() }
                })
                addView(subRow)
            })
            addView(TextView(this@MainActivity).apply {
                text = "⋯"
                textSize = 20f
                setTextColor(C_DARK)
                gravity = Gravity.CENTER
                background = rounded(HclawTheme.c("#F1F5F9"), 18)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { leftMargin = dp(8) }
                isClickable = true
                setOnClickListener { showSettingsDialog(resetScroll = true) }
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(View(this).apply { setBackgroundColor(C_BORDER) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))

        // ---- 横幅区: 无障碍未开 / 工程模式 / 网关已关闭警示 ----
        bannerHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(bannerHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        renderBanners()

        // ---- 工程工具条 (仅工程模式显示) ----
        devBarHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(devBarHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        renderDevBar()

        // ---- 消息列表 ----
        msgList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(52))   // 底部留白给右下角悬浮状态指示
        }
        scroll = ScrollView(this).apply {
            addView(msgList)
            setBackgroundColor(C_BG)
            isVerticalScrollBarEnabled = false
        }
        // 消息区用 FrameLayout 叠一层悬浮状态指示 (右下角, 不挡输入栏/快捷胶囊)
        val chatFrame = FrameLayout(this)
        chatFrame.addView(scroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        statsView = TextView(this).apply {
            textSize = 10.5f
            setTextColor(HclawTheme.c("#475569"))
            setLineSpacing(dp(1).toFloat(), 1f)
            gravity = Gravity.END
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = rounded(HclawTheme.c("#F1F5F9"), 12, C_BORDER)
            isClickable = true
            alpha = 0.94f
            setOnClickListener { showStatsDialog() }
        }
        chatFrame.addView(statsView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(10); bottomMargin = dp(8)
        })
        root.addView(chatFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // ---- 快捷指令 (横向滚动胶囊) ----
        quickChipsHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        root.addView(HorizontalScrollHelper.wrap(this, quickChipsHost).apply { setBackgroundColor(C_BG) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        renderQuickChips()

        // ---- 输入栏 (圆角胶囊 + 圆形发送按钮) ----
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(C_SURFACE)
            setPadding(dp(10), dp(8), dp(10), dp(10))
            gravity = Gravity.BOTTOM
            input = EditText(this@MainActivity).apply {
                hint = "发消息给氢Claw…"
                textSize = 15f
                setTextColor(C_DARK)
                setHintTextColor(HclawTheme.c("#94A3B8"))
                background = rounded(HclawTheme.c("#F1F5F9"), 22, C_BORDER)
                setPadding(dp(16), dp(11), dp(16), dp(11))
                minHeight = dp(44)
                maxLines = 4
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = EditorInfo.IME_ACTION_SEND
                setOnEditorActionListener { _, actionId, event ->
                    if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE ||
                        (event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                            event.action == android.view.KeyEvent.ACTION_DOWN)) {
                        onSend(); true
                    } else false
                }
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            }
            addView(input)
            sendBtn = TextView(this@MainActivity).apply {
                text = "↑"
                textSize = 20f
                setTextColor(C_WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = rounded(C_PRIMARY, 22)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) }
                isClickable = true
                setOnClickListener { onSend() }
            }
            addView(sendBtn)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        refreshModelBadge()
        refreshAgentPill()
        refreshTopChips()
        return root
    }

    /* ==================== 样式工具 / 现代 UI 组件 ==================== */

    private fun rounded(bg: Int, radiusDp: Int, strokeColor: Int? = null, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(bg)
            if (strokeColor != null) setStroke(dp(strokeDp), strokeColor)
        }

    /** 胶囊按钮 (快捷指令 / 工程工具条). */
    private fun pill(text: String, bg: Int, fg: Int, stroke: Int? = null, fontSize: Float = 12f,
                     onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = fontSize
        setTextColor(fg)
        gravity = Gravity.CENTER
        setPadding(dp(13), dp(7), dp(13), dp(7))
        maxLines = 1
        background = rounded(bg, 18, stroke)
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            rightMargin = dp(8); topMargin = dp(2); bottomMargin = dp(2)
        }
    }

    /** 顶部横幅: 无障碍未开 / 工程模式开启 / 限制网关已关闭 (红色持续警示). */
    private fun renderBanners() {
        if (!::bannerHost.isInitialized) return
        runOnUiThread {
            bannerHost.removeAllViews()
            // v0.12.0 纯对话模式横幅: 开着 App 时也要一眼知道"它现在不会动手"
            if (!agentEnabled && !pureMode) {
                bannerHost.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundColor(HclawTheme.c("#E2E8F0"))
                    setPadding(dp(14), dp(6), dp(10), dp(6))
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = "对话模式：Agent 已关闭，只聊天，不操作手机"
                        textSize = 11.5f
                        setTextColor(HclawTheme.c("#475569"))
                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    })
                    addView(pill("开启 Agent", HclawTheme.c("#334155"), C_WHITE, fontSize = 11f) { setAgentEnabled(true) })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            if (!HclawAccessibilityService.isConnected) {
                // v0.21.0: root/Shizuku 专家通道已可用时不能再说「只能演示」(实测 root 截图/读屏/ADB 均真执行)
                val privReady = expertEnabled && Privileged.activeKind != PrivKind.NONE
                bannerHost.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundColor(HclawTheme.c("#FEF3C7"))
                    setPadding(dp(14), dp(6), dp(10), dp(6))
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = if (privReady)
                            "无障碍未开启 · 已启用 ${Privileged.activeKind.label} 通道，可动手"
                        else "操作服务未开启 · 只能演示，不能真的动手"
                        textSize = 11.5f
                        setTextColor(HclawTheme.c("#92400E"))
                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    })
                    addView(pill(if (privReady) "通道设置" else "去开启",
                        HclawTheme.c("#D97706"), C_WHITE, fontSize = 11f) {
                        if (privReady) showControlCenter() else openAccessibilitySettings()
                    })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            if (gatewayBypassed && !pureMode) {
                bannerHost.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundColor(HclawTheme.c("#FEE2E2"))
                    setPadding(dp(14), dp(6), dp(10), dp(6))
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = "⚠ 工程模式：限制网关已关闭，模型动作将直接执行"
                        textSize = 11.5f
                        setTextColor(HclawTheme.c("#B91C1C"))
                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    })
                    addView(pill("恢复", if (HclawTheme.dark) Color.parseColor("#7F1D1D") else HclawTheme.c("#B91C1C"), C_WHITE, fontSize = 11f) { toggleGatewayBypass() })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            } else if (devMode && !pureMode) {
                bannerHost.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundColor(C_PRIMARY_SOFT)
                    setPadding(dp(14), dp(6), dp(10), dp(6))
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = "工程模式已开启：测试向工具与详细输出已启用"
                        textSize = 11.5f
                        setTextColor(C_PRIMARY)
                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    })
                    addView(pill("设置", C_PRIMARY, C_WHITE, fontSize = 11f) { showSettingsDialog(resetScroll = true) })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }
    }

    /** 工程工具条 (仅工程模式): 关网关 / 测试靶子 / 自检 / 审计 / 测试确认 / 清空记忆. */
    private fun renderDevBar() {
        if (!::devBarHost.isInitialized) return
        runOnUiThread {
            devBarHost.removeAllViews()
            targetButtons.clear()
            if (!devMode || pureMode) return@runOnUiThread
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(12), dp(8), dp(12), dp(2))
            }
            row.addView(pill(
                if (gatewayBypassed) "限制网关：关 ⚠" else "限制网关：开",
                if (gatewayBypassed) C_DANGER else HclawTheme.c("#FEF3C7"),
                if (gatewayBypassed) C_WHITE else HclawTheme.c("#92400E"),
                fontSize = 11.5f
            ) { toggleGatewayBypass() })
            val target = pill("测试靶（点我 $tapCount 次）", HclawTheme.c("#7C3AED"), C_WHITE, fontSize = 11.5f) {
                tapCount++
                updateTargetLabels()
            }
            target.setTag("hclaw_test_target")
            targetButtons.add(target)
            row.addView(target)
            row.addView(pill("自检", C_SURFACE, C_DARK, C_BORDER, 11.5f) { runSelfCheck() })
            row.addView(pill("更多…", C_SURFACE, C_DARK, C_BORDER, 11.5f) { showSettingsDialog(resetScroll = true) })
            devBarHost.addView(HorizontalScrollHelper.wrap(this, row), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun updateTargetLabels() {
        runOnUiThread {
            targetButtons.forEach { it.text = "测试靶（点我 $tapCount 次）" }
        }
    }

    /** 快捷指令: 纯净模式只给普通人看得懂的话；工程模式与对话模式各自分流。 */
    private fun renderQuickChips() {
        if (!::quickChipsHost.isInitialized) return
        quickChipsHost.removeAllViews()
        val labels = ArrayList<String>()
        if (pureMode) {
            labels.addAll(listOf("今天天气怎么样", "帮我打开相机", "讲个笑话", "手机还剩多少电", "现在几点了"))
            labels.forEach { label ->
                quickChipsHost.addView(pill(label, C_SURFACE, C_MUTED, C_BORDER, 12f) {
                    input.setText(label)
                    onSend()
                })
            }
            return
        }
        if (!agentEnabled) {
            // v0.12.0 纯对话模式: 不再给"截个图/回到桌面"这类注定不会执行的指令
            labels.addAll(listOf(
                "解释一下什么是 NPU", "帮我理清今天的待办", "把这段话改得更简洁",
                "讲个冷笑话", "用三句话说明 proot 是什么"
            ))
            labels.forEach { label ->
                quickChipsHost.addView(pill(label, C_SURFACE, C_MUTED, C_BORDER, 12f) {
                    input.setText(label)
                    onSend()
                })
            }
            return
        }
        if (devMode) labels.add("点一下测试靶")
        labels.addAll(listOf(
            "看看本机信息", "看看当前屏幕", "截个图", "搜一下DeepSeek最新消息",
            "回到桌面", "关掉设置", "把亮度调到一半", "输入 hello", "打开相机", "发消息给张三"
        ))
        val expertDemo = setOf("回到桌面", "关掉设置", "把亮度调到一半")
        labels.forEach { label ->
            val isExpert = label in expertDemo
            quickChipsHost.addView(pill(
                if (isExpert) "$label *" else label,
                C_SURFACE,
                if (isExpert) C_WARN else C_PRIMARY,
                C_BORDER,
                12f
            ) {
                input.setText(label)
                onSend()
            })
        }
    }

    /* ==================== v0.12.0 Agent 开关 (纯对话模式) ==================== */

    /** 顶栏胶囊状态: 开=Agent(主色实心感), 关=对话(灰边) —— 颜色就是状态, 不靠文字猜. */
    private fun refreshAgentPill() {
        val p = agentPill ?: return
        runOnUiThread {
            if (agentEnabled) {
                p.text = if (pureMode) "自动" else "Agent"
                p.setTextColor(C_PRIMARY)
                p.typeface = Typeface.DEFAULT_BOLD
                p.background = rounded(C_PRIMARY_SOFT, 16, HclawTheme.c("#C7D2FE"))
            } else {
                p.text = "对话"
                p.setTextColor(C_MUTED)
                p.typeface = Typeface.DEFAULT
                p.background = rounded(HclawTheme.c("#F1F5F9"), 16, C_BORDER)
            }
        }
    }

    /**
     * 切换 Agent 开关.
     * 关闭后: 不进工具表、不执行设备操作, 从链路上根除"它自己动手"的可能;
     * 已经在跑的任务不打断 (避免半途留下未完成动作), 下一个任务才生效.
     */
    private fun setAgentEnabled(on: Boolean) {
        if (agentEnabled == on) return
        agentEnabled = on
        prefs().edit().putBoolean(K_AGENT_ON, on).apply()
        refreshAgentPill()
        renderBanners()
        renderQuickChips()
        addTrace(if (on) "Agent 开关：开启（可执行设备操作，写操作仍需逐次确认）"
        else "Agent 开关：关闭 → 纯对话模式（不调用工具、不执行任何设备操作）")
        refreshSettingsPage()
    }

    private fun refreshDevUi() {
        renderBanners()
        renderDevBar()
        renderQuickChips()
        refreshModelBadge()
    }

    /* ==================== 对话 ==================== */

    private fun onSend() {
        if (busy) return
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        addMe(text)
        // 后台线程跑链路: 确认弹窗的 CountDownLatch 需要阻塞等待, 不能在主线程
        Thread {
            try {
                runAgent(text)
            } catch (t: Throwable) {
                // v0.25.5: 任何未捕获异常(含 Error)都不能让 busy 永久为 true、发送按钮卡死
                android.util.Log.e("HclawAgent", "runAgent 未捕获异常", t)
                addBot("执行过程中发生意外错误，已安全停止，不会继续操作手机。\n${t.message ?: t.javaClass.simpleName}", "运行错误")
                onDone()
            }
        }.start()
    }

    private fun addMe(text: String) = runOnUiThread { addBubble(text, true, null) }

    private fun addBot(text: String, meta: String? = null) = runOnUiThread { addBubble(text, false, meta) }

    /** 气泡: 用户右侧靛蓝; 助手左侧(带 H₂ 头像)白色描边; 最大宽度按屏宽自适应. 返回气泡 TextView (v0.10.0 流式用). */
    private fun addBubble(text: String, mine: Boolean, meta: String?, persist: Boolean = true): TextView {
        val dm = resources.displayMetrics
        val contentW = (dm.widthPixels - dp(24)).coerceAtLeast(dp(200))
        val maxBubbleW = (contentW * if (mine) 0.82f else 0.78f).toInt().coerceAtLeast(dp(160))
        val body = if (meta != null) "$meta\n$text" else text
        val bubble = TextView(this).apply {
            this.text = body
            textSize = if (mine) 15f else 14.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(if (mine) C_WHITE else C_DARK)
            background = if (mine) rounded(C_BUBBLE_ME, 18)
            else rounded(C_BUBBLE_BOT, 18, C_BORDER)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = maxBubbleW
            movementMethod = ScrollingMovementMethod()
            // v0.12.0 长按复制: 诊断/结果类长文本经常要贴给别人, 不必再手抄
            setOnLongClickListener {
                copyToClipboard(this.text.toString())
                true
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(4); bottomMargin = dp(4)
            }
            if (!mine) {
                addView(TextView(this@MainActivity).apply {
                    this.text = "H₂"
                    textSize = 10f
                    setTextColor(C_PRIMARY)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    background = rounded(C_PRIMARY_SOFT, 14, HclawTheme.c("#C7D2FE"))
                    layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                        rightMargin = dp(8); topMargin = dp(2)
                    }
                })
            }
            addView(bubble)
        }
        msgList.addView(row)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        // v0.9.0: 记录并落盘, 供旋转屏幕/Activity 重建后恢复 (persist=false 供流式气泡完成后统一写入)
        if (!convRestoring && persist) {
            convMessages.add(Triple(mine, meta, text))
            while (convMessages.size > MAX_CONV_MESSAGES) convMessages.removeAt(0)
            saveConversation()
        }
        return bubble
    }

    /** v0.12.0 复制到剪贴板 (长按气泡 / 诊断卡共用). */
    private fun copyToClipboard(text: String) {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("氢Claw", text))
            android.widget.Toast.makeText(this, "已复制 ${text.length} 字", android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) { }
    }

    /** 技术细节归纳成一行小字 (替代之前每步 3~4 个冗长气泡). */
    private fun addTrace(line: String) = runOnUiThread {
        android.util.Log.i("HclawAgent", "TRACE $line")
        val tv = TextView(this).apply {
            text = line
            textSize = 11f
            setTextColor(C_TRACE)
            background = rounded(C_TRACE_BG, 12)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            maxWidth = (resources.displayMetrics.widthPixels * 0.86f).toInt()
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        msgList.addView(tv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            leftMargin = dp(36); topMargin = dp(2); bottomMargin = dp(2)
        })
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    /** v0.6.0 深度思考: 新任务清空轨迹. */
    private fun resetThink() = runOnUiThread {
        thinkLines.clear()
        thinkView?.let { msgList.removeView(it) }
        thinkView = null
    }

    /** v0.6.0 深度思考: 追加一步决策; 胶囊实时显示步数, 点开看完整链路 (定位模型卡在哪一步). */
    private fun addThink(stage: String, detail: String) = runOnUiThread {
        val line = "$stage · ${detail.replace('\n', ' ').take(240)}"
        android.util.Log.i("HclawAgent", line)
        thinkLines.add(line)
        val tv = thinkView ?: TextView(this).apply {
            textSize = 11f
            setTextColor(HclawTheme.c("#4338CA"))
            background = rounded(HclawTheme.c("#EEF2FF"), 12, HclawTheme.c("#C7D2FE"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            isClickable = true
            setOnClickListener { showThinkDialog() }
            thinkView = this
            msgList.addView(this, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(36); topMargin = dp(4); bottomMargin = dp(4)
            })
        }
        // v0.10.0: 深度思考内容直接显示在对话流里 (最近 4 步), 点击看全部
        tv.maxLines = 14
        tv.ellipsize = android.text.TextUtils.TruncateAt.END
        tv.text = "🧠 深度思考 · ${thinkLines.size} 步\n" + thinkLines.takeLast(4).joinToString("\n") + "\n（点击查看全部）"
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun showThinkDialog() {
        val tv = TextView(this).apply {
            text = if (thinkLines.isEmpty()) "这次任务还没有记录到决策步骤。" else
                thinkLines.joinToString("\n\n") { "• $it" }
            textSize = 12.5f
            setTextColor(C_DARK)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("深度思考轨迹（${thinkLines.size} 步）")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("关闭", null)
            .show()
    }

    /** v0.6.0 结果分层: 主结论短句 + 详情可展开, 不再把一大段文本直接糊在气泡里. */
    private fun addResultCard(title: String, summary: String, full: String, meta: String? = null) = runOnUiThread {
        val dm = resources.displayMetrics
        val maxBubbleW = ((dm.widthPixels - dp(24)) * 0.78f).toInt().coerceAtLeast(dp(160))
        val short = if (summary.length > 150) summary.take(150) + "…" else summary
        val body = android.text.SpannableStringBuilder()
        if (meta != null) body.append(meta).append('\n')
        val t0 = body.length
        body.append(title)
        body.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), t0, t0 + title.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        body.append('\n').append(short)

        val bubble = TextView(this).apply {
            text = body
            textSize = 14f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(C_DARK)
            background = rounded(C_BUBBLE_BOT, 18, C_BORDER)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = maxBubbleW
            movementMethod = ScrollingMovementMethod()
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bubble)
            if (full.length > short.length + 8) {
                addView(TextView(this@MainActivity).apply {
                    text = "展开全部 ›"
                    textSize = 11.5f
                    setTextColor(C_PRIMARY)
                    setPadding(dp(10), dp(2), dp(10), dp(4))
                    isClickable = true
                    setOnClickListener { showFullTextDialog(title, full) }
                })
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(4); bottomMargin = dp(2)
            }
            addView(TextView(this@MainActivity).apply {
                text = "H₂"
                textSize = 10f
                setTextColor(C_PRIMARY)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = rounded(C_PRIMARY_SOFT, 14, HclawTheme.c("#C7D2FE"))
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                    rightMargin = dp(8); topMargin = dp(2)
                }
            })
            addView(content, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        msgList.addView(row)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun showFullTextDialog(title: String, full: String) {
        val tv = TextView(this).apply {
            text = full
            textSize = 13f
            setTextColor(C_DARK)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("关闭", null)
            .show()
    }

    /** "思考中" 轻量指示 (替代之前整条气泡). */
    private fun showTyping(text: String) = runOnUiThread {
        hideTypingInternal()
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11.5f
            setTextColor(C_MUTED)
            background = rounded(C_TRACE_BG, 12)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            leftMargin = dp(36); topMargin = dp(4); bottomMargin = dp(4)
        }
        msgList.addView(tv, lp)
        typingRow = tv
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    /**
     * v0.10.0 流式回复: 先放一个空气泡, 每来一段 token 更新文本 + 实时 tok/s; 完成后落盘.
     * 返回完整文本 (界面气泡已创建, 调用方不需要再 addBot).
     */
    private fun streamReply(llm: LLM, prompt: String, maxTokens: Int, meta: String? = null): String {
        var bubbleRef: TextView? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        val prefix = if (meta != null) "$meta\n" else ""
        runOnUiThread {
            bubbleRef = addBubble("▍ 预填充上下文…", false, meta, persist = false)
            latch.countDown()
        }
        try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) { }
        val bubble = bubbleRef
        val sb = StringBuilder()
        val t0 = System.currentTimeMillis()
        var pieces = 0
        var lastPush = 0L
        var firstTokenMs = -1L
        // v0.11.0 首 token 延迟反馈: 预填充期间每秒更新已等待秒数, 首个 token 到达后停止
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        val ticker = Thread {
            try {
                while (!started.get()) {
                    val ms = System.currentTimeMillis() - t0
                    if (ms > 120_000L) break
                    val sec = ms / 1000
                    if (sec >= 1) {
                        runOnUiThread {
                            bubble?.text = prefix + "▍ 正在预填充上下文（prompt 约 ${prompt.length} 字）… 已等 ${sec}s"
                            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                        }
                    }
                    Thread.sleep(1000)
                }
            } catch (_: Throwable) { }
        }.apply { isDaemon = true; start() }
        val out = try {
            llm.chatStream(prompt, maxTokens) { delta ->
                if (started.compareAndSet(false, true)) firstTokenMs = System.currentTimeMillis() - t0
                sb.append(delta)
                pieces++
                val now = System.currentTimeMillis()
                val tokS = pieces * 1000.0 / (now - t0).coerceAtLeast(1)
                // 粗略 ETA: 剩余预算 token / 当前速度 (只作体感参考, 模型可能提前 EOS)
                val eta = if (pieces in 1 until maxTokens) (maxTokens - pieces) / tokS else -1.0
                SystemStats.setLiveSpeed(tokS, if (eta >= 0) eta.toInt().coerceIn(0, 3600) else -1)
                if (now - lastPush >= 90) {
                    lastPush = now
                    val cur = sb.toString()
                    runOnUiThread {
                        bubble?.text = prefix + cur + (if (eta >= 0) "▍ 约剩 ${eta.toInt().coerceIn(0, 3600)}s" else "▍")
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                    }
                }
            }
        } catch (e: Exception) {
            started.set(true)
            SystemStats.clearEta()
            runOnUiThread { bubble?.text = prefix + "生成失败：${e.message ?: e.javaClass.simpleName}" }
            throw e
        }
        started.set(true)
        SystemStats.clearEta()
        val finalText = out.ifEmpty { sb.toString() }
        runOnUiThread {
            bubble?.text = prefix + finalText
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
        if (firstTokenMs >= 0) {
            val totalMs = (System.currentTimeMillis() - t0).coerceAtLeast(1)
            addThink("流式生成", "首 token 等待 ${firstTokenMs}ms · 共 ${pieces} token · " +
                String.format(java.util.Locale.US, "%.1f tok/s", pieces * 1000.0 / totalMs))
        }
        if (finalText.isNotEmpty()) {
            convMessages.add(Triple(false, meta, finalText))
            while (convMessages.size > MAX_CONV_MESSAGES) convMessages.removeAt(0)
            saveConversation()
        }
        return finalText
    }

    private fun hideTyping() = runOnUiThread { hideTypingInternal() }

    private fun hideTypingInternal() {
        (typingRow as? TextView)?.let { msgList.removeView(it) }
        typingRow = null
    }

    /** 参数摘要素 (归纳繁琐的输出参数: 把 JSON 折叠成一句人话). */
    private fun paramSummary(action: String, p: JSONObject): String = when (action) {
        "tap" -> p.optString("target")
        "input_text" -> "\"${p.optString("text").take(24)}\""
        "launch_app", "force_stop" -> p.optString("package")
        "set_setting" -> "${p.optString("key")}=${p.optString("value")}"
        "press_key" -> p.optString("key")
        "swipe" -> p.optString("direction")
        "web_search" -> "\"${p.optString("query").take(30)}\""
        "fetch_url" -> p.optString("url").take(60)
        "weather" -> p.optString("city", "").ifEmpty { "默认北京" }
        "list_apps" -> "全部应用"
        "install_apk" -> p.optString("path").take(40).ifEmpty { "（未给路径）" }
        "calc" -> p.optString("expr").take(40)
        "date_time" -> p.optString("what").take(20).ifEmpty { "当前" }
        "battery" -> "本机电池"
        "copy_text" -> "\"${p.optString("text").take(30)}\""
        "open_app", "stop_app" -> p.optString("name")
        "random" -> p.optString("spec").take(30).ifEmpty { "1-6" }
        "system_switch" -> "${p.optString("key")}=${p.optString("on", "true")}"
        "read_file", "list_dir" -> p.optString("path").ifEmpty { "工作目录" }
        "write_file" -> "${p.optString("path")}（${p.optString("text").length} 字符）"
        "copy_file" -> "${p.optString("from")} → ${p.optString("to")}"
        "find_file" -> "\"${p.optString("query").take(30)}\" in ${p.optString("path").ifEmpty { "工作目录" }}"
        "read_notification" -> "最近 ${p.optString("limit", "10")} 条"
        else -> ""
    }

    /** 单行动作轨迹 (工程模式下附带原始参数 JSON). */
    private fun traceLine(action: String, params: JSONObject, decision: Decision, detail: String): String {
        val ps = paramSummary(action, params)
        val head = "⚙ ${actionLabel(action)}" + (if (ps.isNotEmpty()) "「$ps」" else "")
        val d = detail.replace('\n', ' ').take(42)
        val raw = if (devMode) "  " + params.toString().take(64) else ""
        return "$head · ${decision.value} · $d$raw"
    }

    /** 确认弹窗用的人类可读参数 (key = value 行). */
    private fun describeParams(params: JSONObject): String {
        val keys = params.keys()
        if (!keys.hasNext()) return "（无参数）"
        val lines = ArrayList<String>()
        while (keys.hasNext()) {
            val k = keys.next()
            lines.add("$k = ${params.opt(k)?.toString()?.take(80) ?: ""}")
        }
        return lines.joinToString("\n")
    }

    /* ==================== Agent 单步链路 ==================== */

    private fun runAgent(text: String) {
        val tRun0 = System.currentTimeMillis()   // v0.18.0: 分段计时，定位"等 20 秒才开始跑模型"卡在哪
        runOnUiThread { busy = true; sendBtn.isEnabled = false; sendBtn.alpha = 0.45f }
        resetThink()
        taskApprovedSigs.clear()
        addThink("用户指令", text)
        addThink("运行环境", "模型=${llmConfig.summary()} · 网关${if (gatewayBypassed) "已关闭" else "正常"} · " +
            "提权=${expertKind.label} · 联网=${if (internetEnabled) "开" else "关"}")

        // v0.3.0 网关减负: 用户本人输入不作为污点源 —— 污点检查只针对模型读取的不可信内容
        // (界面文本 / 通知等, 由 Gateway 在 sourceText 上做). 不再因为用户说了句带链接的话就整句隔离.
        val deviceSummary = DeviceInfo.summary(this)
        val tSummary = System.currentTimeMillis()

        // v0.12.0 Agent 开关: 关闭时在这里就分流, 后面的工具表 / 网关一律不进入
        if (!agentEnabled) {
            addThink("Agent 开关", "已关闭 → 纯对话模式：不选工具、不执行设备操作")
            chatOnlyReply(text, deviceSummary)
            return
        }

        // ONNX 装的是基座模型（distilGPT2 / GPT-2）时，Agent 决策在原理上就不可能成立——
        // 它不会按 prompt 输出 JSON。这里直接说清楚并给可执行出路，不再让它吐 160 token 的「不、不、不…」。
        if (llmConfig.isOnnx && OnnxLlm.isBaseModelId(llmConfig.onnxModelId)) {
            addThink("Agent 决策", "跳过：当前档位是基座模型（只会续写，不会按指令输出 JSON）")
            addBot(
                OnnxLlm.noticeFor(llmConfig.onnxModelId) + "\n\n（Agent 模式需要 instruct 档，所以这一步没有跑推理。）",
                "ONNX"
            )
            onDone()
            return
        }

        // 1. 模型决策 (本地 GGUF / ONNX / HTTP 外部模型, 可插拔)
        val decision = inferPlan()
        addThink("推理后端", "${decision.backend.label} · ${decision.plan.label}（偏好 ${decision.pref.label}）")
        val llm = try {
            buildLlm(llmConfig, decision.plan, this)
        } catch (e: Exception) {
            addBot("模型配置不完整，什么都没做。\n${e.message}", "模型错误")
            onDone()
            return
        }
        // 多步闭环: 模型执行一步后把结果回喂, 由模型决定继续还是 done.
        val multiStep = true
        val maxSteps = MAX_TASK_STEPS
        if (llmConfig.isNative) {
            showTyping("正在思考…（本地模型 ${java.io.File(llmConfig.localModelPath).name}，首次加载需几秒）")
        } else if (llmConfig.isOnnx) {
            showTyping("正在思考…（ONNX ${OnnxCatalog.byId(llmConfig.onnxModelId)?.name ?: "模型"}，" +
                (if (OnnxRuntimeProbe.hasNnapi()) "NNAPI 优先" else "CPU") + "，端侧慢，请稍等）")
        } else if (llmConfig.isHttp) {
            showTyping("正在请求模型服务 ${llmConfig.baseUrl} …")
        }

        val history = ArrayList<String>()
        // v0.25.1: 污点源只来自模型读到的不可信内容 (界面/通知/网页/外部文件/日志),
        // 不是用户本人输入. 后续写/危险动作经网关隔离检查, 与 Python 镜像 source_text=ui 对齐.
        var untrustedSource = ""
        val untrustedReadActions = setOf("ui_dump", "read_notification", "web_search", "fetch_url",
            "weather", "read_file", "list_dir", "find_file", "run_shell", "adb_dump", "logcat", "proc_top")
        for (step in 1..maxSteps) {
            // v0.25.0: 全量工具表，所有后端同一个事实来源；意图与工具选择完全交给模型。
            // reply 只在第 1 步放行，多步收尾统一用 done(summary)；
            // 专家模式关闭时连 grammar 都不暴露 expert=true 工具，避免模型误选后被网关拒绝。
            var raw = ""
            var parsed: ParsedAction? = null
            while (true) {
                val grammarNames = registry.names().filter { name ->
                    val a = registry.get(name)
                    (a == null || !a.expert || expertEnabled) && when (name) {
                        "done" -> multiStep && step > 1
                        "reply" -> step == 1
                        else -> true
                    }
                }
                addThink("第${step}步·约束", "可用工具 ${grammarNames.size} 个 · ${if (step == 1) "首步" else "后续步"}")
                val prompt = if (llmConfig.isHttp) {
                    if (step == 1) buildHttpAgentPrompt(registry, text, grammarNames, expertEnabled, chatLog.toList(), deviceSummary)
                    else buildHttpNextStepPrompt(registry, text, grammarNames, history)
                } else if (step == 1) {
                    buildAgentPrompt(registry, text, expertEnabled, chatLog.toList(), deviceSummary)
                } else {
                    buildNextStepPrompt(registry, text, history, expertEnabled)
                }
                addThink("第${step}步·prompt", "${prompt.length} 字符 · 全量工具表 ${grammarNames.size} 个")
                val tGen0 = System.currentTimeMillis()
                raw = try {
                    llm.generate(
                        prompt,
                        if (step == 1) makeStrictGrammar(grammarNames) else makeNextStepGrammar(grammarNames)
                    )
                } catch (e: Exception) {
                    addThink("第${step}步·模型", "调用失败：${e.message}")
                    val hint = when {
                        llmConfig.isNative -> "\n\n点右上角「模型」可换一个更小的 GGUF 模型，或配置 HTTP 外部模型。"
                        llmConfig.isHttp -> "\n\n点右上角「模型」检查服务地址与模型名，或切回本地模型。"
                        else -> ""
                    }
                    addBot("模型调用失败，什么都没做。\n${e.message}$hint", "模型错误")
                    onDone()
                    return
                }
                if (step == 1) {
                    // 分段计时：把等待拆成 设备摘要 / 准备 / 模型首包 写进 logcat(HclawTiming) 与思考轨迹，
                    // 便于定位模型加载 / NNAPI 审计 / grammar 编译 各自的耗时。
                    val tGen1 = System.currentTimeMillis()
                    val pre = tGen0 - tRun0
                    val genMs = tGen1 - tGen0
                    android.util.Log.i(
                        "HclawTiming",
                        "AGENT summary=${tSummary - tRun0}ms prep=${pre}ms generate=${genMs}ms (mode=${llmConfig.mode})"
                    )
                    addThink("耗时", "准备 ${pre}ms（摘要 ${tSummary - tRun0}）· 模型首包 ${genMs}ms")
                }
                addThink("第${step}步·模型原始输出", raw.take(200))
                parsed = parseActionOutput(raw)
                addThink("第${step}步·解析", if (parsed != null)
                    "action=${parsed.action} params=${parsed.params}" else "解析失败：${raw.take(80)}")
                break
            }

            if (parsed == null) {
                // v0.14.0: 无 grammar 约束的后端 (ONNX/HTTP) 首步常直接开口说话 (「你好! 我是…」),
                // 以前直接判"任务终止"; 现在首步纯文本 → 当成 reply 走正常对话 (不会去碰设备).
                val plain = raw.trim()
                if (step == 1 && plain.isNotEmpty() && !plain.contains('{')) {
                    addThink("第1步·兜底", "无 JSON 的纯文本输出 → 按 reply 直接回话")
                    addTrace("回话兜底：模型直接开口（非动作 JSON）→ 转为 reply")
                    parsed = ParsedAction("reply", JSONObject().put("text", plain))
                } else {
                    addThink("第${step}步·终止", "输出无法解析成合法动作，任务终止")
                    val onnxHint = if (llmConfig.isOnnx)
                        "\n\n提示：ONNX 后端没有 grammar 约束。如果你装的是 distilGPT2 / GPT-2 这类「链路验证基座」，" +
                            "它只会续写、不会按指令输出 JSON —— 换成 Qwen2.5-0.5B-Instruct 或 1.5B 档再试。" else ""
                    addBot("模型输出无法解析成合法动作，什么都没做。\n原始输出：${raw.take(200)}$onnxHint", "模型输出")
                    onDone()
                    return
                }
            }
            val p = parsed ?: run { addBot("模型输出无法解析成合法动作，什么都没做。"); onDone(); return }

            val actionName = p.action
            val params = p.params

            // reply: 日常对话直接回话 —— 不碰设备、不弹确认、不进网关
            if (actionName == "reply") {
                val decisionText = params.optString("text", "").trim()
                var replyText = decisionText
                // 两段式: 决策步只决定"该回话" (JSON 约束下小模型常把用户原话填进 text);
                // 再用自由对话重新生成一遍 (无 grammar, 走 chat template) 更像人话.
                // 若生成结果只是复读用户原话, 换强调"别复读"的 prompt 再试一次 (小模型偶发偷懒).
                var chatText = ""
                var streamedChat: String? = null
                // 原生后端真流式、其它后端一次性返回；上限由「对话回复上限」配置控制，不再内置创作硬墙。
                for (attempt in 0..1) {
                    try {
                        val prompt = buildChatPrompt(text, chatLog.toList(), deviceSummary, strictNoEcho = attempt > 0)
                        val c = if (llmConfig.isNative) {
                            val s = cleanupChatText(streamReply(llm, prompt, llmConfig.replyMaxTokens,
                                if (attempt == 0) null else "重新生成"))
                            streamedChat = s
                            s
                        } else cleanupChatText(llm.chat(prompt))
                        if (c.isNotEmpty()) chatText = c
                        if (c.isNotEmpty() && !looksLikeEcho(c, text)) break
                    } catch (_: Exception) { }
                }
                // 两份候选都过"复读检测": 非复读的候选里挑信息量更大的 (通常更像完整回应)
                val candidates = listOf(chatText, decisionText).filter {
                    it.isNotEmpty() && !looksLikeEcho(it, text)
                }
                replyText = when {
                    // 两份候选都过复读检测: 都不是复读就选信息量更大的那句; 都复读才勉强用自由生成
                    candidates.isNotEmpty() -> candidates.maxByOrNull { it.length }!!
                    chatText.isNotEmpty() -> chatText
                    else -> decisionText
                }
                if (replyText.isEmpty()) {
                    // 兜底: 自由生成没成功时, 本机类问题直接用采集到的真实信息回答, 不再说"不知道"
                    replyText = if (looksLikeDeviceQuestion(text)) deviceSummary else "……（模型这次没说出内容）"
                }
                addThink("第${step}步·回复", "两段式：决策「${decisionText.take(40)}」+ 自由生成「${chatText.take(40)}」→ 采用「${replyText.take(60)}」")
                // 原生流式气泡已经显示最终文本时不再重复 addBot
                val alreadyStreamed = llmConfig.isNative && !streamedChat.isNullOrEmpty() && replyText == streamedChat
                if (!alreadyStreamed) addBot(replyText)
                rememberTurn(text, replyText)
                onDone()
                return
            }
            // done: 多步任务的终结符, 模型认为任务已完成
            if (actionName == "done") {
                val summary = params.optString("summary", "").trim()
                addThink("第${step}步·结束", "模型输出 done（「${summary.take(40)}」）→ 任务完成")
                addBot(if (summary.isNotEmpty()) "任务完成：$summary" else "任务完成。")
                // 注意: 任务执行轮不写入闲聊记忆 (chat_log 只留对话轮), 避免 "已完成任务：…" 污染后续聊天上下文
                onDone()
                return
            }

            // v0.4.0: 繁琐输出归纳 —— 动作 + 参数 + 网关判定 + 结果 合成一条单行轨迹 (不再刷 3~4 个气泡)
            //   工程模式下轨迹会附带原始参数 JSON; 确认弹窗仍单独弹出让用户把关.
            val check = gateway.check(actionName, params, sourceText = untrustedSource)
            val stepPrefix = if (step > 1) "第 $step 步 · " else ""
            addThink("第${step}步·网关", "${check.decision.value} · ${check.reason}")
            if (check.decision == Decision.DENY || check.decision == Decision.QUARANTINE) {
                // v0.25.4: check 阶段直接拦截 (专家门禁/参数校验/提示注入隔离) 同样要留审计,
                // 与 Python 镜像 agent.py 的 _audit 行为对齐; 否则最关键的拦截记录会丢失.
                audit.log(actionName, params, check.decision, check.reason, false, profile.tierEffective)
                addThink("第${step}步·终止", "网关拒绝，任务终止")
                addTrace("⛔ ${stepPrefix}${actionLabel(actionName)}「${paramSummary(actionName, params)}」· ${check.decision.value} · ${check.reason}")
                addBot(if (step > 1) "第 $step 步被拒绝，任务终止。\n原因：${check.reason}"
                    else "动作被拒绝，什么都没做。\n原因：${check.reason}")
                onDone()
                return
            }

            // 3. 执行 (confirmCb 会在需要确认时弹系统对话框; 关闭限制网关时直接放行)
            lastShotPath = null
            val (ok, detail) = gateway.execute(actionName, params, sourceText = untrustedSource)
            addThink("第${step}步·执行", "${if (ok) "成功" else "失败"} · ${detail.take(160)}")
            if (ok && actionName in untrustedReadActions) {
                untrustedSource = (untrustedSource + "\n" + detail.take(2000)).takeLast(8000)
            }
            addTrace(stepPrefix + traceLine(actionName, params, check.decision, detail))
            // 结果分层: 短结论在气泡里, 长内容点「展开全部」看 (不再一大段糊在聊天里)
            if (ok && actionName in setOf("web_search", "fetch_url", "ui_dump", "device_info", "read_file",
                    "list_dir", "write_file", "copy_file", "find_file", "read_notification",
                    "weather", "list_apps", "install_apk", "calc", "date_time", "battery", "copy_text", "open_app", "random")) {
                addResultCard(actionLabel(actionName), detail, detail, "⚙ ${stepPrefix}${actionLabel(actionName)}")
            }
            if (ok && actionName == "screenshot") {
                (lastShotPath ?: HclawAccessibilityService.instance?.lastScreenshotPath)?.let { addImage(it) }
            }
            if (!ok) {
                addThink("第${step}步·终止", "执行失败，任务终止：$detail")
                addBot(if (step > 1) "第 $step 步没有成功，任务终止。\n$detail" else "动作没有执行成功。\n$detail")
                onDone()
                return
            }

            // 4. 记录观察结果, 交给下一轮让模型判断 done 还是继续
            val histCap = when (actionName) {
                "list_apps" -> 700
                in setOf("web_search", "fetch_url", "ui_dump", "weather") -> 600
                else -> 160
            }
            history.add("$actionName ${params.toString().take(100)} -> 成功: ${detail.replace('\n', ' ').take(histCap)}")
            if (step == maxSteps) {
                addTrace("已达到单次任务的最大步数（$maxSteps 步），可再发一句指令继续")
                addBot("已执行 $maxSteps 步，达到单次任务上限；任务可能尚未全部完成，可再发一句指令继续。")
            }
        }
        addThink("任务结束", "共执行 $history.size 步动作")
        onDone()
    }

    /**
     * 纯对话回复: 只生成文字, 不经过网关 / 工具.
     * 与 runAgent 的 reply 分支同源 (buildChatPrompt + streamReply), 但去掉了全部决策与执行环节 ——
     * 「Agent 关了就不会动手」在代码路径上成立, 而不是靠提示词劝住模型.
     */
    private fun chatOnlyReply(text: String, deviceSummary: String) {
        val llm = try {
            buildLlm(llmConfig, inferPlan().plan, this)
        } catch (e: Exception) {
            addBot("模型配置不完整，什么都没做。\n${e.message}", "模型错误")
            onDone()
            return
        }
        // v0.16.1: 基座模型（distilGPT2 / GPT-2）不会聊天，直接给结论，不跑推理、也不假装有 tok/s。
        if (llmConfig.isOnnx && OnnxLlm.isBaseModelId(llmConfig.onnxModelId)) {
            addThink("对话模式", "跳过推理：当前 ONNX 档是基座模型（只会续写，没有指令跟随）")
            val tip = OnnxLlm.noticeFor(llmConfig.onnxModelId)
            addBot(tip, "对话")
            rememberTurn(text, tip)
            onDone()
            return
        }
        showTyping("对话模式（不会操作手机）…")
        var reply: String
        var streamed = false
        try {
            val prompt = buildChatPrompt(text, chatLog.toList(), deviceSummary)
            reply = when {
                llmConfig.isNative || llmConfig.isOnnx -> {
                    streamed = true
                    cleanupChatText(streamReply(llm, prompt, llmConfig.replyMaxTokens, "对话"))
                }
                else -> cleanupChatText(llm.chat(prompt))
            }.ifEmpty { "……（模型这次没说出内容）" }
        } catch (e: Exception) {
            reply = "对话失败：${e.message ?: e.javaClass.simpleName}"
        }
        hideTyping()
        if (!streamed) addBot(reply)
        rememberTurn(text, reply)
        addThink("对话模式", "生成 ${reply.length} 字 · 未执行任何设备操作")
        onDone()
    }

    /** v0.20.0 后端决策: 每次按当前偏好 + 芯片重新算 (仅 GPU / CPU), 结果进 prompt 轨迹与诊断卡.
     *  ONNX 后端走 resolveOnnx —— 同样如实标 CPU，NNAPI 仅作审计. */
    private fun inferPlan(): InferDecision =
        if (llmConfig.isOnnx) InferResolver.resolveOnnx(this, llmConfig.inferPref, llmConfig.gpuMode)
        else InferResolver.resolve(this, llmConfig.inferPref, llmConfig.gpuMode)

    /** 指令是否在问本机/设备信息 (型号/配置/内存等). */
    private fun looksLikeDeviceQuestion(t: String): Boolean {
        val s = t.trim()
        if (s.isEmpty()) return false
        val deviceWords = Regex("本机|这(台)?(手机|设备|机子)|手机(的)?(型号|配置|内存|存储|系统|芯片|电池)|设备信息|什么型号|什么配置|什么系统|安卓版本|系统版本")
        val questionWords = Regex("什么|多大|多少|几|吗|呢|[?？]|看看|查看|查一下")
        return deviceWords.containsMatchIn(s) && questionWords.containsMatchIn(s)
    }

    /** 在对话流里显示一张截图 (截屏动作的结果); 高度按屏高自适应, 多尺寸不溢出. */
    private fun addImage(path: String) = runOnUiThread {
        try {
            val bmp = android.graphics.BitmapFactory.decodeFile(path) ?: return@runOnUiThread
            val dm = resources.displayMetrics
            val h = (dm.heightPixels * 0.30f).toInt().coerceIn(dp(150), dp(340))
            val iv = android.widget.ImageView(this).apply {
                setImageBitmap(bmp)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(C_SURFACE)
                background = rounded(C_SURFACE, 14, C_BORDER)
                setPadding(dp(2), dp(2), dp(2), dp(2))
                clipToOutline = true
            }
            msgList.addView(iv, LinearLayout.LayoutParams(MATCH_PARENT, h).apply {
                leftMargin = dp(36); rightMargin = dp(12); topMargin = dp(2); bottomMargin = dp(6)
            })
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        } catch (_: Exception) { }
    }

    private fun onDone() = runOnUiThread {
        busy = false
        sendBtn.isEnabled = true
        sendBtn.alpha = 1f
        hideTypingInternal()
        scroll.fullScroll(ScrollView.FOCUS_DOWN)
    }

    /** 系统确认弹窗. 在主线程弹, 用信号量等待用户点击. */
    private fun askConfirm(action: Action, params: JSONObject): Boolean {
        val answer = booleanArrayOf(false)
        val done = java.util.concurrent.CountDownLatch(1)
        val danger = action.risk == Risk.DANGEROUS
        runOnUiThread {
            // 多步任务里前一步可能已经把界面切走 (打开设置/回到桌面): 先拉回前台, 确认弹窗才看得见
            try {
                startActivity(android.content.Intent(this@MainActivity, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            } catch (_: Exception) { }
            val msg = "我打算执行「${action.description}」。\n${describeParams(params)}\n\n确认后才会真的动手。（本次任务内相同操作只确认一次）"
            AlertDialog.Builder(this)
                .setTitle(if (danger) "高危操作，请仔细确认" else "需要你的同意")
                .setMessage(msg)
                .setNegativeButton("拒绝") { _, _ -> answer[0] = false; done.countDown() }
                .setPositiveButton("同意执行") { _, _ -> answer[0] = true; done.countDown() }
                .setCancelable(false)
                .show()
                .setOnDismissListener { done.countDown() }  // 系统回收/Activity 结束时也不能让后台线程永久挂起
        }
        done.await()  // 后台线程等待用户点击; 此处 execute 本就在子线程调用
        return answer[0]
    }

    /* ==================== 无障碍状态轮询 + 横幅刷新 ==================== */

    private val a11yHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val a11yPoll = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            renderBanners()
            if (!HclawAccessibilityService.isConnected) a11yHandler.postDelayed(this, 1500)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::bannerHost.isInitialized) {
            renderBanners()
            refreshModelBadge()
            a11yHandler.removeCallbacks(a11yPoll)
            if (!HclawAccessibilityService.isConnected) a11yHandler.postDelayed(a11yPoll, 800)
            statsHandler.removeCallbacks(statsRunnable)
            statsHandler.post(statsRunnable)
        }
        // v0.11.0: Shizuku 重启/升级后失效主动检测并提示重新激活
        checkShizukuAfterResume()
    }

    /** 之前授权过 Shizuku 但现在不可用 → 主动提示一次 (只在本次会话提示, 不打扰正常流程). */
    private fun checkShizukuAfterResume() {
        if (shizukuWarned || minimalMode) return
        val wasGranted = try { prefs().getBoolean(K_SHIZUKU_GRANTED, false) } catch (_: Throwable) { false }
        if (!wasGranted) return
        Thread {
            val alive = try { Privileged.refreshShizuku() } catch (_: Throwable) { false }
            if (alive) { shizukuWarned = false; return@Thread }
            runOnUiThread {
                if (shizukuWarned || isFinishing || isDestroyed) return@runOnUiThread
                shizukuWarned = true
                addBot("提示：Shizuku 已失效（手机重启或系统升级后需重新启动无线调试授权）。\n点顶栏「通道」→「Shizuku 配置向导」可查看步骤并重新检测；在此之前无障碍仍可正常使用，不受影响。", "通道提示")
                addTrace("Shizuku 已失效（重启/升级），已提示重新激活")
            }
        }.start()
    }

    override fun onPause() {
        statsHandler.removeCallbacks(statsRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && backRegistered) {
            try {
                (backInvokedCb as? android.window.OnBackInvokedCallback)?.let {
                    onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
                }
            } catch (_: Throwable) { }
            backRegistered = false
        }
        backLayers.clear()
        a11yHandler.removeCallbacks(a11yPoll)
        statsHandler.removeCallbacks(statsRunnable)
        super.onDestroy()
    }

    /* ==================== 悬浮状态指示 (v0.5.0) ==================== */

    /**
     * v0.16.0 重新规划后的悬浮状态指示（右下角）:
     *   ① ⚡ 速度 · 后端
     *   ② CPU / GPU / NPU 三路占用（NPU 仅作硬件负载参考，读不到显示「—」）
     *   ③ 仅 ONNX: NNAPI 下沉审计节点数（v0.20.0 实测动态 KV 生成 0 节点）
     *   ④ 可用内存（可选）
     */
    private fun updateStatsOverlay() = runOnUiThread {
        val v = statsView ?: return@runOnUiThread
        if (!statsEnabled || pureMode) { v.visibility = View.GONE; return@runOnUiThread }
        val snap = SystemStats.sample(this)
        val backendShort = when {
            llmConfig.isOnnx -> if (OnnxRuntimeProbe.hasNnapi()) "ONNX·NNAPI" else "ONNX·CPU"
            llmConfig.isNative -> "GGUF·" + nativeUnit()
            llmConfig.isHttp -> "HTTP"
            else -> "未选模型"
        }
        // 用普通 StringBuilder 拼装 + 记号区间，最后统一生成 SpannableString
        val marks = ArrayList<Pair<IntRange, Int>>()
        val plain = StringBuilder()
        fun seg(t: String, colorHex: String? = null) {
            val s = plain.length
            plain.append(t)
            if (colorHex != null) marks.add((s until plain.length) to HclawTheme.c(colorHex))
        }
        seg("⚡ " + if (snap.tokSpeed > 0) String.format(java.util.Locale.US, "%.1f tok/s", snap.tokSpeed) else "— tok/s")
        seg(" · $backendShort")
        if (SystemStats.liveEtaSec >= 0) seg(" · 约剩 ${SystemStats.liveEtaSec}s")
        if (statsCpu || statsGpu || statsNpu) {
            seg("\n")
            val parts = ArrayList<Pair<String, String?>>()
            if (statsCpu) {
                val txt = when {
                    snap.cpuPct >= 0 -> "CPU ${snap.cpuPct}%"
                    snap.cpuSelfPct >= 0 -> "CPU 本应用 ${snap.cpuSelfPct}%"
                    else -> "CPU —"
                }
                parts.add(txt to (if (snap.cpuPct < 0 && snap.cpuSelfPct >= 0) "#7C3AED" else null))
            }
            if (statsGpu) {
                val gname = if (snap.gpuName.isNotBlank() && snap.gpuName != "GPU") snap.gpuName else "GPU"
                parts.add((gname + " " + (if (snap.gpuPct >= 0) "${snap.gpuPct}%" else "—")) to null)
            }
            if (statsNpu) {
                val npuTxt = if (snap.npuPct >= 0) "NPU ${snap.npuPct}%" else "NPU —"
                parts.add(npuTxt to if (snap.npuPct >= 0) "#0F766E" else "#94A3B8")
            }
            parts.forEachIndexed { i, (t, c) ->
                if (i > 0) seg(" · ")
                seg(t, c)
            }
        }
        if (llmConfig.isOnnx) {
            val vv = OnnxPool.lastVerdict()
            seg("\n")
            seg(
                when {
                    vv == null -> "NNAPI 待审计 · 点此跑基准"
                    vv.nodeTotal <= 0 -> "NNAPI 无节点记录"
                    else -> "NNAPI ${vv.nodeNpu}/${vv.nodeTotal} 节点 · ${vv.ratio}%"
                },
                when {
                    vv == null || vv.nodeTotal <= 0 -> "#B45309"
                    vv.ok -> "#0E7490"
                    else -> "#991B1B"
                }
            )
        }
        if (statsMem) {
            seg("\n")
            seg(String.format(java.util.Locale.US, "可用 %.1fG / %.1fG", snap.memAvailMb / 1024.0, snap.memTotalMb / 1024.0))
        }
        val out = SpannableString(plain.toString())
        marks.forEach { (range, color) ->
            if (range.first >= 0 && range.last < out.length) {
                out.setSpan(ForegroundColorSpan(color), range.first, range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        v.text = out
        v.visibility = View.VISIBLE
    }

    /** 点悬浮指示弹出的开关: Token 速度总开关 + CPU / GPU / NPU / 内存 可选指示. */
    private fun showStatsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(4))
        }
        val snap = SystemStats.sample(this)
        val vv = OnnxPool.lastVerdict()
        box.addView(note("当前：模型 ${llmConfig.summary()} · 最近速度 " +
            (if (snap.tokSpeed > 0) String.format(java.util.Locale.US, "%.1f tok/s", snap.tokSpeed) else "—") +
            "（${snap.backend}）\nCPU " + (if (snap.cpuPct >= 0) "${snap.cpuPct}%" else "—") +
            "　本应用 " + (if (snap.cpuSelfPct >= 0) "${snap.cpuSelfPct}%（多核合计）" else "—") +
            " · ${snap.gpuName} " + (if (snap.gpuPct >= 0) "${snap.gpuPct}%" else "—") +
            (if (snap.gpuFreqMhz > 0) " @${snap.gpuFreqMhz}MHz" else "") +
            "\nCPU 来源：" + SystemStats.lastCpuSource +
            (if (SystemStats.lastCpuError.isNotBlank() && snap.cpuPct < 0) "（${SystemStats.lastCpuError}）" else "") +
            "\n${snap.npuName} " + (if (snap.npuPct >= 0) "${snap.npuPct}%" else "—（读不到）") +
            (if (snap.npuFreqMhz > 0) " @${snap.npuFreqMhz}MHz" else "") +
            "　来源：" + snap.npuSource +
            "\nNNAPI 下沉：" + (vv?.line() ?: "还没跑过审计") +
            "\n内存 可用 ${snap.memAvailMb}MB / 总 ${snap.memTotalMb}MB · 本进程 PSS ${snap.pssMb}MB"))
        fun toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit): CheckBox =
            CheckBox(this).apply {
                text = label
                textSize = 13.5f
                setTextColor(C_DARK)
                isChecked = checked
                setPadding(0, dp(2), 0, dp(2))
                setOnCheckedChangeListener { _, v -> onChange(v); updateStatsOverlay() }
            }
        val cbOn = toggle("显示悬浮状态指示（右下角）", statsEnabled) {
            statsEnabled = it; prefs().edit().putBoolean(K_STATS_ON, it).apply()
        }
        val cbCpu = toggle("显示 CPU 使用率", statsCpu) {
            statsCpu = it; prefs().edit().putBoolean(K_STATS_CPU, it).apply()
        }
        val cbGpu = toggle("显示 GPU 使用率（需设备 GPU 节点可读，读不到显示 —）", statsGpu) {
            statsGpu = it; prefs().edit().putBoolean(K_STATS_GPU, it).apply()
        }
        val cbNpu = toggle("显示 NPU 占用率（${NpuMonitor.socNpuName()}，尽力读取硬件节点）", statsNpu) {
            statsNpu = it; prefs().edit().putBoolean(K_STATS_NPU, it).apply()
        }
        val cbMem = toggle("显示可用内存", statsMem) {
            statsMem = it; prefs().edit().putBoolean(K_STATS_MEM, it).apply()
        }
        box.addView(cbOn)
        box.addView(cbCpu.cbEnable(statsEnabled))
        box.addView(cbGpu.cbEnable(statsEnabled))
        box.addView(cbNpu.cbEnable(statsEnabled))
        box.addView(cbMem.cbEnable(statsEnabled))
        box.addView(note("CPU：优先 /proc/stat 两次采样差值；Android 高版本普通应用可能读不到，会退到 /proc/loadavg 负载均值，root 可用时直接读 /proc/stat（弹窗上方会写当前来源）。\n" +
            "NPU：读 cDSP/NPU 的 busy 节点或 devfreq 频率档位；节点不公开时显示 —，这是硬件/ROM 限制，不是没采样。\n" +
            "「本应用 x%」：本进程 CPU（多核合计，100=一个核占满）。推理时它高 ⇒ 确实是 CPU 在算；它低而 tok/s 正常 ⇒ 算力在 GPU。\n" +
            "NPU 占用率仅作硬件负载参考：本版 NPU 执行已搁置，不能据此宣称模型跑在 NPU 上；ONNX 的 NNAPI 节点数是 ORT 分配审计（动态 KV 生成实测 0 节点）。\n" +
            "root 可用时会额外 dump debugfs 节点（每 4s 一次 su，不拖慢刷新）。"))
        AlertDialog.Builder(this)
            .setTitle("状态指示")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("完成", null)
            .show()
    }

    private fun CheckBox.cbEnable(on: Boolean) = apply { isEnabled = on; alpha = if (on) 1f else 0.45f }

    /* ==================== 模型设置 (模型可选) ==================== */

    /** v0.16.0 顶栏胶囊: 小圆角 + 彩底，和「氢Claw」同一行；模型名单独下一行. */
    private fun topChip(text: String, bgHex: String, fgHex: String, onTap: (() -> Unit)? = null): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(HclawTheme.c(fgHex))
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(2), dp(6), dp(2))
            maxLines = 1
            background = rounded(HclawTheme.c(bgHex), 7, HclawTheme.c(bgHex))
            if (onTap != null) {
                isClickable = true
                setOnClickListener { onTap() }
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(4) }
        }

    /** 本地 llama.cpp 当前真实算力（原生层回报的 backend 字符串）. */
    private fun nativeUnit(): String = when {
        Regex("vulkan|gpu|opencl", RegexOption.IGNORE_CASE).containsMatchIn(SystemStats.lastBackend) -> "GPU"
        else -> "CPU"
    }

    private fun refreshModelBadge() {
        if (!::modelBtn.isInitialized) return
        // 第二行 = 模型名称（点开模型设置）；纯净模式不暴露 GPU/OpenCL/tok 等参数
        modelBtn.text = if (pureMode) llmConfig.simpleSummary() + " ▾" else llmConfig.summary() + " ▾"
        modelBtn.setTextColor(C_MUTED)
        if (::topChipsHost.isInitialized) {
            topChipsHost.removeAllViews()
            val verdict = OnnxPool.lastVerdict()
            // ① 运行模型类型 + 实际算力（够短才塞得进同一个头行）
            val type = when (llmConfig.mode) {
                LlmConfig.MODE_HTTP -> Triple("HTTP", "#FEF3C7", "#92400E")
                LlmConfig.MODE_NATIVE -> Triple("GGUF·${nativeUnit()}", "#D1FAE5", "#065F46")
                LlmConfig.MODE_ONNX -> Triple("ONNX", "#EDE9FE", "#5B21B6")
                else -> Triple("未选模型", "#F1F5F9", "#475569")
            }
            topChipsHost.addView(topChip(type.first, type.second, type.third) { showModelDialog() })
            // ② 性能档位
            topChipsHost.addView(topChip("档位 ${profile.tierEffective.value}", "#E0E7FF", "#3730A3") { showModelDialog() })
            // ③ 可用内存
            val availMb = readMemAvailableMb().let { if (it > 0) it else profile.spec.availMemMb }
            val memTxt = if (availMb >= 1024) String.format(java.util.Locale.US, "余 %.1fG", availMb / 1024.0)
            else "余 ${availMb}M"
            topChipsHost.addView(topChip(memTxt, "#DCFCE7", "#166534") { showStatsDialog() })
            // ④ ONNX 的 NNAPI 节点下沉审计（仅诊断；v0.20.0 实际执行按 CPU）
            val nnapi = when {
                llmConfig.mode != LlmConfig.MODE_ONNX -> Triple("NNAPI 未启用", "#F1F5F9", "#64748B")
                !OnnxRuntimeProbe.hasNnapi() -> Triple("NNAPI 不可用", "#FEE2E2", "#991B1B")
                verdict == null -> Triple("NNAPI 待审计", "#FEF3C7", "#92400E")
                verdict.nodeTotal <= 0 -> Triple("NNAPI ?", "#FEF3C7", "#92400E")
                verdict.ok -> Triple("NNAPI ${verdict.ratio}%", "#CFFAFE", "#155E75")
                else -> Triple("NNAPI 0%", "#FEE2E2", "#991B1B")
            }
            topChipsHost.addView(topChip(nnapi.first, nnapi.second, nnapi.third) { showOnnxDialog() })
        }
    }

    /** 纯净模式隐藏全部技术状态胶囊（档位 / 内存 / NNAPI 等）。 */
    private fun refreshTopChips() {
        if (::topChipsHost.isInitialized) topChipsHost.visibility = if (pureMode) View.GONE else View.VISIBLE
    }

    private fun prefs() = getSharedPreferences("hclaw_prefs", MODE_PRIVATE)

    private fun applyConfig(cfg: LlmConfig) {
        // 手动改地址或切模式时撤销「本机 MoE」标识，避免标签与实际后端不符
        val normalized = if (cfg.moeRuntime && (cfg.mode != LlmConfig.MODE_HTTP ||
                cfg.baseUrl != "http://127.0.0.1:${MoeRuntime.DEFAULT_PORT}/v1")) {
            cfg.copy(moeRuntime = false)
        } else cfg
        llmConfig = normalized
        LlmConfig.save(prefs(), normalized)
        refreshModelBadge()
    }

    /* ---------- v0.15.0 模型仓库：磁贴卡片 ---------- */

    /** 迷你按钮（磁贴内部用，比 actionButton 窄一半、字号更小）。 */
    private fun miniBtn(label: String, bg: Int, onTap: () -> Unit) = Button(this).apply {
        text = label
        textSize = 11f
        setTextColor(C_WHITE)
        background = rounded(bg, 8)
        isAllCaps = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(6), dp(5), dp(6), dp(5))
        setOnClickListener { onTap() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) }
    }

    /** v0.16.0 磁贴里的规格小胶囊（参数量 / 精度用异色底高亮）。 */
    private fun specChip(text: String, bgHex: String, fgHex: String) = TextView(this).apply {
        this.text = text
        textSize = 9.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(HclawTheme.c(fgHex))
        background = rounded(HclawTheme.c(bgHex), 6, HclawTheme.c(bgHex))
        setPadding(dp(4), dp(1), dp(4), dp(1))
        maxLines = 1
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(3) }
    }

    /**
     * 一格磁贴：标题 / 规格胶囊（参数量·精度异色底，体积普通字）/ 发布日期 / 两行简介 / 状态 / 按钮。
     * 两列并排使用（调用方给 weight=1），单列也能用。
     */
    private fun repoTile(
        title: String,
        meta: String,
        date: String,
        desc: String,
        statusView: TextView? = null,
        accent: Int = C_PRIMARY,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(HclawTheme.c("#F8FAFC"), 10, C_BORDER)
        setPadding(dp(9), dp(8), dp(9), dp(8))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginEnd = dp(6) }
        addView(TextView(this@MainActivity).apply {
            text = title
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(accent)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        // 规格: 第 1 段=参数量(靛蓝底) 第 2 段=精度(琥珀底) 第 3 段=体积(普通小字)
        val parts = meta.split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
            parts.forEachIndexed { i, t ->
                when (i) {
                    0 -> addView(specChip(t, "#E0E7FF", "#3730A3"))
                    1 -> addView(specChip(t, "#FEF3C7", "#92400E"))
                    else -> addView(TextView(this@MainActivity).apply {
                        text = t
                        textSize = 9.5f
                        setTextColor(C_MUTED)
                        maxLines = 1
                    })
                }
            }
        })
        addView(TextView(this@MainActivity).apply {
            text = "📅 $date"
            textSize = 9.5f
            setTextColor(HclawTheme.c("#6D28D9"))
            setPadding(0, dp(2), 0, 0)
        })
        addView(TextView(this@MainActivity).apply {
            text = desc
            textSize = 10f
            setTextColor(C_MUTED)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        if (statusView != null) addView(statusView)
    }

    /** 删除已下载的 GGUF（正在用的先卸载，否则文件被占）。 */
    private fun deleteGguf(file: java.io.File) {
        if (busy) { addBot("正在执行任务，稍后再删。", "模型仓库"); return }
        val inUse = llmConfig.isNative && llmConfig.localModelPath == file.absolutePath
        val msg = "删除 ${file.name}（${LocalModelStore.humanSize(file.length())}）？\n" +
            (if (inUse) "它正在被使用，会先卸载模型再删。" else "只删这个 .gguf 文件，其它档位不受影响。")
        confirmDanger("删除模型", msg, "删除") {
            if (inUse) {
                NativeEngine.unload()
                applyConfig(llmConfig.copy(localModelPath = ""))
            }
            val gone = try { file.delete() } catch (_: Throwable) { false }
            addBot(if (gone) "已删除 ${file.name}，空间已释放。" else "删除失败：文件可能仍被占用，重启 App 后再试。", "模型仓库")
            refreshSettingsPage()
        }
    }

    /** 删除一档 ONNX（目录式，整目录删，动不到 GGUF）。 */
    private fun deleteOnnxModel(m: OnnxModel) {
        if (busy) { addBot("正在执行任务，稍后再删。", "模型仓库"); return }
        val inUse = llmConfig.isOnnx && llmConfig.onnxModelId == m.id
        confirmDanger("删除 ONNX 模型",
            "删除 ${m.name}（${m.totalLabel}）？\n" +
                (if (inUse) "它正在被使用，会先卸载 ONNX 会话再删。" else "只删 files/models-onnx/${m.id}/ 这个目录，GGUF 侧不受影响。"),
            "删除") {
            if (inUse) {
                OnnxPool.unload()
                applyConfig(llmConfig.copy(onnxModelId = ""))
            }
            val gone = OnnxModels.delete(this, m)
            addBot(if (gone) "已删除 ${m.id}，空间已释放。" else "删除失败（文件可能被占用）。", "模型仓库")
            refreshSettingsPage()
        }
    }

    private fun sectionTitle(t: String) = TextView(this).apply {
        text = t
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(C_DARK)
        setPadding(0, dp(14), 0, dp(2))
    }

    private fun note(t: String) = TextView(this).apply {
        text = t
        textSize = 11.5f
        setTextColor(C_MUTED)
        setPadding(0, dp(2), 0, dp(4))
    }

    private fun actionButton(label: String, bg: Int = C_PRIMARY, onTap: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12.5f
        setTextColor(C_WHITE)
        // v0.16.0 统一小圆角（原来 setBackgroundColor 是直角，设置页里和卡片不协调）
        background = rounded(bg, 9)
        isAllCaps = false
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener { onTap() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
    }

    /* ==================== 控制通道中心 (v0.10.0): 无障碍 / root / Shizuku / ADB 一站式 ==================== */

    private fun updateControlStatus() {
        val v = controlStatusView ?: return
        v.text = ControlCenter.describe(this, expertEnabled, expertKind) +
            "\n\n控制偏好：${ControlCenter.pref(this).label}"
    }

    /** v0.25.9: 回环状态行与顶部摘要同步刷新, 避免连接成功后面板下半部分仍显示「没发现端口」。 */
    private fun loopInfoText(): String = buildString {
        val port = AdbLoopback.savedPort(this@MainActivity)
        val pat = AdbLoopback.pairedAt(this@MainActivity)
        append("端口：127.0.0.1:").append(port)
        append("　配对：")
        append(if (pat > 0) java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(pat)) else "未配对")
        append("\n").append(AdbLoopback.summaryLine(this@MainActivity))
    }

    private fun refreshLoopInfo() {
        loopInfoView?.text = loopInfoText()
    }

    private fun controlBusy(label: String, work: () -> String) {
        controlStatusView?.text = "正在测试：$label …"
        Thread {
            val msg = try { work() } catch (e: Throwable) { "测试失败：${e.message ?: e.javaClass.simpleName}" }
            runOnUiThread {
                refreshLoopInfo()
                val v = controlStatusView
                if (v != null && !isFinishing && !isDestroyed) {
                    v.text = msg + "\n\n" + ControlCenter.describe(this, expertEnabled, expertKind)
                } else {
                    addTrace("$label：${msg.replace('\n', ' ').take(120)}")
                }
            }
        }.start()
    }

    /** 主界面「通道」按钮入口: 一个面板里查看状态、切换优先通道、测试并启用各通道. */
    private fun showControlCenter() {
        controlDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(6))
        }
        val status = TextView(this).apply {
            textSize = 11.5f
            setTextColor(C_DARK)
            setLineSpacing(dp(2).toFloat(), 1f)
            background = rounded(C_TRACE_BG, 10, C_BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        controlStatusView = status
        box.addView(status)

        box.addView(sectionTitle("优先控制通道（点选切换）").apply { setPadding(0, dp(10), 0, 0) })
        val curPref = ControlCenter.pref(this)
        ControlPref.entries.forEach { p ->
            box.addView(settingsRow(p.label, p.desc, active = p == curPref, trailing = if (p == curPref) "✓" else "›") {
                prefs().edit().putString(ControlCenter.K_PREF, p.key).apply()
                addTrace("控制通道偏好：${p.label}")
                controlDialog?.dismiss()
                showControlCenter()
            })
        }

        box.addView(sectionTitle("测试与启用").apply { setPadding(0, dp(8), 0, 0) })
        box.addView(actionButton("打开系统无障碍设置（开启/管理氢Claw无障碍）", HclawTheme.c("#334155")) {
            openAccessibilitySettings()
        })
        box.addView(actionButton("无障碍被系统限制/自动关闭？查看本机保活步骤（${PermissionGuide.romName()}）", HclawTheme.c("#047857")) {
            showA11yGuide()
        })
        box.addView(actionButton("Shizuku 配置向导（分步引导 + 重新检测）", HclawTheme.c("#334155")) {
            showShizukuWizard()
        })
        box.addView(actionButton("测试无障碍：读当前界面", HclawTheme.c("#334155")) {
            controlBusy("无障碍读屏") {
                val svc = if (HclawAccessibilityService.isConnected) HclawAccessibilityService.instance else null
                if (svc == null) "【无障碍】未连接 ✗\n请到系统设置→无障碍→已下载的应用→氢Claw 开启服务（部分 ROM 会限制/自动解绑）。"
                else {
                    val (ok, msg) = svc.dumpUi()
                    "【无障碍】${if (ok) "已连接且可读屏 ✓" else "已连接但读屏失败 ✗"}\n${msg.take(260)}"
                }
            }
        })
        box.addView(actionButton(if (expertEnabled) "专家模式已开（${expertKind.label}）→ 点此关闭" else "专家模式关闭 → 点此检测并开启（root / Shizuku）", C_PRIMARY) {
            if (expertEnabled) {
                setExpertMode(false, PrivKind.NONE)
                addTrace("专家模式已关闭（控制通道面板）")
                updateControlStatus()
            } else {
                controlBusy("root / Shizuku 检测") {
                    val root = Privileged.detectRoot()
                    val alive = Privileged.refreshShizuku()
                    val granted = Privileged.shizukuGranted
                    when {
                        root -> { runOnUiThread { setExpertMode(true, PrivKind.ROOT) }; "【专家模式】已开启：root（su 可用）✓" }
                        alive && granted -> { runOnUiThread { setExpertMode(true, PrivKind.SHIZUKU) }; "【专家模式】已开启：Shizuku ✓" }
                        alive -> {
                            runOnUiThread { try { rikka.shizuku.Shizuku.requestPermission(REQ_SHIZUKU) } catch (_: Throwable) { } }
                            "【Shizuku】已运行但未授权：已弹出授权请求，请点「允许」后再点一次此按钮。"
                        }
                        else -> "【专家模式】未检测到可用提权通道：需要已 root 且授予 su，或安装并用无线调试启动 Shizuku。"
                    }
                }
            }
        })
        box.addView(actionButton("Shizuku：请求授权 / 重新检测", HclawTheme.c("#334155")) {
            controlBusy("Shizuku") {
                val alive = Privileged.refreshShizuku()
                val granted = Privileged.shizukuGranted
                when {
                    !alive -> "【Shizuku】未运行 ✗：请先安装并启动 Shizuku（无线调试方式），重启手机后需重新启动。"
                    granted -> { runOnUiThread { setExpertMode(true, PrivKind.SHIZUKU) }; "【Shizuku】已运行且已授权 ✓，专家模式已开启（Shizuku）。" }
                    else -> {
                        runOnUiThread { try { rikka.shizuku.Shizuku.requestPermission(REQ_SHIZUKU) } catch (_: Throwable) { } }
                        "【Shizuku】已运行但未授权：已弹出授权请求，请点「允许」。"
                    }
                }
            }
        })
        box.addView(actionButton("ADB 通道自检（需专家模式 root/Shizuku）", HclawTheme.c("#334155")) {
            controlBusy("ADB 通道") {
                val k = if (expertEnabled) expertKind else PrivKind.NONE
                val (ok, msg) = AdbSkills.selfTest(k)
                "【ADB 通道】${if (ok) "正常 ✓" else "不可用 ✗"}\n$msg\n提示：可用「用 adb 点击 500 800 / 点击设置」「adb 读取界面」「用 adb 输入 hello」等指令。"
            }
        })
        box.addView(sectionTitle("自包含闭环 · proot Linux + adb 回环（v0.13.0）").apply { setPadding(0, dp(8), 0, 0) })
        val pst = ProotInstaller.state(this)
        box.addView(actionButton(
            if (pst.installed) "重装 Alpine rootfs（已装 ${pst.abi ?: "?"} · 内置镜像离线可用）"
            else "安装 Alpine rootfs（内置镜像 · 离线可用）",
            if (pst.installed) HclawTheme.c("#334155") else C_PRIMARY
        ) {
            controlBusy("安装 rootfs") {
                val (ok, msg) = ProotInstaller.install(this) { p -> runOnUiThread { controlStatusView?.text = p } }
                "【rootfs 安装】${if (ok) "完成 ✓" else "失败 ✗"}\n$msg\n\n" +
                    ProotSandbox.selfCheck(this).let { (sok, smsg) -> "【随后自检】${if (sok) "通过 ✓" else "未通过 ✗"}\n$smsg" }
            }
        })
        box.addView(actionButton("proot 自检（嵌入式 Linux 到底能不能跑）", HclawTheme.c("#334155")) {
            controlBusy("proot 自检") {
                val (ok, msg) = ProotSandbox.selfCheck(this)
                "【proot】${if (ok) "通过 ✓" else "未通过 ✗"}\n$msg"
            }
        })
        box.addView(actionButton(
            if (pst.installed) "安装 / 修复 rootfs 内 adb 客户端（需联网 · 约 34MB）"
            else "装 rootfs 内 adb 客户端（需先装 rootfs）",
            HclawTheme.c("#334155")
        ) {
            controlBusy("安装 adb 客户端") {
                val (ok, msg) = ProotSandbox.installAdbClient(this)
                "【adb 客户端】${if (ok) "就绪 ✓" else "失败 ✗"}\n$msg"
            }
        })
        // ---- v0.15.0 回环 / 无线调试（配对端口 ≠ 连接端口，已配对不再要码）----
        val loopInfo = TextView(this).apply {
            text = loopInfoText()
            textSize = 11.5f
            setTextColor(C_MUTED)
            setPadding(dp(2), dp(2), dp(2), dp(6))
        }
        loopInfoView = loopInfo
        box.addView(loopInfo)
        box.addView(actionButton("① 自动发现端口（mDNS + 端口探活）", HclawTheme.c("#334155")) {
            controlBusy("自动发现端口") {
                // 真机正规通道：系统 mDNS（_adb-tls-connect / _adb-tls-pairing）。
                // /proc/net/tcp 在 Android 10+ 对普通应用被 SELinux 拒绝，只能当兜底。
                val mdns = AdbMdns.discoverAnySync(this, 5000)
                if (mdns != null) {
                    AdbLoopback.savePort(this, mdns.port)
                    val st = AdbLoopback.status(this, mdns.port)
                    "【端口发现】mDNS 找到 127.0.0.1:${mdns.port} ✓（${mdns.type}）\n${st.note}"
                } else {
                    val (found, ok) = AdbLoopback.probe(this)
                    val st = AdbLoopback.status(this, found ?: AdbLoopback.savedPort(this))
                    buildString {
                        append("【端口发现】")
                        if (found != null) append("探活找到 127.0.0.1:$found ✓（mDNS 无广播，走端口探活）")
                        else append("没找到 ✗（mDNS 无广播，探活也没通）")
                        append("\n").append(st.note)
                        if (!ok) append("\n下一步：").append(st.hint())
                        append("\n兜底：在③里手填「无线调试」主页的端口，照样能连。")
                    }
                }
            }
        })
        box.addView(actionButton("② 回环连接（已配对过就不需要配对码）", C_PRIMARY) {
            controlBusy("adb 回环连接") {
                val (ok, msg) = AdbLoopback.connect(this)
                "【回环连接】${if (ok) "成功 ✓" else "失败 ✗"}\n$msg\n下一步：${AdbLoopback.status(this).hint()}"
            }
        })
        box.addView(actionButton("③ 配对并连接（首次 / 认证失效时输一次 6 位码）", HclawTheme.c("#B45309")) {
            showAdbPairDialog()
        })
        box.addView(actionButton("断开回环（adbd 不动）", HclawTheme.c("#64748B")) {
            controlBusy("断开回环") {
                val (ok, msg) = AdbLoopback.disconnect(this)
                "【断开】${if (ok) "已完成" else "失败"}\n$msg"
            }
        })
        box.addView(actionButton("接入说明：proot / rootfs / adb 客户端怎么放", HclawTheme.c("#0F766E")) { showProotLoopHelp() })
        box.addView(actionButton("一键自检全部通道（无障碍 / root / Shizuku / ADB / proot）", HclawTheme.c("#0F766E")) {
            controlBusy("全通道自检") {
                val (ok, msg) = ControlCenter.selfTest(this, expertEnabled, expertKind)
                msg
            }
        })
        box.addView(note("使用建议（v0.11.0）：\n" +
            "• 普通用户：只用「无障碍 + 只读诊断」即可（可在设置→隐私与权限开启最小权限模式）；无障碍被杀时先按本机 ROM 保活步骤修复，而不是直接上 ADB；\n" +
            "• ADB 通道是极客配置（需专家模式 root / Shizuku），不是普通回退链；无障碍受限且已 root/Shizuku 时，动作失败才会自动尝试 ADB；\n" +
            "• 直接说「用 adb 读取界面 / adb 点击 设置 / adb 输入 hello」可强制走 ADB；\n" +
            "• 无障碍与 ADB 通道都需遵守确认/审计，ADB 输入仅支持 ASCII。"))

        controlDialog = AlertDialog.Builder(this)
            .setTitle("控制通道中心")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("完成", null)
            .setOnDismissListener { controlDialog = null; controlStatusView = null; loopInfoView = null }
            .show()
        updateControlStatus()
        // 后台探测 root / Shizuku 状态 (不阻塞界面)
        Thread {
            try { Privileged.detectRoot(); Privileged.refreshShizuku() } catch (_: Throwable) { }
            runOnUiThread { if (!isFinishing) updateControlStatus() }
        }.start()
    }

    /* ==================== 权限引导 / 最小权限 ==================== */

    private fun showGuideDialog(title: String, body: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun showA11yGuide() = showGuideDialog("无障碍保活 · ${PermissionGuide.romName()}", PermissionGuide.keepAliveSteps())

    /**
     * v0.15.0 配对 + 连接（真机反馈修）：配对端口与连接端口**必须分开填**。
     * 旧版把配对端口记成连接端口，于是"配完还是连不上、又逼你配对"。
     * 已配对过且不填配对码时，只做连接，不再要码。
     */
    private fun showAdbPairDialog() {
        val pat = AdbLoopback.pairedAt(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        box.addView(note("手机：设置 → 开发者选项 → 无线调试。\n" +
            "· 「使用配对码配对设备」弹窗里的 IP:端口 与 6 位码 → 填「配对端口 / 配对码」；\n" +
            "· 无线调试**主页**上的「IP 地址和端口」（如 192.168.1.7:41234）→ 填「连接端口」；\n" +
            "· 两个端口不一样，这是上一版连不上的原因。连接端口留空会自动发现。\n" +
            if (pat > 0) "· 本机已配对（${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(pat))}）：不填配对码就只做连接。" else ""))
        val pairPortEdit = EditText(this).apply {
            hint = "配对端口（配对弹窗里那个，如 37015；已配对可留空）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(AdbLoopback.savedPairPort(this@MainActivity).takeIf { it > 0 }?.toString() ?: "")
        }
        val codeEdit = EditText(this).apply {
            hint = "6 位配对码（已配对过可留空）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("")
        }
        val connPortEdit = EditText(this).apply {
            hint = "连接端口（无线调试主页那个，如 41234；留空自动发现）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(AdbLoopback.savedPort(this@MainActivity).toString())
        }
        box.addView(pairPortEdit)
        box.addView(codeEdit)
        box.addView(connPortEdit)
        AlertDialog.Builder(this)
            .setTitle("adb 无线调试 · 配对并连接")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("开始") { _, _ ->
                val pairPort = pairPortEdit.text.toString().trim().toIntOrNull() ?: 0
                val code = codeEdit.text.toString().trim()
                val connPort = connPortEdit.text.toString().trim().toIntOrNull() ?: 0
                if (code.isNotBlank() && pairPort <= 0) {
                    addBot("要配对的话，请填「无线调试 → 使用配对码配对设备」弹窗里的端口。", "ADB")
                    return@setPositiveButton
                }
                controlBusy("adb 配对并连接") {
                    val (ok, msg) = AdbLoopback.pairAndConnect(this, pairPort, code, connPort)
                    "【配对并连接】${if (ok) "成功 ✓" else "失败 ✗"}\n$msg\n\n下一步：${AdbLoopback.status(this).hint()}"
                }
            }
            .setNeutralButton("清除配对记录") { _, _ ->
                AdbLoopback.clearPairing(this)
                addBot("已清除配对记录：下次连接会重新要求配对码（ADB 密钥仍在 rootfs 的 /root/.android）。", "ADB")
            }
            .setNegativeButton("取消", null)
            .show()
        // 弹窗打开后顺手用 mDNS 把「连接端口」自动填好（Android 11+ 无线调试会广播 _adb-tls-connect）
        Thread {
            val found = AdbMdns.discoverAnySync(this, 3500)
            if (found != null) runOnUiThread {
                val cur = connPortEdit.text.toString().trim()
                if (cur.isEmpty() || cur == AdbLoopback.DEFAULT_PORT.toString()) {
                    connPortEdit.setText(found.port.toString())
                    box.addView(note("已用 mDNS 自动填入端口 ${found.port}（${found.type}）—— 这就是「无线调试」主页那个端口，可直接点开始。"))
                }
            }
        }.start()
    }

    /** v0.12.0 proot / rootfs / adb 的接入说明: 只讲怎么做与怎么验, 不讲"已经支持". */
    private fun showProotLoopHelp() {
        val st = ProotSandbox.status(this)
        val rootfsPath = ProotSandbox.rootfs(this).absolutePath
        val body = buildString {
            appendLine("【目标】不依赖 PC：rootfs 里的真 adb 客户端连 127.0.0.1 上本机 adbd，形成闭环。")
            appendLine()
            appendLine("【当前状态】")
            appendLine("· proot 二进制：${st.bin?.absolutePath ?: "未找到"}（来源 ${st.binSource}）")
            appendLine("· rootfs：$rootfsPath（${if (st.rootfsReady) "就绪" else "未就绪"}）")
            appendLine("· rootfs 内 adb：${if (st.adbInside) "有" else "无"}")
            appendLine("· 判断：${st.note}")
            appendLine()
            appendLine("【怎么放】")
            appendLine("1) proot：编译好的静态 proot 应打包成 libproot.so 放 jniLibs（nativeLibraryDir 才允许执行）；")
            appendLine("   Android 10+ 禁止执行应用私有目录里的文件（W^X），push 到 files/ 里是跑不起来的。")
            appendLine("2) rootfs：Alpine minirootfs 解包到 $rootfsPath，需含 bin/sh；")
            appendLine("3) adb 客户端：在 rootfs 内装 android-tools（如 apk add android-tools），或用静态 adb 二进制。")
            appendLine()
            appendLine("【怎么让 adbd 监听 TCP】")
            appendLine("· Android 11+：开发者选项 → 无线调试（推荐，无需 root；首次需配对码）；")
            appendLine("· 已 root：setprop service.adb.tcp.port 5555 后重启 adbd —— 注意这会断开用 adb 启动的 Shizuku，需重新激活。")
            appendLine()
            appendLine("【安全边界】只放行 connect / pair / devices / disconnect / kill-server / start-server，")
            appendLine("不做 adb shell，因此不会拿到任意 shell（项目红线不变）。")
            appendLine()
            appendLine("【验证状态】代码路径已打通，但未在真机上跑通（当前无设备在线）。真机验收标准见根目录 README.md。")
        }
        AlertDialog.Builder(this)
            .setTitle("proot + adb 回环接入说明")
            .setMessage(body)
            .setPositiveButton("复制") { _, _ -> copyToClipboard(body) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showShizukuWizard() {
        AlertDialog.Builder(this)
            .setTitle("Shizuku 配置向导")
            .setMessage(PermissionGuide.shizukuSteps())
            .setPositiveButton("重新检测 Shizuku") { _, _ -> detectAndEnableShizuku() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun detectAndEnableShizuku() {
        controlBusy("Shizuku 重新检测") {
            val alive = Privileged.refreshShizuku()
            val granted = Privileged.shizukuGranted
            when {
                !alive -> "【Shizuku】未运行 ✗：请按向导在 Shizuku App 里启动无线调试服务后再试。"
                granted -> {
                    runOnUiThread { setExpertMode(true, PrivKind.SHIZUKU) }
                    "【Shizuku】已运行且已授权 ✓，专家模式已开启（Shizuku）。"
                }
                else -> {
                    runOnUiThread { try { rikka.shizuku.Shizuku.requestPermission(REQ_SHIZUKU) } catch (_: Throwable) { } }
                    "【Shizuku】已运行但未授权：已弹出授权请求，请点「允许」。"
                }
            }
        }
    }

    /** 最小权限模式: 仅无障碍 + 只读诊断 (安全推荐配置). 开启时强制关专家模式与 ADB 优先. */
    private fun toggleMinimalMode() {
        minimalMode = !minimalMode
        prefs().edit().putBoolean(K_MINIMAL, minimalMode).apply()
        if (minimalMode) {
            if (expertEnabled) setExpertMode(false, PrivKind.NONE)
            prefs().edit().putString(ControlCenter.K_PREF, ControlPref.A11Y.key).apply()
            addTrace("已开启最小权限模式：无障碍 + 只读诊断（专家模式/ADB 通道已关闭）")
        } else {
            addTrace("已关闭最小权限模式：可在「通道」里手动开启专家模式")
        }
        refreshSettingsPage()
    }

    /* ==================== 设置页 · 全屏卡片式 (v0.5.0) ==================== */

    private fun showSettingsDialog(resetScroll: Boolean = false) {
        if (resetScroll) settingsScrollY = 0
        val host = rootContainer ?: return
        closeSettingsPage()
        // v0.17.0: 先入栈再建页面 —— 概览卡里的"返回栈 N 层"才是真实值
        pushBackLayer("settings") { closeSettingsPage() }
        val overlay = buildSettingsPage()
        settingsOverlay = overlay
        host.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun closeSettingsPage() {
        settingsOverlay?.let {
            (it.parent as? android.view.ViewGroup)?.removeView(it)
        }
        settingsOverlay = null
        popBackLayer("settings")
    }

    private fun refreshSettingsPage() {
        val o = settingsOverlay ?: return
        // 重建前记住滚动位置：切 GGUF/ONNX 分类、装/删模型后不应该把用户弹回页首
        (o.findViewWithTag<android.view.View>("settings_scroll") as? ScrollView)?.let {
            settingsScrollY = it.scrollY
        }
        showSettingsDialog()
    }

    /** 卡片容器 */
    private fun settingsCard(title: String, subtitle: String? = null): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(C_SURFACE, 10, C_BORDER)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            setTextColor(C_DARK)
            typeface = Typeface.DEFAULT_BOLD
        })
        if (!subtitle.isNullOrBlank()) card.addView(note(subtitle).apply { setPadding(0, dp(3), 0, dp(2)) })
        return card
    }

    /** 卡片里的可点行 (标题 + 说明 + 尾部标记); active 用主色淡底高亮. */
    private fun settingsRow(
        title: String, desc: String? = null, active: Boolean = false,
        trailing: String? = null, titleColor: Int = C_DARK, onClick: (() -> Unit)? = null,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // v0.16.0 统一小圆角（卡片 10dp / 行 9dp / 按钮 9dp / 胶囊 7dp）
            background = rounded(if (active) C_PRIMARY_SOFT else HclawTheme.c("#F8FAFC"), 9,
                if (active) HclawTheme.c("#C7D2FE") else C_BORDER)
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 13.5f
            setTextColor(if (active) C_PRIMARY else titleColor)
            typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        })
        if (!desc.isNullOrBlank()) texts.addView(TextView(this).apply {
            text = desc
            textSize = 11.5f
            setTextColor(C_MUTED)
            setLineSpacing(dp(1).toFloat(), 1f)
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(texts)
        if (!trailing.isNullOrEmpty()) row.addView(TextView(this).apply {
            text = trailing
            textSize = 12.5f
            setTextColor(if (active) C_PRIMARY else C_MUTED)
            setPadding(dp(8), 0, 0, 0)
        })
        if (onClick != null) {
            row.isClickable = true
            row.setOnClickListener { onClick() }
        }
        return row
    }

    /**
     * v0.16.0 当前窗口安全区 [left, top, right, bottom]：systemBars 与 displayCutout 取较大值。
     * 设置页是后加到 rootContainer 的覆盖层，不能只靠 root 的 padding（实测在部分 ROM 上
     * insets 回调不触发 → 标题被状态栏/挖孔压住且点不到），所以这里主动算一次再套上。
     */
    private fun safeAreaInset(): IntArray {
        val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val sbH = if (sbId > 0) resources.getDimensionPixelSize(sbId) else dp(24)
        var l = 0; var t = sbH; var r = 0; var b = 0
        try {
            val ins = rootContainer?.rootWindowInsets
            if (ins != null) {
                val bars = ins.getInsets(android.view.WindowInsets.Type.systemBars())
                l = bars.left; t = maxOf(t, bars.top); r = bars.right; b = bars.bottom
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    ins.displayCutout?.let { c ->
                        l = maxOf(l, c.safeInsetLeft); t = maxOf(t, c.safeInsetTop)
                        r = maxOf(r, c.safeInsetRight); b = maxOf(b, c.safeInsetBottom)
                    }
                }
            }
        } catch (_: Throwable) { }
        return intArrayOf(l, t, r, b)
    }

    /** v0.20.0 界面与显示卡：黑暗模式 / 一键纯净模式 / 嵌入式 Linux 控制台 / 应用内上下分屏。 */
    private fun buildDisplayCard(): LinearLayout {
        val card = settingsCard("界面与显示", "外观、纯净模式、嵌入式 Linux 控制台与上下分屏")
        val themeLabel = when (themeMode) {
            "dark" -> "深色" ; "light" -> "浅色" ; else -> "跟随系统"
        }
        card.addView(settingsRow("外观主题：$themeLabel", "浅色 / 深色 / 跟随系统",
            active = true, trailing = "切换 ›") { showThemeDialog() })
        card.addView(settingsRow(
            if (pureMode) "一键纯净模式：已开启 ✓（点此关闭）" else "一键纯净模式：关闭（点此开启）",
            "隐藏技术胶囊与参数，只留常用开关；简易教程与常见问题仍在设置页最下方",
            active = pureMode, trailing = if (pureMode) "已开启" else "开启 ›"
        ) { setPureMode(!pureMode) })
        val pst = ProotSandbox.status(this)
        card.addView(settingsRow(
            "嵌入式 Linux 控制台",
            if (pst.rootfsReady) "Alpine rootfs 就绪 · 可在沙盒内运行 Linux 命令（不碰宿主系统）"
            else "尚未安装 rootfs · 点开查看安装说明",
            trailing = "打开 ›"
        ) { closeSettingsPage(); showConsoleOverlay() })
        card.addView(settingsRow(
            if (splitMode) "应用内上下分屏：已开启 ✓（点此关闭）" else "应用内上下分屏：关闭（点此开启）",
            "上半屏 Linux 控制台、下半屏 hClaw 对话；可在分屏中「⇅ 交换」",
            active = splitMode, trailing = if (splitMode) "已开启" else "开启 ›"
        ) { setSplitMode(!splitMode) })
        return card
    }

    private fun showThemeDialog() {
        val opts = linkedMapOf("light" to "浅色", "dark" to "深色", "system" to "跟随系统")
        val items = opts.values.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("外观主题")
            .setSingleChoiceItems(items, opts.keys.toList().indexOf(themeMode).coerceAtLeast(0)) { d, which ->
                d.dismiss()
                setThemeMode(opts.keys.toList()[which])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun buildSettingsPage(): View {
        val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val sbH = if (sbId > 0) resources.getDimensionPixelSize(sbId) else dp(24)
        val sa = safeAreaInset()
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_BG)
            isClickable = true   // 拦住下层的点击
            // 先按当前窗口安全区直接设一次 padding（不依赖 insets 回调一定触发）
            setPadding(sa[0], maxOf(sbH, sa[1]), sa[2], sa[3])
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                // v0.16.0 异形屏：刘海/挖孔安全区与状态栏取较大值，左右也不压边
                var cutL = 0; var cutT = 0; var cutR = 0; var cutB = 0
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    try {
                        insets.displayCutout?.let { c ->
                            cutL = c.safeInsetLeft; cutT = c.safeInsetTop
                            cutR = c.safeInsetRight; cutB = c.safeInsetBottom
                        }
                    } catch (_: Throwable) { }
                }
                v.setPadding(maxOf(cutL, bars.left), maxOf(sbH, cutT, bars.top),
                    maxOf(cutR, bars.right), maxOf(bars.bottom, cutB))
                insets
            }
        }
        page.post { page.requestApplyInsets() }
        // ---- 顶栏 ----
        page.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(C_SURFACE)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(14), dp(8))
            addView(TextView(this@MainActivity).apply {
                text = "←"
                textSize = 20f
                setTextColor(C_DARK)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                isClickable = true
                setOnClickListener { closeSettingsPage() }
            })
            addView(TextView(this@MainActivity).apply {
                text = "设置"
                textSize = 19f
                setTextColor(C_DARK)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(this@MainActivity).apply {
                text = "v${AppMeta.VERSION}"
                textSize = 11.5f
                setTextColor(C_PRIMARY)
                background = rounded(C_PRIMARY_SOFT, 12)
                gravity = Gravity.CENTER
                maxLines = 1
                includeFontPadding = false
                setPadding(dp(9), dp(5), dp(9), dp(5))
            })
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        page.addView(View(this).apply { setBackgroundColor(C_BORDER) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))

        val scroll = ScrollView(this).apply {
            // v0.16.0: 设置页内容长（模型仓库 + 工程模式），常显细滚动条，否则用户以为到底了
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            scrollBarSize = dp(3)
            tag = "settings_scroll"
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(24))
        }
        scroll.addView(content)
        page.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        // 重建后回到原滚动位置：等两帧让子视图测量完，否则 scrollTo 会被夹到 0
        if (settingsScrollY > 0) {
            val target = settingsScrollY
            scroll.post { scroll.post { scroll.scrollTo(0, target) } }
        }

        val availMb = readMemAvailableMb().let { if (it > 0) it else profile.spec.availMemMb }
        val gpuMode = GpuMode.fromPref(llmConfig.gpuMode)
        val plan = GpuPlan.resolve(gpuMode)

        // v0.20.0 一键纯净模式：设置页也同步收敛，只留普通人用得上的开关
        if (pureMode) {
            content.addView(buildDisplayCard())
            val simple = settingsCard("常用")
            simple.addView(settingsRow(
                if (agentEnabled) "自动帮我操作手机：已开启" else "自动帮我操作手机：已关闭（只聊天）",
                "开启才会帮你点按钮、打开应用；动手前会先征求同意",
                active = agentEnabled, trailing = if (agentEnabled) "关闭 ›" else "开启 ›"
            ) { setAgentEnabled(!agentEnabled); refreshSettingsPage() })
            simple.addView(settingsRow("切换模型", llmConfig.simpleSummary(), trailing = "选择 ›") {
                closeSettingsPage(); showModelDialog()
            })
            content.addView(simple)
            val about = settingsCard("关于")
            about.addView(note("${AppMeta.NAME} v${AppMeta.VERSION} · 端侧模型 + 手机操作助手\n" +
                "想看详细参数、模型仓库与诊断信息，关掉「一键纯净模式」即可。"))
            about.addView(actionButton("简易教程（重看首次启动引导）", HclawTheme.c("#334155")) { showTutorialDialog() })
            content.addView(about)
            content.addView(buildFaqCard())
            return page
        }

        content.addView(buildDisplayCard())

        // ================= ① 概览 =================
        val overview = settingsCard(AppMeta.NAME,
            "端侧大模型 + 手机操作 Agent · 档位 ${profile.tierEffective.value} · 实时可用 ${availMb}MB")
        overview.addView(note("模型：${llmConfig.summary()}"))
        overview.addView(note("推理方案：${plan.label}（${GpuPlan.chipFamilyLabel()}）"))
        overview.addView(note("隐私模式：${if (minimalMode) "最小权限模式 ✓（仅无障碍 + 只读诊断）" else "标准"} · 决策方式：模型自主选工具（无内置关键词规则）"))
        overview.addView(note("控制通道：${ControlCenter.pref(this).label} · 无障碍 ${if (HclawAccessibilityService.isConnected) "已连接 ✓" else "未连接 ✗"} · 专家模式 ${if (expertEnabled) expertKind.label else "关闭"}"))
        val devices = NativeEngine.deviceList()
        val devText = if (devices.isEmpty()) "仅 CPU（或原生库未加载）"
            else devices.joinToString(" / ") { line ->
                val p = line.split("|")
                if (p.size >= 3) {
                    val kind = p[0].trim(); val name = p[1].trim(); val desc = p[2].trim()
                    when {
                        name.equals(kind, ignoreCase = true) && desc.isNotEmpty() -> "$kind · $desc"
                        desc.isEmpty() || desc.equals(name, ignoreCase = true) -> "$kind $name"
                        else -> "$kind $name · $desc"
                    }
                } else line
            }
        overview.addView(note("推理后端设备：$devText"))
        if (devices.none { it.startsWith("GPU") }) {
            overview.addView(note("提示：未检测到 Vulkan GPU 设备（模拟器多为 SwiftShader 软件 Vulkan）；真机高通/联发科请选 GPU 方案，失败会自动回退 CPU"))
        }
        NativeEngine.lastFallbackNote?.let { overview.addView(note("⚠ $it").apply { setTextColor(C_DANGER) }) }
        overview.addView(note("专家模式：${if (expertEnabled) expertKind.label else "关闭"} · 工程模式：${if (devMode) "开启" else "关闭"} · 联网权限：${if (internetEnabled) "开" else "关"}"))
        // v0.17.0 手势导航：把"到底是不是手势导航 / 返回会不会退出 App"讲清楚
        overview.addView(note("导航方式：${navigationModeLabel()} · 返回栈 ${backLayers.size} 层"))
        overview.addView(note("自测：现在用系统返回手势（左/右边缘内滑）应该只收起本页，不会退出应用；回到对话页再滑一次才会退出。"))
        overview.addView(actionButton("打开控制通道中心（无障碍 / root / Shizuku / ADB）", HclawTheme.c("#334155")) {
            closeSettingsPage()
            showControlCenter()
        })
        content.addView(overview)

        // ================= ② 模型与推理 =================
        val modelCard = settingsCard("模型与推理", "模型可插拔：本地 GGUF / ONNX / HTTP 外部模型；GPU 推理方案在此切换。无内置关键词规则，意图全由模型判断")
        modelCard.addView(note("v0.25.0：已完全移除软件内置规则（关键词映射、技能前置路由、意图校正、内容库）。模型直接面对全量工具表，安全网关（风险分级/白名单/逐次确认/审计）保持不变。未选模型时请先在下方模型仓库下载/启用 GGUF，或配置 HTTP 模型服务。"))
        modelCard.addView(settingsRow(
            "本地 GGUF · 端侧原生推理",
            "在手机 GPU / CPU 上离线运行；管理模型文件、导入 GGUF、选模型",
            active = llmConfig.mode == LlmConfig.MODE_NATIVE, trailing = "管理 ›"
        ) { showModelDialog() })
        modelCard.addView(settingsRow(
            "ONNX · 实验后端（CPU / NNAPI 审计）",
            "onnxruntime 实际按 CPU 执行，NNAPI 仅作审计与对照；${OnnxCatalog.models.size} 档 ONNX 模型（与 GGUF 分开）",
            active = llmConfig.mode == LlmConfig.MODE_ONNX, trailing = "管理 ›"
        ) { showOnnxDialog() })
        modelCard.addView(settingsRow(
            "HTTP 外部模型服务（OpenAI 兼容）",
            "连 PC / 局域网 llama-server 或 Ollama；在详细设置里配置",
            active = llmConfig.mode == LlmConfig.MODE_HTTP, trailing = "配置 ›"
        ) { showModelDialog() })
        modelCard.addView(settingsRow(
            "对话回复上限：${llmConfig.replyMaxTokens} token",
            "单次回复最多生成多少 token（当前可见可改，可选 ${REPLY_TOKEN_CHOICES.joinToString(" / ")}）",
            trailing = "选择 ›"
        ) { showReplyLimitDialog() })
        modelCard.addView(settingsRow(
            "GPU 推理方案：${plan.label}",
            GpuPlan.modeHint(gpuMode) + " · 点击切换（自动 / 通用 Vulkan / 通用 OpenCL / CPU）",
            active = true, trailing = "切换 ›"
        ) { showGpuModeDialog() })
        modelCard.addView(note("GPU 加载失败会自动回退 CPU。Vulkan 推荐高通 Adreno；联发科 Mali 实测极慢且显存占用约 3GB（MT8799 1.0 tok/s），自动档已默认 CPU。OpenCL 仅高通 Adreno，用于绕开部分机型的 Vulkan 驱动崩溃（如 8 Gen 2 for Galaxy）。默认推荐模型档：Qwen2.5-1.5B Q4_K_M（0.5B 仅演示/极低内存）。"))
        content.addView(modelCard)

        // ================= ②.5 Agent 开关与推理加速 (v0.12.0) =================
        val inferCard = settingsCard("Agent 与推理加速",
            "Agent 决定它能不能动手；推理后端只有 GPU / CPU（NPU 执行已搁置）")
        inferCard.addView(settingsRow(
            "Agent：${if (agentEnabled) "已开启（可执行设备操作）" else "已关闭（纯对话）"}",
            if (agentEnabled) "模型自主判断并调用工具；写/高危动作仍需逐次确认"
            else "不选工具、不执行任何设备操作 —— 只生成文字",
            active = agentEnabled, trailing = if (agentEnabled) "关闭 ›" else "开启 ›"
        ) { setAgentEnabled(!agentEnabled) })

        val inferDec = inferPlan()
        inferCard.addView(settingsRow(
            "推理后端：${inferDec.backend.label} · ${inferDec.plan.label}",
            "偏好：${inferDec.pref.label} · 点击切换",
            active = true, trailing = "切换 ›"
        ) { showInferPrefDialog() })

        val npuProbe = NpuProfile.probe(this)
        inferCard.addView(settingsRow(
            NpuProfile.summaryLine(this), npuProbe.reason,
            active = false, trailing = "审计 ›"
        ) { showNpuDetail() })

        inferCard.addView(settingsRow(
            "推理诊断卡（可复制）",
            "机型 / 芯片 / GPU 渲染器 / 后端决策链 / 方案参数 / 上次回退原因",
            trailing = "查看 ›"
        ) { showDiagnosticCard() })

        inferCard.addView(note("NPU 现状（v0.20.0，已搁置）：GGUF 走 llama.cpp，主线无可用 NPU 后端；ORT+NNAPI 在 SM8550 / 天玑 9500s 双机实测动态 KV 生成 0 节点下沉，高通 ggml-hexagon v73 裸机 PoC 虽通过但 ABI 与主线不符、无 Linux 构建机重编 skel，暂不接主线。本版实际推理后端只有 GPU（Vulkan / OpenCL）与 CPU；证据见 docs/CHANGELOG.md 与 docs/evidence/*.log。"))
        content.addView(inferCard)

        // ================= ③ 模型仓库（GGUF + ONNX 统一管理，v0.15.0） =================
        val repo = settingsCard(
            "模型仓库（GGUF ${ModelCatalog.models.size} 档 + ONNX ${OnnxCatalog.models.size} 档 · 统一管理）",
            "两种格式并存、互不干扰；下载 / 启用 / 删除都在这里"
        )
        repo.addView(note("GGUF 与 ONNX 的区别（别混着看，v0.20.0）：\n" +
            "· GGUF：单文件 .gguf，放 files/models/，由 llama.cpp 加载 —— 能用 CPU 与 GPU（通用 Vulkan / 通用 OpenCL），" +
            "这是目前唯一可用的加速路径。\n" +
            "· ONNX：一个目录（config.json + tokenizer.json + onnx/*.onnx[+ .onnx_data]），放 files/models-onnx/，" +
            "由 onnxruntime 加载 —— 实际按 CPU 执行，NNAPI EP 仅保留作算子下沉审计/对照基准（动态 KV 生成实测 0 节点下沉），" +
            "没有 Vulkan/OpenCL GPU 加速。\n" +
            "· 同一基座两种都有时（如 Qwen2.5-1.5B）：想快且稳 → GGUF；ONNX 仅作实验对照。删除只动自己那一套目录。"))
        repo.addView(note("镜像源健康：" + MirrorHealth.summary(this,
            ModelCatalog.models.flatMap { m -> m.sources.map { it.first } }.distinct())))
        // 分类切换（磁贴式两列布局）
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(2))
        }
        fun tabCell(label: String, on: Boolean, tap: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 12.5f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(if (on) C_WHITE else C_DARK)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(if (on) C_PRIMARY else HclawTheme.c("#EEF2F7"), 9, C_BORDER)
            isClickable = true
            setOnClickListener { tap() }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(6) }
        }
        tabRow.addView(tabCell("GGUF · llama.cpp", !repoTabOnnx) {
            repoTabOnnx = false; refreshSettingsPage()
        })
        tabRow.addView(tabCell("ONNX · onnxruntime", repoTabOnnx) {
            repoTabOnnx = true; refreshSettingsPage()
        })
        repo.addView(tabRow)

        if (!repoTabOnnx) {
            // ---------- GGUF 磁贴 ----------
            val local = LocalModelStore.list(this)
            repo.addView(note("已装 ${local.size} 个 .gguf · 共 ${LocalModelStore.humanSize(local.sumOf { it.length() })}" +
                "　（发布日 = 该量化仓库在 HF 上的创建日期）"))
            var row: LinearLayout? = null
            ModelCatalog.models.forEachIndexed { idx, m ->
                val file = local.firstOrNull { it.name == m.fileName }
                val inUse = llmConfig.isNative && file != null && llmConfig.localModelPath == file.absolutePath
                val statusTv = TextView(this).apply {
                    textSize = 10.5f
                    setTextColor(C_MUTED)
                    setPadding(0, dp(2), 0, dp(2))
                }
                if (downloadingModelId == m.id) dlProgressText = statusTv
                val tile = repoTile(
                    title = m.name,
                    meta = "${m.params} · ${m.quant} · ${ModelCatalog.humanSize(m.sizeBytes)}",
                    date = ModelDates.label(m.id),
                    desc = m.desc,
                    statusView = statusTv,
                    accent = if (inUse) HclawTheme.c("#059669") else HclawTheme.c("#0F766E"),
                )
                statusTv.text = when {
                    downloadingModelId == m.id -> "下载中…"
                    inUse -> "✓ 正在使用"
                    file != null -> "已安装 · ${LocalModelStore.humanSize(file.length())}"
                    else -> "未安装"
                }
                tile.addView(miniBtn(
                    when {
                        downloadingModelId == m.id -> "取消下载"
                        file != null -> if (inUse) "重新装配" else "启用"
                        else -> "下载 ${ModelCatalog.humanSize(m.sizeBytes)}"
                    },
                    when {
                        downloadingModelId == m.id -> HclawTheme.c("#B45309")
                        inUse -> HclawTheme.c("#059669")
                        file != null -> HclawTheme.c("#0F766E")
                        else -> C_PRIMARY
                    }
                ) {
                    when {
                        downloadingModelId == m.id -> { dlCancel.set(true); addTrace("已请求取消下载 ${m.id}") }
                        file != null -> { closeSettingsPage(); enableNative(file) }
                        else -> startDownloadAndAssemble(m)
                    }
                })
                if (file != null && !inUse) {
                    tile.addView(miniBtn("删除文件", HclawTheme.c("#B45309")) { deleteGguf(file) })
                }
                if (idx % 2 == 0) {
                    row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(3), 0, dp(3))
                    }
                    repo.addView(row)
                }
                row?.addView(tile)
            }
        } else {
            // ---------- ONNX 磁贴 ----------
            val used = OnnxModels.totalUsage(this)
            val avail = readMemAvailableMb().let { if (it > 0) it else profile.spec.availMemMb }
            val v = OnnxPool.lastVerdict()
            val auditLine = v?.line()?.let { "【下沉审计】$it\n" } ?: ""
            val splitLine = OnnxPool.currentSplit()?.let { "【拆分推理】prefill=merged / decode=with_past · $it\n" } ?: ""
            repo.addView(note("运行时：${OnnxRuntimeProbe.summaryLine()}\n" +
                "EP：${OnnxRuntimeProbe.providers().joinToString(" / ").ifEmpty { "未加载" }}\n" +
                "厂商后端：${NnapiVendor.detect().let { d -> if (d.found) "${d.npuName()} · ${d.backend}" else "未找到（NNAPI 只剩 CPU 参考实现）" }}\n" +
                auditLine + splitLine +
                "说明（v0.20.0）：ONNX 侧只有 CPU 与 NNAPI 两种执行器，本包不带 GPU(Vulkan) EP —— " +
                "NNAPI 对动态 KV 生成实测 0 节点下沉，ONNX 实际按 CPU 执行（想用 GPU 请切 GGUF + Vulkan / OpenCL）。\n" +
                "已装 ${OnnxModels.installed(this).size} 档 · 已占用 ${OnnxCatalog.humanSize(used)} · 可用内存 ${avail}MB"))
            repo.addView(actionButton("认领离线目录（adb push 进来的 files/models-onnx/）", HclawTheme.c("#334155")) {
                var ok = 0
                OnnxCatalog.models.forEach { m -> if (OnnxModels.adopt(this, m).first) ok++ }
                addBot("认领完成：$ok 档可用；其余显示「未安装」，可正常下载。", "模型仓库")
                refreshSettingsPage()
            })
            var row: LinearLayout? = null
            OnnxCatalog.models.forEachIndexed { idx, m ->
                val st = OnnxModels.state(this, m)
                val inUse = llmConfig.isOnnx && llmConfig.onnxModelId == m.id
                val fit = m.totalBytes / (1024 * 1024) < avail.toLong().coerceAtLeast(1) * 8 / 10
                val tile = repoTile(
                    title = m.name,
                    meta = "${m.params} · ${m.quant} · ${m.totalLabel}",
                    date = ModelDates.label(m.id) + (if (fit) "" else " · ⚠ 内存吃紧"),
                    desc = m.desc,
                    statusView = null,
                    accent = if (inUse) HclawTheme.c("#7C3AED") else HclawTheme.c("#6D28D9"),
                )
                tile.addView(TextView(this).apply {
                    text = when {
                        inUse -> "✓ 正在使用（CPU / NNAPI 审计）"
                        st.installed -> "已安装"
                        st.missing.size >= m.files.size -> "未下载"
                        else -> "不完整（缺 ${st.missing.size} 个文件）"
                    }
                    textSize = 10.5f
                    setTextColor(C_MUTED)
                    setPadding(0, dp(2), 0, dp(2))
                })
                tile.addView(miniBtn(
                    if (st.installed) (if (inUse) "基准测试" else "启用") else "下载 ${m.totalLabel}",
                    if (inUse) HclawTheme.c("#059669") else if (st.installed) HclawTheme.c("#0F766E") else HclawTheme.c("#6D28D9")
                ) {
                    if (!st.installed) startOnnxDownload(m)
                    else if (inUse) runOnnxBench(m)
                    else { useOnnx(m); refreshSettingsPage() }
                })
                if (st.installed && !inUse) {
                    tile.addView(miniBtn("删除模型", HclawTheme.c("#B45309")) { deleteOnnxModel(m) })
                }
                if (idx % 2 == 0) {
                    row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(3), 0, dp(3))
                    }
                    repo.addView(row)
                }
                row?.addView(tile)
            }
        }
        repo.addView(actionButton("导入手机里已有的 GGUF 文件…", HclawTheme.c("#334155")) { pickModelFile() })
        repo.addView(actionButton("打开 ONNX 详情页（基准 / 运行时诊断 / 说明）", HclawTheme.c("#6D28D9")) { showOnnxDialog() })
        content.addView(repo)

        // ================= ④ 状态指示 (精简: 配置项收进展开弹窗) =================
        val statsCard = settingsCard("实时状态指示（聊天区右下角）", "Token 速度实时可见；CPU / GPU / 内存可开关")
        val snap = SystemStats.sample(this)
        statsCard.addView(note("当前：⚡ " + (if (snap.tokSpeed > 0) String.format(java.util.Locale.US, "%.1f tok/s", snap.tokSpeed) else "—") +
            "（${snap.backend}）· CPU " + (if (snap.cpuPct >= 0) "${snap.cpuPct}%" else "—") +
            " · ${snap.gpuName} " + (if (snap.gpuPct >= 0) "${snap.gpuPct}%" else "—") +
            " · 内存 可用 ${snap.memAvailMb}MB / 总 ${snap.memTotalMb}MB"))
        statsCard.addView(settingsRow(
            "配置要显示的指示项",
            "总开关 / CPU / GPU / 内存（实时 token 速率默认显示，生成时逐段刷新）",
            trailing = "配置 ›"
        ) { showStatsDialog() })
        content.addView(statsCard)

        // ================= ⑤ 工程模式 (默认折叠) =================
        val engCard = settingsCard("工程模式与调试", "测试向功能（默认折叠，避免设置项过多）")
        engCard.addView(settingsRow(
            if (devCardOpen) "收起工程设置 ▲" else "展开工程设置 ▼",
            "关闭限制网关（带警告）、联网权限、测试靶子、自检、审计、测试确认、清空记忆",
            active = devMode, trailing = if (devCardOpen) "▲" else "▼"
        ) { devCardOpen = !devCardOpen; refreshSettingsPage() })
        if (devCardOpen) {
        engCard.addView(settingsRow(
            if (devMode) "✓ 工程模式已开启（点此关闭）" else "开启工程模式",
            "默认关闭；开启前会弹出说明警告。关闭工程模式会自动恢复限制网关",
            active = devMode, trailing = if (devMode) "✓" else "›"
        ) { onDevModeToggle() })
        if (devMode) {
            engCard.addView(settingsRow(
                if (gatewayBypassed) "⚠ 限制网关：已关闭（点此恢复）" else "关闭限制网关…",
                "关闭后动作不再经网关校验、不再弹确认、不做注入隔离，直接执行；需经过警告弹窗确认",
                active = gatewayBypassed, titleColor = if (gatewayBypassed) C_DANGER else C_DARK,
                trailing = if (gatewayBypassed) "⚠" else "›"
            ) { toggleGatewayBypass(fromSettings = true) })
            engCard.addView(settingsRow(
                if (internetEnabled) "给模型联网权限：已开启（点此关闭）" else "给模型联网权限：已关闭（点此开启）",
                "关闭后 web_search / fetch_url 及 install_apk 的下载链接会被网关拒绝（不受关闭限制网关影响）",
                active = internetEnabled, trailing = if (internetEnabled) "开" else "关"
            ) {
                internetEnabled = !internetEnabled
                prefs().edit().putBoolean(K_INTERNET, internetEnabled).apply()
                refreshDevUi()
                addTrace("给模型联网权限：" + (if (internetEnabled) "已开启" else "已关闭"))
                refreshSettingsPage()
            })
            val target = TextView(this).apply {
                text = "测试靶（点我 $tapCount 次）"
                textSize = 13f
                setTextColor(C_WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = rounded(HclawTheme.c("#7C3AED"), 14)
                isClickable = true
                setOnClickListener { tapCount++; updateTargetLabels() }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10); bottomMargin = dp(2) }
            }
            target.setTag("hclaw_test_target")
            targetButtons.add(target)
            engCard.addView(target)
            engCard.addView(note("点测试靶子计数 +1；也可让模型执行「点一下测试靶」（工程模式快捷指令会多出该项）验证无障碍真实点击。"))
            engCard.addView(actionButton("运行自检（无障碍 / 专家 / 模型 / 联网 / 网关）", HclawTheme.c("#334155")) { runSelfCheck() })
            engCard.addView(actionButton("查看审计日志（最近 5 条）", HclawTheme.c("#334155")) { showAuditTail() })
            engCard.addView(actionButton("测试确认弹窗（验证真实确认流程，不操作设备）", HclawTheme.c("#334155")) { testConfirmFlow() })
            engCard.addView(actionButton("清空对话记忆（最近 3 轮上下文 + 界面）", HclawTheme.c("#334155")) { clearChatMemory() })
        }
        }
        content.addView(engCard)

        // ================= ⑤.5 隐私与权限 (v0.11.0) =================
        val privCard = settingsCard("隐私与权限", "最小权限模式（安全推荐）· 权限清单 · 自签名说明")
        privCard.addView(settingsRow(
            if (minimalMode) "最小权限模式：已开启 ✓（点此关闭）" else "最小权限模式：关闭（点此开启，安全推荐）",
            "只开无障碍 + 只读诊断；自动关闭专家模式与 ADB 通道（不开放提权动作），模型仍负责全部意图判断",
            active = minimalMode, trailing = if (minimalMode) "✓" else "›"
        ) { toggleMinimalMode() })
        privCard.addView(actionButton("查看权限清单（每个权限为什么需要 / 不授予时降级什么）", HclawTheme.c("#334155")) {
            showGuideDialog("权限清单", PermissionGuide.permissionTable())
        })
        privCard.addView(note("APK 自签名、无应用商店审核；安装时仅声明 4 项权限（无障碍 / 联网 / 网络状态 / 查询应用）。权限用途、最小权限模式与常见问题见本页最下方与根目录 README；ROM 保活与 Shizuku 向导在顶栏「通道」。"))
        content.addView(privCard)

        // ================= ⑥ 关于 =================
        val about = settingsCard("关于")
        about.addView(note("${AppMeta.NAME} · 端侧 llama.cpp（CPU + Vulkan / OpenCL GPU）\n" +
            "操作通道：无障碍 / root / Shizuku / ADB（控制通道中心可切换与自检）\n" +
            "决策方式：无内置规则，真实模型直接面对全量工具表 → 网关校验 → 用户确认 → 执行 → 审计\n" +
            "模型仓库 ${ModelCatalog.models.size} 档 GGUF + ${OnnxCatalog.models.size} 档 ONNX · 回复上限 ${llmConfig.replyMaxTokens} token · 对话记忆 3 轮\n" +
            "模型镜像：hf-mirror.com、modelscope.cn（仅作下载加速，版权归各模型作者）"))
        content.addView(about)

        // ================= ⑦ 简易教程 + 常见问题（设置页最下方，集中维护） =================
        content.addView(buildFaqCard())

        return page
    }

    /** 设置页最下方：简易教程入口 + 集中式常见问题（开发历程与真机演示问题）。 */
    private fun buildFaqCard(): LinearLayout {
        val card = settingsCard("简易教程与常见问题",
            "首次启动教程可随时重看；下方汇总开发历程与真机演示碰到的真实问题")
        card.addView(actionButton("简易教程（重看首次启动引导）", HclawTheme.c("#4F46E5")) { showTutorialDialog() })
        card.addView(TextView(this).apply {
            text = Guide.FAQ
            textSize = 11.5f
            setTextColor(C_DARK)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(8), 0, dp(2))
        })
        return card
    }

    /** GPU 方案切换弹窗 (收进设置页, 不在主设置页铺开 10 行). */
    private fun showGpuModeDialog() {
        val cur = GpuMode.fromPref(llmConfig.gpuMode)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        lateinit var dlg: AlertDialog
        GpuMode.entries.forEach { m ->
            val p = GpuPlan.resolve(m)
            val selected = m == cur
            box.addView(settingsRow(
                p.label + if (m == GpuMode.AUTO) "（自动：${GpuPlan.resolve(GpuMode.AUTO).label}）" else "",
                GpuPlan.modeHint(m),
                active = selected, trailing = if (selected) "✓" else "›"
            ) {
                dlg.dismiss()
                selectGpuMode(m)
                showGpuModeDialog()
            })
        }
        box.addView(note("Vulkan 通用于 Adreno / Mali；OpenCL 仅高通 Adreno。加载失败自动回退 CPU。"))
        dlg = AlertDialog.Builder(this)
            .setTitle("GPU 推理方案（当前：${GpuPlan.resolve(cur).label}）")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭", null)
            .show()
    }

    /** v0.20.0 推理后端偏好: 自动(GPU→CPU) / 只用 GPU / 只用 CPU, 无 NPU 档. */
    private fun showInferPrefDialog() {
        val cur = InferPref.fromKey(llmConfig.inferPref)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        lateinit var dlg: AlertDialog
        InferPref.entries.forEach { p ->
            val selected = p == cur
            val hint = when (p) {
                InferPref.AUTO -> "按 GPU 方案（Vulkan / OpenCL）尝试全层卸载，加载失败自动回退 CPU"
                InferPref.GPU_ONLY -> "强制 GPU 方案全层卸载；驱动不支持时仍会回退 CPU 并提示"
                InferPref.CPU_ONLY -> "不碰 GPU，最省电也最稳；速度最慢"
            }
            box.addView(settingsRow(p.label, hint, active = selected, trailing = if (selected) "✓" else "›") {
                dlg.dismiss()
                NativeEngine.unload()   // 后端变了, 旧 handle 不能复用
                applyConfig(llmConfig.copy(inferPref = p.key))
                addTrace("推理后端偏好 → ${p.label}")
                refreshSettingsPage()
            })
        }
        box.addView(note("NPU 执行路线已搁置（v0.20.0）：双机实测动态 KV 生成 0 节点下沉，本版实际后端只有 GPU 与 CPU。"))
        dlg = AlertDialog.Builder(this)
            .setTitle("推理后端（当前：${cur.label}）")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭", null)
            .show()
    }

    /** v0.20.0 NPU 硬件与审计详情: 只报事实，不宣称可执行. */
    private fun showNpuDetail() {
        val probe = NpuProfile.probe(this)
        val decision = inferPlan()
        val sb = StringBuilder()
        sb.appendLine("【识别】")
        sb.appendLine("芯片：${GpuPlan.chipFamilyLabel()}")
        sb.appendLine("SoC=${GpuPlan.socModel()} · HARDWARE=${android.os.Build.HARDWARE} · BOARD=${android.os.Build.BOARD}")
        probe.spec?.let {
            sb.appendLine("NPU 单元：${it.unit} · ${it.tier.label}")
            sb.appendLine("所需运行时：${it.runtime}（${it.runtimeApi}）")
            sb.appendLine("说明：${it.note}")
        } ?: sb.appendLine("NPU 单元：未识别（该芯片不在系列识别表内）")
        sb.appendLine()
        sb.appendLine("【探测】")
        sb.appendLine("NNAPI 驱动：${if (probe.nnapi) "有" else "无/未探测到"}")
        sb.appendLine("包内运行库：${if (probe.runtimeBundled) probe.bundledLibs.joinToString("、") else "无"}")
        sb.appendLine()
        sb.appendLine("【决策】")
        decision.chain.forEach { sb.appendLine("· $it") }
        sb.appendLine()
        sb.appendLine("【结论】${probe.reason}")
        AlertDialog.Builder(this)
            .setTitle("NPU 硬件与审计（未接入执行）")
            .setMessage(sb.toString().trim())
            .setPositiveButton("复制") { _, _ -> copyToClipboard(sb.toString().trim()) }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** v0.12.0 推理诊断卡: 一张图/一段文本说清硬件、后端、参数、回退原因. */
    private fun showDiagnosticCard() {
        val decision = inferPlan()
        val model = if (llmConfig.isNative) java.io.File(llmConfig.localModelPath).name else llmConfig.summary()
        val text = NpuProfile.diagnosticText(this, decision.plan, decision, model)
        AlertDialog.Builder(this)
            .setTitle("推理诊断卡")
            .setMessage(text)
            .setPositiveButton("复制") { _, _ -> copyToClipboard(text) }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 对话回复上限选择 (v0.10.0): 128~4096 token, 界面可见可改. */
    private fun showReplyLimitDialog() {
        val labels = REPLY_TOKEN_CHOICES.map { "$it token" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("对话回复上限（当前 ${llmConfig.replyMaxTokens} token）")
            .setSingleChoiceItems(labels, REPLY_TOKEN_CHOICES.indexOf(llmConfig.replyMaxTokens).coerceAtLeast(0)) { d, which ->
                val v = REPLY_TOKEN_CHOICES[which]
                applyConfig(llmConfig.copy(replyMaxTokens = v))
                NativeEngine.unload()
                addTrace("对话回复上限已设为 $v token（模型已卸载，下次推理按新上限）")
                d.dismiss()
                refreshSettingsPage()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 模型仓库里单个模型条目: 信息 + 分析 + 装配建议 + 下载/装配按钮/进度. */
    private fun buildMirrorRow(m: MirrorModel, availMb: Int, gpuMode: GpuMode): View {
        val a = ModelCatalog.analyze(m, availMb, gpuMode)
        val local = LocalModelStore.list(this).firstOrNull { it.name == m.fileName }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(HclawTheme.c("#F8FAFC"), 9, C_BORDER)
            setPadding(dp(11), dp(10), dp(11), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        row.addView(TextView(this).apply {
            text = "${m.name}  ·  ${ModelCatalog.humanSize(m.sizeBytes)}"
            textSize = 13.5f
            setTextColor(C_DARK)
            typeface = Typeface.DEFAULT_BOLD
        })
        // v0.16.0 下载页元数据: 参数量(靛蓝底) · 精度(琥珀底) 高亮 + 发布日期
        row.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            addView(specChip(m.params, "#E0E7FF", "#3730A3"))
            addView(specChip(m.quant, "#FEF3C7", "#92400E"))
            addView(TextView(this@MainActivity).apply {
                text = "📅 " + ModelDates.label(m.id)
                textSize = 10f
                setTextColor(HclawTheme.c("#6D28D9"))
                setPadding(dp(4), 0, 0, 0)
            })
        })
        row.addView(note(m.desc).apply { setPadding(0, dp(2), 0, dp(2)) })
        row.addView(TextView(this).apply {
            text = "${a.fitLabel} · ${a.detail}"
            textSize = 11.5f
            setTextColor(when (a.fitLevel) {
                FitLevel.GOOD -> C_OK; FitLevel.TIGHT -> C_WARN; FitLevel.TOO_BIG -> C_DANGER
            })
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(note(a.assemblyText).apply { setPadding(0, dp(2), 0, dp(2)) })
        row.addView(note("镜像源：" + MirrorHealth.summary(this, m.sources.map { it.first }) + "（失败自动换源）"))

        if (downloadingModelId == m.id) {
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            val tv = TextView(this).apply {
                textSize = 11.5f
                setTextColor(C_PRIMARY)
                setPadding(0, dp(4), 0, 0)
            }
            dlProgressBar = bar
            dlProgressText = tv
            row.addView(bar)
            row.addView(tv)
            row.addView(actionButton("取消下载", HclawTheme.c("#B45309")) {
                dlCancel.set(true)
                addTrace("正在取消模型下载：${m.name}")
            })
            updateDownloadUi(m)
        } else {
            if (local != null) {
                row.addView(actionButton("装配并启用（本地已有 ${LocalModelStore.humanSize(local.length())}）",
                    if (a.fitLevel == FitLevel.TOO_BIG) HclawTheme.c("#B45309") else C_PRIMARY) {
                    applyLocalModel(local)
                })
            } else {
                row.addView(actionButton("下载并装配（约 ${ModelCatalog.humanSize(m.sizeBytes)}）",
                    if (a.fitLevel == FitLevel.TOO_BIG) HclawTheme.c("#B45309") else C_PRIMARY) {
                    startDownloadAndAssemble(m)
                })
            }
        }
        return row
    }

    /** 只刷新当前下载进度视图 (不重建整页). */
    private fun updateDownloadUi(m: MirrorModel) {
        runOnUiThread {
            val bar = dlProgressBar ?: return@runOnUiThread
            val tv = dlProgressText ?: return@runOnUiThread
            if (downloadingModelId != m.id) return@runOnUiThread
            val total = dlTotal
            if (total > 0) bar.progress = ((dlDone * 1000L) / total).toInt().coerceIn(0, 1000)
            val speedMb = dlSpeed / 1024.0 / 1024.0
            val pct = if (total > 0) " · ${(dlDone * 100 / total)}%" else ""
            tv.text = "正在从 ${dlSource.ifEmpty { "镜像" }} 下载：${ModelCatalog.humanSize(dlDone)}" +
                (if (total > 0) " / ${ModelCatalog.humanSize(total)}" else "") + pct +
                " · ${String.format(java.util.Locale.US, "%.2f", speedMb)} MB/s"
        }
    }

    /** 切换 GPU 推理方案: 保存配置 + 卸载已加载模型 (下次推理按新方案加载). */
    private fun selectGpuMode(mode: GpuMode) {
        if (llmConfig.gpuMode == mode.key) return
        if (busy) { addTrace("正在执行任务，稍后再切换 GPU 方案"); return }
        applyConfig(llmConfig.copy(gpuMode = mode.key))
        NativeEngine.unload()
        NativeEngine.lastFallbackNote = null
        addTrace("GPU 方案已切换：${GpuPlan.resolve(mode).label}（模型已卸载，下次推理按新方案重载）")
        refreshSettingsPage()
    }

    /** 用本地已有模型文件装配并启用. */
    private fun applyLocalModel(file: java.io.File) {
        if (busy) { addTrace("正在执行任务，稍后再切换模型"); return }
        val plan = GpuPlan.resolve(GpuMode.fromPref(llmConfig.gpuMode))
        NativeEngine.unload()
        NativeEngine.lastFallbackNote = null
        applyConfig(llmConfig.copy(mode = LlmConfig.MODE_NATIVE, localModelPath = file.absolutePath))
        SystemStats.resetSpeed()
        addBot("已装配本地模型：${file.name}（${LocalModelStore.humanSize(file.length())}）\n" +
            "推理方案：${plan.label}\n${plan.note}\n现在可以直接发指令测试；右下角会显示实际 token 速度。", "装配")
        closeSettingsPage()
    }

    /** 从镜像下载模型 -> 完成自动装配 (设为本地模型并启用). */
    private fun startDownloadAndAssemble(m: MirrorModel) {
        if (downloadingModelId != null) { addTrace("已有模型正在下载：$downloadingModelId"); refreshSettingsPage(); return }
        if (busy) { addTrace("正在执行任务，稍后再下载装配"); return }
        downloadingModelId = m.id
        dlCancel.set(false)
        dlDone = 0L; dlTotal = m.sizeBytes; dlSpeed = 0L; dlSource = ""
        refreshSettingsPage()
        val dest = java.io.File(java.io.File(filesDir, "models").apply { mkdirs() }, m.fileName)
        Thread {
            try {
                val f = ModelDownloader.download(this, m, dest, dlCancel) { done, total, speed, label ->
                    dlDone = done; dlTotal = total; dlSpeed = speed; dlSource = label
                    updateDownloadUi(m)
                }
                runOnUiThread {
                    val src = dlSource
                    downloadingModelId = null
                    dlProgressBar = null; dlProgressText = null
                    if (busy) {
                        addTrace("模型已下载到 ${f.absolutePath}，但当前任务执行中，稍后手动装配")
                        refreshSettingsPage()
                        return@runOnUiThread
                    }
                    val plan = GpuPlan.resolve(GpuMode.fromPref(llmConfig.gpuMode))
                    NativeEngine.unload()
                    NativeEngine.lastFallbackNote = null
                    applyConfig(llmConfig.copy(mode = LlmConfig.MODE_NATIVE, localModelPath = f.absolutePath))
                    SystemStats.resetSpeed()
                    addBot("模型已下载并装配：${f.name}（${LocalModelStore.humanSize(f.length())}）\n" +
                        "来源：${src.ifEmpty { "镜像" }} · 方案：${plan.label}\n${plan.note}\n现在可以直接发指令测试。", "模型仓库")
                    closeSettingsPage()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    downloadingModelId = null
                    dlProgressBar = null; dlProgressText = null
                    addTrace("模型下载未完成：${e.message ?: e.javaClass.simpleName}")
                    refreshSettingsPage()
                }
            }
        }.start()
    }

    private fun confirmDanger(title: String, message: String, positive: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton(positive) { _, _ -> onConfirm() }
            .setCancelable(false)
            .show()
    }

    /** 工程模式开关: 开启前有说明警告; 关闭时顺带恢复网关限制 (更安全). */
    private fun onDevModeToggle() {
        if (devMode) {
            devMode = false
            val wasBypassed = gatewayBypassed
            gatewayBypassed = false
            prefs().edit().putBoolean(K_DEV_MODE, false).putBoolean(K_GATEWAY_BYPASS, false).apply()
            refreshDevUi()
            addTrace("工程模式已关闭" + (if (wasBypassed) "（限制网关已恢复）" else ""))
            settingsDialog?.dismiss()
            showSettingsDialog()
            return
        }
        confirmDanger(
            "开启工程模式？",
            "工程模式面向调试与测试，提供：\n" +
                "· 关闭限制网关（关闭后动作直接执行，风险自负）\n" +
                "· 测试靶子与测试向功能（自检 / 审计日志 / 测试确认弹窗 / 清空记忆）\n" +
                "· 给模型联网权限开关\n" +
                "· 技术输出附带原始参数\n\n日常使用建议保持关闭。确认开启？",
            "开启工程模式"
        ) {
            devMode = true
            prefs().edit().putBoolean(K_DEV_MODE, true).apply()
            refreshDevUi()
            addTrace("工程模式已开启：测试工具条与详细输出已启用")
            settingsDialog?.dismiss()
            showSettingsDialog()
        }
    }

    /** 关闭限制网关: 必须经过警告弹窗确认; 恢复时直接恢复 (安全方向不需二次确认).
     *  fromSettings=true 时, 状态变化后刷新设置弹窗 (dismiss 后重新打开); 从横幅/工具条点击时不动弹窗. */
    private fun toggleGatewayBypass(fromSettings: Boolean = false) {
        if (gatewayBypassed) {
            gatewayBypassed = false
            prefs().edit().putBoolean(K_GATEWAY_BYPASS, false).apply()
            refreshDevUi()
            addTrace("已恢复限制网关：动作重新走 校验 + 确认 + 注入隔离 + 审计")
            if (fromSettings) {
                settingsDialog?.dismiss()
                showSettingsDialog()
            }
            return
        }
        if (!devMode) {
            addTrace("请先在「⋯ → 工程模式」里开启工程模式")
            return
        }
        confirmDanger(
            "⚠ 关闭限制网关？",
            "关闭后：\n" +
                "· 模型的所有动作（点击、输入、打开应用、改设置、提权动作等）不再经过网关校验与拦截\n" +
                "· 不再弹出确认弹窗\n" +
                "· 不再做提示注入隔离\n直接执行。\n\n" +
                "仅用于工程调试 / 自动化测试，可能造成误操作或隐私风险。是否确认关闭？",
            "我已知晓，关闭网关限制"
        ) {
            gatewayBypassed = true
            prefs().edit().putBoolean(K_GATEWAY_BYPASS, true).apply()
            refreshDevUi()
            addBot("工程模式：限制网关已关闭。模型动作将直接执行（不再弹确认 / 拦截）；点顶部红色警示条「恢复」或到「⋯ → 工程模式」可恢复。", null)
            if (fromSettings) {
                settingsDialog?.dismiss()
                showSettingsDialog()
            }
        }
    }

    /** 测试向: 自检报告 (无障碍/专家/模型/联网/网关/记忆/审计). */
    private fun runSelfCheck() {
        if (busy) { addTrace("正在执行任务，稍后再自检"); return }
        Thread {
            val lines = ArrayList<String>()
            lines.add("版本：${AppMeta.NAME} · 档位 ${profile.tierEffective.value} · 可用 ${profile.spec.availMemMb}MB（实时 ${readMemAvailableMb()}MB）")
            lines.add("无障碍操作服务：${if (HclawAccessibilityService.isConnected) "已连接" else "未连接（写操作 / 截屏将不可用）"}")
            lines.add("专家模式：${if (expertEnabled) "已开启（${expertKind.label}）" else "关闭"}；" +
                "root=${if (Privileged.rootAvailable) "可用" else "不可用"}，" +
                "Shizuku=${if (Privileged.shizukuAlive) (if (Privileged.shizukuGranted) "已授权" else "已运行未授权") else "未运行"}")
            lines.add("模型后端：${llmConfig.summary()}；本地模型已加载：${if (NativeEngine.isLoaded()) "是" else "否"}")
            lines.add("限制网关：${if (gatewayBypassed) "已关闭（工程模式）" else "开启"}")
            val (webOk, webMsg) = if (internetEnabled) WebTools.search("测试") else (false to "联网权限已关闭")
            lines.add("联网权限：${if (internetEnabled) "已开启" else "已关闭"}；联网搜索探测：${if (webOk) "可用" else "失败 · ${webMsg.take(60)}"}")
            val mem = java.io.File(filesDir, "audit.jsonl")
            lines.add("对话记忆：${chatLog.size} 轮；审计日志：" + (if (mem.exists()) "${(mem.length() / 1024).coerceAtLeast(1)} KB" else "无"))
            addBot(lines.joinToString("\n"), "自检")
        }.start()
    }

    /** 测试向: 查看最近 5 条审计日志. */
    private fun showAuditTail() {
        val f = java.io.File(filesDir, "audit.jsonl")
        if (!f.exists()) { addBot("还没有审计日志（还没有执行过动作）。", null); return }
        val lines = try { f.readLines(Charsets.UTF_8).takeLast(5) } catch (_: Exception) { emptyList() }
        if (lines.isEmpty()) { addBot("审计日志为空。", null); return }
        val pretty = lines.joinToString("\n") { line ->
            try {
                val o = JSONObject(line)
                val ts = o.optString("ts", "").let { if (it.length >= 19) it.substring(16, 19) else it }
                "$ts ${o.optString("action")} [${o.optString("decision")}] ${if (o.optBoolean("success")) "成功" else "失败"} · ${o.optString("detail").take(46)}"
            } catch (_: Exception) { line.take(120) }
        }
        AlertDialog.Builder(this)
            .setTitle("审计日志（最近 5 条）")
            .setMessage(pretty)
            .setPositiveButton("知道了", null)
            .show()
    }

    /** 测试向: 走一遍真实确认弹窗 (不操作设备). */
    private fun testConfirmFlow() {
        if (busy) { addTrace("正在执行任务，稍后再测确认弹窗"); return }
        Thread {
            val testAction = Action("tap", "点击测试靶（工程模式测试）", Risk.WRITE,
                listOf(Param("target", "string", "控件文本")), core = false)
            val ok = askConfirm(testAction, JSONObject().put("target", "测试靶"))
            addTrace("测试确认弹窗：" + (if (ok) "你点了「同意执行」（不会真的点击任何东西）" else "你点了「拒绝」"))
        }.start()
    }

    private fun clearChatMemory() {
        chatLog.clear()
        saveChatLog()
        convMessages.clear()
        saveConversation()
        msgList.removeAllViews()
        addBot("对话记忆已清空。你可以继续发指令。", null)
    }

    /* ==================== ONNX · 实验后端（v0.20.0：CPU 执行 / NNAPI 审计） ==================== */

    private var onnxDialog: AlertDialog? = null
    private val onnxCancel = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * ONNX 档位管理页：13 档模型、下载进度、安装状态、切换、认领离线目录、基准测试。
     * 与「模型」弹窗里的 GGUF 区块互不影响 —— 两套仓库物理分开，删一边不会动另一边。
     */
    private fun showOnnxDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        val pr = OnnxRuntimeProbe.probe()
        box.addView(sectionTitle("ONNX Runtime · 实验后端（CPU 执行 / NNAPI 审计）"))
        box.addView(note("运行时：${OnnxRuntimeProbe.summaryLine()}\nEP：${pr.providers.joinToString(" / ").ifEmpty { "未加载" }}"))
        box.addView(note("v0.20.0 结论：NPU 执行已搁置。下面保留 NNAPI 下沉审计与对照基准，仅供诊断；动态 KV LLM 生成实测 0 节点下沉，ONNX 实际按 CPU 执行，要 GPU 加速请切 GGUF + Vulkan / OpenCL。详见 docs/CHANGELOG.md。"))
        // 下沉审计（v0.15.1）：只报"NNAPI 已挂"是自我安慰，这里报真正落到 NPU 的节点数。
        val v = OnnxPool.lastVerdict()
        when {
            v != null -> box.addView(note("【下沉审计】${v.line()}\n${v.note}"))
            llmConfig.isOnnx -> box.addView(note("【下沉审计】当前会话还没建（首次推理时才量）。想先看结果就点下面按钮。"))
            else -> box.addView(note("【下沉审计】先在下面切到一档 ONNX 模型，再回来点「重新审计」。"))
        }
        box.addView(actionButton("重新审计 NNAPI 下沉（清缓存 + 重建会话）", HclawTheme.c("#334155")) { reauditNnapi() })

        val used = OnnxModels.totalUsage(this)
        val avail = readMemAvailableMb()
        box.addView(note("模型目录：files/models-onnx/（与 GGUF 的 files/models/ 分开）\n已占用 ${OnnxCatalog.humanSize(used)} · 当前可用内存 ${avail}MB"))

        // 离线认领：adb push 进来的目录不必再过一遍网络
        box.addView(actionButton("认领离线目录（adb push 后用）", HclawTheme.c("#334155")) {
            var ok = 0
            OnnxCatalog.models.forEach { m -> if (OnnxModels.adopt(this, m).first) ok++ }
            addBot("认领完成：$ok 档可用；其余显示「未安装」，可正常下载。", "ONNX")
            onnxDialog?.dismiss(); showOnnxDialog()
        })

        // v0.16.0: 与 GGUF 仓库统一成磁贴（参数量/精度异色胶囊 + 发布日期），不再是流水账文字
        OnnxCatalog.models.forEach { m ->
            val st = OnnxModels.state(this, m)
            val inUse = llmConfig.isOnnx && llmConfig.onnxModelId == m.id
            val fit = m.totalBytes / (1024 * 1024) < avail.toLong().coerceAtLeast(1) * 8 / 10
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(3), 0, dp(3))
            }
            box.addView(row)
            val tile = repoTile(
                title = (if (inUse) "▶ " else "") + m.name,
                meta = "${m.params} · ${m.quant} · ${m.totalLabel}",
                date = ModelDates.label(m.id) +
                    (if (fit) "" else " · ⚠ 内存吃紧") +
                    (if (isFourBit(m)) " · 4bit 难下沉" else ""),
                desc = m.desc,
                accent = if (inUse) HclawTheme.c("#059669") else HclawTheme.c("#6D28D9"),
            )
            tile.addView(TextView(this).apply {
                text = when {
                    inUse -> "✓ 正在使用（CPU / NNAPI 审计）"
                    st.installed -> "已安装"
                    st.missing.size >= m.files.size -> "未下载"
                    else -> "不完整（缺 ${st.missing.size} 个文件）"
                }
                textSize = 10.5f
                setTextColor(C_MUTED)
                setPadding(0, dp(3), 0, dp(2))
            })
            tile.addView(miniBtn(
                when {
                    !st.installed -> "下载 ${m.totalLabel}"
                    inUse -> "基准测试"
                    else -> "启用"
                },
                when {
                    !st.installed -> C_PRIMARY
                    inUse -> HclawTheme.c("#059669")
                    else -> HclawTheme.c("#0F766E")
                }
            ) {
                when {
                    !st.installed -> startOnnxDownload(m)
                    inUse -> runOnnxBench(m)
                    else -> { useOnnx(m); onnxDialog?.dismiss(); showOnnxDialog() }
                }
            })
            if (st.installed && !inUse) {
                tile.addView(miniBtn("删除 ${m.id}", HclawTheme.c("#B45309")) {
                    if (busy) { addBot("正在执行任务，稍后再删。", "ONNX"); return@miniBtn }
                    OnnxPool.unload()
                    val gone = OnnxModels.delete(this, m)
                    addBot(if (gone) "已删除 ${m.id}，空间已释放。" else "删除失败（文件可能被占用）。", "ONNX")
                    onnxDialog?.dismiss(); showOnnxDialog()
                })
            }
            row.addView(tile)
        }

        box.addView(sectionTitle("说明"))
        box.addView(note("· 0.5B 级模型只适合闲聊与实验；要它准确挑工具，请切 GGUF（2B 以上）或 HTTP。\n" +
            "· ONNX 侧没有 GBNF grammar，Agent 动作 JSON 靠 prompt 约束 + 抠取兜底。\n" +
            "· 4bit（q4）权重在 NNAPI 上不被接（MatMulNBits）；本版 ONNX 一律按 CPU 执行。\n" +
            "· 下载走 hf-mirror 单源（HuggingFace 直连在本网络不可用）。"))

        val scroll = ScrollView(this).apply { addView(box) }
        onnxDialog = AlertDialog.Builder(this)
            .setTitle("ONNX 实验后端（CPU / NNAPI 审计）")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 4bit 权重在 NNAPI 上没有对应算子（MatMulNBits），标出来免得用户白试。 */
    private fun isFourBit(m: OnnxModel): Boolean =
        m.quant.contains("q4", true) || m.quant.contains("4bit", true) || m.id.contains("q4", true)

    /**
     * 重新审计 NNAPI 下沉：清掉缓存结论 → 重建会话（引擎内部会按 flag 阶梯逐组实测）→ 报真实节点数。
     * 审完立刻卸载会话：审计只想知道"能不能沉"，不该把当前对话所用的会话偷偷换掉。
     */
    private fun reauditNnapi() {
        if (busy) { addBot("正在执行任务，稍后再测。", "ONNX"); return }
        val m = OnnxCatalog.models.firstOrNull { it.id == llmConfig.onnxModelId }
        if (m == null) { addBot("先在下面切到一档 ONNX 模型，再回来审计。", "ONNX"); return }
        addBot("开始审计 ${m.name} 的 NNAPI 下沉：会按 FP16+NCHW / FP16 / 默认 / NCHW 逐组建会话实测，量节点。稍等。", "ONNX")
        Thread {
            val text = try {
                NnapiAudit.forget(this, m.id)
                OnnxPool.unload()
                val e = OnnxPool.ensure(this, m, true, 4, 1024)
                val v = e.delegation
                val split = e.splitLabel
                OnnxPool.unload()
                if (v == null) "【下沉审计】没拿到结论（本机没有 NNAPI 通道？）"
                else buildString {
                    append("【下沉审计】${m.name}\n")
                    append(v.line()).append('\n')
                    // v0.17.0: 先给"到底有没有厂商后端"的确定结论，再给数字 —— 否则 0/574 只会让人瞎调 flag
                    append(NnapiVendor.diagnose(v)).append('\n')
                    append(if (split != null) "拆分推理：已启用（prefill=merged / decode=with_past · $split）"
                    else "拆分推理：未启用（merged 图能沉，或非 merged 图也沉不下去）").append('\n')
                    append(v.note)
                }
            } catch (t: Throwable) {
                "审计失败：${t.message ?: t.javaClass.simpleName}"
            }
            runOnUiThread {
                addBot(text, "ONNX")
                onnxDialog?.dismiss(); showOnnxDialog()
            }
        }.start()
    }

    private fun useOnnx(m: OnnxModel) {
        if (busy) { addBot("正在执行任务，稍后切换。", "ONNX"); return }
        NativeEngine.unload()
        OnnxPool.unload()
        applyConfig(llmConfig.copy(mode = LlmConfig.MODE_ONNX, onnxModelId = m.id))
        val nn = if (InferPref.fromKey(llmConfig.inferPref) == InferPref.CPU_ONLY) "CPU"
        else if (OnnxRuntimeProbe.hasNnapi()) "CPU（NNAPI 仅审计）" else "CPU"
        addBot("已切到 ONNX 实验后端：${m.name}（$nn）。NPU 执行已搁置，首次推理会量一遍 NNAPI 下沉节点作对照（多花 1~3 秒），结果见设置页与「ONNX 实验后端」。", "ONNX")
        onnxDialog?.dismiss()
    }

    /** 下载一档 ONNX 模型：弹一个不可取消的进度框，百分比 + 速度 + 当前文件。 */
    private fun startOnnxDownload(m: OnnxModel) {
        if (OnnxRuntimeProbe.providers().isEmpty()) {
            addBot("这个包没有 onnxruntime，ONNX 后端不可用（构建时漏了依赖）。", "ONNX")
            return
        }
        onnxCancel.set(false)
        val tv = TextView(this).apply {
            text = "准备中…"
            textSize = 12.5f
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("下载 ${m.name}")
            .setView(tv)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> onnxCancel.set(true) }
            .show()
        Thread {
            try {
                OnnxModels.download(this, m, onnxCancel) { done, total, speed, label ->
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    runOnUiThread {
                        tv.text = "$pct%　${OnnxCatalog.humanSize(done)} / ${OnnxCatalog.humanSize(total)}\n" +
                            "${OnnxCatalog.humanSize(speed)}/s　$label"
                    }
                }
                runOnUiThread {
                    dlg.dismiss()
                    addBot("下载并校验完成：${m.name}（${m.totalLabel}）。在上一个页面点「使用」即可切过去。", "ONNX")
                    onnxDialog?.dismiss(); showOnnxDialog()
                    // 仓库磁贴必须跟着变（否则还显示「未安装」，用户会以为下载没成功）
                    refreshSettingsPage()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    dlg.dismiss()
                    addBot("下载失败：${t.message ?: t.javaClass.simpleName}\n已下载的分片会保留，再点一次会续传。", "ONNX")
                }
            }
        }.start()
    }

    /** 基准：固定提示词跑 24 token，比对 CPU / NNAPI 的 tok/s（v0.20.0 仅作审计对照，不宣称 NPU 加速）。 */
    private fun runOnnxBench(m: OnnxModel) {
        if (busy) { addBot("正在执行任务，稍后再测。", "ONNX"); return }
        addBot("开始基准：${m.name}，固定 24 token，先 CPU 再 NNAPI（同一进程内换后端要重建会话）。", "ONNX")
        Thread {
            val lines = ArrayList<String>()
            listOf(false, true).forEach { nnapi ->
                if (nnapi && !OnnxRuntimeProbe.hasNnapi()) {
                    lines.add("NNAPI：本机不可用，跳过")
                    return@forEach
                }
                try {
                    OnnxPool.unload()
                    val e = OnnxEngine(OnnxModels.dir(this, m), m, nnapi, 4, 512, applicationContext)
                    val t0 = System.currentTimeMillis()
                    e.generate("你好，请用一句话介绍你自己。", 24, 0.3f, null)
                    val ms = System.currentTimeMillis() - t0
                    val st = e.lastStats
                    lines.add(
                        (if (nnapi) "NNAPI" else "CPU") + "：" +
                            String.format(java.util.Locale.US, "%.2f tok/s", st?.tokS ?: 0.0) +
                            " · ${ms}ms · ${e.providerLabel}" +
                            (e.delegation?.let { d -> "\n   ${d.line()}" } ?: "")
                    )
                    e.close()
                } catch (t: Throwable) {
                    lines.add((if (nnapi) "NNAPI" else "CPU") + "：失败 ${t.message ?: t.javaClass.simpleName}")
                }
            }
            OnnxPool.unload()
            val text = lines.joinToString("\n")
            runOnUiThread {
                addBot("基准结果（${m.name}）：\n$text\n\n判读：动态 KV LLM 生成在双机实测 NNAPI 0 节点下沉，NNAPI 档接近或慢于 CPU 属预期；v0.20.0 已搁置 NPU 执行。", "ONNX")
            }
        }.start()
    }

    private fun showModelDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(8))
        }

        // ---- ① 本地模型 (端侧原生推理) ----
        box.addView(sectionTitle("① 本地模型 · 端侧原生推理"))
        val availMbNow = readMemAvailableMb().let { if (it > 0) it else profile.spec.availMemMb }
        box.addView(note("GGUF 模型直接在手机 CPU 上运行，完全离线。\n${ModelAdvisor.summary(availMbNow)}" +
            "（Q4_K_M 量化；文件按此上限挑，超了容易卡顿或被系统杀进程）。"))
        val files = LocalModelStore.list(this)
        if (files.isEmpty()) {
            box.addView(note("还没有找到 .gguf 文件。点下面「导入 GGUF 文件」从手机里选；" +
                "也可以用数据线把模型放到 Android/data/com.hydrogenclaw.app/files/models/ 后点「刷新」。"))
        } else {
            files.forEach { f ->
                val inUse = llmConfig.isNative && llmConfig.localModelPath == f.absolutePath
                val loaded = NativeEngine.loadedPathOrNull() == f.absolutePath
                val (fit, verdict) = ModelAdvisor.verdict(f.length(), availMbNow)
                val label = buildString {
                    append(if (inUse) "✓ " else "")
                    append("用 ${f.name}（${LocalModelStore.humanSize(f.length())}）")
                    append(if (fit) " · ✓ $verdict" else " · ⚠ $verdict")
                    if (loaded) append(" · 已加载")
                }
                box.addView(actionButton(label, if (inUse) HclawTheme.c("#059669") else HclawTheme.c("#0F766E")) {
                    modelDialog?.dismiss()
                    enableNative(f)
                })
            }
        }
        if (NativeEngine.isLoaded()) {
            box.addView(actionButton("卸载已加载的本地模型（释放内存）", HclawTheme.c("#B45309")) {
                if (busy) {
                    addBot("正在执行任务，等这一步跑完再卸载。", "设置")
                    return@actionButton
                }
                Thread {
                    NativeEngine.unload()
                    runOnUiThread {
                        addBot("已卸载本地模型，内存已释放；下次选模型时会重新加载（几秒）。", "设置")
                        modelDialog?.dismiss()
                        showModelDialog()
                    }
                }.start()
            })
        }
        box.addView(actionButton("导入 GGUF 文件…（系统文件选择器）", HclawTheme.c("#334155")) { pickModelFile() })
        box.addView(actionButton("刷新模型列表", HclawTheme.c("#334155")) {
            modelDialog?.dismiss(); showModelDialog()
        })

        // ---- ②.5 ONNX · 实验后端（v0.20.0）----
        box.addView(sectionTitle("①.5 ONNX · 实验后端（CPU / NNAPI 审计）"))
        box.addView(note("与 GGUF 是两条独立路线：ONNX 实际按 CPU 执行，NNAPI 仅作下沉审计。" +
            "模型放 files/models-onnx/，${OnnxCatalog.models.size} 档可选，已装 ${OnnxModels.installed(this).size} 档。"))
        box.addView(actionButton(
            if (llmConfig.isOnnx) "✓ 正在使用 ONNX：${llmConfig.summary()}" else "打开 ONNX 模型管理（下载 / 切换 / 基准）",
            if (llmConfig.isOnnx) HclawTheme.c("#7C3AED") else HclawTheme.c("#6D28D9")
        ) { modelDialog?.dismiss(); showOnnxDialog() })

        // ---- ③ HTTP 外部模型服务 ----
        box.addView(sectionTitle("② 外部模型服务（HTTP，OpenAI 兼容 / Ollama 原生）"))
        box.addView(note("连 PC / 局域网里的 llama-server 或 Ollama；电脑算力强、响应快，但要连电脑。"))
        box.addView(note("服务地址（base URL，需带 /v1）"))
        httpUrlEdit = EditText(this).apply {
            hint = "http://192.168.1.10:8080/v1"
            textSize = 13f
            setText(llmConfig.baseUrl)
            setSingleLine(true)
        }
        box.addView(httpUrlEdit)
        box.addView(note("模型名"))
        httpModelEdit = EditText(this).apply {
            hint = "local"
            textSize = 13f
            setText(llmConfig.model)
            setSingleLine(true)
        }
        box.addView(httpModelEdit)
        httpOllamaBox = CheckBox(this).apply {
            text = "Ollama 原生 API（/api/chat，禁思考 + 客户端 JSON 解析；地址填 http://电脑IP:11434）"
            textSize = 11f
            setTextColor(C_DARK)
            isChecked = llmConfig.httpOllamaNative
            setPadding(0, dp(4), 0, 0)
        }
        box.addView(httpOllamaBox)
        httpGrammarBox = CheckBox(this).apply {
            text = "支持 GBNF grammar（llama-server 勾选；Ollama 不勾，自动降级 json_object）"
            textSize = 11f
            setTextColor(C_DARK)
            isChecked = llmConfig.supportsGrammar
            setPadding(0, dp(4), 0, 0)
        }
        box.addView(httpGrammarBox)
        box.addView(actionButton(
            if (llmConfig.isHttp) "✓ 正在使用 HTTP 模型（改完点这里重新保存）" else "保存并启用 HTTP 服务",
            if (llmConfig.isHttp) HclawTheme.c("#D97706") else HclawTheme.c("#334155")
        ) {
            val ollamaNative = httpOllamaBox?.isChecked ?: false
            var url = httpUrlEdit?.text?.toString()?.trim().orEmpty()
                .ifEmpty { if (ollamaNative) "http://127.0.0.1:11434" else "http://127.0.0.1:8080/v1" }
            if (ollamaNative) url = url.trimEnd('/').removeSuffix("/v1").trimEnd('/')
            val mdl = httpModelEdit?.text?.toString()?.trim().orEmpty().ifEmpty { "local" }
            applyConfig(llmConfig.copy(
                mode = LlmConfig.MODE_HTTP, baseUrl = url, model = mdl,
                supportsGrammar = httpGrammarBox?.isChecked ?: true,
                httpOllamaNative = ollamaNative,
            ))
            addBot("已启用外部模型服务：$url（模型 $mdl，" +
                (if (ollamaNative) "Ollama 原生 API" else "grammar ${if (llmConfig.supportsGrammar) "开" else "关"}") + "）。", "设置")
            modelDialog?.dismiss()
        })

        // ---- ③.5 本机 MoE 独立进程（v0.24.0，路线 2）----
        box.addView(sectionTitle("②.5 本机 MoE 独立进程（CPU+GPU 异构，需 root）"))
        box.addView(note("MoE 专家 FFN 固定在 CPU、其余层留在 Adreno OpenCL GPU，跑在独立 llama-server 进程里，" +
            "不占 App 进程内存。真机已验证 OLMoE-1B-7B Q4_K_M 约 7.3~8.2 tok/s，进程 RSS 约 3.9 GB。" +
            "需 root + 自备 llama-server 与 MoE GGUF + 权重大小 + 约 1.2 GB 余量；仅监听 127.0.0.1，不自动启动。" +
            "内存不足时会在启动前拒绝；若界面被系统回收，可用 root 终端执行 su -c 'killall llama-server; echo 130 > /proc/sys/vm/swappiness' 恢复。"))
        val moeCfgNow = MoeRuntime.load(prefs())
        box.addView(note("llama-server 所在目录（含 bin/llama-server 与 lib/libggml-opencl.so）"))
        moeBinEdit = EditText(this).apply {
            hint = MoeRuntime.DEFAULT_BIN_DIR
            textSize = 12f
            setText(moeCfgNow.binDir)
            setSingleLine(true)
        }
        box.addView(moeBinEdit)
        box.addView(note("MoE GGUF 绝对路径（shell 可读，如 /data/local/tmp/olmoe-q4km.gguf）"))
        moeModelEdit = EditText(this).apply {
            hint = MoeRuntime.DEFAULT_MODEL_PATH
            textSize = 12f
            setText(moeCfgNow.modelPath)
            setSingleLine(true)
        }
        box.addView(moeModelEdit)
        moeStatusText = TextView(this).apply {
            text = "正在检测 root / 运行库 / 模型 / 内存…"
            textSize = 11f
            setTextColor(C_MUTED)
            setPadding(0, dp(4), 0, dp(4))
        }
        box.addView(moeStatusText)
        moeSwapBox = CheckBox(this).apply {
            text = "启动时临时设 vm.swappiness=0 防模型换出到 zram（停止时恢复；会临时影响系统全局内存策略）"
            textSize = 11f
            setTextColor(C_DARK)
            isChecked = true
            setPadding(0, dp(2), 0, dp(2))
        }
        box.addView(moeSwapBox)
        box.addView(actionButton("检测 MoE 运行环境", HclawTheme.c("#334155")) {
            saveMoePaths()
            refreshMoeStatus()
        })
        box.addView(actionButton(
            if (llmConfig.moeRuntime) "✓ 正在使用本机 MoE 进程（可重启/重新加载）" else "启动独立 MoE 进程并启用（异构 CPU+GPU）",
            HclawTheme.c("#0F766E")
        ) {
            saveMoePaths()
            startMoeRuntime()
        })
        box.addView(actionButton("停止独立 MoE 进程（释放内存）", HclawTheme.c("#B45309")) {
            stopMoeRuntime()
        })
        box.addView(actionButton("查看进程日志尾", HclawTheme.c("#475569")) {
            Thread {
                val tail = MoeRuntime.logTail()
                runOnUiThread {
                    addBot("MoE 独立进程日志尾：\n${tail.ifEmpty { "（暂无日志）" }}", "设置")
                }
            }.start()
        })

        // ---- ④ 专家模式 (root / Shizuku 提权) ----
        box.addView(sectionTitle("③ 专家模式 · root / Shizuku 提权（默认关闭）"))
        box.addView(note("开启后：无障碍服务没开也能截屏 / 按坐标点击 / 读控件树；额外开放 3 个工具——" +
            "按系统键 press_key、强行停止应用 force_stop、改白名单系统设置 set_setting（亮度 / 息屏时间）。" +
            "仍然要你确认 + 全量审计，不开放任意 shell。"))
        expertStatus = TextView(this).apply {
            text = "正在检测 root / Shizuku…"
            textSize = 11.5f
            setTextColor(C_MUTED)
            setPadding(0, dp(2), 0, dp(4))
        }
        box.addView(expertStatus)
        expertToggle = actionButton("检测中…", HclawTheme.c("#334155")) { onExpertToggleClick() }
        box.addView(expertToggle)
        box.addView(actionButton("刷新检测（root / Shizuku）", HclawTheme.c("#334155")) { refreshExpertSection() })

        modelDialog = AlertDialog.Builder(this)
            .setTitle("模型设置（当前：${llmConfig.summary()}）")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭", null)
            .show()
        refreshExpertSection()
        refreshMoeStatus()
    }

    /* ---------- 本机 MoE 独立进程 (v0.24.0) ---------- */

    private fun saveMoePaths() {
        val s = MoeRuntime.load(prefs())
        MoeRuntime.save(prefs(), s.copy(
            binDir = moeBinEdit?.text?.toString()?.trim().orEmpty().ifEmpty { MoeRuntime.DEFAULT_BIN_DIR },
            modelPath = moeModelEdit?.text?.toString()?.trim().orEmpty().ifEmpty { MoeRuntime.DEFAULT_MODEL_PATH },
        ))
    }

    /** 后台探测 root / 运行库 / 权重 / 内存 / 进程状态，不在 UI 线程跑 su。 */
    private fun refreshMoeStatus() {
        moeStatusText?.text = "正在检测 root / 运行库 / 模型 / 内存…"
        Thread {
            val p = MoeRuntime.probe(prefs())
            val line = MoeRuntime.statusLine(p, MoeRuntime.load(prefs()))
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                moeStatusText?.text = line
            }
        }.start()
    }

    private fun startMoeRuntime() {
        moeStatusText?.text = "正在启动独立 MoE 进程并等待模型加载（最长 120 s）…"
        MoeRuntime.markPending(prefs(), true)
        val freezeSwap = moeSwapBox?.isChecked ?: true
        Thread {
            val r = MoeRuntime.start(prefs(), freezeSwap = freezeSwap)
            val line = MoeRuntime.statusLine(MoeRuntime.probe(prefs()), MoeRuntime.load(prefs()))
            MoeRuntime.markPending(prefs(), false)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                moeStatusText?.text = line
                addBot(r.message + if (!r.ok && r.logTail.isNotEmpty()) "\n日志尾：${r.logTail.takeLast(300)}" else "", "设置")
                if (r.ok) {
                    applyConfig(llmConfig.copy(
                        mode = LlmConfig.MODE_HTTP,
                        baseUrl = "http://127.0.0.1:${MoeRuntime.load(prefs()).port}/v1",
                        model = r.modelId,
                        supportsGrammar = true,
                        httpOllamaNative = false,
                        moeRuntime = true,
                    ))
                    modelDialog?.dismiss()
                }
            }
        }.start()
    }

    private fun stopMoeRuntime() {
        Thread {
            val (ok, msg) = MoeRuntime.stop(prefs())
            val line = MoeRuntime.statusLine(MoeRuntime.probe(prefs()), MoeRuntime.load(prefs()))
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                moeStatusText?.text = line
                addBot(msg, "设置")
                if (ok && llmConfig.moeRuntime) applyConfig(llmConfig.copy(moeRuntime = false))
            }
        }.start()
    }

    /* ---------- 专家模式 (root / Shizuku 提权) ---------- */

    private fun setExpertMode(on: Boolean, kind: PrivKind) {
        if (on && minimalMode) {
            addTrace("最小权限模式已开启：仅允许无障碍 + 只读诊断，无法开启专家模式")
            return
        }
        expertEnabled = on
        expertKind = kind
        Privileged.activeKind = if (on) kind else PrivKind.NONE
        val e = prefs().edit()
            .putBoolean(K_EXPERT_ON, on)
            .putString(K_EXPERT_KIND, kind.name)
        if (on && kind == PrivKind.SHIZUKU) e.putBoolean(K_SHIZUKU_GRANTED, true)
        e.apply()
        if (on && kind == PrivKind.SHIZUKU) shizukuWarned = false
        refreshModelBadge()
    }

    /** 后台检测 root / Shizuku 可用性并刷新专家模式分区. */
    private fun refreshExpertSection() {
        expertStatus?.text = "正在检测 root / Shizuku…"
        expertToggle?.text = "检测中…"
        Thread {
            val rootOk = Privileged.detectRoot()
            val shAlive = Privileged.refreshShizuku()
            val shGranted = Privileged.shizukuGranted
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val rootTxt = if (rootOk) "root：可用（su）" else "root：不可用（未 root 或未授予 su）"
                val shTxt = when {
                    !shAlive -> "Shizuku：未运行（安装 Shizuku 并按其中指引启动）"
                    !shGranted -> "Shizuku：已运行，等待授权"
                    else -> "Shizuku：已授权，可用"
                }
                expertStatus?.text = "$rootTxt\n$shTxt"
                val canEnable = rootOk || shAlive
                expertToggle?.text = when {
                    expertEnabled -> "✓ 专家模式已开启（${expertKind.label}）· 点此关闭"
                    rootOk -> "开启专家模式（root）"
                    shAlive -> "开启专家模式（Shizuku）"
                    else -> "开启专家模式（无可用提权通道）"
                }
                expertToggle?.setBackgroundColor(when {
                    expertEnabled -> HclawTheme.c("#059669")
                    canEnable -> HclawTheme.c("#B45309")
                    else -> HclawTheme.c("#94A3B8")
                })
            }
        }.start()
    }

    private fun onExpertToggleClick() {
        if (expertEnabled) {
            setExpertMode(false, PrivKind.NONE)
            addBot("已关闭专家模式，提权工具全部收回（press_key / force_stop / set_setting 立即被网关拒绝）。", "专家模式")
            refreshExpertSection()
            return
        }
        if (Privileged.rootAvailable) {
            setExpertMode(true, PrivKind.ROOT)
            addBot("已开启专家模式（root 提权）。发一句「回到桌面」或点快捷指令里的带 * 演示。", "专家模式")
            refreshExpertSection()
            return
        }
        if (Privileged.shizukuAlive && Privileged.shizukuGranted) {
            setExpertMode(true, PrivKind.SHIZUKU)
            addBot("已开启专家模式（Shizuku 提权）。发一句「回到桌面」或点快捷指令里的带 * 演示。", "专家模式")
            refreshExpertSection()
            return
        }
        if (Privileged.shizukuAlive && !Privileged.shizukuGranted) {
            try {
                rikka.shizuku.Shizuku.requestPermission(REQ_SHIZUKU)
                addBot("已向 Shizuku 发出授权申请，请在弹窗里点「允许」。", "专家模式")
            } catch (e: Throwable) {
                addBot("请求 Shizuku 授权失败：${e.message ?: e.javaClass.simpleName}", "专家模式")
            }
            return
        }
        addBot("还没检测到可用的提权通道：需要已 root 且授予 su，或安装并启动 Shizuku。点「刷新检测」再试。", "专家模式")
        refreshExpertSection()
    }

    /** 切到本地 GGUF 模型并在后台预加载 (加载完成前界面不卡). */
    private fun enableNative(file: java.io.File) {
        applyConfig(llmConfig.copy(mode = LlmConfig.MODE_NATIVE, localModelPath = file.absolutePath))
        addBot("已切换到本地模型：${file.name}（${LocalModelStore.humanSize(file.length())}），推理完全在手机本地完成。", "设置")
        Thread {
            try {
                val t0 = System.currentTimeMillis()
                addBot("正在把模型加载进内存：${file.name} …", "本地模型")
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
                NativeEngine.ensureLoaded(file.absolutePath, 2048, threads)
                val ms = System.currentTimeMillis() - t0
                addBot("本地模型已就绪（加载 ${ms}ms，${NativeEngine.nativeBackendInfo()}）。发一句话试试，比如「看看当前屏幕」。", "本地模型")
            } catch (e: Exception) {
                addBot("本地模型加载失败：${e.message}\n可换一个更小的 GGUF 模型，或配置 HTTP 外部模型。", "本地模型")
            }
        }.start()
    }

    /* ---------- 导入 GGUF (系统文件选择器 SAF) ---------- */

    private fun pickModelFile() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(intent, REQ_PICK_MODEL)
        } catch (e: Exception) {
            addBot("打不开系统文件选择器：${e.message}", "提示")
        }
    }

    private fun queryUriMeta(uri: Uri): Pair<String?, Long> {
        var name: String? = null
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) name = c.getString(ni)
                    val si = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) { }
        return name to size
    }

    @Deprecated("Activity 原生结果回调 (不依赖 androidx.activity 的 registerForActivityResult)")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_MODEL || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val (displayName, total) = queryUriMeta(uri)
        val name = displayName ?: "model.gguf"
        addBot("开始导入模型：$name（大文件需要一点时间，请勿退出）…", "导入")
        Thread {
            try {
                val input = contentResolver.openInputStream(uri) ?: throw RuntimeException("无法打开所选文件")
                var lastBucket = -1
                val dst = LocalModelStore.import(this, name, input) { done ->
                    if (total > 0) {
                        val pct = ((done * 100) / total).toInt()
                        val bucket = pct / 20
                        if (bucket != lastBucket) {
                            lastBucket = bucket
                            addBot("导入中 $pct%（${LocalModelStore.humanSize(done)} / ${LocalModelStore.humanSize(total)}）", "导入")
                        }
                    }
                }
                addBot("导入完成：${dst.name}（${LocalModelStore.humanSize(dst.length())}），已存到应用私有目录。", "导入")
                runOnUiThread {
                    modelDialog?.dismiss()
                    enableNative(dst)
                    showModelDialog()
                }
            } catch (e: Exception) {
                addBot("导入失败：${e.message}", "导入")
            }
        }.start()
    }

    /* ==================== 动作显示名 ==================== */

    private fun actionLabel(n: String) = mapOf(
        "ui_dump" to "读取屏幕", "screenshot" to "截屏", "tap" to "点击", "input_text" to "输入文字",
        "read_file" to "读取文件", "list_dir" to "列出目录", "write_file" to "写入文件",
        "copy_file" to "复制文件", "find_file" to "查找文件", "read_notification" to "读取通知",
        "launch_app" to "打开应用",
        "swipe" to "滑动", "press_key" to "按系统键", "force_stop" to "强行停止应用",
        "set_setting" to "改系统设置", "device_info" to "查看本机信息",
        "web_search" to "联网搜索", "fetch_url" to "读取网页",
        "weather" to "查天气", "list_apps" to "查看已装应用", "install_apk" to "安装应用",
        "calc" to "计算", "date_time" to "查看时间", "battery" to "查看电量",
        "copy_text" to "复制文本", "open_app" to "打开应用", "stop_app" to "停止应用",
        "open_settings_page" to "打开设置页",
        "random" to "随机数", "system_switch" to "系统开关",
        "device_probe" to "手机体检", "perf_info" to "性能状态", "flash_info" to "刷机信息",
        "battery_health" to "电池健康", "proc_top" to "进程占用", "logcat" to "抓取日志",
        "run_shell" to "查询命令", "reboot_to" to "重启到recovery/bootloader",
        "adb_tap" to "ADB点击", "adb_swipe" to "ADB滑动", "adb_text" to "ADB输入",
        "adb_key" to "ADB按键", "adb_open" to "ADB打开应用", "adb_dump" to "ADB读取界面",
        "channel_info" to "控制通道状态", "channel_test" to "控制通道自检",
        "open_control_panel" to "控制通道中心",
        "npu_status" to "NPU 状态", "onnx_list" to "ONNX 模型列表", "onnx_download" to "下载 ONNX 模型",
        "onnx_use" to "切换 ONNX 后端", "onnx_bench" to "ONNX 基准测试"
    )[n] ?: n

    /* ==================== 真实设备执行 (无障碍 + 专家模式提权) ==================== */

    /**
     * 由网关在"已授权"后调用, 真正落到设备.
     *  - 专家动作 (press_key / force_stop / set_setting): 必须专家模式开启, 走提权 shell.
     *  - 常规动作: 优先无障碍服务; 无障碍不可用且专家模式开启时, 用提权 shell 兜底.
     */
    private fun executeOnDevice(action: String, params: JSONObject): Pair<Boolean, String> {
        // 本机信息 (v0.3.0): 只读, 直接返回真实设备摘要 (与 prompt 注入同源)
        if (action == "device_info") return true to DeviceInfo.summary(this)
        // 联网工具 (v0.4.0): web_search / fetch_url (只读; 联网权限由网关门禁控制)
        if (action == "web_search") return WebTools.search(params.optString("query", ""))
        if (action == "fetch_url") return WebTools.fetch(params.optString("url", ""))
        // 技能 (v0.5.0): 天气 / 已装应用
        if (action == "weather") return WebTools.weather(params.optString("city", ""))
        if (action == "list_apps") return PhoneSkills.listApps(this)
        // 技能 (v0.6.0): 手机场景确定性能力 (算数/时间/电量/剪贴板/按名开应用/随机数)
        when (action) {
            "calc" -> return PhoneSkills.calc(params.optString("expr", ""))
            "date_time" -> return PhoneSkills.dateTime(params.optString("what", ""))
            "battery" -> return PhoneSkills.battery(this)
            "copy_text" -> return PhoneSkills.copyText(this, params.optString("text", ""))
            "open_app" -> return PhoneSkills.openApp(this, params.optString("name", ""))
            "open_settings_page" -> return PhoneSkills.openSettingPage(this, params.optString("page", ""))
            "random" -> return PhoneSkills.random(params.optString("spec", ""))
            // 通知读取: 无障碍通知事件被动缓存, 零新增权限
            "read_notification" -> return HclawAccessibilityService.readRecentNotifications(
                params.optString("limit", "10").toIntOrNull() ?: 10)
            // 带目录边界的文件工具 (filesDir 读写 / 下载目录只读)
            "read_file", "list_dir", "write_file", "copy_file", "find_file" -> return FileTools.execute(
                this, action, params, expertEnabled,
                if (expertEnabled) Privileged.activeKind else PrivKind.NONE)
        }

        // v0.7.0 极客诊断 (刷机/玩机玩家): 只读诊断优先, 提权深度信息按当前 kind 取
        val geekKind = if (expertEnabled) Privileged.activeKind else PrivKind.NONE
        when (action) {
            "device_probe" -> return GeekSkills.deviceProbe(this, geekKind)
            "perf_info" -> return GeekSkills.perfInfo(geekKind)
            "flash_info" -> return GeekSkills.flashInfo(geekKind)
            "battery_health" -> return GeekSkills.batteryHealth(this, geekKind)
            "proc_top" -> return GeekSkills.procTop(geekKind)
            "logcat" -> return GeekSkills.logcat(geekKind, params.optString("lines", "80").toIntOrNull() ?: 80)
            "run_shell" -> return GeekSkills.runShell(geekKind, params.optString("cmd", ""))
            // ---- v0.10.0 术语解释 + 控制通道 ----
            "channel_info" -> return true to ControlCenter.describe(this, expertEnabled, expertKind)
            "channel_test" -> return ControlCenter.selfTest(this, expertEnabled, expertKind)
            "open_control_panel" -> {
                runOnUiThread { showControlCenter() }
                return true to "已打开控制通道中心（也可点主界面右上「通道」按钮）"
            }
            // ---- v0.20.0 NPU 审计 / ONNX 实验后端（CPU 执行）----
            "npu_status" -> return OnnxSkills.status(this)
            "onnx_list" -> return OnnxSkills.list(this)
            "onnx_download" -> return OnnxSkills.download(this, params.optString("id", ""))
            "onnx_bench" -> return OnnxSkills.bench(this, params.optString("id", ""))
            "onnx_use" -> {
                val (m, err) = OnnxSkills.resolveUse(this, params.optString("id", ""))
                if (m == null) return false to err
                NativeEngine.unload()
                OnnxPool.unload()
                runOnUiThread {
                    applyConfig(llmConfig.copy(mode = LlmConfig.MODE_ONNX, onnxModelId = m.id))
                }
                val via = when {
                    InferPref.fromKey(llmConfig.inferPref) == InferPref.CPU_ONLY -> "CPU（已锁 CPU）"
                    OnnxRuntimeProbe.hasNnapi() && OnnxRuntimeProbe.nnapiSupportedByDevice() -> "NNAPI 优先"
                    else -> "CPU（无 NNAPI 通道）"
                }
                return true to "已切到 ONNX 后端：${m.name}（$via）。下一句开始走 ONNX 推理。"
            }
        }

        // 只信"当前仍然连接"的无障碍服务: 服务被系统解绑后 instance 可能还没清空
        val svc = if (HclawAccessibilityService.isConnected) HclawAccessibilityService.instance else null
        val kind = if (expertEnabled) Privileged.activeKind else PrivKind.NONE
        val expertOn = kind != PrivKind.NONE

        // 专家动作: 只走提权层 (网关已做专家模式门禁, 这里再兜一层)
        when (action) {
            "press_key" -> return if (expertOn) Privileged.pressKey(kind, params.optString("key", ""))
                else false to "专家模式未开启，无法执行 press_key"
            "force_stop" -> return if (expertOn) Privileged.forceStop(kind, params.optString("package", ""))
                else false to "专家模式未开启，无法执行 force_stop"
            "set_setting" -> return if (expertOn) Privileged.setSetting(kind, params.optString("key", ""), params.optString("value", ""))
                else false to "专家模式未开启，无法修改系统设置"
            "install_apk" -> return if (expertOn) PhoneSkills.installApk(params.optString("path", ""), kind)
                else false to "专家模式未开启，无法安装 APK（安装需要 root/Shizuku 提权，请在设置里开启专家模式）"
            "stop_app" -> return if (expertOn) PhoneSkills.stopApp(this, params.optString("name", ""), kind)
                else false to "专家模式未开启，无法强行停止应用"
            "system_switch" -> return if (expertOn) PhoneSkills.systemSwitch(
                params.optString("key", ""), params.optString("on", "true").toBoolean(),
                params.optString("value", ""), kind)
                else false to "专家模式未开启，无法切换系统开关（需 root/Shizuku 提权）"
            "reboot_to" -> return if (expertOn) GeekSkills.rebootTo(kind, params.optString("target", "recovery"))
                else false to "专家模式未开启，无法重启到 recovery/bootloader"
            // v0.9.0 ADB 通道 (无障碍不可用时的替代控制): 需专家模式 (root/Shizuku)
            "adb_tap" -> {
                if (!expertOn) return false to "专家模式未开启，无法使用 ADB 通道（需 root/Shizuku）"
                val xr = params.optString("x", "").trim()
                val yr = params.optString("y", "").trim()
                val xi = xr.toIntOrNull(); val yi = yr.toIntOrNull()
                return if (xi != null && yi != null) AdbSkills.tap(kind, xi, yi)
                else if (xr.isNotEmpty() && yr.isNotEmpty() && xr == yr) AdbSkills.tapTarget(this, kind, xr)
                else AdbSkills.tapTarget(this, kind, if (yr.isEmpty()) xr else "$xr $yr")
            }
            "adb_swipe" -> {
                if (!expertOn) return false to "专家模式未开启，无法使用 ADB 通道（需 root/Shizuku）"
                return AdbSkills.swipe(this, kind,
                    params.optString("direction", "up"),
                    params.optString("x1", "").toIntOrNull() ?: -1,
                    params.optString("y1", "").toIntOrNull() ?: -1,
                    params.optString("x2", "").toIntOrNull() ?: -1,
                    params.optString("y2", "").toIntOrNull() ?: -1,
                    params.optString("ms", "").toIntOrNull() ?: 300)
            }
            "adb_text" -> return if (expertOn) AdbSkills.text(kind, params.optString("text", ""))
                else false to "专家模式未开启，无法使用 ADB 通道（需 root/Shizuku）"
            "adb_key" -> return if (expertOn) AdbSkills.key(kind, params.optString("key", ""))
                else false to "专家模式未开启，无法使用 ADB 通道（需 root/Shizuku）"
            "adb_open" -> return if (expertOn) AdbSkills.openApp(this, kind, params.optString("name", ""))
                else false to "专家模式未开启，无法使用 ADB 通道（需 root/Shizuku）"
            "adb_dump" -> return if (expertOn) AdbSkills.dumpUi(kind)
                else false to "专家模式未开启，无法使用 ADB 通道（需 root/Shizuku）"
        }

        // v0.10.0 控制通道偏好: 自动 = 无障碍优先, 不可用/失败时自动回退 ADB (root/Shizuku)
        val ctrlPref = ControlCenter.pref(this)
        val allowAdb = ctrlPref != ControlPref.A11Y
        val preferAdb = allowAdb && (ctrlPref == ControlPref.ADB || svc == null)

        return when (action) {
            "ui_dump" -> when {
                preferAdb && expertOn -> Privileged.dumpUi(kind)
                svc != null -> {
                    val r = svc.dumpUi()
                    if (r.first || !(allowAdb && expertOn)) r
                    else Privileged.dumpUi(kind).let { p ->
                        if (p.first) p else false to "${r.second}；${kind.label} 提权回退也失败：${p.second}"
                    }
                }
                allowAdb && expertOn -> Privileged.dumpUi(kind)
                else -> false to "操作服务未开启，无法读取屏幕（开启专家模式后可用 root/Shizuku 的 ADB 通道）"
            }
            "screenshot" -> {
                if (preferAdb && expertOn) {
                    val (f, msg) = Privileged.screenshot(kind)
                    if (f != null) { lastShotPath = f.absolutePath; true to msg } else false to msg
                } else {
                    val a11yRes = if (svc != null) svc.screenshot() else null
                    if (a11yRes != null && a11yRes.first) {
                        lastShotPath = svc?.lastScreenshotPath
                        a11yRes
                    } else if (allowAdb && expertOn) {
                        // 无障碍不可用或截屏失败: 自动改用 ADB/提权截屏
                        val (f, msg) = Privileged.screenshot(kind)
                        if (f != null) { lastShotPath = f.absolutePath; true to msg }
                        else if (a11yRes != null) false to "${a11yRes.second}；提权截屏也失败：$msg"
                        else false to msg
                    } else {
                        a11yRes ?: (false to "操作服务未开启，无法截屏（开启专家模式后可用 root/Shizuku 提权截屏）")
                    }
                }
            }
            "tap" -> {
                val target = params.optString("target", "")
                when {
                    target.isEmpty() -> false to "缺少点击目标"
                    preferAdb && expertOn -> AdbSkills.tapTarget(this, kind, target)
                    svc != null -> {
                        val r = svc.tap(target)
                        if (r.first || !(allowAdb && expertOn)) r
                        else AdbSkills.tapTarget(this, kind, target).let { p ->
                            if (p.first) p else false to "${r.second}；ADB 回退也失败：${p.second}"
                        }
                    }
                    allowAdb && expertOn -> AdbSkills.tapTarget(this, kind, target)
                    else -> false to "操作服务未开启，无法对手机执行动作（可开启专家模式用 ADB 通道）"
                }
            }
            "input_text" -> {
                val text = params.optString("text", "")
                when {
                    text.isEmpty() -> false to "缺少输入文本"
                    preferAdb && expertOn -> AdbSkills.text(kind, text)
                    svc != null -> {
                        val r = svc.inputText(text)
                        if (r.first || !(allowAdb && expertOn)) r
                        else AdbSkills.text(kind, text).let { p ->
                            if (p.first) p else false to "${r.second}；ADB 回退也失败：${p.second}"
                        }
                    }
                    allowAdb && expertOn -> AdbSkills.text(kind, text)
                    else -> false to "输入文字需要无障碍服务或专家模式（ADB 通道）"
                }
            }
            "launch_app" -> {
                val pkg = params.optString("package", "")
                when {
                    pkg.isEmpty() -> false to "缺少包名"
                    (preferAdb || svc == null) && allowAdb && expertOn -> Privileged.launchApp(kind, pkg)
                    svc != null -> {
                        val r = svc.launchApp(pkg)
                        if (r.first || !(allowAdb && expertOn)) r else Privileged.launchApp(kind, pkg)
                    }
                    else -> false to "操作服务未开启，无法启动应用"
                }
            }
            "swipe" -> {
                val dir = params.optString("direction", "up")
                when {
                    preferAdb && expertOn -> AdbSkills.swipe(this, kind, dir, -1, -1, -1, -1, 300)
                    svc != null -> {
                        val r = svc.swipe(dir)
                        if (r.first || !(allowAdb && expertOn)) r
                        else AdbSkills.swipe(this, kind, dir, -1, -1, -1, -1, 300)
                    }
                    allowAdb && expertOn -> AdbSkills.swipe(this, kind, dir, -1, -1, -1, -1, 300)
                    else -> false to "滑动需要无障碍服务或专家模式（ADB 通道）"
                }
            }
            else -> false to "该动作尚未接入真实执行: $action"
        }
    }

    /** 跳转到系统无障碍设置页, 让用户手动开启本 App 的服务. */
    private fun openAccessibilitySettings() {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (_: Exception) {
            try {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                intent.data = Uri.parse("package:$packageName")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } catch (_: Exception) {
                addBot("打不开系统设置，请手动到 设置 → 无障碍 里找到氢Claw 并开启。", "提示")
            }
        }
    }

    /* ==================== 工具 ==================== */

    private fun dp(v: Int): Int = when (v) {
        MATCH_PARENT, WRAP_CONTENT -> v   // 防御：绝不缩放布局哨兵值
        else -> (v * resources.displayMetrics.density).toInt()
    }

    private fun readMemAvailableMb(): Int = try {
        java.io.RandomAccessFile("/proc/meminfo", "r").use { f ->
            var line: String?
            while (f.readLine().also { line = it } != null) {
                if (line!!.startsWith("MemAvailable:")) {
                    val kb = line!!.substringAfter(":").trim().split(" ")[0].toLongOrNull() ?: 0L
                    return@use (kb / 1024).toInt()
                }
            }
            0
        }
    } catch (_: Exception) { 0 }

    /** 真实 SoC 型号 (原来误用 Build.HARDWARE + Build.MODEL, 那是机型代号不是芯片). */
    private fun readSoc(): String = try { GpuPlan.socModel() } catch (_: Throwable) { "${android.os.Build.HARDWARE} (${android.os.Build.MODEL})" }
}

/** 把横向按钮列表包进 HorizontalScrollView. */
private object HorizontalScrollHelper {
    fun wrap(ctx: android.content.Context, child: View): View =
        android.widget.HorizontalScrollView(ctx).apply { addView(child) }
}


