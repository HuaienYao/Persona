"""
sing-box core management for the desktop app (Windows / macOS / Linux).

The core is NOT bundled (it is ~30MB and GPL-3.0). Resolution order:
  1. $FP_SINGBOX_PATH
  2. <data dir>/sing-box/sing-box(.exe)  (绿色版数据目录，download_core 落点)
  3. <app dir>/sing-box/sing-box(.exe)   (轻量版旧落点，兼容查找)
  4. sing-box on PATH
download_core() fetches the official SagerNet GitHub release asset for the
current OS/arch and verifies the SHA-256 digest published by GitHub.
It is only ever run after an explicit user action (GUI button / CLI command),
never silently.
"""
import hashlib
import json
import os
import platform
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request
import zipfile
from pathlib import Path

APP_DIR = Path(__file__).resolve().parent
RELEASE_API = "https://api.github.com/repos/SagerNet/sing-box/releases/latest"


def platform_asset(system=None, machine=None):
    """Return (os_key, arch_key, asset_name_template) for sing-box releases."""
    system = (system or platform.system()).lower()
    machine = (machine or platform.machine()).lower()
    if machine in ("amd64", "x86_64", "x64"):
        arch = "amd64"
    elif machine in ("arm64", "aarch64"):
        arch = "arm64"
    elif machine in ("i386", "i686", "x86"):
        arch = "386"
    else:
        arch = machine
    if system.startswith("win"):
        return "windows", arch, f"sing-box-{{version}}-windows-{arch}.zip"
    if system == "darwin":
        return "darwin", arch, f"sing-box-{{version}}-darwin-{arch}.tar.gz"
    return "linux", arch, f"sing-box-{{version}}-linux-{arch}.tar.gz"


def core_filename(system=None):
    system = (system or platform.system()).lower()
    return "sing-box.exe" if system.startswith("win") else "sing-box"


def core_dir():
    """核心下载落点：绿色版启动器设了 FP_BROWSER_DATA 时落数据目录
    （Mac 不往 .app 包内写），否则程序旁 sing-box/（轻量版原行为）。"""
    data = os.environ.get("FP_BROWSER_DATA")
    if data:
        return Path(data).expanduser() / "sing-box"
    return APP_DIR / "sing-box"


def find_core():
    env = os.environ.get("FP_SINGBOX_PATH")
    if env and Path(env).exists():
        return env
    for cand in (core_dir() / core_filename(),
                 APP_DIR / "sing-box" / core_filename()):
        if cand.exists():
            return str(cand)
    return shutil.which("sing-box")


def download_core(progress=lambda msg: None):
    """Download official sing-box core for this platform. Returns path."""
    _, _, template = platform_asset()
    progress("正在查询 sing-box 官方最新版本…")
    req = urllib.request.Request(RELEASE_API,
                                 headers={"User-Agent": "fpbrowser-desktop"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        release = json.load(resp)
    version = release["tag_name"].lstrip("v")
    asset_name = template.format(version=version)
    asset = None
    for a in release.get("assets", []):
        if a["name"] == asset_name:
            asset = a
            break
    if asset is None:
        raise ValueError(f"官方发布里没有适合本机的包：{asset_name}")
    progress(f"正在下载 {asset_name}（{asset['size'] // 1048576} MB）…")
    with tempfile.TemporaryDirectory() as tmp:
        archive = Path(tmp) / asset_name
        req = urllib.request.Request(asset["browser_download_url"],
                                     headers={"User-Agent": "fpbrowser-desktop"})
        with urllib.request.urlopen(req, timeout=120) as resp, \
                open(archive, "wb") as out:
            shutil.copyfileobj(resp, out, 1024 * 256)
        digest = asset.get("digest") or ""
        if digest.startswith("sha256:"):
            progress("正在校验 SHA-256…")
            h = hashlib.sha256()
            with open(archive, "rb") as f:
                for chunk in iter(lambda: f.read(1024 * 256), b""):
                    h.update(chunk)
            if h.hexdigest() != digest[len("sha256:"):]:
                raise ValueError("下载文件 SHA-256 校验失败，已丢弃")
        progress("正在解压…")
        extract_dir = Path(tmp) / "extract"
        extract_dir.mkdir()
        if asset_name.endswith(".zip"):
            with zipfile.ZipFile(archive) as z:
                z.extractall(extract_dir)
        else:
            with tarfile.open(archive) as t:
                t.extractall(extract_dir)
        found = None
        for p in extract_dir.rglob(core_filename()):
            found = p
            break
        if found is None:
            raise ValueError("压缩包里没找到 sing-box 可执行文件")
        dest_dir = core_dir()
        dest_dir.mkdir(parents=True, exist_ok=True)
        dest = dest_dir / core_filename()
        shutil.copy(found, dest)
        if not sys.platform.startswith("win"):
            dest.chmod(0o755)
        (dest_dir / "VERSION.txt").write_text(
            f"sing-box {version}\n来源: {release['html_url']}\n"
            f"文件: {asset_name}\nSHA-256: {digest}\n"
            "许可证: GPL-3.0，源码 https://github.com/SagerNet/sing-box\n",
            encoding="utf-8")
    progress(f"sing-box {version} 已安装到 {dest}")
    return str(dest)


def pick_free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class SingBoxProcess:
    """One sing-box core process serving one environment via local mixed inbound."""

    def __init__(self, core_path, config, work_dir):
        self.core_path = core_path
        self.config = config
        self.work_dir = Path(work_dir)
        self.port = config["inbounds"][0]["listen_port"]
        self.proc = None

    def start(self, timeout=10):
        self.work_dir.mkdir(parents=True, exist_ok=True)
        config_file = self.work_dir / "sing-box-config.json"
        config_file.write_text(json.dumps(self.config, ensure_ascii=False),
                               encoding="utf-8")
        # Validate first so config errors are clear, not a silent dead proxy.
        check = subprocess.run([self.core_path, "check", "-c", str(config_file)],
                               capture_output=True, text=True, timeout=30)
        if check.returncode != 0:
            raise ValueError("sing-box 配置校验失败："
                             + (check.stderr or check.stdout).strip()[:500])
        kwargs = {"stdout": subprocess.DEVNULL, "stderr": subprocess.DEVNULL}
        if sys.platform.startswith("win"):
            kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
        self.proc = subprocess.Popen(
            [self.core_path, "run", "-c", str(config_file),
             "-D", str(self.work_dir)], **kwargs)
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise ValueError(f"sing-box 核心启动后退出（代码 {self.proc.returncode}），"
                                 "请检查节点配置")
            try:
                with socket.create_connection(("127.0.0.1", self.port), timeout=1):
                    return self.port
            except OSError:
                time.sleep(0.2)
        self.stop()
        raise ValueError("sing-box 核心启动超时")

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        self.proc = None
