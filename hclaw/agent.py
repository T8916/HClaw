"""单步 agent loop: 模型决策 -> 安全网关 -> 用户确认 -> 设备执行 -> 结果回喂.

v0.25.0: 完全移除软件内置关键词规则（前置路由 / 意图校正 / 内容库 / 工具粗筛）。
模型直接面对当前权限下的全量工具表；安全网关（风险分级 / 白名单 / 确认 / 审计）保持不变。
"""

from __future__ import annotations

from dataclasses import dataclass, field
import json
from typing import Any

from .gateway import Backend, Gateway, Decision
from .llm import LLM, ScriptedLLM  # 后端可插拔; 此处重导出保持向后兼容
from .profile import DeviceProfile
from .tools import ToolRegistry, make_next_step_grammar, make_strict_grammar


@dataclass
class StepResult:
    action: str
    params: dict
    decision: Decision
    success: bool
    detail: str
    raw_output: str


def build_chat_prompt(user_text: str, device_summary: str = "") -> str:
    """日常对话的自由文本 prompt: 不带工具表/JSON 约束, 由模型按用户原话自由作答."""
    lines = [
        "你是氢Claw，住在用户手机里的本地 AI 助手。请直接、真诚地回应用户这句话，按用户要求决定篇幅与语气，"
        "用自然简体中文作答。只输出回复本身，不要输出 JSON，不要复述用户原话，不要加「好的我将…」这类空承诺。"
    ]
    if device_summary.strip():
        lines.append(
            "你所在的本机真实信息（被问到型号/系统/内存等本机问题时据此如实回答，不要编造）："
            + device_summary.strip()
        )
    lines.append("")
    lines.append("用户对你说：" + (user_text or "").replace("\n", " ").strip())
    lines.append("请直接写出你的回复：")
    return "\n".join(lines)


@dataclass
class Agent:
    profile: DeviceProfile
    registry: ToolRegistry
    backend: Backend
    llm: LLM
    audit_path: str | None = None
    confirm_cb: Any = None
    expert_enabled: bool = False   # 专家模式 (root/Shizuku 提权): 默认关闭
    device_summary: str = ""       # 本机真实信息, 注入 system prompt
    history: list[StepResult] = field(default_factory=list)

    def __post_init__(self):
        self.gateway = Gateway(
            self.profile, self.registry, self.backend,
            confirm_cb=self.confirm_cb, audit_path=self.audit_path,
            expert_enabled=lambda: self.expert_enabled,
        )

    def system_prompt(self) -> str:
        prompt = (
            "你是手机助手氢Claw，通过工具真实感知并操作这台手机。软件没有内置关键词规则，所有意图都由你判断。规则：\n"
            "- 闲聊、问候、常识问答、概念解释、意见建议 -> 用 reply(text=你的回答)；不要为了聊天去调设备工具。\n"
            "- 只要用户要查看/确认/获取手机上的真实信息或操作手机，就必须输出对应工具调用，"
            "禁止只回「好的，我将…」这类空承诺，也禁止凭本机摘要编造实时结果。\n"
            "- 文件操作：list_dir / read_file / find_file / write_file / copy_file 以工作目录为根（填相对路径如 note.txt）；/sdcard/Download/... 仅专家模式只读；写与复制会逐次确认。\n"
            "- 最近通知用 read_notification 读取（来自无障碍通知事件，不自动处理通知）。\n"
            "- 用户逐项列出多个信息/操作时，每项都要有对应的真实工具结果才算完成；只查到一部分就继续调用下一项工具，不要提前 done。\n"
            "- 用户没要求动手时不要主动改设置、点击或执行危险动作；写操作会由用户逐次确认，安全网关始终生效。\n"
            "每次只输出一行合法 JSON，格式: {\"action\": \"<工具名>\", \"params\": {...}}，不要解释。\n"
        )
        if self.expert_enabled:
            prompt += (
                "- 已开启专家模式：无障碍之外，root / Shizuku / ADB 通道可用；"
                "先用 channel_test 自检再选可用通道。\n"
            )
        else:
            prompt += (
                "- 专家模式未开启：只能使用下方工具表里的无障碍/普通工具；"
                "不要调用 adb_*、flash_info、run_shell、set_setting 等提权工具。\n"
            )
        if self.device_summary.strip():
            prompt += (
                "本机真实信息（回答本机/设备相关问题时据实引用，不要编造或说不知道）：\n"
                + self.device_summary.strip() + "\n"
            )
        return prompt + self.registry.core_prompt(include_expert=self.expert_enabled)

    @staticmethod
    def _extract_json(raw: str) -> str | None:
        """括号平衡提取第一个完整 JSON 对象 (容忍 ```json 包裹和嵌套 params)."""
        start = raw.find("{")
        if start < 0:
            return None
        depth = 0
        in_string = False
        escaped = False
        for i in range(start, len(raw)):
            c = raw[i]
            if in_string:
                if escaped:
                    escaped = False
                elif c == "\\":
                    escaped = True
                elif c == '"':
                    in_string = False
                continue
            if c == '"':
                in_string = True
            elif c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
                if depth == 0:
                    return raw[start:i + 1]
        return None

    def _parse(self, raw: str) -> tuple[str, dict] | None:
        """从模型输出里提取 action JSON."""
        text = self._extract_json(raw)
        if text is None:
            return None
        try:
            data = json.loads(text)
            action = data.get("action")
            params = data.get("params", {})
            if not isinstance(action, str) or not isinstance(params, dict):
                return None
            return action, params
        except json.JSONDecodeError:
            return None

    def next_step_prompt(self, user_text: str, history: list[str]) -> str:
        """多步任务后续步的 prompt: 用户指令 + 已完成步骤 + 示例 -> 以「你的下一步:」收口."""
        lines = [
            "你是手机操作助手氢Claw。你在执行一个多步任务，需要根据已完成步骤决定下一步。",
            "只输出一行合法 JSON，不要解释:",
            '- 任务已完成 -> {"action": "done", "params": {"summary": "一句话总结"}}',
            '- 还没完成 -> {"action": "<工具名>", "params": {...}}',
            "",
            self.registry.core_prompt(include_expert=self.expert_enabled),
            "- done(summary:string) - 任务已完成时输出，结束任务",
            "",
            "参考示例:",
            "用户: 点一下测试靶 ; 已完成: 1. tap 测试靶 -> 成功: 已点击「测试靶」",
            '下一步: {"action": "done", "params": {"summary": "已点击测试靶"}}',
            "用户: 点一下测试靶再截个图 ; 已完成: 1. tap 测试靶 -> 成功: 已点击「测试靶」",
            '下一步: {"action": "screenshot", "params": {}}',
            "",
            f"用户指令: {user_text}",
            "已完成步骤:",
        ]
        lines += [f"{i + 1}. {h}" for i, h in enumerate(history)]
        lines.append(
            "请逐项核对用户指令：凡逗号/顿号/「先…再…」列出的信息或操作，每一项都要有真实结果才算完成；"
            "缺项就继续输出下一个工具调用，全部齐了才输出 done（params 只放一句话 summary，禁止编造或照抄原始输出）。"
        )
        return "\n".join(lines) + "\n你的下一步:"

    def step(self, ui_state: str | None = None, instruction: str | None = None,
             history: list[str] | None = None) -> StepResult:
        """执行一步. ui_state 为当前屏幕理解结果 (不可信输入, 做污点检查)."""
        ui = ui_state if ui_state is not None else self.backend.read_ui()
        if history:
            prompt = self.next_step_prompt(instruction or "", history)
        else:
            prompt = self.system_prompt() + "\n\n当前界面:\n" + ui + "\n\n你的工具调用:"

        actions = list(self.registry.actions.values())
        actions = [a for a in actions if not (a.expert and not self.expert_enabled)]
        if not history:
            actions = [a for a in actions if a.name != "done"]
        else:
            actions = [a for a in actions if a.name != "reply"]
        grammar = (make_next_step_grammar([a.name for a in actions] + ["done"])
                   if history else make_strict_grammar([a.name for a in actions]))
        raw = self.llm.generate(prompt, grammar)
        parsed = self._parse(raw)

        if parsed is None:
            r = StepResult("(parse_error)", {}, Decision.DENY, False, "模型输出无法解析", raw)
            self.history.append(r)
            return r

        action, params = parsed

        # reply: 日常对话出口 —— 不碰设备、不进网关
        if action == "reply":
            text = str(params.get("text", "")).strip() or "……"
            r = StepResult("reply", params, Decision.ALLOW, True, text, raw)
            self.history.append(r)
            return r

        # done: 多步任务终结符 (模型判断任务已完成)
        if action == "done":
            summary = str(params.get("summary", "")).strip()
            r = StepResult("done", params, Decision.ALLOW, True, summary or "任务完成", raw)
            self.history.append(r)
            return r

        check = self.gateway.check(action, params, source_text=ui)
        if check.decision in (Decision.DENY, Decision.QUARANTINE):
            r = StepResult(action, params, check.decision, False, check.reason, raw)
            self.gateway._audit(action, params, check.decision, check.reason, "", False)
            self.history.append(r)
            return r

        confirmed = check.decision == Decision.ALLOW
        ok, detail = self.gateway.execute(action, params, source_text=ui, confirmed=confirmed)
        r = StepResult(action, params, check.decision, ok, str(detail), raw)
        self.history.append(r)
        return r

    def run_multi(self, user_text: str, ui_state: str | None = None,
                  max_steps: int = 6) -> list[StepResult]:
        """多步任务: 单步协议不变, 把每步结果回喂给模型, 直到 done / 失败 / 达上限.

        每步仍完整走网关校验 + 确认 + 审计; 任一步被拒绝或失败立即终止.
        是否继续由模型逐项核对用户指令决定，软件不做多步连接词强制续跑。
        """
        results: list[StepResult] = []
        history: list[str] = []
        for step in range(1, max(1, max_steps) + 1):
            state = self.backend.read_ui() if ui_state is None else ui_state
            r = self.step(ui_state=state, instruction=user_text,
                          history=(history or None))
            results.append(r)
            if r.action in ("reply", "done"):
                break
            if r.decision in (Decision.DENY, Decision.QUARANTINE) or not r.success:
                break
            history.append(
                f"{r.action} {json.dumps(r.params, ensure_ascii=False)} -> "
                f"成功: {r.detail.replace(chr(10), ' ')[:160]}"
            )
        return results
