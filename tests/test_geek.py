"""极客诊断测试: 白名单 shell / 专家门禁 / 分发 / 端到端."""

import pytest

from hclaw.profile import DeviceSpec, BandwidthClass, UFSVersion, profile_device
from hclaw.tools import ToolRegistry, Risk
from hclaw.gateway import Gateway, Decision
from hclaw.cli import DemoBackend
from hclaw import geek


def _profile():
    return profile_device(DeviceSpec("SM8250", 4700, BandwidthClass.LPDDR4X,
                                     UFSVersion.UFS31, npu_gen=1))


# ---- 白名单 shell 校验 (核心安全) ------------------------------------------

@pytest.mark.parametrize("cmd", [
    "getprop", "getprop ro.boot.slot_suffix", "getprop *",
    "dumpsys battery", "dumpsys meminfo com.foo", "wm size", "wm density",
    "df", "df -h", "free -m", "uptime", "cat /proc/cpuinfo",
    "pm list packages", "settings get system screen_brightness",
    "ip addr", "ls /dev/block/by-name", "id", "uname -a",
])
def test_whitelist_accepts(cmd):
    ok, _ = geek.check_shell_cmd(cmd)
    assert ok, f"白名单误拒: {cmd}"


@pytest.mark.parametrize("cmd", [
    "rm -rf /", "reboot bootloader", "su -c 'rm x'", "sh",
    "cat /etc/passwd", "getprop; rm -rf /", "getprop && reboot",
    "dd if=/dev/zero of=/dev/block/mmcblk0", "flash boot.img",
    "getprop $(cmd)", "dumpsys > /sdcard/x", "curl http://evil",
    "mount -o rw,remount /system", "wm size 100x100", "pm clear com.foo",
])
def test_whitelist_rejects(cmd):
    ok, _ = geek.check_shell_cmd(cmd)
    assert not ok, f"白名单误放行危险命令: {cmd}"


def test_run_shell_rejects_injection_even_with_expert():
    ok, msg = geek.run_shell("getprop; reboot", kind="ROOT")
    assert not ok
    assert "禁止" in msg


# ---- 工具注册 / 风险分级 ---------------------------------------------------

def test_geek_actions_registered():
    reg = ToolRegistry()
    for name in ("device_probe", "perf_info", "flash_info", "battery_health",
                 "proc_top", "logcat", "run_shell", "reboot_to"):
        assert reg.get(name) is not None, f"未注册: {name}"


def test_risk_levels():
    reg = ToolRegistry()
    assert reg.get("device_probe").risk == Risk.READ_ONLY
    assert reg.get("run_shell").risk == Risk.READ_ONLY
    assert reg.get("reboot_to").risk == Risk.DANGEROUS
    assert not reg.get("device_probe").expert
    assert reg.get("flash_info").expert
    assert reg.get("run_shell").expert


# ---- 专家门禁 --------------------------------------------------------------

def test_expert_actions_denied_without_expert():
    gw = Gateway(_profile(), ToolRegistry(), DemoBackend())
    for name, params in (("flash_info", {}), ("run_shell", {"cmd": "getprop"}),
                         ("reboot_to", {"target": "recovery"})):
        r = gw.check(name, params)
        assert r.decision == Decision.DENY, f"{name} 未拒绝"


def test_device_probe_allowed_without_expert():
    gw = Gateway(_profile(), ToolRegistry(), DemoBackend())
    assert gw.check("device_probe", {}).decision == Decision.ALLOW


def test_reboot_requires_confirm_with_expert():
    gw = Gateway(_profile(), ToolRegistry(), DemoBackend(), expert_enabled=lambda: True)
    r = gw.check("reboot_to", {"target": "recovery"})
    assert r.decision == Decision.CONFIRM


# ---- 网关分发 --------------------------------------------------------------

def test_dispatch_device_probe():
    gw = Gateway(_profile(), ToolRegistry(), DemoBackend())
    ok, out = gw.execute("device_probe", {})
    assert ok
    assert "===" in out


def test_dispatch_run_shell_whitelisted():
    gw = Gateway(_profile(), ToolRegistry(), DemoBackend(), expert_enabled=lambda: True)
    ok, out = gw.execute("run_shell", {"cmd": "getprop ro.boot.slot_suffix"})
    assert ok
    assert "getprop" in out


def test_dispatch_run_shell_blocked():
    gw = Gateway(_profile(), ToolRegistry(), DemoBackend(), expert_enabled=lambda: True)
    ok, out = gw.execute("run_shell", {"cmd": "rm -rf /"})
    assert not ok
    assert "白名单" in out


