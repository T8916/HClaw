"""NPU 硬件识别与审计层 (PC 端镜像, 与 Android NpuProfile.kt 同口径).

v0.20.0: NPU 执行路线已搁置, 本模块只做事实识别与审计, 不宣称任何 NPU 执行能力:
  1. 识别: SoC → NPU 单元 / 定位 / 所需运行时 (SPECS, 与 hclaw/gpu.py 的 CHIP_FAMILIES 一一对应);
  2. 探测: 记录运行时线索 (包内运行库、NNAPI 特性、ORT EP), 不代表能用于生成;
  3. 决策: 仅 GPU / CPU, 每一步带原因, 供诊断卡与思考轨迹复用.

证据: SM8550 / MT8799 双机实测动态 KV 生成 0 节点下沉; ggml-hexagon v73 裸机 PoC
虽跑通, 但 IDL ABI 不兼容主线、无 Linux 构建机重编 skel、App 加载未验, 暂不接主线。
详见 docs/NPU.md 与 docs/evidence/2026-12-25-sm8550-htp0-poc.md.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from enum import Enum

from . import gpu


class NpuVendor(Enum):
    QUALCOMM = "qualcomm"
    MEDIATEK = "mediatek"
    UNKNOWN = "unknown"

    @property
    def label(self) -> str:
        return {
            NpuVendor.QUALCOMM: "高通 Hexagon",
            NpuVendor.MEDIATEK: "联发科 APU",
            NpuVendor.UNKNOWN: "未识别厂商",
        }[self]


class NpuTier(Enum):
    FLAGSHIP = "flagship"
    HIGH = "high"
    MID = "mid"
    LEGACY = "legacy"

    @property
    def label(self) -> str:
        return {
            NpuTier.FLAGSHIP: "旗舰级",
            NpuTier.HIGH: "高端",
            NpuTier.MID: "中端",
            NpuTier.LEGACY: "旧旗舰",
        }[self]


@dataclass(frozen=True)
class NpuSpec:
    family: str
    vendor: NpuVendor
    unit: str
    tier: NpuTier
    runtime: str
    runtime_api: str
    note: str = ""


# 顺序与 hclaw/gpu.py 的 CHIP_FAMILIES / Android GpuProfile.kt 保持一致.
SPECS: tuple[tuple[re.Pattern[str], NpuSpec], ...] = (
    (
        re.compile(r"SM8750|SM8850|\bSUN\b|\bSUNRISE\b"),
        NpuSpec("骁龙 8 Elite 系列", NpuVendor.QUALCOMM, "Hexagon NPU（HTP v79）", NpuTier.FLAGSHIP,
                "QNN（Qualcomm AI Engine Direct / Genie）", "QNN HTP v79",
                "SM8750 / SM8850：NPU 与 GPU 共享大内存，跑 1.5B~3B 最有价值的一档"),
    ),
    (
        re.compile(r"SM8650|SM8635|PINEAPPLE|\bCROW\b"),
        NpuSpec("骁龙 8 Gen 3 系列", NpuVendor.QUALCOMM, "Hexagon NPU（HTP v75）", NpuTier.HIGH,
                "QNN（Qualcomm AI Engine Direct / Genie）", "QNN HTP v75",
                "SM8650 / SM8635：主流存量旗舰，QNN 工具链成熟度好"),
    ),
    (
        re.compile(r"SM8550|KALAMA"),
        NpuSpec("骁龙 8 Gen 2 系列", NpuVendor.QUALCOMM, "Hexagon NPU（HTP v73）", NpuTier.HIGH,
                "QNN（Qualcomm AI Engine Direct / Genie）", "QNN HTP v73",
                "SM8550：HTP 版本较旧，部分新算子需回退 CPU"),
    ),
    (
        re.compile(r"SM8250|KONA"),
        NpuSpec("骁龙 865 系列", NpuVendor.QUALCOMM, "Hexagon 698（HTP v66）", NpuTier.LEGACY,
                "QNN / SNPE", "QNN HTP v66",
                "SM8250：老驱动 + 老 HTP，接入收益低于成本，仅登记不推荐"),
    ),
    (
        re.compile(r"MT6991Z|K6991Z|MT8799|K8799"),
        NpuSpec("天玑 9500s", NpuVendor.MEDIATEK, "APU 890（NeuroPilot）", NpuTier.FLAGSHIP,
                "MediaTek NeuroPilot", "NeuroPilot Gen-AI / APU 890",
                "MT6991Z / MT8799：与 9400 同档 APU"),
    ),
    (
        re.compile(r"MT6991(?!Z)|K6991(?!Z)"),
        NpuSpec("天玑 9400 系列", NpuVendor.MEDIATEK, "APU 890（NeuroPilot）", NpuTier.FLAGSHIP,
                "MediaTek NeuroPilot", "NeuroPilot Gen-AI / APU 890",
                "MT6991（9400 / 9400+）：需 NeuroPilot 转换后的模型产物"),
    ),
    (
        re.compile(r"MT6989|K6989"),
        NpuSpec("天玑 9300 系列", NpuVendor.MEDIATEK, "APU 790（NeuroPilot）", NpuTier.HIGH,
                "MediaTek NeuroPilot", "NeuroPilot / APU 790",
                "MT6989（9300 / 9300+）：公开 LLM 部署样例少于高通"),
    ),
    (
        re.compile(r"MT6899|K6899"),
        NpuSpec("天玑 8400 / 8500 系列", NpuVendor.MEDIATEK, "APU（8400 / 8500 系列，具体型号以厂商为准）", NpuTier.MID,
                "MediaTek NeuroPilot", "NeuroPilot（型号口径未核实）",
                "MT6899 / MT6899Z：中高端 APU，优先级低于旗舰档"),
    ),
)


@dataclass(frozen=True)
class NpuProbe:
    spec: NpuSpec | None
    nnapi: bool
    runtime_bundled: bool
    bundled_libs: tuple[str, ...] = ()
    reason: str = ""
    # v0.14.0: 通用通道 —— onnxruntime 是否在包里、其 NNAPI EP 是否可用
    onnx_runtime: bool = False
    onnx_nnapi: bool = False

    @property
    def hardware(self) -> bool:
        return self.spec is not None

    @property
    def usable(self) -> bool:
        """v0.20.0: NPU 执行已搁置, 本包无任何可生成用 NPU 通道, 恒为 False。"""
        return False

    @property
    def via_onnx(self) -> bool:
        return False

    @property
    def unit_label(self) -> str:
        return self.spec.unit if self.spec else "无（未识别到 NPU）"

    @property
    def runtime_label(self) -> str:
        return self.spec.runtime if self.spec else "—"


def _haystack(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> str:
    return " ".join(x for x in (soc_model, hardware, board, soc_maker) if x).upper()


def spec(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> NpuSpec | None:
    """按 SoC 型号/平台代号识别 NPU 规格 (未命中时做厂商级兜底, 不编型号)."""
    hay = _haystack(soc_model, hardware, board, soc_maker)
    for pattern, s in SPECS:
        if pattern.search(hay):
            return s
    kw = dict(soc_model=soc_model, hardware=hardware, board=board, soc_maker=soc_maker)
    if gpu.is_snapdragon(**kw):
        return NpuSpec("高通骁龙（未细分系列）", NpuVendor.QUALCOMM, "Hexagon NPU（型号未识别）", NpuTier.MID,
                       "QNN（Qualcomm AI Engine Direct）", "QNN HTP（版本待探测）",
                       "按厂商判定为骁龙但未匹配系列，代际需真机诊断确认")
    if gpu.is_mediatek(**kw):
        return NpuSpec("联发科天玑（未细分系列）", NpuVendor.MEDIATEK, "APU（型号未识别）", NpuTier.MID,
                       "MediaTek NeuroPilot", "NeuroPilot（版本待探测）",
                       "按厂商判定为天玑但未匹配系列，代际需真机诊断确认")
    return None


def probe(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "",
          runtime_bundled: bool = False, bundled_libs: tuple[str, ...] = (),
          nnapi: bool = False, onnx_runtime: bool = False, onnx_nnapi: bool = False) -> NpuProbe:
    """识别 + 运行时线索 + 人话结论 (v0.20.0: 只审计, 不宣称可生成用 NPU 通道)."""
    s = spec(soc_model, hardware, board, soc_maker)
    family = gpu.chip_family_label(soc_model, hardware, board, soc_maker)
    tail = "NPU 执行已搁置（v0.20.0）：双机实测动态 KV 生成 0 节点下沉，当前只走 GPU/CPU；详见 docs/NPU.md"
    if s is None:
        reason = f"未识别到 NPU（{family} 不在识别表内）。{tail}"
    elif onnx_nnapi:
        reason = (f"已识别 {s.unit}；ORT 的 NNAPI EP 在包内但只接 fp32+静态形状图，"
                  f"动态 KV 生成不可用。{tail}")
    elif runtime_bundled:
        libs = "、".join(bundled_libs) if bundled_libs else "（未列名）"
        reason = f"已识别 {s.unit}；包内有专用运行库（{libs}），但未接入执行器。{tail}"
    elif not onnx_runtime:
        reason = f"已识别 {s.unit}；本 APK 未内置 onnxruntime。{tail}"
    else:
        reason = f"已识别 {s.unit}；本机无 NNAPI（API < 27）。{tail}"
    return NpuProbe(s, nnapi, runtime_bundled, tuple(bundled_libs), reason,
                    onnx_runtime=onnx_runtime, onnx_nnapi=onnx_nnapi)


class InferPref(Enum):
    AUTO = "auto"
    GPU_ONLY = "gpu"
    CPU_ONLY = "cpu"

    @property
    def label(self) -> str:
        return {
            InferPref.AUTO: "自动（GPU → CPU，NPU 未接入）",
            InferPref.GPU_ONLY: "只用 GPU（Vulkan / OpenCL）",
            InferPref.CPU_ONLY: "只用 CPU（最省电、最兼容）",
        }[self]

    @classmethod
    def from_key(cls, key: str | None) -> "InferPref":
        for p in cls:
            if p.value == key:
                return p
        return cls.AUTO


class InferBackend(Enum):
    GPU = "gpu"
    CPU = "cpu"

    @property
    def label(self) -> str:
        return {InferBackend.GPU: "GPU · Vulkan / OpenCL", InferBackend.CPU: "CPU"}[self]


@dataclass(frozen=True)
class InferDecision:
    pref: InferPref
    backend: InferBackend
    plan: gpu.GpuPlan
    chain: tuple[str, ...] = field(default=())

    def one_line(self) -> str:
        return f"后端 {self.backend.label} · {self.plan.label}"


def resolve(pref: str | InferPref = InferPref.AUTO,
            gpu_mode: str | gpu.GpuMode = gpu.GpuMode.AUTO,
            soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "",
            runtime_bundled: bool = False, nnapi: bool = False,
            bundled_libs: tuple[str, ...] = ()) -> InferDecision:
    """解析最终后端: 仅 GPU / CPU, 每一步写进 chain (供诊断卡/思考轨迹)."""
    p = pref if isinstance(pref, InferPref) else InferPref.from_key(pref)
    pr = probe(soc_model, hardware, board, soc_maker, runtime_bundled, bundled_libs, nnapi)
    chain = [f"芯片识别：{gpu.chip_family_label(soc_model, hardware, board, soc_maker)}",
             f"NPU 审计：{pr.reason}"]

    if p is InferPref.CPU_ONLY:
        chain.append("偏好=只用 CPU → 关闭 GPU")
        return InferDecision(p, InferBackend.CPU, gpu.cpu_default(), tuple(chain))

    if p is InferPref.GPU_ONLY:
        chain.append("偏好=只用 GPU → 通用 Vulkan 全层卸载")
        return InferDecision(p, InferBackend.GPU, gpu.vulkan_generic(), tuple(chain))

    chain.append("NPU 已搁置 → 进入 GPU 自动档")
    plan = gpu.resolve(gpu_mode, soc_model, hardware, board, soc_maker)
    backend = InferBackend.GPU if plan.uses_gpu else InferBackend.CPU
    chain.append(f"GPU 自动档命中：{plan.label}" if backend is InferBackend.GPU
                 else f"GPU 档位落 CPU（芯片未识别或已选 CPU）：{plan.label}")
    return InferDecision(p, backend, plan, tuple(chain))


def summary_line(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "",
                 runtime_bundled: bool = False, onnx_nnapi: bool = False) -> str:
    pr = probe(soc_model, hardware, board, soc_maker, runtime_bundled,
               onnx_nnapi=onnx_nnapi)
    if pr.spec is None:
        return "NPU：未识别 · 未接入执行"
    return f"NPU：{pr.spec.unit} · {pr.spec.tier.label} · 未接入执行（GPU/CPU）"


def resolve_onnx(pref: str | InferPref = InferPref.AUTO,
                 gpu_mode: str | gpu.GpuMode = gpu.GpuMode.AUTO,
                 soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "",
                 onnx_runtime: bool = True, nnapi_supported: bool = True) -> InferDecision:
    """ONNX 后端专用决策链 (v0.20.0): 动态 KV 生成实测 0 节点下沉, 一律如实标 CPU."""
    p = pref if isinstance(pref, InferPref) else InferPref.from_key(pref)
    s = spec(soc_model, hardware, board, soc_maker)
    plan = gpu.resolve(gpu_mode, soc_model, hardware, board, soc_maker)
    chain = [f"芯片识别：{gpu.chip_family_label(soc_model, hardware, board, soc_maker)} · "
             f"{(s.unit if s else '未识别 NPU')}"]

    if p is InferPref.GPU_ONLY:
        chain.append("偏好=只用 GPU：ONNX 侧无 GPU EP，实际仍是 CPU（想要 GPU 请切 GGUF 后端）")
        return InferDecision(p, InferBackend.CPU, plan, tuple(chain))
    if p is InferPref.CPU_ONLY:
        chain.append("偏好=只用 CPU → 不加载 NNAPI EP（省电，也方便做对照基准）")
        return InferDecision(p, InferBackend.CPU, gpu.cpu_default(), tuple(chain))
    if not onnx_runtime:
        chain.append("包里没有 onnxruntime → 本次无法用 ONNX 后端")
        return InferDecision(p, InferBackend.CPU, plan, tuple(chain))
    chain.append("NPU 执行已搁置：动态 KV 图实测 0 节点下沉 → ONNX 本次按 CPU 执行")
    return InferDecision(p, InferBackend.CPU, plan, tuple(chain))
