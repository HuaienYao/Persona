"""
账号同步（v0.5.1）：自建 Cloudflare Worker 端到端加密同步。

统一协议（安卓 / 电脑 / Worker 三端一致）：
  PUT/GET/DELETE {workerUrl}/v1/sync/{syncId}
    Header: Authorization: Bearer <token>
    PUT body JSON: {"blob": "<base64 加密同步文件字节>",
                    "updatedAt": <epoch ms>, "device": "desktop"}
    GET 返回同结构，远端无数据时 404。
  GET {workerUrl}/  健康检查。
  token = 小写 hex(SHA-256("persona-sync-token:" + syncId + ":" + password))
  密码同时是 blob 的加密密码（复用 syncformat 的 AES-256-GCM 加密导出），
  服务端只见密文与 token 的哈希，拿不到明文、也拿不到密码。
  下载解密后按 UUID + updatedAt 合并（较新者胜，群组消息按 id 去重），
  复用 syncformat 的导入合并逻辑。

本地配置存数据目录 cloudsync.json（worker_url / sync_id / auto / 上次同步
状态）。密码不明文落盘：用本地随机密钥文件 .cloudsync.key（权限 600）
AES-256-GCM 加密后存配置。注意这只是防「只拿到 cloudsync.json」，
拿到整个数据目录（含密钥文件）的人仍能解出密码——数据目录本身要保管好，
里面本来就有代理/节点凭据。密码丢失不可恢复（服务端只有密文）。
"""
import base64
import hashlib
import json
import os
import re
import secrets
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

import syncformat
from aesgcm import aes_gcm_decrypt, aes_gcm_encrypt

DEVICE = "desktop"
TIMEOUT = 15
SYNC_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
CONFIG_NAME = "cloudsync.json"
KEY_NAME = ".cloudsync.key"
_LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1"}


class CloudSyncError(ValueError):
    """同步相关错误，消息为中文，可直接展示给用户。"""


# ------------------------------------------------------------------ 基础校验
def is_valid_sync_id(sync_id):
    return bool(SYNC_ID_RE.match(str(sync_id or "")))


def generate_sync_id(length=24):
    alphabet = ("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
                "0123456789-_")
    return "".join(secrets.choice(alphabet) for _ in range(length))


def derive_token(sync_id, password):
    raw = f"persona-sync-token:{sync_id}:{password}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def normalize_worker_url(url):
    """校验并规范化 Worker 地址。返回 (url, warning|None)。

    必须 https；http 只允许 localhost（本地调试），并返回警告文案。
    """
    url = str(url or "").strip().rstrip("/")
    if not url:
        raise CloudSyncError("请填写 Worker 地址（如 https://xxx.workers.dev）")
    if any(ch.isspace() for ch in url):
        raise CloudSyncError("Worker 地址里不能有空格")
    parsed = urlparse(url)
    if parsed.scheme not in ("https", "http") or not parsed.hostname:
        raise CloudSyncError(
            "Worker 地址格式不对，应为 https://你的Worker域名（不要带路径参数）")
    if parsed.username or parsed.password:
        raise CloudSyncError("Worker 地址里不要带账号密码")
    if parsed.query or parsed.fragment:
        raise CloudSyncError("Worker 地址不要带 ?参数 或 #片段")
    warning = None
    if parsed.scheme == "http":
        if parsed.hostname.lower() not in _LOCAL_HOSTS:
            raise CloudSyncError(
                "Worker 地址必须用 https（http 明文传输 token 不安全）；"
                "只有本地调试的 localhost 可以用 http")
        warning = "警告：正在用 http 连接本地 Worker，仅适合本地调试。"
    return url, warning


def validate_credentials(worker_url, sync_id, password):
    """返回 (规范化url, warning)；不合法抛 CloudSyncError。"""
    url, warning = normalize_worker_url(worker_url)
    if not is_valid_sync_id(sync_id):
        raise CloudSyncError(
            "同步 ID 格式不对：8–64 位，只能用字母、数字、下划线和连字符。"
            "可点「生成」随机生成一个。")
    if not password:
        raise CloudSyncError("请填写同步密码（各端必须相同，丢失不可恢复）")
    return url, warning


# ------------------------------------------------------------------ 本地配置
def _key_path(root):
    return Path(root) / KEY_NAME


def _load_or_create_key(root):
    path = _key_path(root)
    if path.exists():
        key = path.read_bytes()
        if len(key) == 32:
            return key
    key = os.urandom(32)
    path.parent.mkdir(parents=True, exist_ok=True)
    # 权限 600 创建（Windows 上 chmod 作用有限，靠用户目录 ACL）
    fd = os.open(str(path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, key)
    finally:
        os.close(fd)
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass
    return key


def _encrypt_password(root, password):
    key = _load_or_create_key(root)
    iv = os.urandom(12)
    data = aes_gcm_encrypt(key, iv, password.encode("utf-8"))
    return {"iv": base64.b64encode(iv).decode(),
            "data": base64.b64encode(data).decode()}


def _decrypt_password(root, enc):
    try:
        key = _key_path(root).read_bytes()
        plain = aes_gcm_decrypt(key, base64.b64decode(enc["iv"]),
                                base64.b64decode(enc["data"]))
        return plain.decode("utf-8")
    except Exception:
        return ""


def default_config():
    return {"worker_url": "", "sync_id": "", "auto": False,
            "password_enc": None, "last_sync_at": 0,
            "last_sync_status": "", "last_remote_updated_at": 0}


def load_config(root):
    """读数据目录 cloudsync.json；返回含 password（解密后）的 dict。"""
    cfg = default_config()
    path = Path(root) / CONFIG_NAME
    if path.exists():
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                for key in cfg:
                    if key in data:
                        cfg[key] = data[key]
        except (ValueError, OSError):
            pass
    cfg["auto"] = bool(cfg.get("auto"))
    enc = cfg.get("password_enc")
    cfg["password"] = _decrypt_password(root, enc) if enc else ""
    return cfg


def save_config(root, cfg, password=None):
    """保存配置。password=None 表示沿用 cfg 里的 password；
    password="" 表示清除已保存密码。密码加密落盘，不存明文。"""
    root = Path(root)
    root.mkdir(parents=True, exist_ok=True)
    if password is None:
        password = cfg.get("password", "")
    out = {key: cfg.get(key, default_config()[key])
           for key in default_config()}
    out["auto"] = bool(out.get("auto"))
    out["password_enc"] = _encrypt_password(root, password) if password else None
    path = root / CONFIG_NAME
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(out, ensure_ascii=False, indent=2),
                   encoding="utf-8")
    tmp.replace(path)
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass
    cfg["password"] = password
    return cfg


def config_ready(cfg):
    return bool(cfg.get("worker_url") and is_valid_sync_id(cfg.get("sync_id"))
                and cfg.get("password"))


# ------------------------------------------------------------------ HTTP 请求
def _request(method, url, token=None, body=None, timeout=TIMEOUT,
             opener=None):
    """返回 (status, 解析后的 JSON 或 None)。404 返回 (404, None) 交调用方
    判断；401/其它错误抛 CloudSyncError（中文）。"""
    data = None
    headers = {"Accept": "application/json",
               "User-Agent": "Qianmian-Persona-Desktop/0.5.1"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers,
                                 method=method)
    open_fn = opener or urllib.request.urlopen
    try:
        with open_fn(req, timeout=timeout) as resp:
            raw = resp.read()
            status = resp.getcode()
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return 404, None
        if e.code == 401:
            raise CloudSyncError(
                "认证失败（401）：同步 ID 或密码与服务端记录不一致。"
                "请确认各端填的是同一个同步 ID 和密码；"
                "若刚改过密码，旧数据无法用新密码访问。")
        if e.code == 413:
            raise CloudSyncError("同步数据太大，服务端拒绝（413）。")
        raise CloudSyncError(
            f"服务端返回错误（HTTP {e.code}），请稍后重试，"
            "或检查 Worker 是否部署正常。")
    except urllib.error.URLError as e:
        reason = getattr(e, "reason", e)
        if isinstance(reason, TimeoutError) or "timed out" in str(reason):
            raise CloudSyncError("连接 Worker 超时，请检查网络后重试。")
        raise CloudSyncError(
            f"连不上 Worker（{reason}）。请检查地址是否正确、"
            "Worker 是否已部署、网络是否通畅。")
    except TimeoutError:
        raise CloudSyncError("连接 Worker 超时，请检查网络后重试。")
    if not raw:
        return status, None
    try:
        return status, json.loads(raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        return status, None


def _sync_url(worker_url, sync_id):
    return f"{worker_url}/v1/sync/{sync_id}"


def health_check(worker_url, timeout=TIMEOUT, opener=None):
    url, _ = normalize_worker_url(worker_url)
    status, data = _request("GET", url + "/", timeout=timeout, opener=opener)
    if status == 404:
        raise CloudSyncError(
            "Worker 地址能连通但健康检查返回 404，"
            "请确认这是账号同步 Worker 的地址。")
    return data or {"ok": True}


def remote_status(worker_url, sync_id, password, timeout=TIMEOUT,
                  opener=None):
    """查远端状态（不解密）：{exists, updated_at, device, blob_bytes}。"""
    url, _ = validate_credentials(worker_url, sync_id, password)
    token = derive_token(sync_id, password)
    status, data = _request("GET", _sync_url(url, sync_id), token=token,
                            timeout=timeout, opener=opener)
    if status == 404 or not data:
        return {"exists": False, "updated_at": 0, "device": "",
                "blob_bytes": 0}
    blob = data.get("blob") or ""
    return {"exists": True,
            "updated_at": int(data.get("updatedAt") or 0),
            "device": str(data.get("device") or ""),
            "blob_bytes": len(blob) * 3 // 4}


def remote_meta(worker_url, sync_id, password, timeout=TIMEOUT,
                opener=None):
    """轻量查远端更新时间（?meta=1，不下 blob；旧 Worker 忽略参数
    返回全量时同样可解析）。返回 {exists, updated_at, device}。"""
    url, _ = validate_credentials(worker_url, sync_id, password)
    token = derive_token(sync_id, password)
    status, data = _request("GET", _sync_url(url, sync_id) + "?meta=1",
                            token=token, timeout=timeout, opener=opener)
    if status == 404 or not data:
        return {"exists": False, "updated_at": 0, "device": ""}
    return {"exists": True,
            "updated_at": int(data.get("updatedAt") or 0),
            "device": str(data.get("device") or "")}


def push(worker_url, sync_id, password, profiles, groups,
         timeout=TIMEOUT, opener=None, proxy_pool=None):
    """把本机全部环境+群组（+代理池）加密上传。返回 {updated_at, env_count, ...}。"""
    url, warning = validate_credentials(worker_url, sync_id, password)
    plain = syncformat.build_export(profiles, include_cookies=True,
                                    groups=groups, proxy_pool=proxy_pool)
    encrypted = syncformat.encrypt_text(plain, password)
    updated_at = syncformat.now_ms()
    body = {"blob": base64.b64encode(encrypted.encode("utf-8")).decode(),
            "updatedAt": updated_at, "device": DEVICE}
    token = derive_token(sync_id, password)
    status, _ = _request("PUT", _sync_url(url, sync_id), token=token,
                         body=body, timeout=timeout, opener=opener)
    if status not in (200, 201, 204):
        raise CloudSyncError(f"上传失败（HTTP {status}），请稍后重试。")
    return {"updated_at": updated_at, "env_count": len(profiles),
            "group_count": len(groups or []),
            "pool_node_count": len((proxy_pool or {}).get("nodes") or []),
            "warning": warning}


def pull_plain(worker_url, sync_id, password, timeout=TIMEOUT, opener=None):
    """下载并解密远端数据。远端无数据返回 None；
    否则返回 (明文同步 JSON, {updated_at, device})。"""
    url, warning = validate_credentials(worker_url, sync_id, password)
    token = derive_token(sync_id, password)
    status, data = _request("GET", _sync_url(url, sync_id), token=token,
                            timeout=timeout, opener=opener)
    if status == 404 or not data:
        return None
    blob = data.get("blob") or ""
    try:
        encrypted = base64.b64decode(blob).decode("utf-8")
    except (ValueError, UnicodeDecodeError):
        raise CloudSyncError("远端数据损坏（blob 不是合法的 base64 文本）。")
    try:
        plain = syncformat.decrypt_text(encrypted, password)
    except ValueError:
        raise CloudSyncError(
            "下载成功但解密失败：密码与上传时不一致，或远端数据损坏。")
    return plain, {"updated_at": int(data.get("updatedAt") or 0),
                   "device": str(data.get("device") or ""),
                   "warning": warning}


def merge_cloud_payload(profiles, groups, plain_text, proxy_pool=None):
    """把解密后的同步明文合并进本机：环境按 UUID 匹配、updatedAt 较新者
    覆盖、较旧/相同保留本机、新 UUID 新增；群组复用 merge_groups
    （名称/成员较新者胜、消息按 id 去重合并）。
    返回 (merged_profiles, merged_groups, stats)；传入 proxy_pool 时
    返回 (merged_profiles, merged_groups, merged_pool, stats)，
    stats["proxy_pool"] 为代理池合并统计。"""
    envs = syncformat.parse_export(plain_text)
    by_uuid = {syncformat.profile_uuid(p): p for p in profiles}
    to_apply, kept = [], 0
    for env in envs:
        cur = by_uuid.get(env.get("uuid"))
        if cur is None or int(env.get("updatedAt") or 0) > int(
                cur.get("updated_at") or 0):
            to_apply.append(env)
        else:
            kept += 1
    merged, stats = syncformat.merge(profiles, to_apply, "overwrite")
    stats["kept"] = kept
    stats["total"] = len(envs)
    incoming_groups = syncformat.parse_groups(plain_text)
    merged_groups, group_stats = syncformat.merge_groups(
        groups or [], incoming_groups)
    stats["groups"] = group_stats
    if proxy_pool is None:
        return merged, merged_groups, stats
    merged_pool, pool_stats = syncformat.merge_proxy_pool(
        proxy_pool, syncformat.parse_proxy_pool(plain_text))
    stats["proxy_pool"] = pool_stats
    return merged, merged_groups, merged_pool, stats


def pull_and_merge(worker_url, sync_id, password, profiles, groups,
                   timeout=TIMEOUT, opener=None, proxy_pool=None):
    """下载+解密+合并。远端无数据返回 None，否则
    (merged_profiles, merged_groups, stats, meta)；传入 proxy_pool 时
    (merged_profiles, merged_groups, merged_pool, stats, meta)。"""
    got = pull_plain(worker_url, sync_id, password, timeout=timeout,
                     opener=opener)
    if got is None:
        return None
    plain, meta = got
    if proxy_pool is None:
        merged, merged_groups, stats = merge_cloud_payload(
            profiles, groups, plain)
        return merged, merged_groups, stats, meta
    merged, merged_groups, merged_pool, stats = merge_cloud_payload(
        profiles, groups, plain, proxy_pool=proxy_pool)
    return merged, merged_groups, merged_pool, stats, meta


def delete_remote(worker_url, sync_id, password, timeout=TIMEOUT,
                  opener=None):
    url, _ = validate_credentials(worker_url, sync_id, password)
    token = derive_token(sync_id, password)
    status, _ = _request("DELETE", _sync_url(url, sync_id), token=token,
                         timeout=timeout, opener=opener)
    return status != 404


# ------------------------------------------------------------------ 自动同步节流
class ThrottledPusher:
    """数据变更后节流推送：多次 schedule 只在安静 delay 秒后推一次；
    flush 立即推（退出时用）。callback 在定时器线程里执行，
    调用方需自己处理线程安全（GUI 用 root.after 回主线程）。"""

    def __init__(self, callback, delay=8.0):
        self.callback = callback
        self.delay = delay
        self._timer = None
        self._lock = threading.Lock()
        self.pending = False

    def schedule(self):
        with self._lock:
            self.pending = True
            if self._timer is not None:
                self._timer.cancel()
            self._timer = threading.Timer(self.delay, self._fire)
            self._timer.daemon = True
            self._timer.start()

    def _fire(self):
        with self._lock:
            if not self.pending:
                return
            self.pending = False
            self._timer = None
        self.callback()

    def flush(self):
        """有待推送则立即同步执行 callback，返回是否执行了。"""
        with self._lock:
            if self._timer is not None:
                self._timer.cancel()
                self._timer = None
            was_pending = self.pending
            self.pending = False
        if was_pending:
            self.callback()
        return was_pending

    def cancel(self):
        with self._lock:
            if self._timer is not None:
                self._timer.cancel()
                self._timer = None
            self.pending = False


def fmt_time_ms(ms):
    if not ms:
        return "从未"
    return time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ms / 1000))
