import os
import socket
import sys
import threading
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import app  # noqa: E402
import ipquality  # noqa: E402


class ParseLinkTest(unittest.TestCase):
    def test_empty_is_direct(self):
        for text in ("", "   ", None):
            self.assertEqual(ipquality.parse_proxy_link(text),
                             {"kind": "direct"})

    def test_proxy_forms(self):
        p = ipquality.parse_proxy_link("socks5://user:pass@1.2.3.4:1080")
        self.assertEqual(p, {"kind": "proxy", "scheme": "socks5",
                             "host": "1.2.3.4", "port": 1080,
                             "username": "user", "password": "pass"})
        p = ipquality.parse_proxy_link("1.2.3.4:8080")
        self.assertEqual((p["scheme"], p["port"]), ("http", 8080))
        p = ipquality.parse_proxy_link("host.example:3128:u:p")
        self.assertEqual((p["username"], p["password"]), ("u", "p"))

    def test_node_link(self):
        link = "vless://123e4567-e89b-12d3-a456-426614174000@h.example:443?security=tls#JP"
        self.assertEqual(ipquality.parse_proxy_link(link)["kind"], "node")

    def test_bad_scheme(self):
        with self.assertRaises(ValueError):
            ipquality.parse_proxy_link("ftp://1.2.3.4:21")


class SourceParseTest(unittest.TestCase):
    def test_ippure(self):
        r = ipquality.parse_ippure({
            "ip": "203.0.113.7", "fraudScore": 3, "isResidential": True,
            "isBroadcast": False, "countryCode": "JP", "country": "Japan",
            "city": "Tokyo", "asn": 12345, "asOrganization": "Example ISP"})
        self.assertEqual(r["fraud_score"], 3)
        self.assertTrue(r["is_residential"])
        self.assertFalse(r["is_broadcast"])
        self.assertEqual(r["asn"], "AS12345")

    def test_ipapi_com(self):
        r = ipquality.parse_ipapi_com({
            "status": "success", "query": "203.0.113.7", "country": "Japan",
            "countryCode": "JP", "city": "Tokyo", "isp": "Example",
            "as": "AS12345 Example", "timezone": "Asia/Tokyo",
            "proxy": False, "hosting": True, "mobile": False})
        self.assertTrue(r["flags"]["hosting"])
        self.assertEqual(r["timezone"], "Asia/Tokyo")
        with self.assertRaises(ValueError):
            ipquality.parse_ipapi_com({"status": "fail", "message": "x"})

    def test_ipwho(self):
        r = ipquality.parse_ipwho({
            "success": True, "ip": "203.0.113.7", "country": "Japan",
            "country_code": "JP", "city": "Tokyo",
            "connection": {"isp": "Example", "asn": 12345},
            "timezone": {"id": "Asia/Tokyo"},
            "security": {"proxy": True, "vpn": False, "tor": False,
                         "hosting": False}})
        self.assertTrue(r["flags"]["proxy"])
        self.assertEqual(r["asn"], "AS12345")

    def test_ipapi_co(self):
        r = ipquality.parse_ipapi_co({
            "ip": "203.0.113.7", "country_name": "Japan",
            "country_code": "JP", "city": "Tokyo", "org": "Example",
            "asn": "AS12345", "timezone": "Asia/Tokyo"})
        self.assertEqual(r["country"], "Japan")
        self.assertIsNone(r["flags"]["proxy"])  # 无标记数据不编造
        with self.assertRaises(ValueError):
            ipquality.parse_ipapi_co({"error": True, "reason": "rate"})


def merged(**kw):
    base = ipquality._blank("merged")
    base["ips"] = [kw.pop("ip", "203.0.113.7")]
    base["ip"] = base["ips"][0]
    base["ip_mismatch"] = kw.pop("ip_mismatch", False)
    flags = kw.pop("flags", {})
    base["flags"].update(flags)
    base.update(kw)
    return base


class ScoreTest(unittest.TestCase):
    def test_clean_residential(self):
        m = merged(is_residential=True, is_broadcast=False, fraud_score=3,
                   flags={"proxy": False, "hosting": False})
        q = ipquality.score_quality(m)
        self.assertEqual(q["score"], 100)
        self.assertEqual(q["deductions"], [])
        self.assertEqual(ipquality.classify_type(m), "住宅ISP")
        self.assertEqual(ipquality.native_label(m), "原生")

    def test_deductions_transparent(self):
        m = merged(is_broadcast=True,
                   flags={"tor": True, "proxy": True, "vpn": True,
                          "hosting": True})
        q = ipquality.score_quality(m)
        # 100-60-40-35-30-10 -> clamp 0
        self.assertEqual(q["score"], 0)
        labels = [label for label, _p in q["deductions"]]
        self.assertIn("Tor 出口", labels)
        self.assertIn("广播 IP（非原生）", labels)
        self.assertEqual(ipquality.classify_type(m), "代理/VPN")

    def test_hosting_and_mismatch(self):
        m = merged(flags={"hosting": True}, ip_mismatch=True)
        q = ipquality.score_quality(m)
        self.assertEqual(q["score"], 100 - 40 - 10)
        self.assertEqual(ipquality.classify_type(m), "机房")

    def test_ippure_cap(self):
        # 无其它扣分，但 IPPure 系数 80 -> 封顶 100-80+10=30
        m = merged(fraud_score=80, is_residential=False,
                   flags={"proxy": False})
        q = ipquality.score_quality(m)
        self.assertEqual(q["cap"], 30)
        self.assertEqual(q["score"], 30)

    def test_unknown_without_markers(self):
        m = merged(country="Japan", country_code="JP")
        q = ipquality.score_quality(m)
        self.assertIsNone(q["score"])
        self.assertEqual(ipquality.classify_type(m), "未知")
        self.assertEqual(ipquality.native_label(m), "未知")

    def test_merge_results(self):
        a = ipquality.parse_ippure({"ip": "203.0.113.7", "fraudScore": 5,
                                    "isResidential": True,
                                    "isBroadcast": False,
                                    "countryCode": "JP"})
        b = ipquality.parse_ipapi_com({
            "status": "success", "query": "198.51.100.9",
            "country": "Japan", "countryCode": "JP", "city": "Osaka",
            "proxy": True, "hosting": False, "mobile": True})
        m = ipquality.merge_results([a, b])
        self.assertTrue(m["ip_mismatch"])
        self.assertEqual(m["city"], "Osaka")
        self.assertTrue(m["flags"]["proxy"])
        self.assertTrue(m["flags"]["mobile"])


class RegionTest(unittest.TestCase):
    def test_suggest_region_timezone_first(self):
        self.assertEqual(ipquality.suggest_region("US", "America/Los_Angeles"),
                         "us-west")
        self.assertEqual(ipquality.suggest_region("JP", ""), "jp")
        self.assertIsNone(ipquality.suggest_region("FR", "Europe/Paris"))

    def test_consistency_warning_and_ok(self):
        m = merged(country="Japan", city="Tokyo", country_code="JP",
                   timezone="Asia/Tokyo")
        bad = ipquality.check_consistency(m, "America/New_York", "en-US",
                                          app.REGIONS)
        self.assertEqual(bad["suggested_region"], "jp")
        self.assertIn("不一致", bad["warning"])
        ok = ipquality.check_consistency(m, "Asia/Tokyo", "ja-JP",
                                         app.REGIONS)
        self.assertIsNone(ok["warning"])

    def test_flag_emoji(self):
        self.assertEqual(ipquality.flag_emoji("JP"), "🇯🇵")
        self.assertEqual(ipquality.flag_emoji(""), "🌐")


class HttpWireTest(unittest.TestCase):
    def test_request_and_chunked_response(self):
        req = ipquality.build_http_request("ipwho.is", "/")
        self.assertIn(b"GET / HTTP/1.1", req)
        self.assertIn(b"Host: ipwho.is", req)
        body = b'{"ip": "203.0.113.7"}'
        raw = (b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
               + format(len(body), "x").encode() + b"\r\n" + body
               + b"\r\n0\r\n\r\n")
        status, data = ipquality.parse_http_response(raw)
        self.assertEqual(status, 200)
        self.assertEqual(data["ip"], "203.0.113.7")
        with self.assertRaises(ValueError):
            ipquality.parse_http_response(b"HTTP/1.1 403 Forbidden\r\n\r\n{}")


class _FakeServer(threading.Thread):
    def __init__(self, handler):
        super().__init__(daemon=True)
        self.handler = handler
        self.sock = socket.socket()
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(1)
        self.port = self.sock.getsockname()[1]
        self.seen = b""

    def run(self):
        conn, _ = self.sock.accept()
        with conn:
            self.handler(self, conn)
        self.sock.close()


class HandshakeTest(unittest.TestCase):
    def test_http_connect_domain_in_handshake(self):
        def handler(server, conn):
            data = b""
            while b"\r\n\r\n" not in data:
                data += conn.recv(4096)
            server.seen = data
            conn.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            conn.sendall(conn.recv(4))  # echo
        server = _FakeServer(handler)
        server.start()
        proxy = {"scheme": "http", "host": "127.0.0.1", "port": server.port,
                 "username": "u", "password": "p"}
        sock = ipquality.connect_via_proxy(proxy, "my.ippure.com", 443,
                                           timeout=5)
        sock.sendall(b"ping")
        self.assertEqual(sock.recv(4), b"ping")
        sock.close()
        server.join(5)
        self.assertIn(b"CONNECT my.ippure.com:443", server.seen)
        self.assertIn(b"Proxy-Authorization: Basic", server.seen)

    def test_socks5_domain_and_auth(self):
        def handler(server, conn):
            greet = conn.recv(16)
            assert greet[0] == 5
            conn.sendall(b"\x05\x02")
            auth = conn.recv(64)
            server.seen = auth
            conn.sendall(b"\x01\x00")
            head = conn.recv(4)
            assert head[3] == 3  # 域名形式，远端 DNS
            name = conn.recv(conn.recv(1)[0])
            port = conn.recv(2)
            server.seen += b"|" + name + b"|" + str(
                int.from_bytes(port, "big")).encode()
            conn.sendall(b"\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x50")
            conn.sendall(conn.recv(4))
        server = _FakeServer(handler)
        server.start()
        proxy = {"scheme": "socks5", "host": "127.0.0.1",
                 "port": server.port, "username": "u", "password": "p"}
        sock = ipquality.connect_via_proxy(proxy, "ipwho.is", 443, timeout=5)
        sock.sendall(b"ping")
        self.assertEqual(sock.recv(4), b"ping")
        sock.close()
        server.join(5)
        self.assertIn(b"ipwho.is|443", server.seen)


class ProbeTest(unittest.TestCase):
    def _fetch_ok(self, proxy, source, timeout):
        data = {
            "ippure": {"ip": "203.0.113.7", "fraudScore": 2,
                       "isResidential": True, "isBroadcast": False,
                       "countryCode": "JP", "country": "Japan",
                       "city": "Tokyo"},
            "ipapi_com": {"status": "success", "query": "203.0.113.7",
                          "country": "Japan", "countryCode": "JP",
                          "city": "Tokyo", "timezone": "Asia/Tokyo",
                          "proxy": False, "hosting": False,
                          "mobile": False},
        }
        if source["id"] not in data:
            raise OSError("boom")
        return ipquality.PARSERS[source["id"]](data[source["id"]]), 12.0

    def test_probe_partial_sources_degrade(self):
        result = ipquality.probe(
            "socks5://127.0.0.1:1080", fetch_fn=self._fetch_ok,
            claude_fn=lambda proxy, timeout: 88.0)
        self.assertEqual(result["sources_ok"], 2)
        self.assertEqual(result["sources_total"], 4)
        self.assertEqual(result["quality"]["score"], 100)
        report = ipquality.format_report(result)
        self.assertIn("🇯🇵", report)
        self.assertIn("Muse（muse.ai） 延迟 88ms", report)
        self.assertIn("纯净度评分: 100/100", report)
        self.assertIn("数据源: 成功 2/4", report)

    def test_probe_all_fail_no_direct_fallback(self):
        seen_kinds = []

        def fetch_fail(proxy, source, timeout):
            seen_kinds.append(proxy.get("kind"))
            raise TimeoutError("timed out")
        with self.assertRaises(ValueError) as ctx:
            ipquality.probe("socks5://127.0.0.1:1080",
                            fetch_fn=fetch_fail,
                            claude_fn=lambda p, t: None)
        self.assertIn("未直连", str(ctx.exception))
        self.assertIn("不漏本机 IP", str(ctx.exception))
        # 填了代理失败绝不回退直连：每次请求都走代理
        self.assertTrue(seen_kinds)
        self.assertEqual(set(seen_kinds), {"proxy"})

    def test_probe_direct_empty_proxy(self):
        seen_kinds = []

        def fetch_ok(proxy, source, timeout):
            seen_kinds.append(proxy.get("kind"))
            return self._fetch_ok(proxy, source, timeout)
        result = ipquality.probe(
            "", fetch_fn=fetch_ok,
            claude_fn=lambda proxy, timeout: 42.0)
        self.assertEqual(result["mode"], "direct")
        self.assertTrue(result["direct"])
        self.assertEqual(set(seen_kinds), {"direct"})
        self.assertEqual(result["merged"]["ip"], "203.0.113.7")
        self.assertEqual(result["quality"]["score"], 100)
        report = ipquality.format_report(result)
        self.assertIn("直连（本机出口）", report)
        self.assertIn("链路: 本机 → 目标", report)
        self.assertIn("Muse（muse.ai） 延迟 42ms", report)
        self.assertIn("IPPure 系数: 2", report)
        self.assertNotIn("落地节点", report)

    def test_probe_direct_all_fail_wording(self):
        def fetch_fail(proxy, source, timeout):
            raise TimeoutError("timed out")
        with self.assertRaises(ValueError) as ctx:
            ipquality.probe("  ", fetch_fn=fetch_fail,
                            claude_fn=lambda p, t: None)
        msg = str(ctx.exception)
        self.assertIn("直连测速失败", msg)
        self.assertIn("检查本机网络", msg)
        self.assertNotIn("未直连", msg)
        self.assertNotIn("不漏本机 IP", msg)

    def test_probe_proxy_mode_labelled(self):
        result = ipquality.probe(
            "socks5://127.0.0.1:1080", fetch_fn=self._fetch_ok,
            claude_fn=lambda proxy, timeout: 88.0)
        self.assertEqual(result["mode"], "proxy")
        self.assertFalse(result["direct"])
        self.assertNotIn("直连（本机出口）",
                         ipquality.format_report(result))

    def test_direct_region_consistency(self):
        # 直连出口在日本、表单是美东：提醒并给出可一键套用的 jp 预设
        result = ipquality.probe(
            "", fetch_fn=self._fetch_ok,
            claude_fn=lambda proxy, timeout: 42.0)
        check = ipquality.check_consistency(
            result["merged"], "America/New_York", "en-US", app.REGIONS)
        self.assertEqual(check["suggested_region"], "jp")
        self.assertIn("不一致", check["warning"])
        ok = ipquality.check_consistency(
            result["merged"], "Asia/Tokyo", "ja-JP", app.REGIONS)
        self.assertIsNone(ok["warning"])

    def test_fetch_source_direct_real_socket(self):
        # 真实直连 socket 路径（本地假数据源，http 明文）
        body = (b'{"success": true, "ip": "198.51.100.23", '
                b'"country": "Japan", "country_code": "JP", '
                b'"city": "Tokyo", "connection": {"isp": "Example", '
                b'"asn": 12345}, "timezone": {"id": "Asia/Tokyo"}, '
                b'"security": {"proxy": false, "vpn": false, '
                b'"tor": false, "hosting": false}}')

        def handler(server, conn):
            data = b""
            while b"\r\n\r\n" not in data:
                data += conn.recv(4096)
            server.seen = data
            conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: "
                         b"application/json\r\nContent-Length: "
                         + str(len(body)).encode()
                         + b"\r\nConnection: close\r\n\r\n" + body)
        server = _FakeServer(handler)
        server.start()
        source = {"id": "ipwho", "label": "ipwho.is", "scheme": "http",
                  "host": "127.0.0.1", "port": server.port, "path": "/"}
        clean_env = {k: "" for k in (
            "HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy",
            "ALL_PROXY", "all_proxy", "NO_PROXY", "no_proxy")}
        with mock.patch.dict(os.environ, clean_env):
            parsed, ms = ipquality.fetch_source({"kind": "direct"}, source,
                                                timeout=5)
        server.join(5)
        self.assertEqual(parsed["ip"], "198.51.100.23")
        self.assertGreaterEqual(ms, 0)
        self.assertIn(b"GET / HTTP/1.1", server.seen)

    def test_system_proxy_env_parsing(self):
        env = {"HTTPS_PROXY": "http://u:p@127.0.0.1:3128",
               "NO_PROXY": "localhost,.example.com"}
        p = ipquality.system_proxy_for("my.ippure.com", "https", env)
        self.assertEqual((p["host"], p["port"], p["username"]),
                         ("127.0.0.1", 3128, "u"))
        self.assertIsNone(ipquality.system_proxy_for(
            "api.example.com", "https", env))  # NO_PROXY 命中
        self.assertIsNone(ipquality.system_proxy_for(
            "ip-api.com", "http", env))  # 只有 HTTPS_PROXY 时 http 不走
        env2 = {"ALL_PROXY": "socks5://127.0.0.1:1080"}
        self.assertEqual(ipquality.system_proxy_for(
            "ip-api.com", "http", env2)["scheme"], "socks5")
        self.assertIsNone(ipquality.system_proxy_for(
            "my.ippure.com", "https", {}))

    def test_direct_fetch_via_system_proxy(self):
        # 直连 + 系统代理环境变量：经系统代理 CONNECT（本机实际出口）
        body = (b'{"success": true, "ip": "198.51.100.24", '
                b'"country_code": "US", "security": {"hosting": true}}')

        def handler(server, conn):
            data = b""
            while b"\r\n\r\n" not in data:
                data += conn.recv(4096)
            server.seen = data
            conn.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            req = b""
            while b"\r\n\r\n" not in req:
                req += conn.recv(4096)
            server.seen += req
            conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: "
                         + str(len(body)).encode()
                         + b"\r\nConnection: close\r\n\r\n" + body)
        server = _FakeServer(handler)
        server.start()
        source = {"id": "ipwho", "label": "ipwho.is", "scheme": "http",
                  "host": "ipwho.is", "port": 80, "path": "/"}
        env = {"HTTP_PROXY": f"http://127.0.0.1:{server.port}",
               "NO_PROXY": ""}
        with mock.patch.dict(os.environ, env):
            parsed, _ms = ipquality.fetch_source({"kind": "direct"},
                                                 source, timeout=5)
        server.join(5)
        self.assertEqual(parsed["ip"], "198.51.100.24")
        self.assertIn(b"CONNECT ipwho.is:80", server.seen)

    def test_probe_node_core_missing(self):
        link = ("vless://123e4567-e89b-12d3-a456-426614174000"
                "@h.example:443?security=tls#JP")
        with self.assertRaises(ipquality.CoreMissingError) as ctx:
            ipquality.probe(link, core_finder=lambda: None)
        self.assertIn("下载 sing-box 核心", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()


class TargetTest(unittest.TestCase):
    def test_default_by_platform(self):
        self.assertEqual(
            ipquality.default_target("Gemini")["host"],
            "gemini.google.com")
        self.assertEqual(
            ipquality.default_target("ChatGPT")["host"], "chatgpt.com")
        self.assertEqual(ipquality.default_target()["host"], "muse.ai")

    def test_outlook_name_beats_leftover_claude_tag(self):
        t = ipquality.default_target("Muse", "https://muse.ai/",
                                     "Outlook")
        self.assertEqual(t, {"key": "outlook", "label": "Outlook",
                             "host": "outlook.live.com"})

    def test_default_by_home_host(self):
        self.assertEqual(ipquality.default_target(
            "Muse", "https://outlook.live.com/mail/")["key"], "outlook")
        t = ipquality.default_target("", "https://example.org/app")
        self.assertEqual((t["key"], t["host"]), ("custom", "example.org"))
        # Muse 账号只是名字提到 Outlook 不误伤
        self.assertEqual(ipquality.default_target(
            "Muse", "https://muse.ai/", "Outlook注册的Claude")["key"],
            "Muse")

    def test_resolve_manual_and_custom(self):
        self.assertEqual(ipquality.resolve_target(
            "outlook", "", "Muse")["host"], "outlook.live.com")
        t = ipquality.resolve_target("custom", "https://Foo.Bar:8443/x")
        self.assertEqual(t["host"], "foo.bar")
        for bad in ("", "bad host", "nodot", "-bad.com", "例子.com"):
            with self.assertRaises(ValueError):
                ipquality.resolve_target("custom", bad)
        with self.assertRaises(ValueError):
            ipquality.resolve_target("nope")

    def test_probe_target_in_result_and_report(self):
        result = ipquality.probe(
            "", fetch_fn=ProbeTest()._fetch_ok,
            claude_fn=lambda proxy, timeout: 55.0,
            target=ipquality.preset_target("outlook"))
        self.assertEqual(result["target"]["host"], "outlook.live.com")
        self.assertEqual(result["target_ms"], 55.0)
        report = ipquality.format_report(result)
        self.assertIn("Outlook（outlook.live.com） 延迟 55ms", report)
        self.assertNotIn("Muse", report)
