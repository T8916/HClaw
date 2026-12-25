"""ADB 通道技能 (v0.9.0, PC 镜像).

无障碍服务在部分 ROM/机型不可用时, 用 root/Shizuku 执行与 `adb shell` 等价的固定命令
(input tap/swipe/text/keyevent, monkey 启动, uiautomator dump) 接管手机控制.

安全边界: 与 Android 端 AdbSkills.kt 同口径 —— 固定命令模板 + 参数强校验,
不开放任意 shell 拼接. 这里只做命令构造与校验, 真机执行在 Android 侧.
"""

from __future__ import annotations

import re

_PKG_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$")
_SAFE_TEXT_RE = re.compile(r"^[A-Za-z0-9@._+:/%,-]+$")

KEYS: dict[str, tuple[int, str]] = {
    "home": (3, "桌面"), "主页": (3, "桌面"), "桌面": (3, "桌面"), "home键": (3, "桌面"),
    "back": (4, "返回"), "返回": (4, "返回"), "返回键": (4, "返回"),
    "recents": (187, "最近任务"), "recent": (187, "最近任务"), "最近任务": (187, "最近任务"),
    "多任务": (187, "最近任务"), "任务列表": (187, "最近任务"),
    "enter": (66, "回车"), "回车": (66, "回车"),
    "power": (26, "电源"), "电源": (26, "电源"),
    "volume_up": (24, "音量+"), "音量+": (24, "音量+"),
    "volume_down": (25, "音量-"), "音量-": (25, "音量-"),
    "menu": (82, "菜单"), "菜单": (82, "菜单"),
    "backspace": (67, "退格"), "del": (67, "退格"), "退格": (67, "退格"),
    "delete": (112, "删除"), "删除": (112, "删除"),
    "search": (84, "搜索"), "搜索": (84, "搜索"),
    "wakeup": (224, "唤醒"), "唤醒": (224, "唤醒"),
}


def _int(v, lo: int, hi: int) -> int | None:
    try:
        n = int(str(v).strip())
    except (TypeError, ValueError):
        return None
    return n if lo <= n <= hi else None


def tap_cmd(x, y) -> tuple[bool, str]:
    """校验并生成 `input tap x y` 命令."""
    xi, yi = _int(x, 0, 10000), _int(y, 0, 10000)
    if xi is None or yi is None:
        return False, f"坐标超出范围或不是数字：({x},{y})"
    return True, f"input tap {xi} {yi}"


def swipe_cmd(direction: str = "", x1=-1, y1=-1, x2=-1, y2=-1, ms=300,
              screen: tuple[int, int] | None = None) -> tuple[bool, str]:
    """校验并生成 `input swipe x1 y1 x2 y2 ms`; 未给坐标时按方向 + 屏幕尺寸换算."""
    a, b, c, d = (_int(v, 0, 10000) for v in (x1, y1, x2, y2))
    if a is None or b is None or c is None or d is None:
        if not screen or screen[0] <= 0 or screen[1] <= 0:
            return False, "按方向滑动需要屏幕尺寸 (screen=(w,h))"
        w, h = screen
        dr = (direction or "").strip().lower()
        if dr in ("down", "下", "向下"):
            a, b, c, d = w // 2, int(h * 0.25), w // 2, int(h * 0.75)
        elif dr in ("left", "左", "向左"):
            a, b, c, d = int(w * 0.8), h // 2, int(w * 0.2), h // 2
        elif dr in ("right", "右", "向右"):
            a, b, c, d = int(w * 0.2), h // 2, int(w * 0.8), h // 2
        else:
            a, b, c, d = w // 2, int(h * 0.75), w // 2, int(h * 0.25)
    try:
        mi = int(str(ms).strip())
    except (TypeError, ValueError):
        mi = 300
    mi = max(100, min(2000, mi))
    return True, f"input swipe {a} {b} {c} {d} {mi}"


def text_cmd(raw: str) -> tuple[bool, str]:
    """校验并生成 `input text` 命令 (仅 ASCII, 空格转 %s)."""
    t = str(raw).strip().strip("\"'「」")
    if not t:
        return False, "要输入什么文字？"
    if len(t) > 200:
        return False, "一次最多输入 200 个字符"
    if any(ord(ch) < 0x20 or ord(ch) > 0x7E for ch in t):
        return False, "ADB input text 只支持英文/数字/ASCII 符号；中文请用无障碍 input_text 或剪贴板"
    arg = t.replace(" ", "%s")
    if not _SAFE_TEXT_RE.match(arg):
        return False, "文字含 shell 特殊字符，已拒绝；只允许字母/数字/空格和 @._+:/%,-"
    return True, f"input text {arg}"


def key_cmd(raw: str) -> tuple[bool, str]:
    """校验并生成 `input keyevent <code>` 命令."""
    r = str(raw).strip()
    norm = r.lower()
    if norm.endswith("键") and len(norm) > 1:
        norm = norm[:-1]
    hit = KEYS.get(norm) or KEYS.get(r.lower()) or KEYS.get(r)
    if hit is None:
        n = _int(r, 1, 300)
        if n is not None:
            hit = (n, f"keycode {n}")
    if hit is None:
        return False, f"不支持的按键：{raw}（支持 返回/桌面/最近任务/回车/电源/音量+/音量-/菜单/退格/删除/搜索/唤醒，或 1~300 的 keycode）"
    return True, f"input keyevent {hit[0]}"


def open_cmd(name: str) -> tuple[bool, str]:
    """校验包名并生成启动命令; 应用名由 Android 端 PackageManager 解析成包名."""
    n = str(name).strip()
    if not _PKG_RE.match(n):
        return False, f"不是合法包名：{n}（应用名请由 Android 端解析为包名）"
    return True, f"monkey -p {n} -c android.intent.category.LAUNCHER 1"


def dump_cmd() -> tuple[bool, str]:
    return True, "uiautomator dump /data/local/tmp/hclaw_ui.xml >/dev/null 2>&1 && cat /data/local/tmp/hclaw_ui.xml"
