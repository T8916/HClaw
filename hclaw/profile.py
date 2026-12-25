"""设备能力定级: 多维短板原则 + 双档位模型.

来自架构讨论的关键决策:
  - 定级依据是"实测可用能力", 不是 SoC 型号 + 标称内存.
  - 四个维度 (内存容量 / 内存规格 / 处理器 / UFS) 不可交换:
      硬门槛决定档位上界 (容量不足 = 物理不可能);
      软修正决定同档内部的具体配置 (规格低 = 变慢).
  - 双档位: prefill 由 NPU 代际 + 带宽决定, decode 由容量 + 带宽 + UFS 决定.
  - 理论档 tier_capability (给用户看) 与实测档 tier_effective (运行时用) 分离.
"""

from __future__ import annotations

from dataclasses import dataclass, field, asdict
from enum import Enum
import json
from pathlib import Path


class Tier(str, Enum):
    """四档配置. 数值越大能力越强, 便于取 min()."""

    C = "C"   # <2.5GB 可用: 不跑主模型
    B = "B"   # 2.5-4.5GB: 0.5-1B Q4, 2K ctx, 纯 CPU
    A = "A"   # 4.5-7GB:  1.5-2B Q4, 4K ctx, GPU prefill 或纯 CPU
    S = "S"   # >=7GB:    3-4B Q4, 8K ctx, GPU prefill + NPU aux

    @classmethod
    def order(cls) -> dict["Tier", int]:
        return {cls.C: 0, cls.B: 1, cls.A: 2, cls.S: 3}

    def index(self) -> int:
        return self.order()[self]

    def lower(self) -> "Tier":
        """降一档, 用于运行时降级."""
        seq = [Tier.C, Tier.B, Tier.A, Tier.S]
        return seq[max(0, self.index() - 1)]

    @staticmethod
    def minimum(*tiers: "Tier") -> "Tier":
        """短板原则: 取最低档."""
        o = Tier.order()
        return min(tiers, key=lambda t: o[t])


class BandwidthClass(str, Enum):
    LPDDR4X = "LPDDR4X"
    LPDDR5 = "LPDDR5"
    LPDDR5X = "LPDDR5X"
    LPDDR6 = "LPDDR6"


class UFSVersion(str, Enum):
    UFS31 = "3.1"
    UFS40 = "4.0"
    UFS41 = "4.1"
    UFS50 = "5.0"


@dataclass
class DeviceSpec:
    """静态规格输入 (开机探测或内置白名单)."""

    soc: str
    avail_mem_mb: int
    bandwidth: BandwidthClass = BandwidthClass.LPDDR4X
    ufs: UFSVersion = UFSVersion.UFS31
    npu_gen: int = 0            # 0 = 无 NPU; 1 = Hexagon 698 级; 2 = 8 Gen2 级; 3 = 更新
    gpu_matrix_unit: bool = False   # Adreno 是否含矩阵单元 (旗舰新架构才有)
    thermal_sustain: str = "short"  # "short" 短突发 / "long" 可持续散热


@dataclass
class RuntimeSample:
    """微基准实测数据 (0.5B 探测模型跑出来的)."""

    cpu_pp: float = 0.0          # 预填 t/s
    cpu_tg: float = 0.0          # 生成 t/s
    gpu_pp: float = 0.0
    gpu_tg: float = 0.0
    gpu_oom: bool = False
    driver_version: str = ""


@dataclass
class Config:
    """一份可直接下发给推理运行时的配置."""

    tier: Tier
    model: str | None
    quant: str
    ctx: int
    kv_quant: str
    backend: str        # "cpu" / "gpu-prefill" / "cloud"
    threads: int
    ngl: int
    npu_aux: bool
    moe_streaming: bool
    max_output_tokens: int


# 每档的默认配置 (软修正的基准线)
_TIER_CONFIG: dict[Tier, dict] = {
    Tier.S: dict(quant="Q4_K_M", ctx=8192, kv_quant="q8", backend="gpu-prefill",
                 threads=6, ngl=99, npu_aux=True, moe_streaming=True, max_output_tokens=512),
    Tier.A: dict(quant="Q4_K_M", ctx=4096, kv_quant="q8", backend="gpu-prefill",
                 threads=4, ngl=99, npu_aux=True, moe_streaming=False, max_output_tokens=256),
    Tier.B: dict(quant="Q4_K_M", ctx=2048, kv_quant="q8", backend="cpu",
                 threads=4, ngl=0, npu_aux=False, moe_streaming=False, max_output_tokens=128),
    Tier.C: dict(quant="Q4_K_M", ctx=0, kv_quant="q8", backend="cloud",
                 threads=0, ngl=0, npu_aux=False, moe_streaming=False, max_output_tokens=128),
}

_MODEL_BY_TIER: dict[Tier, str | None] = {
    Tier.S: "MiniCPM5-2B",     # A 档跑 2B; S 档可升 3-4B, 这里留 2B 作保守默认
    Tier.A: "MiniCPM5-2B",
    Tier.B: "Qwen3.5-0.8B",
    Tier.C: None,
}


def _mem_tier(avail_mb: int) -> Tier:
    """硬门槛: 空闲可用内存 (不是标称总内存)."""
    if avail_mb < 2500:
        return Tier.C
    if avail_mb < 4500:
        return Tier.B
    if avail_mb < 7000:
        return Tier.A
    return Tier.S


def _bandwidth_soft_tier(bw: BandwidthClass) -> int:
    """内存规格软修正分 (同档内调整)."""
    return {
        BandwidthClass.LPDDR4X: 0,
        BandwidthClass.LPDDR5: 1,
        BandwidthClass.LPDDR5X: 2,
        BandwidthClass.LPDDR6: 3,
    }[bw]


def grade_prefill(spec: DeviceSpec) -> Tier:
    """预填档: 由 NPU 代际 + GPU 能力决定.

    prefill 是算力瓶颈 (不是带宽), 所以走 NPU/GPU 中较强的那条路:
      - NPU gen3 / GPU 带矩阵单元 -> S
      - NPU gen1-2 / 普通 GPU     -> A
      - 都没有                    -> B
    865 的 Adreno 650 虽无矩阵单元, 但预填仍快 20-50%, 所以给 A.
    """
    npu_score = spec.npu_gen          # 0/1/2/3
    gpu_score = 3 if spec.gpu_matrix_unit else 1
    score = max(npu_score, gpu_score)
    return Tier.B if score == 0 else (Tier.S if score >= 3 else Tier.A)


def grade_decode(spec: DeviceSpec) -> Tier:
    """生成档: 硬门槛由可用内存决定; 带宽只做同档软修正, 不直接降档.

    decode 是带宽瓶颈, 但"规格低 = 变慢"属于软修正, 应在同档内调后端/量化,
    而不是把 A 档机器踢到 B. 只有 LPDDR6 这种代差才给升档 (支撑 MoE).
    """
    mem = _mem_tier(spec.avail_mem_mb)
    if spec.bandwidth == BandwidthClass.LPDDR6 and mem == Tier.A:
        return Tier.S
    return mem


def build_config(tier: Tier, tier_prefill: Tier, tier_decode: Tier,
                 sample: RuntimeSample | None = None,
                 allow_gpu_prefill: bool = True) -> Config:
    """按短板档位 + 实测修正, 生成运行时配置.

    allow_gpu_prefill: 设备是否真有可用的 NPU/GPU 加速能力. 无加速硬件的
    中端机即使 prefill 档打分偏高, 也必须回退纯 CPU.
    """
    base = dict(_TIER_CONFIG[tier])
    base["model"] = _MODEL_BY_TIER[tier]
    base["tier"] = tier

    # GPU offload 决策: OOM 或实测 tg 明显变慢则回退 CPU.
    if sample is not None:
        if sample.gpu_oom:
            base["backend"] = "cpu"
            base["ngl"] = 0
        elif sample.gpu_tg > 0 and sample.cpu_tg > 0 and sample.gpu_tg < sample.cpu_tg * 0.9:
            base["backend"] = "cpu"   # tg 明显变差 -> 退回 CPU
            base["ngl"] = 0

    # 无加速硬件的中端机: 强制纯 CPU, 不管 prefill 档打分多高.
    # 但 C 档例外 —— 它本就不跑主模型, backend=cloud 要保留.
    if not allow_gpu_prefill and base["backend"] != "cloud":
        base["backend"] = "cpu"
        base["ngl"] = 0

    # prefill 档高但 decode 档低: 典型 Agent 形状, 保留 GPU 做预填
    elif tier_prefill.index() > tier_decode.index() and base["backend"] == "cpu" and sample is None:
        base["backend"] = "gpu-prefill"
        base["ngl"] = 99

    # UFS 5.0 + LPDDR6 才允许 MoE streaming
    return Config(**base)


@dataclass
class DeviceProfile:
    """设备档案: 所有运行时决策读它."""

    spec: DeviceSpec
    tier_capability: Tier           # 理论档 (UI 显示)
    tier_effective: Tier            # 实测档 (运行时用)
    tier_prefill: Tier
    tier_decode: Tier
    config: Config
    sample: RuntimeSample = field(default_factory=RuntimeSample)
    degrade_count: int = 0

    def to_dict(self) -> dict:
        d = asdict(self)
        # Enum 序列化为值
        d["tier_capability"] = self.tier_capability.value
        d["tier_effective"] = self.tier_effective.value
        d["tier_prefill"] = self.tier_prefill.value
        d["tier_decode"] = self.tier_decode.value
        d["config"]["tier"] = self.config.tier.value
        d["spec"]["bandwidth"] = self.spec.bandwidth.value
        d["spec"]["ufs"] = self.spec.ufs.value
        return d

    def to_json(self) -> str:
        return json.dumps(self.to_dict(), ensure_ascii=False, indent=2)

    @classmethod
    def from_json(cls, text: str) -> "DeviceProfile":
        d = json.loads(text)
        spec = DeviceSpec(
            soc=d["spec"]["soc"],
            avail_mem_mb=d["spec"]["avail_mem_mb"],
            bandwidth=BandwidthClass(d["spec"]["bandwidth"]),
            ufs=UFSVersion(d["spec"]["ufs"]),
            npu_gen=d["spec"].get("npu_gen", 0),
            gpu_matrix_unit=d["spec"].get("gpu_matrix_unit", False),
            thermal_sustain=d["spec"].get("thermal_sustain", "short"),
        )
        sd = d.get("sample", {})
        sample = RuntimeSample(**{k: sd[k] for k in RuntimeSample.__dataclass_fields__ if k in sd})
        prefill = Tier(d["tier_prefill"])
        decode = Tier(d["tier_decode"])
        cfg_d = dict(d["config"])
        cfg_d["tier"] = Tier(cfg_d["tier"])
        config = Config(**cfg_d)
        return cls(
            spec=spec,
            tier_capability=Tier(d["tier_capability"]),
            tier_effective=Tier(d["tier_effective"]),
            tier_prefill=prefill,
            tier_decode=decode,
            config=config,
            sample=sample,
            degrade_count=d.get("degrade_count", 0),
        )

    def save(self, path: str | Path) -> None:
        Path(path).write_text(self.to_json(), encoding="utf-8")

    @classmethod
    def load(cls, path: str | Path) -> "DeviceProfile":
        return cls.from_json(Path(path).read_text(encoding="utf-8"))


def profile_device(spec: DeviceSpec, sample: RuntimeSample | None = None) -> DeviceProfile:
    """主入口: 规格 -> 双档位 -> 短板总档 -> 配置."""
    prefill = grade_prefill(spec)
    decode = grade_decode(spec)
    capability = Tier.minimum(prefill, decode, _mem_tier(spec.avail_mem_mb))
    effective = capability
    if sample is not None and sample.cpu_tg > 0 and sample.cpu_tg < 8.0:
        # 实测生成太慢 -> 实测档降一级
        effective = capability.lower()

    has_accel = spec.npu_gen >= 1 or spec.gpu_matrix_unit
    # MoE streaming: 只有 LPDDR6 + UFS5.0 + S 档才开放
    config = build_config(effective, prefill, decode, sample, allow_gpu_prefill=has_accel)
    if not (spec.bandwidth == BandwidthClass.LPDDR6 and spec.ufs == UFSVersion.UFS50
            and effective == Tier.S):
        config.moe_streaming = False

    return DeviceProfile(
        spec=spec,
        tier_capability=capability,
        tier_effective=effective,
        tier_prefill=prefill,
        tier_decode=decode,
        config=config,
        sample=sample or RuntimeSample(),
    )


def maybe_degrade(profile: DeviceProfile, observed_tg: float) -> bool:
    """运行时降级: 连续 3 次 tg 低于档案基线 80% 则降一档.

    返回是否发生了降级. 有滞后机制, 避免来回抖动.
    """
    baseline = profile.sample.cpu_tg
    if baseline <= 0:
        baseline = {Tier.S: 15.0, Tier.A: 12.0, Tier.B: 18.0, Tier.C: 0.0}[profile.tier_effective]
    if baseline <= 0:
        return False

    if observed_tg >= baseline * 0.8:
        profile.degrade_count = 0
        return False

    profile.degrade_count += 1
    if profile.degrade_count >= 3:
        profile.tier_effective = profile.tier_effective.lower()
        has_accel = profile.spec.npu_gen >= 1 or profile.spec.gpu_matrix_unit
        profile.config = build_config(profile.tier_effective, profile.tier_prefill,
                                      profile.tier_decode, profile.sample,
                                      allow_gpu_prefill=has_accel)
        profile.degrade_count = 0
        return True
    return False
