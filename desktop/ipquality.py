"""
测速查 IP（v0.5.3）：查出口 IP 质量。代理/节点留空 = 直连测本机出口
（用户在新建/编辑账号里显式点「测速查 IP」才发请求，质量卡明确
标注「直连（本机出口）」）；填了代理/节点则只走代理/节点，
失败绝不回退直连、不重试：每个数据源只发一次请求，
失败就降级用其余数据源。
- http/https/socks5 代理：socket CONNECT / SOCKS5 握手，目标域名进
  握手（远端 DNS，本机不解析目标域名），https 目标再 ssl wrap。
- 节点链接（vless/vmess/.../sing-box JSON）：经 singboxcore 临时启动
  本地 SOCKS（mixed 入站）转发；core 缺失明确报错提示下载，
  绝不静默下载。
- 数据源：IPPure / ip-api / ipwho.is / ipapi.co，单次请求、失败降级。
- 纯净度评分透明扣分（见 score_quality），无标记数据时评分未知，
  不编造分数。

纯逻辑（解析/合并/评分/地区映射/请求构造）与网络探测分开，
app.py 只做 UI 线程接入。
"""
import base64
import json
import os
import re
import socket
import ssl
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import unquote, urlparse

import nodeparse
import singboxcore

DEFAULT_TIMEOUT = 10.0
CLAUDE_HOST = "muse.ai"

# 延迟探测目标：以前写死 Muse，Outlook/自定义账号也测 muse.ai
# （2026-12-31 真机反馈）。默认按账号平台/主页/名称判定，表单可
# 手动切换预设或填自定义域名。
TARGET_PRESETS = [
    {"key": "Muse", "label": "Muse", "host": "muse.ai"},
    {"key": "gemini", "label": "Gemini", "host": "gemini.google.com"},
    {"key": "chatgpt", "label": "ChatGPT", "host": "chatgpt.com"},
    {"key": "outlook", "label": "Outlook", "host": "outlook.live.com"},
]


def preset_target(key):
    for t in TARGET_PRESETS:
        if t["key"] == key:
            return dict(t)
    return None


def _host_of(url):
    u = (url or "").strip().lower()
    if "://" in u:
        u = u.split("://", 1)[1]
    if "@" in u:
        u = u.rsplit("@", 1)[1]
    for sep in "/?#:":
        u = u.split(sep, 1)[0]
    return u[4:] if u.startswith("www.") else u


def sanitize_host(raw):
    """用户填的自定义目标 -> 裸域名；不合法返回 ""（无点/空格/坏标签/
    非 ASCII，TLS SNI 需要 punycode，不猜）。"""
    h = _host_of(raw)
    if not h or len(h) > 253 or "." not in h:
        return ""
    for label in h.split("."):
        if (not label or len(label) > 63 or label.startswith("-")
                or label.endswith("-")
                or not re.fullmatch(r"[a-z0-9-]+", label)):
            return ""
    return h


def _target_for_host(host):
    if not host:
        return None
    if host == "muse.ai" or host.endswith(".muse.ai"):
        return preset_target("Muse")
    if host == "gemini.google.com":
        return preset_target("gemini")
    if (host == "chatgpt.com" or host.endswith(".chatgpt.com")
            or host == "chat.openai.com"):
        return preset_target("chatgpt")
    if host in ("outlook.live.com", "outlook.com", "live.com",
                "hotmail.com") or host.endswith(
                    (".outlook.com", ".live.com", ".hotmail.com")):
        return preset_target("outlook")
    if host in ("mail.google.com", "gmail.com"):
        return {"key": "custom", "label": "Gmail", "host": "mail.google.com"}
    return None


def default_target(platform_tag="", home_url="", name=""):
    """账号默认测速目标：明显非 AI 的名称/主页优先于残留 Muse 标签
    （与额度隐藏同一规则），其次平台预设，再次主页域名，兜底 Muse
    （代理池无账号上下文时）。"""
    n = re.sub(r"[\s\-_·:：]+", " ", (name or "").strip().lower()).strip()
    if re.fullmatch(r"(outlook|hotmail)( 账号| 邮箱| mail| \d+)?", n):
        return preset_target("outlook")
    if re.fullmatch(r"(gmail|google mail)( 账号| 邮箱| mail| \d+)?", n):
        return {"key": "custom", "label": "Gmail", "host": "mail.google.com"}
    host = _host_of(home_url)
    by_host = _target_for_host(host)
    if by_host:
        return by_host
    tag = (platform_tag or "").strip()
    for t in TARGET_PRESETS:
        if t["label"].lower() == tag.lower():
            return dict(t)
    clean = sanitize_host(host)
    if clean:
        return {"key": "custom", "label": clean, "host": clean}
    return preset_target("Muse")


def resolve_target(choice="", custom_host="", platform_tag="",
                   home_url="", name=""):
    """选择器 -> 目标 dict。auto/空按账号判定；预设 key 选平台；
    custom 用填的域名，不合法抛 ValueError（发请求前拦下）。"""
    c = (choice or "").strip().lower()
    if c in ("", "auto"):
        return default_target(platform_tag, home_url, name)
    if c == "custom":
        host = sanitize_host(custom_host)
        if not host:
            raise ValueError("测速目标域名不合法，请输入如 example.com 的域名")
        return _target_for_host(host) or {
            "key": "custom", "label": host, "host": host}
    preset = preset_target(c)
    if preset is None:
        raise ValueError(f"未知测速目标：{choice}")
    return preset


def target_display(target):
    label = (target or {}).get("label") or "Muse"
    host = (target or {}).get("host") or CLAUDE_HOST
    return host if label == host else f"{label}（{host}）"

# 数据源：ip-api 免费版只有 http（CONNECT 到 80 后明文 GET）；
# 其余 https（CONNECT/SOCKS 到 443 后 ssl wrap）。
SOURCES = [
    {"id": "ippure", "label": "IPPure", "scheme": "https",
     "host": "my.ippure.com", "port": 443, "path": "/v1/info"},
    {"id": "ipapi_com", "label": "ip-api", "scheme": "http",
     "host": "ip-api.com", "port": 80,
     "path": "/json/?fields=status,message,query,country,countryCode,"
             "regionName,city,isp,org,as,timezone,proxy,hosting,mobile"},
    {"id": "ipwho", "label": "ipwho.is", "scheme": "https",
     "host": "ipwho.is", "port": 443, "path": "/"},
    {"id": "ipapi_co", "label": "ipapi.co", "scheme": "https",
     "host": "ipapi.co", "port": 443, "path": "/json/"},
]


class CoreMissingError(ValueError):
    """节点测速需要 sing-box core 但本机没有（提示用户手动下载）。"""


# ------------------------------------------------------------ 链接解析（纯）
_PROXY_SCHEMES = ("http", "https", "socks5", "socks")


def parse_proxy_link(text):
    """把表单里填的代理/节点文本解析成探测目标。

    返回 {"kind": "direct"}（空文本 = 直连，测本机出口）、
    {"kind": "proxy", scheme/host/port/username/password}
    或 {"kind": "node", "link": ...}（含 sing-box JSON）。"""
    text = (text or "").strip()
    if not text:
        return {"kind": "direct"}
    if text.startswith("{") or nodeparse.is_node_link(text):
        # 先验证能解析，错了当场报错
        if text.startswith("{"):
            nodeparse.parse_singbox_json(text)
        else:
            nodeparse.parse_link(text)
        return {"kind": "node", "link": text}
    if "://" in text:
        u = urlparse(text)
        scheme = (u.scheme or "").lower()
        if scheme not in _PROXY_SCHEMES:
            raise ValueError(
                f"不支持的代理协议: {scheme}（支持 http/https/socks5 或节点链接）")
        if not u.hostname or not u.port:
            raise ValueError("代理格式不对，应为 scheme://[user:pass@]host:port")
        return {"kind": "proxy", "scheme": "socks5" if scheme == "socks" else scheme,
                "host": u.hostname, "port": int(u.port),
                "username": unquote(u.username or ""),
                "password": unquote(u.password or "")}
    parts = text.split(":")
    if len(parts) == 2:
        host, port = parts
        username = password = ""
    elif len(parts) == 4:
        host, port, username, password = parts
    else:
        raise ValueError("代理格式不对，支持 host:port / host:port:user:pass / "
                         "完整 URL / 节点链接")
    if not host or not port.isdigit():
        raise ValueError("代理 host/port 不对")
    return {"kind": "proxy", "scheme": "http", "host": host,
            "port": int(port), "username": username, "password": password}


# ---------------------------------------------------------- HTTP 构造/解析（纯）
def build_http_request(host, path):
    """构造单次 GET 请求字节（Connection: close，不要求 gzip）。"""
    return (f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}\r\n"
            "User-Agent: Qianmian-Persona/0.5.3\r\n"
            "Accept: application/json\r\n"
            "Accept-Encoding: identity\r\n"
            "Connection: close\r\n\r\n").encode("ascii")


def _dechunk(body):
    out = b""
    while body:
        line, _, rest = body.partition(b"\r\n")
        try:
            size = int(line.strip().split(b";")[0], 16)
        except ValueError:
            break
        if size == 0:
            break
        out += rest[:size]
        body = rest[size + 2:]
    return out


def parse_http_response(raw):
    """原始响应字节 -> (status, json_or_None)。解析不了抛 ValueError。"""
    head, sep, body = raw.partition(b"\r\n\r\n")
    if not sep:
        raise ValueError("响应不是合法 HTTP")
    lines = head.decode("iso-8859-1", "replace").split("\r\n")
    m = re.match(r"HTTP/\d\.\d\s+(\d{3})", lines[0])
    if not m:
        raise ValueError(f"响应状态行不对: {lines[0][:80]}")
    status = int(m.group(1))
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    if "chunked" in headers.get("transfer-encoding", "").lower():
        body = _dechunk(body)
    if status != 200:
        raise ValueError(f"HTTP {status}")
    try:
        return status, json.loads(body.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise ValueError("响应不是 JSON")


# ------------------------------------------------------- 数据源解析（纯）
def _bool_or_none(v):
    return v if isinstance(v, bool) else None


def _num_or_none(v):
    if v is None or isinstance(v, bool):
        return None
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def _first_str(data, *keys):
    for k in keys:
        v = data.get(k)
        if v is not None and str(v).strip():
            return str(v).strip()
    return ""


def _blank(source_id):
    return {"source": source_id, "ip": "", "country": "", "country_code": "",
            "region": "", "city": "", "isp": "", "asn": "", "timezone": "",
            "fraud_score": None, "is_residential": None, "is_broadcast": None,
            "flags": {"proxy": None, "vpn": None, "tor": None,
                      "hosting": None, "mobile": None}}


def parse_ippure(data):
    """IPPure my.ippure.com/v1/info：fraudScore 越低越纯净，
    isBroadcast=false 为原生 IP。字段名多做兼容。"""
    if not isinstance(data, dict) or not data.get("ip"):
        raise ValueError("IPPure 响应缺少 ip")
    r = _blank("ippure")
    r["ip"] = str(data["ip"])
    r["country"] = _first_str(data, "country", "countryName")
    r["country_code"] = _first_str(data, "countryCode", "country_code").upper()
    r["region"] = _first_str(data, "region", "regionName", "state")
    r["city"] = _first_str(data, "city")
    r["isp"] = _first_str(data, "isp", "asOrganization", "org", "organization")
    asn = data.get("asn")
    r["asn"] = f"AS{asn}" if asn not in (None, "") else _first_str(data, "as")
    r["timezone"] = _first_str(data, "timezone", "timeZone", "tz")
    r["fraud_score"] = _num_or_none(data.get("fraudScore"))
    r["is_residential"] = _bool_or_none(data.get("isResidential"))
    r["is_broadcast"] = _bool_or_none(data.get("isBroadcast"))
    r["flags"]["proxy"] = _bool_or_none(data.get("isProxy"))
    r["flags"]["vpn"] = _bool_or_none(data.get("isVPN", data.get("isVpn")))
    r["flags"]["tor"] = _bool_or_none(data.get("isTor"))
    r["flags"]["hosting"] = _bool_or_none(
        data.get("isHosting", data.get("isDatacenter")))
    return r


def parse_ipapi_com(data):
    """ip-api.com/json：proxy/hosting/mobile 标记。"""
    if not isinstance(data, dict) or data.get("status") != "success":
        raise ValueError(f"ip-api 返回失败: {(data or {}).get('message', '未知')}")
    r = _blank("ipapi_com")
    r["ip"] = str(data.get("query") or "")
    r["country"] = _first_str(data, "country")
    r["country_code"] = _first_str(data, "countryCode").upper()
    r["region"] = _first_str(data, "regionName")
    r["city"] = _first_str(data, "city")
    r["isp"] = _first_str(data, "isp", "org")
    r["asn"] = _first_str(data, "as")
    r["timezone"] = _first_str(data, "timezone")
    for key in ("proxy", "hosting", "mobile"):
        r["flags"][key] = _bool_or_none(data.get(key))
    return r


def parse_ipwho(data):
    """ipwho.is：security.{proxy,vpn,tor,hosting}。"""
    if not isinstance(data, dict) or data.get("success") is False \
            or not data.get("ip"):
        raise ValueError(f"ipwho.is 返回失败: {(data or {}).get('message', '未知')}")
    r = _blank("ipwho")
    r["ip"] = str(data["ip"])
    r["country"] = _first_str(data, "country")
    r["country_code"] = _first_str(data, "country_code").upper()
    r["region"] = _first_str(data, "region")
    r["city"] = _first_str(data, "city")
    conn = data.get("connection") or {}
    r["isp"] = _first_str(conn, "isp", "org")
    asn = conn.get("asn")
    r["asn"] = f"AS{asn}" if asn not in (None, "") else ""
    tz = data.get("timezone") or {}
    r["timezone"] = _first_str(tz, "id") if isinstance(tz, dict) else str(tz)
    sec = data.get("security") or {}
    for key in ("proxy", "vpn", "tor", "hosting"):
        r["flags"][key] = _bool_or_none(sec.get(key))
    return r


def parse_ipapi_co(data):
    """ipapi.co/json：地理/ISP/时区（无代理标记）。"""
    if not isinstance(data, dict) or data.get("error") or not data.get("ip"):
        raise ValueError(f"ipapi.co 返回失败: {(data or {}).get('reason', '未知')}")
    r = _blank("ipapi_co")
    r["ip"] = str(data["ip"])
    r["country"] = _first_str(data, "country_name", "country")
    r["country_code"] = _first_str(data, "country_code").upper()
    r["region"] = _first_str(data, "region")
    r["city"] = _first_str(data, "city")
    r["isp"] = _first_str(data, "org")
    r["asn"] = _first_str(data, "asn")
    r["timezone"] = _first_str(data, "timezone")
    return r


PARSERS = {"ippure": parse_ippure, "ipapi_com": parse_ipapi_com,
           "ipwho": parse_ipwho, "ipapi_co": parse_ipapi_co}


# ------------------------------------------------------------ 合并/评分（纯）
def merge_results(results):
    """合并各数据源解析结果（results 只含成功的）。

    文本字段取第一个非空（数据源顺序即优先级）；标记任一源为 True
    即 True，全部有数据且为 False 才 False，都没数据为 None；
    记录各源 IP 以便检测不一致。"""
    merged = _blank("merged")
    merged["ips"] = [r["ip"] for r in results if r.get("ip")]
    merged["ip_mismatch"] = len(set(merged["ips"])) > 1
    for field in ("ip", "country", "country_code", "region", "city",
                  "isp", "asn", "timezone"):
        for r in results:
            if r.get(field):
                merged[field] = r[field]
                break
    for field in ("fraud_score", "is_residential", "is_broadcast"):
        for r in results:
            if r.get(field) is not None:
                merged[field] = r[field]
                break
    for key in merged["flags"]:
        vals = [r["flags"].get(key) for r in results
                if r["flags"].get(key) is not None]
        merged["flags"][key] = (True if any(vals) else False) if vals else None
    return merged


# 透明扣分表：(标记, 扣分, 说明)
DEDUCTIONS = [
    ("tor", 60, "Tor 出口"),
    ("hosting", 40, "机房/数据中心 IP"),
    ("proxy", 35, "已知代理"),
    ("vpn", 30, "VPN"),
    ("broadcast", 10, "广播 IP（非原生）"),
    ("ip_mismatch", 10, "多源出口 IP 不一致"),
]


def score_quality(merged):
    """纯净度评分 0-100。返回 {score|None, deductions:[(说明,扣分)],
    cap|None, has_marker_data}。

    基础 100 按表扣分；有 IPPure 系数时封顶 100-fraudScore+10
    （系数越低越纯净）；完全没有标记数据时 score=None（未知，不编造）。"""
    flags = merged.get("flags") or {}
    fraud = merged.get("fraud_score")
    has_marker = (fraud is not None
                  or merged.get("is_residential") is not None
                  or merged.get("is_broadcast") is not None
                  or any(v is not None for v in flags.values()))
    if not has_marker:
        return {"score": None, "deductions": [], "cap": None,
                "has_marker_data": False}
    hits = {"tor": flags.get("tor") is True,
            "hosting": flags.get("hosting") is True,
            "proxy": flags.get("proxy") is True,
            "vpn": flags.get("vpn") is True,
            "broadcast": merged.get("is_broadcast") is True,
            "ip_mismatch": bool(merged.get("ip_mismatch"))}
    deductions = [(label, points) for key, points, label in DEDUCTIONS
                  if hits[key]]
    score = 100 - sum(p for _l, p in deductions)
    cap = None
    if fraud is not None:
        cap = max(0.0, min(100.0, 100.0 - fraud + 10.0))
        if score > cap:
            score = cap
    score = max(0.0, min(100.0, score))
    return {"score": round(score), "deductions": deductions,
            "cap": round(cap) if cap is not None else None,
            "has_marker_data": True}


def classify_type(merged):
    """住宅ISP / 移动 / 机房 / 代理VPN / 未知。"""
    flags = merged.get("flags") or {}
    if flags.get("tor") or flags.get("proxy") or flags.get("vpn"):
        return "代理/VPN"
    if flags.get("hosting"):
        return "机房"
    if flags.get("mobile"):
        return "移动"
    if merged.get("is_residential") is True:
        return "住宅ISP"
    return "未知"


def native_label(merged):
    if merged.get("is_broadcast") is False:
        return "原生"
    if merged.get("is_broadcast") is True:
        return "广播"
    return "未知"


def flag_emoji(country_code):
    code = (country_code or "").strip().upper()
    if len(code) != 2 or not code.isalpha():
        return "🌐"
    return "".join(chr(0x1F1E6 + ord(c) - ord("A")) for c in code)


# -------------------------------------------------------- 地区映射（纯）
_TIMEZONE_TO_REGION = {
    "America/New_York": "us-east", "America/Detroit": "us-east",
    "America/Toronto": "ca", "America/Chicago": "us-central",
    "America/Denver": "us-central", "America/Phoenix": "us-west",
    "America/Los_Angeles": "us-west", "America/Vancouver": "ca",
    "Europe/London": "uk", "Europe/Berlin": "de",
    "Asia/Tokyo": "jp", "Asia/Hong_Kong": "hk", "Asia/Taipei": "tw",
    "Asia/Singapore": "sg", "Asia/Shanghai": "cn", "Asia/Seoul": "kr",
    "Australia/Sydney": "au", "Australia/Melbourne": "au",
    "Australia/Perth": "au",
}
_COUNTRY_TO_REGION = {
    "US": "us-east", "GB": "uk", "DE": "de", "JP": "jp", "HK": "hk",
    "TW": "tw", "SG": "sg", "CN": "cn", "AU": "au", "CA": "ca", "KR": "kr",
}


def suggest_region(country_code, timezone):
    """出口国家/时区 -> 本应用地区预设 id（时区优先，如美西/美东）；无对应预设 None。"""
    if timezone and timezone in _TIMEZONE_TO_REGION:
        return _TIMEZONE_TO_REGION[timezone]
    return _COUNTRY_TO_REGION.get((country_code or "").upper())


def check_consistency(merged, current_tz, current_lang, regions):
    """时区/语言与出口地区是否一致。

    regions: app.REGIONS 形状 [{id,label,language,timezone}]。
    返回 {warning|None, suggested_region|None}：有对应地区预设且
    表单时区/语言与预设不一致时提醒并可一键套用；无预设但数据源
    时区与表单时区不同也提醒（无一键套用）。"""
    region_id = suggest_region(merged.get("country_code"),
                               merged.get("timezone"))
    preset = next((r for r in regions if r["id"] == region_id), None)
    place = "·".join(x for x in (merged.get("country"),
                                 merged.get("city")) if x) or "出口地区"
    if preset:
        tz_ok = (current_tz or "") == preset["timezone"]
        lang_ok = (current_lang or "").lower() == preset["language"].lower()
        if tz_ok and lang_ok:
            return {"warning": None, "suggested_region": region_id}
        return {
            "warning": (f"⚠ 表单时区/语言（{current_tz or '未填'} / "
                        f"{current_lang or '未填'}）与出口地区 {place} 不一致，"
                        f"建议套用「{preset['label']}」预设"
                        f"（{preset['timezone']} / {preset['language']}）。"),
            "suggested_region": region_id}
    src_tz = merged.get("timezone") or ""
    if src_tz and current_tz and src_tz != current_tz:
        return {"warning": (f"⚠ 出口地区 {place} 的时区是 {src_tz}，"
                            f"与表单时区 {current_tz} 不一致，且暂无对应地区预设，"
                            "请手动核对时区/语言。"),
                "suggested_region": None}
    return {"warning": None, "suggested_region": None}


# ------------------------------------------------------------ 报告（纯）
def _fmt_ms(ms):
    return "超时/失败" if ms is None else f"{ms:.0f}ms"


def format_report(result):
    """探测结果 -> 多行文本（UI 结果区直接显示）。"""
    m = result["merged"]
    q = result["quality"]
    flags = m["flags"]
    place = "·".join(x for x in (m["country"], m["city"]) if x) or "未知地区"
    if result.get("mode") == "direct" or result.get("direct"):
        lines = [
            "模式: 直连（本机出口）",
            f"链路: 本机 → 目标（直连出口 {flag_emoji(m['country_code'])} "
            f"{place} {m['ip'] or '未知IP'}）→ "
            f"{target_display(result.get('target'))} 延迟 "
            f"{_fmt_ms(result.get('target_ms'))}",
            f"最终出口: {m['ip'] or '未知'}（{place}，直连（本机出口））",
        ]
        if result.get("system_proxy"):
            lines.append("注: 本机设有系统代理，直连请求经系统代理发出"
                         "（与直连启动浏览器的实际出口一致）")
    else:
        lines = [
            f"链路: 本机 → 落地节点 {flag_emoji(m['country_code'])} {place} "
            f"{m['ip'] or '未知IP'} → {target_display(result.get('target'))} "
            f"延迟 {_fmt_ms(result.get('target_ms'))}",
            f"最终出口: {m['ip'] or '未知'}（{place}）",
        ]
    if q["score"] is None:
        lines.append("纯净度评分: 未知（数据源未返回代理/VPN/机房等标记，不编造分数）")
        lines.append("风险评估: 未知")
    else:
        lines.append(f"纯净度评分: {q['score']}/100（风险评估 {100 - q['score']}）")
    lines.append(f"类型: {classify_type(m)} · {native_label(m)} IP")
    fraud = m.get("fraud_score")
    lines.append("IPPure 系数: " + (f"{fraud:g}（越低越纯净）"
                                   if fraud is not None else "暂不可用"))
    tag_names = {"proxy": "代理", "vpn": "VPN", "tor": "Tor",
                 "hosting": "机房", "mobile": "移动"}
    tags = [f"{tag_names[k]}:{'是' if v else '否'}"
            for k, v in flags.items() if v is not None]
    lines.append("标记: " + (" / ".join(tags) if tags else "无数据"))
    isp_asn = " ".join(x for x in (m["isp"], m["asn"]) if x)
    lines.append(f"ISP/ASN: {isp_asn or '未知'}")
    lines.append(f"数据源: 成功 {result['sources_ok']}/{result['sources_total']}"
                 + (f"（失败: {', '.join(result['source_errors'])}）"
                    if result["source_errors"] else ""))
    if q["deductions"]:
        basis = "；".join(f"{label} -{points}" for label, points in q["deductions"])
        lines.append(f"扣分依据: 基础100 - {basis}")
    elif q["score"] is not None:
        lines.append("扣分依据: 无扣分项")
    if q["cap"] is not None and q["score"] is not None:
        lines.append(f"评分封顶: IPPure 系数封顶 {q['cap']}（100-系数+10）")
    if m.get("ip_mismatch"):
        why = ("本机直连出口不稳定或有多出口" if result.get("mode") == "direct"
               else "可能是代理池轮换出口")
        lines.append(f"注意: 各数据源出口 IP 不一致（{', '.join(sorted(set(m['ips'])))}），"
                     f"{why}")
    return "\n".join(lines)


# ------------------------------------------------------------ 网络探测
def _recv_until(sock, marker, limit=65536):
    data = b""
    while marker not in data and len(data) < limit:
        chunk = sock.recv(4096)
        if not chunk:
            break
        data += chunk
    return data


def connect_via_proxy(proxy, target_host, target_port, timeout=DEFAULT_TIMEOUT):
    """经代理建到 target 的裸 TCP（域名进握手、远端 DNS）。

    proxy: parse_proxy_link 的 proxy dict。返回已连接 socket，
    调用方负责 ssl wrap / 关闭。失败抛 OSError/ValueError。"""
    sock = socket.create_connection((proxy["host"], proxy["port"]),
                                    timeout=timeout)
    sock.settimeout(timeout)
    try:
        if proxy["scheme"] == "https":
            ctx = ssl.create_default_context()
            sock = ctx.wrap_socket(sock, server_hostname=proxy["host"])
        if proxy["scheme"] in ("http", "https"):
            req = (f"CONNECT {target_host}:{target_port} HTTP/1.1\r\n"
                   f"Host: {target_host}:{target_port}\r\n")
            if proxy.get("username"):
                token = base64.b64encode(
                    f"{proxy['username']}:{proxy.get('password', '')}"
                    .encode()).decode()
                req += f"Proxy-Authorization: Basic {token}\r\n"
            req += "Proxy-Connection: close\r\n\r\n"
            sock.sendall(req.encode("ascii"))
            resp = _recv_until(sock, b"\r\n\r\n")
            status_line = resp.split(b"\r\n", 1)[0].decode("iso-8859-1", "replace")
            m = re.match(r"HTTP/\d\.\d\s+(\d{3})", status_line)
            if not m or int(m.group(1)) != 200:
                raise ValueError(f"代理 CONNECT 失败: {status_line[:80] or '无响应'}")
        elif proxy["scheme"] == "socks5":
            user, password = proxy.get("username", ""), proxy.get("password", "")
            methods = b"\x00\x02" if user else b"\x00"
            sock.sendall(b"\x05" + bytes([len(methods)]) + methods)
            greet = sock.recv(2)
            if len(greet) < 2 or greet[0] != 5 or greet[1] == 0xFF:
                raise ValueError("SOCKS5 代理握手失败（无可用认证方式）")
            if greet[1] == 2:
                u, p = user.encode(), password.encode()
                sock.sendall(b"\x01" + bytes([len(u)]) + u
                             + bytes([len(p)]) + p)
                auth = sock.recv(2)
                if len(auth) < 2 or auth[1] != 0:
                    raise ValueError("SOCKS5 代理认证失败（用户名/密码不对）")
            host_b = target_host.encode("idna")
            sock.sendall(b"\x05\x01\x00\x03" + bytes([len(host_b)]) + host_b
                         + int(target_port).to_bytes(2, "big"))
            head = sock.recv(4)
            if len(head) < 4 or head[0] != 5 or head[1] != 0:
                code = head[1] if len(head) > 1 else "?"
                raise ValueError(f"SOCKS5 连接目标失败（代码 {code}）")
            atyp = head[3]
            if atyp == 1:
                sock.recv(4)
            elif atyp == 3:
                sock.recv(sock.recv(1)[0])
            elif atyp == 4:
                sock.recv(16)
            sock.recv(2)
        else:  # pragma: no cover - parse_proxy_link 已限制
            raise ValueError(f"不支持的代理协议: {proxy['scheme']}")
    except Exception:
        try:
            sock.close()
        except OSError:
            pass
        raise
    return sock


def _no_proxy_match(host, environ):
    raw = environ.get("NO_PROXY") or environ.get("no_proxy") or ""
    host = (host or "").lower()
    for item in raw.split(","):
        item = item.strip().lower()
        if not item:
            continue
        if item == "*":
            return True
        item = item.split(":")[0].lstrip(".")
        if host == item or host.endswith("." + item):
            return True
    return False


def system_proxy_for(host, scheme="https", environ=None):
    """直连时尊重系统代理环境变量（HTTP(S)_PROXY/ALL_PROXY/NO_PROXY），
    与直连启动的浏览器走系统代理一致；无配置/命中 NO_PROXY 返回 None。
    返回 parse_proxy_link 的 proxy dict（不记录、不回显凭据）。"""
    environ = os.environ if environ is None else environ
    if _no_proxy_match(host, environ):
        return None
    keys = (["HTTPS_PROXY", "https_proxy"] if scheme == "https"
            else ["HTTP_PROXY", "http_proxy"]) + ["ALL_PROXY", "all_proxy"]
    for key in keys:
        value = (environ.get(key) or "").strip()
        if value:
            try:
                target = parse_proxy_link(value)
            except ValueError:
                return None
            return target if target["kind"] == "proxy" else None
    return None


def system_proxy_configured(environ=None):
    return any(system_proxy_for(s["host"], s["scheme"], environ)
               for s in SOURCES)


def connect_direct(target_host, target_port, timeout=DEFAULT_TIMEOUT,
                   scheme="https"):
    """本机直连到 target（代理留空时测本机出口）。

    本机设有系统代理环境变量时经系统代理发出——与直连启动浏览器
    走系统代理的实际出口一致；否则裸 TCP 直连。"""
    sys_proxy = system_proxy_for(target_host, scheme)
    if sys_proxy:
        return connect_via_proxy(sys_proxy, target_host, target_port,
                                 timeout)
    sock = socket.create_connection((target_host, target_port),
                                    timeout=timeout)
    sock.settimeout(timeout)
    return sock


def _connect(proxy, target_host, target_port, timeout, scheme="https"):
    """proxy 为 {"kind": "direct"} / None 时直连，否则经代理。
    填了代理/节点时不看系统代理环境变量。"""
    if not proxy or proxy.get("kind") == "direct":
        return connect_direct(target_host, target_port, timeout, scheme)
    return connect_via_proxy(proxy, target_host, target_port, timeout)


def fetch_source(proxy, source, timeout=DEFAULT_TIMEOUT):
    """向单个数据源发一次请求（直连或经代理）。返回 (parsed, latency_ms)。"""
    start = time.monotonic()
    sock = _connect(proxy, source["host"], source["port"], timeout,
                    source["scheme"])
    try:
        if source["scheme"] == "https":
            ctx = ssl.create_default_context()
            sock = ctx.wrap_socket(sock, server_hostname=source["host"])
        sock.settimeout(timeout)
        sock.sendall(build_http_request(source["host"], source["path"]))
        raw = b""
        while len(raw) < 262144:
            chunk = sock.recv(16384)
            if not chunk:
                break
            raw += chunk
    finally:
        try:
            sock.close()
        except OSError:
            pass
    _status, data = parse_http_response(raw)
    return PARSERS[source["id"]](data), (time.monotonic() - start) * 1000


def measure_target_latency(proxy, host, timeout=DEFAULT_TIMEOUT):
    """到目标 host:443 的 TCP+TLS 握手延迟 ms（直连或经代理）；
    失败返回 None。"""
    start = time.monotonic()
    try:
        sock = _connect(proxy, host, 443, timeout)
        try:
            ctx = ssl.create_default_context()
            sock = ctx.wrap_socket(sock, server_hostname=host)
        finally:
            sock.close()
    except (OSError, ValueError, ssl.SSLError):
        return None
    return (time.monotonic() - start) * 1000


def measure_claude_latency(proxy, timeout=DEFAULT_TIMEOUT):
    return measure_target_latency(proxy, CLAUDE_HOST, timeout)


def _probe_via_proxy(proxy, timeout, fetch_fn, claude_fn, mode="proxy",
                     target=None):
    """mode: direct（本机直连）/ proxy / node。填了代理/节点时
    mode 非 direct，失败绝不回退直连。"""
    results, errors, latencies = [], {}, {}

    def run_source(source):
        try:
            parsed, ms = fetch_fn(proxy, source, timeout)
            return source, parsed, ms, None
        except Exception as e:  # 单源失败降级，不重试；代理失败不回退直连
            return source, None, None, e

    with ThreadPoolExecutor(max_workers=len(SOURCES) + 1) as pool:
        futures = [pool.submit(run_source, s) for s in SOURCES]
        claude_future = pool.submit(claude_fn, proxy, timeout)
        for fut in futures:  # 按 SOURCES 顺序收集，保证合并优先级稳定
            source, parsed, ms, err = fut.result()
            if parsed is not None:
                results.append(parsed)
                latencies[source["id"]] = ms
            else:
                errors[source["label"]] = _error_text(err)
        claude_ms = claude_future.result()
    if not results:
        detail = "；".join(f"{k}: {v}" for k, v in errors.items())
        if mode == "direct":
            raise ValueError(
                f"直连测速失败，全部数据源都连不上"
                f"（本机直连出口连不上数据源，请检查本机网络）。{detail}")
        raise ValueError(
            f"测速失败，全部数据源都连不上"
            f"（经代理/节点检测，未直连，不漏本机 IP）。{detail}")
    merged = merge_results(results)
    return {"mode": mode, "direct": mode == "direct",
            "system_proxy": bool(mode == "direct"
                                 and system_proxy_configured()),
            "merged": merged, "quality": score_quality(merged),
            "target": target or preset_target("Muse"),
            "target_ms": claude_ms, "claude_ms": claude_ms,
            "latencies": latencies,
            "sources_ok": len(results), "sources_total": len(SOURCES),
            "source_errors": [f"{k}（{v}）" for k, v in errors.items()]}


def _error_text(err):
    if isinstance(err, (TimeoutError, socket.timeout)):
        return "超时"
    text = str(err).strip()
    return text[:120] if text else err.__class__.__name__


def probe(text, timeout=DEFAULT_TIMEOUT, core_finder=None,
          fetch_fn=None, claude_fn=None, target=None):
    """测速查 IP 主入口：text 为表单代理/节点文本。

    空文本 = 直连，测本机出口（结果 mode="direct"，报告标注
    「直连（本机出口）」）；填了代理/节点只走代理/节点，失败
    绝不回退直连。节点需 sing-box core，缺失抛 CoreMissingError
    提示下载（不静默下载）；全部数据源失败抛 ValueError，
    文案区分直连/代理。fetch_fn/claude_fn 可注入便于测试。"""
    parsed = parse_proxy_link(text)
    fetch_fn = fetch_fn or fetch_source
    probe_target = target or preset_target("Muse")
    if claude_fn is None:
        host = probe_target["host"]
        claude_fn = lambda proxy, timeout: measure_target_latency(
            proxy, host, timeout)
    if parsed["kind"] == "direct":
        return _probe_via_proxy(parsed, timeout, fetch_fn, claude_fn,
                                mode="direct", target=probe_target)
    if parsed["kind"] == "proxy":
        return _probe_via_proxy(parsed, timeout, fetch_fn, claude_fn,
                                mode="proxy", target=probe_target)
    # 节点：临时 sing-box 本地 SOCKS
    core = (core_finder or singboxcore.find_core)()
    if not core:
        raise CoreMissingError(
            "节点测速需要 sing-box 核心，本机还没装。请先点主界面的"
            "「下载 sing-box 核心」按钮下载（不会自动静默下载），再重新测速。")
    link = parsed["link"]
    outbound = (nodeparse.parse_singbox_json(link) if link.startswith("{")
                else nodeparse.parse_link(link))
    port = singboxcore.pick_free_port()
    config = nodeparse.build_config(outbound, port)
    with tempfile.TemporaryDirectory(prefix="persona-ipcheck-") as tmp:
        proc = singboxcore.SingBoxProcess(core, config, Path(tmp))
        proc.start(timeout=max(10, timeout))
        try:
            local = {"kind": "proxy", "scheme": "socks5", "host": "127.0.0.1",
                     "port": port, "username": "", "password": ""}
            return _probe_via_proxy(local, timeout, fetch_fn, claude_fn,
                                    mode="node", target=probe_target)
        finally:
            proc.stop()


def check_connectivity(text, timeout=6, core_finder=None, latency_fn=None):
    """轻量连通性探测（代理池自动检测）：经代理/节点自身转发测
    www.gstatic.com:443 TLS 握手，返回延迟 ms，失败返回 None。
    填了代理/节点绝不回退直连；空文本（直连）返回 None 不测本机。
    节点缺 sing-box 核心抛 CoreMissingError（调用方记为未检测，
    不误报连不上）。latency_fn 可注入便于测试。"""
    parsed = parse_proxy_link(text)
    if parsed["kind"] == "direct":
        return None
    latency_fn = latency_fn or measure_target_latency
    if parsed["kind"] == "proxy":
        return latency_fn(parsed, "www.gstatic.com", timeout)
    core = (core_finder or singboxcore.find_core)()
    if not core:
        raise CoreMissingError(
            "节点检测需要 sing-box 核心，本机还没装。")
    link = parsed["link"]
    outbound = (nodeparse.parse_singbox_json(link) if link.startswith("{")
                else nodeparse.parse_link(link))
    port = singboxcore.pick_free_port()
    config = nodeparse.build_config(outbound, port)
    with tempfile.TemporaryDirectory(prefix="persona-poolhealth-") as tmp:
        proc = singboxcore.SingBoxProcess(core, config, Path(tmp))
        proc.start(timeout=max(10, timeout))
        try:
            local = {"kind": "proxy", "scheme": "socks5",
                     "host": "127.0.0.1", "port": port,
                     "username": "", "password": ""}
            return latency_fn(local, "www.gstatic.com", timeout)
        finally:
            proc.stop()
