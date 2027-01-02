import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import updatecheck  # noqa: E402

JSON = {
    "tag_name": "v0.5.5",
    "name": "v0.5.5",
    "body": "notes",
    "published_at": "2026-12-31T00:00:00Z",
    "html_url": "https://github.com/HuaienYao/Persona/releases/tag/v0.5.5",
    "assets": [
        {"name": "persona-desktop-windows-portable.zip", "size": 10,
         "browser_download_url": "https://github.com/HuaienYao/Persona"
         "/releases/download/v0.5.5/persona-desktop-windows-portable.zip"},
        {"name": "fingerprint-browser-desktop.zip", "size": 5,
         "browser_download_url": "https://evil.example.com/x.zip"},
        {"name": "android-fingerprint-browser-full.apk", "size": 9,
         "browser_download_url": "https://github.com/HuaienYao/Persona"
         "/releases/download/v0.5.5/android-fingerprint-browser-full.apk"},
    ],
}


class UpdateCheckTest(unittest.TestCase):
    def test_versions(self):
        self.assertTrue(updatecheck.is_newer("0.5.5", "0.5.4"))
        self.assertFalse(updatecheck.is_newer("v0.5.4", "0.5.4"))
        self.assertFalse(updatecheck.is_newer("0.5.3", "0.5.4"))
        self.assertFalse(updatecheck.is_newer("abc", "0.5.4"))
        self.assertTrue(updatecheck.is_newer("0.5.4.1", "0.5.4"))
        self.assertFalse(updatecheck.is_newer("0.5.4", "0.5.4.1"))
        self.assertFalse(updatecheck.is_newer("v0.5.4.1", "0.5.4.1"))
        self.assertTrue(updatecheck.is_newer("0.5.5", "0.5.4.9"))

    def test_parse(self):
        r = updatecheck.parse_latest(JSON)
        self.assertEqual(r["version"], "0.5.5")
        self.assertEqual(r["notes"], "notes")
        self.assertEqual(r["published_at"], "2026-12-31T00:00:00Z")
        self.assertIn("persona-desktop-windows-portable.zip", r["assets"])
        # foreign-host asset and non-desktop asset are dropped
        self.assertNotIn("fingerprint-browser-desktop.zip", r["assets"])
        self.assertNotIn("android-fingerprint-browser-full.apk", r["assets"])

    def test_platform_key(self):
        self.assertEqual(updatecheck.platform_key("darwin", "arm64"),
                         "macos_arm64")
        self.assertEqual(updatecheck.platform_key("darwin", "x86_64"),
                         "macos")
        self.assertEqual(updatecheck.platform_key("win32", "AMD64"),
                         "windows")
        self.assertEqual(updatecheck.platform_key("linux", "x86_64"),
                         "lightweight")

    def test_bad(self):
        self.assertIsNone(updatecheck.parse_latest({}))
        self.assertIsNone(updatecheck.parse_latest({"tag_name": "nightly"}))


if __name__ == "__main__":
    unittest.main()
