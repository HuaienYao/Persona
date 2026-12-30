"""
代理池（v0.5.3）：节点/订阅的纯逻辑 + 订阅拉取。

数据形状（本地持久化与同步导出共用同一形状，同步根键 "proxyPool"）：
  {"nodes": [{id, name, link, note, source, createdAt, updatedAt}],
   "subscriptions": [{id, name, url, updatedAt}]}
source 为订阅 id，手动添加为 ""。账号选用节点时把 link 快照存进
账号自己的 proxy/proxy_node 字段，订阅刷新导致节点消失也不影响账号。

订阅内容支持 base64 编码与明文多行两种；节点名取链接 #片段
（vmess 取 ps），地区按名称里的国旗/中文名/城市名猜测。
合并（导入/云同步）按 id、updatedAt 新者胜；旧版无 proxyPool 键不报错。
"""
import base64
import json
import re
import time
import urllib.error
import urllib.request
import uuid as uuid_mod
from urllib.parse import unquote, urlparse

import nodeparse

NODE_KEYS = ("id", "name", "link", "note", "source", "createdAt", "updatedAt")
SUB_KEYS = ("id", "name", "url", "updatedAt")

# 订阅里认的链接协议（节点 + 普通代理）
_LINK_SCHEMES = nodeparse.NODE_SCHEMES + (
    "http://", "https://", "socks5://", "socks://")


def now_ms():
    return int(time.time() * 1000)


# ------------------------------------------------------------ 规范化（纯）
def _ms(value):
    try:
        return int(float(value))
    except (TypeError, ValueError):
        return 0


def normalize_node(node):
    node = node if isinstance(node, dict) else {}
    return {
        "id": str(node.get("id") or uuid_mod.uuid4()),
        "name": str(node.get("name") or ""),
        "link": str(node.get("link") or "").strip(),
        "note": str(node.get("note") or ""),
        "source": str(node.get("source") or ""),
        "createdAt": _ms(node.get("createdAt")),
        "updatedAt": _ms(node.get("updatedAt")),
    }


def normalize_subscription(sub):
    sub = sub if isinstance(sub, dict) else {}
    return {
        "id": str(sub.get("id") or uuid_mod.uuid4()),
        "name": str(sub.get("name") or ""),
        "url": str(sub.get("url") or "").strip(),
        "updatedAt": _ms(sub.get("updatedAt")),
    }


def normalize_pool(data):
    """任意输入 -> {nodes, subscriptions}（缺失/旧版无此键 -> 空池）。"""
    if not isinstance(data, dict):
        return {"nodes": [], "subscriptions": []}
    nodes = [normalize_node(n) for n in data.get("nodes") or []
             if isinstance(n, dict) and str(n.get("link") or "").strip()]
    subs = [normalize_subscription(s) for s in data.get("subscriptions") or []
            if isinstance(s, dict) and str(s.get("url") or "").strip()]
    return {"nodes": nodes, "subscriptions": subs}


# ------------------------------------------------------ 节点名/协议/地区（纯）
def protocol_of(link):
    link = (link or "").strip()
    if link.startswith("{"):
        return "singbox-json"
    scheme = link.split("://", 1)[0].lower() if "://" in link else ""
    return {"hy2": "hysteria2", "socks": "socks5"}.get(scheme, scheme or "未知")


def _vmess_name(link):
    try:
        body = link[len("vmess://"):].split("#")[0]
        body = body.replace("-", "+").replace("_", "/")
        body += "=" * ((4 - len(body) % 4) % 4)
        data = json.loads(base64.b64decode(body).decode("utf-8"))
        return str(data.get("ps") or "").strip()
    except Exception:
        return ""


def name_from_link(link):
    """节点显示名：#片段 > vmess ps > host:port > 协议名。"""
    link = (link or "").strip()
    if "#" in link:
        frag = unquote(link.rsplit("#", 1)[1]).strip()
        if frag:
            return frag
    if link.lower().startswith("vmess://"):
        name = _vmess_name(link)
        if name:
            return name
    try:
        u = urlparse(link)
        if u.hostname:
            return f"{u.hostname}:{u.port}" if u.port else u.hostname
    except ValueError:
        pass
    if link.startswith("{"):
        return "sing-box JSON 节点"
    return f"{protocol_of(link)} 节点"


# 地区猜测：国旗 emoji / 中文名 / 英文名 / 城市名 / 独立的国家代码词
_REGION_KEYWORDS = [
    ("US", ["美国", "美西", "美东", "洛杉矶", "纽约", "芝加哥", "西雅图",
            "圣何塞", "达拉斯", "凤凰城", "united states", "los angeles",
            "new york", "chicago", "seattle", "san jose", "dallas"]),
    ("JP", ["日本", "东京", "大阪", "japan", "tokyo", "osaka"]),
    ("HK", ["香港", "hong kong", "hongkong"]),
    ("TW", ["台湾", "台灣", "台北", "taiwan", "taipei"]),
    ("SG", ["新加坡", "狮城", "singapore"]),
    ("KR", ["韩国", "韓國", "首尔", "korea", "seoul"]),
    ("GB", ["英国", "英國", "伦敦", "united kingdom", "london"]),
    ("DE", ["德国", "德國", "法兰克福", "germany", "frankfurt"]),
    ("CA", ["加拿大", "多伦多", "温哥华", "canada", "toronto", "vancouver"]),
    ("AU", ["澳大利亚", "澳洲", "悉尼", "australia", "sydney"]),
    ("CN", ["中国", "中國", "上海", "北京", "深圳", "广州", "china"]),
    ("FR", ["法国", "法國", "巴黎", "france", "paris"]),
    ("NL", ["荷兰", "荷蘭", "阿姆斯特丹", "netherlands", "amsterdam"]),
    ("IN", ["印度", "孟买", "india", "mumbai"]),
    ("BR", ["巴西", "圣保罗", "brazil", "sao paulo"]),
]


def _flag_country(name):
    chars = [c for c in name if 0x1F1E6 <= ord(c) <= 0x1F1FF]
    if len(chars) >= 2:
        return "".join(chr(ord(c) - 0x1F1E6 + ord("A")) for c in chars[:2])
    return ""


def guess_region(name, link=""):
    """按节点名猜国家代码（US/JP/...），猜不到返回 ""。"""
    name = name or ""
    code = _flag_country(name)
    if code:
        return code
    lower = name.lower()
    for code, keywords in _REGION_KEYWORDS:
        if any(k in lower for k in keywords):
            return code
    # 独立出现的两字母代码（如 "US-01"、"[JP] 节点"），避免 aus/plus 误判
    m = re.search(r"(?<![A-Za-z])(US|JP|HK|TW|SG|KR|GB|UK|DE|CA|AU|CN|FR|NL)"
                  r"(?![A-Za-z])", name, re.IGNORECASE)
    if m:
        code = m.group(1).upper()
        return "GB" if code == "UK" else code
    return ""


def region_label(code):
    if not code:
        return ""
    flag = "".join(chr(0x1F1E6 + ord(c) - ord("A")) for c in code)
    return f"{flag}{code}"


# -------------------------------------------------------- 订阅解析（纯）
def _links_from_lines(text):
    links = []
    for line in (text or "").splitlines():
        line = line.strip()
        if line.lower().startswith(_LINK_SCHEMES):
            links.append(line)
    return links


def _try_base64_decode(text):
    compact = re.sub(r"\s+", "", text or "")
    if len(compact) < 16 or not re.fullmatch(r"[A-Za-z0-9+/=_-]+", compact):
        return None
    try:
        padded = compact.replace("-", "+").replace("_", "/")
        padded += "=" * ((4 - len(padded) % 4) % 4)
        return base64.b64decode(padded, validate=False).decode(
            "utf-8", "replace")
    except Exception:
        return None


def parse_subscription_text(text):
    """订阅内容 -> 节点链接列表。明文多行与 base64 编码都支持。

    先按明文逐行找链接；找不到（或整段像 base64）再解码后找。
    解析不到任何链接抛 ValueError（明确报错，不静默当空订阅）。"""
    text = (text or "").strip()
    if not text:
        raise ValueError("订阅内容为空")
    links = _links_from_lines(text)
    if links:
        return links
    decoded = _try_base64_decode(text)
    if decoded:
        links = _links_from_lines(decoded)
        if links:
            return links
    raise ValueError("订阅内容里没有可识别的节点链接"
                     "（支持 base64 编码订阅与明文多行链接）")


def parse_pasted_links(text):
    """批量粘贴多行 -> 链接列表（也兼容整段 base64）。"""
    return parse_subscription_text(text)


# ------------------------------------------------------------ 增删改（纯）
def make_node(link, name="", note="", source="", now=None):
    now = now_ms() if now is None else now
    link = (link or "").strip()
    return {"id": str(uuid_mod.uuid4()),
            "name": (name or "").strip() or name_from_link(link),
            "link": link, "note": (note or "").strip(),
            "source": source or "", "createdAt": now, "updatedAt": now}


def make_subscription(name, url, now=None):
    now = now_ms() if now is None else now
    url = (url or "").strip()
    if not url.lower().startswith(("http://", "https://")):
        raise ValueError("订阅链接必须是 http:// 或 https:// 开头")
    host = urlparse(url).hostname or ""
    return {"id": str(uuid_mod.uuid4()),
            "name": (name or "").strip() or host or "订阅",
            "url": url, "updatedAt": now}


def add_nodes(nodes, new_nodes):
    """按链接去重添加。返回 (merged, added, skipped)。不改入参。"""
    merged = [normalize_node(n) for n in nodes or []]
    seen = {n["link"] for n in merged}
    added = skipped = 0
    for node in new_nodes or []:
        node = normalize_node(node)
        if not node["link"] or node["link"] in seen:
            skipped += 1
            continue
        seen.add(node["link"])
        merged.append(node)
        added += 1
    return merged, added, skipped


def refresh_subscription_nodes(nodes, sub_id, links, now=None):
    """订阅刷新：该订阅的节点以新链接集为准。

    链接仍在的节点保留 id/名称/备注/创建时间（用户改过的名字不丢）；
    消失的节点从池里删除（账号已存快照，不受影响）；新链接新增。
    与手动/其它订阅重复的链接不重复添加。
    返回 (merged, {added, removed, kept})。"""
    now = now_ms() if now is None else now
    existing = [normalize_node(n) for n in nodes or []]
    others = [n for n in existing if n["source"] != sub_id]
    mine = {n["link"]: n for n in existing if n["source"] == sub_id}
    other_links = {n["link"] for n in others}
    merged = list(others)
    stats = {"added": 0, "removed": 0, "kept": 0}
    seen = set()
    for link in links or []:
        link = (link or "").strip()
        if not link or link in seen or link in other_links:
            continue
        seen.add(link)
        if link in mine:
            merged.append(mine[link])
            stats["kept"] += 1
        else:
            merged.append(make_node(link, source=sub_id, now=now))
            stats["added"] += 1
    stats["removed"] = len([link for link in mine if link not in seen])
    return merged, stats


def rename_node(nodes, node_id, name=None, note=None, now=None):
    """重命名/改备注，更新 updatedAt。返回新列表（不改入参）。"""
    now = now_ms() if now is None else now
    out = []
    for n in nodes or []:
        n = normalize_node(n)
        if n["id"] == node_id:
            if name is not None and str(name).strip():
                n["name"] = str(name).strip()
            if note is not None:
                n["note"] = str(note).strip()
            n["updatedAt"] = now
        out.append(n)
    return out


def filter_nodes(nodes, query="", source_filter="", protocol_filter=""):
    """列表筛选：搜索（名称/备注/链接/地区）+ 按订阅(source) + 按协议。

    source_filter: ""=全部，"manual"=手动添加，其余为订阅 id。"""
    query = (query or "").strip().lower()
    out = []
    for n in nodes or []:
        n = normalize_node(n)
        if source_filter == "manual" and n["source"]:
            continue
        if source_filter and source_filter != "manual" \
                and n["source"] != source_filter:
            continue
        if protocol_filter and protocol_of(n["link"]) != protocol_filter:
            continue
        if query:
            haystack = " ".join([
                n["name"], n["note"], n["link"],
                guess_region(n["name"], n["link"]),
                protocol_of(n["link"])]).lower()
            if query not in haystack:
                continue
        out.append(n)
    return out


def node_label(node, subscriptions=()):
    """列表显示行：地区 名称 [协议]（来源）备注。"""
    node = normalize_node(node)
    parts = []
    region = region_label(guess_region(node["name"], node["link"]))
    if region:
        parts.append(region)
    parts.append(node["name"] or name_from_link(node["link"]))
    parts.append(f"[{protocol_of(node['link'])}]")
    if node["source"]:
        sub = next((s for s in subscriptions
                    if normalize_subscription(s)["id"] == node["source"]),
                   None)
        parts.append(f"（{normalize_subscription(sub)['name'] if sub else '订阅'}）")
    if node["note"]:
        parts.append(f"· {node['note']}")
    return " ".join(parts)


def account_proxy_text(node):
    """账号表单选用节点时写入 proxy 字段的快照（就是链接本身，
    保存时走现有 parse_proxy_or_node 落到 proxy/proxy_node）。"""
    return normalize_node(node)["link"]


def pool_choice_labels(nodes):
    """账号表单下拉选项：显示节点名，重名时加协议/短 id 区分。
    返回 [(label, node)]。"""
    nodes = [normalize_node(n) for n in nodes or []]
    names = [n["name"] or name_from_link(n["link"]) for n in nodes]
    out = []
    for node, name in zip(nodes, names):
        label = name
        if names.count(name) > 1:
            label = f"{name} [{protocol_of(node['link'])}·{node['id'][:4]}]"
        out.append((label, node))
    return out


# ------------------------------------------------------------ 合并（纯）
def _merge_by_id(local_items, incoming_items, normalize):
    merged = [normalize(x) for x in local_items or []]
    by_id = {x["id"]: x for x in merged}
    stats = {"added": 0, "updated": 0, "kept": 0}
    for raw in incoming_items or []:
        if not isinstance(raw, dict):
            continue
        incoming = normalize(raw)
        cur = by_id.get(incoming["id"])
        if cur is None:
            merged.append(incoming)
            by_id[incoming["id"]] = incoming
            stats["added"] += 1
        elif incoming["updatedAt"] > cur["updatedAt"]:
            merged[merged.index(cur)] = incoming
            by_id[incoming["id"]] = incoming
            stats["updated"] += 1
        else:
            stats["kept"] += 1
    return merged, stats


def merge_pool(local_pool, incoming_pool):
    """导入/云同步合并：节点与订阅都按 id、updatedAt 新者胜。
    返回 (merged_pool, stats{nodes:{...}, subscriptions:{...}})。"""
    local = normalize_pool(local_pool)
    incoming = normalize_pool(incoming_pool)
    nodes, node_stats = _merge_by_id(local["nodes"], incoming["nodes"],
                                     normalize_node)
    subs, sub_stats = _merge_by_id(local["subscriptions"],
                                   incoming["subscriptions"],
                                   normalize_subscription)
    return ({"nodes": nodes, "subscriptions": subs},
            {"nodes": node_stats, "subscriptions": sub_stats})


# ------------------------------------------------------------ 订阅拉取（网络）
def fetch_subscription(url, timeout=15, opener=None):
    """拉取订阅内容并解析成链接列表。失败明确报错。

    注意：订阅 URL 通常含凭据（token），只发给该 URL 本身，
    不要把订阅链接发给别人。"""
    url = (url or "").strip()
    if not url.lower().startswith(("http://", "https://")):
        raise ValueError("订阅链接必须是 http:// 或 https:// 开头")
    req = urllib.request.Request(
        url, headers={"User-Agent": "Qianmian-Persona/0.5.3",
                      "Accept": "text/plain, */*"})
    open_fn = opener or urllib.request.urlopen
    try:
        with open_fn(req, timeout=timeout) as resp:
            raw = resp.read(4 * 1024 * 1024)
    except urllib.error.HTTPError as e:
        raise ValueError(f"订阅拉取失败：服务器返回 HTTP {e.code}，"
                         "请检查订阅链接是否过期")
    except (urllib.error.URLError, TimeoutError, OSError) as e:
        reason = getattr(e, "reason", e)
        raise ValueError(f"订阅拉取失败：连不上订阅服务器（{reason}），"
                         "请检查链接与网络")
    return parse_subscription_text(raw.decode("utf-8", "replace"))
