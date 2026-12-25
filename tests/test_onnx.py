"""ONNX 仓库 / 状态校验 / ONNX 后端决策链的测试 (v0.14.0).

这些测试不发网络请求: 目录字节数是"事实表"，状态校验是纯函数，
决策链只吃证据参数 —— 所以能在任何机器上秒过，也能防止以后手滑把档位改坏。
"""

from __future__ import annotations

from hclaw import npu, onnx


# ---------------- 目录本身 ----------------

def test_catalog_has_at_least_10_tiers():
    assert len(onnx.MODELS) >= 10


def test_ids_unique_and_kebab_case():
    ids = [m.id for m in onnx.MODELS]
    assert len(ids) == len(set(ids))
    for mid in ids:
        assert mid == mid.lower()
        assert " " not in mid


def test_every_tier_has_onnx_graph_and_tokenizer():
    for m in onnx.MODELS:
        paths = [f.path for f in m.files]
        assert any(p.endswith(".onnx") for p in paths), m.id
        assert "tokenizer.json" in paths, m.id
        assert "config.json" in paths, m.id
        # 主图必须是 files 里第一个 .onnx（引擎按这个加载）
        assert m.main_onnx.endswith(".onnx")


def test_every_file_size_is_positive_and_total_matches():
    for m in onnx.MODELS:
        assert all(f.bytes > 0 for f in m.files), m.id
        assert m.total_bytes == sum(f.bytes for f in m.files)
        assert m.weight_bytes <= m.total_bytes


def test_external_data_tiers_are_marked():
    """带 .onnx_data 的档必须被识别出来 —— 否则运行时找不到权重才报错就晚了。"""
    for m in onnx.MODELS:
        has_data = any(".onnx_data" in f.path for f in m.files)
        assert m.has_external_data is has_data
    assert onnx.by_id("llama3.2-1b-q4f16").has_external_data
    assert onnx.by_id("llama3.2-3b-q4f16").has_external_data
    assert not onnx.by_id("qwen2.5-0.5b-q4f16").has_external_data


def test_urls_point_at_mirror_resolve_main():
    m = onnx.by_id("qwen2.5-0.5b-q4f16")
    plan = onnx.download_plan(m)
    assert len(plan) == len(m.files)
    for u, path, size in plan:
        assert u.startswith(onnx.MIRROR + "/" + m.repo + "/resolve/main/")
        assert u.endswith(path)
        assert size > 0


def test_onnx_dir_is_separate_from_gguf_dir():
    """物理分开：ONNX 用 models-onnx/，GGUF 用 models/ —— 混了就会互相误认。"""
    assert onnx.DIR_NAME == "models-onnx"
    assert onnx.DIR_NAME != "models"


def test_recommend_by_memory():
    assert onnx.recommend(3000).id == "qwen2.5-0.5b-q4f16"
    assert onnx.recommend(7000).id == "qwen2.5-1.5b-q4f16"
    assert onnx.recommend(16000).id == "qwen3-1.7b-q4f16"


def test_catalog_lines_and_summary_render():
    lines = onnx.catalog_lines()
    assert len(lines) == len(onnx.MODELS)
    s = onnx.summary()
    assert "ONNX" in s and "models-onnx" in s and "GGUF" in s


# ---------------- 状态校验 ----------------

def test_state_complete():
    m = onnx.by_id("qwen2.5-0.5b-q4f16")
    sizes = {f.path: f.bytes for f in m.files}
    st = onnx.state(m, sizes)
    assert st.installed
    assert st.bytes == m.total_bytes
    assert "已就绪" in st.note


def test_state_missing_file():
    m = onnx.by_id("qwen2.5-0.5b-q4f16")
    sizes = {f.path: f.bytes for f in m.files if not f.path.endswith(".onnx")}
    st = onnx.state(m, sizes)
    assert not st.installed
    assert any("model_q4f16.onnx" in x for x in st.missing)
    assert "不完整" in st.note


def test_state_size_mismatch_detected():
    m = onnx.by_id("qwen2.5-0.5b-q4f16")
    sizes = {f.path: f.bytes for f in m.files}
    sizes["onnx/model_q4f16.onnx"] -= 10 * 1024 * 1024  # 少了 10MB
    st = onnx.state(m, sizes)
    assert not st.installed
    assert any("大小不符" in x for x in st.missing)


def test_state_tolerates_small_drift():
    """4096 字节内视为一致（分片/复制造成的极小差异不该逼人重下几百 MB）。"""
    m = onnx.by_id("distilgpt2-merged-int8")
    sizes = {f.path: f.bytes for f in m.files}
    sizes["config.json"] += onnx.SIZE_TOLERANCE
    assert onnx.state(m, sizes).installed


def test_state_empty_is_not_installed():
    m = onnx.by_id("gpt2-merged-int8")
    st = onnx.state(m, {})
    assert not st.installed
    assert st.note == "未下载"


def test_external_data_tier_requires_data_file():
    m = onnx.by_id("llama3.2-1b-q4f16")
    sizes = {f.path: f.bytes for f in m.files if ".onnx_data" not in f.path}
    st = onnx.state(m, sizes)
    assert not st.installed
    assert any(".onnx_data" in x for x in st.missing)


# ---------------- 模板 ----------------

def test_template_stops_cover_chat_markers():
    assert "<|im_end|>" in onnx.Template.CHATML.stops
    assert "<|eot_id|>" in onnx.Template.LLAMA3.stops
    assert "<|endoftext|>" in onnx.Template.PLAIN.stops


# ---------------- NPU 决策链（ONNX 侧，v0.20.0 已搁置 NPU 执行） ----------------

def test_npu_probe_onnx_nnapi_does_not_claim_usable():
    pr = npu.probe(soc_model="SM8650", onnx_runtime=True, onnx_nnapi=True)
    assert pr.hardware and pr.onnx_nnapi
    assert not pr.usable and not pr.via_onnx
    assert "0 节点下沉" in pr.reason


def test_npu_probe_without_onnx_channel_still_downgrades():
    pr = npu.probe(soc_model="SM8650", onnx_runtime=False)
    assert not pr.usable
    assert "onnxruntime" in pr.reason


def test_resolve_onnx_auto_never_claims_npu():
    d = npu.resolve_onnx(pref="auto", soc_model="MT6991Z", onnx_runtime=True, nnapi_supported=True)
    assert d.backend is npu.InferBackend.CPU
    assert any("0 节点下沉" in c for c in d.chain)


def test_resolve_onnx_cpu_pref_never_uses_nnapi():
    d = npu.resolve_onnx(pref="cpu", soc_model="SM8650")
    assert d.backend is npu.InferBackend.CPU
    assert any("不加载 NNAPI EP" in c for c in d.chain)


def test_resolve_onnx_gpu_pref_falls_to_cpu_without_gpu_ep():
    d = npu.resolve_onnx(pref="gpu", soc_model="SM8650")
    assert d.backend is npu.InferBackend.CPU
    assert any("无 GPU EP" in c for c in d.chain)


def test_resolve_onnx_without_runtime_is_cpu():
    d = npu.resolve_onnx(pref="auto", soc_model="SM8650", onnx_runtime=False)
    assert d.backend is npu.InferBackend.CPU
    assert any("没有 onnxruntime" in c for c in d.chain)


def test_summary_line_never_claims_npu_channel():
    assert "未接入执行" in npu.summary_line(soc_model="SM8650", onnx_nnapi=True)
    assert "未识别" in npu.summary_line(soc_model="", onnx_nnapi=False)
