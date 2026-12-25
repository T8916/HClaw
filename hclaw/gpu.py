"""GPU 推理装配方案 (PC 端镜像, 与 Android GpuProfile.kt 同口径).

v0.5.0 引入; v0.8.0 曾按芯片系列设 8 个「特调」档, 但它们与通用 Vulkan 的后端与
全层卸载完全一致, 只差未逐机标定的 nCtx/nUbatch 初版预设, 实际效果无区别。
v0.19.0 收敛为 4 档: AUTO / VULKAN / OPENCL / CPU, 由用户自行在 Vulkan / OpenCL 间选择。

芯片系列识别表 (CHIP_FAMILIES) 保留给设备信息 / NPU 诊断显示市售名, 不再影响 GPU 档位:
  - 骁龙 865 系列       SM8250 / kona            (865 / 865+ / 870)
  - 骁龙 8 Gen 2 系列   SM8550 / kalama
  - 骁龙 8 Gen 3 系列   SM8650 / SM8635 / pineapple / crow (含 8s Gen 3 及 -AC 变体)
  - 骁龙 8 Elite 系列   SM8750 / SM8850 / sun / sunrise (含 -AC 变体)
  - 天玑 9300 系列      MT6989                   (9300 / 9300+)
  - 天玑 9400 系列      MT6991                   (9400 / 9400+, 不含 Z 后缀)
  - 天玑 9500s          MT6991Z / MT8799         (部分 ROM 上报 MT8799, 归此档)
  - 天玑 8400 / 8500 系列 MT6899 / MT6899Z       (8400 / 8500 各变体同 Part Number)

识别输入为 SoC 型号 + 平台代号 + 厂商字符串 (对应 Android 的
Build.SOC_MODEL / HARDWARE / BOARD / SOC_MANUFACTURER).
"""

from __future__ import annotations

import re
from dataclasses import dataclass, replace
from enum import Enum


class GpuMode(Enum):
    AUTO = "auto"
    VULKAN = "vulkan"
    OPENCL = "opencl"
    CPU = "cpu"

    @property
    def key(self) -> str:
        return self.value

    @classmethod
    def from_key(cls, key: str | None) -> "GpuMode":
        for m in cls:
            if m.value == key:
                return m
        return cls.AUTO


MODE_TITLES: dict[GpuMode, str] = {
    GpuMode.AUTO: "自动（按芯片选择，推荐）",
    GpuMode.VULKAN: "通用 GPU · Vulkan（高通 Adreno / 联发科 Mali）",
    GpuMode.OPENCL: "通用 GPU · OpenCL（Adreno 备选，绕开 Vulkan 驱动问题）",
    GpuMode.CPU: "只用 CPU（兼容性最好）",
}


@dataclass(frozen=True)
class GpuPlan:
    mode: GpuMode
    backend_pref: str   # "vulkan" / "opencl" / "cpu"
    gpu_layers: int     # -1 = 全部层
    n_ctx: int
    n_threads: int
    n_batch: int
    n_ubatch: int
    label: str
    note: str

    @property
    def uses_gpu(self) -> bool:
        return self.backend_pref != "cpu"

    def as_cpu(self) -> "GpuPlan":
        """加载/推理失败时的 CPU 兜底方案 (上下文与线程沿用当前)."""
        return replace(
            self, mode=GpuMode.CPU, backend_pref="cpu", gpu_layers=0,
            label="CPU 兜底", note="GPU 方案不可用，已自动回退 CPU",
        )


@dataclass(frozen=True)
class ChipFamily:
    id: str
    family: str
    pattern: re.Pattern[str]
    aliases: str = ""   # 同 Part Number 的市售变体, 仅作追溯记录, 不显示在 UI


# 仅用于市售芯片名显示 (设备信息 / NPU 诊断), 不参与 GPU 档位选择.
CHIP_FAMILIES: tuple[ChipFamily, ...] = (
    ChipFamily("sd8elite", "骁龙 8 Elite 系列", re.compile(r"SM8750|SM8850|\bSUN\b|\bSUNRISE\b"),
               "8 Elite / 8 Elite Gen 5 / for Galaxy (-AC)"),
    ChipFamily("sd8g3", "骁龙 8 Gen 3 系列", re.compile(r"SM8650|SM8635|PINEAPPLE|\bCROW\b"),
               "8 Gen 3 / 8s Gen 3 / for Galaxy (-AC)"),
    ChipFamily("sd8g2", "骁龙 8 Gen 2 系列", re.compile(r"SM8550|KALAMA"),
               "8 Gen 2 / for Galaxy (-AC)"),
    ChipFamily("sd865", "骁龙 865 系列", re.compile(r"SM8250|KONA"),
               "865 / 865+ / 870"),
    ChipFamily("d9500s", "天玑 9500s", re.compile(r"MT6991Z|K6991Z|MT8799|K8799"),
               "9500s"),
    ChipFamily("d9400", "天玑 9400 系列", re.compile(r"MT6991(?!Z)|K6991(?!Z)"),
               "9400 / 9400+"),
    ChipFamily("d9300", "天玑 9300 系列", re.compile(r"MT6989|K6989"),
               "9300 / 9300+"),
    ChipFamily("d84008500", "天玑 8400 / 8500 系列", re.compile(r"MT6899|K6899"),
               "8400 / 8400 Ultra / 8400 Max / 8500 / 8500 Ultra / 8500 Elite"),
)

_SNAPDRAGON_RE = re.compile(r"\bSM\d|\bSDM\d|\bMSM\d|\bAPQ\d|QCOM|QUALCOMM|KALAMA|KONA|TARO|PINEAPPLE|\bSUN\b|\bSUNRISE\b|\bPARROT\b")
_MEDIATEK_RE = re.compile(r"\bMT\d|MTK|MEDIATEK|DIMENSITY|K698|K69\d")


def _haystack(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> str:
    return " ".join(x for x in (soc_model, hardware, board, soc_maker) if x).upper()


def is_snapdragon(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> bool:
    return bool(_SNAPDRAGON_RE.search(_haystack(soc_model, hardware, board, soc_maker)))


def is_mediatek(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> bool:
    return bool(_MEDIATEK_RE.search(_haystack(soc_model, hardware, board, soc_maker))) and not is_snapdragon(
        soc_model, hardware, board, soc_maker)


def detect_chip_family(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> ChipFamily | None:
    hay = _haystack(soc_model, hardware, board, soc_maker)
    for s in CHIP_FAMILIES:
        if s.pattern.search(hay):
            return s
    return None


def chip_family_label(soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> str:
    model = soc_model or hardware
    s = detect_chip_family(soc_model, hardware, board, soc_maker)
    if s:
        return f"{s.family}（{model}）"
    if is_snapdragon(soc_model, hardware, board, soc_maker):
        return f"高通骁龙（{model}）"
    if is_mediatek(soc_model, hardware, board, soc_maker):
        return f"联发科天玑（{model}）"
    return f"{soc_maker or '未知厂商'} {model}".strip()


def cpu_default() -> GpuPlan:
    return GpuPlan(
        GpuMode.CPU, "cpu", 0, 2048, 4, 512, 512,
        "CPU 推理", "全机型可用，兼容性最好",
    )


def vulkan_generic() -> GpuPlan:
    return GpuPlan(
        GpuMode.VULKAN, "vulkan", -1, 2048, 4, 512, 512,
        "通用 GPU · Vulkan",
        "全层卸载到 GPU（高通 Adreno / 联发科 Mali 通用）；驱动不支持时自动回退 CPU",
    )


def opencl_generic() -> GpuPlan:
    return replace(
        vulkan_generic(),
        mode=GpuMode.OPENCL, backend_pref="opencl",
        label="通用 GPU · OpenCL",
        note="Adreno OpenCL 备选路径；用于绕开部分机型 Vulkan 驱动 shader 链接失败（速度未必快于 CPU）",
    )


def resolve(mode: GpuMode | str = GpuMode.AUTO,
            soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> GpuPlan:
    """根据模式与芯片信息决定实际方案. mode 可为 GpuMode 或 key 字符串."""
    if isinstance(mode, str):
        mode = GpuMode.from_key(mode)
    if mode is GpuMode.AUTO:
        # v0.25.6: MT8799 / Mali-G925 上 Vulkan 全层卸载实测 1.0 tok/s、PSS 3.02GB
        # (Graphics 2.84GB)，同机 CPU 8.1 tok/s、1.87GB → AUTO 仅对骁龙选 Vulkan。
        if is_snapdragon(soc_model, hardware, board, soc_maker):
            return vulkan_generic()
        return cpu_default()
    if mode is GpuMode.VULKAN:
        return vulkan_generic()
    if mode is GpuMode.OPENCL:
        return opencl_generic()
    return cpu_default()


def mode_hint(mode: GpuMode,
              soc_model: str = "", hardware: str = "", board: str = "", soc_maker: str = "") -> str:
    kwargs = dict(soc_model=soc_model, hardware=hardware, board=board, soc_maker=soc_maker)
    if mode is GpuMode.AUTO:
        extra = (
            "（联发科 Mali 的 Vulkan 全层卸载实测极慢且显存占用约 3GB，默认 CPU；可手动切 Vulkan 尝试，或连外部 HTTP 模型）"
            if is_mediatek(**kwargs) else ""
        )
        return f"当前芯片：{chip_family_label(**kwargs)} → 自动选用「{resolve(GpuMode.AUTO, **kwargs).label}」{extra}"
    if mode is GpuMode.VULKAN:
        if is_snapdragon(**kwargs):
            return f"当前芯片 {chip_family_label(**kwargs)} 支持 Vulkan 通用 GPU 方案"
        if is_mediatek(**kwargs):
            return "联发科 Mali 上 Vulkan 可能极慢且显存占用高（MT8799/Mali-G925 实测 1.0 tok/s、PSS 3.02GB）；卡顿请改「CPU 推理」或外部 HTTP 模型"
        return f"当前芯片 {chip_family_label(**kwargs)} 未识别为骁龙/天玑；仍可手动尝试（模拟器为 SwiftShader 软件 Vulkan）"
    if mode is GpuMode.OPENCL:
        return "厂商 OpenCL 备选路径（仅高通 Adreno，需 uses-native-library 声明）；用于绕开 Vulkan 驱动崩溃，速度未必快于 CPU；联发科 Mali 不支持，会自动回退 CPU"
    return "关闭 GPU 加速，全部在 CPU 上推理"
