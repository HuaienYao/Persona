import json
import re
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import appearance  # noqa: E402


class StringsAlignmentTest(unittest.TestCase):
    def test_zh_en_keys_aligned(self):
        self.assertEqual(set(appearance.STRINGS["zh"]),
                         set(appearance.STRINGS["en"]))

    def test_placeholders_aligned(self):
        for key, zh_text in appearance.STRINGS["zh"].items():
            zh_fields = set(re.findall(r"\{(\w+)\}", zh_text))
            en_fields = set(re.findall(
                r"\{(\w+)\}", appearance.STRINGS["en"][key]))
            self.assertEqual(zh_fields, en_fields, key)

    def test_no_empty_strings(self):
        for lang, table in appearance.STRINGS.items():
            for key, text in table.items():
                self.assertTrue(text.strip(), f"{lang}:{key}")

    def test_t_lookup_and_format(self):
        self.assertEqual(appearance.t("zh", "btn_create"), "新建环境")
        self.assertEqual(appearance.t("en", "btn_create"), "New Environment")
        self.assertIn("3", appearance.t("en", "sync_uploaded", envs=3,
                                        groups=1, time="now"))
        # 未知语言回退中文，未知键返回键名
        self.assertEqual(appearance.t("fr", "btn_create"), "新建环境")
        self.assertEqual(appearance.t("en", "no_such_key"), "no_such_key")


class ThemeModeTest(unittest.TestCase):
    def test_four_themes(self):
        self.assertEqual(set(appearance.THEMES),
                         {"deep-purple", "ink-gold", "ocean-blue",
                          "sakura-pink"})
        self.assertEqual(appearance.DEFAULTS["theme"], "deep-purple")
        accents = {th["accent"] for th in appearance.THEMES.values()}
        self.assertEqual(len(accents), 4)

    def test_resolve_mode(self):
        self.assertEqual(appearance.resolve_mode("light", True), "light")
        self.assertEqual(appearance.resolve_mode("dark", False), "dark")
        self.assertEqual(appearance.resolve_mode("system", True), "dark")
        self.assertEqual(appearance.resolve_mode("system", False), "light")
        # 探测不到系统深浅 -> 默认浅色
        self.assertEqual(appearance.resolve_mode("system", None), "light")

    def test_palette_orthogonal(self):
        for theme_id, theme in appearance.THEMES.items():
            light = appearance.palette("light", theme_id)
            dark = appearance.palette("dark", theme_id)
            self.assertEqual(light["accent"], theme["accent"])
            self.assertEqual(dark["accent"], theme["accent"])
            self.assertNotEqual(light["bg"], dark["bg"])
            self.assertNotEqual(light["accent_soft"], dark["accent_soft"])
        # 非法值回退默认
        fallback = appearance.palette("bogus", "bogus", system_dark=None)
        self.assertEqual(fallback["mode"], "light")
        self.assertEqual(fallback["accent"],
                         appearance.THEMES["deep-purple"]["accent"])


class SettingsPersistenceTest(unittest.TestCase):
    def test_normalize_invalid(self):
        self.assertEqual(appearance.normalize_settings(None),
                         appearance.DEFAULTS)
        self.assertEqual(
            appearance.normalize_settings(
                {"mode": "dark", "theme": "nope", "language": "en"}),
            {"mode": "dark", "theme": "deep-purple", "language": "en"})

    def test_save_load_roundtrip_preserves_other_keys(self):
        with tempfile.TemporaryDirectory() as tmp:
            config_file = Path(tmp) / "config.json"
            config_file.write_text(json.dumps(
                {"browser_path": "/usr/bin/chrome"}), encoding="utf-8")
            appearance.save_settings(
                config_file,
                {"mode": "dark", "theme": "ink-gold", "language": "en"})
            self.assertEqual(
                appearance.load_settings(config_file),
                {"mode": "dark", "theme": "ink-gold", "language": "en"})
            data = json.loads(config_file.read_text(encoding="utf-8"))
            self.assertEqual(data["browser_path"], "/usr/bin/chrome")

    def test_load_missing_or_broken(self):
        with tempfile.TemporaryDirectory() as tmp:
            config_file = Path(tmp) / "config.json"
            self.assertEqual(appearance.load_settings(config_file),
                             appearance.DEFAULTS)
            config_file.write_text("{broken", encoding="utf-8")
            self.assertEqual(appearance.load_settings(config_file),
                             appearance.DEFAULTS)


if __name__ == "__main__":
    unittest.main()
