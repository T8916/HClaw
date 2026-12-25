package com.hydrogenclaw.app

import android.content.Context
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * NPU / ONNX 技能层 (v0.14.0): 让「NPU 到底行不行、ONNX 装哪档、跑多快」变成可以直接问的话.
 *
 * 为什么要做成技能而不是只放在设置页：这三件事是**诊断性问题**，用户在聊天里问「NPU 能用吗」
 * 「ONNX 有哪些模型」「测一下 NPU 速度」，确定性回答比让 0.5B 模型编一段强得多。
 */
object OnnxSkills {

    /** npu_status：一句话说清"这台机器有没有 NPU、有没有通道、现在用的是哪条" */
    fun status(ctx: Context): Pair<Boolean, String> {
        val p = NpuProfile.probe(ctx)
        val ort = OnnxRuntimeProbe.probe()
        val cfg = LlmConfig.load(ctx.getSharedPreferences("hclaw_prefs", Context.MODE_PRIVATE))
        val inst = OnnxModels.installed(ctx)
        return true to buildString {
            appendLine("【NPU 状态】")
            appendLine("· 芯片：${GpuPlan.chipFamilyLabel()} · SoC=${GpuPlan.socModel()}")
            appendLine("· NPU 单元：${p.unitLabel}")
            p.spec?.let { appendLine("  专用运行时：${it.runtime}（${it.runtimeApi}）") }
            appendLine("· NNAPI 驱动：${if (p.nnapi) "有" else "无/未探测到"}")
            appendLine("· ONNX Runtime：${if (ort.runtimeOk) "已内置（${ort.providers.joinToString("/")}）" else "未内置"}")
            appendLine("· NNAPI EP：${if (ort.nnapi && ort.nnapiDeviceOk) "可用" else "不可用（API ${android.os.Build.VERSION.SDK_INT}）"}")
            appendLine("· 当前后端：${cfg.summary()}")
            appendLine("· 已装 ONNX 档位：${if (inst.isEmpty()) "无" else inst.joinToString("、") { it.id }}")
            appendLine()
            appendLine("结论：${p.reason}")
            append(
                "v0.20.0 结论：NPU 执行路线已搁置，ONNX 按 CPU 执行；" +
                    (if (ort.nnapi && ort.nnapiDeviceOk)
                        "NNAPI EP 仅保留作算子下沉审计与对照基准（动态 KV 生成实测 0 节点下沉）。"
                    else "本机无可用 NNAPI EP；") +
                    "要 GPU 加速请切 GGUF + Vulkan / OpenCL。证据见 docs/CHANGELOG.md。"
            )
        }
    }

    /** onnx_list：13 档目录 + 安装状态（与 GGUF 仓库分开列，避免混淆） */
    fun list(ctx: Context): Pair<Boolean, String> {
        val avail = DeviceInfo.memPair(ctx).first
        return true to buildString {
            appendLine("【ONNX 模型仓库】共 ${OnnxCatalog.models.size} 档 · 与 GGUF 仓库分开存放（files/models-onnx/）")
            appendLine("可用内存约 ${avail}MB · 已占用 ${OnnxCatalog.humanSize(OnnxModels.totalUsage(ctx))}")
            appendLine()
            OnnxCatalog.models.forEach { m ->
                val st = OnnxModels.state(ctx, m)
                append(if (st.installed) "✓ " else "· ")
                append(m.id).append("　").append(m.name).append("　").append(m.totalLabel)
                append("　").append(if (st.installed) "已安装" else "未安装")
                if (!st.installed) append("（缺 ${st.missing.size} 文件）")
                appendLine()
            }
            appendLine()
            append("下载：说「下载 onnx qwen2.5-0.5b」，或到 设置 → 模型 → ONNX 实验后端。")
        }
    }

    /** onnx_download：按 id / 关键词匹配一档，阻塞下载（调用方需在后台线程） */
    fun download(ctx: Context, keyword: String): Pair<Boolean, String> {
        val key = keyword.trim().lowercase(Locale.US)
        if (key.isEmpty()) return false to "要下载哪一档？例如：下载 onnx qwen2.5-0.5b"
        val hit = OnnxCatalog.models.firstOrNull { it.id.lowercase(Locale.US).contains(key) }
            ?: OnnxCatalog.models.firstOrNull {
                it.name.lowercase(Locale.US).contains(key) || it.params.lowercase(Locale.US) == key
            }
            ?: return false to "没有匹配「$keyword」的档位。可用档位：\n" +
                OnnxCatalog.models.joinToString("\n") { "· ${it.id}（${it.totalLabel}）" }
        val st = OnnxModels.state(ctx, hit)
        if (st.installed) return true to "${hit.name} 已经装好了（${hit.totalLabel}），可以直接切过去用。"
        val t0 = System.currentTimeMillis()
        return try {
            OnnxModels.download(ctx, hit, AtomicBoolean(false)) { _, _, _, _ -> }
            val sec = (System.currentTimeMillis() - t0) / 1000
            true to "已下载并校验完成：${hit.name}（${hit.totalLabel}，${sec}s）。\n" +
                "说「用 onnx ${hit.id}」切换过去，或点「基准测试」对比 CPU 与 NNAPI 审计结果。"
        } catch (t: Throwable) {
            false to "下载失败：${t.message ?: t.javaClass.simpleName}（已下的分片会保留，可重试续传）"
        }
    }

    /** onnx_use 的纯数据部分：切换由 MainActivity 落盘（内存里的 llmConfig 也要同步） */
    fun resolveUse(ctx: Context, keyword: String): Pair<OnnxModel?, String> {
        val key = keyword.trim().lowercase(Locale.US)
        val hit = OnnxCatalog.models.firstOrNull { it.id.lowercase(Locale.US).contains(key) }
            ?: OnnxCatalog.models.firstOrNull { it.name.lowercase(Locale.US).contains(key) }
            ?: return null to "没有匹配「$keyword」的档位"
        val st = OnnxModels.state(ctx, hit)
        if (!st.installed) return null to "${hit.name} 还没装（缺 ${st.missing.joinToString("、")}），先下载"
        return hit to ""
    }

    /** onnx_bench：同一档位跑 CPU 与 NNAPI，用 tok/s 回答「NPU 到底有没有参与」 */
    fun bench(ctx: Context, keyword: String): Pair<Boolean, String> {
        val (m, err) = resolveUse(ctx, keyword.ifBlank { OnnxCatalog.models.first().id })
        if (m == null) return false to (err.ifBlank { "没找到可测的档位" })
        val lines = ArrayList<String>()
        listOf(false, true).forEach { nnapi ->
            if (nnapi && !(OnnxRuntimeProbe.hasNnapi() && OnnxRuntimeProbe.nnapiSupportedByDevice())) {
                lines.add("NNAPI：本机不可用，跳过")
                return@forEach
            }
            try {
                OnnxPool.unload()
                val e = OnnxEngine(OnnxModels.dir(ctx, m), m, nnapi, 4, 512, ctx.applicationContext)
                val t0 = System.currentTimeMillis()
                e.generate("你好，请用一句话介绍你自己。", 24, 0.3f, null)
                val ms = System.currentTimeMillis() - t0
                val st = e.lastStats
                lines.add(
                    (if (nnapi) "NNAPI" else "CPU ") + "  " +
                        String.format(Locale.US, "%6.2f tok/s", st?.tokS ?: 0.0) +
                        "  ${ms}ms  prefill ${st?.prefillMs ?: 0}ms · ${e.providerLabel}" +
                        (e.delegation?.let { d -> "\n         ${d.line()}" } ?: "")
                )
                e.close()
            } catch (t: Throwable) {
                lines.add((if (nnapi) "NNAPI" else "CPU ") + "  失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
        OnnxPool.unload()
        return true to "【ONNX 基准】${m.name}（${m.totalLabel}）\n" + lines.joinToString("\n") +
            "\n\n判读：这是 CPU 与 NNAPI 的审计对照；动态 KV 生成实测 0 节点下沉，NNAPI 档未更快属预期（v0.20.0 已搁置 NPU 执行）。"
    }
}
