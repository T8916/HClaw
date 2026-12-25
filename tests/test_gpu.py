"""GPU 推理方案镜像测试 (v0.19.0): 4 档收敛 / 芯片系列识别 / AUTO / 回退 / CLI."""

from __future__ import annotations

import pytest

from hclaw.gpu import (
    CHIP_FAMILIES, GpuMode, MODE_TITLES, chip_family_label, cpu_default,
    detect_chip_family, is_mediatek, is_snapdragon, mode_hint, opencl_generic,
    resolve, vulkan_generic,
)


# ---------------- 档位收敛 (v0.19.0) ----------------

def test_only_four_modes():
    assert [m.key for m in GpuMode] == ["auto", "vulkan", "opencl", "cpu"]
    assert set(MODE_TITLES) == set(GpuMode)
    assert len(CHIP_FAMILIES) == 8


def test_legacy_tuned_keys_fall_back_to_auto():
    """旧版 SharedPreferences 里保存的特调 key 升级后一律安全落到 AUTO (Vulkan 全层)."""
    for key in ("sd865", "sd8g2", "sd8g3", "sd8elite", "d9300", "d9400", "d9500s", "d84008500"):
        assert GpuMode.from_key(key) is GpuMode.AUTO
        assert resolve(key, soc_model="SM8550").mode is GpuMode.VULKAN


# ---------------- 芯片系列识别 (仅用于设备信息 / NPU 诊断) ----------------

@pytest.mark.parametrize("soc, hardware, expected", [
    ("SM8250", "kona", "sd865"),
    ("SM8250-AB", "kona", "sd865"),
    ("SM8250-AC", "kona", "sd865"),
    ("", "kona", "sd865"),
    ("SM8550", "kalama", "sd8g2"),
    ("SM8550-AB", "", "sd8g2"),
    ("", "kalama", "sd8g2"),
    ("SM8650", "pineapple", "sd8g3"),
    ("SM8650-AC", "", "sd8g3"),
    ("SM8650-Q-AB", "", "sd8g3"),
    ("SM8635", "crow", "sd8g3"),
    ("", "pineapple", "sd8g3"),
    ("SM8750", "sun", "sd8elite"),
    ("SM8750-AB", "", "sd8elite"),
    ("SM8850", "sunrise", "sd8elite"),
    ("SM8850-AC", "", "sd8elite"),
    ("", "sun", "sd8elite"),
    ("MT6989", "mt6989", "d9300"),
    ("MT6989V", "", "d9300"),
    ("MT6991", "mt6991", "d9400"),
    ("MT6991Z", "mt6991", "d9500s"),
    ("MT6991Z/SCZB", "", "d9500s"),
    ("MT6991Z/ECZB", "", "d9500s"),
    ("", "mt6991z", "d9500s"),
    ("MT8799", "mt8799", "d9500s"),
    ("MT8799", "", "d9500s"),
    ("MT6899", "mt6899", "d84008500"),
    ("MT6899Z", "", "d84008500"),
    ("MT6899Z_A/TZA", "", "d84008500"),
    ("SM8750-AC", "qcom", "sd8elite"),
    ("SM8850-5-AC", "", "sd8elite"),
    ("SM8650-AC", "qcom", "sd8g3"),
    ("SM8550-AC", "qcom", "sd8g2"),
    ("SM8250-AC", "qcom", "sd865"),
])
def test_detect_chip_family(soc, hardware, expected):
    fam = detect_chip_family(soc_model=soc, hardware=hardware)
    assert fam is not None and fam.id == expected
    # v0.25.6: 骁龙 AUTO 走 Vulkan；联发科 Mali 实测 Vulkan 1.0 tok/s + 3GB PSS，AUTO 默认 CPU
    want = GpuMode.VULKAN if expected.startswith("sd") else GpuMode.CPU
    assert resolve(GpuMode.AUTO, soc_model=soc, hardware=hardware).mode is want


def test_mali_auto_defaults_cpu_v0_25_6():
    """MT8799 / Mali-G925 实机：Vulkan 1.0 tok/s & PSS 3.02GB，CPU 8.1 tok/s & 1.87GB。"""
    kw = dict(soc_model="MT8799", hardware="mt8799")
    assert resolve(GpuMode.AUTO, **kw) == cpu_default()
    assert resolve(GpuMode.VULKAN, **kw).uses_gpu  # 手动 Vulkan 仍可选
    assert "默认 CPU" in mode_hint(GpuMode.AUTO, **kw)
    assert "1.0 tok/s" in mode_hint(GpuMode.VULKAN, **kw)


def test_d9500s_not_mislabeled_as_d9400():
    assert detect_chip_family(soc_model="MT6991Z").id == "d9500s"
    assert detect_chip_family(soc_model="MT6991").id == "d9400"
    assert "天玑 9500s" in chip_family_label(soc_model="MT6991Z")
    assert "9400" not in chip_family_label(soc_model="MT6991Z")


@pytest.mark.parametrize("alias", [
    "Dimensity 9500s", "Dimensity 8500 Ultra", "Dimensity 8500 Elite",
    "Dimensity 8400 Ultra", "Dimensity 8400 Max",
])
def test_variant_aliases_are_documented(alias):
    """同 Part Number 无法按型号区分, 系列名文案必须可追溯地覆盖用户点名的变体."""
    families = " ".join(s.aliases for s in CHIP_FAMILIES)
    assert alias.split("Dimensity ")[1] in families


def test_unknown_family():
    assert detect_chip_family(soc_model="Exynos 2500", soc_maker="Samsung") is None
    assert detect_chip_family(soc_model="S5E9955") is None
    assert detect_chip_family(soc_model="Exynos 2400") is None
    assert detect_chip_family(soc_model="SM8350", hardware="lahaina") is None
    assert detect_chip_family(soc_maker="Qualcomm", hardware="pineapple").id == "sd8g3"


# ---------------- AUTO 选档与参数 ----------------

@pytest.mark.parametrize("soc, hardware", [
    ("SM8250", "kona"), ("SM8550", "kalama"), ("SM8650", "pineapple"),
    ("SM8750", "sun"), ("SM8350", "lahaina"),
])
def test_auto_picks_generic_vulkan_for_snapdragon(soc, hardware):
    plan = resolve(GpuMode.AUTO, soc_model=soc, hardware=hardware)
    assert plan == vulkan_generic()
    assert plan.backend_pref == "vulkan" and plan.gpu_layers == -1 and plan.uses_gpu


@pytest.mark.parametrize("soc, hardware", [
    ("MT6989", ""), ("MT6991", ""), ("MT6991Z", ""), ("MT6899", ""), ("MT6985", ""),
])
def test_auto_picks_cpu_for_mediatek_mali(soc, hardware):
    """v0.25.6: MT8799/Mali-G925 实测 Vulkan 1.0 tok/s + 3GB PSS，AUTO 默认 CPU。"""
    plan = resolve(GpuMode.AUTO, soc_model=soc, hardware=hardware)
    assert plan == cpu_default()
    assert plan.backend_pref == "cpu" and plan.gpu_layers == 0 and not plan.uses_gpu


def test_auto_unknown_vendor_falls_back_to_cpu():
    for kw in (dict(soc_model="Exynos 2400"), dict(soc_model="Exynos 2500", soc_maker="Samsung"), {}):
        plan = resolve("auto", **kw)
        assert plan == cpu_default()
        assert not plan.uses_gpu
    assert resolve(GpuMode.VULKAN, soc_model="Exynos 2500").mode is GpuMode.VULKAN


def test_manual_vulkan_and_cpu():
    assert resolve(GpuMode.VULKAN, soc_model="SM8650").mode is GpuMode.VULKAN
    assert resolve(GpuMode.CPU, soc_model="SM8650").mode is GpuMode.CPU


def test_as_cpu_fallback_preserves_ctx_and_threads():
    plan = resolve(GpuMode.VULKAN, soc_model="SM8750")
    cpu = plan.as_cpu()
    assert cpu.mode is GpuMode.CPU
    assert cpu.backend_pref == "cpu" and cpu.gpu_layers == 0
    assert cpu.n_ctx == plan.n_ctx and cpu.n_threads == plan.n_threads
    assert "回退 CPU" in cpu.note
    assert cpu_default().label == "CPU 推理"
    assert vulkan_generic().gpu_layers == -1


# ---------------- 厂商判定与文案 ----------------

def test_vendor_helpers():
    assert is_snapdragon(soc_model="SM8650")
    assert is_snapdragon(hardware="kalama")
    assert is_snapdragon(soc_model="SM8750", hardware="sun")
    assert is_snapdragon(hardware="sunrise")
    assert not is_snapdragon(soc_model="MT6991")
    # 回归: "SAMSUNG" 含子串 SUN, 不能把三星 Exynos 误判成骁龙
    assert not is_snapdragon(soc_model="Exynos 2500", soc_maker="Samsung")
    assert not is_snapdragon(soc_model="S5E9955", soc_maker="Samsung")
    assert not is_mediatek(soc_model="Exynos 2500", soc_maker="Samsung")
    assert is_mediatek(soc_model="MT6991")
    assert is_mediatek(soc_model="MT6899")
    assert not is_mediatek(soc_model="SM8650")
    assert not is_mediatek(soc_model="Exynos 2400")


def test_family_label_and_hints():
    assert "骁龙 8 Gen 3 系列" in chip_family_label(soc_model="SM8650")
    assert "骁龙 8 Elite 系列" in chip_family_label(soc_model="SM8750")
    assert "天玑 9400 系列" in chip_family_label(soc_model="MT6991")
    assert "天玑 8400 / 8500 系列" in chip_family_label(soc_model="MT6899")
    assert "高通骁龙" in chip_family_label(soc_model="SM8350")
    assert "未知厂商" in chip_family_label(soc_model="Exynos 2400")

    assert "自动选用" in mode_hint(GpuMode.AUTO, soc_model="SM8650")
    assert "支持 Vulkan" in mode_hint(GpuMode.VULKAN, soc_model="SM8650")
    assert "关闭 GPU 加速" in mode_hint(GpuMode.CPU)


# ---------------- CLI ----------------

def test_cli_gpu_output(capsys):
    from hclaw.cli import main
    assert main(["gpu", "--soc", "SM8750", "--hardware", "sun"]) == 0
    out = capsys.readouterr().out
    assert "骁龙 8 Elite 系列" in out
    assert "系列 ID: sd8elite" in out
    assert "通用 GPU · Vulkan" in out

    assert main(["gpu", "--soc", "SM8650", "--all"]) == 0
    out = capsys.readouterr().out
    assert "各档位可用性" in out
    assert "[opencl" in out
    assert "[cpu" in out
    assert "特调" not in out


def test_opencl_mode():
    assert GpuMode.from_key("opencl") is GpuMode.OPENCL
    assert "OpenCL" in MODE_TITLES[GpuMode.OPENCL]

    plan = resolve("opencl", soc_model="SM8550", hardware="kalama")
    assert plan.mode is GpuMode.OPENCL
    assert plan.backend_pref == "opencl"
    assert plan.gpu_layers == -1
    assert plan.uses_gpu
    assert plan == opencl_generic()
    assert "OpenCL" in mode_hint(GpuMode.OPENCL, soc_model="SM8550")
