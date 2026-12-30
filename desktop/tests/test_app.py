import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import app  # noqa: E402


class FingerprintTest(unittest.TestCase):
    def test_same_seed_same_fingerprint(self):
        a = app.make_fingerprint("windows", "us-east", seed="abc")
        b = app.make_fingerprint("windows", "us-east", seed="abc")
        self.assertEqual(a, b)

    def test_region_consistency(self):
        fp = app.make_fingerprint("windows", "jp", seed="x")
        self.assertEqual(fp["language"], "ja-JP")
        self.assertEqual(fp["timezone"], "Asia/Tokyo")
        self.assertIn("Windows NT 10.0", fp["user_agent"])
        self.assertEqual(fp["platform"], "Win32")

    def test_macos_consistency(self):
        fp = app.make_fingerprint("macos", "us-west", seed="y")
        self.assertIn("Macintosh", fp["user_agent"])
        self.assertEqual(fp["platform"], "MacIntel")
        self.assertIn("Apple", fp["webgl_renderer"])

    def test_device_memory_capped(self):
        for seed in range(50):
            fp = app.make_fingerprint(seed=str(seed))
            self.assertIn(fp["device_memory"], (4, 8))


class TimezoneScriptTest(unittest.TestCase):
    """v0.2.1: CONTENT_JS 时区伪装完整性（与安卓端同一脚本块）。"""

    def test_tz_patches_present(self):
        js = app.CONTENT_JS
        for needle in [
            "function DateTimeFormat()",          # Intl 构造器 patch
            "opts.timeZone=TZ",                    # 未显式传时区时注入环境时区
            "locales=LANG",                        # 未显式传语言时注入环境语言
            "DateTimeFormat.prototype=OrigDTF.prototype",
            "supportedLocalesOf",
            "offsetMinAt",                         # 夏令时感知偏移
            "DP.getTimezoneOffset",
            "DP.toString=mark(function toString()",
            "DP.toDateString",
            "DP.toTimeString",
            "DP.toLocaleString",
            "DP.toLocaleDateString",
            "DP.toLocaleTimeString",
            "gmtStr",                              # GMT+0900 格式
            "getFullYear:'y'", "getHours:'h'",     # 本地 getters
            "DP.setHours", "DP.setFullYear",       # 本地 setters
            "wallToUtc",                           # DST gap/overlap 处理
            "[native code]",                       # native toString 外观
            "CFG.tz = CFG.timezone",
            "CFG.lang = CFG.language",
        ]:
            self.assertIn(needle, js, needle)


class ChromeAlignTest(unittest.TestCase):
    """v0.2.1: Chrome 版本对齐本机浏览器（Sec-CH-UA 请求头改不了）。"""

    def test_major_and_validation(self):
        self.assertEqual(app.chrome_major_of("130.0.6723.103"), 130)
        self.assertIsNone(app.chrome_major_of("abc"))
        self.assertTrue(app.is_valid_chrome_version("143.0.7499.34"))
        self.assertFalse(app.is_valid_chrome_version("143"))
        self.assertFalse(app.is_valid_chrome_version(""))

    def test_make_fingerprint_exact_version(self):
        fp = app.make_fingerprint("windows", "jp", seed="x",
                                  chrome_version="143.0.7499.34")
        self.assertEqual(fp["chrome_major"], 143)
        self.assertEqual(fp["chrome_version"], "143.0.7499.34")
        self.assertIn("Chrome/143.0.7499.34", fp["user_agent"])

    def test_custom_chrome_version_moves_ua_and_major(self):
        with tempfile.TemporaryDirectory() as td:
            store = app.Store(td)
            p = store.create("对齐", "jp", "windows", chrome_major=130)
            self.assertEqual(p["fingerprint"]["chrome_major"], 130)
            old, new = app.align_profile_chrome(p, version="143.0.7499.34")
            self.assertEqual((old, new), (130, "143.0.7499.34"))
            fp = p["fingerprint"]
            self.assertEqual(fp["chrome_major"], 143)
            self.assertIn("Chrome/143.0.7499.34", fp["user_agent"])
            self.assertNotIn("Chrome/130", fp["user_agent"])

    def test_detect_windows_version_dir(self):
        with tempfile.TemporaryDirectory() as td:
            app_dir = Path(td) / "Application"
            (app_dir / "142.0.7444.60").mkdir(parents=True)
            (app_dir / "143.0.7499.34").mkdir()
            exe = app_dir / "chrome.exe"
            exe.write_text("")
            self.assertEqual(
                app.detect_browser_version(str(exe), system="win32"),
                "143.0.7499.34")

    def test_detect_missing_browser(self):
        self.assertIsNone(app.detect_browser_version(
            "/nonexistent/chrome", system="win32"))


class ProxyTest(unittest.TestCase):
    def test_url_with_auth(self):
        p = app.parse_proxy("http://user:p%40ss@1.2.3.4:8080")
        self.assertEqual(p, {"scheme": "http", "host": "1.2.3.4", "port": 8080,
                             "username": "user", "password": "p@ss"})

    def test_socks5(self):
        p = app.parse_proxy("socks5://1.2.3.4:1080")
        self.assertEqual(p["scheme"], "socks5")
        self.assertEqual(p["port"], 1080)

    def test_host_port_user_pass(self):
        p = app.parse_proxy("1.2.3.4:8080:user:pass")
        self.assertEqual(p["username"], "user")
        self.assertEqual(p["scheme"], "http")

    def test_empty_and_bad(self):
        self.assertIsNone(app.parse_proxy(""))
        with self.assertRaises(ValueError):
            app.parse_proxy("not-a-proxy")
        with self.assertRaises(ValueError):
            app.parse_proxy("ftp://1.2.3.4:21")


class StoreTest(unittest.TestCase):
    def test_create_persist_delete(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("账号1", "us-east", "windows",
                             "http://u:p@1.2.3.4:8080", "https://example.com")
            self.assertEqual(store.get(p["id"])["name"], "账号1")
            self.assertEqual(store.get("账号1")["id"], p["id"])
            # 重新加载后还在
            store2 = app.Store(tmp)
            self.assertEqual(len(store2.profiles), 1)
            with self.assertRaises(ValueError):
                store2.create("账号1")
            store2.delete(p["id"])
            self.assertEqual(len(app.Store(tmp).profiles), 0)

    def test_extension_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("env1", "jp", "macos", "socks5://1.2.3.4:1080")
            ext = app.build_extension(store, p)
            manifest = json.loads((ext / "manifest.json").read_text())
            self.assertEqual(manifest["manifest_version"], 3)
            self.assertEqual(manifest["content_scripts"][0]["world"], "MAIN")
            content = (ext / "content.js").read_text()
            self.assertIn("Asia/Tokyo", content)
            self.assertIn("ja-JP", content)
            background = (ext / "background.js").read_text()
            self.assertIn("1.2.3.4", background)

    def test_launch_command_isolated(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p1 = store.create("a", "us-east", "windows",
                              "http://1.2.3.4:8080")
            p2 = store.create("b", "jp", "windows", "http://5.6.7.8:8080")
            fake_browser = Path(tmp) / "chrome"
            fake_browser.write_text("")
            cmd1, env1 = app.launch_command(store, p1, str(fake_browser))
            cmd2, env2 = app.launch_command(store, p2, str(fake_browser))
            joined1, joined2 = " ".join(cmd1), " ".join(cmd2)
            self.assertIn(p1["id"], joined1)
            self.assertIn(p2["id"], joined2)
            self.assertIn("--proxy-server=http://1.2.3.4:8080", joined1)
            self.assertIn("--proxy-server=http://5.6.7.8:8080", joined2)
            self.assertIn("disable_non_proxied_udp", joined1)
            self.assertEqual(env1["TZ"], "America/New_York")
            self.assertEqual(env2["TZ"], "Asia/Tokyo")
            self.assertNotEqual(p1["fingerprint"]["seed"],
                                p2["fingerprint"]["seed"])


if __name__ == "__main__":
    unittest.main()
