"""设备侧工具执行实现 (PC 演示 / 真机由 Android PhoneSkills.kt 执行).

v0.25.0: 移除全部前置关键词路由，函数只作为模型选择工具后的确定性执行体。
"""
from __future__ import annotations

import os
import re
import sys

def list_installed_apps() -> str:
    """PC 演示用: 列出本机常见已装应用(Windows: Program Files 目录; 其它: PATH 常见命令)."""
    names: list[str] = []
    if sys.platform.startswith("win"):
        roots = [os.environ.get("ProgramFiles", r"C:/Program Files"),
                 os.environ.get("ProgramFiles(x86)", r"C:/Program Files (x86)"),
                 os.path.join(os.environ.get("LOCALAPPDATA", ""), "Programs")]
        for root in roots:
            try:
                for n in sorted(os.listdir(root)):
                    full = os.path.join(root, n)
                    if os.path.isdir(full) and not n.startswith("."):
                        names.append(n)
            except OSError:
                continue
    if not names:
        for cmd, label in [("git", "Git"), ("python", "Python"), ("node", "Node.js"), ("code", "VS Code")]:
            from shutil import which
            if which(cmd):
                names.append(label)
    names = sorted(dict.fromkeys(names))
    if not names:
        return "（PC 演示）没有扫描到已装应用列表。"
    lines = [f"{i + 1}. {n}" for i, n in enumerate(names[:100])]
    return f"这台电脑（PC 演示）扫描到 {len(names)} 个应用目录：\n" + "\n".join(lines)


# ---- v0.6.0 手机场景技能: PC 演示实现 (真机由 Android PhoneSkills.kt 执行) ----

def safe_calc(expr: str) -> str:
    """安全算术求值: ast 白名单, 不用 eval."""
    import ast
    import operator

    ops = {
        ast.Add: operator.add, ast.Sub: operator.sub, ast.Mult: operator.mul,
        ast.Div: operator.truediv, ast.Pow: operator.pow,
        ast.USub: operator.neg, ast.UAdd: operator.pos,
    }

    def ev(n):
        if isinstance(n, ast.Expression):
            return ev(n.body)
        if isinstance(n, ast.Constant) and isinstance(n.value, (int, float)):
            return n.value
        if isinstance(n, ast.BinOp) and type(n.op) in ops:
            right, left = ev(n.right), ev(n.left)
            if isinstance(n.op, ast.Div) and right == 0:
                raise ZeroDivisionError("除数不能为 0")
            return ops[type(n.op)](left, right)
        if isinstance(n, ast.UnaryOp) and type(n.op) in ops:
            return ops[type(n.op)](ev(n.operand))
        raise ValueError("只支持数字和 + - * / ^ 括号")

    if len(expr) > 200:
        return "算式太长（最多 200 字符），请拆开算"
    s = expr.replace("×", "*").replace("÷", "/").replace("（", "(").replace("）", ")")
    m = re.search(r"[\d.+\-*/^() ]+", s)
    if not m:
        return "没识别出算式。直接说算式即可，比如「算一下 (12+3)*4」。"
    if len(m.group(0)) > 200:
        return "算式太长（最多 200 字符），请拆开算"
    try:
        v = ev(ast.parse(m.group(0).strip(), mode="eval"))
        if isinstance(v, float) and v.is_integer():
            v = int(v)
        return f"{m.group(0).strip()} = {v}"
    except Exception as e:
        if "除数" in str(e):
            return "算不出来：除数不能为 0"
        return "算不出来：算式格式不对（只支持数字和 + - * / ^ 括号）"


def date_time_info(what: str = "") -> str:
    from datetime import datetime
    now = datetime.now()
    d = f"{now.year}年{now.month}月{now.day}日"
    w = "星期" + "一二三四五六日"[now.weekday()]
    t = now.strftime("%H:%M:%S")
    if any(k in what for k in ("星期", "周几", "周")):
        return f"{d} {w}"
    if any(k in what for k in ("几点", "时间", "钟")):
        return f"{d} {t}"
    return f"现在是 {d} {w} {t}"


def battery_info() -> str:
    return "（PC 演示）没有手机电池；真机上由 battery skill 读取电量/充电状态/温度。"


def copy_text_info(text: str) -> str:
    if not text.strip():
        return "要复制什么内容？"
    return f"（PC 演示）已收到复制请求：{text[:80]}"


def open_app_info(name: str) -> str:
    if not name.strip():
        return "要打开哪个应用？"
    return f"（PC 演示）真机上会按名称「{name}」匹配已装应用并启动。"


def random_info(spec: str) -> str:
    import random as _random
    m = re.search(r"(\d+)\s*(?:[-~到]|至)\s*(\d+)", spec)
    if m:
        a, b = int(m.group(1)), int(m.group(2))
        if b < a or b - a > 100000:
            return "范围不合法（需起点≤终点，且跨度不超过 10 万）"
        return f"随机数：{_random.randint(a, b)}"
    if "骰" in spec or not spec:
        return f"掷骰子：{_random.randint(1, 6)}"
    return f"随机数：{_random.randint(1, 100)}"


def stop_app_info(name: str) -> str:
    return f"（PC 演示）真机上会强行停止「{name}」（需 root/Shizuku 专家模式）。"


def system_switch_info(key: str, on: str, value: str) -> str:
    return f"（PC 演示）真机上会切换系统开关：{key}={on}" + (f"，亮度 {value}" if value else "")
