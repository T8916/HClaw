package com.hydrogenclaw.app

import android.system.Os
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * 极简 tar.gz 解包器 (v0.13.0)。
 *
 * 为什么自己写：Android 上没有 `tar` 可用（API 24+ 也没有可靠的 busybox），
 * 而 rootfs 的首次安装必须在**应用内**完成，否则「自包含」就断了。
 *
 * 支持范围 = Alpine/Debian minirootfs 实际会用到的那部分：
 * 普通文件、目录、**符号链接**、硬链接、ustar 前缀、GNU 长文件名(L/K)、PAX 头(x/g)、
 * 八进制/Base-256 两种 size 编码、可执行位。
 *
 * 安全：拒绝绝对路径与 `..` 逃逸，所有落点都必须在 dest 之内。
 */
object TarGz {

    data class Result(
        val files: Int,
        val dirs: Int,
        val symlinks: Int,
        val hardlinks: Int,
        val skipped: Int,
        /** 软链创建失败（退化为复制）的次数；为 0 才算完全无损 */
        val linkFallbacks: Int,
        val bytes: Long,
    )

    private const val BLOCK = 512

    fun extract(gz: InputStream, dest: File, onTick: ((Int) -> Unit)? = null): Result {
        dest.mkdirs()
        val root = dest.canonicalFile
        var files = 0
        var dirs = 0
        var symlinks = 0
        var hardlinks = 0
        var skipped = 0
        var fallbacks = 0
        var bytes = 0L

        // 自动识别 gzip：aapt 打包时会把 .tar.gz 解成裸 .tar 并改名，两种都要吃
        val pb = java.io.PushbackInputStream(gz.buffered(64 * 1024), 2)
        val magic = ByteArray(2)
        val n = pb.read(magic)
        if (n > 0) pb.unread(magic, 0, n)
        val isGzip = n == 2 && magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte()
        val input: InputStream = if (isGzip) GZIPInputStream(pb, 64 * 1024) else pb

        input.buffered(64 * 1024).use { input ->
            var pendingName: String? = null
            var pendingLink: String? = null
            val pax = HashMap<String, String>()
            var total = 0

            while (true) {
                val header = readBlock(input) ?: break
                if (header.all { it == 0.toByte() }) break

                var name = readString(header, 0, 100)
                val mode = readOctal(header, 100, 8)
                val size = readSize(header, 124, 12)
                val type = header[156].toInt().toChar()
                var link = readString(header, 157, 100)
                val magic = readString(header, 257, 6)
                if (magic.startsWith("ustar")) {
                    val prefix = readString(header, 345, 155)
                    if (prefix.isNotEmpty()) name = "$prefix/$name"
                }
                val body = readBody(input, size)
                bytes += body.size

                when (type) {
                    'L' -> { pendingName = body.toString(Charsets.UTF_8).trimEnd('\u0000'); continue }
                    'K' -> { pendingLink = body.toString(Charsets.UTF_8).trimEnd('\u0000'); continue }
                    'x' -> { parsePax(body, pax); continue }
                    'g' -> continue                       // 全局 pax，忽略
                    else -> Unit
                }

                val finalName = pax["path"] ?: pendingName ?: name
                val finalLink = pax["linkpath"] ?: pendingLink ?: link
                pax.clear(); pendingName = null; pendingLink = null

                val target = safeResolve(root, finalName)
                if (target == null) { skipped++; continue }
                when (type) {
                    '5' -> { target.mkdirs(); dirs++ }
                    '2' -> {
                        target.parentFile?.mkdirs()
                        target.delete()
                        // minirootfs 里的软链几乎都是**绝对目标**（/bin/busybox）。
                        // 绝对软链在 host 视角是悬空的，靠着 proot 去翻译并不可靠，
                        // 所以解包时直接改写成等价的相对软链（bin/sh -> busybox）。
                        val linkTarget = relLink(finalName, finalLink)
                        if (!symlink(linkTarget, target)) {
                            val src = safeResolve(root, linkTarget)
                            if (src != null && src.isFile && src.length() < 8L * 1024 * 1024) {
                                src.copyTo(target, overwrite = true); fallbacks++
                            } else skipped++
                        }
                        symlinks++
                    }
                    '1' -> {
                        target.parentFile?.mkdirs()
                        val src = safeResolve(root, finalLink)
                        if (src != null && src.isFile) { src.copyTo(target, overwrite = true); hardlinks++ } else skipped++
                    }
                    else -> {
                        target.parentFile?.mkdirs()
                        target.writeBytes(body)
                        if (mode and 0b001_001_001 != 0) target.setExecutable(true, false)
                        files++
                    }
                }
                total++
                if (onTick != null && total % 40 == 0) onTick(total)
            }
            onTick?.invoke(total)
        }
        return Result(files, dirs, symlinks, hardlinks, skipped, fallbacks, bytes)
    }

    /* ---------------- 内部 ---------------- */

    /** 把绝对软链目标改写成相对目标（相对软链自身所在目录），避免 host 视角悬空。 */
    private fun relLink(linkPath: String, linkTarget: String): String {
        if (!linkTarget.startsWith("/")) return linkTarget
        // 成员名常带 "./" 前缀，先归一，否则会把 "." 当成一级目录算出多余的 ".."
        val dir = linkPath.trimStart('/').split('/')
            .filter { it.isNotEmpty() && it != "." }
            .dropLast(1)
        val tgt = linkTarget.trimStart('/').split('/').filter { it.isNotEmpty() && it != "." }
        if (tgt.isEmpty()) return "."
        var i = 0
        while (i < dir.size && i < tgt.size - 1 && dir[i] == tgt[i]) i++
        val ups = List(dir.size - i) { ".." }
        return (ups + tgt.drop(i)).joinToString("/").ifEmpty { "." }
    }

    private fun safeResolve(root: File, raw: String): File? {        val cleaned = raw.replace('\\', '/').trimStart('/')
        if (cleaned.isEmpty()) return null
        val f = File(root, cleaned)
        val canon = try { f.canonicalFile } catch (_: Throwable) { return null }
        return if (canon.path == root.path || canon.path.startsWith(root.path + File.separator)) canon else null
    }

    private fun symlink(linkName: String, target: File): Boolean = try {
        Os.symlink(linkName, target.absolutePath)
        true
    } catch (_: Throwable) {
        try { java.nio.file.Files.createSymbolicLink(target.toPath(), File(linkName).toPath()); true }
        catch (_: Throwable) { false }
    }

    private fun readBody(input: InputStream, size: Long): ByteArray {
        if (size <= 0) return ByteArray(0)
        val data = ByteArray(size.toInt())
        var off = 0
        while (off < data.size) {
            val n = input.read(data, off, data.size - off)
            if (n < 0) break
            off += n
        }
        val pad = ((BLOCK - (size % BLOCK)) % BLOCK).toInt()
        skipFully(input, pad)
        return if (off == data.size) data else data.copyOf(off)
    }

    private fun readBlock(input: InputStream): ByteArray? {
        val b = ByteArray(BLOCK)
        var off = 0
        while (off < BLOCK) {
            val n = input.read(b, off, BLOCK - off)
            if (n < 0) return if (off == 0) null else null
            off += n
        }
        return b
    }

    private fun skipFully(input: InputStream, n: Int) {
        var left = n.toLong()
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) { if (input.read() < 0) return; left-- } else left -= s
        }
    }

    private fun readString(b: ByteArray, off: Int, len: Int): String {
        var end = off
        val max = minOf(off + len, b.size)
        while (end < max && b[end] != 0.toByte()) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    private fun readOctal(b: ByteArray, off: Int, len: Int): Int {
        val s = readString(b, off, len).trim()
        return s.toIntOrNull(8) ?: 0
    }

    /** size 字段可能是八进制，也可能是 Base-256（首字节 0x80 置位）。 */
    private fun readSize(b: ByteArray, off: Int, len: Int): Long {
        if (b[off].toInt() and 0x80 != 0) {
            var v = (b[off].toInt() and 0x7f).toLong()
            for (i in 1 until len) v = (v shl 8) or (b[off + i].toLong() and 0xff)
            return v
        }
        val s = readString(b, off, len).trim()
        return s.toLongOrNull(8) ?: 0L
    }

    private fun parsePax(body: ByteArray, out: MutableMap<String, String>) {
        var i = 0
        while (i < body.size) {
            var sp = i
            while (sp < body.size && body[sp] != ' '.code.toByte()) sp++
            val len = String(body, i, sp - i, Charsets.UTF_8).toIntOrNull() ?: return
            if (len <= 0 || i + len > body.size) return
            val rec = String(body, sp + 1, i + len - sp - 2, Charsets.UTF_8)
            val eq = rec.indexOf('=')
            if (eq > 0) out[rec.substring(0, eq)] = rec.substring(eq + 1)
            i += len
        }
    }
}
