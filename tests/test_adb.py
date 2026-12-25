"""ADB 通道测试: 命令构造 / 参数校验 / 专家门禁 / 分发."""

from __future__ import annotations

import pytest

from hclaw.adb import dump_cmd, key_cmd, open_cmd, swipe_cmd, tap_cmd, text_cmd
from hclaw.cli import DemoBackend
from hclaw.gateway import Decision, Gateway
from hclaw.profile import BandwidthClass, DeviceSpec, UFSVersion, profile_device
from hclaw.tools import Risk, ToolRegistry


def _profile():
    return profile_device(DeviceSpec("SM8250", 4700, BandwidthClass.LPDDR4X,
                                     UFSVersion.UFS31, npu_gen=1))


def _gw(expert=True):
    return Gateway(_profile(), ToolRegistry(), DemoBackend(), expert_enabled=lambda: expert)


# ---------------- 命令构造与参数校验 ----------------

def test_tap_cmd_validation():
    assert tap_cmd(500, 800) == (True, "input tap 500 800")
    assert tap_cmd(-1, 800)[0] is False
    assert tap_cmd(99999, 800)[0] is False
    assert tap_cmd("abc", 1)[0] is False


def test_swipe_cmd_validation_and_direction():
    ok, cmd = swipe_cmd("", 100, 200, 300, 400, 300)
    assert ok and cmd == "input swipe 100 200 300 400 300"
    ok, cmd = swipe_cmd("up", screen=(1080, 2400))
    assert ok and cmd == f"input swipe 540 1800 540 600 300"
    ok, cmd = swipe_cmd("down", screen=(1080, 2400), ms=500)
    assert ok and cmd == "input swipe 540 600 540 1800 500"
    assert swipe_cmd("up")[0] is False  # 无屏幕尺寸
    ok, cmd = swipe_cmd("", 0, 0, 10, 10, 99999)
    assert ok and cmd.endswith("2000")   # 时长夹取


def test_text_cmd_validation():
    assert text_cmd("hello world") == (True, "input text hello%sworld")
    assert text_cmd("abc_123.com")[0] is True
    assert text_cmd("中文输入")[0] is False           # ADB input text 不支持中文
    assert text_cmd("a; rm -rf /")[0] is False        # shell 注入字符拒绝
    assert text_cmd("$(reboot)")[0] is False
    assert text_cmd("")[0] is False
    assert text_cmd("a" * 201)[0] is False


def test_key_cmd_validation():
    assert key_cmd("返回") == (True, "input keyevent 4")
    assert key_cmd("返回键") == (True, "input keyevent 4")
    assert key_cmd("home") == (True, "input keyevent 3")
    assert key_cmd("HOME键") == (True, "input keyevent 3")
    assert key_cmd("26") == (True, "input keyevent 26")
    assert key_cmd("999")[0] is False
    assert key_cmd("rm -rf")[0] is False


def test_open_and_dump_cmd():
    assert open_cmd("com.android.settings")[0] is True
    assert "monkey -p com.android.settings" in open_cmd("com.android.settings")[1]
    assert open_cmd("设置")[0] is False           # 非包名: 由 Android PackageManager 解析
    assert open_cmd("com.x; reboot")[0] is False
    ok, cmd = dump_cmd()
    assert ok and "uiautomator dump" in cmd and "hclaw_ui.xml" in cmd


# ---------------- 工具注册 / 风险 / 专家门禁 / 分发 ----------------

def test_adb_actions_registered_as_expert():
    reg = ToolRegistry()
    for name, risk in [("adb_tap", Risk.WRITE), ("adb_swipe", Risk.WRITE),
                       ("adb_text", Risk.WRITE), ("adb_key", Risk.WRITE),
                       ("adb_open", Risk.WRITE), ("adb_dump", Risk.READ_ONLY)]:
        a = reg.get(name)
        assert a is not None and a.expert and a.risk is risk and not a.core


def test_adb_blocked_without_expert():
    gw = _gw(expert=False)
    for name, params in [("adb_tap", {"x": "1", "y": "2"}), ("adb_text", {"text": "hi"}),
                         ("adb_key", {"key": "back"}), ("adb_dump", {})]:
        c = gw.check(name, params)
        assert c.decision is Decision.DENY, f"{name} 应被专家门禁拒绝"
        assert "专家" in c.reason


def test_adb_allowed_with_expert_and_dispatched():
    gw = _gw(expert=True)
    c = gw.check("adb_tap", {"x": "500", "y": "800"})
    assert c.decision in (Decision.ALLOW, Decision.CONFIRM)
    assert not c.reason.startswith("专家模式")


def test_demo_dispatch_valid_and_invalid():
    be = DemoBackend()
    assert "input tap 500 800" in be.adb_tap("500", "800")
    assert "拒绝" in be.adb_tap("-1", "800")
    assert "input text hello%sworld" in be.adb_text("hello world")
    assert "拒绝" in be.adb_text("中文")
    assert "input keyevent 4" in be.adb_key("返回")
    assert "拒绝" in be.adb_key("rm -rf")
    assert "uiautomator dump" in be.adb_dump()
    assert "input swipe" in be.adb_swipe("up", "", "", "", "", "300")
