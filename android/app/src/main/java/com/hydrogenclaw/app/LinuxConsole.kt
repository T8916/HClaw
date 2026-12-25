package com.hydrogenclaw.app

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 嵌入式 Linux 控制台 (v0.20.0).
 *
 * 跑在 [ProotSandbox] 的 Alpine rootfs 内，不是宿主 Android shell：
 *  - 只读诊断/极客 shell 仍由 `GeekSkills` 的宿主白名单管控，绝不开放任意宿主命令；
 *  - 这里的命令只作用于应用私有 rootfs，且 [ProotSandbox.console] 会拦截挂载/提权/宿主路径。
 * 既有独立全屏入口，也能嵌进主界面的上下分屏里。
 */
class LinuxConsoleView(
    ctx: Context,
    private val onSplitToggle: (() -> Unit)? = null,
    private val onClose: (() -> Unit)? = null,
    private val embedded: Boolean = false,
) : LinearLayout(ctx) {

    private val out = TextView(ctx).apply {
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTextColor(HclawTheme.c("#111827"))
        setPadding(dp(12), dp(8), dp(12), dp(16))
        setLineSpacing(dp(2).toFloat(), 1f)
        isFocusable = true
    }
    private val scroll = ScrollView(ctx).apply { addView(out) }
    private val entry = EditText(ctx).apply {
        hint = "输入 Linux 命令（如 uname -a）"
        textSize = 13f
        typeface = Typeface.MONOSPACE
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setTextColor(HclawTheme.c("#111827"))
        setHintTextColor(HclawTheme.c("#94A3B8"))
        background = rounded(HclawTheme.c("#F1F5F9"), 10, HclawTheme.c("#E5E7EB"))
        setPadding(dp(10), dp(8), dp(10), dp(8))
        minHeight = dp(40)
    }
    private var cwd = "/root"
    private val history = ArrayList<String>()
    private var histIdx = -1
    private var running = false

    init {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(HclawTheme.c("#F7F8FA"))
        addView(buildHeader(), LinearLayout.LayoutParams(mp(), wc()))
        addView(View(ctx).apply { setBackgroundColor(HclawTheme.c("#E5E7EB")) },
            LinearLayout.LayoutParams(mp(), dp(1)))
        addView(buildQuickRow(), LinearLayout.LayoutParams(mp(), wc()))
        val st = ProotSandbox.status(ctx)
        if (!st.rootfsReady) {
            val installRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(8), dp(4), dp(8), dp(4))
                addView(Button(context).apply {
                    text = "安装内置 Alpine rootfs（离线）"
                    textSize = 11f
                    isAllCaps = false
                    setTextColor(android.graphics.Color.WHITE)
                    background = rounded(HclawTheme.c("#4F46E5"), 10)
                    setOnClickListener { installRootfs(this) }
                    layoutParams = LinearLayout.LayoutParams(mp(), wc())
                })
            }
            addView(installRow, LinearLayout.LayoutParams(mp(), wc()))
        }
        addView(scroll, LinearLayout.LayoutParams(mp(), 0, 1f))
        addView(buildInputRow(), LinearLayout.LayoutParams(mp(), wc()))

        appendLine("氢Claw 嵌入式 Linux 控制台", true)
        appendLine("rootfs：${if (st.rootfsReady) "就绪" else "未安装"} · proot：${st.binSource} · cwd=$cwd")
        appendLine("沙盒边界：命令仅作用于应用私有 Alpine rootfs，禁止访问宿主目录/挂载/提权。")
        if (!st.rootfsReady || st.bin == null) {
            appendLine("提示：${st.note}")
        } else {
            post { execute("uname -a; id; cat /etc/os-release | head -n 2") }
        }
    }

    /** 从 APK 内置 asset 离线解包 Alpine rootfs，装完自动跑一次探针。 */
    private fun installRootfs(btn: Button) {
        btn.isEnabled = false
        btn.text = "正在解包内置 rootfs…"
        appendLine("[安装] 正在从 APK 内置镜像解包 Alpine rootfs…")
        Thread {
            val res = try {
                ProotInstaller.install(context.applicationContext) { p -> post { appendLine("[安装] $p") } }
            } catch (t: Throwable) {
                false to "安装异常：${t.javaClass.simpleName}: ${t.message}"
            }
            post {
                btn.isEnabled = true
                (btn.parent as? View)?.visibility = View.GONE
                appendLine("[安装] ${if (res.first) "完成 ✓" else "失败 ✗"} ${res.second}")
                if (res.first) execute("uname -a; id; cat /etc/os-release | head -n 2")
            }
        }.start()
    }

    private fun mp() = android.view.ViewGroup.LayoutParams.MATCH_PARENT
    private fun wc() = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun rounded(bg: Int, r: Int, stroke: Int? = null) = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        cornerRadius = dp(r).toFloat()
        setColor(bg)
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun buildHeader(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(HclawTheme.c("#FFFFFF"))
        setPadding(dp(10), dp(8), dp(10), dp(8))
        addView(TextView(context).apply {
            text = "Linux 控制台"
            textSize = 14f
            setTextColor(HclawTheme.c("#111827"))
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, wc(), 1f)
        })
        onSplitToggle?.let { cb ->
            addView(Button(context).apply {
                text = if (embedded) "全屏" else "分屏"
                textSize = 11f
                isAllCaps = false
                setTextColor(HclawTheme.c("#4F46E5"))
                background = rounded(HclawTheme.c("#EEF2FF"), 10, HclawTheme.c("#C7D2FE"))
                setOnClickListener { cb() }
            })
        }
        onClose?.let { cb ->
            addView(Button(context).apply {
                text = "关闭"
                textSize = 11f
                isAllCaps = false
                setTextColor(HclawTheme.c("#475569"))
                background = rounded(HclawTheme.c("#F1F5F9"), 10, HclawTheme.c("#E5E7EB"))
                setOnClickListener { cb() }
            })
        }
    }

    private fun buildQuickRow(): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        listOf("uname -a", "ls -la", "ps aux", "df -h", "adb devices", "apk info | head", "clear").forEach { cmd ->
            row.addView(TextView(context).apply {
                text = cmd
                textSize = 10.5f
                setTextColor(HclawTheme.c("#4F46E5"))
                background = rounded(HclawTheme.c("#EEF2FF"), 8, HclawTheme.c("#C7D2FE"))
                setPadding(dp(7), dp(4), dp(7), dp(4))
                isClickable = true
                setOnClickListener { execute(cmd) }
                layoutParams = LinearLayout.LayoutParams(wc(), wc()).apply { rightMargin = dp(5) }
            })
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(HorizontalScrollView(context).apply { addView(row) },
                LinearLayout.LayoutParams(0, wc(), 1f))
        }
    }

    private fun buildInputRow(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(HclawTheme.c("#FFFFFF"))
        setPadding(dp(8), dp(6), dp(8), dp(8))
        addView(TextView(context).apply {
            text = "$"
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextColor(HclawTheme.c("#059669"))
            setPadding(dp(4), 0, dp(6), 0)
        })
        entry.setOnEditorActionListener { _, _, event ->
            if (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                submit(); true
            } else false
        }
        entry.setOnKeyListener { _, code, event ->
            if (event.action == KeyEvent.ACTION_DOWN && (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN)) {
                if (history.isNotEmpty()) {
                    histIdx = when (code) {
                        KeyEvent.KEYCODE_DPAD_UP -> (histIdx + 1).coerceAtMost(history.size - 1)
                        else -> (histIdx - 1).coerceAtLeast(-1)
                    }
                    entry.setText(if (histIdx < 0) "" else history[history.size - 1 - histIdx])
                    entry.setSelection(entry.length())
                }
                true
            } else false
        }
        addView(entry, LinearLayout.LayoutParams(0, wc(), 1f))
        addView(Button(context).apply {
            text = "执行"
            textSize = 12f
            isAllCaps = false
            setTextColor(android.graphics.Color.WHITE)
            background = rounded(HclawTheme.c("#4F46E5"), 10)
            setOnClickListener { submit() }
            layoutParams = LinearLayout.LayoutParams(wc(), wc()).apply { leftMargin = dp(6) }
        })
    }

    private fun submit() {
        val cmd = entry.text.toString().trim()
        entry.setText("")
        if (cmd.isNotEmpty()) execute(cmd)
    }

    private fun appendLine(s: String, bold: Boolean = false) {
        val cur = out.text.toString()
        out.text = (if (cur.isEmpty()) "" else cur + "\n") + s
        out.typeface = if (bold) Typeface.MONOSPACE else Typeface.MONOSPACE
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** 在后台线程执行 guest 命令，避免长命令卡住 UI。 */
    fun execute(cmd: String) {
        if (running) { appendLine("[上一条命令仍在执行，请稍候]"); return }
        when (cmd) {
            "clear" -> { out.text = ""; return }
            "exit" -> { onClose?.invoke() ?: appendLine("在分屏中请用「关闭分屏」退出"); return }
            "help" -> {
                appendLine("可用：任意 Alpine coreutils / busybox / apk / adb 命令；支持管道与重定向。")
                appendLine("内置：clear、exit、help；↑/↓ 翻历史。禁止访问宿主目录、挂载与提权。")
                return
            }
        }
        history.add(cmd)
        if (history.size > 60) history.removeAt(0)
        histIdx = -1
        appendLine("$ $cmd")
        running = true
        Thread {
            val res = try {
                ProotSandbox.console(context.applicationContext, cmd, cwd)
            } catch (t: Throwable) {
                Triple("执行异常：${t.javaClass.simpleName}: ${t.message}", cwd, false)
            }
            post {
                running = false
                cwd = res.second
                if (res.third) appendLine(res.first)
                else {
                    if (res.first.isNotEmpty()) appendLine(res.first)
                    appendLine("[$cwd]")
                }
            }
        }.start()
    }
}
