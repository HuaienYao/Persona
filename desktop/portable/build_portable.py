import os, shutil, subprocess, sys
from pathlib import Path

BUILD = Path.home() / "workspace/.portable-build"
DESK = Path.home() / "workspace/persona-repo/desktop"
OUT = Path.home() / "workspace/your_files"
PY_FILES = ["app.py", "webui.py", "cdp.py", "ipquality.py", "appearance.py",
            "cloudsync.py", "aesgcm.py", "nodeparse.py", "proxypool.py",
            "singboxcore.py", "syncformat.py", "updatecheck.py", "poolhealth.py"]

WIN_README = """# 千面 Persona 电脑版 · Windows 绿色免装版（v0.5.5.1）

**用法**：完整解压到一个文件夹（不要只拷出 exe），双击 **千面.exe**。
不用装 Python（包内带 Python 3.12 运行时，来源 astral-sh/python-build-standalone
官方发布，构建时已校验 SHA-256）。

**首次打开警告（无签名证书）**：Windows SmartScreen 可能提示
「Windows 已保护你的电脑」→ 点 **更多信息** → **仍要运行**。
这是因为本包没有购买代码签名证书，不代表有病毒；介意的话请改用轻量版
（自装 Python + 源码包，代码全可读）。

**仍需要的东西**
- 本机 Chrome 或 Edge（浏览器不打包；找不到时在「设置」里填路径）。
- sing-box 核心不预装：用到节点代理时，在界面点「下载 sing-box 核心」
  按需下载（官方源 + SHA-256 校验），下载到 `data\\sing-box\\`。

**数据在哪 / 迁移**
- 数据在 **千面.exe 旁边的 `data\\`**（账号、Cookie、代理池、同步配置）。
  整个文件夹一起移动/备份即可；`data` 含代理凭据明文，别外传。
- 与轻量版完全兼容：把轻量版程序旁 `data\\` 里的内容整体拷到这里的
  `data\\`（先关程序）即完成迁移，反之亦然。
- 架构：Windows x86_64（64 位 Intel/AMD；ARM Windows 可经系统模拟运行，
  未实测）。
"""

MAC_README = """# 千面 Persona 电脑版 · Mac 绿色免装版（v0.5.5.1）

**用法**：完整解压，双击 **千面.app**。不用装 Python（包内带 Python 3.12
运行时，来源 astral-sh/python-build-standalone 官方发布，构建时已校验
SHA-256）。**Apple Silicon 与 Intel 通用**：包内带双架构运行时，启动时
按芯片自动选择。

**首次打开警告（无签名证书）**：macOS 可能提示「无法打开，因为无法验证
开发者」。放行方法任选其一：
1. **右键点 千面.app →「打开」→ 再点「打开」**（只需第一次）；
2. 或到 系统设置 →「隐私与安全性」，在底部点 **仍要打开**；
3. 或终端执行 `xattr -dr com.apple.quarantine 千面.app` 后再双击。
这是因为本包没有 Apple 开发者签名/公证；介意的话请改用轻量版
（自装 Python + 源码包，代码全可读）。

**仍需要的东西**
- 本机 Chrome 或 Edge（浏览器不打包；找不到时在「设置」里填路径）。
- sing-box 核心不预装：用到节点代理时，在界面点「下载 sing-box 核心」
  按需下载（官方源 + SHA-256 校验），下载到数据目录 `sing-box/`。

**数据在哪 / 迁移**
- 数据在 **`~/Library/Application Support/千面 Persona/data/`**
  （账号、Cookie、代理池、同步配置；含代理凭据明文，别外传）。
  千面.app 本体可放「应用程序」或任意位置，数据不随 app 移动。
- 与轻量版完全兼容：把轻量版程序旁 `data/` 里的内容整体拷到上面路径
  （先关程序）即完成迁移，反之亦然。
"""

MAC_SCRIPT = """#!/bin/sh
# 千面 Persona Mac 绿色版启动器：按芯片选包内 Python 运行时，
# 数据目录固定为 ~/Library/Application Support/千面 Persona/data
CONTENTS="$(cd "$(dirname "$0")/.." && pwd)"
case "$(uname -m)" in
  arm64|aarch64) RT="runtime-arm64" ;;
  *) RT="runtime-x86_64" ;;
esac
DATA="$HOME/Library/Application Support/千面 Persona/data"
mkdir -p "$DATA"
export FP_BROWSER_DATA="$DATA"
export PYTHONUTF8=1
export PYTHONDONTWRITEBYTECODE=1
exec "$CONTENTS/Resources/$RT/bin/python3" "$CONTENTS/Resources/app/app.py" "$@"
"""

INFO_PLIST = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>千面</string>
  <key>CFBundleDisplayName</key><string>千面 Persona</string>
  <key>CFBundleIdentifier</key><string>com.qianmian.persona.desktop</string>
  <key>CFBundleVersion</key><string>0.5.5.1</string>
  <key>CFBundleShortVersionString</key><string>0.5.5.1</string>
  <key>CFBundleExecutable</key><string>千面</string>
  <key>CFBundleIconFile</key><string>qianmian</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>LSMinimumSystemVersion</key><string>11.0</string>
  <key>NSHighResolutionCapable</key><true/>
</dict>
</plist>
"""


def trim_runtime(root: Path):
    """裁剪与本程序无关的运行时部分（test/idle/pdb/头文件等）。"""
    drop_dirs = {"test", "idlelib", "turtledemo", "ensurepip", "__pycache__",
                 "include", "libs", "Scripts", "share"}
    for p in sorted(root.rglob("*"), reverse=True):
        if p.is_dir() and p.name in drop_dirs:
            shutil.rmtree(p, ignore_errors=True)
        elif p.is_file() and p.suffix in (".pdb", ".lib", ".a"):
            p.unlink()
    # config-* 构建目录（mac）
    for p in root.rglob("config-*"):
        if p.is_dir():
            shutil.rmtree(p, ignore_errors=True)


def copy_app(dst: Path):
    dst.mkdir(parents=True, exist_ok=True)
    for name in PY_FILES:
        shutil.copy2(DESK / name, dst / name)
    shutil.copy2(DESK / "README.md", dst / "README.md")


def zip_dir(src: Path, zip_path: Path):
    """Python zipfile 打包：中文名带 UTF-8 标志（Windows 解压不乱码），
    保留符号链接与可执行位（Mac .app/运行时需要）。"""
    import stat as statmod
    import zipfile
    if zip_path.exists():
        zip_path.unlink()
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED,
                         compresslevel=9) as z:
        for p in sorted(src.rglob("*")):
            arc = str(p.relative_to(src.parent))
            st = p.lstat()
            if p.is_symlink():
                info = zipfile.ZipInfo(arc)
                info.create_system = 3
                info.external_attr = (statmod.S_IFLNK | 0o777) << 16
                z.writestr(info, os.readlink(p))
            elif p.is_dir():
                info = zipfile.ZipInfo(arc + "/")
                info.create_system = 3
                info.external_attr = (statmod.S_IFDIR | 0o755) << 16
                z.writestr(info, "")
            else:
                info = zipfile.ZipInfo.from_file(p, arc)
                info.create_system = 3
                info.external_attr = (statmod.S_IFREG
                                      | statmod.S_IMODE(st.st_mode)) << 16
                info.compress_type = zipfile.ZIP_DEFLATED
                z.writestr(info, p.read_bytes(),
                           compress_type=zipfile.ZIP_DEFLATED,
                           compresslevel=9)
    print(zip_path.name, zip_path.stat().st_size)


def build_lightweight():
    stage = BUILD / "stage-light"
    shutil.rmtree(stage, ignore_errors=True)
    root = stage / "fingerprint-browser-desktop"
    copy_app(root)
    for name in ("start.sh", "start.command", "启动.bat"):
        shutil.copy2(DESK / name, root / name)
    tests = root / "tests"
    tests.mkdir()
    for t in sorted((DESK / "tests").glob("test_*.py")):
        shutil.copy2(t, tests / t.name)
    zip_dir(root, OUT / "fingerprint-browser-desktop.zip")


def build_windows():
    stage = BUILD / "stage-win"
    shutil.rmtree(stage, ignore_errors=True)
    root = stage / "persona-desktop-windows-portable"
    root.mkdir(parents=True)
    shutil.copy2(BUILD / "千面.exe", root / "千面.exe")
    (root / "README-先看我.md").write_text(WIN_README, encoding="utf-8")
    copy_app(root / "app")
    runtime = root / "runtime"
    shutil.copytree(BUILD / "x-win/python", runtime, symlinks=True)
    trim_runtime(runtime)
    zip_dir(root, OUT / "persona-desktop-windows-portable.zip")


def build_macos():
    stage = BUILD / "stage-mac"
    shutil.rmtree(stage, ignore_errors=True)
    root = stage / "persona-desktop-macos-portable"
    contents = root / "千面.app/Contents"
    (contents / "MacOS").mkdir(parents=True)
    (contents / "Resources").mkdir(parents=True)
    (root / "README-先看我.md").write_text(MAC_README, encoding="utf-8")
    (contents / "Info.plist").write_text(INFO_PLIST, encoding="utf-8")
    script = contents / "MacOS/千面"
    script.write_text(MAC_SCRIPT, encoding="utf-8")
    script.chmod(0o755)
    shutil.copy2(BUILD / "qianmian.icns", contents / "Resources/qianmian.icns")
    copy_app(contents / "Resources/app")
    for src, name in (("x-mac-arm", "runtime-arm64"),
                      ("x-mac-x64", "runtime-x86_64")):
        runtime = contents / "Resources" / name
        shutil.copytree(BUILD / src / "python", runtime, symlinks=True)
        trim_runtime(runtime)
    zip_dir(root, OUT / "persona-desktop-macos-portable.zip")


if __name__ == "__main__":
    which = sys.argv[1] if len(sys.argv) > 1 else "all"
    if which in ("all", "light"):
        build_lightweight()
    if which in ("all", "win"):
        build_windows()
    if which in ("all", "mac"):
        build_macos()
