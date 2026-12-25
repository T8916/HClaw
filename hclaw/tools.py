"""工具 schema: 风险分级 + 全量工具表 + GBNF 约束解码.

v0.25.0: 移除内置关键词规则、工具粗筛与 more_tools 二级展开。
模型直接面对当前权限下的全部工具，安全网关（风险分级 / 白名单 / 确认 / 审计）不变。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum
from typing import Any


class Risk(str, Enum):
    READ_ONLY = "read_only"      # 可放开: 截图 / UI dump / 读通知 / 读文件
    WRITE = "write"              # 白名单 + 确认: 点击 / 输入 / 启动 App / 切设置
    DANGEROUS = "dangerous"      # 默认禁止 + 强确认: 发消息 / 拨号 / 支付
    FORBIDDEN = "forbidden"      # 永不提供: 任意 shell / 注入 / 改系统分区


@dataclass
class Param:
    name: str
    type: str                    # "string" / "int" / "bool" / enum 用 "enum"
    description: str
    required: bool = True
    choices: list[str] = field(default_factory=list)


@dataclass
class Action:
    name: str
    description: str
    risk: Risk
    params: list[Param] = field(default_factory=list)
    core: bool = True            # 保留字段以兼容旧调用; v0.25.0 起全量工具都进提示词
    expert: bool = False         # True = 专家模式 (root/Shizuku 提权) 下才开放

    def schema_for_llm(self) -> dict:
        """给 LLM 看的精简 schema (只要它需要的字段)."""
        return {
            "name": self.name,
            "description": self.description,
            "params": [
                {
                    "name": p.name,
                    "type": p.type,
                    "desc": p.description,
                    **({"enum": p.choices} if p.choices else {}),
                }
                for p in self.params
            ],
        }


# ---- 内置工具注册表 -------------------------------------------------------

def _default_actions() -> list[Action]:
    return [
        # 日常对话 (v0.2.0): 不需要操作手机时直接回话, 不弹确认、不碰设备
        Action("reply", "日常对话/闲聊/问候/回答问题: 直接对用户说话 (不操作手机)", Risk.READ_ONLY,
               [Param("text", "string", "要对用户说的话")], core=True),
        # 本机信息 (v0.3.0): 只读, 直接放行. 型号/系统/芯片/内存/存储/屏幕/电池/网络
        # 既注入 system prompt (模型可直接 reply 据实回答), 也作为只读工具 (「看看本机信息」直接查)
        Action("device_info", "查看本机信息 (型号/系统/芯片/内存/存储/屏幕/电池/网络)", Risk.READ_ONLY,
               core=True),
        # 互联网能力 (v0.4.0): 给模型联网权限, 只读. 由网关 internet_enabled 门禁控制 (工程模式可关)
        Action("web_search", "联网搜索: 通过互联网查最新信息/新闻/资料 (返回标题+链接+摘要)", Risk.READ_ONLY,
               [Param("query", "string", "搜索关键词")], core=True),
        Action("fetch_url", "读取指定网页的标题与正文摘要 (http/https)", Risk.READ_ONLY,
               [Param("url", "string", "网页地址，如 https://example.com")], core=True),
        # 技能 (v0.5.0): 结构化只读能力
        Action("weather", "查城市天气: 实时天气 + 未来 3 天预报 (Open-Meteo, 不要用 web_search 查天气)",
               Risk.READ_ONLY, [Param("city", "string", "城市名，如 北京", required=False)], core=True),
        Action("list_apps", "列出手机里已安装/可打开的应用 (问手机有什么软件/应用时用)", Risk.READ_ONLY, core=True),
        Action("ui_dump", "读取当前界面控件树", Risk.READ_ONLY, core=True),
        Action("screenshot", "截取当前屏幕", Risk.READ_ONLY, core=True),
        Action("read_notification", "读取最近收到的系统通知（标题/内容/应用包名）", Risk.READ_ONLY,
               [Param("limit", "string", "条数 1~30，默认 10", required=False)], core=False),
        Action("read_file", "读取文本文件内容（工作目录相对路径，或专家模式下 /sdcard/Download/...）", Risk.READ_ONLY,
               [Param("path", "string", "相对文件名如 note.txt，或 /sdcard/Download/note.txt")], core=True),
        Action("list_dir", "列出目录里的文件与大小（留空为工作目录；专家模式可读 /sdcard/Download）", Risk.READ_ONLY,
               [Param("path", "string", "目录路径，留空为工作目录", required=False)], core=True),
        Action("find_file", "按文件名关键词查找文件（工作目录或专家模式下的下载目录）", Risk.READ_ONLY,
               [Param("query", "string", "文件名关键词"),
                Param("path", "string", "起始目录，留空为工作目录", required=False)], core=True),
        Action("write_file", "写入文本文件到工作目录（逐次确认；下载目录只读）", Risk.WRITE,
               [Param("path", "string", "工作目录内相对文件名，如 note.txt"),
                Param("text", "string", "要写入的文本内容"),
                Param("append", "string", "true 追加 / false 覆盖，默认 false", required=False)], core=True),
        Action("copy_file", "复制工作目录内的文件到另一个相对路径（逐次确认）", Risk.WRITE,
               [Param("from", "string", "源文件相对路径"), Param("to", "string", "目标文件相对路径")], core=True),
        Action("tap", "点击屏幕坐标或控件", Risk.WRITE,
               [Param("target", "string", "控件文本或 x,y 坐标")], core=True),
        Action("input_text", "向当前焦点输入框输入文本", Risk.WRITE,
               [Param("text", "string", "要输入的文本")], core=True),
        Action("launch_app", "启动指定包名应用", Risk.WRITE,
               [Param("package", "string", "应用包名")], core=True),
        Action("swipe", "滑动屏幕", Risk.WRITE,
               [Param("direction", "enum", "滑动方向", choices=["up", "down", "left", "right"])],
               core=False),
        Action("set_setting", "修改系统设置项 (专家模式, 仅白名单项)", Risk.WRITE,
               [Param("key", "string", "设置项"), Param("value", "string", "目标值")],
               core=False, expert=True),
        # ---- 专家模式 (root / Shizuku 提权) 专用: 默认关闭时网关直接拒绝 ----
        Action("press_key", "按下系统按键 (专家模式)", Risk.WRITE,
               [Param("key", "enum", "系统按键", choices=["home", "back", "recents", "enter"])],
               core=True, expert=True),
        Action("force_stop", "强行停止应用 (专家模式)", Risk.WRITE,
               [Param("package", "string", "应用包名")], core=False, expert=True),
        Action("install_apk", "静默安装 APK (专家模式, root/Shizuku): 用户要安装/装个/装上应用或 APK 时用; "
               "path 支持本地 .apk 路径、https 下载链接、或文件名关键词",
               Risk.WRITE, [Param("path", "string", "APK 路径 / 下载链接 / 文件名关键词")],
               core=True, expert=True),
        # ---- 手机场景工具 ----
        Action("calc", "精确计算算术表达式（加减乘除/括号/幂）；把中文「乘以/加/减/除以」转成 * + - / 并把完整算式放进 expr，不要自己心算", Risk.READ_ONLY,
               [Param("expr", "string", "完整算式，如 (12+3)*4；中文「128 乘以 456 再加 789」写成 128*456+789")], core=False),
        Action("date_time", "查当前日期/时间/星期", Risk.READ_ONLY,
               [Param("what", "string", "要查什么", required=False)], core=False),
        Action("battery", "查电量/充电状态", Risk.READ_ONLY, core=False),
        Action("copy_text", "把文本复制到剪贴板", Risk.READ_ONLY,
               [Param("text", "string", "要复制的内容")], core=False),
        Action("open_app", "按应用名称打开应用（不用包名）", Risk.READ_ONLY,
               [Param("name", "string", "应用名称或包名")], core=False),
        Action("random", "随机数/掷骰子/抽签", Risk.READ_ONLY,
               [Param("spec", "string", "如 1-6 或 1到100", required=False)], core=False),
        Action("stop_app", "按应用名称强行停止应用（专家模式）", Risk.WRITE,
               [Param("name", "string", "应用名称或包名")], core=False, expert=True),
        Action("system_switch", "系统开关（专家模式）：WiFi/蓝牙/GPS/亮度", Risk.WRITE,
               [Param("key", "enum", "开关项", choices=["wifi", "bluetooth", "gps", "brightness"]),
                Param("on", "string", "true 开启 / false 关闭", required=False),
                Param("value", "string", "亮度 0~255，仅 brightness 需要", required=False)],
               core=False, expert=True),
        # ---- 极客诊断工具 ----
        Action("device_probe", "一键体检: 型号/系统/芯片/内存/存储/电池/温度/网络汇总 (无需提权)",
               Risk.READ_ONLY, core=False),
        Action("perf_info", "性能状态: CPU 核心频率/governor + GPU 频率/负载 + 温控 (读 sysfs)",
               Risk.READ_ONLY, core=False),
        Action("flash_info", "刷机信息: bootloader 锁状态/A-B 槽位/当前槽/分区布局 (专家模式, 只读)",
               Risk.READ_ONLY, core=False, expert=True),
        Action("battery_health", "电池健康: 健康度/循环次数/电压/温度 (专家模式, 只读 sysfs)",
               Risk.READ_ONLY, core=False, expert=True),
        Action("proc_top", "进程占用排名: CPU/内存 top N (专家模式, 只读)",
               Risk.READ_ONLY, core=False, expert=True),
        Action("logcat", "抓取最近 error/warning 日志 (专家模式, 只读)",
               Risk.READ_ONLY, [Param("lines", "string", "抓多少行 20~300，默认 80", required=False)],
               core=False, expert=True),
        Action("run_shell", "白名单只读 shell 查询: getprop/dumpsys/wm/df/free/pm list 等 (专家模式, 仅只读命令)",
               Risk.READ_ONLY, [Param("cmd", "string", "白名单内的只读命令，如 getprop ro.boot.slot_suffix")],
               core=False, expert=True),
        Action("reboot_to", "重启到 recovery / bootloader / fastboot (专家模式, 危险操作需强确认)",
               Risk.DANGEROUS,
               [Param("target", "enum", "重启目标", choices=["recovery", "bootloader"])],
               core=False, expert=True),
        # ---- ADB 通道工具 (需专家模式) ----
        Action("adb_tap", "ADB 通道点击: 坐标或控件文本 (等价 input tap / uiautomator 定位; 专家模式)",
               Risk.WRITE,
               [Param("x", "string", "X 坐标或控件文本", required=False),
                Param("y", "string", "Y 坐标 (纯文本点击时省略)", required=False)],
               core=False, expert=True),
        Action("adb_swipe", "ADB 通道滑动: 方向或坐标 (等价 input swipe; 专家模式)",
               Risk.WRITE,
               [Param("direction", "enum", "方向", required=False, choices=["up", "down", "left", "right"]),
                Param("x1", "string", "起点 X", required=False), Param("y1", "string", "起点 Y", required=False),
                Param("x2", "string", "终点 X", required=False), Param("y2", "string", "终点 Y", required=False),
                Param("ms", "string", "时长毫秒 100~2000", required=False)],
               core=False, expert=True),
        Action("adb_text", "ADB 通道输入 ASCII 文字 (等价 input text; 专家模式)",
               Risk.WRITE, [Param("text", "string", "要输入的文字 (仅 ASCII)")],
               core=False, expert=True),
        Action("adb_key", "ADB 通道按键: 返回/桌面/最近任务/回车/电源/音量等 (等价 input keyevent; 专家模式)",
               Risk.WRITE, [Param("key", "string", "按键名或 keycode 1~300")],
               core=False, expert=True),
        Action("adb_open", "ADB 通道按应用名/包名启动应用 (等价 monkey/am start; 专家模式)",
               Risk.WRITE, [Param("name", "string", "应用名或包名")],
               core=False, expert=True),
        Action("adb_dump", "ADB 通道读取当前界面控件树 (等价 uiautomator dump; 专家模式, 不依赖无障碍)",
               Risk.READ_ONLY, core=False, expert=True),
        # ---- 控制通道 ----
        Action("channel_info", "控制通道状态: 无障碍 / root / Shizuku / ADB 是否可用与优先设置",
               Risk.READ_ONLY, core=False),
        Action("channel_test", "控制通道自检: 实测 无障碍 / root / Shizuku / ADB 连通性",
               Risk.READ_ONLY, core=False),
        Action("open_control_panel", "打开控制通道中心界面 (选择/测试/使用 无障碍·root·Shizuku·ADB)",
               Risk.READ_ONLY, core=False),
        # 多步任务终结符: 由 Agent 拦截处理, 不进网关
        Action("done", "任务已完成，结束多步任务并给出简短总结", Risk.READ_ONLY,
               [Param("summary", "string", "给用户的简短总结")], core=False),
        # FORBIDDEN 的工具不进注册表 —— 网关对未知 action 一律拒绝
    ]


class ToolRegistry:
    """工具注册表 (v0.25.0 全量暴露, 仅按专家模式过滤)."""

    def __init__(self, actions: list[Action] | None = None):
        self.actions = {a.name: a for a in (actions or _default_actions())}

    def get(self, name: str) -> Action | None:
        return self.actions.get(name)

    def visible_names(self, include_expert: bool = False) -> list[str]:
        return [n for n, a in self.actions.items()
                if n != "done" and (include_expert or not a.expert)]

    def core_prompt(self, include_expert: bool = False) -> str:
        """当前权限下的全量工具表 (专家工具只在专家模式开启后出现)."""
        lines = ["可用工具 (输出 JSON 调用, 一次一个):"]
        for name in self.visible_names(include_expert=include_expert):
            a = self.actions[name]
            params = ", ".join(f"{p.name}:{p.type}" for p in a.params) or "无参数"
            lines.append(f"- {name}({params}) - {a.description}")
        return "\n".join(lines)

    expanded_prompt = core_prompt

    def names(self) -> list[str]:
        return list(self.actions.keys())


# ---- GBNF grammar ---------------------------------------------------------

def _gbfn_escape(s: str) -> str:
    return s.replace("\\", "\\\\").replace('"', '\\"')


def _gbnf_quoted(s: str) -> str:
    """返回匹配「带双引号的 JSON 字符串」的 GBNF 字面量, 例如 action -> "\"action\"".

    坑: GBNF 里 "action" 只匹配裸的 a-c-t-i-o-n 六个字符; 要匹配 JSON 里的
    "action" (含引号) 必须写成 "\"action\"". 之前漏了转义, grammar 实际允许
    模型输出 { action: tap } 这种非严格 JSON.
    """
    return '"\\"' + _gbfn_escape(s) + '\\""'


def build_action_grammar(actions: list[Action]) -> str:
    """从 action schema 生成 GBNF grammar, 强制模型输出合法 JSON.

    grammar 只允许:
      {"action": <合法工具名>, "params": {<该工具的参数>}}
    不合法的工具名 / 字段在解码阶段就被排除, 不依赖模型自觉.
    """
    # 每个工具生成: 参数规则 + 一条完整的 call 分支.
    # 注意 GBNF 里 action 名必须写成字面量, 不能引用变量再做条件匹配 ——
    # 所以把 call 拆成多个分支, 每个分支锁定一个工具名和它的参数结构.
    param_rules: list[str] = []
    call_branches: list[str] = []
    for a in actions:
        safe = a.name.replace("_", "-")
        parts: list[str] = []
        for p in a.params:
            key = _gbnf_quoted(p.name)
            if p.type == "int":
                val = "int-val"
            elif p.type == "bool":
                val = '("true" | "false")'
            elif p.choices:
                # 枚举分支必须加括号, 否则 | 会把整条参数规则劈成多个顶层候选
                val = "(" + " | ".join(_gbnf_quoted(c) for c in p.choices) + ")"
            else:
                val = "string-val"
            part = f'{key} ws ":" ws {val}'
            parts.append(part if p.required else f"({part})?")
        if parts:
            body = ' ws "," ws '.join(parts)
            param_rules.append(f'params-{safe} ::= "{{" ws {body} ws "}}"')
        else:
            param_rules.append(f'params-{safe} ::= "{{" ws "}}"')
        call_branches.append(
            f'"{{" ws {_gbnf_quoted("action")} ws ":" ws {_gbnf_quoted(a.name)} '
            f'ws "," ws {_gbnf_quoted("params")} ws ":" ws params-{safe} ws "}}"'
        )

    grammar = "\n".join([
        "ws ::= [ \\t\\n]? [ \\t\\n]? [ \\t\\n]?",
        'string-val ::= "\\"" ( [^"\\\\] | "\\\\" . )* "\\""',
        "int-val ::= (\"-\")? [0-9]+",
        *param_rules,
        "call ::= " + " | ".join(call_branches),
        "root ::= call",
        "",
    ])
    return grammar


def make_next_step_grammar(names: list[str]) -> str:
    """多步后续步 grammar: done 的 params 锁成只有 {"summary": string}.

    0.5B 小模型会把下一个动作夹带进 done 的 params 里 (严格 JSON 语法允许嵌套),
    导致动作没执行就判定完成; 在约束解码层面锁死参数结构, 模型只能在
    done(仅 summary) 和下一个工具调用之间二选一.
    """
    tools = [n for n in names if n != "done"]
    alts = " | ".join(_gbnf_quoted(n) for n in tools)
    return "\n".join([
        "ws ::= [ \\t\\n]? [ \\t\\n]? [ \\t\\n]?",
        'string-val ::= "\\"" ( [^"\\\\] | "\\\\" . )* "\\""',
        f"action-name ::= {alts}",
        f'done-obj ::= "{{" ws {_gbnf_quoted("summary")} ws ":" ws string-val ws "}}"',
        f'tool-call ::= action-name ws "," ws {_gbnf_quoted("params")} ws ":" ws object',
        f'done-call ::= {_gbnf_quoted("done")} ws "," ws {_gbnf_quoted("params")} ws ":" ws done-obj',
        f'root ::= "{{" ws {_gbnf_quoted("action")} ws ":" ws ( done-call | tool-call ) ws "}}"',
        'object ::= "{" ws ( member ( ws "," ws member )* )? ws "}"',
        'member ::= string-val ws ":" ws value',
        'value ::= string-val | number | "true" | "false" | "null" | object | array',
        'number ::= ("-")? [0-9]+ ("." [0-9]+)?',
        'array ::= "[" ws ( value ( ws "," ws value )* )? ws "]"',
        "",
    ])


def make_strict_grammar(names: list[str]) -> str:
    """更严格但更省 token 的 grammar: 只约束 action 名, params 用自由 JSON.

    当参数结构太复杂 (嵌套对象等) 时, 用这个退化版本 —— 至少保证工具名合法.
    """
    alts = " | ".join(_gbnf_quoted(n) for n in names)
    return "\n".join([
        "ws ::= [ \\t\\n]? [ \\t\\n]? [ \\t\\n]?",
        'string-val ::= "\\"" ( [^"\\\\] | "\\\\" . )* "\\""',
        f'action-name ::= {alts}',
        f'root ::= "{{" ws {_gbnf_quoted("action")} ws ":" ws action-name ws "," ws {_gbnf_quoted("params")} ws ":" ws object ws "}}"',
        'object ::= "{" ws ( member ( ws "," ws member )* )? ws "}"',
        'member ::= string-val ws ":" ws value',
        'value ::= string-val | number | "true" | "false" | "null" | object | array',
        "number ::= (\"-\")? [0-9]+ (\".\" [0-9]+)?",
        'array ::= "[" ws ( value ( ws "," ws value )* )? ws "]"',
        "",
    ])
