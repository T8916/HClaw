package com.hydrogenclaw.app

/** 工具 schema — Kotlin 镜像, 对齐 Python 版 hclaw/tools.py. */

enum class Risk(val value: String) {
    READ_ONLY("read_only"), WRITE("write"), DANGEROUS("dangerous"), FORBIDDEN("forbidden")
}

data class Param(
    val name: String,
    val type: String,
    val description: String,
    val required: Boolean = true,
    val choices: List<String> = emptyList(),
)

data class Action(
    val name: String,
    val description: String,
    val risk: Risk,
    val params: List<Param> = emptyList(),
    val core: Boolean = true,
    /** true = 专家模式 (root/Shizuku 提权) 下才开放; 默认关闭时网关直接拒绝 */
    val expert: Boolean = false,
)

class ToolRegistry(actions: List<Action>? = null) {
    private val actions: Map<String, Action> = (actions ?: defaultActions()).associateBy { it.name }

    fun get(name: String): Action? = actions[name]
    fun names(): List<String> = actions.keys.toList()
    /** 当前模式下模型可见的全部工具名 (不含 done/reply 终结符). */
    fun visibleNames(includeExpert: Boolean = false): List<String> =
        actions.filter { (k, a) -> k != "done" && (includeExpert || !a.expert) }.map { it.key }

    /** 当前模式下模型可见的完整工具表 (v0.25.0: 无内置规则、无粗筛、无 more_tools 二级展开). */
    fun visiblePrompt(includeExpert: Boolean = false): String = buildString {
        appendLine("可用工具 (输出 JSON 调用, 一次一个):")
        visibleNames(includeExpert).forEach { n ->
            val a = actions[n]!!
            val params = a.params.joinToString(", ") { "${it.name}:${it.type}" }.ifEmpty { "无参数" }
            appendLine("- ${a.name}($params) - ${a.description}")
        }
    }

    companion object {
        fun defaultActions(): List<Action> = listOf(
            // 日常对话 (v0.2.0): 不需要操作手机时直接回话, 不弹确认、不碰设备
            Action("reply", "日常对话/闲聊/问候/回答问题: 直接对用户说话 (不操作手机)", Risk.READ_ONLY,
                listOf(Param("text", "string", "要对用户说的话")), core = true),
            // 本机信息 (v0.3.0): 只读, 直接放行. 型号/系统/芯片/CPU/内存/存储/屏幕/电池/网络
            // 既注入 prompt (模型可直接 reply 据实回答), 也作为只读工具: 「看看本机信息」这类命令直接查.
            Action("device_info", "查看本机信息 (型号/系统/芯片/内存/存储/屏幕/电池/网络)", Risk.READ_ONLY),
            // 互联网能力 (v0.4.0): 给模型联网权限, 只读. 由网关的联网开关控制 (可在工程模式关闭)
            Action("web_search", "联网搜索: 通过互联网查最新信息/新闻/资料 (返回标题+链接+摘要)", Risk.READ_ONLY,
                listOf(Param("query", "string", "搜索关键词"))),
            Action("fetch_url", "读取指定网页的标题与正文摘要 (http/https)", Risk.READ_ONLY,
                listOf(Param("url", "string", "网页地址，如 https://example.com"))),
            // 技能 (v0.5.0): 结构化只读能力, 比联网搜索抄摘要更准更快
            Action("weather", "查城市天气: 实时天气 + 未来 3 天预报 (数据来自 Open-Meteo, 不要用 web_search 查天气)", Risk.READ_ONLY,
                listOf(Param("city", "string", "城市名，如 北京 / 上海；不知道可留空默认北京", required = false))),
            Action("list_apps", "列出手机里已安装/可打开的应用 (软件列表; 用户问手机有什么软件/应用时用)", Risk.READ_ONLY),
            Action("ui_dump", "读取当前界面控件树", Risk.READ_ONLY),
            Action("screenshot", "截取当前屏幕", Risk.READ_ONLY),
            Action("read_file", "读取文本文件内容（工作目录 filesDir 相对路径，或专家模式下 /sdcard/Download/...）", Risk.READ_ONLY,
                listOf(Param("path", "string", "相对文件名如 note.txt，或 /sdcard/Download/note.txt"))),
            Action("list_dir", "列出目录里的文件与大小（留空为工作目录；专家模式可读 /sdcard/Download）", Risk.READ_ONLY,
                listOf(Param("path", "string", "目录路径，留空为工作目录", required = false))),
            Action("find_file", "按文件名关键词查找文件（工作目录或专家模式下的下载目录）", Risk.READ_ONLY,
                listOf(Param("query", "string", "文件名关键词"),
                    Param("path", "string", "起始目录，留空为工作目录", required = false))),
            Action("write_file", "写入文本文件到工作目录（filesDir，逐次确认；下载目录只读）", Risk.WRITE,
                listOf(Param("path", "string", "工作目录内相对文件名，如 note.txt"),
                    Param("text", "string", "要写入的文本内容"),
                    Param("append", "string", "true 追加 / false 覆盖，默认 false", required = false))),
            Action("copy_file", "复制工作目录内的文件到另一个相对路径（逐次确认；不支持跨目录）", Risk.WRITE,
                listOf(Param("from", "string", "源文件相对路径"), Param("to", "string", "目标文件相对路径"))),
            Action("read_notification", "读取最近收到的系统通知（标题/内容/应用包名，来自无障碍通知事件）", Risk.READ_ONLY,
                listOf(Param("limit", "string", "条数 1~30，默认 10", required = false))),
            Action("tap", "点击屏幕坐标或控件", Risk.WRITE,
                listOf(Param("target", "string", "控件文本或 x,y 坐标"))),
            Action("input_text", "向当前焦点输入框输入文本", Risk.WRITE,
                listOf(Param("text", "string", "要输入的文本"))),
            Action("launch_app", "启动指定包名应用", Risk.WRITE,
                listOf(Param("package", "string", "应用包名"))),
            Action("swipe", "滑动屏幕", Risk.WRITE,
                listOf(Param("direction", "enum", "滑动方向",
                    choices = listOf("up", "down", "left", "right"))), core = false),
            // ---- 专家模式 (root / Shizuku 提权) 专用: 默认关闭时网关直接拒绝 ----
            Action("set_setting", "修改系统设置项 (专家模式, 仅白名单项)", Risk.WRITE,
                listOf(Param("key", "string", "设置项"), Param("value", "string", "目标值")),
                core = false, expert = true),
            Action("press_key", "按下系统按键 (专家模式)", Risk.WRITE,
                listOf(Param("key", "enum", "系统按键",
                    choices = listOf("home", "back", "recents", "enter"))),
                core = true, expert = true),
            Action("force_stop", "强行停止应用 (专家模式)", Risk.WRITE,
                listOf(Param("package", "string", "应用包名")), core = false, expert = true),
            Action("install_apk", "静默安装 APK (专家模式, root/Shizuku): 用户要安装/装个/装上应用或 APK 时用；" +
                "path 支持 /sdcard/.../xx.apk 本地路径、https://.../xx.apk 下载链接、或文件名关键词(自动在下载目录找)", Risk.WRITE,
                listOf(Param("path", "string", "APK 路径 / 下载链接 / 文件名关键词")), core = true, expert = true),
            // ---- 手机场景工具 ----
            Action("calc", "精确计算算术表达式（加减乘除/括号/幂）；把中文「乘以/加/减/除以」转成 * + - / 并把完整算式放进 expr，算数用它，不要自己心算", Risk.READ_ONLY,
                listOf(Param("expr", "string", "完整算式，如 (12+3)*4；中文「128 乘以 456 再加 789」写成 128*456+789")), core = false),
            Action("date_time", "查当前日期/时间/星期；问现在几点/今天几号/星期几时用", Risk.READ_ONLY,
                listOf(Param("what", "string", "要查什么", required = false)), core = false),
            Action("battery", "查手机电量/充电状态/电池温度", Risk.READ_ONLY, core = false),
            Action("copy_text", "把指定文本复制到剪贴板", Risk.READ_ONLY,
                listOf(Param("text", "string", "要复制的内容")), core = false),
            Action("open_app", "按应用名称打开手机上的应用（不用包名）；说打开微信/相机/设置时用", Risk.READ_ONLY,
                listOf(Param("name", "string", "应用名称或包名")), core = false),
            Action("open_settings_page", "打开系统设置里的某个页面（开发者选项/WLAN/蓝牙/显示/电池/关于手机/无障碍…）", Risk.READ_ONLY,
                listOf(Param("page", "string", "设置页 key：developer/wifi/bluetooth/sound/display/battery/storage/location/accessibility/about/apps/language/datetime/network/security/home")), core = false),
            Action("random", "随机数/掷骰子/抽签", Risk.READ_ONLY,
                listOf(Param("spec", "string", "如 1-6 或 1到100", required = false)), core = false),
            Action("stop_app", "按应用名称强行停止应用（专家模式）", Risk.WRITE,
                listOf(Param("name", "string", "应用名称或包名")), core = false, expert = true),
            Action("system_switch", "系统开关（专家模式）：WiFi/蓝牙/GPS/亮度", Risk.WRITE,
                listOf(Param("key", "enum", "开关项", choices = listOf("wifi", "bluetooth", "gps", "brightness")),
                    Param("on", "string", "true 开启 / false 关闭", required = false),
                    Param("value", "string", "亮度 0~255，仅 brightness 需要", required = false)),
                core = false, expert = true),
            // ---- 极客诊断工具 (仅专家模式) ----
            Action("device_probe", "一键体检: 型号/系统/芯片/内存/存储/电池/温度/网络/提权状态 汇总 (无需提权即可跑)", Risk.READ_ONLY, core = false),
            Action("perf_info", "性能状态: CPU 型号/核心频率/governor + GPU 频率/负载 + 温控 (读 sysfs)", Risk.READ_ONLY, core = false),
            Action("flash_info", "刷机信息: bootloader 锁状态/A-B 槽位/当前槽/分区布局 (专家模式, 只读)", Risk.READ_ONLY, core = false, expert = true),
            Action("battery_health", "电池健康: 健康度/循环次数/电压/温度 (专家模式, 只读 sysfs)", Risk.READ_ONLY, core = false, expert = true),
            Action("proc_top", "进程占用排名: CPU/内存 top N (专家模式, 只读)", Risk.READ_ONLY, core = false, expert = true),
            Action("logcat", "抓取最近 error/warning 日志 (专家模式, 只读)", Risk.READ_ONLY,
                listOf(Param("lines", "string", "抓多少行 20~300，默认 80", required = false)), core = false, expert = true),
            Action("run_shell", "白名单只读 shell 查询: getprop/dumpsys/wm/df/free/pm list 及工作目录、/sdcard/Download 下的只读 ls/cat/find/wc/head/tail (专家模式, 仅放行只读命令)", Risk.READ_ONLY,
                listOf(Param("cmd", "string", "白名单内的只读命令，如 getprop ro.boot.slot_suffix、ls /sdcard/Download")), core = false, expert = true),
            Action("reboot_to", "重启到 recovery / bootloader / fastboot (专家模式, 危险操作需强确认)", Risk.DANGEROUS,
                listOf(Param("target", "enum", "重启目标", choices = listOf("recovery", "bootloader"))), core = false, expert = true),
            // ---- ADB 通道工具 (无障碍不可用时的替代控制, 需专家模式) ----
            Action("adb_tap", "ADB 通道点击: 坐标或控件文本 (等价 input tap / uiautomator 定位; 专家模式)", Risk.WRITE,
                listOf(Param("x", "string", "X 坐标或控件文本（按文本点击时只填 x，留空 y）", required = false), Param("y", "string", "Y 坐标（与 x 同为数字时按坐标点击）", required = false)), core = false, expert = true),
            Action("adb_swipe", "ADB 通道滑动: 方向或坐标 (等价 input swipe; 专家模式)", Risk.WRITE,
                listOf(Param("direction", "enum", "方向", required = false, choices = listOf("up", "down", "left", "right")),
                    Param("x1", "string", "起点 X", required = false), Param("y1", "string", "起点 Y", required = false),
                    Param("x2", "string", "终点 X", required = false), Param("y2", "string", "终点 Y", required = false),
                    Param("ms", "string", "时长毫秒 100~2000", required = false)), core = false, expert = true),
            Action("adb_text", "ADB 通道输入 ASCII 文字 (等价 input text; 专家模式)", Risk.WRITE,
                listOf(Param("text", "string", "要输入的文字 (仅 ASCII)")), core = false, expert = true),
            Action("adb_key", "ADB 通道按键: 返回/桌面/最近任务/回车/电源/音量等 (等价 input keyevent; 专家模式)", Risk.WRITE,
                listOf(Param("key", "string", "按键名或 keycode 1~300")), core = false, expert = true),
            Action("adb_open", "ADB 通道按应用名/包名启动应用 (等价 monkey/am start; 专家模式)", Risk.WRITE,
                listOf(Param("name", "string", "应用名或包名")), core = false, expert = true),
            Action("adb_dump", "ADB 通道读取当前界面控件树 (等价 uiautomator dump; 专家模式, 不依赖无障碍)", Risk.READ_ONLY, core = false, expert = true),
            // ---- v0.10.0 术语解释与控制通道 ----
            Action("channel_info", "控制通道状态: 无障碍 / root / Shizuku / ADB 是否可用与优先设置", Risk.READ_ONLY, core = false),
            Action("channel_test", "控制通道自检: 实测 无障碍 / root / Shizuku / ADB 连通性", Risk.READ_ONLY, core = false),
            Action("open_control_panel", "打开控制通道中心界面 (选择/测试/使用 无障碍·root·Shizuku·ADB)", Risk.READ_ONLY, core = false),
            // ---- 硬件审计 / ONNX 实验后端（CPU 执行） ----
            Action("npu_status", "NPU 状态: 芯片 NPU 单元 / NNAPI 驱动 / ONNX 运行时与 NNAPI EP / 当前后端 / 已装 ONNX 档位", Risk.READ_ONLY, core = false),
            Action("onnx_list", "列出 ONNX 模型仓库（13 档，与 GGUF 分开）与每档安装状态", Risk.READ_ONLY, core = false),
            Action("onnx_download", "下载一档 ONNX 模型（hf-mirror，可续传，按精确字节校验）", Risk.WRITE,
                listOf(Param("id", "string", "档位 id 或关键词，如 qwen2.5-0.5b", required = false)), core = false),
            Action("onnx_use", "切换推理后端到 ONNX（可选 NNAPI 下沉）并指定档位", Risk.WRITE,
                listOf(Param("id", "string", "档位 id 或关键词", required = false)), core = false),
            Action("onnx_bench", "ONNX 基准测试: 同一档位跑 CPU 与 NNAPI，输出 tok/s 对比", Risk.READ_ONLY,
                listOf(Param("id", "string", "档位 id 或关键词", required = false)), core = false),
            // 多步任务终结符: 只在多步链路里由 MainActivity 拦截处理, 不进网关
            Action("done", "任务已完成，结束多步任务并给出简短总结", Risk.READ_ONLY,
                listOf(Param("summary", "string", "给用户的简短总结")), core = false),
        )
    }
}

/**
 * GBNF 严格版: 只约束 action 名, params 用自由 JSON (对齐 Python make_strict_grammar).
 *
 * 坑: GBNF 里 "action" 只匹配裸的六个字符; 要匹配 JSON 字符串(带双引号)
 * 必须写成 "\"action\"". 之前漏了转义, grammar 实际允许模型输出 { action: tap }
 * 这种非严格 JSON.
 */
fun makeStrictGrammar(names: List<String>): String {
    fun kq(s: String) = "\"\\\"$s\\\"\""
    val alts = names.joinToString(" | ") { kq(it) }
    return buildString {
        // v0.21.0: 限制连续空白长度 (最多 3 个), 防止 GBNF 下小模型陷入空格循环耗尽 max_tokens
        appendLine("ws ::= [ \\t\\n]? [ \\t\\n]? [ \\t\\n]?")
        appendLine("string-val ::= \"\\\"\" ( [^\"\\\\] | \"\\\\\" . )* \"\\\"\"")
        appendLine("action-name ::= $alts")
        appendLine("root ::= \"{\" ws ${kq("action")} ws \":\" ws action-name ws \",\" ws ${kq("params")} ws \":\" ws object ws \"}\"")
        appendLine("object ::= \"{\" ws ( member ( ws \",\" ws member )* )? ws \"}\"")
        appendLine("member ::= string-val ws \":\" ws value")
        appendLine("value ::= string-val | number | \"true\" | \"false\" | \"null\" | object | array")
        appendLine("number ::= (\"-\")? [0-9]+ (\".\" [0-9]+)?")
        appendLine("array ::= \"[\" ws ( value ( ws \",\" ws value )* )? ws \"]\"")
    }
}

/**
 * 多步任务后续步的 grammar: 在严格版之上把 done 的 params 锁成只有 {"summary": string}.
 *
 * 踩坑: 0.5B 小模型会输出 {"action":"done","params":{"summary":"...","tool":"press_key","params":{...}}}
 * —— 想在 done 里夹带下一个动作, 严格 JSON 语法允许这样嵌套, 结果动作没执行就判定完成.
 * 约束解码层面锁死 done 的参数结构, 模型只能在「done(仅 summary)」和「下一个工具调用」里二选一.
 */
fun makeNextStepGrammar(names: List<String>): String {
    fun kq(s: String) = "\"\\\"$s\\\"\""
    val tools = names.filter { it != "done" }
    val alts = tools.joinToString(" | ") { kq(it) }
    return buildString {
        // v0.21.0: 限制连续空白长度 (最多 3 个), 防止 GBNF 下小模型陷入空格循环耗尽 max_tokens
        appendLine("ws ::= [ \\t\\n]? [ \\t\\n]? [ \\t\\n]?")
        appendLine("string-val ::= \"\\\"\" ( [^\"\\\\] | \"\\\\\" . )* \"\\\"\"")
        appendLine("action-name ::= $alts")
        appendLine("done-obj ::= \"{\" ws ${kq("summary")} ws \":\" ws string-val ws \"}\"")
        appendLine("tool-call ::= action-name ws \",\" ws ${kq("params")} ws \":\" ws object")
        appendLine("done-call ::= ${kq("done")} ws \",\" ws ${kq("params")} ws \":\" ws done-obj")
        appendLine("root ::= \"{\" ws ${kq("action")} ws \":\" ws ( done-call | tool-call ) ws \"}\"")
        appendLine("object ::= \"{\" ws ( member ( ws \",\" ws member )* )? ws \"}\"")
        appendLine("member ::= string-val ws \":\" ws value")
        appendLine("value ::= string-val | number | \"true\" | \"false\" | \"null\" | object | array")
        appendLine("number ::= (\"-\")? [0-9]+ (\".\" [0-9]+)?")
        appendLine("array ::= \"[\" ws ( value ( ws \",\" ws value )* )? ws \"]\"")
    }
}

/** 按给定工具名生成完整工具表 (v0.25.0 无关键词粗筛、无二级展开). */
fun promptForNames(registry: ToolRegistry, names: List<String>): String = buildString {
    appendLine("可用工具 (输出 JSON 调用, 一次一个):")
    names.filter { it != "done" }.forEach { n ->
        val a = registry.get(n) ?: return@forEach
        val params = a.params.joinToString(", ") { "${it.name}:${it.type}" }.ifEmpty { "无参数" }
        appendLine("- ${a.name}($params) - ${a.description}")
    }
}
