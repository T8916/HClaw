"""ONNX 模型仓库 + 状态校验 (PC 端镜像, 与 Android OnnxCatalog/OnnxModels 同口径).

为什么单独一套而不复用 GGUF 的目录: 两者物理结构不一样 ——
  GGUF 是**单文件**, 放在 files/models/ 下, 由 llama.cpp 加载;
  ONNX 是**一个目录** (model.onnx + tokenizer.json + config.json, 大模型还有 .onnx_data),
  放在 files/models-onnx/<id>/ 下, 由 onnxruntime 加载.
混在一起就会出现「把 .onnx 当 GGUF 加载」或者「少了 .onnx_data 报权重找不到」这类事故.

本模块只做离线可验证的事: 目录表 / URL 拼装 / 按字节数校验 / 内存推荐.
不负责下载 (Android 端下载在 OnnxModels.kt; PC 端用 hf-mirror + 任何下载器均可).
"""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum

#: 主镜像。huggingface.co 直连在国内网络基本不可用, hf-mirror 已验证可下载全部档位。
MIRROR = "https://hf-mirror.com"

#: 与 GGUF 仓库区分的落盘目录名 (Android 端: filesDir/models-onnx, GGUF 是 filesDir/models)
DIR_NAME = "models-onnx"

#: 单文件字节容差 (HF 分片与本地复制的极少数差异, 与 Kotlin 端一致)
SIZE_TOLERANCE = 4096


class Template(Enum):
    CHATML = "chatml"
    LLAMA3 = "llama3"
    PLAIN = "plain"

    @property
    def label(self) -> str:
        return {
            Template.CHATML: "ChatML（Qwen 系）",
            Template.LLAMA3: "Llama-3 头格式",
            Template.PLAIN: "纯文本续写（基座模型）",
        }[self]

    @property
    def stops(self) -> tuple[str, ...]:
        return {
            Template.CHATML: ("<|im_end|>", "<|im_start|>", "<|endoftext|>"),
            Template.LLAMA3: ("<|eot_id|>", "<|start_header_id|>", "<|end_of_text|>"),
            Template.PLAIN: ("<|endoftext|>",),
        }[self]


@dataclass(frozen=True)
class FileSpec:
    path: str
    bytes: int


@dataclass(frozen=True)
class OnnxModel:
    id: str
    name: str
    repo: str
    params: str
    quant: str
    template: Template
    files: tuple[FileSpec, ...]
    desc: str = ""

    @property
    def main_onnx(self) -> str:
        return next(f.path for f in self.files if f.path.endswith(".onnx"))

    @property
    def total_bytes(self) -> int:
        return sum(f.bytes for f in self.files)

    @property
    def weight_bytes(self) -> int:
        """权重占比（含 .onnx_data 外部权重），用于判断内存是否吃得下。"""
        return sum(f.bytes for f in self.files if ".onnx" in f.path)

    @property
    def has_external_data(self) -> bool:
        return any(".onnx_data" in f.path for f in self.files)

    @property
    def total_label(self) -> str:
        return human_size(self.total_bytes)


def url(repo: str, path: str, mirror: str = MIRROR) -> str:
    return f"{mirror}/{repo}/resolve/main/{path}"


def human_size(n: float) -> str:
    if n >= 1 << 30:
        return f"{n / (1 << 30):.2f} GB"
    if n >= 1 << 20:
        return f"{n / (1 << 20):.0f} MB"
    return f"{n / 1024:.1f} KB"


#: 16 档（≥10；v0.18.2 加了 3 个 fp16 非量化档）。字节数均来自 hf-mirror tree API 的精确值，不是估算 —— 下载后按它校验。
MODELS: tuple[OnnxModel, ...] = (
    OnnxModel(
        id="distilgpt2-merged-int8",
        name="distilGPT2 · int8（最小验证档）",
        repo="Xenova/distilgpt2",
        params="82M", quant="int8", template=Template.PLAIN,
        files=(
            FileSpec("onnx/decoder_model_merged_quantized.onnx", 84_911_479),
            FileSpec("tokenizer.json", 2_107_653),
            FileSpec("config.json", 987),
            FileSpec("generation_config.json", 124),
        ),
        desc="83MB，英文基座模型，只会续写不会对话；用途是验证 ONNX+NNAPI 链路（最快、最省内存）。",
    ),
    OnnxModel(
        id="gpt2-merged-int8",
        name="GPT-2 · int8（英文基座 / 链路验证）",
        repo="Xenova/gpt2",
        params="124M", quant="int8", template=Template.PLAIN,
        files=(
            FileSpec("onnx/decoder_model_merged_quantized.onnx", 128_315_766),
            FileSpec("tokenizer.json", 2_107_653),
            FileSpec("config.json", 884),
            FileSpec("generation_config.json", 124),
        ),
        desc="124MB，英文续写；用来对比同一台机器 CPU vs NNAPI 的 tok/s。",
    ),
    OnnxModel(
        id="qwen2.5-0.5b-q4f16",
        name="Qwen2.5-0.5B-Instruct · q4f16（推荐起步）",
        repo="onnx-community/Qwen2.5-0.5B-Instruct",
        params="0.5B", quant="q4f16", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_q4f16.onnx", 483_003_582),
            FileSpec("tokenizer.json", 7_031_673),
            FileSpec("config.json", 678),
        ),
        desc="467MB，中文可用、指令跟随一般；单文件带 KV cache，8GB 内存首选。",
    ),
    OnnxModel(
        id="qwen2.5-0.5b-int8",
        name="Qwen2.5-0.5B-Instruct · int8（NNAPI 首选）",
        repo="onnx-community/Qwen2.5-0.5B-Instruct",
        params="0.5B", quant="int8", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_int8.onnx", 512_096_557),
            FileSpec("tokenizer.json", 7_031_673),
            FileSpec("config.json", 678),
        ),
        desc="495MB，QDQ int8；想真让算子落 NPU 就选它（4bit MatMulNBits 在 NNAPI 上多半回退 CPU）。",
    ),
    OnnxModel(
        id="qwen3-0.6b-q4f16",
        name="Qwen3-0.6B · q4f16（会思考的小模型）",
        repo="onnx-community/Qwen3-0.6B-ONNX",
        params="0.6B", quant="q4f16", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_q4f16.onnx", 569_789_750),
            FileSpec("tokenizer.json", 9_117_040),
            FileSpec("config.json", 912),
        ),
        desc="552MB；默认输出思考段，端侧需要 /no_think 关掉。",
    ),
    OnnxModel(
        id="qwen2.5-1.5b-q4f16",
        name="Qwen2.5-1.5B-Instruct · q4f16（推荐主力）",
        repo="onnx-community/Qwen2.5-1.5B-Instruct",
        params="1.5B", quant="q4f16", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_q4f16.onnx", 1_221_878_940),
            FileSpec("tokenizer.json", 7_031_673),
            FileSpec("config.json", 809),
        ),
        desc="1.17GB；ONNX 路线里最值得日常用的一档，12GB 内存机器可跑。",
    ),
    OnnxModel(
        id="qwen2.5-1.5b-int8",
        name="Qwen2.5-1.5B-Instruct · int8",
        repo="onnx-community/Qwen2.5-1.5B-Instruct",
        params="1.5B", quant="int8", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_int8.onnx", 1_578_954_293),
            FileSpec("tokenizer.json", 7_031_673),
            FileSpec("config.json", 809),
        ),
        desc="1.51GB；QDQ int8 版，数值更稳、NNAPI 兼容性更好，代价是多 300MB。",
    ),
    OnnxModel(
        id="qwen2.5-coder-1.5b-q4f16",
        name="Qwen2.5-Coder-1.5B · q4f16（写代码/脚本）",
        repo="onnx-community/Qwen2.5-Coder-1.5B-Instruct",
        params="1.5B", quant="q4f16", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_q4f16.onnx", 1_344_237_070),
            FileSpec("tokenizer.json", 11_421_896),
            FileSpec("config.json", 948),
        ),
        desc="1.29GB；写 Python/shell/Kotlin 最靠谱，闲聊不如普通 1.5B。",
    ),
    OnnxModel(
        id="qwen3-1.7b-q4f16",
        name="Qwen3-1.7B · q4f16",
        repo="onnx-community/Qwen3-1.7B-ONNX",
        params="1.7B", quant="q4f16", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_q4f16.onnx", 1_426_069_098),
            FileSpec("tokenizer.json", 9_117_040),
            FileSpec("config.json", 943),
        ),
        desc="1.37GB；推理与中文更强，必须关思考，16GB 内存再考虑。",
    ),
    OnnxModel(
        id="qwen2.5-0.5b-q4",
        name="Qwen2.5-0.5B-Instruct · q4（老格式，仅兼容）",
        repo="onnx-community/Qwen2.5-0.5B-Instruct",
        params="0.5B", quant="q4", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_q4.onnx", 786_156_820),
            FileSpec("tokenizer.json", 7_031_673),
            FileSpec("config.json", 678),
        ),
        desc="756MB；排障对照用，除非 q4f16 加载失败否则不必选。",
    ),
    OnnxModel(
        id="llama3.2-1b-q4f16",
        name="Llama-3.2-1B-Instruct · q4f16（外部权重）",
        repo="onnx-community/Llama-3.2-1B-Instruct",
        params="1B", quant="q4f16", template=Template.LLAMA3,
        files=(
            FileSpec("onnx/model_q4f16.onnx", 149_790),
            FileSpec("onnx/model_q4f16.onnx_data", 1_089_605_632),
            FileSpec("tokenizer.json", 11_574_638),
            FileSpec("config.json", 1_161),
        ),
        desc="1.05GB（图 146KB + 外部权重 1.01GB）；验证 .onnx + .onnx_data 路径。",
    ),
    OnnxModel(
        id="llama3.2-1b-int8",
        name="Llama-3.2-1B-Instruct · int8",
        repo="onnx-community/Llama-3.2-1B-Instruct",
        params="1B", quant="int8", template=Template.LLAMA3,
        files=(
            FileSpec("onnx/model_int8.onnx", 1_236_653_951),
            FileSpec("tokenizer.json", 11_574_638),
            FileSpec("config.json", 1_161),
        ),
        desc="1.19GB；单文件 int8，高通机上 NNAPI 能多接些算子。",
    ),
    OnnxModel(
        id="llama3.2-3b-q4f16",
        name="Llama-3.2-3B-Instruct · q4f16（大档）",
        repo="onnx-community/Llama-3.2-3B-Instruct",
        params="3B", quant="q4f16", template=Template.LLAMA3,
        files=(
            FileSpec("onnx/model_q4f16.onnx", 260_899),
            FileSpec("onnx/model_q4f16.onnx_data", 2_095_929_344),
            FileSpec("onnx/model_q4f16.onnx_data_1", 311_427_072),
            FileSpec("tokenizer.json", 11_574_638),
            FileSpec("config.json", 1_162),
        ),
        desc="2.31GB；16GB 内存 + 有 NPU 才值得试，prefill 明显卡。",
    ),
    # ---- v0.18.2: fp16 非量化档（NNAPI EP 只认标准算子；weight-only 量化 MatMulNBits 接不住）----
    OnnxModel(
        id="qwen2.5-0.5b-fp16",
        name="Qwen2.5-0.5B-Instruct · fp16（非量化 · NNAPI 验证最小档）",
        repo="onnx-community/Qwen2.5-0.5B-Instruct",
        params="0.5B", quant="fp16", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_fp16.onnx", 997_354_499),
            FileSpec("tokenizer.json", 7_031_673),
            FileSpec("config.json", 678),
        ),
        desc="958MB；fp16 非量化权重（标准 MatMul），用于 NNAPI 下沉对照；日常仍用 q4f16。",
    ),
    OnnxModel(
        id="qwen3-0.6b-fp16",
        name="Qwen3-0.6B · fp16（非量化）",
        repo="onnx-community/Qwen3-0.6B-ONNX",
        params="0.6B", quant="fp16", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_fp16.onnx", 1_202_829_402),
            FileSpec("tokenizer.json", 9_117_040),
            FileSpec("config.json", 912),
        ),
        desc="1.13GB；Qwen3 0.6B 的 fp16 非量化版，用于 NNAPI 下沉对照。",
    ),
    OnnxModel(
        id="qwen2.5-1.5b-fp16",
        name="Qwen2.5-1.5B-Instruct · fp16（非量化 · 3GB 大档）",
        repo="onnx-community/Qwen2.5-1.5B-Instruct",
        params="1.5B", quant="fp16", template=Template.CHATML,
        files=(
            FileSpec("onnx/model_fp16.onnx", 1_098_300),
            FileSpec("onnx/model_fp16.onnx_data", 3_104_177_152),
            FileSpec("tokenizer.json", 7_031_673),
            FileSpec("config.json", 809),
        ),
        desc="2.90GB（图 1MB + 外部权重 2.89GB）；fp16 非量化的 1.5B，12GB 内存以上再下。",
    ),
    # ---- v0.18.4: fp32 非量化档（ORT NNAPI EP 只吃 fp32 图；fp16 图被整体拒绝）----
    OnnxModel(
        id="qwen2.5-0.5b-fp32",
        name="Qwen2.5-0.5B-Instruct · fp32（非量化 · NNAPI 试验档）",
        repo="onnx-community/Qwen2.5-0.5B-Instruct",
        params="0.5B", quant="fp32", template=Template.CHATML,
        files=(
            FileSpec("onnx/model.onnx", 1_993_796_793),
            FileSpec("tokenizer.json", 7_031_673),
            FileSpec("config.json", 678),
        ),
        desc="1.86GB；fp32 非量化默认导出，ORT NNAPI EP 唯一可能接的精度形态；仍是动态形状，8GB 内存加载吃紧。",
    ),
)


def by_id(mid: str) -> OnnxModel | None:
    return next((m for m in MODELS if m.id == mid), None)


def recommend(avail_mb: int) -> OnnxModel:
    """按可用内存给一档能跑起来的（不追参数量）。"""
    if avail_mb < 5000:
        return by_id("qwen2.5-0.5b-q4f16")  # type: ignore[return-value]
    if avail_mb < 9000:
        return by_id("qwen2.5-1.5b-q4f16")  # type: ignore[return-value]
    return by_id("qwen3-1.7b-q4f16")  # type: ignore[return-value]


@dataclass(frozen=True)
class State:
    id: str
    installed: bool
    bytes: int
    missing: tuple[str, ...] = field(default=())
    note: str = ""


def state(model: OnnxModel, sizes: dict[str, int]) -> State:
    """按「每个文件都在且字节数对得上」判断是否可用（不信任任何标记文件）。

    sizes 是 {相对路径: 实际字节数}，由调用方扫目录得到；缺文件就不在字典里。
    """
    missing: list[str] = []
    have = 0
    for f in model.files:
        got = sizes.get(f.path)
        if got is None:
            missing.append(f.path)
            continue
        have += got
        if f.bytes > 0 and abs(got - f.bytes) > SIZE_TOLERANCE:
            missing.append(f"{f.path}（大小不符 {got}/{f.bytes}）")
    ok = not missing
    if ok:
        note = f"已就绪（{human_size(have)}）"
    elif len(missing) == len(model.files):
        note = "未下载"
    else:
        note = f"不完整，缺 {len(missing)} 个文件（{missing[0]}）"
    return State(model.id, ok, have, tuple(missing), note)


def download_plan(model: OnnxModel, mirror: str = MIRROR) -> tuple[tuple[str, str, int], ...]:
    """(url, 相对路径, 字节数) 列表 —— 交给任意下载器即可（支持 Range 续传）。"""
    return tuple((url(model.repo, f.path, mirror), f.path, f.bytes) for f in model.files)


def catalog_lines() -> list[str]:
    """终端里一眼看清 13 档（不含 GGUF）。"""
    return [
        f"{'✓' if False else '·'} {m.id:<28} {m.params:>5} {m.quant:>7} {m.total_label:>8}  {m.repo}"
        for m in MODELS
    ]


def summary() -> str:
    total = sum(m.total_bytes for m in MODELS)
    return (f"ONNX 仓库 {len(MODELS)} 档 · 全部下载约 {human_size(total)} · 目录 files/{DIR_NAME}/ · "
            f"镜像 {MIRROR}（与 GGUF 的 files/models/ 完全分开）")
