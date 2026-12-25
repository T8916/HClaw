package com.hydrogenclaw.app

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import org.json.JSONObject

/**
 * 联网工具 (v0.4.0): 给模型互联网权限.
 *  - web_search: Bing RSS 搜索 (优先 cn.bing.com, 兜底 www.bing.com), 返回 标题+链接+摘要.
 *  - fetch_url : 抓取网页并抽正文 (去 script/style/标签, 解 HTML 实体), 截断防撑爆小模型上下文.
 * 都是只读工具, 走网关 ALLOW; 联网开关由网关的 internetEnabled 门禁控制 (工程模式可关闭).
 */
object WebTools {

    private const val UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    fun search(query: String): Pair<Boolean, String> {
        val q = query.trim()
        if (q.isEmpty()) return false to "缺少搜索关键词 query"
        val enc = try {
            URLEncoder.encode(q, "UTF-8")
        } catch (_: Exception) {
            q
        }
        val urls = listOf(
            "https://cn.bing.com/search?format=rss&q=$enc",
            "https://www.bing.com/search?format=rss&q=$enc",
        )
        var lastErr = "没有找到结果"
        for (u in urls) {
            try {
                val (code, body) = get(u, 300_000)
                if (code !in 200..299) {
                    lastErr = "HTTP $code"
                    continue
                }
                val items = parseRss(body)
                if (items.isNotEmpty()) {
                    val lines = items.take(5).mapIndexed { i, item ->
                        val (t, l, d) = item
                        "${i + 1}. $t\n   $l" + (if (d.isNotEmpty()) "\n   $d" else "")
                    }
                    return true to "搜索「$q」的结果：\n" + lines.joinToString("\n")
                }
                lastErr = "没有找到结果"
            } catch (e: Exception) {
                lastErr = e.message ?: e.javaClass.simpleName
            }
        }
        return false to "联网搜索失败，已跳过联网（$lastErr）——未使用任何搜索结果；请检查本机网络连接或稍后重试"
    }

    fun fetch(rawUrl: String): Pair<Boolean, String> {
        var u = rawUrl.trim()
        if (u.isEmpty()) return false to "缺少网页地址 url"
        // v0.25.8: 协议大小写不敏感, 避免 "HTTP://example.com" 被误补成 "https://HTTP://..."
        val lower = u.lowercase(Locale.US)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) u = "https://$u"
        return try {
            val (code, body) = get(u, 400_000)
            if (code !in 200..299) return false to "读取网页失败：HTTP $code"
            val title = Regex("(?is)<title[^>]*>(.*?)</title>").find(body)
                ?.groupValues?.get(1)?.let { cleanText(it) }.orEmpty()
            val text = htmlToText(body).take(1200)
            if (text.length < 15 && title.isEmpty()) return false to "网页没有可读文本（可能需要登录或由脚本渲染）"
            val head = if (title.isNotEmpty()) "标题：$title\n" else ""
            true to head + "正文摘要：" + text.ifEmpty { "（无正文）" }
        } catch (e: Exception) {
            false to "读取网页失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /* ==================== 天气技能 (v0.5.0): Open-Meteo 结构化数据 ==================== */

    /**
     * 查城市天气: 地理编码 (Open-Meteo geocoding) -> 实时 + 未来 3 天预报.
     * 返回人类可读的中文天气报告; 不再用 web_search 抄百度/必应网页摘要 (慢且不准).
     */
    fun weather(cityRaw: String): Pair<Boolean, String> {
        val asked = cityRaw.trim()
        val city = asked.ifEmpty { "北京" }
        val note = if (asked.isEmpty()) "（未指定城市，按默认城市查询）\n" else ""
        return try {
            val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=" +
                URLEncoder.encode(city, "UTF-8") + "&count=1&language=zh&format=json"
            val (gCode, gBody) = get(geoUrl, 64_000, 6000, 8000)
            if (gCode !in 200..299) return false to "查天气失败：地理编码服务 HTTP $gCode"
            val g = JSONObject(gBody)
            val results = g.optJSONArray("results")
            if (results == null || results.length() == 0) {
                return false to "没找到城市「$city」的天气数据（换个更常见的城市名试试，如 北京 / 上海 / 深圳）"
            }
            val loc = results.getJSONObject(0)
            val name = loc.optString("name", city)
            val admin = loc.optString("admin1", "")
            val lat = loc.optDouble("latitude")
            val lon = loc.optDouble("longitude")
            val fcUrl = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min" +
                "&timezone=auto&forecast_days=3"
            val (fCode, fBody) = get(fcUrl, 64_000, 6000, 8000)
            if (fCode !in 200..299) return false to "查天气失败：预报服务 HTTP $fCode"
            val f = JSONObject(fBody)
            val cur = f.optJSONObject("current") ?: return false to "查天气失败：预报数据缺少 current 字段"
            val daily = f.optJSONObject("daily")
            val out = StringBuilder()
            out.append(note)
            out.append("${name}${if (admin.isNotEmpty()) "（$admin）" else ""} 实时天气：")
            out.append(wmoText(cur.optInt("weather_code", -1)))
            out.append("，气温 ${fmtNum(cur.optDouble("temperature_2m", Double.NaN))}°C")
            val feels = cur.optDouble("apparent_temperature", Double.NaN)
            if (!feels.isNaN()) out.append("（体感 ${fmtNum(feels)}°C）")
            val hum = cur.optDouble("relative_humidity_2m", Double.NaN)
            if (!hum.isNaN()) out.append("，湿度 ${hum.toInt()}%")
            val wind = cur.optDouble("wind_speed_10m", Double.NaN)
            if (!wind.isNaN()) out.append("，风速 ${fmtNum(wind)} km/h")
            if (daily != null) {
                val dates = daily.optJSONArray("time")
                val codes = daily.optJSONArray("weather_code")
                val maxs = daily.optJSONArray("temperature_2m_max")
                val mins = daily.optJSONArray("temperature_2m_min")
                if (dates != null) {
                    val labels = listOf("今天", "明天", "后天")
                    for (i in 0 until minOf(dates.length(), 3)) {
                        val d = dates.optString(i, "")
                        val shortDate = if (d.length >= 10) d.substring(5) else d
                        val label = labels.getOrElse(i) { shortDate }
                        out.append("\n$label（$shortDate）：")
                        out.append(wmoText(codes?.optInt(i, -1) ?: -1))
                        val mx = maxs?.optDouble(i, Double.NaN) ?: Double.NaN
                        val mn = mins?.optDouble(i, Double.NaN) ?: Double.NaN
                        if (!mx.isNaN() && !mn.isNaN()) {
                            out.append("，${fmtNum(mn)}~${fmtNum(mx)}°C")
                        }
                    }
                }
            }
            true to out.toString()
        } catch (e: Exception) {
            false to "查天气失败：${e.message ?: e.javaClass.simpleName}（请检查本机网络连接）"
        }
    }

    private fun fmtNum(v: Double): String = if (v.isNaN()) "?" else String.format(java.util.Locale.US, "%.1f", v).removeSuffix(".0")

    /** WMO 天气码 -> 中文描述 (Open-Meteo 文档口径). */
    private fun wmoText(code: Int): String = when (code) {
        0 -> "晴"; 1 -> "大部晴朗"; 2 -> "多云"; 3 -> "阴"
        45, 48 -> "雾"
        51, 53, 55 -> "毛毛雨"; 56, 57 -> "冻毛毛雨"
        61 -> "小雨"; 63 -> "中雨"; 65 -> "大雨"; 66, 67 -> "冻雨"
        71 -> "小雪"; 73 -> "中雪"; 75 -> "大雪"; 77 -> "雪粒"
        80 -> "阵雨"; 81 -> "中阵雨"; 82 -> "强阵雨"
        85, 86 -> "阵雪"
        95 -> "雷阵雨"; 96, 99 -> "雷阵雨伴冰雹"
        else -> "未知天气"
    }

    private fun get(url: String, maxBytes: Int, connectTimeoutMs: Int = 6000, readTimeoutMs: Int = 8000): Pair<Int, String> {
        // (v0.5.0) 允许调用方传入较短超时; 旧调用仍用默认 6s/8s
        return getInternal(url, maxBytes, connectTimeoutMs, readTimeoutMs)
    }

    /**
     * v0.25.2: SSRF 防护 —— 只允许访问公网 http/https 地址.
     * 拒绝本机 / 内网 / 链路本地 / 保留 / 组播地址, 且重定向每一跳都要重新校验.
     */
    private fun validatePublicUrl(url: URL) {
        if (url.protocol != "http" && url.protocol != "https") {
            throw IllegalArgumentException("不支持的协议：${url.protocol}（只允许 http/https）")
        }
        if (url.userInfo != null) throw IllegalArgumentException("禁止 URL 携带账号密码")
        val host = url.host?.lowercase(Locale.US)?.trim()?.trimEnd('.').orEmpty()
        if (host.isEmpty()) throw IllegalArgumentException("URL 缺少主机名")
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
            host.endsWith(".internal") || host.endsWith(".home.arpa")) {
            throw IllegalArgumentException("出于安全考虑，禁止访问本机或内网地址（$host）")
        }
        val addrs = try {
            InetAddress.getAllByName(host)
        } catch (e: Exception) {
            throw IllegalArgumentException("无法解析主机名：$host", e)
        }
        if (addrs.isEmpty() || addrs.any { isBlockedIp(it.address) }) {
            throw IllegalArgumentException("出于安全考虑，禁止访问本机、内网或保留地址（$host）")
        }
    }

    private fun isBlockedIp(ip: ByteArray): Boolean = when (ip.size) {
        4 -> {
            val a = ip[0].toInt() and 0xFF
            val b = ip[1].toInt() and 0xFF
            val c = ip[2].toInt() and 0xFF
            a == 0 || a == 10 || a == 127 || (a == 100 && b in 64..127) || a >= 224 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 192 && b == 0 && (c == 0 || c == 2)) ||
                (a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100))) ||
                (a == 203 && b == 0 && c == 113)
        }
        16 -> {
            val v4Mapped = ip.copyOfRange(0, 12).contentEquals(
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1))
            if (v4Mapped) isBlockedIp(ip.copyOfRange(12, 16))
            else {
                val b0 = ip[0].toInt() and 0xFF
                val b1 = ip[1].toInt() and 0xFF
                val allZero = ip.all { it == 0.toByte() }
                val loopback = ip.copyOfRange(0, 15).all { it == 0.toByte() } && ip[15] == 1.toByte()
                allZero || loopback || (b0 and 0xFE) == 0xFC ||
                    (b0 == 0xFE && (b1 and 0xC0) == 0x80) || b0 >= 0xFF
            }
        }
        else -> true
    }

    /**
     * v0.25.5: 供 APK 下载等非 fetch_url 联网通道复用的公网安全连接.
     * 与 fetch_url 同口径: 逐跳校验 DNS 解析 IP, 禁止私网/本机/保留地址, 最多 3 跳重定向.
     * 调用方负责在 finally 中 disconnect().
     */
    fun openPublicConnection(rawUrl: String, connectTimeoutMs: Int = 15_000,
                             readTimeoutMs: Int = 60_000): HttpURLConnection {
        var current = URL(rawUrl.trim())
        for (hop in 0..3) {
            validatePublicUrl(current)
            val conn = (current.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", UA)
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                        ?: throw IllegalArgumentException("重定向缺少 Location")
                    conn.disconnect()
                    current = URL(current, loc)
                    continue
                }
                return conn
            } catch (e: Exception) {
                conn.disconnect()
                throw e
            }
        }
        throw IllegalArgumentException("重定向次数过多（超过 3 跳）")
    }

    private fun getInternal(url: String, maxBytes: Int, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<Int, String> {
        var current = URL(url)
        for (hop in 0..3) {
            validatePublicUrl(current)
            val conn = (current.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return code to ""
                    current = URL(current, loc)
                    continue
                }
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val buf = ByteArrayOutputStream()
                stream?.use { s ->
                    val tmp = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = s.read(tmp)
                        if (n < 0) break
                        val take = minOf(n, maxBytes - total)
                        if (take > 0) {
                            buf.write(tmp, 0, take)
                            total += take
                        }
                        if (total >= maxBytes) break
                    }
                }
                return code to buf.toByteArray().toString(Charsets.UTF_8)
            } finally {
                conn.disconnect()
            }
        }
        return 0 to "重定向次数过多（超过 3 跳）"
    }

    /** 解析 Bing RSS: <item><title>..</title><link>..</link><description>..</description></item> */
    fun parseRss(xml: String): List<Triple<String, String, String>> {
        val items = ArrayList<Triple<String, String, String>>()
        val itemRe = Regex("<item>(.*?)</item>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (m in itemRe.findAll(xml)) {
            val block = m.groupValues[1]
            val title = cleanText(tag(block, "title"))
            val link = tag(block, "link")
            val desc = cleanText(tag(block, "description")).take(140)
            if (title.isNotEmpty() || link.isNotEmpty()) items.add(Triple(title, link, desc))
            if (items.size >= 8) break
        }
        return items
    }

    private fun tag(xml: String, name: String): String =
        Regex("<$name[^>]*>(.*?)</$name>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(xml)?.groupValues?.get(1)?.trim().orEmpty()

    /** HTML -> 可读纯文本: 去 script/style/注释/标签, 解实体, 压缩空白. */
    fun htmlToText(html: String): String {
        var s = html
        s = s.replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
        s = s.replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
        s = s.replace(Regex("(?is)<noscript[^>]*>.*?</noscript>"), " ")
        s = s.replace(Regex("(?is)<!--.*?-->"), " ")
        s = s.replace(Regex("(?i)<(br|/p|/div|/li|/h[1-6]|/tr)[^>]*>"), "\n")
        s = s.replace(Regex("<[^>]+>"), " ")
        s = decodeEntities(s)
        return s.lines()
            .map { it.replace(Regex("[ \\t\\u00A0]+"), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .replace(Regex("\\n{3,}"), "\n\n")
    }

    fun decodeEntities(s: String): String {
        var out = s
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        // v0.25.8: Character.toChars 对代理码点 0xD800..0xDFFF 会抛 IllegalArgumentException,
        // 网页里一个恶意实体就能让 fetch_url 整页解析失败; 与浏览器/html.unescape 一致替换为 U+FFFD.
        fun codePoint(cp: Int?, raw: String): String = when {
            cp == null || cp !in 1..0x10FFFF -> raw
            cp in 0xD800..0xDFFF -> "\uFFFD"
            else -> String(Character.toChars(cp))
        }
        out = Regex("&#x([0-9a-fA-F]+);").replace(out) { m -> codePoint(m.groupValues[1].toIntOrNull(16), m.value) }
        out = Regex("&#(\\d+);").replace(out) { m -> codePoint(m.groupValues[1].toIntOrNull(), m.value) }
        return out
    }

    private fun cleanText(s: String): String =
        decodeEntities(s.replace(Regex("<[^>]+>"), " ")).replace(Regex("\\s+"), " ").trim()
}
