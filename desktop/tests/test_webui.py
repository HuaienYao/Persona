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

    def test_quota_refresh_background_tab_and_cleanup(self):
        # 回归：Mac 上额度自动刷新曾用 /json/new 建前台标签，
        # 每 10 分钟把 muse.ai 切到眼前。必须走后台标签且必关。
        d = self.ui.act_create({"name": "A", "platform": "Muse"})
        p = self.ui.store.profiles[0]
        self.ui.running[p["id"]] = 19222
        events = []

        class FakeClient:
            def __init__(self, ws_url):
                events.append(("client", ws_url))

            def evaluate(self, expr, timeout=10):
                raise RuntimeError("页面没加载完")

            def close(self):
                events.append(("client_close",))

        orig = (webui.cdp.is_alive, webui.cdp.new_background_tab,
                webui.cdp.new_tab, webui.cdp.close_tab,
                webui.cdp.CDPClient)
        webui.cdp.is_alive = lambda port: True
        webui.cdp.new_background_tab = lambda port, url: (
            events.append(("bg_tab", url)) or
            {"id": "BG1", "webSocketDebuggerUrl": "ws://127.0.0.1/BG1"})
        webui.cdp.new_tab = lambda port, url: (_ for _ in ()).throw(
            AssertionError("额度刷新不应建前台标签"))
        webui.cdp.close_tab = lambda port, tid: (
            events.append(("close_tab", tid)) or True)
        webui.cdp.CDPClient = FakeClient
        try:
            with self.assertRaises(RuntimeError):
                self.ui.quota_refresh(p)
        finally:
            (webui.cdp.is_alive, webui.cdp.new_background_tab,
             webui.cdp.new_tab, webui.cdp.close_tab,
             webui.cdp.CDPClient) = orig
        self.assertIn(("bg_tab", "https://muse.ai/"), events)
        self.assertIn(("close_tab", "BG1"), events)
        self.assertNotIn(p["id"], self.ui._quota_inflight)

    def test_quota_reuses_existing_muse_tab(self):
        # 已有 muse.ai 标签：只读正文/同源接口直读，不开新标签不点击
        d = self.ui.act_create({"name": "A", "platform": "Muse"})
        p = self.ui.store.profiles[0]
        p["quota_api_path"] = "/api/usage"
        self.ui.running[p["id"]] = 19222
        scripts = []
        class FakeClient:
            def __init__(self, ws): pass
            def evaluate(self, expr, timeout=10):
                scripts.append(expr)
                if "innerText" in expr:
                    return {"usage_text": None}
                return {"status": 200,
                        "body": '{"usedPercent": 25, "resetAt": "2026-01-06"}'}
            def close(self): pass
        orig = (webui.cdp.is_alive, webui.cdp.muse_tabs,
                webui.cdp.new_background_tab, webui.cdp.CDPClient)
        webui.cdp.is_alive = lambda port: True
        webui.cdp.muse_tabs = lambda port: [
            {"id": "T1", "url": "https://muse.ai/chat",
             "webSocketDebuggerUrl": "ws://127.0.0.1/T1"}]
        webui.cdp.new_background_tab = lambda port, url: (_ for _ in ()).throw(
            AssertionError("有可用标签时不应开新标签"))
        webui.cdp.CDPClient = FakeClient
        try:
            parsed = self.ui.quota_refresh(p)
        finally:
            (webui.cdp.is_alive, webui.cdp.muse_tabs,
             webui.cdp.new_background_tab, webui.cdp.CDPClient) = orig
        self.assertEqual(parsed["used_percent"], 25)
        self.assertEqual(parsed["remaining_percent"], 75)
        self.assertTrue(any("/api/usage" in x for x in scripts))
        self.assertFalse(any(".click()" in x for x in scripts))

    def test_quota_auto_no_tab_skips_without_new_tab(self):
        # 自动刷新静默轻量：无已有标签跳过，绝不开新标签占内存
        d = self.ui.act_create({"name": "A", "platform": "Muse"})
        p = self.ui.store.profiles[0]
        self.ui.running[p["id"]] = 19222
        orig = (webui.cdp.is_alive, webui.cdp.muse_tabs,
                webui.cdp.new_background_tab)
        webui.cdp.is_alive = lambda port: True
        webui.cdp.muse_tabs = lambda port: []
        webui.cdp.new_background_tab = lambda port, url: (_ for _ in ()).throw(
            AssertionError("自动刷新不应开新标签"))
        try:
            with self.assertRaises(ValueError):
                self.ui.quota_refresh(p, allow_background=False)
        finally:
            (webui.cdp.is_alive, webui.cdp.muse_tabs,
             webui.cdp.new_background_tab) = orig

    def test_quota_failure_throttled_and_staggered(self):
        # 回归：刷新失败不更新 quota_updated_at，旧逻辑每分钟重试开标签。
        now = 10**12
        self.ui._quota_epoch = now - 10 * 60 * 1000
        for name in ("A", "B"):
            self.ui.act_create({"name": name, "platform": "Muse"})
        for p in self.ui.store.profiles:
            self.ui.running[p["id"]] = 19222
            p["quota_updated_at"] = now - 60 * 60 * 1000
            p["quota_fetch_failed_at"] = now - 60 * 1000  # 1 分钟前刚失败
        self.assertEqual(self.ui._quota_targets(now), [])
        # 失败满 10 分钟+错峰后才再试
        later = now + 16 * 60 * 1000
        self.assertEqual(len(self.ui._quota_targets(later)), 2)
        # 尝试时间同样节流（手动刷新后不立刻自动刷）
        for p in self.ui.store.profiles:
            p["quota_fetch_failed_at"] = 0
            self.ui._quota_last_attempt[p["id"]] = later
        self.assertEqual(self.ui._quota_targets(later + 60 * 1000), [])
        # 从未刷过：启动后错峰，epoch 时刻不同时到期（除非偏移为 0）
        for p in self.ui.store.profiles:
            p["quota_updated_at"] = 0
        self.ui._quota_last_attempt.clear()
        self.ui._quota_epoch = now
        due_at_epoch = self.ui._quota_targets(now)
        self.assertLessEqual(len(due_at_epoch), 1)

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
                    "github.com/HuaienYao/Persona", "update_check",
                    "openApprovalSettings", "updateAccountGrid",
                    "toggle_auto_approve", "Muse 自动审批"):
            self.assertIn(key, webui.HTML)

    def test_auto_approve_settings_toggle_and_poll(self):
        muse = self.ui.act_create({"name": "Muse-01", "platform": "Muse"})
        gem = self.ui.act_create({"name": "Gem-01", "platform": "Gemini"})
        st = self.ui.state()
        self.assertFalse(st["approval"]["auto_enabled"])
        self.assertFalse(st["profiles"][0]["effective_auto_approve"])

        # 全局开启后，Muse 自动生效，Gemini 不自动生效
        self.ui.act_toggle_auto_approve({})
        st = self.ui.state()
        self.assertTrue(st["approval"]["auto_enabled"])
        by_id = {p["id"]: p for p in st["profiles"]}
        self.assertTrue(by_id[muse["id"]]["effective_auto_approve"])
        self.assertFalse(by_id[gem["id"]]["effective_auto_approve"])

        # 单账号覆盖：Muse 显式关、自定义/Gemini 显式开
        self.ui.act_toggle_auto_approve({"id": muse["id"], "mode": "off"})
        self.ui.act_toggle_auto_approve({"id": gem["id"], "mode": "on"})
        by_id = {p["id"]: p for p in self.ui.state()["profiles"]}
        self.assertFalse(by_id[muse["id"]]["effective_auto_approve"])
        self.assertTrue(by_id[gem["id"]]["effective_auto_approve"])

        # 恢复 Muse 跟随全局并模拟一次 CDP 轮询自动点击允许
        self.ui.act_toggle_auto_approve({"id": muse["id"], "mode": ""})
        self.ui.running[muse["id"]] = 19222
        clicked_coords = []

        class FakeClient:
            def __init__(self, ws_url):
                self.ws_url = ws_url

            def evaluate(self, expr, timeout=5):
                return {"action": "click", "label": "Allow",
                        "x": 320, "y": 480, "host": "muse.ai"}

            def close(self):
                pass

        orig_alive = webui.cdp.is_alive
        orig_targets = webui.cdp.page_targets
        orig_client = webui.cdp.CDPClient
        orig_click = webui.cdp.dispatch_trusted_click
        webui.cdp.is_alive = lambda port: True
        webui.cdp.page_targets = lambda port: [
            {"id": "T1", "webSocketDebuggerUrl": "ws://127.0.0.1/T1"}]
        webui.cdp.CDPClient = FakeClient
        webui.cdp.dispatch_trusted_click = lambda c, x, y, timeout=5: (
            clicked_coords.append((x, y)) or True)
        try:
            self.ui._poll_approval_once()
        finally:
            webui.cdp.is_alive = orig_alive
            webui.cdp.page_targets = orig_targets
            webui.cdp.CDPClient = orig_client
            webui.cdp.dispatch_trusted_click = orig_click

        self.assertEqual(clicked_coords, [(320, 480)])
        st = self.ui.state()
        self.assertEqual(st["approval"]["total_auto_approved"], 1)
        self.assertEqual(st["approval"]["history"][0]["label"], "Allow")
        self.assertEqual(st["approval"]["history"][0]["name"], "Muse-01")
        # 清空记录
        self.ui.act_approval_settings({"clear_history": True,
                                       "keywords": "允许,Allow"})
        st = self.ui.state()
        self.assertEqual(st["approval"]["total_auto_approved"], 0)
        self.assertEqual(st["approval"]["keywords"], "允许,Allow")


if __name__ == "__main__":
    unittest.main()

class CloudPullAndroidPayloadTest(unittest.TestCase):
    """回归：手机端上传后电脑 Web UI 下载合并曾报
    too many values to unpack (expected 4)——带代理池时
    pull_and_merge 返回 5 元组，act_cloud_pull 曾按 4 个解包。"""

    def test_act_cloud_pull_android_upload(self):
        import base64
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        from test_cloudsync import MockWorker, make_profile
        import cloudsync
        import syncformat
        sync_id, password = "my-sync-id", "secret-pw"
        with MockWorker() as worker:
            # 模拟手机端上传：app=android 明文加密后 base64 作 blob
            plain = syncformat.build_export(
                [make_profile("手机账号",
                              "aaaaaaaa-0000-0000-0000-000000000001")],
                app="android", groups=[],
                proxy_pool={"nodes": [], "subscriptions": []})
            blob = base64.b64encode(
                syncformat.encrypt_text(plain, password)
                .encode("utf-8")).decode()
            token = cloudsync.derive_token(sync_id, password)
            status, _ = cloudsync._request(
                "PUT", f"{worker.url}/v1/sync/{sync_id}", token=token,
                body={"blob": blob, "updatedAt": 123456,
                      "device": "android"})
            self.assertEqual(status, 200)

            tmp = tempfile.TemporaryDirectory()
            self.addCleanup(tmp.cleanup)
            ui = webui.WebUI(app, data_root=tmp.name)
            r = ui.act_cloud_pull({"worker_url": worker.url,
                                   "sync_id": sync_id,
                                   "password": password})
            self.assertIn("新增 1", r["msg"])
            names = [p["name"] for p in ui.state()["profiles"]]
            self.assertEqual(names, ["手机账号"])
            # 准实时轮询：开启自动同步后，云端无新版不下载；
            # 手机再上传新版后一轮轮询即合并进来
            import cloudsync as cs
            cfg = cs.load_config(tmp.name)
            cfg["auto"] = True
            cs.save_config(tmp.name, cfg)
            self.assertFalse(ui._cloud_poll_once())  # 已是最新
            plain2 = syncformat.build_export(
                [make_profile("手机账号",
                              "aaaaaaaa-0000-0000-0000-000000000001",
                              updated_at=999),
                 make_profile("新账号",
                              "bbbbbbbb-0000-0000-0000-000000000002")],
                app="android", groups=[],
                proxy_pool={"nodes": [], "subscriptions": []})
            blob2 = base64.b64encode(
                syncformat.encrypt_text(plain2, password)
                .encode("utf-8")).decode()
            status, _ = cs._request(
                "PUT", f"{worker.url}/v1/sync/{sync_id}", token=token,
                body={"blob": blob2, "updatedAt": 223456,
                      "device": "android"})
            self.assertEqual(status, 200)
            self.assertTrue(ui._cloud_poll_once())
            names = sorted(p["name"] for p in ui.state()["profiles"])
            self.assertEqual(names, ["手机账号", "新账号"])
            self.assertFalse(ui._cloud_poll_once())  # 合并后不再重复拉
            # 远端无数据时不报错、如实提示（放最后：会改配置里的 sync_id）
            r2 = ui.act_cloud_pull({"worker_url": worker.url,
                                    "sync_id": "other-sync-id",
                                    "password": password})
            self.assertIn("远端暂无数据", r2["msg"])


class LaunchSplashTest(unittest.TestCase):
    def test_splash_markup_and_guards(self):
        html = webui.HTML
        self.assertIn('id="splash"', html)
        self.assertIn("prefers-reduced-motion", html)
        self.assertIn('addEventListener("click",finish)', html)
        self.assertIn('addEventListener("keydown",finish', html)
        self.assertIn("setTimeout(finish,1600)", html)
        self.assertIn("千人千面", html)
