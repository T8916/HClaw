package com.hydrogenclaw.app

/**
 * 模型「仓库发布」日期表 (v0.15.0).
 *
 * 口径（别含糊）: 这是**该量化仓库在 Hugging Face 上的创建日期**（`GET /api/models/{repo}`
 * 的 `createdAt`，2026-12-21 经 hf-mirror 逐档读取），不是基座模型的首次发布日，也不是
 * 我们打包的日期。同一基座的不同量化档常差一两天，所以这里按 id 逐条记。
 *
 * 为什么要单独一张表而不塞进 MirrorModel/OnnxModel: 日期是**元数据**，随时可能更新，
 * 而目录结构（体积/量化/文件清单）是**下载契约**——两者混在一起会让"改日期"变成"改契约"。
 * Python 镜像在 `hclaw/model_dates.py`，`tests/test_model_dates.py` 守着两边 id 与日期一一对应。
 */
object ModelDates {

    /** 未知档位返回 "—"，界面直接显示，不猜。 */
    fun of(id: String): String = TABLE[id] ?: "—"

    fun label(id: String): String = "发布 ${of(id)}"

    val TABLE: Map<String, String> = mapOf(
        // ---------- GGUF（llama.cpp，单文件）----------
        "qwen2.5-0.5b-q4km" to "2024-09-17",
        "qwen2.5-1.5b-q4km" to "2024-09-17",
        "qwen2.5-1.5b-q5km" to "2024-09-17",
        "qwen2.5-3b-q4km" to "2024-09-17",
        "qwen2.5-7b-q4km" to "2024-09-16",
        "qwen2.5-7b-q5km" to "2024-09-16",
        "qwen2.5-14b-q4km" to "2024-09-16",
        "qwen2.5-14b-q5km" to "2024-09-16",
        "qwen2.5-coder-1.5b-q4km" to "2024-09-18",
        "qwen2.5-coder-7b-q4km" to "2024-09-17",
        "qwen3-0.6b-q4km" to "2025-04-28",
        "qwen3-1.7b-q4km" to "2025-04-28",
        "qwen3-4b-q4km" to "2025-04-28",
        "qwen3-8b-q4km" to "2025-05-03",
        "llama3.1-8b-q4km" to "2024-07-23",
        "llama-3.2-1b-instruct-q4km" to "2024-09-25",
        "llama-3.2-3b-instruct-q4km" to "2024-09-25",
        "deepseek-r1-distill-qwen-1.5b-q4km" to "2025-01-20",
        "deepseek-r1-distill-qwen-7b-q4km" to "2025-01-20",
        "gemma-3-1b-it-q4km" to "2025-03-12",
        "gemma-3-4b-it-q4km" to "2025-03-12",
        "phi-3.5-mini-instruct-q4km" to "2024-08-20",
        "smollm2-1.7b-instruct-q4km" to "2024-10-31",
        "mistral-7b-instruct-v0.3-q4km" to "2024-05-22",
        "yi-1.5-6b-chat-q4km" to "2024-05-13",
        // ---------- ONNX（onnxruntime，目录式）----------
        "distilgpt2-merged-int8" to "2023-05-03",
        "gpt2-merged-int8" to "2023-05-02",
        "qwen2.5-0.5b-q4f16" to "2024-09-23",
        "qwen2.5-0.5b-int8" to "2024-09-23",
        "qwen2.5-0.5b-q4" to "2024-09-23",
        "qwen2.5-1.5b-q4f16" to "2024-09-23",
        "qwen2.5-1.5b-int8" to "2024-09-23",
        "qwen2.5-coder-1.5b-q4f16" to "2024-09-23",
        "qwen3-0.6b-q4f16" to "2025-04-28",
        "qwen3-1.7b-q4f16" to "2025-04-28",
        "llama3.2-1b-q4f16" to "2024-09-25",
        "llama3.2-1b-int8" to "2024-09-25",
        "llama3.2-3b-q4f16" to "2024-09-25",
        // v0.18.2: fp16 非量化档（同一 HF 仓库 → 同仓库创建日）
        "qwen2.5-0.5b-fp16" to "2024-09-23",
        "qwen3-0.6b-fp16" to "2025-04-28",
        "qwen2.5-1.5b-fp16" to "2024-09-23",
        // v0.18.4: fp32 非量化默认导出（同一 HF 仓库）
        "qwen2.5-0.5b-fp32" to "2024-09-23",
    )
}
