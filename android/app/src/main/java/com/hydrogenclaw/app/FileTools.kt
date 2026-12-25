package com.hydrogenclaw.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 带目录边界的文件工具 (v0.25.0 A 组).
 *
 * 允许根目录只有两个:
 *  - 工作目录 filesDir: App 私有目录, 读写/列目录/查找/复制全部支持, 零新增权限;
 *  - 下载目录 /sdcard/Download: 仅专家模式 (root/Shizuku) 开放, 且仅只读
 *    (写操作不开放给下载目录, 避免把 shell 写注入面带进 Agent).
 *
 * 所有路径都做 canonical 校验, 拒绝 .. / 反斜杠 / NUL / 越界绝对路径.
 * 写动作的风险分级与逐次确认由网关负责 (Risk.WRITE -> CONFIRM).
 */
object FileTools {

    private const val MAX_TEXT = 64 * 1024
    private const val MAX_COPY = 2 * 1024 * 1024
    private const val MAX_READ_BYTES = 2 * 1024 * 1024
    private const val MAX_READ_CHARS = 6000
    private const val MAX_ENTRIES = 100
    private const val MAX_FIND = 40
    private const val MAX_DEPTH = 6
    // v0.25.1: 允许中文文件名/关键词 (中文用户的下载目录常见中文名);
    // 仍拒绝 .. / 反斜杠 / NUL / 一切 shell 元字符, 提权路径统一走 shQuote 单引号包裹.
    private val SAFE_DOWNLOAD = Regex("^[\\p{L}\\p{N}._\\- /]*$")
    private val SAFE_QUERY = Regex("^[\\p{L}\\p{N}._\\- ]{1,60}$")
    private val DATE_FMT = SimpleDateFormat("MM-dd HH:mm", Locale.US)

    private enum class Root { WORK, DOWNLOAD }
    private data class Target(val file: File, val root: Root, val display: String)

    private fun workRoot(context: Context): File = context.filesDir.canonicalFile
    private fun downloadRoot(): File = File("/sdcard/Download").canonicalFile

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 路径解析: 只允许 filesDir 相对路径、filesDir 绝对路径、或 /sdcard/Download/... */
    private fun resolve(context: Context, raw: String, expertEnabled: Boolean): Pair<Target?, String> {
        val s = raw.trim()
        if (s.contains('\u0000')) return null to "路径含非法字符"
        if (s.contains("..") || s.contains('\\')) return null to "路径不能包含 .. 或反斜杠"
        val work = workRoot(context)
        val dl = downloadRoot()
        return when {
            s.isEmpty() || s == "." -> Target(work, Root.WORK, "工作目录") to ""
            s == "/sdcard/Download" || s == "/sdcard/Download/" || s.startsWith("/sdcard/Download/") -> {
                if (!expertEnabled) {
                    return null to "访问下载目录需要专家模式（root/Shizuku），或把文件放到工作目录"
                }
                val rel = s.removePrefix("/sdcard/Download").trimStart('/')
                if (!SAFE_DOWNLOAD.matches(rel)) return null to "下载目录路径含不支持的字符：$rel"
                val f = File(dl, rel).canonicalFile
                if (f.path != dl.path && !f.path.startsWith(dl.path + File.separator)) {
                    return null to "路径越出下载目录，已拒绝：$raw"
                }
                Target(f, Root.DOWNLOAD, "/sdcard/Download/${rel}") to ""
            }
            s == work.path || s == work.absolutePath || s.startsWith(work.path + File.separator) ||
                    s.startsWith(work.absolutePath + File.separator) -> {
                val rel = s.removePrefix(work.absolutePath).removePrefix(work.path).trimStart('/')
                resolveWork(work, rel)
            }
            s.startsWith("/") -> {
                null to "只允许访问工作目录（filesDir）；下载目录请用 /sdcard/Download/...（需专家模式）"
            }
            else -> resolveWork(work, s)
        }
    }

    private fun resolveWork(work: File, rel: String): Pair<Target?, String> {
        if (!SAFE_DOWNLOAD.matches(rel)) return null to "路径含不支持的字符：$rel"
        val f = File(work, rel).canonicalFile
        if (f.path != work.path && !f.path.startsWith(work.path + File.separator)) {
            return null to "路径越出工作目录，已拒绝：$rel"
        }
        return Target(f, Root.WORK, if (rel.isEmpty()) "工作目录" else rel) to ""
    }

    /** 流式限量读取: 绝不把大文件整份读进内存, 最多读 MAX_READ_CHARS + 1 个字符. */
    private fun readLimited(file: File): String {
        val sb = StringBuilder()
        file.bufferedReader(Charsets.UTF_8).use { r ->
            val buf = CharArray(2048)
            while (true) {
                val n = r.read(buf)
                if (n < 0) break
                val need = MAX_READ_CHARS + 1 - sb.length
                if (need <= 0) break
                sb.append(buf, 0, minOf(n, need))
            }
        }
        return sb.toString()
    }

    /** 下载目录只读: Java IO 直接读, 失败且已提权时用受限 cat 读取. */
    private fun readDownload(file: File, kind: PrivKind): Pair<Boolean, String> = try {
        if (!file.exists()) false to "下载目录里没有文件：${file.name}"
        else if (!file.isFile) false to "这是目录，请用 list_dir"
        else if (file.length() > MAX_READ_BYTES) false to "文件超过 2MB 上限，已拒绝（避免撑爆内存与模型上下文）"
        else true to readLimited(file)
    } catch (_: Exception) {
        if (kind == PrivKind.NONE) {
            false to "无法直接读取下载目录（Android 外部存储限制），请开启专家模式（root/Shizuku）或把文件放到工作目录"
        } else {
            if (file.length() > MAX_READ_BYTES) {
                false to "文件超过 2MB 上限，已拒绝（避免撑爆内存与模型上下文）"
            } else {
                val r = Privileged.exec("cat ${shQuote(file.absolutePath)}", kind, 10000)
                if (r.ok) true to r.out.take(MAX_READ_CHARS + 1)
                else false to "读取下载目录失败：${r.err.trim().ifEmpty { "退出码 ${r.code}" }}"
            }
        }
    }

    /* ==================== 统一入口 ==================== */

    fun execute(context: Context, action: String, params: JSONObject,
                expertEnabled: Boolean, kind: PrivKind): Pair<Boolean, String> = when (action) {
        "read_file" -> readFile(context, params.optString("path"), expertEnabled, kind)
        "list_dir" -> listDir(context, params.optString("path").ifEmpty { params.optString("dir") }, expertEnabled, kind)
        "write_file" -> writeFile(context, params.optString("path"), params.optString("text"),
            params.optString("append", "false").equals("true", true), expertEnabled)
        "copy_file" -> copyFile(context, params.optString("from"), params.optString("to"), expertEnabled)
        "find_file" -> findFile(context, params.optString("query"),
            params.optString("path").ifEmpty { params.optString("dir") }, expertEnabled, kind)
        else -> false to "未知文件工具：$action"
    }

    /* ==================== 1. 读取文件 ==================== */

    private fun readFile(context: Context, raw: String, expertEnabled: Boolean,
                         kind: PrivKind): Pair<Boolean, String> {
        if (raw.isBlank()) return false to "缺少路径 path（如 note.txt 或 /sdcard/Download/note.txt）"
        val (t, err) = resolve(context, raw, expertEnabled)
        if (t == null) return false to err
        if (!t.file.exists()) return false to "没有这个文件：${t.display}（可先用 list_dir 看目录里有什么）"
        if (!t.file.isFile) return false to "这是目录，请用 list_dir 查看：${t.display}"
        if (t.file.length() > MAX_READ_BYTES) {
            return false to "文件超过 2MB 上限，已拒绝（避免撑爆内存与模型上下文）"
        }
        val text = when (t.root) {
            Root.WORK -> try {
                readLimited(t.file)
            } catch (e: Exception) {
                return false to "读取失败：${e.message ?: e.javaClass.simpleName}"
            }
            Root.DOWNLOAD -> {
                val (ok, out) = readDownload(t.file, kind)
                if (!ok) return false to out
                out
            }
        }
        if (text.contains('\u0000')) return false to "这是二进制文件，不支持按文本读取：${t.display}"
        return true to "=== ${t.display} ===\n" + text.take(MAX_READ_CHARS) +
            (if (text.length > MAX_READ_CHARS) "\n…（已截断，仅显示前 $MAX_READ_CHARS 字符）" else "")
    }

    /* ==================== 2. 列目录 ==================== */

    private fun listDir(context: Context, raw: String, expertEnabled: Boolean,
                        kind: PrivKind): Pair<Boolean, String> {
        val (t, err) = resolve(context, raw, expertEnabled)
        if (t == null) return false to err
        if (!t.file.exists()) return false to "目录不存在：${t.display}"
        if (!t.file.isDirectory) return false to "这不是目录：${t.display}（请用 read_file）"
        val lines = when (t.root) {
            Root.WORK -> formatList(t.file.listFiles() ?: emptyArray())
            Root.DOWNLOAD -> {
                val javaList = try { formatList(t.file.listFiles() ?: emptyArray()) } catch (_: Exception) { null }
                if (javaList != null && javaList != "（空目录）") javaList
                else if (kind == PrivKind.NONE) {
                    return false to "无法读取下载目录（Android 外部存储限制），请开启专家模式（root/Shizuku）"
                } else {
                    // v0.25.8: 旧实现用 ls -la + substringAfterLast(' '), 含空格的文件名会被截断;
                    // 用 -1A 每行一个完整文件名 (含隐藏文件), 与 Java IO 分支口径一致.
                    val r = Privileged.exec("ls -1A ${shQuote(t.file.absolutePath)}", kind, 10000)
                    if (!r.ok && r.out.isBlank()) return false to "列目录失败：${r.err.trim().ifEmpty { "退出码 ${r.code}" }}"
                    r.out.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        .sortedBy { it.lowercase(Locale.US) }.take(MAX_ENTRIES)
                        .joinToString("\n").ifEmpty { "（空目录）" }
                }
            }
        }
        return true to "=== 目录 ${t.display} ===\n$lines"
    }

    private fun formatList(files: Array<File>): String {
        val sorted = files.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
        if (sorted.isEmpty()) return "（空目录）"
        return sorted.take(MAX_ENTRIES).joinToString("\n") { f ->
            val kind = if (f.isDirectory) "[目录]" else "${f.length()}B"
            val time = try { DATE_FMT.format(Date(f.lastModified())) } catch (_: Exception) { "" }
            "• ${f.name}  $kind  $time"
        } + (if (sorted.size > MAX_ENTRIES) "\n…（共 ${sorted.size} 项，仅显示前 $MAX_ENTRIES 项）" else "")
    }

    /* ==================== 3. 写文件 (仅工作目录, 网关确认) ==================== */

    private fun writeFile(context: Context, raw: String, text: String, append: Boolean,
                          expertEnabled: Boolean): Pair<Boolean, String> {
        if (raw.isBlank()) return false to "缺少路径 path（如 note.txt）"
        val (t, err) = resolve(context, raw, expertEnabled)
        if (t == null) return false to err
        if (t.root != Root.WORK) return false to "写操作仅支持工作目录（filesDir）；下载目录只读"
        if (t.file.isDirectory) return false to "不能把目录当文件写：$raw"
        if (text.length > MAX_TEXT) return false to "内容超过 ${MAX_TEXT / 1024}KB 上限，已拒绝"
        val parent = t.file.parentFile ?: return false to "无法确定父目录"
        parent.mkdirs()
        if (!parent.canonicalFile.path.startsWith(workRoot(context).path + File.separator) &&
            parent.canonicalFile.path != workRoot(context).path) {
            return false to "父目录越出工作目录，已拒绝"
        }
        return try {
            if (append) t.file.appendText(text, Charsets.UTF_8)
            else t.file.writeText(text, Charsets.UTF_8)
            val verb = if (append) "已追加" else "已写入"
            true to "$verb ${t.display}（${t.file.length()} 字节）"
        } catch (e: Exception) {
            false to "写入失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /* ==================== 4. 复制文件 (仅工作目录, 网关确认) ==================== */

    private fun copyFile(context: Context, fromRaw: String, toRaw: String,
                         expertEnabled: Boolean): Pair<Boolean, String> {
        if (fromRaw.isBlank() || toRaw.isBlank()) return false to "缺少 from 或 to 路径"
        val (src, e1) = resolve(context, fromRaw, expertEnabled)
        if (src == null) return false to e1
        val (dst, e2) = resolve(context, toRaw, expertEnabled)
        if (dst == null) return false to e2
        if (src.root != Root.WORK || dst.root != Root.WORK) {
            return false to "复制仅支持工作目录（filesDir）内的文件"
        }
        if (!src.file.isFile) return false to "源文件不存在或不是文件：${src.display}"
        if (src.file.length() > MAX_COPY) return false to "源文件超过 ${MAX_COPY / 1024 / 1024}MB 上限，已拒绝"
        if (dst.file.isDirectory) return false to "目标已是目录，请给出完整文件名：${dst.display}"
        dst.file.parentFile?.mkdirs()
        return try {
            src.file.copyTo(dst.file, overwrite = true)
            true to "已复制 ${src.display} → ${dst.display}（${dst.file.length()} 字节）"
        } catch (e: Exception) {
            false to "复制失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /* ==================== 5. 按名查找 ==================== */

    private fun findFile(context: Context, queryRaw: String, dirRaw: String,
                         expertEnabled: Boolean, kind: PrivKind): Pair<Boolean, String> {
        val q = queryRaw.trim()
        if (!SAFE_QUERY.matches(q)) return false to "查找关键词只支持字母/数字/点/下划线/短横线/空格（1~60 字符）"
        val (t, err) = resolve(context, dirRaw, expertEnabled)
        if (t == null) return false to err
        if (!t.file.isDirectory) return false to "查找目录不存在：${t.display}"
        val hits = when (t.root) {
            Root.WORK -> {
                val out = ArrayList<String>()
                t.file.walkTopDown().maxDepth(MAX_DEPTH).onFail { _, _ -> /* 忽略不可读子目录 */ }
                    .forEach { f ->
                        if (out.size >= MAX_FIND) return@forEach
                        if (f.name.contains(q, ignoreCase = true)) {
                            out.add(f.relativeTo(t.file).path + (if (f.isDirectory) "/" else " (${f.length()}B)"))
                        }
                    }
                out
            }
            Root.DOWNLOAD -> {
                if (kind == PrivKind.NONE) {
                    return false to "查找下载目录需要专家模式（root/Shizuku）"
                }
                val r = Privileged.exec(
                    "find ${shQuote(t.file.absolutePath)} -maxdepth $MAX_DEPTH -iname ${shQuote("*$q*")}",
                    kind, 15000)
                if (!r.ok && r.out.isBlank()) return false to "查找失败：${r.err.trim().ifEmpty { "退出码 ${r.code}" }}"
                r.out.lines().filter { it.isNotBlank() }.map { it.removePrefix(t.file.absolutePath).trimStart('/') }
                    .take(MAX_FIND)
            }
        }
        return true to if (hits.isEmpty()) "在 ${t.display} 下没找到包含「$q」的文件"
        else "=== 找到 ${hits.size} 项 ===\n" + hits.joinToString("\n") +
            (if (hits.size >= MAX_FIND) "\n…（最多显示 $MAX_FIND 项）" else "")
    }
}
