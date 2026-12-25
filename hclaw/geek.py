"""极客诊断技能 (v0.7.0): 帮极客用户掌握自己的手机 —— PC 镜像.

对齐 Android GeekSkills.kt。在 Linux/Android 上读真实 /proc + sysfs;
在 Windows (PC 演示) 上给出可读说明, 白名单校验逻辑跨平台一致、可离线单测。

能力:
  - device_probe()          一键体检汇总
  - perf_info()             CPU/GPU/温度
  - flash_info()            bootloader/槽位/分区 (需 Android 提权, PC 演示说明)
  - battery_health()        电池健康 (需 Android 提权)
  - proc_top()              进程占用
  - logcat()                日志
  - run_shell(cmd)          白名单只读 shell
  - reboot_to(target)       重启到 recovery/bootloader (危险)
"""

from __future__ import annotations

import os
import platform
import re
import subprocess

_IS_ANDROID = platform.system() == "Linux" and os.path.exists("/system/build.prop")
_IS_LINUX = platform.system() == "Linux"


def _read(path: str, limit: int = 4000) -> str:
    """流式限量读取, 避免大文件整份入内存 (对齐 Kotlin FileTools.readLimited)."""
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            return f.read(limit + 1).strip()
    except (OSError, IOError):
        return ""


def _fmt_gb(n: int) -> str:
    return f"{n / 1024 ** 3:.1f}GB"


def _fmt_mb(kb: int) -> str:
    return f"{kb / 1024:.0f}MB"


# ---- 白名单只读 shell (核心安全逻辑, 与 Android 端一致) --------------------

SHELL_INJECTION = re.compile(r"[;\"`&|$<>\n\r\\]")
# v0.25.1: 目录边界不能只靠字符类兜底 —— .. 会逃出工作目录/下载目录 (与 Android GeekSkills.kt 对齐)
SHELL_TRAVERSAL = re.compile(r"(^|/)\.\.($|/)")
_WORK = r"/data/user/0/com\.hydrogenclaw\.app/files"
_DL = "/sdcard/Download"
SHELL_WHITELIST = [
    re.compile(r"^getprop(\s+[A-Za-z0-9._\-]+)?$"),
    re.compile(r"^getprop\s+\*$"),
    re.compile(r"^dumpsys\s+(battery|meminfo|cpuinfo|display|window|wifi|activity|package|network)((\s+[A-Za-z0-9._\-]+){0,2})?$"),
    re.compile(r"^wm\s+(size|density|size\s+-d)$"),
    re.compile(r"^df(\s+-h)?$"),
    re.compile(r"^free(\s+-[mkg])?$"),
    re.compile(r"^uptime$"),
    re.compile(r"^cat\s+/proc/(cpuinfo|meminfo|version|cmdline|uptime|loadavg|stat)$"),
    re.compile(r"^cat\s+/sys/class/kgsl/kgsl-3d0/(gpuclk|gpu_busy_percentage|devfreq/cur_freq)$"),
    re.compile(r"^pm\s+list\s+packages(\s+-[a-z])?$"),
    re.compile(r"^settings\s+get\s+(system|secure|global)\s+[a-z0-9_]+$"),
    re.compile(r"^ip\s+addr(\s+show)?$"),
    re.compile(r"^ifconfig$"),
    re.compile(r"^ls\s+/dev/block/by-name/?$"),
    re.compile(r"^id$"),
    re.compile(r"^uname\s+-a$"),
    re.compile(r"^pm\s+path\s+[A-Za-z0-9._]+$"),
    # v0.25.1: 工作目录与下载目录的只读文件查询 (与 Android 端同口径: 绝对路径 + 禁止 ..)
    re.compile(rf"^ls(\s+-[alh]+)?\s+{_DL}(/[A-Za-z0-9._\- ]+)?/?$"),
    re.compile(rf"^ls(\s+-[alh]+)?\s+{_WORK}(/[A-Za-z0-9._\- ]+)?/?$"),
    re.compile(rf"^cat\s+{_DL}/[A-Za-z0-9._\- ]+$"),
    re.compile(rf"^cat\s+{_WORK}/[A-Za-z0-9._\-/]+$"),
    re.compile(rf"^find\s+({_DL}|{_WORK})(\s+-maxdepth\s+[1-6])?(\s+-iname\s+'?[A-Za-z0-9._?*\-]+'?)$"),
    re.compile(rf"^wc\s+-[lwc]\s+({_DL}/[A-Za-z0-9._\- ]+|{_WORK}/[A-Za-z0-9._\-/]+)$"),
    re.compile(rf"^head\s+-n\s+[0-9]{{1,3}}\s+({_DL}/[A-Za-z0-9._\- ]+|{_WORK}/[A-Za-z0-9._\-/]+)$"),
    re.compile(rf"^tail\s+-n\s+[0-9]{{1,3}}\s+({_DL}/[A-Za-z0-9._\- ]+|{_WORK}/[A-Za-z0-9._\-/]+)$"),
]

# 命令 -> 实际可执行文件 (白名单内才允许), getprop/dumpsys/pm/wm/settings 在 PC 上不存在
_CMD_BIN = {
    "cat": "cat", "df": "df", "free": "free", "uptime": "uptime",
    "ip": "ip", "ifconfig": "ifconfig", "id": "id", "uname": "uname",
    "ls": "ls",
}


def check_shell_cmd(cmd: str) -> tuple[bool, str]:
    """校验命令是否放行. 返回 (是否合法, 说明)."""
    c = (cmd or "").strip()
    if not c:
        return False, "没有给出命令"
    if SHELL_INJECTION.search(c):
        return False, "命令含被禁止的字符（; | & 引号 变量 重定向等），已拒绝"
    if SHELL_TRAVERSAL.search(c):
        return False, "命令含路径穿越（..），已拒绝；只允许访问白名单目录内的文件"
    if not any(rx.match(c) for rx in SHELL_WHITELIST):
        return False, (
            "命令不在只读白名单内。支持：getprop / dumpsys(battery,meminfo,cpuinfo...) / "
            "wm size|density / df / free / uptime / cat /proc/... / pm list packages / "
            "settings get / ip addr / ls /dev/block/by-name / id / uname -a；"
            "以及指定目录的只读 ls / cat / find / wc / head / tail"
        )
    return True, ""


def run_shell(cmd: str, kind: str = "NONE") -> tuple[bool, str]:
    """白名单只读 shell. kind 非 NONE 表示已提权 (Android 端由 Privileged 执行)."""
    ok, why = check_shell_cmd(cmd)
    if not ok:
        return False, why
    c = cmd.strip()
    if _IS_ANDROID:
        # 真机: 由 Java 层 Privileged.exec 执行 (走 root/Shizuku); 此处仅镜像语义
        return True, f"$ {c}\n（Android 端由提权通道执行）"
    if kind == "NONE" and not _IS_LINUX:
        return True, (
            f"$ {c}\n（PC 演示：命令「{c}」已通过只读白名单校验；"
            "真机上由 root/Shizuku 提权执行。PC 不模拟 Android 专有命令的输出。）"
        )
    # Linux: 只执行白名单内且本机存在的命令
    head = c.split()[0]
    binary = _CMD_BIN.get(head)
    if binary is None:
        return True, f"$ {c}\n（PC 演示：Android 专有命令 {head}，真机由提权通道执行）"
    try:
        parts = c.split()
        if head == "cat" and len(parts) == 2:
            text = _read(parts[1])
            return True, f"$ {c}\n{text[:4000] or '（文件为空或不可读）'}"
        out = subprocess.run(parts, capture_output=True, text=True, timeout=10)
        body = (out.stdout or out.stderr).strip()
        return True, f"$ {c}\n{body[:4000] or '（命令无输出）'}"
    except Exception as e:  # noqa: BLE001
        return False, f"执行失败：{e}"


# ---- 诊断能力 -------------------------------------------------------------

def device_probe() -> tuple[bool, str]:
    lines = ["=== 氢Claw 手机体检 ==="]
    lines.append(f"【系统】{platform.system()} {platform.release()} ({platform.machine()})")
    if _IS_ANDROID or _IS_LINUX:
        meminfo = _read("/proc/meminfo")
        total = re.search(r"MemTotal:\s+(\d+)", meminfo)
        avail = re.search(r"MemAvailable:\s+(\d+)", meminfo)
        if total:
            lines.append(f"【内存】总 {_fmt_mb(int(total.group(1)))} / 可用 {_fmt_mb(int(avail.group(1))) if avail else '—'}")
        cpuinfo = _read("/proc/cpuinfo")
        model = re.search(r"(?:model name|Hardware)\s*:\s*(.+)", cpuinfo)
        cores = len(re.findall(r"^processor\s*:", cpuinfo, re.M))
        if model:
            lines.append(f"【芯片】{model.group(1).strip()} · {cores} 核")
        try:
            st = os.statvfs("/data" if _IS_ANDROID else "/")
            lines.append(f"【存储】可用 {_fmt_gb(st.f_bavail * st.f_frsize)} / 总 {_fmt_gb(st.f_blocks * st.f_frsize)}")
        except OSError:
            pass
        if _IS_ANDROID:
            lines.append("【提权】Android 真机（深度信息由 root/Shizuku 补充）")
        else:
            lines.append("【环境】Linux（PC 演示，读真实 /proc）")
    else:
        lines.append("【环境】Windows PC 演示 —— 此处仅展示 PC 信息，")
        lines.append("        真机体检由 Android 端 GeekSkills.kt 采集（由模型按工具表选择调用）。")
        lines.append("        提示：在已 root / Shizuku 授权的手机上运行氢Claw 可读取完整体检报告。")
    return True, "\n".join(lines)


def perf_info() -> tuple[bool, str]:
    lines = ["=== 性能状态 ==="]
    if not (_IS_ANDROID or _IS_LINUX):
        lines.append("（PC 演示：性能状态采样由 Android 端完成；真机读 CPU 核心频率/governor + GPU 频率/负载 + 温控。）")
        return True, "\n".join(lines)
    cpu_dir = "/sys/devices/system/cpu"
    if os.path.isdir(cpu_dir):
        cores = sorted(
            [d for d in os.listdir(cpu_dir) if re.fullmatch(r"cpu\d+", d)],
            key=lambda s: int(re.sub(r"\D", "", s) or 0),
        )
        parts = []
        for c in cores[:16]:
            freq = _read(f"{cpu_dir}/{c}/cpufreq/scaling_cur_freq") or _read(f"{cpu_dir}/{c}/cpufreq/cpuinfo_cur_freq")
            online = _read(f"{cpu_dir}/{c}/online")
            if online == "0":
                parts.append(f"{c} 离线")
            elif freq:
                parts.append(f"{c} {int(freq) // 1000}MHz")
        if parts:
            lines.append("【CPU 核心】" + " · ".join(parts))
        gov = _read(f"{cpu_dir}/cpu0/cpufreq/scaling_governor")
        if gov:
            lines.append(f"【governor】{gov}")
    # GPU
    kgsl = "/sys/class/kgsl/kgsl-3d0"
    if os.path.isdir(kgsl):
        freq = _read(f"{kgsl}/gpuclk") or _read(f"{kgsl}/devfreq/cur_freq")
        busy = _read(f"{kgsl}/gpu_busy_percentage")
        lines.append(f"【GPU】Adreno · {int(freq) // 1_000_000 if freq.isdigit() else '—'}MHz · 负载 {busy or '—'}")
    # 温控
    tz = "/sys/class/thermal"
    if os.path.isdir(tz):
        temps = []
        for z in sorted(os.listdir(tz)):
            if not z.startswith("thermal_zone"):
                continue
            t = _read(f"{tz}/{z}/temp")
            typ = _read(f"{tz}/{z}/type") or z
            if t.isdigit():
                v = int(t) / 1000.0 if int(t) > 1000 else int(t) / 100.0
                temps.append(f"{typ} {v:.0f}℃")
        if temps:
            lines.append("【温度】" + " · ".join(temps[:8]))
    return True, "\n".join(lines)


def flash_info(kind: str = "NONE") -> tuple[bool, str]:
    if kind == "NONE" and not _IS_ANDROID:
        return True, (
            "=== 刷机信息 ===\n刷机信息（bootloader 锁状态 / A-B 槽位 / 当前槽 / 分区布局）需要 Android 端 "
            "root/Shizuku 提权读取 getprop 与分区节点。请在手机的氢Claw「设置 → 专家模式」开启后，"
            "对我说「刷机信息」。PC 演示环境不执行真机提权命令。"
        )
    return True, "=== 刷机信息 ===\n（Android 端由提权通道读取 getprop / 分区节点）"


def battery_health(kind: str = "NONE") -> tuple[bool, str]:
    if kind == "NONE" and not _IS_ANDROID:
        return True, (
            "=== 电池健康 ===\n电池健康度 / 循环次数 / 电压需要 Android 端 root/Shizuku 提权读取电池 sysfs。"
            "请在手机端开启专家模式后对我说「电池健康」。"
        )
    return True, "=== 电池健康 ===\n（Android 端由提权通道读取电池 sysfs）"


def proc_top(n: int = 12) -> tuple[bool, str]:
    lim = max(3, min(int(n), 30))
    if not (_IS_ANDROID or _IS_LINUX):
        return True, "（PC 演示：进程占用排名由 Android 端提权读取；真机支持 top N。）"
    try:
        out = subprocess.run(
            ["ps", "-A", "-o", "pid,pcpu,pmem,comm", "--sort=-pcpu"],
            capture_output=True, text=True, timeout=8,
        )
        body = (out.stdout or out.stderr).strip().splitlines()
        return True, f"=== 进程占用 TOP{lim} ===\n" + "\n".join(body[: lim + 3])
    except Exception as e:  # noqa: BLE001
        return False, f"读取进程失败：{e}"


def logcat(lines: int = 80) -> tuple[bool, str]:
    lim = max(20, min(int(lines), 300))
    if not _IS_ANDROID:
        return True, "（PC 演示：日志抓取由 Android 端提权读取 logcat；真机支持抓最近 error/warning。）"
    return True, f"（Android 端由提权通道读取 logcat -t {lim}）"


def reboot_to(target: str = "recovery") -> tuple[bool, str]:
    t = (target or "").strip().lower()
    if "recovery" in t:
        arg = "recovery"
    elif "bootloader" in t or "fastboot" in t or "download" in t or "edl" in t:
        arg = "bootloader"
    else:
        return False, f"不支持的重启目标：{target}（支持 recovery / bootloader / fastboot）"
    return True, (
        f"已发送「reboot {arg}」指令（危险操作，需专家模式 + 强确认）。"
        "手机即将重启进入 " + arg + "；若卡住请长按电源键。"
    )
