package com.hydrogenclaw.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * HuggingFace `tokenizer.json` 的纯 Kotlin 实现（Byte-Level BPE），v0.14.0.
 *
 * 为什么自己写: ONNX 只给图和权重，分词要自己做；Android 上没有现成的 HF tokenizers 绑定，
 * 而 llama.cpp 的 tokenizer 只服务 GGUF（读不了 tokenizer.json 的 merges）。
 *
 * 覆盖范围（本工程 13 档 ONNX 模型全部适用）：
 *  - model.type = "BPE"（Qwen2.5 / Qwen3 / Llama-3.2 / GPT-2 都是）
 *  - pre_tokenizer = ByteLevel（GPT-2 正则切分 + 字节→unicode 映射）
 *  - added_tokens（`<|im_start|>` `<|eot_id|>` 这类特殊 token 整体匹配，不参与 BPE）
 *
 * 明确不覆盖: Unigram(SentencePiece) 模型、WordPiece(BERT 系)、以及自定义 pre_tokenizer。
 * 遇到不支持的 tokenizer.json 会在 [load] 里抛错并说明原因，不会静默产出乱码。
 */
class HfTokenizer private constructor(
    private val vocab: Map<String, Int>,
    private val idToToken: Array<String?>,
    private val ranks: Map<String, Int>,
    private val added: List<Added>,
    private val eosIds: Set<Int>,
    private val bosId: Int?,
    private val padId: Int?,
    val modelType: String,
) {

    data class Added(val content: String, val id: Int, val special: Boolean)

    /** 字节 → 可见 unicode 字符（GPT-2 byte-level 表） */
    private val byteToChar = HashMap<Int, Char>(256)
    private val charToByte = HashMap<Char, Int>(256)
    private val bpeCache = HashMap<String, List<Int>>()

    init {
        var n = 0
        for (b in 0..255) {
            val printable = (b in 33..126) || (b in 161..172) || (b in 174..255)
            val c = if (printable) b.toChar() else (256 + n++).toChar()
            byteToChar[b] = c
            charToByte[c] = b
        }
        added.sortedByDescending { it.content.length }
    }

    val vocabSize: Int get() = idToToken.size

    /* ---------------- 编码 ---------------- */

    fun encode(text: String): List<Int> = encode(text, addSpecial = false)

    fun encode(text: String, addSpecial: Boolean): List<Int> {
        val out = ArrayList<Int>(text.length / 2 + 8)
        val specials = added.filter { it.special }.sortedByDescending { it.content.length }
        var i = 0
        val buf = StringBuilder()
        fun flush() {
            if (buf.isEmpty()) return
            out.addAll(encodeOrdinary(buf.toString()))
            buf.setLength(0)
        }
        while (i < text.length) {
            val hit = specials.firstOrNull { text.startsWith(it.content, i) }
            if (hit != null) {
                flush()
                out.add(hit.id)
                i += hit.content.length
            } else {
                buf.append(text[i])
                i++
            }
        }
        flush()
        if (addSpecial) bosId?.let { out.add(0, it) }
        return out
    }

    /** 普通文本：先按 GPT-2 正则切块，再逐块 byte-level BPE */
    private fun encodeOrdinary(text: String): List<Int> {
        val out = ArrayList<Int>()
        PRETOKEN.findAll(text).forEach { m ->
            out.addAll(bpe(byteLevel(m.value)))
        }
        if (PRETOKEN.findAll(text).none()) {
            // 正则没命中（纯空白等极端情况）：整段兜底
            if (text.isNotEmpty()) out.addAll(bpe(byteLevel(text)))
        }
        return out
    }

    private fun byteLevel(piece: String): String {
        val sb = StringBuilder(piece.length * 2)
        piece.toByteArray(Charsets.UTF_8).forEach { b ->
            sb.append(byteToChar[b.toInt() and 0xFF] ?: '?')
        }
        return sb.toString()
    }

    private fun bpe(token: String): List<Int> {
        bpeCache[token]?.let { return it }
        if (token.length <= 1) {
            val id = vocab[token] ?: unkId
            val one = listOf(id)
            cache(token, one)
            return one
        }
        var word = token.map { it.toString() }.toMutableList()
        while (true) {
            var bestRank = Int.MAX_VALUE
            var bestAt = -1
            for (k in 0 until word.size - 1) {
                val r = ranks[word[k] + SEP + word[k + 1]] ?: continue
                if (r < bestRank) {
                    bestRank = r
                    bestAt = k
                }
            }
            if (bestAt < 0) break
            val merged = word[bestAt] + word[bestAt + 1]
            word = (word.subList(0, bestAt) + merged + word.subList(bestAt + 2, word.size)).toMutableList()
        }
        val ids = word.map { vocab[it] ?: unkId }
        cache(token, ids)
        return ids
    }

    private fun cache(key: String, ids: List<Int>) {
        if (bpeCache.size > 40_000) bpeCache.clear()
        bpeCache[key] = ids
    }

    private val unkId: Int by lazy {
        vocab["<unk>"] ?: vocab["<|endoftext|>"] ?: 0
    }

    /* ---------------- 解码 ---------------- */

    fun decode(ids: List<Int>, skipSpecial: Boolean = true): String {
        val bytes = java.io.ByteArrayOutputStream(ids.size * 3)
        ids.forEach { id ->
            val tok = idToToken.getOrNull(id) ?: return@forEach
            val isSpecial = added.any { it.id == id && it.special }
            if (skipSpecial && isSpecial) return@forEach
            tok.forEach { ch ->
                val b = charToByte[ch]
                if (b != null) bytes.write(b) else {
                    // 不在 byte-level 表里的字符（正常不会出现）：按 UTF-8 原样补
                    bytes.write(ch.toString().toByteArray(Charsets.UTF_8))
                }
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8).replace("\uFFFD", "")
    }

    fun isStop(id: Int): Boolean = id in eosIds

    /** 单 token 文本（调试/逐字流式用） */
    fun tokenText(id: Int): String = decode(listOf(id))

    /** 单 token 的原始字节（byte-level BPE 下一个汉字会被切成 2~3 个 token，逐 token 解码必丢字）。 */
    fun tokenBytes(id: Int): ByteArray {
        val tok = idToToken.getOrNull(id) ?: return ByteArray(0)
        if (added.any { it.id == id && it.special }) return ByteArray(0)
        val out = java.io.ByteArrayOutputStream(tok.length)
        tok.forEach { ch ->
            val b = charToByte[ch]
            if (b != null) out.write(b) else out.write(ch.toString().toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    /**
     * v0.16.1：把「累积字节」解成**完整**的 UTF-8 前缀，尾部不完整的多字节序列留给下一轮。
     * 之前是 `decode(listOf(id))` 逐 token 解，半个汉字的字节被当成非法序列、又被
     * `.replace("\uFFFD","")` 丢掉 —— 表现就是中文整段消失或只剩零散单字。
     */
    fun decodeUtf8Prefix(bytes: ByteArray): Pair<String, ByteArray> {
        if (bytes.isEmpty()) return "" to ByteArray(0)
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
        val inBuf = java.nio.ByteBuffer.wrap(bytes)
        val outBuf = java.nio.CharBuffer.allocate(bytes.size + 8)
        val r = dec.decode(inBuf, outBuf, false)
        outBuf.flip()
        val text = outBuf.toString()
        val remain = if (r.isUnderflow && inBuf.hasRemaining()) {
            ByteArray(inBuf.remaining()).also { inBuf.get(it) }
        } else ByteArray(0)
        return text to remain
    }

    companion object {
        private const val SEP = "\u0001"

        /** GPT-2 官方切分正则（ByteLevel 的 use_regex） */
        private val PRETOKEN = Regex(
            "'s|'t|'re|'ve|'m|'ll|'d| ?\\p{L}+| ?\\p{N}+| ?[^\\s\\p{L}\\p{N}]+|\\s+(?!\\S)|\\s+"
        )

        fun load(tokenizerJson: File, config: OnnxModelFiles.Config?): HfTokenizer {
            if (!tokenizerJson.isFile) throw RuntimeException("缺少 tokenizer.json：${tokenizerJson.absolutePath}")
            val root = JSONObject(tokenizerJson.readText())
            val model = root.optJSONObject("model") ?: throw RuntimeException("tokenizer.json 缺少 model 段")
            val type = model.optString("type", "")
            if (type != "BPE") {
                throw RuntimeException("暂不支持 $type 分词器（本工程只实现了 BPE）；请换 Qwen/Llama/GPT2 系 ONNX 模型")
            }
            val vObj = model.optJSONObject("vocab") ?: throw RuntimeException("tokenizer.json 缺少 vocab")
            val vocab = HashMap<String, Int>(vObj.length() * 2)
            vObj.keys().forEach { k -> vocab[k] = vObj.getInt(k) }

            val merges = ArrayList<String>()
            val mArr: JSONArray? = model.optJSONArray("merges")
            if (mArr != null) {
                for (i in 0 until mArr.length()) {
                    val e = mArr.get(i)
                    // 两种写法都见过: ["a b", ...] 或 [["a","b"], ...]
                    merges.add(if (e is JSONArray) e.getString(0) + " " + e.getString(1) else e.toString())
                }
            }
            val ranks = HashMap<String, Int>(merges.size * 2)
            merges.forEachIndexed { rank, m ->
                val sp = m.indexOf(' ')
                if (sp > 0) ranks[m.substring(0, sp) + SEP + m.substring(sp + 1)] = rank
            }

            val added = ArrayList<Added>()
            val aArr = root.optJSONArray("added_tokens")
            if (aArr != null) {
                for (i in 0 until aArr.length()) {
                    val o = aArr.getJSONObject(i)
                    val content = o.optString("content")
                    if (content.isEmpty()) continue
                    added.add(Added(content, o.optInt("id", -1), o.optBoolean("special", false)))
                    // 特殊 token 也可能不在 vocab 里，补进去才能编码/解码对齐
                    if (!vocab.containsKey(content) && o.optInt("id", -1) >= 0) vocab[content] = o.optInt("id")
                }
            }

            var maxId = 0
            vocab.values.forEach { if (it > maxId) maxId = it }
            added.forEach { if (it.id > maxId) maxId = it.id }
            val idToToken = arrayOfNulls<String>(maxId + 1)
            vocab.forEach { (t, id) -> if (id in 0..maxId) idToToken[id] = t }
            added.forEach { if (it.id in 0..maxId) idToToken[it.id] = it.content }

            val eos = LinkedHashSet<Int>()
            config?.eosIds?.forEach { eos.add(it) }
            added.filter { it.special && (it.content.contains("end") || it.content == "<|eot_id|>" || it.content == "</s>") }
                .forEach { eos.add(it.id) }
            if (eos.isEmpty()) vocab["<|endoftext|>"]?.let { eos.add(it) }

            return HfTokenizer(
                vocab = vocab, idToToken = idToToken, ranks = ranks, added = added,
                eosIds = eos,
                bosId = config?.bosId,
                padId = config?.padId,
                modelType = type,
            )
        }
    }
}

/** ONNX 档位的 config.json / generation_config.json 读取（只取推理真正要用的字段）。 */
object OnnxModelFiles {

    data class Config(
        val eosIds: List<Int>,
        val bosId: Int?,
        val padId: Int?,
        val maxPositions: Int,
        val hiddenLayers: Int,
        val numHeads: Int,
        val numKvHeads: Int,
        val headDim: Int,
    )

    fun read(dir: File): Config {
        val cfg = try {
            JSONObject(File(dir, "config.json").readText())
        } catch (_: Throwable) { JSONObject() }
        val gen = try {
            JSONObject(File(dir, "generation_config.json").readText())
        } catch (_: Throwable) { JSONObject() }

        val eos = ArrayList<Int>()
        gen.opt("eos_token_id")?.let { v ->
            if (v is JSONArray) for (i in 0 until v.length()) eos.add(v.getInt(i)) else if (v is Number) eos.add(v.toInt())
        }
        if (eos.isEmpty()) cfg.opt("eos_token_id")?.let { v ->
            if (v is JSONArray) for (i in 0 until v.length()) eos.add(v.getInt(i)) else if (v is Number) eos.add(v.toInt())
        }
        val bos = cfg.optInt("bos_token_id", -1).takeIf { it >= 0 }
        val pad = cfg.optInt("pad_token_id", -1).takeIf { it >= 0 }
        val hidden = cfg.optInt("num_hidden_layers", 0)
        val heads = cfg.optInt("num_attention_heads", 0)
        val kv = cfg.optInt("num_key_value_heads", heads)
        val hd = cfg.optInt("head_dim", 0).takeIf { it > 0 }
            ?: (if (heads > 0) cfg.optInt("hidden_size", 0) / heads else 0)
        return Config(
            eosIds = eos,
            bosId = bos,
            padId = pad,
            maxPositions = cfg.optInt("max_position_embeddings", 4096),
            hiddenLayers = hidden,
            numHeads = heads,
            numKvHeads = kv,
            headDim = hd,
        )
    }
}

/** 对话模板拼装：ONNX 不会替我们套模板，套错就答非所问。 */
object OnnxChatTemplate {

    /**
     * @param system 系统提示（可空）；@param user 用户/指令全文
     * @param noThink 只有 Qwen3 系需要 `/no_think`（否则它会先输出思考段把 token 烧光）；
     *                Qwen2.5 / Llama / GPT2 传 false，不能乱塞软开关。
     */
    fun render(template: OnnxTemplate, system: String?, user: String, noThink: Boolean = false): String {
        val body = if (noThink && template == OnnxTemplate.CHATML) "$user\n/no_think" else user
        return when (template) {
            OnnxTemplate.CHATML -> buildString {
                if (!system.isNullOrBlank()) append("<|im_start|>system\n").append(system).append("<|im_end|>\n")
                append("<|im_start|>user\n").append(body).append("<|im_end|>\n")
                append("<|im_start|>assistant\n")
            }
            OnnxTemplate.LLAMA3 -> buildString {
                append("<|begin_of_text|>")
                if (!system.isNullOrBlank()) {
                    append("<|start_header_id|>system<|end_header_id|>\n\n").append(system).append("<|eot_id|>")
                }
                append("<|start_header_id|>user<|end_header_id|>\n\n").append(body).append("<|eot_id|>")
                append("<|start_header_id|>assistant<|end_header_id|>\n\n")
            }
            OnnxTemplate.PLAIN -> user
        }
    }

    /** 模板自带终止串：解码时一旦出现就截断（token 级 + 文本级双保险）。 */
    fun stops(template: OnnxTemplate): List<String> = when (template) {
        OnnxTemplate.CHATML -> listOf("<|im_end|>", "<|im_start|>", "<|endoftext|>")
        OnnxTemplate.LLAMA3 -> listOf("<|eot_id|>", "<|start_header_id|>", "<|end_of_text|>", "<|begin_of_text|>")
        OnnxTemplate.PLAIN -> listOf("<|endoftext|>")
    }

    /** Qwen3 系默认会先输出 思考段；端侧 token 预算有限，默认要求它别想。 */


    /** 清掉模型可能吐出来的特殊标记与多余空白，别让它们进聊天气泡。 */
    fun clean(text: String): String {
        var t = text
        listOf("<|im_end|>", "<|im_start|>", "<|endoftext|>", "<|eot_id|>", "<|start_header_id|>",
            "<|end_header_id|>", "<|begin_of_text|>", "<|end_of_text|>", "</s>").forEach {
            t = t.replace(it, "")
        }
        // v0.18.0: 统一的思考段剥离（DeepSeek-R1 的字面量 "\n"、Qwen3 的 "</think>" / " thinking" 等都能处理）
        return stripThinking(t)
    }
}

