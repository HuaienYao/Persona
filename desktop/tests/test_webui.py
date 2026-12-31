import json
import sys
import tempfile
import unittest
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import app  # noqa: E402
import webui  # noqa: E402


class WebUITest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.ui = webui.WebUI(app, data_root=self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_create_update_state(self):
        d = self.ui.act_create({"name": "Muse-01", "platform": "Muse",
                                "region": "jp", "group": "日本组",
                                "note": "主力"})
        st = self.ui.state()
        self.assertEqual(len(st["profiles"]), 1)
        p = st["profiles"][0]
        self.assertEqual(p["timezone"], "Asia/Tokyo")
        self.assertEqual(p["group"], "日本组")
        self.ui.act_update({"id": d["id"], "name": "Muse-02",
                            "platform": "Muse", "region": "jp",
                            "timezone": "Asia/Tokyo", "language": "ja-JP",
                            "proxy": "socks5://127.0.0.1:1080"})
        p = self.ui.state()["profiles"][0]
        self.assertEqual(p["name"], "Muse-02")
        self.assertIn("1080", p["proxy_display"])

    def test_quota_and_pool_and_group(self):
        d = self.ui.act_create({"name": "A", "platform": "Muse"})
        self.ui.act_quota_save({"id": d["id"], "quota_remaining": 30,
                                "quota_total": 100, "quota_unit": "%"})
        q = self.ui.state()["profiles"][0]["quota"]
        self.assertEqual(q["pct"], 30.0)
        self.ui.act_pool_add({"text": "vless://u@h.example:443#节点1"})
        self.assertEqual(len(self.ui.state()["pool"]["nodes"]), 1)
        uuid = self.ui.state()["profiles"][0]["uuid"]
        g = self.ui.act_group_create({"name": "群1", "members": [uuid]})
        self.ui.act_group_message({"id": g["id"], "text": "你好"})
        self.assertEqual(len(self.ui.state()["groups"][0]["messages"]), 1)
        # 广播：窗口未运行应如实报告，不假装成功
        r = self.ui.act_group_broadcast({"id": g["id"], "text": "广播"})
        self.assertFalse(r["results"][0]["ok"])

    def test_export_import_roundtrip(self):
        self.ui.act_create({"name": "A", "platform": "Gemini"})
        out = self.ui.act_export({"password": "pw123456"})
        ui2 = webui.WebUI(app, data_root=tempfile.mkdtemp())
        pv = ui2.act_import_preview({"text": out["text"],
                                     "password": "pw123456"})
        self.assertEqual(pv["preview"]["new"], 1)
        ui2.act_import_apply({"text": out["text"], "password": "pw123456",
                              "policy": "keep"})
        self.assertEqual(len(ui2.state()["profiles"]), 1)

    def test_http_token_guard(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0),
                                     webui.make_handler(self.ui))
        import threading
        threading.Thread(target=server.serve_forever, daemon=True).start()
        port = server.server_address[1]
        try:
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/state", data=b"{}",
                headers={"Content-Type": "application/json"})
            with self.assertRaises(urllib.error.HTTPError) as cm:
                urllib.request.urlopen(req, timeout=5)
            self.assertEqual(cm.exception.code, 403)
            req.add_header("X-Persona-Token", self.ui.token)
            with urllib.request.urlopen(req, timeout=5) as resp:
                data = json.loads(resp.read())
            self.assertEqual(data["version"], app.APP_VERSION)
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/",
                                        timeout=5) as resp:
                html = resp.read().decode()
            self.assertIn("千面", html)
            self.assertIn(self.ui.token, html)
        finally:
            server.shutdown()

    def test_ip_check_direct_and_region_warning(self):
        # 代理留空 = 直连；出口地区与表单时区/语言不一致时提醒+一键套用预设
        import ipquality
        merged = ipquality._blank("merged")
        merged.update({"ip": "203.0.113.7", "ips": ["203.0.113.7"],
                       "ip_mismatch": False, "country": "Japan",
                       "country_code": "JP", "city": "Tokyo",
                       "timezone": "Asia/Tokyo", "fraud_score": 2,
                       "is_residential": True, "is_broadcast": False})
        fake = {"mode": "direct", "direct": True, "merged": merged,
                "quality": ipquality.score_quality(merged),
                "target": {"key": "outlook", "label": "Outlook",
                           "host": "outlook.live.com"},
                "target_ms": 42.0, "claude_ms": 42.0,
                "latencies": {}, "sources_ok": 2,
                "sources_total": 4, "source_errors": []}
        orig = webui.ipquality.probe
        webui.ipquality.probe = lambda text, target=None: fake
        try:
            d = self.ui.act_ip_check({"proxy": "",
                                      "timezone": "America/New_York",
                                      "language": "en-US",
                                      "platform": "Muse", "name": "Outlook"})
        finally:
            webui.ipquality.probe = orig
        self.assertTrue(d["direct"])
        self.assertEqual(d["mode"], "direct")
        self.assertIn("直连（本机出口）", d["report"])
        self.assertIn("Outlook（outlook.live.com）", d["report"])
        self.assertIn("不一致", d["warning"])
        self.assertEqual(d["suggested_region"], "jp")
        self.assertEqual(d["suggested_preset"]["timezone"], "Asia/Tokyo")
        self.assertEqual(d["suggested_preset"]["language"], "ja-JP")

    def test_ip_check_direct_failure_wording(self):
        orig = webui.ipquality.probe

        def boom(text, target=None):
            raise ValueError("直连测速失败，全部数据源都连不上"
                             "（本机直连出口连不上数据源，请检查本机网络）。")
        webui.ipquality.probe = boom
        try:
            with self.assertRaises(ValueError) as ctx:
                self.ui.act_ip_check({"proxy": "  "})
        finally:
            webui.ipquality.probe = orig
        self.assertIn("直连测速失败", str(ctx.exception))
        self.assertNotIn("未直连", str(ctx.exception))

    def test_html_has_all_views(self):
        for key in ("renderAccounts", "renderQuota", "renderPool",
                    "renderGroups", "openSync", "openSettings",
                    "openAccount", "ipCheck", "broadcast"):
            self.assertIn(key, webui.HTML)
        # 直连测速：质量卡标注、地区一键套用、直连失败文案区分
        for key in ("直连（本机出口）", "applyIpRegion", "一键套用",
                    "直连测速失败", "留空 = 直连", "ring-svg", "ipcard",
                    ".ip-badge.direct"):
            self.assertIn(key, webui.HTML)
        # 测速动画：链路点亮/扫描/骨架/评分环填充/数字滚动/徽标交错，
        # 尊重减少动态；IPPure 不可用如实显示不编造
        for key in ("ip-loading", "nodePulse", "ipTravel", "scanMove",
                    "skel", "ringFill", "meterFill", "tagIn", "countUp",
                    "startIpLoading", "ipResultHTML", "ippure-num",
                    "暂不可用", "prefers-reduced-motion", "ip-warn",
                    "失败不回退直连"):
            self.assertIn(key, webui.HTML)
        # 测速后自动滚动到动画/结果卡（新建编辑 + 代理池，点击强制滚、
        # 结果出来不在视口再滚）
        self.assertIn("scrollIpIntoView", webui.HTML)
        self.assertEqual(webui.HTML.count("scrollIpIntoView(out,true)"), 2)
        self.assertEqual(webui.HTML.count("scrollIpIntoView(out,false)"), 2)
        # 检查更新 + GitHub 入口：更新说明抽屉、下载/项目页面/稍后、静默红点
        for key in ("checkUpdate", "showUpdate", "silentUpdateCheck",
                    "markUpdateDot", "下载更新", "去项目页面", "稍后",
                    "github.com/HuaienYao/Persona", "update_check"):
            self.assertIn(key, webui.HTML)


if __name__ == "__main__":
    unittest.main()

class LaunchSplashTest(unittest.TestCase):
    def test_splash_markup_and_guards(self):
        html = webui.HTML
        self.assertIn('id="splash"', html)
        self.assertIn("prefers-reduced-motion", html)
        self.assertIn('addEventListener("click",finish)', html)
        self.assertIn('addEventListener("keydown",finish', html)
        self.assertIn("setTimeout(finish,1600)", html)
        self.assertIn("千人千面", html)
