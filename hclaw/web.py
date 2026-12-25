"""联网工具 (PC 端, v0.4.0): 给模型互联网权限 — 镜像 Android 端 WebTools.kt.

  - search_web(query): Bing RSS 搜索 (cn.bing.com 优先, www.bing.com 兜底), 返回 标题+链接+摘要.
  - fetch_url(url)   : 抓取网页并抽正文 (去 script/style/标签, 解 HTML 实体), 截断防撑爆上下文.
解析函数 (parse_bing_rss / html_to_text / decode_entities) 是纯函数, 可离线单测.
"""

from __future__ import annotations

import html as _html
import ipaddress
import re
import socket
from urllib import error as urlerror
from urllib import parse as urlparse
from urllib import request as urlrequest

_UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
       "(KHTML, like Gecko) Chrome/126.0 Safari/537.36")

_CGNAT = ipaddress.ip_network("100.64.0.0/10")
_IETF_RESERVED = (
    ipaddress.ip_network("192.0.0.0/24"),
    ipaddress.ip_network("192.0.2.0/24"),
    ipaddress.ip_network("198.18.0.0/15"),
    ipaddress.ip_network("198.51.100.0/24"),
    ipaddress.ip_network("203.0.113.0/24"),
)


class _NoRedirect(urlrequest.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_OPENER = urlrequest.build_opener(_NoRedirect)


def _is_blocked_ip(raw: str) -> bool:
    try:
        addr = ipaddress.ip_address(raw)
    except ValueError:
        return True
    mapped = getattr(addr, "ipv4_mapped", None)
    if mapped is not None:
        addr = mapped
    return bool(
        addr.is_private or addr.is_loopback or addr.is_link_local
        or addr.is_multicast or addr.is_reserved or addr.is_unspecified
        or addr in _CGNAT
        or any(addr in net for net in _IETF_RESERVED)
    )


def validate_public_url(url: str) -> str:
    """SSRF 防护: 只允许公网 http/https; 拒绝本机/内网/保留地址与账号密码."""
    parts = urlparse.urlparse(url)
    if parts.scheme not in ("http", "https"):
        raise ValueError(f"不支持的协议：{parts.scheme}（只允许 http/https）")
    if parts.username or parts.password:
        raise ValueError("禁止 URL 携带账号密码")
    host = (parts.hostname or "").strip().rstrip(".")
    if not host:
        raise ValueError("URL 缺少主机名")
    if host == "localhost" or host.endswith((".localhost", ".local", ".internal", ".home.arpa")):
        raise ValueError(f"出于安全考虑，禁止访问本机或内网地址（{host}）")
    try:
        infos = socket.getaddrinfo(host, parts.port or (443 if parts.scheme == "https" else 80),
                                   type=socket.SOCK_STREAM)
    except socket.gaierror as e:
        raise ValueError(f"无法解析主机名：{host}") from e
    ips = {info[4][0] for info in infos}
    if not ips or any(_is_blocked_ip(ip) for ip in ips):
        raise ValueError(f"出于安全考虑，禁止访问本机、内网或保留地址（{host}）")
    return url


def _get(url: str, max_bytes: int = 300_000, timeout: float = 8.0) -> tuple[int, str]:
    current = url
    for _ in range(4):
        validate_public_url(current)
        req = urlrequest.Request(current, headers={
            "User-Agent": _UA, "Accept": "*/*",
            "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.6",
        })
        try:
            with _OPENER.open(req, timeout=timeout) as resp:
                data = resp.read(max_bytes)
                return int(getattr(resp, "status", 200)), data.decode("utf-8", "replace")
        except urlerror.HTTPError as e:
            if 300 <= e.code < 400:
                loc = e.headers.get("Location") if e.headers else None
                if not loc:
                    return e.code, ""
                current = urlparse.urljoin(current, loc)
                continue
            data = e.read(max_bytes)
            return e.code, data.decode("utf-8", "replace")
    return 0, "重定向次数过多（超过 3 跳）"


def decode_entities(s: str) -> str:
    return _html.unescape(s)


def _clean(s: str) -> str:
    return re.sub(r"\s+", " ", decode_entities(re.sub(r"<[^>]+>", " ", s))).strip()


def parse_bing_rss(xml: str) -> list[tuple[str, str, str]]:
    """解析 Bing RSS: <item><title>..</title><link>..</link><description>..</description></item>."""
    items: list[tuple[str, str, str]] = []
    for block in re.findall(r"<item>(.*?)</item>", xml, re.S | re.I):
        def tag(name: str) -> str:
            m = re.search(rf"<{name}[^>]*>(.*?)</{name}>", block, re.S | re.I)
            return m.group(1).strip() if m else ""

        title = _clean(tag("title"))
        link = tag("link")
        desc = _clean(tag("description"))[:140]
        if title or link:
            items.append((title, link, desc))
        if len(items) >= 8:
            break
    return items


def html_to_text(html_text: str) -> str:
    """HTML -> 可读纯文本: 去 script/style/注释/标签, 解实体, 压缩空白."""
    s = html_text
    s = re.sub(r"(?is)<script[^>]*>.*?</script>", " ", s)
    s = re.sub(r"(?is)<style[^>]*>.*?</style>", " ", s)
    s = re.sub(r"(?is)<noscript[^>]*>.*?</noscript>", " ", s)
    s = re.sub(r"(?is)<!--.*?-->", " ", s)
    s = re.sub(r"(?i)<(br|/p|/div|/li|/h[1-6]|/tr)[^>]*>", "\n", s)
    s = re.sub(r"<[^>]+>", " ", s)
    s = decode_entities(s)
    lines = [re.sub(r"[ \t\u00a0]+", " ", ln).strip() for ln in s.splitlines()]
    text = "\n".join(ln for ln in lines if ln)
    return re.sub(r"\n{3,}", "\n\n", text)


def search_web(query: str) -> tuple[bool, str]:
    q = (query or "").strip()
    if not q:
        return False, "缺少搜索关键词 query"
    enc = urlparse.quote(q)
    urls = [
        f"https://cn.bing.com/search?format=rss&q={enc}",
        f"https://www.bing.com/search?format=rss&q={enc}",
    ]
    last_err = "没有找到结果"
    for u in urls:
        try:
            code, body = _get(u)
            if code // 100 != 2:
                last_err = f"HTTP {code}"
                continue
            items = parse_bing_rss(body)
            if items:
                lines = [
                    f"{i}. {t}\n   {l}" + (f"\n   {d}" if d else "")
                    for i, (t, l, d) in enumerate(items[:5], 1)
                ]
                return True, f"搜索「{q}」的结果：\n" + "\n".join(lines)
            last_err = "没有找到结果"
        except Exception as e:  # noqa: BLE001 - 联网失败要给出可读原因
            last_err = str(e)
    return False, f"联网搜索失败，已跳过联网（{last_err}）——未使用任何搜索结果；请检查本机网络连接或稍后重试"


def fetch_url(raw_url: str) -> tuple[bool, str]:
    u = (raw_url or "").strip()
    if not u:
        return False, "缺少网页地址 url"
    if not u.startswith(("http://", "https://")):
        u = "https://" + u
    try:
        code, body = _get(u, 400_000)
        if code // 100 != 2:
            return False, f"读取网页失败：HTTP {code}"
        m = re.search(r"(?is)<title[^>]*>(.*?)</title>", body)
        title = _clean(m.group(1)) if m else ""
        text = html_to_text(body)[:1200]
        if len(text) < 15 and not title:
            return False, "网页没有可读文本（可能需要登录或由脚本渲染）"
        head = f"标题：{title}\n" if title else ""
        return True, head + "正文摘要：" + (text or "（无正文）")
    except Exception as e:  # noqa: BLE001
        return False, f"读取网页失败：{e}"



# ---- 天气技能 (v0.5.0): Open-Meteo 地理编码 + 实时/3 天预报 (对齐 Android WebTools.weather) ----

_WMO_TEXT = {
    0: "晴", 1: "大部晴朗", 2: "多云", 3: "阴", 45: "雾", 48: "雾",
    51: "毛毛雨", 53: "毛毛雨", 55: "毛毛雨", 56: "冻毛毛雨", 57: "冻毛毛雨",
    61: "小雨", 63: "中雨", 65: "大雨", 66: "冻雨", 67: "冻雨",
    71: "小雪", 73: "中雪", 75: "大雪", 77: "雪粒",
    80: "阵雨", 81: "中阵雨", 82: "强阵雨", 85: "阵雪", 86: "阵雪",
    95: "雷阵雨", 96: "雷阵雨伴冰雹", 99: "雷阵雨伴冰雹",
}


def wmo_text(code: int) -> str:
    return _WMO_TEXT.get(int(code), "未知天气")


def _fmt_num(v) -> str:
    try:
        f = float(v)
    except (TypeError, ValueError):
        return "?"
    return str(int(f)) if f == int(f) else f"{f:.1f}"


def weather(city_raw: str = "") -> tuple[bool, str]:
    """查城市天气. 返回 (是否成功, 中文天气报告)."""
    import json

    asked = (city_raw or "").strip()
    city = asked or "北京"
    note = "（未指定城市，按默认城市查询）\n" if not asked else ""
    try:
        geo_url = ("https://geocoding-api.open-meteo.com/v1/search?name="
                   + urlparse.quote(city) + "&count=1&language=zh&format=json")
        code, body = _get(geo_url, 64_000, timeout=8.0)
        if code // 100 != 2:
            return False, f"查天气失败：地理编码服务 HTTP {code}"
        geo = json.loads(body)
        results = geo.get("results") or []
        if not results:
            return False, (f"没找到城市「{city}」的天气数据（换个更常见的城市名试试，如 北京 / 上海 / 深圳）")
        loc = results[0]
        name = loc.get("name") or city
        admin = loc.get("admin1") or ""
        lat, lon = loc.get("latitude"), loc.get("longitude")
        fc_url = (f"https://api.open-meteo.com/v1/forecast?latitude={lat}&longitude={lon}"
                  "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m"
                  "&daily=weather_code,temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=3")
        code, body = _get(fc_url, 64_000, timeout=8.0)
        if code // 100 != 2:
            return False, f"查天气失败：预报服务 HTTP {code}"
        f = json.loads(body)
        cur = f.get("current")
        if not isinstance(cur, dict):
            return False, "查天气失败：预报数据缺少 current 字段"
        out = [note + f"{name}{('（' + admin + '）') if admin else ''} 实时天气："
               + wmo_text(cur.get("weather_code", -1))
               + f"，气温 {_fmt_num(cur.get('temperature_2m'))}°C"]
        line = out[0]
        feels = cur.get("apparent_temperature")
        if feels is not None:
            line += f"（体感 {_fmt_num(feels)}°C）"
        hum = cur.get("relative_humidity_2m")
        if hum is not None:
            line += f"，湿度 {int(float(hum))}%"
        wind = cur.get("wind_speed_10m")
        if wind is not None:
            line += f"，风速 {_fmt_num(wind)} km/h"
        out[0] = line
        daily = f.get("daily") or {}
        dates = daily.get("time") or []
        codes = daily.get("weather_code") or []
        maxs = daily.get("temperature_2m_max") or []
        mins = daily.get("temperature_2m_min") or []
        labels = ["今天", "明天", "后天"]
        for i in range(min(len(dates), 3)):
            d = str(dates[i])
            short = d[5:] if len(d) >= 10 else d
            label = labels[i] if i < len(labels) else short
            part = f"{label}（{short}）：{wmo_text(codes[i] if i < len(codes) else -1)}"
            if i < len(maxs) and i < len(mins):
                part += f"，{_fmt_num(mins[i])}~{_fmt_num(maxs[i])}°C"
            out.append(part)
        return True, "\n".join(out)
    except Exception as e:  # noqa: BLE001
        return False, f"查天气失败：{e}（请检查本机网络连接）"
