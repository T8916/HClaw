"""命令行入口: version / probe / profile / demo."""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from . import __version__, __codename__
from .profile import (
    DeviceSpec, BandwidthClass, UFSVersion, RuntimeSample, profile_device, maybe_degrade,
)
from .tools import ToolRegistry
from .agent import Agent
from .device import pc_device_info, pc_device_summary
from .llm import build_llm, ScriptedLLM, recommend_model_size


class DemoBackend:
    """演示后端: 模拟屏幕点击, 无真实设备操作."""

    def __init__(self):
        self.screen = "登录页: [输入框] [登录按钮]"
        self.log: list[str] = []

    def read_ui(self) -> str:
        return self.screen

    def screenshot(self) -> bytes:
        return b"\x89PNG\r\n\x1a\n" + b"fake"

    def tap(self, target: str) -> str:
        self.log.append(f"tap({target})")
        self.screen = f"已进入: {target}"
        return f"已点击 {target}"

    def input_text(self, text: str) -> str:
        self.log.append(f"input({text})")
        return f"已输入 {text}"

    def launch_app(self, package: str) -> str:
        self.log.append(f"launch({package})")
        return f"已启动 {package}"

    def read_notification(self, limit: int = 10) -> str:
        return "通知: 无（PC 演示环境不接收手机通知）"

    def _resolve(self, raw: str) -> tuple[Path | None, str]:
        root = Path.cwd().resolve()
        s = (raw or "").strip()
        if not s or s == ".":
            return root, ""
        if s.startswith("/") or ".." in s or "\\" in s:
            return None, f"只允许工作目录内的相对路径，拒绝：{raw}"
        p = (root / s).resolve()
        if p != root and root not in p.parents:
            return None, f"路径越出工作目录，已拒绝：{raw}"
        return p, ""

    def read_file(self, path: str) -> str:
        p, err = self._resolve(path)
        if err: return err
        if not p.is_file(): return f"没有这个文件：{path}"
        if p.stat().st_size > 2 * 1024 * 1024:
            return "文件超过 2MB 上限，已拒绝（避免撑爆内存与模型上下文）"
        with p.open("r", encoding="utf-8", errors="replace") as f:
            text = f.read(6001)
        if "\x00" in text:
            return "这是二进制文件，不支持按文本读取"
        return f"=== {path} ===\n" + text[:6000] + (
            "\n…（已截断，仅显示前 6000 字符）" if len(text) > 6000 else "")

    def list_dir(self, path: str = "") -> str:
        p, err = self._resolve(path)
        if err: return err
        if not p.is_dir(): return f"目录不存在：{path}"
        items = sorted(p.iterdir(), key=lambda x: (not x.is_dir(), x.name.lower()))[:100]
        return "=== 目录 " + (path or ".") + " ===\n" + "\n".join(
            f"• {x.name}  {'[目录]' if x.is_dir() else str(x.stat().st_size) + 'B'}" for x in items
        ) or "（空目录）"

    def find_file(self, query: str, path: str = "") -> str:
        if not query or len(query) > 60 or any(c in query for c in "\\/:*?\"<>|"):
            return "查找关键词不合法"
        p, err = self._resolve(path)
        if err: return err
        hits = [str(x.relative_to(p)) for x in p.rglob("*") if query.lower() in x.name.lower()][:40]
        return "=== 找到 %d 项 ===\n%s" % (len(hits), "\n".join(hits)) if hits else f"没找到包含「{query}」的文件"

    def write_file(self, path: str, text: str, append: bool = False) -> str:
        p, err = self._resolve(path)
        if err: return err
        if len(text) > 65536: return "内容超过 64KB 上限"
        (append and p.open("a", encoding="utf-8") or p.open("w", encoding="utf-8")).write(text)
        return f"已写入 {path}（{p.stat().st_size} 字节）"

    def copy_file(self, src: str, dst: str) -> str:
        a, e1 = self._resolve(src)
        b, e2 = self._resolve(dst)
        if e1: return e1
        if e2: return e2
        if not a.is_file(): return f"源文件不存在：{src}"
        if a.stat().st_size > 2 * 1024 * 1024: return "源文件超过 2MB 上限，已拒绝"
        b.parent.mkdir(parents=True, exist_ok=True)
        b.write_bytes(a.read_bytes())
        return f"已复制 {src} → {dst}（{b.stat().st_size} 字节）"

    def swipe(self, direction: str) -> str:
        return f"已滑动 {direction}"

    def set_setting(self, key: str, value: str) -> str:
        self.log.append(f"set_setting({key}={value})")
        return f"已设置 {key}={value}"

    def press_key(self, key: str) -> str:
        self.log.append(f"press_key({key})")
        return f"已按下系统键 {key}"

    def force_stop(self, package: str) -> str:
        self.log.append(f"force_stop({package})")
        return f"已强行停止 {package}"

    def device_info(self) -> str:
        """本机信息 (v0.3.0): 直接返回 PC 本机真实摘要."""
        return pc_device_summary()

    def web_search(self, query: str) -> str:
        """联网搜索 (v0.4.0, 演示): 离线固定结果, 不实际联网; 真联网用 hclaw.web.search_web."""
        return f"搜索「{query}」的结果（演示）：\n1. 示例结果 A\n   https://example.com/a\n   演示摘要 A"

    def fetch_url(self, url: str) -> str:
        """读取网页 (v0.4.0, 演示): 离线固定结果 (真联网用 hclaw.web.fetch_url)."""
        return f"标题：示例网页\n正文摘要：这是 {url} 的演示正文（离线演示，不联网）。"

    def weather(self, city: str = "") -> str:
        """查天气 (v0.5.0): 真联网 (Open-Meteo); 失败抛异常由网关兜底成"执行失败: ..."."""
        from .web import weather
        ok, msg = weather(city)
        if not ok:
            raise RuntimeError(msg)
        return msg

    def list_apps(self) -> str:
        """已装应用 (v0.5.0, PC 演示): 扫描本机应用目录."""
        from .skills import list_installed_apps
        return list_installed_apps()

    def install_apk(self, path: str = "") -> str:
        """安装 APK (v0.5.1, PC 演示): PC 无 pm install, 返回明确指引 (真机走 root/Shizuku)."""
        if not path:
            return ("要安装哪个 APK？请给出：① 文件路径（如 /sdcard/Download/xx.apk）；"
                    "② 下载链接（https://.../xx.apk）；③ 或文件名关键词。"
                    "（PC 演示环境没有 Android 包管理器，安装请在手机端执行）")
        return (f"PC 演示环境无法静默安装 APK（目标：{path}）。"
                "真机上由 root/Shizuku 执行 pm install；错误码会翻译成人话返回。")

    # v0.6.0 手机场景技能 (PC 演示实现)
    def calc(self, expr: str = "") -> str:
        from .skills import safe_calc
        return safe_calc(expr)

    def date_time(self, what: str = "") -> str:
        from .skills import date_time_info
        return date_time_info(what)

    def battery(self) -> str:
        from .skills import battery_info
        return battery_info()

    def copy_text(self, text: str = "") -> str:
        from .skills import copy_text_info
        return copy_text_info(text)

    def open_app(self, name: str = "") -> str:
        from .skills import open_app_info
        return open_app_info(name)

    def random(self, spec: str = "") -> str:
        from .skills import random_info
        return random_info(spec)

    def stop_app(self, name: str = "") -> str:
        from .skills import stop_app_info
        return stop_app_info(name)

    def system_switch(self, key: str = "", on: str = "true", value: str = "") -> str:
        from .skills import system_switch_info
        return system_switch_info(key, on, value)

    # v0.7.0 极客诊断 (PC 演示: 调 geek.py, Linux 读真实 /proc, Windows 给说明)
    def device_probe(self) -> str:
        from .geek import device_probe
        return device_probe()[1]

    def perf_info(self) -> str:
        from .geek import perf_info
        return perf_info()[1]

    def flash_info(self) -> str:
        from .geek import flash_info
        return flash_info()[1]

    def battery_health(self) -> str:
        from .geek import battery_health
        return battery_health()[1]

    def proc_top(self) -> str:
        from .geek import proc_top
        return proc_top()[1]

    def logcat(self, lines: int = 80) -> str:
        from .geek import logcat
        return logcat(lines)[1]

    def run_shell(self, cmd: str = "") -> str:
        from .geek import run_shell
        return run_shell(cmd)[1]

    def reboot_to(self, target: str = "recovery") -> str:
        from .geek import reboot_to
        return reboot_to(target)[1]

    # v0.9.0 ADB 通道 (PC 演示: 校验并给出真机将执行的等价命令)
    def adb_tap(self, x: str = "", y: str = "") -> str:
        from .adb import tap_cmd
        ok, msg = tap_cmd(x, y)
        return f"（PC 演示）真机将执行：{msg}" if ok else f"拒绝：{msg}"

    def adb_swipe(self, direction: str = "", x1: str = "", y1: str = "", x2: str = "", y2: str = "", ms: str = "300") -> str:
        from .adb import swipe_cmd
        ok, msg = swipe_cmd(direction, x1, y1, x2, y2, ms, screen=(1080, 2400))
        return f"（PC 演示）真机将执行：{msg}" if ok else f"拒绝：{msg}"

    def adb_text(self, text: str = "") -> str:
        from .adb import text_cmd
        ok, msg = text_cmd(text)
        return f"（PC 演示）真机将执行：{msg}" if ok else f"拒绝：{msg}"

    def adb_key(self, key: str = "") -> str:
        from .adb import key_cmd
        ok, msg = key_cmd(key)
        return f"（PC 演示）真机将执行：{msg}" if ok else f"拒绝：{msg}"

    def adb_open(self, name: str = "") -> str:
        return f"（PC 演示）真机会先把「{name}」解析为包名，再 monkey 启动"

    def adb_dump(self) -> str:
        from .adb import dump_cmd
        return f"（PC 演示）真机将执行：{dump_cmd()[1]}"

    # 控制通道
    def channel_info(self) -> str:
        return ("（PC 演示）控制通道：无障碍=host 模拟；root/Shizuku/ADB 仅 Android 端真实检测。\n"
                "真机上点主界面右上「通道」可查看状态、切换优先级并自检。")

    def channel_test(self) -> str:
        return ("（PC 演示）控制通道自检：\n【无障碍】演示环境不可用\n【Root】不适用\n"
                "【Shizuku】不适用\n【ADB 通道】Android 端需专家模式（root/Shizuku）")

    def open_control_panel(self) -> str:
        return "（PC 演示）Android 端会打开「控制通道中心」面板（主界面右上「通道」也可打开）"


def cmd_version(args):
    print(f"{__codename__} (HydrogenClaw) v{__version__}")
    print("端侧受限 Agent：设备感知 + 能力网关 + 可插拔 LLM")


def cmd_probe(args):
    """输出内置机型预设的探测结果 (v0.0.1 用预设, v0.2 接真机探测)."""
    presets = [
        ("骁龙865 / 8GB LPDDR4X / UFS3.1",
         DeviceSpec("SM8250", 4700, BandwidthClass.LPDDR4X, UFSVersion.UFS31, npu_gen=1)),
        ("骁龙8 Gen3 / 12GB LPDDR5X / UFS4.0",
         DeviceSpec("SM8650", 9500, BandwidthClass.LPDDR5X, UFSVersion.UFS40, npu_gen=2)),
        ("骁龙8e6 / 16GB LPDDR6 / UFS5.0",
         DeviceSpec("SM8950", 13500, BandwidthClass.LPDDR6, UFSVersion.UFS50,
                    npu_gen=3, gpu_matrix_unit=True)),
        ("中端6GB / 无NPU",
         DeviceSpec("mid", 3800, BandwidthClass.LPDDR4X, UFSVersion.UFS31)),
        ("低端3GB",
         DeviceSpec("low", 2100, BandwidthClass.LPDDR4X, UFSVersion.UFS31)),
    ]
    print(f"{'机型':36} {'能力档':6} {'实测档':6} {'prefill':8} {'decode':7} {'后端':12} {'模型'}")
    print("-" * 100)
    for name, spec in presets:
        p = profile_device(spec)
        print(f"{name:36} {p.tier_capability.value:6} {p.tier_effective.value:6} "
              f"{p.tier_prefill.value:8} {p.tier_decode.value:7} "
              f"{p.config.backend:12} {p.config.model or 'cloud'}")


def cmd_profile(args):
    spec = DeviceSpec(
        args.soc, args.mem,
        BandwidthClass(args.bandwidth),
        UFSVersion(args.ufs),
        npu_gen=args.npu,
        gpu_matrix_unit=args.matrix,
    )
    sample = RuntimeSample(cpu_tg=args.cpu_tg, gpu_tg=args.gpu_tg, gpu_oom=args.gpu_oom)
    p = profile_device(spec, sample if (args.cpu_tg or args.gpu_tg or args.gpu_oom) else None)
    print(p.to_json())
    if args.save:
        p.save(args.save)
        print(f"\n已保存: {args.save}", file=sys.stderr)


def cmd_models(args):
    """列出可选模型与后端 (v0.0.1 仅展示, 不下载)."""
    print("LLM 后端 (--llm):")
    print("  scripted   默认, 零依赖, 脚本模拟, 用于跑通骨架")
    print("  llamacpp   本地 GGUF, 需 pip install llama-cpp-python")
    print("  http       OpenAI 兼容接口, 连 Ollama / llama-server / LM Studio")
    print()
    print("模型选择 (来自架构讨论, 均 Apache 2.0):")
    print("  MiniCPM5-2B Q4_K_M   ~1.3GB  主模型首选, Agentic 能力最强, 中文好")
    print("  Qwen3.5-2B  Q4_K_M   ~1.3GB  综合均衡, 生态最全")
    print("  Gemma 4 E2B Q4       ~1.5GB  原生多模态, 适合识屏")
    print("  BotPsy-0.8B q4_k_m   ~0.53GB 工具调用专用, 建议作门卫/reflex")
    print("  Qwen3.5-0.8B Q4_K_M  ~0.53GB 通用门卫, 意图/风险分类")
    print()
    rec = recommend_model_size(args.mem)
    print(f"本机可用内存 {args.mem}MB -> 推荐模型文件 <= {rec['max_mb']}MB ({rec['tier']} 级, Q4_K_M)")
    print()
    print("示例:")
    print("  python -m hclaw.cli demo                              # 默认脚本, 不加载模型")
    print("  python -m hclaw.cli demo --llm llamacpp --model-path /models/MiniCPM5-2B-Q4_K_M.gguf")
    print("  python -m hclaw.cli demo --llm http --base-url http://127.0.0.1:11434/v1 --no-grammar")


def cmd_device(args):
    """输出本机信息 (PC 端探测, v0.3.0): 与 Android DeviceInfo 同口径, 也给模型当设备上下文."""
    info = pc_device_info()
    print(f"{__codename__} (HydrogenClaw) v{__version__} — 本机信息")
    print(f"系统: {info['os']}   主机名: {info['host']}")
    print(f"CPU: {info['cpu']} ({info['cores']} 核)")
    if info["mem_total_mb"]:
        print(f"内存: 总 {info['mem_total_mb']}MB, 可用 {info['mem_avail_mb']}MB")
    if info["disk_total_mb"]:
        print(f"磁盘: 总 {info['disk_total_mb']}MB, 可用 {info['disk_free_mb']}MB")
    print(f"Python: {info['python']}")
    print(f"\n摘要 (注入 prompt / device_info 返回):\n{pc_device_summary()}")


def cmd_gpu(args):
    """GPU 推理方案: 按 SoC 型号/平台代号模拟芯片识别并输出装配方案 (v0.8.0)."""
    from .gpu import (
        GpuMode, MODE_TITLES, resolve, mode_hint, chip_family_label, detect_chip_family,
    )
    kw = dict(soc_model=args.soc, hardware=args.hardware, board=args.board, soc_maker=args.maker)
    mode = GpuMode.from_key(args.mode)
    plan = resolve(mode, **kw)
    fam = detect_chip_family(**kw)
    print(f"{__codename__} (HydrogenClaw) v{__version__} — GPU 推理方案")
    print(f"芯片识别: {chip_family_label(**kw)}" +
          (f"    系列 ID: {fam.id}" if fam else "    未列入系列表"))
    print(f"模式: {mode.key} → {plan.label}")
    print(f"参数: 后端 {plan.backend_pref} · GPU 层 {plan.gpu_layers} · n_ctx {plan.n_ctx}"
          f" · 线程 {plan.n_threads} · batch {plan.n_batch} · ubatch {plan.n_ubatch}")
    print(f"说明: {plan.note}")
    if args.all:
        print("\n各档位可用性:")
        for m in GpuMode:
            p = resolve(m, **kw)
            print(f"  [{m.key:10s}] {MODE_TITLES[m]}")
            print(f"      → {p.label} · {mode_hint(m, **kw)}")
    print("\n提示: 仅保留通用 Vulkan / OpenCL / CPU 档；GPU 加载失败自动回退 CPU。")


def cmd_demo(args):
    spec = DeviceSpec("SM8250", 4700, BandwidthClass.LPDDR4X,
                      UFSVersion.UFS31, npu_gen=1)
    profile = profile_device(spec)
    backend = DemoBackend()

    # 模型可选: 默认 scripted, 零依赖; 真模型按参数构造
    if args.llm == "scripted":
        llm = ScriptedLLM([
            '{"action": "tap", "params": {"target": "登录按钮"}}',
            '{"action": "input_text", "params": {"text": "hello"}}',
        ])
    else:
        kwargs = dict(
            base_url=args.base_url,
            model=args.model,
            supports_grammar=not args.no_grammar,
        )
        if args.llm == "llamacpp":
            if not args.model_path:
                print("错误: --llm llamacpp 需要 --model-path 指定 GGUF 文件", file=sys.stderr)
                raise SystemExit(2)
            kwargs["model_path"] = args.model_path
        llm = build_llm(args.llm, **kwargs)

    agent = Agent(profile, ToolRegistry(), backend, llm,
                  confirm_cb=lambda a, p: True,
                  device_summary=pc_device_summary())

    print(f"{__codename__} demo - 设备档位 {profile.tier_effective.value}")
    print(f"LLM 后端: {llm.describe()}")
    print(f"本机信息: {pc_device_summary()}\n")
    print("核心工具集:")
    print(agent.system_prompt())
    print("\n运行单步链路...\n")

    steps = args.steps if args.llm != "scripted" else 2
    for i in range(steps):
        r = agent.step()
        print(f"步骤 {i+1}: {r.action} {r.params}")
        print(f"  决策={r.decision.value} 成功={r.success} 结果={r.detail}")

    if hasattr(llm, "last_used_grammar"):
        print(f"\nGBNF grammar 实际生效: {llm.last_used_grammar}")
    print(f"后端操作记录: {backend.log}")
    print(f"最终屏幕: {backend.screen}")


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="hclaw", description=f"{__codename__} v{__version__}")
    sub = p.add_subparsers(dest="cmd")

    sub.add_parser("version", help="显示版本").set_defaults(func=cmd_version)
    sub.add_parser("probe", help="内置机型定级预览").set_defaults(func=cmd_probe)
    sub.add_parser("device", help="本机信息 (PC 端真实探测)").set_defaults(func=cmd_device)

    gp = sub.add_parser("gpu", help="GPU 推理方案预览 (按 SoC 型号/平台代号识别)")
    gp.add_argument("--soc", default="", help="SoC 型号, 如 SM8650 / MT6991 / SM8750")
    gp.add_argument("--hardware", default="", help="平台代号, 如 pineapple / sun / kona / mt6989")
    gp.add_argument("--board", default="", help="板级名 (可选)")
    gp.add_argument("--maker", default="", help="SoC 厂商 (可选, 如 Qualcomm / MediaTek)")
    gp.add_argument("--mode", default="auto", help="auto / vulkan / opencl / cpu (旧版特调 key 会自动归到 auto)")
    gp.add_argument("--all", action="store_true", help="列出所有档位的可用性")
    gp.set_defaults(func=cmd_gpu)

    pp = sub.add_parser("profile", help="为指定设备生成 profile")
    pp.add_argument("--soc", default="unknown")
    pp.add_argument("--mem", type=int, default=4700, help="空闲可用内存 MB")
    pp.add_argument("--bandwidth", default="LPDDR4X",
                    choices=[b.value for b in BandwidthClass])
    pp.add_argument("--ufs", default="3.1", choices=[u.value for u in UFSVersion])
    pp.add_argument("--npu", type=int, default=0, help="NPU 代际 0-3")
    pp.add_argument("--matrix", action="store_true", help="GPU 是否带矩阵单元")
    pp.add_argument("--cpu-tg", type=float, default=0.0)
    pp.add_argument("--gpu-tg", type=float, default=0.0)
    pp.add_argument("--gpu-oom", action="store_true")
    pp.add_argument("--save", help="保存 profile 到 JSON 文件")
    pp.set_defaults(func=cmd_profile)

    mp = sub.add_parser("models", help="列出可选模型与后端")
    mp.add_argument("--mem", type=int, default=4700, help="可用内存 MB, 用于推荐模型档位")
    mp.set_defaults(func=cmd_models)

    dm = sub.add_parser("demo", help="跑通单步 agent 链路 (模型可选)")
    dm.add_argument("--llm", default="scripted", choices=["scripted", "llamacpp", "http"],
                    help="LLM 后端, 默认 scripted 零依赖")
    dm.add_argument("--model-path", help="llamacpp 的 GGUF 文件路径")
    dm.add_argument("--base-url", default="http://127.0.0.1:8080/v1",
                    help="http 后端地址 (llama-server / Ollama)")
    dm.add_argument("--model", default="local", help="http 后端的模型名")
    dm.add_argument("--no-grammar", action="store_true",
                    help="http 后端不用 GBNF (Ollama 不支持时用 json_object 兜底)")
    dm.add_argument("--steps", type=int, default=3, help="运行步数 (真模型)")
    dm.set_defaults(func=cmd_demo)
    return p


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if not getattr(args, "func", None):
        parser.print_help()
        return 0
    args.func(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
