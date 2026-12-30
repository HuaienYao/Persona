import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import app  # noqa: E402
import syncformat  # noqa: E402


class RegionPresetTest(unittest.TestCase):
    def test_all_presets_aligned(self):
        for r in app.REGIONS:
            fp = app.make_fingerprint("windows", "us-east", seed="x")
            app.apply_region_preset(fp, r["id"])
            self.assertEqual(fp["timezone"], r["timezone"])
            self.assertEqual(fp["language"], r["language"])
            self.assertEqual(fp["languages"], r["languages"])
            self.assertTrue(app.is_valid_timezone(fp["timezone"]))
            self.assertIsNone(
                app.consistency_warning(fp["language"], fp["timezone"]))

    def test_required_presets_exist(self):
        tz = {r["timezone"] for r in app.REGIONS}
        for required in ("America/New_York", "America/Chicago",
                         "America/Los_Angeles", "Asia/Tokyo",
                         "Asia/Singapore", "Asia/Hong_Kong", "Asia/Taipei",
                         "Asia/Shanghai", "Europe/London", "Europe/Berlin",
                         "Australia/Sydney"):
            self.assertIn(required, tz)

    def test_region_preset_keeps_device_and_seed(self):
        fp = app.make_fingerprint("windows", "us-east", seed="keepme")
        seed, ua = fp["seed"], fp["user_agent"]
        app.apply_region_preset(fp, "jp")
        self.assertEqual(fp["seed"], seed)
        self.assertEqual(fp["user_agent"], ua)
        self.assertEqual(fp["timezone"], "Asia/Tokyo")


class ValidationTest(unittest.TestCase):
    def test_timezone_validation(self):
        self.assertTrue(app.is_valid_timezone("Asia/Tokyo"))
        self.assertTrue(app.is_valid_timezone("UTC"))
        self.assertFalse(app.is_valid_timezone("Tokyo/Asia"))
        self.assertFalse(app.is_valid_timezone(""))
        self.assertFalse(app.is_valid_timezone("+09:00"))

    def test_language_validation_and_generation(self):
        self.assertTrue(app.is_valid_language("ja-JP"))
        self.assertTrue(app.is_valid_language("zh-Hant-TW"))
        self.assertFalse(app.is_valid_language("ja_JP!"))
        self.assertEqual(app.languages_for("ja-JP"),
                         ["ja-JP", "ja", "en-US", "en"])
        self.assertEqual(app.languages_for("zh-CN"), ["zh-CN", "zh"])
        self.assertEqual(app.languages_for("fr-FR"),
                         ["fr-FR", "fr", "en-US", "en"])

    def test_consistency_warning(self):
        self.assertIsNotNone(
            app.consistency_warning("ja-JP", "America/New_York"))
        self.assertIsNone(app.consistency_warning("ja-JP", "Asia/Tokyo"))
        self.assertIsNone(
            app.consistency_warning("en-US", "America/Chicago"))
        self.assertIsNotNone(
            app.consistency_warning("zh-HK", "Asia/Taipei"))


class DeviceTemplateTest(unittest.TestCase):
    def test_templates_apply_as_set(self):
        for i, d in enumerate(app.DEVICE_TEMPLATES):
            fp = app.make_fingerprint("windows", "jp", seed="d")
            app.apply_device_template(fp, i)
            self.assertEqual(fp["model"], d["model"])
            self.assertEqual(fp["brand"], d["brand"])
            self.assertEqual(fp["screen_width"], d["screen_width"])
            self.assertEqual(fp["pixel_ratio"], d["dpr"])
            self.assertEqual(fp["webgl_renderer"], d["webgl_renderer"])
            self.assertIn(d["model"], fp["user_agent"])
            self.assertNotIn("PJA110", fp["model"])
            self.assertNotIn("Ace 2", fp["model"])
            # 地区不被机型模板动掉
            self.assertEqual(fp["timezone"], "Asia/Tokyo")

    def test_template_labels_match_android_count(self):
        self.assertEqual(len(app.device_template_labels()), 12)


class CustomIdentitySyncTest(unittest.TestCase):
    def test_custom_values_roundtrip_through_sync(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("自定义", "us-east", "windows")
            fp = p["fingerprint"]
            app.apply_region_preset(fp, "jp")
            app.apply_device_template(fp, 0)  # Pixel 8
            warning = app.apply_custom_identity(p, {
                "timezone": "Asia/Tokyo", "language": "ja-JP",
                "languages": app.languages_for("ja-JP"),
                "brand": fp["brand"], "model": fp["model"],
                "android_version": "14", "user_agent": fp["user_agent"],
                "screen_width": 400, "screen_height": 900, "dpr": 2.5,
                "hardware_concurrency": 6, "device_memory": 4,
                "webgl_vendor": fp["webgl_vendor"],
                "webgl_renderer": "ANGLE (Custom, Test GPU, OpenGL ES 3.2)",
                "seed": 1234567890123,
            })
            self.assertIsNone(warning)
            plain = syncformat.build_export([p], include_cookies=False)
            env = syncformat.parse_export(plain)[0]
            self.assertEqual(env["seed"], 1234567890123)
            ident = env["identity"]
            self.assertEqual(ident["timezone"], "Asia/Tokyo")
            self.assertEqual(ident["language"], "ja-JP")
            self.assertEqual(ident["languages"], "ja-JP,ja,en-US,en")
            self.assertEqual(ident["model"], "Pixel 8")
            self.assertEqual(ident["brand"], "Google")
            self.assertEqual(ident["screenWidth"], 400)
            self.assertEqual(ident["dpr"], 2.5)
            self.assertEqual(ident["hardwareConcurrency"], 6)
            self.assertEqual(ident["deviceMemory"], 4)
            self.assertIn("Test GPU", ident["webglRenderer"])
            # 导回桌面端后仍是同一套
            back = syncformat.sync_env_to_profile(env)
            self.assertEqual(back["fingerprint"]["timezone"], "Asia/Tokyo")
            self.assertEqual(back["fingerprint"]["model"], "Pixel 8")
            self.assertEqual(back["sync_seed"], 1234567890123)

    def test_custom_edit_updates_sync_identity_not_stale(self):
        # 模拟安卓导入的环境（带 sync_identity），改时区后导出不能是旧值
        env = {
            "uuid": "11111111-2222-3333-4444-555555555555",
            "name": "安卓环境", "note": "", "seed": 42,
            "createdAt": 1, "updatedAt": 1,
            "identity": {
                "brand": "Google", "model": "Pixel 8",
                "androidVersion": "14", "chromeVersion": "131.0.6778.135",
                "userAgent": app.build_android_ua("Pixel 8"),
                "language": "en-US", "languages": "en-US,en",
                "timezone": "America/New_York", "screenWidth": 412,
                "screenHeight": 915, "dpr": 2.625,
                "hardwareConcurrency": 8, "deviceMemory": 8,
                "webglVendor": "Google Inc. (ARM)",
                "webglRenderer": "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)",
                "maxTouchPoints": 5,
            },
            "proxy": {"type": "none", "host": "", "port": 0,
                      "user": "", "pass": "", "link": ""},
            "lastUrl": "", "bookmarks": [], "visitedDomains": [],
        }
        p = syncformat.sync_env_to_profile(env)
        old_updated = p["updated_at"]
        app.apply_custom_identity(p, {
            "timezone": "Asia/Tokyo", "language": "ja-JP"})
        self.assertGreaterEqual(p["updated_at"], old_updated)
        out = syncformat.profile_to_sync_env(p, include_cookies=False)
        self.assertEqual(out["identity"]["timezone"], "Asia/Tokyo")
        self.assertEqual(out["identity"]["language"], "ja-JP")
        self.assertEqual(out["identity"]["languages"], "ja-JP,ja,en-US,en")
        self.assertEqual(out["identity"]["model"], "Pixel 8")

    def test_invalid_custom_rejected_without_mutation(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = app.Store(tmp)
            p = store.create("校验", "us-east", "windows")
            before = dict(p["fingerprint"])
            with self.assertRaises(ValueError):
                app.apply_custom_identity(p, {"timezone": "Tokyo/Asia"})
            with self.assertRaises(ValueError):
                app.apply_custom_identity(p, {"language": "ja_JP!"})
            with self.assertRaises(ValueError):
                app.apply_custom_identity(p, {"screen_width": 10})
            with self.assertRaises(ValueError):
                app.apply_custom_identity(p, {"seed": "not-a-number"})
            self.assertEqual(p["fingerprint"], before)

    def test_cli_custom(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(app.cli(["--data-dir", tmp, "create", "cli环境"]), 0)
            self.assertEqual(app.cli([
                "--data-dir", tmp, "custom", "cli环境",
                "--region", "jp", "--device", "Pixel 8",
                "--screen", "400x900", "--seed", "999"]), 0)
            store = app.Store(tmp)
            p = store.get("cli环境")
            self.assertEqual(p["fingerprint"]["timezone"], "Asia/Tokyo")
            self.assertEqual(p["fingerprint"]["language"], "ja-JP")
            self.assertEqual(p["fingerprint"]["model"], "Pixel 8")
            self.assertEqual(p["fingerprint"]["screen_width"], 400)
            self.assertEqual(p["sync_seed"], 999)


if __name__ == "__main__":
    unittest.main()
