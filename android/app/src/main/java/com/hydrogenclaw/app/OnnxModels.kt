package com.hydrogenclaw.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ONNX 模型的落盘与下载 (v0.14.0).
 *
 * 与 GGUF 的区别（刻意分开，避免两套东西混在一个目录里认错）：
 *  - GGUF 是**单个文件**（`filesDir/models/` 下的 .gguf）；
 *  - ONNX 是**一个目录**（`filesDir/models-onnx/<id>/`），里面至少 model.onnx + tokenizer.json + config.json，
 *    大模型还有 .onnx_data 外部权重。少一个文件就会加载失败，所以必须整目录校验。
 */
object OnnxModels {

    private const val MARKER = ".hclaw-onnx.json"
    private const val SIZE_TOLERANCE = 4096L

    data class State(
        val id: String,
        val installed: Boolean,
        val bytes: Long,
        val missing: List<String>,
        val note: String,
    )

    fun root(ctx: Context): File = File(ctx.filesDir, "models-onnx")

    fun dir(ctx: Context, model: OnnxModel): File = File(root(ctx), model.id)

    fun mainFile(ctx: Context, model: OnnxModel): File = File(dir(ctx, model), model.mainOnnx)

    fun tokenizerFile(ctx: Context, model: OnnxModel): File = File(dir(ctx, model), "tokenizer.json")

    fun configFile(ctx: Context, model: OnnxModel): File = File(dir(ctx, model), "config.json")

    /** 目录里是否每个文件都在且字节数对得上（按上游精确字节校验）。 */
    fun state(ctx: Context, model: OnnxModel): State {
        val d = dir(ctx, model)
        val missing = ArrayList<String>()
        var have = 0L
        for (f in model.files) {
            val file = File(d, f.path)
            if (!file.isFile) {
                missing.add(f.path)
                continue
            }
            have += file.length()
            if (f.bytes > 0 && kotlin.math.abs(file.length() - f.bytes) > SIZE_TOLERANCE) {
                missing.add(f.path + "（大小不符 " + file.length() + "/" + f.bytes + "）")
            }
        }
        val ok = missing.isEmpty()
        val note = when {
            ok -> "已就绪（" + OnnxCatalog.humanSize(have) + "）"
            missing.size == model.files.size -> "未下载"
            else -> "不完整，缺 " + missing.size + " 个文件（" + missing[0] + "）"
        }
        return State(model.id, ok, have, missing, note)
    }

    /** 已就绪的档位列表（逐个校验，不信任任何缓存标记）。 */
    fun installed(ctx: Context): List<OnnxModel> = OnnxCatalog.models.filter { state(ctx, it).installed }

    fun totalUsage(ctx: Context): Long = OnnxCatalog.models.sumOf { state(ctx, it).bytes }

    fun delete(ctx: Context, model: OnnxModel): Boolean = try {
        dir(ctx, model).deleteRecursively()
    } catch (_: Throwable) {
        false
    }

    /** 写入安装标记（只作审计用；是否可用永远以文件校验为准）。 */
    private fun writeMarker(ctx: Context, model: OnnxModel, source: String) {
        try {
            val d = dir(ctx, model)
            d.mkdirs()
            val o = JSONObject()
                .put("id", model.id)
                .put("repo", model.repo)
                .put("main", model.mainOnnx)
                .put("bytes", model.totalBytes)
                .put("source", source)
                .put("at", System.currentTimeMillis())
            File(d, MARKER).writeText(o.toString())
        } catch (_: Throwable) {
        }
    }

    /**
     * 把已经放在 `models-onnx/<id>/` 里的文件"认领"为已安装（离线导入用：adb push / 文件管理器拷进去）。
     * 只做校验 + 写标记，不下载。
     */
    fun adopt(ctx: Context, model: OnnxModel): Pair<Boolean, String> {
        val st = state(ctx, model)
        if (!st.installed) {
            val extra = if (st.missing.size > 3) " 等 " + st.missing.size + " 个" else ""
            return false to ("文件还不齐，缺：" + st.missing.take(3).joinToString("、") + extra)
        }
        writeMarker(ctx, model, "local")
        return true to ("已认领 " + model.id + "（" + OnnxCatalog.humanSize(st.bytes) + "），可以直接切到 ONNX 后端")
    }

    /**
     * 下载一档模型（多文件、可续传）。阻塞运行，请在后台线程调用。
     * @param onProgress (已下载总字节, 总字节, 速度 B/s, 当前文件名)
     */
    fun download(
        ctx: Context,
        model: OnnxModel,
        cancel: AtomicBoolean,
        onProgress: (Long, Long, Long, String) -> Unit,
    ): File {
        val d = dir(ctx, model)
        d.mkdirs()
        val total = model.totalBytes
        var doneBase = 0L
        val t0 = System.currentTimeMillis()
        var lastReport = 0L
        for (spec in model.files) {
            if (cancel.get()) throw IOException("已取消下载")
            val dst = File(d, spec.path)
            val parent = dst.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            // 已完整就跳过（重试/续下都走这条）
            if (dst.isFile && kotlin.math.abs(dst.length() - spec.bytes) <= SIZE_TOLERANCE) {
                doneBase += dst.length()
                onProgress(doneBase, total, 0, spec.path + "（已存在）")
                continue
            }
            val part = File(dst.absolutePath + ".part")
            var existing = if (part.isFile) part.length() else 0L
            if (existing >= spec.bytes && spec.bytes > 0) {
                if (dst.exists()) dst.delete()
                if (part.renameTo(dst)) {
                    doneBase += dst.length()
                    continue
                }
                existing = 0L
            }
            val url = OnnxCatalog.url(model.repo, spec.path)
            var conn: HttpURLConnection? = null
            try {
                var offset = existing
                conn = open(url, if (offset > 0) "bytes=" + offset + "-" else null)
                var code = conn.responseCode
                var append = offset > 0 && code == 206
                if (offset > 0 && code != 206) {
                    conn.disconnect()
                    offset = 0
                    conn = open(url, null)
                    code = conn.responseCode
                    append = false
                }
                if (code < 200 || code > 299) throw IOException("HTTP " + code)
                var done = offset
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
                                val speed = if (now > t0) (done - offset) * 1000L / (now - t0 + 1) else 0L
                                onProgress(doneBase + done, total, speed, spec.path)
                                lastReport = now
                            }
                        }
                    }
                }
                val got = part.length()
                if (spec.bytes > 0 && kotlin.math.abs(got - spec.bytes) > SIZE_TOLERANCE) {
                    throw IOException("大小不符：" + got + "/" + spec.bytes)
                }
                if (dst.exists()) dst.delete()
                if (!part.renameTo(dst)) throw IOException("无法重命名到 " + dst.absolutePath)
                MirrorHealth.recordOk(ctx, "HF-Mirror")
                doneBase += got
                onProgress(doneBase, total, 0, spec.path)
            } catch (e: Exception) {
                MirrorHealth.recordFail(ctx, "HF-Mirror")
                if (cancel.get()) throw IOException("已取消下载")
                throw IOException(spec.path + " 下载失败：" + (e.message ?: e.javaClass.simpleName))
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
        val st = state(ctx, model)
        if (!st.installed) throw IOException("下载完成但校验未通过：" + st.note)
        writeMarker(ctx, model, "download")
        return d
    }

    private fun open(url: String, range: String?): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) HydrogenClaw/0.14")
            setRequestProperty("Accept", "*/*")
            if (range != null) setRequestProperty("Range", range)
        }
}
