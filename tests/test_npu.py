"""NPU 适配层镜像测试 (v0.12.0): SoC→NPU 识别 / 运行时探测 / 降级链 / 诊断口径."""

from __future__ import annotations

import pytest

from hclaw import gpu
from hclaw.npu import (
    InferBackend, InferPref, NpuTier, NpuVendor, probe, resolve, resolve_onnx, spec, summary_line,
)


# ---------------- 1. SoC → NPU 单元映射 (与 gpu.CHIP_FAMILIES 同口径) ----------------

@pytest.mark.parametrize("soc, hardware, unit_contains, tier", [
    ("SM8750", "sun", "HTP v79", NpuTier.FLAGSHIP),
    ("SM8850", "sunrise", "HTP v79", NpuTier.FLAGSHIP),
    ("SM8650", "pineapple", "HTP v75", NpuTier.HIGH),
    ("SM8635", "crow", "HTP v75", NpuTier.HIGH),
    ("SM8550", "kalama", "HTP v73", NpuTier.HIGH),
    ("SM8250", "kona", "Hexagon 698", NpuTier.LEGACY),
    ("MT6991Z", "mt6991", "APU 890", NpuTier.FLAGSHIP),
    ("MT8799", "", "APU 890", NpuTier.FLAGSHIP),   # 部分 ROM 把 9500s 报成 MT8799
    ("MT6991", "mt6991", "APU 890", NpuTier.FLAGSHIP),
    ("MT6989", "", "APU 790", NpuTier.HIGH),
    ("MT6899", "", "APU", NpuTier.MID),
])
def test_soc_maps_to_npu(soc, hardware, unit_contains, tier):
    s = spec(soc, hardware)
    assert s is not None
    assert unit_contains in s.unit
    assert s.tier is tier


def test_mediatek_vendor_is_mediatek_not_qualcomm():
    """MT6991Z 必须先命中联发科专属档, 不能被顺带判成骁龙/其它."""
    s = spec("MT6991Z")
    assert s is not None and s.vendor is NpuVendor.MEDIATEK


def test_samsung_is_not_snapdragon():
    """SAMSUNG 含子串 SUN, 不能因此被当成骁龙去推 Hexagon/QNN."""
    s = spec("Exynos 2500", "s5e9955", "SAMSUNG")
    assert s is None or s.vendor is not NpuVendor.QUALCOMM


def test_unknown_soc_has_no_npu_spec():
    assert spec("Unisoc T820", "ums9620", "") is None


def test_vendor_fallback_keeps_family_unknown():
    """识别到厂商但没匹配系列时, 兜底只给阵营, 不编具体型号."""
    s = spec("SM7550", "")   # 7 系骁龙, 不在特调表
    assert s is not None
    assert s.vendor is NpuVendor.QUALCOMM
    assert "未" in s.unit or "未识别" in s.family


# ---------------- 2. 运行时探测: v0.20.0 NPU 执行已搁置, 只审计 ----------------

def test_runtime_not_bundled_by_default():
    pr = probe("SM8650")
    assert pr.hardware is True
    assert pr.runtime_bundled is False
    assert pr.usable is False
    assert "已搁置" in pr.reason


def test_nnapi_present_still_not_usable():
    """系统有 NNAPI 也不能当作能跑 GGUF —— 结论必须如实说降级."""
    pr = probe("MT6991Z", nnapi=True, onnx_nnapi=True)
    assert pr.nnapi is True
    assert pr.usable is False
    assert "0 节点下沉" in pr.reason


def test_runtime_bundled_but_executor_missing():
    """即使把运行库打进包, NPU 执行路线仍搁置."""
    pr = probe("SM8750", runtime_bundled=True, bundled_libs=("libqnnhtpv79.so",))
    assert pr.runtime_bundled is True
    assert pr.usable is False
    assert "未接入执行器" in pr.reason


def test_probe_unknown_soc_reason():
    pr = probe("Unisoc T820")
    assert pr.hardware is False
    assert pr.unit_label.startswith("无")
    assert "未识别" in pr.reason


# ---------------- 3. 降级链 ----------------

def test_cpu_only_forces_cpu():
    d = resolve("cpu", "sd8g3", "SM8650")
    assert d.backend is InferBackend.CPU
    assert d.plan.backend_pref == "cpu"
    assert any("只用 CPU" in c for c in d.chain)


def test_gpu_only_forces_vulkan_even_if_auto_would_pick_cpu():
    d = resolve("gpu", "auto", "Unisoc T820")
    assert d.backend is InferBackend.GPU
    assert d.plan.backend_pref == "vulkan"


def test_auto_picks_generic_vulkan_for_known_soc():
    d = resolve("auto", "auto", "SM8650")
    assert d.backend is InferBackend.GPU
    assert d.plan.mode is gpu.GpuMode.VULKAN


def test_auto_falls_to_cpu_for_unknown_soc():
    d = resolve("auto", "auto", "Unisoc T820")
    assert d.backend is InferBackend.CPU
    assert d.plan.mode is gpu.GpuMode.CPU


def test_backend_enum_has_no_npu():
    """v0.20.0 起后端枚举只有 GPU / CPU，杜绝任何 InferBackend=NPU 的虚假宣称。"""
    assert {b.value for b in InferBackend} == {"gpu", "cpu"}


def test_auto_never_claims_npu():
    """AUTO 下即使有运行库与 NNAPI 也不允许出现 backend=NPU."""
    for soc in ("SM8750", "SM8650", "MT6991Z", "MT6991", "MT6989"):
        d = resolve("auto", "auto", soc, runtime_bundled=True, bundled_libs=("libQnnHtp.so",), nnapi=True)
        assert d.backend in (InferBackend.GPU, InferBackend.CPU)
        assert any("NPU 已搁置" in c for c in d.chain)


def test_resolve_onnx_never_claims_npu():
    """动态 KV 生成实测 0 节点下沉，ONNX 决策链必须如实标 CPU。"""
    d = resolve_onnx("auto", "auto", "SM8550", onnx_runtime=True, nnapi_supported=True)
    assert d.backend is InferBackend.CPU
    assert any("0 节点下沉" in c for c in d.chain)


def test_chain_always_explains_why():
    d = resolve("auto", "auto", "MT6991Z")
    assert len(d.chain) >= 3
    assert "芯片识别" in d.chain[0]
    assert "NPU 审计" in d.chain[1]


# ---------------- 4. 展示口径 ----------------

def test_summary_line_states_degradation():
    line = summary_line("SM8650")
    assert "Hexagon" in line
    assert "未接入执行" in line


def test_summary_line_unknown():
    assert summary_line("Unisoc T820") == "NPU：未识别 · 未接入执行"


def test_pref_from_key_defaults_auto():
    assert InferPref.from_key(None) is InferPref.AUTO
    assert InferPref.from_key("nonsense") is InferPref.AUTO
    assert InferPref.from_key("cpu") is InferPref.CPU_ONLY
