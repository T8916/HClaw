package com.hydrogenclaw.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 模型仓库 (v0.5.0): 可用的镜像下载地址 + 下载 → 分析 → 装配 一条链.
 *
 * 镜像源:
 *  - Hugging Face 镜像 hf-mirror.com (resolve/main)
 *  - 魔搭 ModelScope modelscope.cn (resolve/master)
 * 下载器按顺序尝试每个源, 支持断点续传 (.part + Range), 下载完重命名进应用私有目录 models/.
 */
data class MirrorModel(
    val id: String,
    val name: String,
    val fileName: String,
    val sizeBytes: Long,
    val params: String,
    val quant: String,
    val desc: String,
    /** 每项: 来源显示名 to 下载 URL */
    val sources: List<Pair<String, String>>,
)

data class ModelAnalysis(
    val fileMb: Int,
    val estRamMb: Int,
    val fitLevel: FitLevel,
    val fitLabel: String,
    val detail: String,
    val assemblyPlan: GpuPlan,
    val assemblyText: String,
)

enum class FitLevel { GOOD, TIGHT, TOO_BIG }

object ModelCatalog {
    private const val HF = "https://hf-mirror.com"
    private const val MS = "https://modelscope.cn/models"

    private fun hf(repo: String, file: String) = "$HF/$repo/resolve/main/$file"
    private fun ms(repo: String, file: String) = "$MS/$repo/resolve/master/$file"

    val models: List<MirrorModel> = listOf(
        MirrorModel(
            id = "qwen2.5-0.5b-q4km",
            name = "Qwen2.5-0.5B-Instruct · Q4_K_M",
            fileName = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
            sizeBytes = 491_400_032L,
            params = "0.5B", quant = "Q4_K_M",
            desc = "仅演示 / 极低内存档（不推荐日常）：单步动作 / 简单闲聊秒回；多步规划与复杂问答偏弱，日常请用 1.5B。",
            sources = listOf(
                "HF-Mirror" to hf("Qwen/Qwen2.5-0.5B-Instruct-GGUF", "qwen2.5-0.5b-instruct-q4_k_m.gguf"),
                "魔搭 ModelScope" to ms("Qwen/Qwen2.5-0.5B-Instruct-GGUF", "qwen2.5-0.5b-instruct-q4_k_m.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-1.5b-q4km",
            name = "Qwen2.5-1.5B-Instruct · Q4_K_M",
            fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            sizeBytes = 1_117_320_736L,
            params = "1.5B", quant = "Q4_K_M",
            desc = "默认推荐档：日常对话、工具选择与多步手机任务都比较稳；中端机可跑。",
            sources = listOf(
                "HF-Mirror" to hf("Qwen/Qwen2.5-1.5B-Instruct-GGUF", "qwen2.5-1.5b-instruct-q4_k_m.gguf"),
                "魔搭 ModelScope" to ms("Qwen/Qwen2.5-1.5B-Instruct-GGUF", "qwen2.5-1.5b-instruct-q4_k_m.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-3b-q4km",
            name = "Qwen2.5-3B-Instruct · Q4_K_M",
            fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
            sizeBytes = 2_104_932_768L,
            params = "3B", quant = "Q4_K_M",
            desc = "进阶档：理解与规划更强，适合 8GB+ 内存机型；CPU 推理速度会明显变慢。",
            sources = listOf(
                "HF-Mirror" to hf("Qwen/Qwen2.5-3B-Instruct-GGUF", "qwen2.5-3b-instruct-q4_k_m.gguf"),
                "魔搭 ModelScope" to ms("Qwen/Qwen2.5-3B-Instruct-GGUF", "qwen2.5-3b-instruct-q4_k_m.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-7b-q4km",
            name = "Qwen2.5-7B-Instruct · Q4_K_M",
            fileName = "Qwen2.5-7B-Instruct-Q4_K_M.gguf",
            sizeBytes = 4_683_074_240L,
            params = "7B", quant = "Q4_K_M",
            desc = "大模型档：12GB+ 内存 / 旗舰机才建议尝试；下载约 4.4GB。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Qwen2.5-7B-Instruct-GGUF", "Qwen2.5-7B-Instruct-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Qwen2.5-7B-Instruct-GGUF", "Qwen2.5-7B-Instruct-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-7b-q5km",
            name = "Qwen2.5-7B-Instruct · Q5_K_M",
            fileName = "Qwen2.5-7B-Instruct-Q5_K_M.gguf",
            sizeBytes = 5_444_831_936L,
            params = "7B", quant = "Q5_K_M",
            desc = "7B 高质量档：比 Q4_K_M 更准、幻觉更少；文件 5.1GB，12GB+ 内存旗舰机。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Qwen2.5-7B-Instruct-GGUF", "Qwen2.5-7B-Instruct-Q5_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Qwen2.5-7B-Instruct-GGUF", "Qwen2.5-7B-Instruct-Q5_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen3-4b-q4km",
            name = "Qwen3-4B · Q4_K_M",
            fileName = "Qwen3-4B-Q4_K_M.gguf",
            sizeBytes = 2_497_281_312L,
            params = "4B", quant = "Q4_K_M",
            desc = "新架构中档：中文/指令遵循强于 2.5-3B；2.3GB，8GB+ 内存可跑（本版 llama.cpp 已支持 Qwen3）。",
            sources = listOf(
                "HF-Mirror" to hf("unsloth/Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("unsloth/Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen3-8b-q4km",
            name = "Qwen3-8B · Q4_K_M",
            fileName = "Qwen3-8B-Q4_K_M.gguf",
            sizeBytes = 5_027_783_488L,
            params = "8B", quant = "Q4_K_M",
            desc = "8B 旗舰档：推理与长文本更强；4.7GB，建议 12GB+ 内存 + GPU 全层卸载，CPU 会明显变慢。",
            sources = listOf(
                "HF-Mirror" to hf("Qwen/Qwen3-8B-GGUF", "Qwen3-8B-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("Qwen/Qwen3-8B-GGUF", "Qwen3-8B-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "llama3.1-8b-q4km",
            name = "Llama-3.1-8B-Instruct · Q4_K_M",
            fileName = "Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf",
            sizeBytes = 4_920_739_232L,
            params = "8B", quant = "Q4_K_M",
            desc = "英文/代码强档：4.6GB；中文略弱于 Qwen 系，12GB+ 内存旗舰机推荐 GPU 卸载。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Meta-Llama-3.1-8B-Instruct-GGUF", "Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Meta-Llama-3.1-8B-Instruct-GGUF", "Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-14b-q4km",
            name = "Qwen2.5-14B-Instruct · Q4_K_M",
            fileName = "Qwen2.5-14B-Instruct-Q4_K_M.gguf",
            sizeBytes = 8_988_110_976L,
            params = "14B", quant = "Q4_K_M",
            desc = "超大档：8.4GB，接近桌面级质量；仅 16GB+ 内存且 GPU 卸载可用时尝试，纯 CPU 会非常慢。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Qwen2.5-14B-Instruct-GGUF", "Qwen2.5-14B-Instruct-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Qwen2.5-14B-Instruct-GGUF", "Qwen2.5-14B-Instruct-Q4_K_M.gguf"),
            ),
        ),
        // ---- v0.10.0 扩容: 新增 16 档, 共 25 档 (HF-Mirror 与魔搭均 HEAD 验证可达) ----
        MirrorModel(
            id = "qwen3-0.6b-q4km",
            name = "Qwen3-0.6B · Q4_K_M",
            fileName = "Qwen3-0.6B-Q4_K_M.gguf",
            sizeBytes = 396705472L,
            params = "0.6B", quant = "Q4_K_M",
            desc = "超轻档：0.6B 新架构，仅 378MB；4GB 机可用，简单对话/单步工具够用，复杂任务偏弱。",
            sources = listOf(
                "HF-Mirror" to hf("unsloth/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("unsloth/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen3-1.7b-q4km",
            name = "Qwen3-1.7B · Q4_K_M",
            fileName = "Qwen3-1.7B-Q4_K_M.gguf",
            sizeBytes = 1107409472L,
            params = "1.7B", quant = "Q4_K_M",
            desc = "轻主力档：1.7B Qwen3，推理/指令遵循强于 1.5B Qwen2.5，8GB 机日常/Agent 好用。",
            sources = listOf(
                "HF-Mirror" to hf("unsloth/Qwen3-1.7B-GGUF", "Qwen3-1.7B-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("unsloth/Qwen3-1.7B-GGUF", "Qwen3-1.7B-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-coder-1.5b-q4km",
            name = "Qwen2.5-Coder-1.5B-Instruct · Q4_K_M",
            fileName = "qwen2.5-coder-1.5b-instruct-q4_k_m.gguf",
            sizeBytes = 1117320768L,
            params = "1.5B", quant = "Q4_K_M",
            desc = "代码/JSON 特化小档：1.1GB，工具调用与脚本生成更稳，适合 Agent 函数调用场景。",
            sources = listOf(
                "HF-Mirror" to hf("Qwen/Qwen2.5-Coder-1.5B-Instruct-GGUF", "qwen2.5-coder-1.5b-instruct-q4_k_m.gguf"),
                "魔搭 ModelScope" to ms("Qwen/Qwen2.5-Coder-1.5B-Instruct-GGUF", "qwen2.5-coder-1.5b-instruct-q4_k_m.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-coder-7b-q4km",
            name = "Qwen2.5-Coder-7B-Instruct · Q4_K_M",
            fileName = "Qwen2.5-Coder-7B-Instruct-Q4_K_M.gguf",
            sizeBytes = 4683074336L,
            params = "7B", quant = "Q4_K_M",
            desc = "代码大档：4.5GB，代码/工具调用质量高；12GB+ 内存 + GPU 卸载，纯 CPU 很慢。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Qwen2.5-Coder-7B-Instruct-GGUF", "Qwen2.5-Coder-7B-Instruct-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Qwen2.5-Coder-7B-Instruct-GGUF", "Qwen2.5-Coder-7B-Instruct-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "deepseek-r1-distill-qwen-1.5b-q4km",
            name = "DeepSeek-R1-Distill-Qwen-1.5B · Q4_K_M",
            fileName = "DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf",
            sizeBytes = 1117320800L,
            params = "1.5B", quant = "Q4_K_M",
            desc = "推理蒸馏小档：1.1GB，数学/逻辑/多步思考更强；输出可能带思考过程，闲聊略啰嗦。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/DeepSeek-R1-Distill-Qwen-1.5B-GGUF", "DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/DeepSeek-R1-Distill-Qwen-1.5B-GGUF", "DeepSeek-R1-Distill-Qwen-1.5B-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "deepseek-r1-distill-qwen-7b-q4km",
            name = "DeepSeek-R1-Distill-Qwen-7B · Q4_K_M",
            fileName = "DeepSeek-R1-Distill-Qwen-7B-Q4_K_M.gguf",
            sizeBytes = 4683073504L,
            params = "7B", quant = "Q4_K_M",
            desc = "推理蒸馏大档：4.5GB，逻辑/数学强但思考链长；12GB+ 内存旗舰 + GPU 卸载。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/DeepSeek-R1-Distill-Qwen-7B-GGUF", "DeepSeek-R1-Distill-Qwen-7B-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/DeepSeek-R1-Distill-Qwen-7B-GGUF", "DeepSeek-R1-Distill-Qwen-7B-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "gemma-3-1b-it-q4km",
            name = "Gemma-3-1B-it · Q4_K_M",
            fileName = "gemma-3-1b-it-Q4_K_M.gguf",
            sizeBytes = 806058272L,
            params = "1B", quant = "Q4_K_M",
            desc = "谷歌超轻档：769MB，英文/翻译好；中文弱于 Qwen，适合轻量英文助手。",
            sources = listOf(
                "HF-Mirror" to hf("unsloth/gemma-3-1b-it-GGUF", "gemma-3-1b-it-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("unsloth/gemma-3-1b-it-GGUF", "gemma-3-1b-it-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "gemma-3-4b-it-q4km",
            name = "Gemma-3-4B-it · Q4_K_M",
            fileName = "gemma-3-4b-it-Q4_K_M.gguf",
            sizeBytes = 2489894016L,
            params = "4B", quant = "Q4_K_M",
            desc = "谷歌中档：2.3GB，英文质量/知识面好，8GB+ 内存可跑；中文一般，适合英文问答/翻译。",
            sources = listOf(
                "HF-Mirror" to hf("unsloth/gemma-3-4b-it-GGUF", "gemma-3-4b-it-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("unsloth/gemma-3-4b-it-GGUF", "gemma-3-4b-it-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "llama-3.2-1b-instruct-q4km",
            name = "Llama-3.2-1B-Instruct · Q4_K_M",
            fileName = "Llama-3.2-1B-Instruct-Q4_K_M.gguf",
            sizeBytes = 807694464L,
            params = "1B", quant = "Q4_K_M",
            desc = "Meta 超轻档：770MB，英文/基础指令好；中文一般，适合极低内存或英文对话。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Llama-3.2-1B-Instruct-GGUF", "Llama-3.2-1B-Instruct-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Llama-3.2-1B-Instruct-GGUF", "Llama-3.2-1B-Instruct-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "llama-3.2-3b-instruct-q4km",
            name = "Llama-3.2-3B-Instruct · Q4_K_M",
            fileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            sizeBytes = 2019377696L,
            params = "3B", quant = "Q4_K_M",
            desc = "Meta 轻中档：1.9GB，英文综合能力好；中文弱于同尺寸 Qwen，8GB+ 内存。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Llama-3.2-3B-Instruct-GGUF", "Llama-3.2-3B-Instruct-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Llama-3.2-3B-Instruct-GGUF", "Llama-3.2-3B-Instruct-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "phi-3.5-mini-instruct-q4km",
            name = "Phi-3.5-mini-instruct · Q4_K_M",
            fileName = "Phi-3.5-mini-instruct-Q4_K_M.gguf",
            sizeBytes = 2393232672L,
            params = "3.8B", quant = "Q4_K_M",
            desc = "微软小钢炮：2.3GB，代码/数学/英文推理出色；中文一般，适合技术问答。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Phi-3.5-mini-instruct-GGUF", "Phi-3.5-mini-instruct-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Phi-3.5-mini-instruct-GGUF", "Phi-3.5-mini-instruct-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "smollm2-1.7b-instruct-q4km",
            name = "SmolLM2-1.7B-Instruct · Q4_K_M",
            fileName = "SmolLM2-1.7B-Instruct-Q4_K_M.gguf",
            sizeBytes = 1055609824L,
            params = "1.7B", quant = "Q4_K_M",
            desc = "HuggingFace 轻量档：1.0GB，英文为主；中文弱，适合低内存英文聊天/简单指令。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/SmolLM2-1.7B-Instruct-GGUF", "SmolLM2-1.7B-Instruct-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/SmolLM2-1.7B-Instruct-GGUF", "SmolLM2-1.7B-Instruct-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "mistral-7b-instruct-v0.3-q4km",
            name = "Mistral-7B-Instruct-v0.3 · Q4_K_M",
            fileName = "Mistral-7B-Instruct-v0.3-Q4_K_M.gguf",
            sizeBytes = 4372812000L,
            params = "7B", quant = "Q4_K_M",
            desc = "经典 7B：4.2GB，英文/多语言基础扎实；中文一般，12GB+ 内存 + GPU 卸载。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Mistral-7B-Instruct-v0.3-GGUF", "Mistral-7B-Instruct-v0.3-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Mistral-7B-Instruct-v0.3-GGUF", "Mistral-7B-Instruct-v0.3-Q4_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-1.5b-q5km",
            name = "Qwen2.5-1.5B-Instruct · Q5_K_M",
            fileName = "qwen2.5-1.5b-instruct-q5_k_m.gguf",
            sizeBytes = 1285494304L,
            params = "1.5B", quant = "Q5_K_M",
            desc = "推荐高精版：1.2GB，比 1.5B Q4 略准；8GB 机轻松，中文日常/Agent 通用。",
            sources = listOf(
                "HF-Mirror" to hf("Qwen/Qwen2.5-1.5B-Instruct-GGUF", "qwen2.5-1.5b-instruct-q5_k_m.gguf"),
                "魔搭 ModelScope" to ms("Qwen/Qwen2.5-1.5B-Instruct-GGUF", "qwen2.5-1.5b-instruct-q5_k_m.gguf"),
            ),
        ),
        MirrorModel(
            id = "qwen2.5-14b-q5km",
            name = "Qwen2.5-14B-Instruct · Q5_K_M",
            fileName = "Qwen2.5-14B-Instruct-Q5_K_M.gguf",
            sizeBytes = 10508873856L,
            params = "14B", quant = "Q5_K_M",
            desc = "超大高精档：9.8GB，接近桌面级质量；仅 16GB+ 内存 + GPU 卸载，纯 CPU 极慢。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Qwen2.5-14B-Instruct-GGUF", "Qwen2.5-14B-Instruct-Q5_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Qwen2.5-14B-Instruct-GGUF", "Qwen2.5-14B-Instruct-Q5_K_M.gguf"),
            ),
        ),
        MirrorModel(
            id = "yi-1.5-6b-chat-q4km",
            name = "Yi-1.5-6B-Chat · Q4_K_M",
            fileName = "Yi-1.5-6B-Chat-Q4_K_M.gguf",
            sizeBytes = 3673968736L,
            params = "6B", quant = "Q4_K_M",
            desc = "双语调优档：3.5GB，中英文均衡、长文写作不错；12GB 内存建议 GPU 卸载。",
            sources = listOf(
                "HF-Mirror" to hf("bartowski/Yi-1.5-6B-Chat-GGUF", "Yi-1.5-6B-Chat-Q4_K_M.gguf"),
                "魔搭 ModelScope" to ms("bartowski/Yi-1.5-6B-Chat-GGUF", "Yi-1.5-6B-Chat-Q4_K_M.gguf"),
            ),
        ),
    )

    fun byId(id: String): MirrorModel? = models.firstOrNull { it.id == id }

    /** 分析模型在本机的可行性 + 给出装配建议 (GPU 方案按当前设置/芯片推荐). */
    fun analyze(model: MirrorModel, availMemMb: Int, gpuMode: GpuMode): ModelAnalysis {
        val fileMb = (model.sizeBytes / 1024 / 1024).toInt().coerceAtLeast(1)
        // 估算峰值内存: 权重文件 + KV cache/计算缓冲/系统余量 (约 25% + 400MB)
        val estRamMb = (fileMb * 1.25 + 400).toInt()
        val avail = availMemMb.coerceAtLeast(1)
        val level = when {
            estRamMb <= (avail * 0.72).toInt() -> FitLevel.GOOD
            estRamMb <= (avail * 0.95).toInt() -> FitLevel.TIGHT
            else -> FitLevel.TOO_BIG
        }
        val fitLabel = when (level) {
            FitLevel.GOOD -> "✓ 适合"
            FitLevel.TIGHT -> "⚠ 勉强（可能卡顿 / 被系统杀）"
            FitLevel.TOO_BIG -> "✗ 内存偏紧，不建议"
        }
        val detail = "可用内存 ${avail}MB · 估算需 ~${estRamMb}MB（文件 ${fileMb}MB + 上下文/缓冲）"
        val plan = GpuPlan.resolve(gpuMode)
        val assembly = when {
            plan.usesGpu -> "装配：${plan.label} · 全层 GPU 卸载 · ctx ${plan.nCtx} · ${plan.nThreads} 线程"
            else -> "装配：CPU 推理 · ${plan.nThreads} 线程 · ctx ${plan.nCtx}（可在 GPU 推理方案里切换）"
        }
        return ModelAnalysis(fileMb, estRamMb, level, fitLabel, detail, plan, assembly)
    }

    fun humanSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / (1L shl 20).toDouble())
        else -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }
}

/** 模型下载器: 多镜像回退 + 断点续传. 阻塞运行, 请放在后台线程. */
object ModelDownloader {
    /**
     * @param onProgress (已下载字节, 总字节或-1, 速度 B/s, 当前来源名)
     */
    fun download(
        ctx: Context,
        model: MirrorModel,
        dest: File,
        cancel: AtomicBoolean,
        onProgress: (Long, Long, Long, String) -> Unit,
    ): File {
        val dir = dest.parentFile ?: File(ctx.filesDir, "models")
        dir.mkdirs()
        // 已有完整文件: 直接复用
        if (dest.isFile && dest.length() > 10L * 1024 * 1024 &&
            (model.sizeBytes <= 0 || kotlin.math.abs(dest.length() - model.sizeBytes) < 1024 * 1024)) {
            onProgress(dest.length(), dest.length(), 0, "已存在")
            return dest
        }
        val part = File(dir, dest.name + ".part")
        var lastErr = "没有可用的镜像源"
        for ((label, url) in model.sources) {
            if (cancel.get()) throw IOException("已取消下载")
            try {
                var existing = if (part.isFile) part.length() else 0L
                if (existing > 0 && model.sizeBytes > 0 && existing >= model.sizeBytes) {
                    // 上次已下完只差改名
                    if (dest.exists()) dest.delete()
                    if (part.renameTo(dest)) return dest
                    existing = 0L
                }
                var conn = open(url, if (existing > 0) "bytes=$existing-" else null)
                var code = conn.responseCode
                var append = false
                if (existing > 0 && code == 206) {
                    append = true
                } else {
                    // 源不支持续传或 Range 无效: 从头下
                    try { conn.disconnect() } catch (_: Exception) { }
                    existing = 0L
                    conn = open(url, null)
                    code = conn.responseCode
                }
                if (code !in 200..299) {
                    lastErr = "$label HTTP $code"
                    MirrorHealth.recordFail(ctx, label)
                    try { conn.disconnect() } catch (_: Exception) { }
                    continue
                }
                val respLen = try { conn.contentLengthLong } catch (_: Exception) { -1L }
                val total = when {
                    respLen > 0 && append -> existing + respLen
                    respLen > 0 -> respLen
                    model.sizeBytes > 0 -> model.sizeBytes
                    else -> -1L
                }
                var done = existing
                val t0 = System.currentTimeMillis()
                var lastReport = 0L
                var lastDone = existing
                conn.inputStream.use { ins ->
                    FileOutputStream(part, append).use { outs ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancel.get()) throw IOException("已取消下载")
                            val n = ins.read(buf)
                            if (n < 0) break
                            outs.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 400) {
                                val speed = if (now > t0) ((done - existing) * 1000L / (now - t0)) else 0L
                                onProgress(done, total, speed, label)
                                // 速度滑动更平滑: 用最近区间
                                lastReport = now
                                lastDone = done
                            }
                        }
                    }
                }
                val have = if (part.isFile) part.length() else 0L
                if (total > 0 && have < total - 64 * 1024) {
                    lastErr = "$label 下载不完整（$have/$total）"
                    MirrorHealth.recordFail(ctx, label)
                    try { conn.disconnect() } catch (_: Exception) { }
                    continue
                }
                try { conn.disconnect() } catch (_: Exception) { }
                if (dest.exists()) dest.delete()
                if (!part.renameTo(dest)) throw IOException("无法重命名到 ${dest.absolutePath}")
                MirrorHealth.recordOk(ctx, label)
                onProgress(have, if (total > 0) total else have, 0, label)
                return dest
            } catch (e: Exception) {
                if (cancel.get()) throw IOException("已取消下载")
                lastErr = "$label: ${e.message ?: e.javaClass.simpleName}"
                MirrorHealth.recordFail(ctx, label)
            }
        }
        throw IOException("所有镜像源都失败：$lastErr")
    }

    private fun open(url: String, range: String?): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) HydrogenClaw/0.5")
            setRequestProperty("Accept", "*/*")
            if (range != null) setRequestProperty("Range", range)
        }
    }
}
