import base64
import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import aesgcm  # noqa: E402
import app  # noqa: E402
import nodeparse  # noqa: E402
import singboxcore  # noqa: E402
import syncformat  # noqa: E402

CROSS_DIR = (Path(__file__).resolve().parent.parent.parent
             / "android-fingerprint-browser" / "tests" / "cross-sample")


class AesGcmTest(unittest.TestCase):
    def test_known_vector_empty(self):
        ct = aesgcm.aes_gcm_encrypt(bytes(32), bytes(12), b"")
        self.assertEqual(ct.hex(), "530f8afbc74536b9a963b4f1c4cb738b")

    def test_roundtrip_and_tamper(self):
        key, iv = bytes(range(32)), bytes(range(12))
        data = aesgcm.aes_gcm_encrypt(key, iv, "你好 sync".encode())
        self.assertEqual(aesgcm.aes_gcm_decrypt(key, iv, data).decode(), "你好 sync")
        bad = bytes([data[0] ^ 1]) + data[1:]
        with self.assertRaises(ValueError):
            aesgcm.aes_gcm_decrypt(key, iv, bad)


class CrossLanguageTest(unittest.TestCase):
    def test_decrypt_java_sample(self):
        sample = CROSS_DIR / "java-sample.fbrowser"
        if not sample.exists():
            self.skipTest("java sample not generated yet (run android tests first)")
        plain = syncformat.decrypt_text(sample.read_text(encoding="utf-8"),
                                        "cross-test-pw")
        envs = syncformat.parse_export(plain)
        self.assertEqual(envs[0]["name"], "跨端样本")
        self.assertEqual(envs[0]["proxy"]["type"], "socks5")
        with self.assertRaises(ValueError):
            syncformat.decrypt_text(sample.read_text(encoding="utf-8"), "wrong")

    def test_write_python_sample_for_java(self):
        profile = {
            "id": "abc123abc123", "uuid": "11111111-2222-3333-4444-555555555555",
            "name": "Python样本", "notes": "", "created_at_ms": 1,
            "updated_at": 2, "proxy": None,
            "proxy_node": "vless://u@example.com:443?security=tls&sni=example.com",
            "start_url": "https://example.com", "bookmarks": [],
            "visited_domains": ["example.com"],
            "fingerprint": app.make_fingerprint("windows", "jp", seed="0123456789abcdef"),
        }
        plain = syncformat.build_export([profile], include_cookies=False)
        enc = syncformat.encrypt_text(plain, "cross-test-pw")
        CROSS_DIR.mkdir(parents=True, exist_ok=True)
        (CROSS_DIR / "python-sample.fbrowser").write_text(enc, encoding="utf-8")
        # and it decrypts back here
        envs = syncformat.parse_export(syncformat.decrypt_text(enc, "cross-test-pw"))
        self.assertEqual(envs[0]["proxy"]["type"], "node")


class NodeParseTest(unittest.TestCase):
    def test_vless_reality(self):
        o = nodeparse.parse_link(
            "vless://uuid@a.com:443?security=reality&pbk=KEY&sid=ab&sni=www.microsoft.com"
            "&flow=xtls-rprx-vision")
        self.assertEqual(o["tls"]["reality"]["public_key"], "KEY")
        self.assertEqual(o["flow"], "xtls-rprx-vision")

    def test_vmess_ws(self):
        v = {"add": "vm.com", "port": "443", "id": "u", "net": "ws",
             "host": "vm.com", "path": "/p", "tls": "tls", "sni": "vm.com"}
        link = "vmess://" + base64.b64encode(json.dumps(v).encode()).decode()
        o = nodeparse.parse_link(link)
        self.assertEqual(o["transport"]["path"], "/p")

    def test_ss_hy2_tuic_anytls_trojan(self):
        user = base64.urlsafe_b64encode(b"aes-256-gcm:pw").decode().rstrip("=")
        self.assertEqual(nodeparse.parse_link(f"ss://{user}@s.com:8388")["method"],
                         "aes-256-gcm")
        self.assertEqual(nodeparse.parse_link(
            "hysteria2://pw@h.com:443?sni=h.com&obfs=salamander&obfs-password=x"
        )["obfs"]["type"], "salamander")
        self.assertEqual(nodeparse.parse_link(
            "tuic://u:p@t.com:443?alpn=h3")["uuid"], "u")
        self.assertEqual(nodeparse.parse_link(
            "anytls://pw@a.com:443?sni=a.com")["type"], "anytls")
        self.assertEqual(nodeparse.parse_link(
            "trojan://pw@t.com:443?sni=t.com")["password"], "pw")

    def test_build_config(self):
        cfg = nodeparse.build_config(nodeparse.parse_link("socks5://u:p@1.2.3.4:1080"), 2080)
        self.assertEqual(cfg["inbounds"][0]["listen"], "127.0.0.1")
        self.assertEqual(cfg["dns"]["final"], "remote")
        self.assertFalse(cfg["experimental"]["cache_file"]["enabled"])


class SyncMergeTest(unittest.TestCase):
    def _profile(self, name, uuid_):
        return {"id": uuid_[:12], "uuid": uuid_, "name": name, "notes": "",
                "created_at_ms": 1, "updated_at": 100, "proxy": None,
                "proxy_node": "", "start_url": "", "bookmarks": [],
                "visited_domains": [],
                "fingerprint": app.make_fingerprint(seed="a" * 16)}

    def test_roundtrip_identity_and_seed(self):
        p = self._profile("甲", "aaaaaaaa-0000-0000-0000-000000000001")
        env = syncformat.profile_to_sync_env(p)
        back = syncformat.sync_env_to_profile(env)
        self.assertEqual(back["uuid"], p["uuid"])
        self.assertEqual(back["sync_seed"], env["seed"])
        self.assertEqual(back["fingerprint"]["user_agent"],
                         p["fingerprint"]["user_agent"])
        self.assertEqual(back["fingerprint"]["canvas_noise"],
                         env["seed"] & 0xFFFFFFFF)

    def test_android_env_import(self):
        env = {
            "uuid": "bbbbbbbb-0000-0000-0000-000000000002", "name": "手机环境",
            "note": "", "seed": 123456789, "createdAt": 1, "updatedAt": 5,
            "identity": {"brand": "Google", "model": "Pixel 8",
                         "androidVersion": "14", "chromeVersion": "131.0.6778.135",
                         "userAgent": "Mozilla/5.0 (Linux; Android 14; Pixel 8) "
                                      "AppleWebKit/537.36 Chrome/131.0.6778.135 Mobile Safari/537.36",
                         "language": "ja-JP", "languages": "ja-JP,ja",
                         "timezone": "Asia/Tokyo", "screenWidth": 412,
                         "screenHeight": 915, "dpr": 2.625,
                         "hardwareConcurrency": 8, "deviceMemory": 8,
                         "webglVendor": "Google Inc. (ARM)",
                         "webglRenderer": "ANGLE (ARM, Mali-G715)",
                         "maxTouchPoints": 5},
            "proxy": {"type": "node", "host": "", "port": 0, "user": "",
                      "pass": "", "link": "vless://u@a.com:443?security=tls"},
            "lastUrl": "https://example.com", "bookmarks": [],
            "visitedDomains": ["example.com"],
            "cookies": [{"url": "https://example.com/", "cookie": "sid=xyz"}],
        }
        prof = syncformat.sync_env_to_profile(env)
        self.assertEqual(prof["fingerprint"]["os"], "android")
        self.assertTrue(prof["fingerprint"]["mobile"])
        self.assertEqual(prof["fingerprint"]["model"], "Pixel 8")
        self.assertEqual(prof["proxy_node"], "vless://u@a.com:443?security=tls")
        self.assertEqual(prof["pending_cookies"][0]["cookie"], "sid=xyz")
        # export back preserves identity exactly
        env2 = syncformat.profile_to_sync_env(prof)
        self.assertEqual(env2["identity"]["model"], "Pixel 8")
        self.assertEqual(env2["seed"], 123456789)

    def test_merge_policies(self):
        local = [self._profile("甲", "aaaaaaaa-0000-0000-0000-000000000001")]
        incoming = [syncformat.profile_to_sync_env(
            self._profile("甲-新", "aaaaaaaa-0000-0000-0000-000000000001")),
            syncformat.profile_to_sync_env(
                self._profile("乙", "cccccccc-0000-0000-0000-000000000003"))]
        incoming[0]["updatedAt"] = 999
        pv = syncformat.preview(local, incoming)
        self.assertEqual((pv["new"], pv["conflict"], pv["import_newer"]), (1, 1, 1))
        merged, stats = syncformat.merge(local, incoming, "keep")
        self.assertEqual((len(merged), stats["kept"], stats["added"]), (2, 1, 1))
        merged, stats = syncformat.merge(local, incoming, "overwrite")
        self.assertEqual(merged[0]["name"], "甲-新")
        merged, stats = syncformat.merge(local, incoming, "copy")
        self.assertEqual(len(merged), 3)
        self.assertNotEqual(merged[1]["uuid"], local[0]["uuid"])


class PlatformTest(unittest.TestCase):
    def test_singbox_asset_selection(self):
        self.assertEqual(singboxcore.platform_asset("Windows", "AMD64")[2],
                         "sing-box-{version}-windows-amd64.zip")
        self.assertEqual(singboxcore.platform_asset("Darwin", "arm64")[2],
                         "sing-box-{version}-darwin-arm64.tar.gz")
        self.assertEqual(singboxcore.platform_asset("Darwin", "x86_64")[2],
                         "sing-box-{version}-darwin-amd64.tar.gz")
        self.assertEqual(singboxcore.core_filename("Windows"), "sing-box.exe")
        self.assertEqual(singboxcore.core_filename("Darwin"), "sing-box")

    def test_browser_candidates(self):
        win = app.browser_candidates("win32", {"ProgramFiles": r"C:\Program Files",
                                               "LocalAppData": r"C:\Users\x\AppData\Local"})
        self.assertTrue(any(c.endswith(r"Google\Chrome\Application\chrome.exe")
                            for c in win))
        mac = app.browser_candidates("darwin", {})
        self.assertIn("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", mac)
        self.assertTrue(any("Microsoft Edge" in c for c in mac))

    def test_launch_command_node_local_socks(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("node-env", "jp", "windows",
                             "vless://u@a.com:443?security=tls&sni=a.com")
            self.assertEqual(p["proxy_node"],
                             "vless://u@a.com:443?security=tls&sni=a.com")
            self.assertTrue(app.needs_singbox(p))
            fake = Path(tmp) / "chrome"
            fake.write_text("")
            cmd, env = app.launch_command(store, p, str(fake),
                                          local_socks_port=2080)
            self.assertIn("--proxy-server=socks5://127.0.0.1:2080", cmd)
            self.assertEqual(env["TZ"], "Asia/Tokyo")
            # extension must not override proxy when core is used
            bg = (store.extension_dir(p) / "background.js").read_text()
            self.assertIn("const PROXY = null;", bg)

    def test_needs_singbox_cases(self):
        self.assertFalse(app.needs_singbox({"proxy": None, "proxy_node": ""}))
        self.assertFalse(app.needs_singbox(
            {"proxy": {"scheme": "socks5", "username": ""}, "proxy_node": ""}))
        self.assertTrue(app.needs_singbox(
            {"proxy": {"scheme": "socks5", "username": "u"}, "proxy_node": ""}))
        self.assertTrue(app.needs_singbox(
            {"proxy": {"scheme": "https", "username": ""}, "proxy_node": ""}))


if __name__ == "__main__":
    unittest.main()
