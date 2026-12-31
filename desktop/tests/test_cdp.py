import base64
import hashlib
import json
import socket
import sys
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote, urlparse

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import cdp  # noqa: E402


class FrameCodecTest(unittest.TestCase):
    def roundtrip(self, payload, opcode=0x1, fin=True, mask_key=None):
        frame = cdp.encode_frame(payload, opcode=opcode, fin=fin,
                                 mask_key=mask_key)
        parsed = cdp._try_parse_frame(frame)
        self.assertIsNotNone(parsed)
        got_fin, got_opcode, got_payload, consumed = parsed
        self.assertEqual(got_fin, fin)
        self.assertEqual(got_opcode, opcode)
        self.assertEqual(got_payload,
                         payload.encode() if isinstance(payload, str) else payload)
        self.assertEqual(consumed, len(frame))
        return frame

    def test_small_masked_and_unmasked(self):
        self.roundtrip("hello")
        self.roundtrip(b"hello", mask_key=b"")
        self.roundtrip("", mask_key=b"\x01\x02\x03\x04")

    def test_length_boundaries(self):
        for size in (125, 126, 65535, 65536):
            self.roundtrip(b"x" * size)
            self.roundtrip(b"y" * size, mask_key=b"")

    def test_client_frame_is_masked(self):
        frame = cdp.encode_frame(b"abc", mask_key=b"\x01\x02\x03\x04")
        self.assertTrue(frame[1] & 0x80)  # MASK 位
        self.assertEqual(frame[2:6], b"\x01\x02\x03\x04")
        self.assertNotEqual(frame[6:], b"abc")  # payload 已异或

    def test_fragment_header(self):
        self.roundtrip(b"part", fin=False)
        self.roundtrip(b"rest", opcode=0x0)

    def test_incomplete_returns_none(self):
        frame = cdp.encode_frame(b"x" * 300)
        self.assertIsNone(cdp._try_parse_frame(b""))
        self.assertIsNone(cdp._try_parse_frame(frame[:1]))
        self.assertIsNone(cdp._try_parse_frame(frame[:-1]))

    def test_bad_frames_raise(self):
        with self.assertRaises(cdp.CDPError):
            cdp._try_parse_frame(cdp.encode_frame(b"x", opcode=0x3))
        with self.assertRaises(cdp.CDPError):  # 控制帧 payload 超过 125
            cdp._try_parse_frame(cdp.encode_frame(b"x" * 200, opcode=0x9,
                                                  mask_key=b""))


class FakeCDPServer:
    """最小假 Chrome 调试端：握手 + 按 expression 剧本回响应。"""

    def __init__(self):
        self.sock = socket.socket()
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(5)
        self.sock.settimeout(0.2)
        self.port = self.sock.getsockname()[1]
        self.pongs = []
        self.closed_by_client = threading.Event()
        self._stop = False
        self._thread = threading.Thread(target=self._accept_loop, daemon=True)
        self._thread.start()

    def ws_url(self):
        return f"ws://127.0.0.1:{self.port}/devtools/page/ABC"

    def shutdown(self):
        self._stop = True
        self.sock.close()
        self._thread.join(timeout=2)

    def _accept_loop(self):
        while not self._stop:
            try:
                conn, _ = self.sock.accept()
            except (socket.timeout, OSError):
                continue
            threading.Thread(target=self._serve, args=(conn,),
                             daemon=True).start()

    def _serve(self, conn):
        conn.settimeout(5)
        buf = bytearray()
        try:
            while b"\r\n\r\n" not in buf:
                chunk = conn.recv(4096)
                if not chunk:
                    return
                buf += chunk
            head, _, rest = bytes(buf).partition(b"\r\n\r\n")
            key = ""
            for line in head.decode("iso-8859-1").split("\r\n"):
                if line.lower().startswith("sec-websocket-key:"):
                    key = line.split(":", 1)[1].strip()
            accept = base64.b64encode(hashlib.sha1(
                (key + cdp._WS_GUID).encode()).digest()).decode()
            handshake = (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
            ).encode()
            # 握手响应与一条事件帧同包发出，测客户端 leftover 缓冲 + 跳事件
            event = cdp.encode_frame(
                json.dumps({"method": "Page.loadEventFired", "params": {}}),
                mask_key=b"")
            conn.sendall(handshake + event)
            buf = bytearray(rest)
            while True:
                parsed = cdp._try_parse_frame(bytes(buf))
                if parsed is None:
                    chunk = conn.recv(65536)
                    if not chunk:
                        return
                    buf += chunk
                    continue
                _fin, opcode, payload, consumed = parsed
                del buf[:consumed]
                if opcode == 0xA:  # pong
                    self.pongs.append(payload)
                    continue
                if opcode == 0x8:  # close
                    self.closed_by_client.set()
                    conn.sendall(cdp.encode_frame(payload[:2], opcode=0x8,
                                                  mask_key=b""))
                    return
                if opcode != 0x1:
                    continue
                msg = json.loads(payload.decode())
                self._respond(conn, msg)
        except (OSError, cdp.CDPError, ValueError):
            return
        finally:
            conn.close()

    def _respond(self, conn, msg):
        method = msg.get("method")
        params = msg.get("params") or {}
        expr = params.get("expression", "")

        def send(obj):
            conn.sendall(cdp.encode_frame(json.dumps(obj), mask_key=b""))

        if method == "Bad.method":
            send({"id": msg["id"],
                  "error": {"code": -32601, "message": "no such method"}})
        elif expr == "hang":
            return  # 不响应，测超时
        elif "boom" in expr:
            send({"id": msg["id"], "result": {
                "result": {"type": "object", "subtype": "error"},
                "exceptionDetails": {
                    "text": "Uncaught",
                    "exception": {"description": "Error: boom happened"},
                }}})
        elif "frag" in expr:
            body = json.dumps({"id": msg["id"], "result": {
                "result": {"type": "string", "value": "fragmented-ok"}}})
            half = len(body) // 2
            conn.sendall(cdp.encode_frame(body[:half], fin=False,
                                          mask_key=b""))
            conn.sendall(cdp.encode_frame(b"pingdata", opcode=0x9,
                                          mask_key=b""))  # 分片间插 ping
            conn.sendall(cdp.encode_frame(body[half:], opcode=0x0,
                                          mask_key=b""))
        elif "big" in expr:
            send({"id": msg["id"], "result": {
                "result": {"type": "string", "value": "x" * 200000}}})
        elif method == "Runtime.evaluate":
            value = 2 if expr == "1+1" else expr
            send({"id": msg["id"], "result": {
                "result": {"type": "number", "value": value}}})
        else:
            send({"id": msg["id"], "result": {"frameId": "F1"}})


class CDPClientTest(unittest.TestCase):
    def setUp(self):
        self.server = FakeCDPServer()
        self.client = cdp.CDPClient(self.server.ws_url(), timeout=5)

    def tearDown(self):
        self.client.close()
        self.server.shutdown()

    def test_call_returns_result(self):
        result = self.client.call("Page.navigate",
                                  {"url": "https://example.com"})
        self.assertEqual(result, {"frameId": "F1"})

    def test_call_error_raises(self):
        with self.assertRaises(cdp.CDPError) as ctx:
            self.client.call("Bad.method")
        self.assertIn("no such method", str(ctx.exception))

    def test_evaluate_value_and_params(self):
        self.assertEqual(self.client.evaluate("1+1"), 2)

    def test_evaluate_js_exception(self):
        with self.assertRaises(cdp.CDPError) as ctx:
            self.client.evaluate("boom()")
        self.assertIn("boom happened", str(ctx.exception))

    def test_fragmented_message_and_ping_pong(self):
        self.assertEqual(self.client.evaluate("frag"), "fragmented-ok")
        deadline = time.monotonic() + 2
        while not self.server.pongs and time.monotonic() < deadline:
            time.sleep(0.02)
        self.assertEqual(self.server.pongs, [b"pingdata"])

    def test_large_frame(self):
        value = self.client.evaluate("big")
        self.assertEqual(len(value), 200000)

    def test_timeout(self):
        with self.assertRaises(cdp.CDPTimeout):
            self.client.evaluate("hang", timeout=0.3)

    def test_close_idempotent(self):
        self.client.close()
        self.client.close()
        self.assertTrue(self.server.closed_by_client.wait(timeout=2))
        with self.assertRaises(cdp.CDPError):
            self.client.call("Page.navigate")

    def test_bad_urls(self):
        for url in ("wss://127.0.0.1:9222/x", "http://127.0.0.1:9222/x",
                    "ws:///no-host"):
            with self.assertRaises(cdp.CDPError):
                cdp.CDPClient(url, timeout=1)

    def test_connection_refused(self):
        probe = socket.socket()
        probe.bind(("127.0.0.1", 0))
        dead_port = probe.getsockname()[1]
        probe.close()
        with self.assertRaises(cdp.CDPError):
            cdp.CDPClient(f"ws://127.0.0.1:{dead_port}/x", timeout=1)


class FakeDevToolsHTTP(BaseHTTPRequestHandler):
    seen = []

    def log_message(self, *args):
        pass

    def _reply(self, status, body, content_type="application/json"):
        raw = body.encode() if isinstance(body, str) else json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        parsed = urlparse(self.path)
        FakeDevToolsHTTP.seen.append(("GET", self.path))
        if parsed.path == "/json/list":
            self._reply(200, [
                {"id": "P1", "type": "page", "url": "https://a.example",
                 "webSocketDebuggerUrl": "ws://127.0.0.1/devtools/page/P1"},
                {"id": "P2", "type": "page", "url": "about:blank"},
                {"id": "B1", "type": "background_page",
                 "webSocketDebuggerUrl": "ws://127.0.0.1/devtools/page/B1"},
            ])
        elif parsed.path == "/json/version":
            self._reply(200, {"Browser": "Chrome/130.0"})
        elif parsed.path == "/json/new":
            self._reply(200, {"id": "NEW1", "type": "page",
                              "url": unquote(parsed.query)})
        elif parsed.path == "/json/close/P1":
            self._reply(200, "Target is closing", "text/plain")
        else:
            self._reply(404, "not found", "text/plain")

    def do_PUT(self):
        parsed = urlparse(self.path)
        FakeDevToolsHTTP.seen.append(("PUT", self.path))
        if parsed.path == "/json/new" and "put-ok" in unquote(parsed.query):
            self._reply(200, {"id": "NEW2", "type": "page",
                              "url": unquote(parsed.query)})
        else:
            self._reply(405, "method not allowed", "text/plain")


class HttpHelpersTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = ThreadingHTTPServer(("127.0.0.1", 0), FakeDevToolsHTTP)
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever,
                                      daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()

    def setUp(self):
        FakeDevToolsHTTP.seen = []

    def test_list_and_page_targets(self):
        self.assertEqual(len(cdp.list_targets(self.port)), 3)
        pages = cdp.page_targets(self.port)
        self.assertEqual([p["id"] for p in pages], ["P1"])

    def test_new_tab_put_success(self):
        target = cdp.new_tab(self.port, "https://example.com/put-ok?a=1&b=2")
        self.assertEqual(target["id"], "NEW2")
        self.assertEqual(target["url"], "https://example.com/put-ok?a=1&b=2")
        self.assertEqual([m for m, _ in FakeDevToolsHTTP.seen], ["PUT"])

    def test_new_tab_get_fallback(self):
        target = cdp.new_tab(self.port, "https://example.com/old chrome")
        self.assertEqual(target["id"], "NEW1")
        self.assertEqual(target["url"], "https://example.com/old chrome")
        self.assertEqual([m for m, _ in FakeDevToolsHTTP.seen], ["PUT", "GET"])

    def test_close_tab(self):
        self.assertTrue(cdp.close_tab(self.port, "P1"))
        self.assertFalse(cdp.close_tab(self.port, "NOPE"))

    def test_is_alive(self):
        self.assertTrue(cdp.is_alive(self.port))
        probe = socket.socket()
        probe.bind(("127.0.0.1", 0))
        dead_port = probe.getsockname()[1]
        probe.close()
        self.assertFalse(cdp.is_alive(dead_port, timeout=0.3))


class BackgroundTabTest(unittest.TestCase):
    """额度刷新后台标签：不激活、不回退前台 /json/new、失败清理。"""

    def setUp(self):
        self.calls = []
        self.closed = []
        self._orig = (cdp.browser_ws_url, cdp.CDPClient,
                      cdp.list_targets, cdp._http_request)
        outer = self

        class FakeBrowserClient:
            def __init__(self, ws_url, timeout=10):
                outer.calls.append(("connect", ws_url))

            def call(self, method, params=None, timeout=10):
                outer.calls.append((method, params))
                if method == "Target.createTarget":
                    return {"targetId": "BG1"}
                if method == "Target.closeTarget":
                    outer.closed.append(params["targetId"])
                    return {"success": True}
                return {}

            def close(self):
                pass

        cdp.browser_ws_url = lambda port, timeout=3: "ws://127.0.0.1/devtools/browser/x"
        cdp.CDPClient = FakeBrowserClient
        cdp.list_targets = lambda port, timeout=3: [
            {"id": "BG1", "type": "page", "url": "https://muse.ai/",
             "webSocketDebuggerUrl": "ws://127.0.0.1/devtools/page/BG1"}]
        cdp._http_request = lambda *a, **k: (_ for _ in ()).throw(
            AssertionError("后台标签不应走 HTTP /json/new"))

    def tearDown(self):
        (cdp.browser_ws_url, cdp.CDPClient,
         cdp.list_targets, cdp._http_request) = self._orig

    def test_creates_background_target(self):
        tab = cdp.new_background_tab(9222, "https://muse.ai/")
        self.assertEqual(tab["id"], "BG1")
        create = [c for c in self.calls if c[0] == "Target.createTarget"]
        self.assertEqual(len(create), 1)
        self.assertTrue(create[0][1]["background"])
        self.assertEqual(create[0][1]["url"], "https://muse.ai/")

    def test_no_ws_cleans_up_and_raises(self):
        cdp.list_targets = lambda port, timeout=3: [
            {"id": "BG1", "type": "page", "url": "https://muse.ai/"}]
        with self.assertRaises(cdp.CDPError):
            cdp.new_background_tab(9222, "https://muse.ai/", timeout=0.3)
        self.assertEqual(self.closed, ["BG1"])

    def test_close_tab_via_target_close(self):
        self.assertTrue(cdp.close_tab(9222, "BG1"))
        self.assertEqual(self.closed, ["BG1"])


class ParseUsageTextTest(unittest.TestCase):
    def test_chinese_full(self):
        got = cdp.parse_usage_text(
            "使用情况 已使用 42% 周限额重置时间：1月6日 "
            "额外额度 剩余 1.5 亿个词元")
        self.assertEqual(got["used_percent"], 42)
        self.assertEqual(got["remaining_percent"], 58)
        self.assertIn("1月6日", got["reset_text"])
        self.assertIn("1.5", got["extra_text"])
        self.assertIn("亿个词元", got["extra_text"])

    def test_english(self):
        got = cdp.parse_usage_text("Usage: used 30% · resets Jan 6")
        self.assertEqual(got["used_percent"], 30)
        self.assertEqual(got["remaining_percent"], 70)
        self.assertEqual(got["reset_text"], "resets Jan 6")
        self.assertIsNone(got["extra_text"])

    def test_decimal_percent(self):
        got = cdp.parse_usage_text("已使用 33.3%")
        self.assertEqual(got["used_percent"], 33.3)
        self.assertEqual(got["remaining_percent"], 66.7)
        self.assertIsNone(got["reset_text"])

    def test_extra_only(self):
        got = cdp.parse_usage_text("额外额度 剩余 2 亿个词元")
        self.assertIsNone(got["used_percent"])
        self.assertIsNone(got["remaining_percent"])
        self.assertIn("2", got["extra_text"])

    def test_no_numbers_returns_none(self):
        frag = cdp.parse_usage_text("used 10% weekly limit resets for 7 days")
        self.assertIsNone(frag["reset_text"])
        self.assertIsNone(cdp.parse_usage_text("设置 通用 使用情况"))
        self.assertIsNone(cdp.parse_usage_text("剩余 70%"))
        self.assertIsNone(cdp.parse_usage_text(""))
        self.assertIsNone(cdp.parse_usage_text(None))


class ScriptSafetyTest(unittest.TestCase):
    def test_approval_detect_readonly(self):
        js = cdp.APPROVAL_DETECT_JS
        self.assertNotIn(".click", js)
        for keyword in ("允许", "批准", "Allow", "Approve"):
            self.assertIn(keyword, js)
        self.assertIn("length <= 12", js)
        self.assertIn("通知", js)  # 排除“允许通知”
        self.assertIn("found", js)
        self.assertIn("texts", js)

    def test_broadcast_fill_never_sends(self):
        js = cdp.broadcast_fill_js("你好")
        for script in (cdp.BROADCAST_FILL_JS_TEMPLATE, js):
            self.assertNotIn(".click", script)
            self.assertNotIn("Enter", script)
            self.assertNotIn("发送", script)
            self.assertNotIn("keydown", script)
        self.assertIn("HTMLTextAreaElement", js)  # native value setter
        self.assertIn("insertText", js)           # contenteditable 填充
        self.assertIn("contenteditable", js)
        self.assertIn("ProseMirror", js)

    def test_broadcast_fill_embeds_text_safely(self):
        text = '引号" 反斜杠\\ 换行\n 模板${x} </script> emoji😀'
        js = cdp.broadcast_fill_js(text)
        self.assertNotIn("__TEXT_JSON__", js)
        self.assertIn(json.dumps(text, ensure_ascii=False), js)
        self.assertIn("__TEXT_JSON__", cdp.BROADCAST_FILL_JS_TEMPLATE)

    def test_quota_step_whitelist_blacklist_exact(self):
        js = cdp.QUOTA_STEP_JS
        whitelist = ["更多", "设置", "通用", "使用情况",
                     "More", "Settings", "General", "Usage"]
        positions = [js.index(f"'{label}'") for label in whitelist]
        self.assertEqual(positions, sorted(positions))  # 白名单顺序
        for word in ("允许", "批准", "确认", "删除", "移除", "创建", "编辑",
                     "发送", "购买", "订阅", "升级", "退出", "注销",
                     "Allow", "Approve", "Confirm", "Delete", "Remove",
                     "Create", "Edit", "Send", "Purchase", "Buy",
                     "Subscribe", "Upgrade", "Log out", "Logout", "Sign out"):
            self.assertIn(f"'{word}'", js)
        self.assertIn("t === label", js)        # 精确相等匹配
        self.assertNotIn("更多选项", js)          # 不会把“更多选项”当白名单
        self.assertEqual(js.count(".click()"), 1)  # 每步只点一个
        self.assertIn("已使用", js)
        self.assertIn("usage_text", js)
        self.assertIn("clicked", js)

    def test_muse_auto_approve_js_guards_and_keywords(self):
        kws = cdp.parse_approval_keywords("允许，Allow; Approve")
        self.assertEqual(kws, ["允许", "Allow", "Approve"])
        self.assertEqual(
            cdp.parse_approval_keywords("   "),
            ["允许", "允許", "批准", "許可", "承認", "Allow", "Approve", "허용"])
        js = cdp.muse_auto_approve_js("允许,Allow,确认执行")
        self.assertIn("muse.ai", js)
        self.assertIn("MUSE_ONLY = true", js)
        self.assertIn("确认执行", js)
        self.assertIn("允許", js)
        self.assertIn("拒絕", js)
        self.assertIn("許可", js)
        self.assertIn("拒否", js)
        self.assertIn("허용", js)
        self.assertIn("personaApprTs", js)
        self.assertIn("通知", js)
        self.assertIn("microphone", js)
        self.assertIn("action: 'click'", js)
        fb = cdp.muse_auto_approve_fallback_js("999")
        self.assertIn("999", fb)
        self.assertIn(".click()", fb)
        js_any = cdp.muse_auto_approve_js(None, muse_only=False)
        self.assertIn("MUSE_ONLY = false", js_any)

    def test_dispatch_trusted_click_sends_mouse_sequence(self):
        recorded = []

        class StubClient:
            def call(self, method, params=None, timeout=10):
                recorded.append((method, params))
                return {}

        cdp.dispatch_trusted_click(StubClient(), 120.4, 240.6)
        self.assertEqual([p["type"] for _, p in recorded],
                         ["mouseMoved", "mousePressed", "mouseReleased"])
        self.assertTrue(all(m == "Input.dispatchMouseEvent"
                            for m, _ in recorded))
        self.assertEqual(recorded[1][1]["x"], 120)
        self.assertEqual(recorded[1][1]["y"], 241)
        self.assertEqual(recorded[1][1]["button"], "left")
        self.assertEqual(recorded[1][1]["buttons"], 1)
        self.assertEqual(recorded[2][1]["buttons"], 0)


if __name__ == "__main__":
    unittest.main()
