"""
Share-link parsing -> sing-box outbound JSON.
Python port of the Android NodeParser (same behaviour, same output shape),
so a node configured on the phone works identically on Windows/Mac.
"""
import base64
import json
from urllib.parse import parse_qsl, unquote, urlparse

NODE_SCHEMES = ("vless://", "vmess://", "trojan://", "ss://",
                "hysteria2://", "hy2://", "tuic://", "anytls://")


def is_node_link(s):
    return bool(s) and s.strip().lower().startswith(NODE_SCHEMES)


def _b64_loose(s):
    t = s.strip().replace("-", "+").replace("_", "/")
    t += "=" * ((4 - len(t) % 4) % 4)
    return base64.b64decode(t)


def _first(*vals):
    for v in vals:
        if v:
            return v
    return ""


def _truthy(v):
    return v is not None and str(v) in ("1", "true", "True")


def _base(type_, host, port):
    return {"type": type_, "tag": "proxy", "server": host, "server_port": int(port)}


def _tls_and_transport(o, q, host):
    security = _first(q.get("security"), "")
    if security.lower() in ("tls", "reality"):
        tls = {"enabled": True,
               "server_name": _first(q.get("sni"), q.get("peer"), q.get("host"), host),
               "utls": {"enabled": True, "fingerprint": _first(q.get("fp"), "chrome")}}
        if _truthy(q.get("allowInsecure")) or _truthy(q.get("insecure")):
            tls["insecure"] = True
        if q.get("alpn"):
            tls["alpn"] = q["alpn"].split(",")
        if security.lower() == "reality":
            tls["reality"] = {"enabled": True,
                              "public_key": _first(q.get("pbk"), ""),
                              "short_id": _first(q.get("sid"), "")}
        o["tls"] = tls
    type_ = _first(q.get("type"), q.get("net"), "tcp").lower()
    if type_ == "ws":
        t = {"type": "ws", "path": _first(q.get("path"), "/")}
        if q.get("host"):
            t["headers"] = {"Host": q["host"]}
        o["transport"] = t
    elif type_ == "grpc":
        o["transport"] = {"type": "grpc",
                          "service_name": _first(q.get("serviceName"), q.get("path"), "")}
    elif type_ in ("http", "h2"):
        t = {"type": "http", "path": _first(q.get("path"), "/")}
        if q.get("host"):
            t["host"] = q["host"].split(",")
        o["transport"] = t
    elif type_ == "httpupgrade":
        t = {"type": "httpupgrade", "path": _first(q.get("path"), "/")}
        if q.get("host"):
            t["host"] = q["host"]
        o["transport"] = t
    return o


def parse_link(link):
    """Parse any supported share link into a sing-box outbound dict (tag=proxy)."""
    if not link or not link.strip():
        raise ValueError("链接为空")
    s = link.strip()
    lower = s.lower()
    if lower.startswith("vmess://"):
        return _parse_vmess(s)
    if lower.startswith("ss://"):
        return _parse_ss(s)
    u = urlparse(s)
    scheme = (u.scheme or "").lower()
    q = dict(parse_qsl(u.query, keep_blank_values=True))
    host, port = u.hostname, u.port
    if not host or not port:
        raise ValueError(f"链接缺少服务器地址或端口: {s}")
    userinfo = unquote(u.username or "")
    password = unquote(u.password or "")

    if scheme == "vless":
        o = _base("vless", host, port)
        o["uuid"] = userinfo
        if q.get("flow"):
            o["flow"] = q["flow"]
        o["packet_encoding"] = "xudp"
        return _tls_and_transport(o, q, host)
    if scheme == "trojan":
        o = _base("trojan", host, port)
        o["password"] = userinfo
        q.setdefault("security", "tls")
        return _tls_and_transport(o, q, host)
    if scheme in ("hysteria2", "hy2"):
        o = _base("hysteria2", host, port)
        o["password"] = userinfo
        tls = {"enabled": True,
               "server_name": _first(q.get("sni"), q.get("peer"), host)}
        if _truthy(q.get("insecure")) or _truthy(q.get("allowInsecure")):
            tls["insecure"] = True
        if q.get("alpn"):
            tls["alpn"] = q["alpn"].split(",")
        o["tls"] = tls
        if q.get("obfs"):
            o["obfs"] = {"type": q["obfs"],
                         "password": _first(q.get("obfs-password"), q.get("obfsPassword"), "")}
        if q.get("upmbps"):
            o["up_mbps"] = int(q["upmbps"])
        if q.get("downmbps"):
            o["down_mbps"] = int(q["downmbps"])
        return o
    if scheme == "tuic":
        o = _base("tuic", host, port)
        o["uuid"] = userinfo
        o["password"] = password
        o["congestion_control"] = _first(q.get("congestion_control"), q.get("congestionControl"), "bbr")
        o["udp_relay_mode"] = _first(q.get("udp_relay_mode"), q.get("udpRelayMode"), "native")
        tls = {"enabled": True, "server_name": _first(q.get("sni"), host),
               "alpn": _first(q.get("alpn"), "h3").split(",")}
        if _truthy(q.get("insecure")) or _truthy(q.get("allow_insecure")):
            tls["insecure"] = True
        o["tls"] = tls
        return o
    if scheme == "anytls":
        o = _base("anytls", host, port)
        o["password"] = userinfo
        tls = {"enabled": True,
               "server_name": _first(q.get("sni"), q.get("peer"), host)}
        if _truthy(q.get("insecure")) or _truthy(q.get("allowInsecure")):
            tls["insecure"] = True
        if q.get("alpn"):
            tls["alpn"] = q["alpn"].split(",")
        o["tls"] = tls
        return o
    if scheme in ("socks", "socks5"):
        o = _base("socks", host, port)
        o["version"] = "5"
        if userinfo:
            o["username"] = userinfo
        if password:
            o["password"] = password
        return o
    if scheme in ("http", "https"):
        o = _base("http", host, port)
        if userinfo:
            o["username"] = userinfo
        if password:
            o["password"] = password
        if scheme == "https":
            tls = {"enabled": True, "server_name": _first(q.get("sni"), host)}
            if _truthy(q.get("insecure")):
                tls["insecure"] = True
            o["tls"] = tls
        return o
    raise ValueError(f"不支持的链接类型: {scheme}")


def _parse_vmess(s):
    b64 = s[len("vmess://"):].strip().split("#")[0]
    v = json.loads(_b64_loose(b64).decode("utf-8"))
    host, port = v.get("add", ""), int(v.get("port") or 0)
    if not host or not port:
        raise ValueError("vmess 链接缺少地址/端口")
    o = _base("vmess", host, port)
    o["uuid"] = v.get("id", "")
    o["security"] = _first(v.get("scy"), "auto")
    o["alter_id"] = int(v.get("aid") or 0)
    q = {"type": _first(v.get("net"), "tcp")}
    if v.get("host"):
        q["host"] = v["host"]
    if v.get("path"):
        q["path"] = v["path"]
    if str(v.get("tls", "")).lower() == "tls":
        q["security"] = "tls"
    if v.get("sni"):
        q["sni"] = v["sni"]
    if v.get("alpn"):
        q["alpn"] = v["alpn"]
    if v.get("fp"):
        q["fp"] = v["fp"]
    if q["type"] == "grpc" and v.get("path"):
        q["serviceName"] = v["path"]
    return _tls_and_transport(o, q, host)


def _parse_ss(s):
    body = s[len("ss://"):].split("#")[0]
    query_part = ""
    if "?" in body:
        body, query_part = body.split("?", 1)
    if "@" in body:
        user_part, host_part = body.rsplit("@", 1)
        decoded = unquote(user_part) if ":" in user_part else _b64_loose(user_part).decode()
        method, password = decoded.split(":", 1)
        host, port = host_part.rsplit(":", 1)
    else:
        decoded = _b64_loose(body).decode()
        method, rest = decoded.split(":", 1)
        password, hostport = rest.rsplit("@", 1)
        host, port = hostport.rsplit(":", 1)
    host = host.strip("[]")
    o = _base("shadowsocks", host, int(port))
    o["method"] = method
    o["password"] = password
    q = dict(parse_qsl(query_part, keep_blank_values=True))
    plugin = q.get("plugin")
    if plugin:
        if ";" in plugin:
            o["plugin"], o["plugin_opts"] = plugin.split(";", 1)
        else:
            o["plugin"] = plugin
    return o


def parse_singbox_json(text):
    root = json.loads(text.strip())
    outbound = None
    if "outbounds" in root:
        for c in root["outbounds"]:
            if c.get("type") in ("direct", "block", "dns"):
                continue
            outbound = c
            break
        if outbound is None:
            raise ValueError("JSON 里没有可用的 outbound")
    elif "type" in root:
        outbound = root
    else:
        raise ValueError("不是 sing-box outbound / 配置 JSON")
    outbound["tag"] = "proxy"
    return outbound


def outbound_for_proxy(proxy_type, link):
    if proxy_type == "node":
        return parse_link(link)
    if proxy_type == "singbox-json":
        return parse_singbox_json(link)
    return None


def build_config(outbound, listen_port):
    """Full sing-box config: local mixed inbound only, remote DNS via proxy."""
    return {
        "log": {"level": "warn", "timestamp": True},
        "dns": {
            "servers": [
                {"type": "https", "tag": "remote", "server": "8.8.8.8",
                 "detour": "proxy"},
                {"type": "local", "tag": "local"},
            ],
            "final": "remote",
            "strategy": "prefer_ipv4",
        },
        "inbounds": [{"type": "mixed", "tag": "mixed-in",
                      "listen": "127.0.0.1", "listen_port": int(listen_port)}],
        "outbounds": [outbound, {"type": "direct", "tag": "direct"}],
        "route": {"final": "proxy", "default_domain_resolver": "remote"},
        "experimental": {"cache_file": {"enabled": False}},
    }
