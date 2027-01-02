"""GitHub Release update check for the desktop app.

Only the official repository is consulted and only its own release
assets are accepted as download targets. Fetching goes direct
(empty ProxyHandler: environment/system proxies are ignored), never
through an account proxy.
"""
import json
import urllib.request

REPO = "HuaienYao/Persona"
REPO_URL = f"https://github.com/{REPO}"
API_LATEST = f"https://api.github.com/repos/{REPO}/releases/latest"
_ASSET_PREFIX = f"https://github.com/{REPO}/releases/download/"
# Desktop download assets, in preference order per platform key.
ASSETS = {
    "windows": "persona-desktop-windows-portable.zip",
    # Apple Silicon 专用包只有一个 arm64 运行时，体积/文件数减半，
    # 首次打开时 Gatekeeper 扫描快得多；Intel Mac 用双架构通用包。
    "macos_arm64": "persona-desktop-macos-arm64.zip",
    "macos": "persona-desktop-macos-portable.zip",
    "lightweight": "fingerprint-browser-desktop.zip",
}


def platform_key(system, machine):
    """更新下载该选哪个资产：Apple Silicon 优先 arm64 专用包。"""
    if system.startswith("win"):
        return "windows"
    if system == "darwin":
        return "macos_arm64" if machine in ("arm64", "aarch64") else "macos"
    return "lightweight"


def parse_version(s):
    if not s:
        return None
    t = str(s).strip()
    if t[:1] in ("v", "V"):
        t = t[1:]
    t = t.split("-", 1)[0]
    if not t:
        return None
    try:
        parts = tuple(int(p) for p in t.split("."))
    except ValueError:
        return None
    return parts if all(p >= 0 for p in parts) else None


def is_newer(latest, current):
    a, b = parse_version(latest), parse_version(current)
    if a is None or b is None:
        return False
    n = max(len(a), len(b))
    a += (0,) * (n - len(a))
    b += (0,) * (n - len(b))
    return a > b


def is_official_asset_url(url):
    return bool(url) and url.startswith(_ASSET_PREFIX) and url.endswith(".zip")


def parse_latest(payload):
    """Parse GitHub latest-release JSON (dict or str). None if bad."""
    try:
        o = json.loads(payload) if isinstance(payload, (str, bytes)) else payload
        tag = str(o.get("tag_name", "")).strip()
        if parse_version(tag) is None:
            return None
        html = str(o.get("html_url", "")).strip()
        assets = {}
        for a in o.get("assets") or []:
            name = a.get("name", "")
            url = a.get("browser_download_url", "")
            if name in ASSETS.values() and is_official_asset_url(url):
                assets[name] = {"url": url, "size": a.get("size", 0)}
        return {
            "version": tag[1:] if tag[:1] in ("v", "V") else tag,
            "name": str(o.get("name", "")).strip(),
            "notes": str(o.get("body", "")).strip(),
            "published_at": str(o.get("published_at", "")).strip(),
            "html_url": html if html.startswith(REPO_URL + "/") else REPO_URL,
            "assets": assets,
        }
    except Exception:
        return None


def fetch_latest(timeout=15):
    """Direct fetch of the latest release. Raises on failure."""
    req = urllib.request.Request(API_LATEST, headers={
        "Accept": "application/vnd.github+json",
        "User-Agent": "Persona-Desktop",
    })
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=timeout) as resp:
        if resp.status != 200:
            raise IOError(f"GitHub HTTP {resp.status}")
        data = resp.read(1024 * 1024 + 1)
    if len(data) > 1024 * 1024:
        raise IOError("响应过大")
    rel = parse_latest(data.decode("utf-8", "replace"))
    if rel is None:
        raise IOError("Release 数据无法解析")
    return rel
