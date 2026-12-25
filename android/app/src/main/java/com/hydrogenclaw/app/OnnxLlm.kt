package com.hydrogenclaw.app

import android.content.Context

/**
 * ONNX LLM 后端 (v0.14.0 → v0.20.0 已搁置 NPU)：实际 CPU 执行，NNAPI 仅审计.
 *
 * 与 [NativeLlm] 的关系：两者都是**本地**推理，但跑的不是同一种模型文件 ——
 *  - NativeLlm 吃 `.gguf`（llama.cpp，只能 CPU / Vulkan）；
 *  - OnnxLlm 吃 `.onnx`（onnxruntime，可挂 NNAPI → 高通的 Hexagon、联发科的 APU、
 *    三星的 NPU 都走这一条），目录在 `files/models-onnx/`，与 GGUF 的 `files/models/`
 *    物理分开，互不覆盖。
 *
 * 能力边界（写在代码里，免得日后自己被骗）：
 *  - 没有 GBNF grammar：ONNX 侧不做约束解码。Agent 模式下模型可能吐出不合规 JSON，
 *    这里用"抠出第一个 JSON 对象"兜底，解析失败由上层回退到闲聊/规则，不崩。
 *  - 0.5B 级模型驱动 20 个工具的 agent 很容易选错，实际建议：ONNX 档位用于**对话与验证 NPU**，
 *    需要动手操作手机时切回 GGUF 或 HTTP。
 */
class OnnxLlm(
    private val appCtx: Context,
    private val modelId: String,
    private val preferNnapi: Boolean,
    private val maxTokens: Int,
    private val threads: Int = 4,
    private val ctxTokens: Int = 1024,
) : LLM {

    private val model: OnnxModel = OnnxCatalog.byId(modelId)
        ?: OnnxCatalog.models.firstOrNull { it.id == "qwen2.5-0.5b-q4f16" }
        ?: throw RuntimeException("ONNX 目录为空")

    private val noThink = model.id.contains("qwen3")

    /**
     * v0.16.1：**基座模型判定**。
     *
     * distilGPT2 / GPT-2 是纯语言模型（next-token 续写），没有 instruct 微调、也没有对话模板，
     * 喂一句「现在几点」它只会接着往下写 —— 实测就是「不、不、不、不…」200 个 token。
     * 这不是推理坏了，是模型本身干不了这件事，所以这里**不再让它聊天**，直接说清原因。
     */
    private val isBaseModel: Boolean = isBaseModelId(model.id)

    /** 给 UI 用：当前档只能续写、不能对话/决策。 */
    val baseModelOnly: Boolean get() = isBaseModel

    /** 给 UI 用：一段把话说清楚的固定文案（不跑推理，省 200 token 的复读）。 */
    val baseModelNotice: String get() = noticeFor(model.id)

    private fun engine(): OnnxEngine {
        val st = OnnxModels.state(appCtx, model)
        if (!st.installed) {
            throw RuntimeException(
                "ONNX 模型「${model.name}」还没下全（缺 ${st.missing.joinToString("、")}）。" +
                    "去 设置 → 模型 → ONNX 实验后端 里下载，或用 adb 推进目录后点「认领」。"
            )
        }
        return OnnxPool.ensure(appCtx, model, preferNnapi, threads, ctxTokens)
    }

    /** 统一出口：套模板 → 生成 → 兜底清洗 */
    private fun run(user: String, system: String?, max: Int, temp: Float, onDelta: ((String) -> Unit)?): String {
        val e = engine()
        val prompt = OnnxChatTemplate.render(model.template, system, user, noThink)
        return e.generate(prompt, max.coerceAtMost(maxTokens.coerceAtLeast(16)), temp, onDelta)
    }

    /** 退化复读时在回复末尾如实标注，别让用户以为它答完了。 */
    private fun wrap(raw: String): String {
        val stop = try { engine().lastStats?.stoppedBy } catch (_: Throwable) { null }
        if (stop != "degenerate") return raw.trim()
        val t = raw.trim()
        val note = "（模型输出陷入复读，已在退化前提前停止；换 instruct 档位会更稳）"
        return if (t.isEmpty()) note else "$t\n\n$note"
    }

    override fun generate(prompt: String, grammar: String): String {
        // 基座模型不可能按指令吐 JSON：直接返回空，交给上层如实报失败并提示换 instruct 档，
        // 省掉 160 token × 一次重试的纯浪费（3.6 tok/s 上是 90 秒）。
        if (isBaseModel) return ""
        // grammar 忽略（见类注释）；靠短 system + 更低温度 + 失败重试把 JSON 命中率拉起来。
        // v0.16.0: 首次解析失败时再试一次（追加"第一个字符必须是 {"），避免直接把任务判死。
        val sys = "你是手机操作助手。只输出一个 JSON 对象：{\"action\":\"...\",\"params\":{...}}。不要解释、不要代码块。"
        var last = ""
        for (attempt in 0..1) {
            val p = if (attempt == 0) prompt
            else prompt + "\n最后提醒：只输出 JSON，第一个字符必须是 {。"
            // 决策 JSON 很短：160 token 足够，别用 256 把 3.6 tok/s 的机器拖到 70 秒
            val raw = run(p, sys, 160, if (attempt == 0) 0.2f else 0.05f, null)
            last = raw
            val j = extractJson(raw)
            if (j != null) return j
        }
        return last
    }

    // v0.16.0: 端侧 0.5B 实测 3~4 tok/s，按 replyMaxTokens=512 生成要两分钟，体感像卡死；
    // 对话/回复这条通道封顶 200 token（长篇创作走 chatLong，不受这个限制）。
    override fun chat(prompt: String): String {
        if (isBaseModel) return baseModelNotice
        return wrap(run(prompt, SYSTEM_CHAT, maxTokens.coerceAtMost(200), 0.7f, null))
    }

    override fun chatLong(prompt: String, maxTokens: Int): String {
        if (isBaseModel) return baseModelNotice
        return wrap(run(prompt, SYSTEM_CHAT, maxTokens, 0.8f, null))
    }

    override fun chatStream(prompt: String, maxTokens: Int, onDelta: (String) -> Unit): String {
        if (isBaseModel) {
            onDelta(baseModelNotice)
            return baseModelNotice
        }
        return wrap(run(prompt, SYSTEM_CHAT, maxTokens, 0.7f, onDelta))
    }

    override fun describe(): String {
        val st = OnnxModels.state(appCtx, model)
        val v = OnnxPool.lastVerdict()
        val prov = when {
            !preferNnapi -> "CPU（已锁）"
            !OnnxRuntimeProbe.hasNnapi() -> "仅 CPU"
            v != null && v.ok -> "NPU ${v.nodeNpu}/${v.nodeTotal} 节点"
            v != null -> "NNAPI 0 节点（实为 CPU）"
            else -> "NNAPI 优先"
        }
        return "onnx(${model.name}, ${if (st.installed) model.quant else "未安装"}, $prov, ≤$maxTokens tok)"
    }

    companion object {
        /** 未 instruct、且是纯语言模型模板的档位（distilGPT2 / GPT-2）——只会续写，不能当聊天/决策模型。 */
        fun isBaseModelId(id: String): Boolean {
            val m = OnnxCatalog.byId(id)
            return if (m != null) {
                m.template == OnnxTemplate.PLAIN || (m.id.contains("gpt2") && !m.id.contains("instruct"))
            } else {
                id.contains("gpt2") && !id.contains("instruct")
            }
        }

        /** 说清"为什么它只会说 不、不、不"以及该怎么办。 */
        fun noticeFor(id: String): String {
            val name = OnnxCatalog.byId(id)?.name ?: id
            return "当前 ONNX 档是「$name」，属于基座模型：它只会接着往下续写，没有指令跟随能力。\n" +
                "之前那串「不、不、不…」不是程序抽风，是这类模型接着你的话往下续写的典型结果。\n" +
                "要看正经回答，请换 instruct 档：设置 → 模型 → ONNX 实验后端 → 下载「Qwen2.5-0.5B-Instruct · q4f16」（约 467 MB）后启用。\n" +
                "只想验证 NPU 链路的话，用同一页的「基准测试」就行，不用让它聊天。"
        }

        /** 端侧系统提示要短：0.5B 模型的上下文和"注意力预算"都很紧。 */
        private const val SYSTEM_CHAT =
            "你是氢Claw，跑在手机本地的 AI 助手。用中文简短回答，不超过三句话，不要暴露你是哪个模型。"

        /** 从可能夹带废话的输出里抠出第一个完整的 JSON 对象（不做语法修复）。 */
        fun extractJson(text: String): String? {
            val s = text.trim()
            val start = s.indexOf('{')
            if (start < 0) return null
            var depth = 0
            var inStr = false
            var esc = false
            for (i in start until s.length) {
                val c = s[i]
                if (inStr) {
                    when {
                        esc -> esc = false
                        c == '\\' -> esc = true
                        c == '"' -> inStr = false
                    }
                    continue
                }
                when (c) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return s.substring(start, i + 1)
                    }
                }
            }
            return null
        }
    }
}
