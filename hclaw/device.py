"""本机信息探测 (PC 端, v0.3.0): 给模型提供真实的设备上下文.

Android 端对应 DeviceInfo.kt (型号/系统/芯片/CPU/内存/存储/屏幕/电池/网络);
PC 端用标准库尽量跨平台采集 (Linux / macOS / Windows), 让 CLI 与演示链路
也能回答「你这台机器什么配置」, 而不再让模型凭空编造.
"""

from __future__ import annotations

import os
import platform
import shutil
import sys


def _mem_mb() -> tuple[int, int]:
    """(总内存 MB, 可用内存 MB); 取不到返回 (0, 0)."""
    # Linux: /proc/meminfo
    try:
        total = avail = 0
        with open("/proc/meminfo", encoding="utf-8") as f:
            for line in f:
                if line.startswith("MemTotal:"):
                    total = int(line.split()[1]) // 1024
                elif line.startswith("MemAvailable:"):
                    avail = int(line.split()[1]) // 1024
        if total:
            return total, avail
    except OSError:
        pass
    # Windows: GlobalMemoryStatusEx
    if sys.platform == "win32":
        try:
            import ctypes

            class _MemoryStatusEx(ctypes.Structure):
                _fields_ = [
                    ("dwLength", ctypes.c_ulong),
                    ("dwMemoryLoad", ctypes.c_ulong),
                    ("ullTotalPhys", ctypes.c_ulonglong),
                    ("ullAvailPhys", ctypes.c_ulonglong),
                    ("ullTotalPageFile", ctypes.c_ulonglong),
                    ("ullAvailPageFile", ctypes.c_ulonglong),
                    ("ullTotalVirtual", ctypes.c_ulonglong),
                    ("ullAvailVirtual", ctypes.c_ulonglong),
                    ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
                ]

            st = _MemoryStatusEx()
            st.dwLength = ctypes.sizeof(_MemoryStatusEx)
            if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(st)):
                return int(st.ullTotalPhys // (1 << 20)), int(st.ullAvailPhys // (1 << 20))
        except Exception:  # noqa: BLE001 - 探测失败不影响主流程
            pass
    # macOS / 其他 POSIX: sysconf
    try:
        total = os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES")
        return total // (1 << 20), 0
    except (ValueError, OSError, AttributeError):
        return 0, 0


def _cpu_name() -> str:
    """CPU 型号 (尽量取人类可读的名字)."""
    if sys.platform.startswith("linux"):
        try:
            with open("/proc/cpuinfo", encoding="utf-8") as f:
                for line in f:
                    if line.lower().startswith("model name"):
                        return line.split(":", 1)[1].strip()
        except OSError:
            pass
    name = platform.processor() or os.environ.get("PROCESSOR_IDENTIFIER", "")
    return name.strip() or platform.machine()


def pc_device_info() -> dict:
    """采集本机信息, 返回结构化 dict (字段镜像 Android DeviceInfo.summary 的口径)."""
    total_mb, avail_mb = _mem_mb()
    try:
        du = shutil.disk_usage(os.path.abspath(os.sep))
        disk_total_mb = int(du.total // (1 << 20))
        disk_free_mb = int(du.free // (1 << 20))
    except OSError:
        disk_total_mb = disk_free_mb = 0
    return {
        "os": f"{platform.system()} {platform.release()} ({platform.machine()})",
        "host": platform.node(),
        "cpu": _cpu_name(),
        "cores": os.cpu_count() or 0,
        "mem_total_mb": total_mb,
        "mem_avail_mb": avail_mb,
        "disk_total_mb": disk_total_mb,
        "disk_free_mb": disk_free_mb,
        "python": platform.python_version(),
    }


def _gb(mb: int) -> str:
    return f"{mb / 1024:.1f}GB"


def pc_device_summary() -> str:
    """紧凑一行摘要 (约 40~60 token), 供 prompt 注入与 device_info 工具返回."""
    info = pc_device_info()
    parts = [f"{info['os']}"]
    cpu = f"CPU {info['cpu']}"
    if info["cores"]:
        cpu += f" {info['cores']} 核"
    parts.append(cpu)
    if info["mem_total_mb"]:
        s = f"内存 总{_gb(info['mem_total_mb'])}"
        if info["mem_avail_mb"]:
            s += f" / 可用{_gb(info['mem_avail_mb'])}"
        parts.append(s)
    if info["disk_total_mb"]:
        parts.append(f"磁盘 总{_gb(info['disk_total_mb'])} / 可用{_gb(info['disk_free_mb'])}")
    parts.append(f"Python {info['python']}")
    return "，".join(parts)
