import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import singboxcore  # noqa: E402


class CoreDirTest(unittest.TestCase):
    def test_core_dir_defaults_to_app_dir(self):
        with mock.patch.dict(os.environ, {}, clear=True):
            self.assertEqual(singboxcore.core_dir(),
                             singboxcore.APP_DIR / "sing-box")

    def test_core_dir_follows_data_dir_env(self):
        # 绿色版：核心落数据目录，Mac 不写进 .app 包内
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"FP_BROWSER_DATA": tmp}):
                self.assertEqual(singboxcore.core_dir(),
                                 Path(tmp) / "sing-box")
                core = Path(tmp) / "sing-box" / singboxcore.core_filename()
                core.parent.mkdir(parents=True)
                core.write_bytes(b"fake")
                self.assertEqual(singboxcore.find_core(), str(core))


if __name__ == "__main__":
    unittest.main()
