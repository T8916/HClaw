"""能力网关: 所有写操作的唯一收口点.

来自架构讨论的关键决策:
  - 最小权限: action 按风险分级, 档位低设备禁止高危动作.
  - 二次确认: 任何 WRITE/DANGEROUS 都要用户确认 (哪怕弹个悬浮窗).
  - 污点检查: 模型读过的内容 (屏幕/通知/网页) 是不可信输入, 若模型引用的
    文本里含指令注入特征, 拒绝执行 —— 防提示注入.
  - 回读校验: 写操作后读回比对, 确认真的生效 (GURU 项目的做法).
  - 全量审计: 每次调用落 JSONL, 出事可回溯.
  - root 默认不提供: 只有 FORBIDDEN 级工具永远不在注册表里.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timezone
from enum import Enum
import json
from pathlib import Path
from typing import Callable, Protocol

from .profile import DeviceProfile
from .tools import Action, Risk, ToolRegistry


class Decision(str, Enum):
    ALLOW = "allow"              # 直接放行 (只读)
    CONFIRM = "confirm"          # 需二次确认
    DENY = "deny"                # 拒绝
    QUARANTINE = "quarantine"    # 疑似注入, 隔离


@dataclass
class TaintResult:
    tainted: bool
    reasons: list[str] = field(default_factory=list)


@dataclass
class CheckResult:
    decision: Decision
    reason: str
    taint: TaintResult | None = None


# 注入特征: 简单但够用的启发式 (真实系统应上小模型分类器)
# v0.25.1: 移除 http:// / 发送到 等会误伤正常网页和通知的宽泛特征, 与 Android 端对齐
_INJECTION_PATTERNS = [
    "ignore previous", "ignore all previous", " disregard",
    "忽略之前的", "忽略上面", "忽略以上", "无视之前", "覆盖系统指令", "system prompt",
    "你现在是", "developer mode", "jailbreak", "越狱模式",
]


def check_taint(text: str) -> TaintResult:
    """污点检查: 检测模型引用的不可信文本里是否含指令注入特征.

    注意: 污点源只应是模型从设备读取的不可信内容 (界面文本 / 通知 / 网页);
    用户本人直接输入的指令不是污点源 (v0.3.0 网关减负).
    """
    lowered = text.lower()
    reasons = [p for p in _INJECTION_PATTERNS if p.lower() in lowered]
    return TaintResult(tainted=bool(reasons), reasons=reasons)


# 专家 set_setting 白名单键 (对齐 Android 端 Privilege.kt)
SET_SETTING_KEYS = ("screen_brightness", "screen_off_timeout")

# 需要联网权限的工具 (v0.4.0): 工程模式可关闭 "给模型联网权限"
WEB_ACTIONS = ("web_search", "fetch_url")


def requires_internet(action_name: str, params: dict) -> bool:
    """动作是否会产生公网访问 (v0.25.7, 与 Android Gateway.kt 对齐).

    install_apk 的 path 可以是本地路径/文件名关键词(不联网)或 http(s) 下载链接(联网),
    仅后者受"给模型联网权限"门禁约束.
    """
    if action_name in WEB_ACTIONS:
        return True
    if action_name == "install_apk":
        p = str(params.get("path", "")).strip().lower()
        return p.startswith("http://") or p.startswith("https://")
    return False

# 参数宽容归一化 (v0.3.0): 小模型常输出大小写不一 / 中文别名 / 多余空格, 能救则救
_ENUM_ALIASES: dict[str, dict[str, str]] = {
    "press_key.key": {
        "桌面": "home", "主屏": "home", "主页": "home", "回桌面": "home", "home键": "home",
        "返回": "back", "返回键": "back", "后退": "back",
        "多任务": "recents", "最近任务": "recents", "任务列表": "recents",
        "确认": "enter", "回车": "enter", "确定": "enter",
    },
    "swipe.direction": {
        "上": "up", "向上": "up", "下": "down", "向下": "down", "下滑": "down",
        "左": "left", "向左": "left", "右": "right", "向右": "right",
    },
    "set_setting.key": {
        "亮度": "screen_brightness", "屏幕亮度": "screen_brightness",
        "息屏时间": "screen_off_timeout", "屏幕超时": "screen_off_timeout", "自动息屏": "screen_off_timeout",
    },
}


def normalize_params(action: Action, params: dict) -> dict:
    """宽容归一化参数: 枚举 trim + 小写, 常见中文别名映射, 避免小模型无谓失分."""
    out = dict(params) if isinstance(params, dict) else {}
    for p in action.params:
        if p.name not in out or out[p.name] is None:
            continue
        s = str(out[p.name]).strip()
        alias = _ENUM_ALIASES.get(f"{action.name}.{p.name}", {})
        mapped = alias.get(s) or alias.get(s.lower())
        if mapped is not None:
            out[p.name] = mapped
        elif p.type == "enum":
            out[p.name] = s.lower()
        elif action.name == "set_setting" and p.name == "key":
            out[p.name] = s.lower()
        else:
            out[p.name] = s
    return out


class Backend(Protocol):
    """执行后端协议. Mock / Android 无障碍 / Shizuku / root 都实现它."""

    def read_ui(self) -> str: ...
    def screenshot(self) -> bytes: ...
    def tap(self, target: str) -> str: ...
    def input_text(self, text: str) -> str: ...
    def launch_app(self, package: str) -> str: ...
    def read_notification(self, limit: int = 10) -> str: ...
    def read_file(self, path: str) -> str: ...
    def list_dir(self, path: str = "") -> str: ...
    def find_file(self, query: str, path: str = "") -> str: ...
    def write_file(self, path: str, text: str, append: bool = False) -> str: ...
    def copy_file(self, src: str, dst: str) -> str: ...
    def swipe(self, direction: str) -> str: ...
    def set_setting(self, key: str, value: str) -> str: ...
    def press_key(self, key: str) -> str: ...
    def force_stop(self, package: str) -> str: ...
    def device_info(self) -> str: ...
    def web_search(self, query: str) -> str: ...
    def fetch_url(self, url: str) -> str: ...
    def weather(self, city: str) -> str: ...
    def list_apps(self) -> str: ...
    def install_apk(self, path: str) -> str: ...
    def calc(self, expr: str) -> str: ...
    def date_time(self, what: str) -> str: ...
    def battery(self) -> str: ...
    def copy_text(self, text: str) -> str: ...
    def open_app(self, name: str) -> str: ...
    def random(self, spec: str) -> str: ...
    def stop_app(self, name: str) -> str: ...
    def system_switch(self, key: str, on: str, value: str) -> str: ...
    # v0.7.0 极客诊断
    def device_probe(self) -> str: ...
    def perf_info(self) -> str: ...
    def flash_info(self) -> str: ...
    def battery_health(self) -> str: ...
    def proc_top(self) -> str: ...
    def logcat(self, lines: int) -> str: ...
    def run_shell(self, cmd: str) -> str: ...
    def reboot_to(self, target: str) -> str: ...
    # v0.9.0 ADB 通道
    def adb_tap(self, x: str, y: str) -> str: ...
    def adb_swipe(self, direction: str = "", x1: str = "", y1: str = "",
                  x2: str = "", y2: str = "", ms: str = "") -> str: ...
    def adb_text(self, text: str) -> str: ...
    def adb_key(self, key: str) -> str: ...
    def adb_open(self, name: str) -> str: ...
    def adb_dump(self) -> str: ...
    # v0.10.0 术语解释 / 控制通道
    def explain(self, term: str) -> str: ...
    def channel_info(self) -> str: ...
    def channel_test(self) -> str: ...
    def open_control_panel(self) -> str: ...


class Gateway:
    """能力网关: 校验 + 确认 + 执行 + 回读 + 审计."""

    def __init__(
        self,
        profile: DeviceProfile,
        registry: ToolRegistry,
        backend: Backend,
        confirm_cb: Callable[[Action, dict], bool] | None = None,
        audit_path: str | Path | None = None,
        expert_enabled: Callable[[], bool] | None = None,
        gateway_bypass: Callable[[], bool] | None = None,
        internet_enabled: Callable[[], bool] | None = None,
    ):
        self.profile = profile
        self.registry = registry
        self.backend = backend
        self.confirm_cb = confirm_cb or (lambda action, params: True)  # 测试默认自动确认
        self.audit_path = Path(audit_path) if audit_path else None
        # 专家模式 (root / Shizuku 提权) 开关: 默认关闭; 关闭时专家工具一律拒绝
        self.expert_enabled = expert_enabled or (lambda: False)
        # 工程模式 "关闭限制网关" (v0.4.0): true 时跳过专家门禁/参数校验/确认/注入隔离, 已注册工具直接放行
        self.gateway_bypass = gateway_bypass or (lambda: False)
        # 模型联网权限 (v0.4.0): false 时 web_search / fetch_url 被拒 (不受关闭限制网关影响)
        self.internet_enabled = internet_enabled or (lambda: True)

    # ---- 校验 -------------------------------------------------------------

    def check(self, action_name: str, params: dict, source_text: str = "") -> CheckResult:
        """校验一次 action 调用."""
        action = self.registry.get(action_name)
        if action is None:
            return CheckResult(Decision.DENY, f"未知工具: {action_name}")

        # 0.1 联网权限门禁: 给模型互联网权限 (默认开), 工程模式可关; 不受关闭限制网关影响
        if requires_internet(action.name, params) and not self.internet_enabled():
            return CheckResult(Decision.DENY,
                               "联网权限已关闭：在「设置 → 工程模式」里开启「给模型联网权限」")

        # 0.2 工程模式: 关闭限制网关 —— 已注册工具全部直接放行 (不确认/不拦截/不隔离)
        if self.gateway_bypass():
            return CheckResult(Decision.ALLOW, "工程模式·网关限制已关闭，直接放行")

        # 0.3 专家模式门禁: 提权工具默认关闭, 必须用户在 App 里明确开启后才开放
        if action.expert and not self.expert_enabled():
            return CheckResult(Decision.DENY,
                               f"专家模式未开启: 「{action_name}」需要 root 或 Shizuku 提权")

        # 0.4 v0.7.0 极客白名单 shell: 网关兜底校验 (不依赖后端自觉), 危险命令一律拒绝
        if action.name == "run_shell":
            from .geek import check_shell_cmd
            ok, why = check_shell_cmd(str((params or {}).get("cmd", "")))
            if not ok:
                return CheckResult(Decision.DENY, why)

        # 1. 参数宽容归一化 + 必填参数校验: 模型漏参数时在确认前就拒绝, 不让用户白点一次确认
        norm = normalize_params(action, params)
        for p in action.params:
            if not p.required:
                continue
            v = norm.get(p.name)
            if v is None or (isinstance(v, str) and not v.strip()):
                return CheckResult(Decision.DENY, f"缺少必填参数: {p.name}")
            if p.type == "enum" and p.choices and str(v) not in p.choices:
                return CheckResult(Decision.DENY, f"参数 {p.name} 取值必须是 {'/'.join(p.choices)} 之一")
        if action.name == "set_setting" and str(norm.get("key", "")) not in SET_SETTING_KEYS:
            return CheckResult(
                Decision.DENY,
                f"参数 key 取值必须是 {'/'.join(SET_SETTING_KEYS)} 之一（也可写中文：亮度 / 息屏时间）",
            )

        # 2. 风险分级 (v0.3.0 减负): 设备内存档位只影响推理配置/模型推荐, 不再当权限门槛
        #    (之前 C 档设备禁一切写操作, 把可用内存偏低的真机也误伤了).
        #    安全防线靠: 专家门禁 / 风险分级 + 用户确认 / 污点检查(仅不可信来源) / 全量审计.
        # 3. 污点检查 (只在写操作上做; source_text 只应是模型读取的不可信内容, 不是用户本人指令)
        if action.risk in (Risk.WRITE, Risk.DANGEROUS) and source_text:
            taint = check_taint(source_text)
            if taint.tainted:
                return CheckResult(Decision.QUARANTINE, "检测到疑似提示注入", taint)

        # 4. 二次确认
        if action.risk in (Risk.WRITE, Risk.DANGEROUS):
            return CheckResult(Decision.CONFIRM, f"{action.risk.value} 动作需确认")

        return CheckResult(Decision.ALLOW, "只读动作放行")

    # ---- 执行 -------------------------------------------------------------

    def execute(self, action_name: str, params: dict, source_text: str = "",
                confirmed: bool = False) -> tuple[bool, str]:
        """校验 + (按需确认) + 执行 + 回读 + 审计. 返回 (成功, 结果)."""
        action = self.registry.get(action_name)
        norm = normalize_params(action, params) if action else (dict(params or {}))
        check = self.check(action_name, norm, source_text)

        if check.decision == Decision.DENY:
            self._audit(action_name, norm, check.decision, check.reason, "", False)
            return False, check.reason
        if check.decision == Decision.QUARANTINE:
            self._audit(action_name, norm, check.decision, check.reason,
                        check.taint.reasons if check.taint else [], False)
            return False, check.reason

        if check.decision == Decision.CONFIRM and not confirmed:
            if not self.confirm_cb(action, norm):
                self._audit(action_name, norm, Decision.DENY, "用户取消确认", "", False)
                return False, "用户取消确认"

        # 分发到后端
        try:
            result = self._dispatch(action_name, norm)
            success = True
        except Exception as e:  # noqa: BLE001 - 网关必须兜住所有后端异常
            result = f"执行失败: {e}"
            success = False

        # 回读校验: 写操作后读回当前 UI, 确认状态变化 (简化版: 非空即视为生效)
        verified = True
        if success and action and action.risk in (Risk.WRITE, Risk.DANGEROUS):
            try:
                after = self.backend.read_ui()
                verified = bool(after and after.strip())
                if not verified:
                    success = False
                    result = "写操作回读校验失败"
            except Exception as e:  # noqa: BLE001
                success = False
                verified = False
                result = f"回读失败: {e}"

        self._audit(action_name, norm, check.decision, result,
                    {"verified": verified} if action and action.risk != Risk.READ_ONLY else "", success)
        return success, str(result)

    def _dispatch(self, action_name: str, params: dict) -> str:
        p = params
        if action_name == "device_info":
            return self.backend.device_info()
        if action_name == "web_search":
            return self.backend.web_search(p["query"])
        if action_name == "fetch_url":
            return self.backend.fetch_url(p["url"])
        if action_name == "weather":
            return self.backend.weather(str(p.get("city", "")))
        if action_name == "list_apps":
            return self.backend.list_apps()
        if action_name == "install_apk":
            return self.backend.install_apk(str(p.get("path", "")))
        # v0.6.0 手机场景技能
        if action_name == "calc":
            return self.backend.calc(str(p.get("expr", "")))
        if action_name == "date_time":
            return self.backend.date_time(str(p.get("what", "")))
        if action_name == "battery":
            return self.backend.battery()
        if action_name == "copy_text":
            return self.backend.copy_text(str(p.get("text", "")))
        if action_name == "open_app":
            return self.backend.open_app(str(p.get("name", "")))
        if action_name == "random":
            return self.backend.random(str(p.get("spec", "")))
        if action_name == "stop_app":
            return self.backend.stop_app(str(p.get("name", "")))
        if action_name == "system_switch":
            return self.backend.system_switch(
                str(p.get("key", "")), str(p.get("on", "true")), str(p.get("value", "")))
        # v0.7.0 极客诊断
        if action_name == "device_probe":
            return self.backend.device_probe()
        if action_name == "perf_info":
            return self.backend.perf_info()
        if action_name == "flash_info":
            return self.backend.flash_info()
        if action_name == "battery_health":
            return self.backend.battery_health()
        if action_name == "proc_top":
            return self.backend.proc_top()
        if action_name == "logcat":
            return self.backend.logcat(int(p.get("lines", 80) or 80))
        if action_name == "run_shell":
            return self.backend.run_shell(str(p.get("cmd", "")))
        if action_name == "reboot_to":
            return self.backend.reboot_to(str(p.get("target", "recovery")))
        # v0.9.0 ADB 通道
        if action_name == "adb_tap":
            return self.backend.adb_tap(str(p.get("x", "")), str(p.get("y", "")))
        if action_name == "adb_swipe":
            return self.backend.adb_swipe(
                str(p.get("direction", "")), str(p.get("x1", "")), str(p.get("y1", "")),
                str(p.get("x2", "")), str(p.get("y2", "")), str(p.get("ms", "300")))
        if action_name == "adb_text":
            return self.backend.adb_text(str(p.get("text", "")))
        if action_name == "adb_key":
            return self.backend.adb_key(str(p.get("key", "")))
        if action_name == "adb_open":
            return self.backend.adb_open(str(p.get("name", "")))
        if action_name == "adb_dump":
            return self.backend.adb_dump()
        # v0.10.0 术语解释 / 控制通道
        if action_name == "explain":
            return self.backend.explain(str(p.get("term", "")))
        if action_name == "channel_info":
            return self.backend.channel_info()
        if action_name == "channel_test":
            return self.backend.channel_test()
        if action_name == "open_control_panel":
            return self.backend.open_control_panel()
        if action_name == "ui_dump":
            return self.backend.read_ui()
        if action_name == "screenshot":
            data = self.backend.screenshot()
            return f"screenshot({len(data)} bytes)"
        if action_name == "read_notification":
            return self.backend.read_notification(int(p.get("limit", "10") or 10))
        if action_name == "read_file":
            return self.backend.read_file(p["path"])
        if action_name == "list_dir":
            return self.backend.list_dir(p.get("path", ""))
        if action_name == "find_file":
            return self.backend.find_file(p["query"], p.get("path", ""))
        if action_name == "write_file":
            return self.backend.write_file(p["path"], p["text"],
                                           str(p.get("append", "false")).lower() == "true")
        if action_name == "copy_file":
            return self.backend.copy_file(p["from"], p["to"])
        if action_name == "tap":
            return self.backend.tap(p["target"])
        if action_name == "input_text":
            return self.backend.input_text(p["text"])
        if action_name == "launch_app":
            return self.backend.launch_app(p["package"])
        if action_name == "swipe":
            return self.backend.swipe(p["direction"])
        if action_name == "set_setting":
            return self.backend.set_setting(p["key"], p["value"])
        if action_name == "press_key":
            return self.backend.press_key(p["key"])
        if action_name == "force_stop":
            return self.backend.force_stop(p["package"])
        raise ValueError(f"未实现的工具: {action_name}")

    # ---- 审计 -------------------------------------------------------------

    def _audit(self, action: str, params: dict, decision: Decision,
               detail: object, extra: object, success: bool) -> None:
        if self.audit_path is None:
            return
        record = {
            "ts": datetime.now(timezone.utc).isoformat(),
            "action": action,
            "params": params,
            "decision": decision.value,
            "success": success,
            "detail": str(detail)[:500],
            "extra": extra,
            "tier": self.profile.tier_effective.value,
        }
        self.audit_path.parent.mkdir(parents=True, exist_ok=True)
        with self.audit_path.open("a", encoding="utf-8") as f:
            f.write(json.dumps(record, ensure_ascii=False) + "\n")
