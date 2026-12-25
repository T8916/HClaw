package com.hydrogenclaw.app

import java.util.Locale

/**
 * ONNX 模型仓库 (v0.14.0): 与 GGUF 仓库完全分开的第二条端侧推理路线.
 *
 * 为什么要另立一套: GGUF 走 llama.cpp, 只能用 CPU / Vulkan; ONNX 走 onnxruntime,
 * 可以挂 NNAPI Execution Provider —— 这是 Android 官方唯一跨厂商的 NPU 通道
 * (高通用它落 Hexagon, 联发科用它落 APU, 三星 Exynos 用它落 NPU).
 *
 * 每档的文件字节数都是从 hf-mirror 的 tree API 精确读取的 (2026-12-21 核对),
 * 不是估算值: 下载完成后按这些字节数校验完整性, 不一致就重下.
 */
data class OnnxFileSpec(val path: String, val bytes: Long)

/** 对话模板: ONNX 模型自己不带 chat template 逻辑, 由 App 拼 (<|im_start|> 等). */
enum class OnnxTemplate(val key: String, val label: String) {
    CHATML("chatml", "ChatML（Qwen 系）"),
    LLAMA3("llama3", "Llama-3 头格式"),
    PLAIN("plain", "纯文本续写（基座模型）"),
}

data class OnnxModel(
    val id: String,
    val name: String,
    /** HF 仓库 id（不含域名） */
    val repo: String,
    val params: String,
    val quant: String,
    val template: OnnxTemplate,
    val files: List<OnnxFileSpec>,
    val desc: String,
) {
    /** 主图文件（第一个 .onnx；有的档还有 .onnx_data 外部权重） */
    val mainOnnx: String get() = files.first { it.path.endsWith(".onnx") }.path
    val totalBytes: Long get() = files.sumOf { it.bytes }
    val hasExternalData: Boolean get() = files.any { it.path.contains(".onnx_data") }
    val totalLabel: String get() = OnnxCatalog.humanSize(totalBytes)
    /** 权重占比：给「内存够不够」一个直观量 */
    val weightBytes: Long get() = files.filter { it.path.contains(".onnx") }.sumOf { it.bytes }
}

object OnnxCatalog {

    /** 主镜像：hf-mirror（国内可达；本仓库所有档位都在它上面 HEAD 验证过） */
    const val MIRROR = "https://hf-mirror.com"

    fun url(repo: String, path: String, mirror: String = MIRROR): String =
        "$mirror/$repo/resolve/main/$path"

    /**
     * 16 档（≥10；v0.18.2 加了 3 个 fp16 非量化档）。排序：先「能在这台机器上真正跑起来」的小档，再到大档。
     * q4f16 = 4bit 权重 + fp32 激活（ORT 里张量仍是 float，不需要额外的 fp16 缓冲区）。
     * int8 = QDQ 量化，NNAPI 对 QDQ 的支持最完整，想试 NPU 下沉优先选它。
     */
    val models: List<OnnxModel> = listOf(
        OnnxModel(
            id = "distilgpt2-merged-int8",
            name = "distilGPT2 · int8（最小验证档）",
            repo = "Xenova/distilgpt2",
            params = "82M", quant = "int8",
            template = OnnxTemplate.PLAIN,
            files = listOf(
                OnnxFileSpec("onnx/decoder_model_merged_quantized.onnx", 84_911_479L),
                OnnxFileSpec("tokenizer.json", 2_107_653L),
                OnnxFileSpec("config.json", 987L),
                OnnxFileSpec("generation_config.json", 124L),
            ),
            desc = "83MB，英文基座模型，只会接着往下写、不会对话。用途只有一个：验证 ONNX+NNAPI 链路是否通（下载最快、内存最省）。跑通后再换正常对话模型。",
        ),
        OnnxModel(
            id = "gpt2-merged-int8",
            name = "GPT-2 · int8（英文基座 / 链路验证）",
            repo = "Xenova/gpt2",
            params = "124M", quant = "int8",
            template = OnnxTemplate.PLAIN,
            files = listOf(
                OnnxFileSpec("onnx/decoder_model_merged_quantized.onnx", 128_315_766L),
                OnnxFileSpec("tokenizer.json", 2_107_653L),
                OnnxFileSpec("config.json", 884L),
                OnnxFileSpec("generation_config.json", 124L),
            ),
            desc = "124MB，英文续写。用来对比「同一台机器 CPU vs NNAPI」的 tok/s，判断 NPU 到底有没有参与。中文能力基本为零，别拿它聊天。",
        ),
        OnnxModel(
            id = "qwen2.5-0.5b-q4f16",
            name = "Qwen2.5-0.5B-Instruct · q4f16（推荐起步）",
            repo = "onnx-community/Qwen2.5-0.5B-Instruct",
            params = "0.5B", quant = "q4f16",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_q4f16.onnx", 483_003_582L),
                OnnxFileSpec("tokenizer.json", 7_031_673L),
                OnnxFileSpec("config.json", 678L),
            ),
            desc = "467MB，中文对话可用、指令跟随一般。ONNX 路线的事实标准档：单文件、带 KV cache、词表大导致体积偏大（embedding 占大头）。8GB 内存机器首选。",
        ),
        OnnxModel(
            id = "qwen2.5-0.5b-int8",
            name = "Qwen2.5-0.5B-Instruct · int8（NNAPI 首选）",
            repo = "onnx-community/Qwen2.5-0.5B-Instruct",
            params = "0.5B", quant = "int8",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_int8.onnx", 512_096_557L),
                OnnxFileSpec("tokenizer.json", 7_031_673L),
                OnnxFileSpec("config.json", 678L),
            ),
            desc = "495MB，QDQ int8 量化。想真正把算子交给 NPU 就选它：NNAPI 对 QDQ 支持比 4bit 权重好得多（4bit 的 MatMulNBits 在 NNAPI 上基本只能回退 CPU）。",
        ),
        OnnxModel(
            id = "qwen3-0.6b-q4f16",
            name = "Qwen3-0.6B · q4f16（会思考的新一代小模型）",
            repo = "onnx-community/Qwen3-0.6B-ONNX",
            params = "0.6B", quant = "q4f16",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_q4f16.onnx", 569_789_750L),
                OnnxFileSpec("tokenizer.json", 9_117_040L),
                OnnxFileSpec("config.json", 912L),
            ),
            desc = "552MB。Qwen3 默认会输出  thinking 思考段，端侧建议在 prompt 里关掉思考（App 已加 /no_think 处理）。比 2.5 代知识更新，但同样只有 0.6B 的脑子。",
        ),
        OnnxModel(
            id = "qwen2.5-1.5b-q4f16",
            name = "Qwen2.5-1.5B-Instruct · q4f16（推荐主力）",
            repo = "onnx-community/Qwen2.5-1.5B-Instruct",
            params = "1.5B", quant = "q4f16",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_q4f16.onnx", 1_221_878_940L),
                OnnxFileSpec("tokenizer.json", 7_031_673L),
                OnnxFileSpec("config.json", 809L),
            ),
            desc = "1.17GB。ONNX 路线里最值得日常用的一档：中文与指令跟随明显好于 0.5B；12GB 内存机器可以打到 25~30 tok/s 量级（CPU），有 NPU 下沉会更快。",
        ),
        OnnxModel(
            id = "qwen2.5-1.5b-int8",
            name = "Qwen2.5-1.5B-Instruct · int8",
            repo = "onnx-community/Qwen2.5-1.5B-Instruct",
            params = "1.5B", quant = "int8",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_int8.onnx", 1_578_954_293L),
                OnnxFileSpec("tokenizer.json", 7_031_673L),
                OnnxFileSpec("config.json", 809L),
            ),
            desc = "1.51GB。1.5B 的 QDQ int8 版：比 q4f16 大 300MB，换更稳的数值与更好的 NNAPI 兼容性。内存紧就别选它。",
        ),
        OnnxModel(
            id = "qwen2.5-coder-1.5b-q4f16",
            name = "Qwen2.5-Coder-1.5B · q4f16（写代码/脚本）",
            repo = "onnx-community/Qwen2.5-Coder-1.5B-Instruct",
            params = "1.5B", quant = "q4f16",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_q4f16.onnx", 1_344_237_070L),
                OnnxFileSpec("tokenizer.json", 11_421_896L),
                OnnxFileSpec("config.json", 948L),
            ),
            desc = "1.29GB。同规模里写 Python/shell/Kotlin 最靠谱的一档，词表更大所以 tokenizer 也更肥。日常闲聊不如普通 1.5B 自然。",
        ),
        OnnxModel(
            id = "qwen3-1.7b-q4f16",
            name = "Qwen3-1.7B · q4f16",
            repo = "onnx-community/Qwen3-1.7B-ONNX",
            params = "1.7B", quant = "q4f16",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_q4f16.onnx", 1_426_069_098L),
                OnnxFileSpec("tokenizer.json", 9_117_040L),
                OnnxFileSpec("config.json", 943L),
            ),
            desc = "1.37GB。Qwen3 1.7B：推理与中文都更强，但必须关掉思考否则端侧 token 预算全烧在  thinking 上。16GB 内存机器再考虑。",
        ),
        OnnxModel(
            id = "qwen2.5-0.5b-q4",
            name = "Qwen2.5-0.5B-Instruct · q4（老格式，仅兼容）",
            repo = "onnx-community/Qwen2.5-0.5B-Instruct",
            params = "0.5B", quant = "q4",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_q4.onnx", 786_156_820L),
                OnnxFileSpec("tokenizer.json", 7_031_673L),
                OnnxFileSpec("config.json", 678L),
            ),
            desc = "756MB。同 0.5B 的 q4 变体，比 q4f16 还大 290MB（fp16/32 混合存放），除非 q4f16 在本机加载失败，否则不必选。留着是为了排障对照。",
        ),
        OnnxModel(
            id = "llama3.2-1b-q4f16",
            name = "Llama-3.2-1B-Instruct · q4f16（外部权重）",
            repo = "onnx-community/Llama-3.2-1B-Instruct",
            params = "1B", quant = "q4f16",
            template = OnnxTemplate.LLAMA3,
            files = listOf(
                OnnxFileSpec("onnx/model_q4f16.onnx", 149_790L),
                OnnxFileSpec("onnx/model_q4f16.onnx_data", 1_089_605_632L),
                OnnxFileSpec("tokenizer.json", 11_574_638L),
                OnnxFileSpec("config.json", 1_161L),
            ),
            desc = "1.05GB（图 146KB + 外部权重 1.01GB）。英文强、中文弱；用来验证「外部 data 权重」这条路径——很多 HF 大模型都是 .onnx + .onnx_data 结构，缺了 data 文件会直接报权重找不到。",
        ),
        OnnxModel(
            id = "llama3.2-1b-int8",
            name = "Llama-3.2-1B-Instruct · int8",
            repo = "onnx-community/Llama-3.2-1B-Instruct",
            params = "1B", quant = "int8",
            template = OnnxTemplate.LLAMA3,
            files = listOf(
                OnnxFileSpec("onnx/model_int8.onnx", 1_236_653_951L),
                OnnxFileSpec("tokenizer.json", 11_574_638L),
                OnnxFileSpec("config.json", 1_161L),
            ),
            desc = "1.19GB。单文件 int8，适合想在高通机上让 NNAPI 多接一些算子的人；中文依旧不是它的强项。",
        ),
        OnnxModel(
            id = "llama3.2-3b-q4f16",
            name = "Llama-3.2-3B-Instruct · q4f16（大档）",
            repo = "onnx-community/Llama-3.2-3B-Instruct",
            params = "3B", quant = "q4f16",
            template = OnnxTemplate.LLAMA3,
            files = listOf(
                OnnxFileSpec("onnx/model_q4f16.onnx", 260_899L),
                OnnxFileSpec("onnx/model_q4f16.onnx_data", 2_095_929_344L),
                OnnxFileSpec("onnx/model_q4f16.onnx_data_1", 311_427_072L),
                OnnxFileSpec("tokenizer.json", 11_574_638L),
                OnnxFileSpec("config.json", 1_162L),
            ),
            desc = "2.31GB。端侧大档：16GB 内存 + 有 NPU 才值得试；ONNX 里 3B 这一档的 prefill 会明显卡，建议只用来做短问答。",
        ),
        // ---- v0.18.2: fp16 非量化档（NNAPI EP 只认标准算子；weight-only 量化 MatMulNBits 它接不住）----
        // 字节数来自 hf-mirror tree API（2026-12-22 核对）。这几个档的权重是 float16，不是 q4/int8。
        OnnxModel(
            id = "qwen2.5-0.5b-fp16",
            name = "Qwen2.5-0.5B-Instruct · fp16（非量化 · NNAPI 验证最小档）",
            repo = "onnx-community/Qwen2.5-0.5B-Instruct",
            params = "0.5B", quant = "fp16",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_fp16.onnx", 997_354_499L),
                OnnxFileSpec("tokenizer.json", 7_031_673L),
                OnnxFileSpec("config.json", 678L),
            ),
            desc = "958MB。fp16 非量化权重（标准 MatMul，不是 q4/int8 的 MatMulNBits）：NNAPI EP 唯一有机会接的 0.5B 形态。用来审计「NNAPI 到底能不能把这张图沉到 NPU」；体积是 q4f16 的两倍，日常仍建议用 q4f16。",
        ),
        OnnxModel(
            id = "qwen3-0.6b-fp16",
            name = "Qwen3-0.6B · fp16（非量化）",
            repo = "onnx-community/Qwen3-0.6B-ONNX",
            params = "0.6B", quant = "fp16",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_fp16.onnx", 1_202_829_402L),
                OnnxFileSpec("tokenizer.json", 9_117_040L),
                OnnxFileSpec("config.json", 912L),
            ),
            desc = "1.13GB。Qwen3 0.6B 的 fp16 非量化版；默认会输出思考段（App 已加 /no_think）。同样用于 NNAPI 下沉对照，日常用 q4f16 即可。",
        ),
        OnnxModel(
            id = "qwen2.5-1.5b-fp16",
            name = "Qwen2.5-1.5B-Instruct · fp16（非量化 · 3GB 大档）",
            repo = "onnx-community/Qwen2.5-1.5B-Instruct",
            params = "1.5B", quant = "fp16",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model_fp16.onnx", 1_098_300L),
                OnnxFileSpec("onnx/model_fp16.onnx_data", 3_104_177_152L),
                OnnxFileSpec("tokenizer.json", 7_031_673L),
                OnnxFileSpec("config.json", 809L),
            ),
            desc = "2.90GB（图 1MB + 外部权重 2.89GB）。fp16 非量化的 1.5B：NNAPI 唯一有机会接的 1.5B 形态。12GB 内存以上再下；下载与首次加载都慢。",
        ),
        // ---- v0.18.4: fp32 非量化档（v0.18.3 抓到 ORT NNAPI EP 的日志后，fp16 图被它整体拒绝；唯一可能被接住的就是 fp32 图）----
        OnnxModel(
            id = "qwen2.5-0.5b-fp32",
            name = "Qwen2.5-0.5B-Instruct · fp32（非量化 · NNAPI 试验档）",
            repo = "onnx-community/Qwen2.5-0.5B-Instruct",
            params = "0.5B", quant = "fp32",
            template = OnnxTemplate.CHATML,
            files = listOf(
                OnnxFileSpec("onnx/model.onnx", 1_993_796_793L),
                OnnxFileSpec("tokenizer.json", 7_031_673L),
                OnnxFileSpec("config.json", 678L),
            ),
            desc = "1.86GB。fp32 非量化默认导出（onnx/model.onnx，标准 MatMul）：ORT 的 NNAPI EP 只吃 fp32 图（内部再靠 USE_FP16 转半精度），所以 fp32 是它唯一可能接的形态。注意：这张图仍是动态形状（batch_size / sequence_length / past_sequence_length），审计里会同时量「钉死维度后能沉多少」；8GB 内存机器加载吃紧，日常仍用 q4f16。",
        ),
    )

    fun byId(id: String): OnnxModel? = models.firstOrNull { it.id == id }

    /** 默认推荐（按可用内存给一个能跑起来的档，不追参数大） */
    fun recommend(availMb: Int): OnnxModel = when {
        availMb < 2500 -> byId("distilgpt2-merged-int8")!!
        availMb < 5000 -> byId("qwen2.5-0.5b-q4f16")!!
        availMb < 9000 -> byId("qwen2.5-1.5b-q4f16")!!
        else -> byId("qwen3-1.7b-q4f16")!!
    }

    fun humanSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / (1L shl 20).toDouble())
        else -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    }
}
