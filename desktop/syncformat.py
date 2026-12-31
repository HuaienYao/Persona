"""
Cross-device sync file format — identical on Android / Windows / macOS.

Plain payload:
  {format:"fbrowser-export", version:1, exportedAt:<ms>, app:"desktop",
   environments:[ {uuid, name, note, seed, createdAt, updatedAt,
                   identity:{...}, proxy:{type,host,port,user,pass,link},
                   lastUrl, bookmarks:[{title,url}], visitedDomains:[],
                   cookies:[{url,cookie}],
                   account:{platformTag, homeUrl, pinned, lastActiveAt,
                            quotaRemaining, quotaUsed, quotaTotal, quotaUnit,
                            quotaResetAt, quotaNote, quotaUpdatedAt, quotaUrl,
                            quotaSelector, quotaRegex, quotaThreshold,
                            approvalPendingAt} } ],
   groups:[ {uuid, name, memberUuids:[envUuid...], createdAt, updatedAt,
             messages:[{id, ts, sender, text}] } ]}

v0.3.0 backward-compatible extension: `account` per environment and the
top-level `groups` list are optional. Old files without them import with
defaults; old app versions ignore the unknown fields. Quota numbers use
-1 for "not set"; quotaResetAt/quotaUpdatedAt/lastActiveAt are epoch ms.

v0.5.3 backward-compatible extension: top-level `proxyPool`
{nodes:[{id,name,link,note,source,createdAt,updatedAt}],
 subscriptions:[{id,name,url,updatedAt}]} is optional; old files without
it import as an empty pool, merge is by id with newer updatedAt winning
(see proxypool.merge_pool).

Encrypted envelope (default):
  {format, version, encrypted:true, kdf:"PBKDF2WithHmacSHA256",
   iterations:210000, salt:b64, iv:b64, data:b64}   # AES-256-GCM

v0.1 is export/import files only (no account, no server). UUID/updatedAt/
version are kept so a future account sync (e.g. self-hosted Cloudflare
Worker + D1, end-to-end encrypted) can reuse the same payload.
"""
import base64
import hashlib
import json
import os
import re
import time
import uuid as uuid_mod

from aesgcm import aes_gcm_decrypt, aes_gcm_encrypt
import proxypool

FORMAT = "fbrowser-export"
VERSION = 1
ITERATIONS = 210_000

_TZ_TO_REGION = {
    "America/New_York": "us-east", "America/Chicago": "us-central",
    "America/Los_Angeles": "us-west", "Europe/London": "uk",
    "Europe/Berlin": "de", "Asia/Tokyo": "jp", "Asia/Hong_Kong": "hk",
    "Asia/Taipei": "tw", "Asia/Singapore": "sg", "Asia/Shanghai": "cn",
    "Australia/Sydney": "au", "America/Toronto": "ca",
}


def now_ms():
    return int(time.time() * 1000)


# ------------------------------------------------------------------ crypto
def encrypt_text(plaintext, password):
    salt = os.urandom(16)
    iv = os.urandom(12)
    key = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt,
                              ITERATIONS, dklen=32)
    data = aes_gcm_encrypt(key, iv, plaintext.encode("utf-8"))
    return json.dumps({
        "format": FORMAT, "version": VERSION, "encrypted": True,
        "kdf": "PBKDF2WithHmacSHA256", "iterations": ITERATIONS,
        "salt": base64.b64encode(salt).decode(),
        "iv": base64.b64encode(iv).decode(),
        "data": base64.b64encode(data).decode(),
    }, ensure_ascii=False, indent=2)


def is_encrypted(text):
    try:
        o = json.loads(text)
        return bool(o.get("encrypted")) and "data" in o
    except (ValueError, AttributeError):
        return False


def decrypt_text(envelope_text, password):
    o = json.loads(envelope_text)
    if not o.get("encrypted"):
        raise ValueError("文件未加密")
    key = hashlib.pbkdf2_hmac(
        "sha256", password.encode("utf-8"), base64.b64decode(o["salt"]),
        int(o.get("iterations", ITERATIONS)), dklen=32)
    try:
        plain = aes_gcm_decrypt(key, base64.b64decode(o["iv"]),
                                base64.b64decode(o["data"]))
    except ValueError:
        raise ValueError("解密失败：密码错误或文件损坏")
    return plain.decode("utf-8")


# ------------------------------------------------------- profile <-> sync env
def _seed_to_int(seed_hex):
    try:
        v = int(str(seed_hex)[:16], 16)
    except (ValueError, TypeError):
        v = 0
    return v - (1 << 64) if v >= (1 << 63) else v


# ------------------------------------------------------------- account info
# (profile-side key, sync key, default) — quota numbers: -1 = not set.
ACCOUNT_FIELDS = [
    ("platform_tag", "platformTag", ""),
    ("group", "group", ""),
    ("home_url", "homeUrl", ""),
    ("pinned", "pinned", False),
    ("last_active_at", "lastActiveAt", 0),
    ("quota_remaining", "quotaRemaining", -1),
    ("quota_used", "quotaUsed", -1),
    ("quota_total", "quotaTotal", -1),
    ("quota_unit", "quotaUnit", "%"),
    ("quota_reset_at", "quotaResetAt", 0),
    ("quota_note", "quotaNote", ""),
    ("quota_updated_at", "quotaUpdatedAt", 0),
    ("quota_fetch_failed_at", "quotaFetchFailedAt", 0),
    ("quota_url", "quotaUrl", ""),
    ("quota_selector", "quotaSelector", ""),
    ("quota_regex", "quotaRegex", ""),
    ("quota_threshold", "quotaThreshold", -1),
    ("quota_api_path", "quotaApiPath", ""),
    ("quota_display", "quotaDisplay", ""),  # ""=auto, show/hide=手动
    # 待审批标记（毫秒，0=无）：默认提醒，开启自动审批后会自动处理。
    ("approval_pending_at", "approvalPendingAt", 0),
    # 每账号自动审批策略：""=跟随全局, "on"=开启, "off"=关闭
    ("auto_approve", "autoApprove", ""),
]
_ACCOUNT_NUMBER_KEYS = {"quotaRemaining", "quotaUsed", "quotaTotal",
                        "quotaThreshold"}
_ACCOUNT_MS_KEYS = {"lastActiveAt", "quotaResetAt", "quotaUpdatedAt", "quotaFetchFailedAt",
                    "approvalPendingAt"}


def _coerce_number(value, default):
    if value is None or isinstance(value, bool):
        return default
    try:
        num = float(value)
    except (TypeError, ValueError):
        return default
    return int(num) if num == int(num) else num


def _coerce_ms(value, default=0):
    num = _coerce_number(value, default)
    return int(num)


def _account_value(sync_key, value, default):
    if sync_key in _ACCOUNT_NUMBER_KEYS:
        return _coerce_number(value, default)
    if sync_key in _ACCOUNT_MS_KEYS:
        return _coerce_ms(value, default)
    if sync_key == "pinned":
        return bool(value)
    text = "" if value is None else str(value)
    if sync_key == "autoApprove":
        mode = text.strip().lower()
        return mode if mode in ("on", "off") else ""
    # quotaUnit falls back to "%" when empty/missing.
    return text or default


def account_to_sync(profile):
    """Profile top-level account fields -> sync `account` object."""
    return {sync_key: _account_value(sync_key, profile.get(profile_key),
                                     default)
            for profile_key, sync_key, default in ACCOUNT_FIELDS}


def account_from_sync(env):
    """Sync env -> profile top-level account fields (defaults when the
    old-format env has no `account`; platform tag stays empty, not forced)."""
    account = env.get("account") if isinstance(env, dict) else None
    if not isinstance(account, dict):
        account = {}
    return {profile_key: _account_value(sync_key, account.get(sync_key),
                                        default)
            for profile_key, sync_key, default in ACCOUNT_FIELDS}


def profile_uuid(profile):
    """Full UUID for sync; legacy 12-hex ids are upgraded deterministically
    the first time they are exported (and then stored back on the profile)."""
    if profile.get("uuid"):
        return profile["uuid"]
    u = str(uuid_mod.uuid4())
    profile["uuid"] = u
    return u


def profile_to_sync_env(profile, include_cookies=True):
    fp = profile["fingerprint"]
    identity = profile.get("sync_identity")
    if not identity:
        chrome_version = ""
        m = re.search(r"Chrome/([\d.]+)", fp.get("user_agent", ""))
        if m:
            chrome_version = m.group(1)
        identity = {
            "brand": fp.get("brand", ""),
            "model": fp.get("model") or ("Mac" if fp.get("os") == "macos" else "Windows PC"),
            "androidVersion": str(fp.get("android_version", "")),
            "chromeVersion": chrome_version,
            "userAgent": fp["user_agent"],
            "language": fp["language"],
            "languages": ",".join(fp["languages"]),
            "timezone": fp["timezone"],
            "screenWidth": fp["screen_width"],
            "screenHeight": fp["screen_height"],
            "dpr": fp["pixel_ratio"],
            "hardwareConcurrency": fp["hardware_concurrency"],
            "deviceMemory": fp["device_memory"],
            "webglVendor": fp["webgl_vendor"],
            "webglRenderer": fp["webgl_renderer"],
            "maxTouchPoints": fp.get("max_touch_points", 0),
        }
    proxy = profile.get("proxy")
    node_link = profile.get("proxy_node") or ""
    if node_link:
        ptype = "singbox-json" if node_link.strip().startswith("{") else "node"
        sync_proxy = {"type": ptype, "host": "", "port": 0,
                      "user": "", "pass": "", "link": node_link}
    elif proxy:
        sync_proxy = {"type": proxy["scheme"], "host": proxy["host"],
                      "port": proxy["port"], "user": proxy.get("username", ""),
                      "pass": proxy.get("password", ""), "link": ""}
    else:
        sync_proxy = {"type": "none", "host": "", "port": 0,
                      "user": "", "pass": "", "link": ""}
    env = {
        "uuid": profile_uuid(profile),
        "name": profile["name"],
        "note": profile.get("notes", ""),
        "seed": profile.get("sync_seed", _seed_to_int(fp.get("seed", "0"))),
        "createdAt": profile.get("created_at_ms", now_ms()),
        "updatedAt": profile.get("updated_at", now_ms()),
        "identity": identity,
        "proxy": sync_proxy,
        "lastUrl": profile.get("start_url", ""),
        "bookmarks": profile.get("bookmarks", []),
        "visitedDomains": profile.get("visited_domains", []),
        "account": account_to_sync(profile),
    }
    if include_cookies and profile.get("export_cookies"):
        env["cookies"] = profile["export_cookies"]
    return env


def sync_env_to_profile(env):
    """Build a desktop profile dict from a sync env, preserving identity."""
    identity = env.get("identity") or {}
    seed_int = int(env.get("seed") or 0)
    seed32 = seed_int & 0xFFFFFFFF
    ua = identity.get("userAgent", "")
    is_android = "Android" in ua
    is_mac = "Macintosh" in ua
    chrome_major = 131
    m = re.search(r"Chrome/(\d+)", ua)
    if m:
        chrome_major = int(m.group(1))
    languages = [x.strip() for x in str(identity.get("languages", "")).split(",") if x.strip()]
    if not languages:
        languages = [identity.get("language", "en-US"), "en"]
    fingerprint = {
        "seed": format(seed_int & 0xFFFFFFFFFFFFFFFF, "016x"),
        "os": "android" if is_android else ("macos" if is_mac else "windows"),
        "region": _TZ_TO_REGION.get(identity.get("timezone", ""), "us-east"),
        "user_agent": ua,
        "platform": "Linux armv8l" if is_android else ("MacIntel" if is_mac else "Win32"),
        "ua_platform": "Android" if is_android else ("macOS" if is_mac else "Windows"),
        "chrome_major": chrome_major,
        "language": identity.get("language", "en-US"),
        "languages": languages,
        "timezone": identity.get("timezone", "America/New_York"),
        "screen_width": int(identity.get("screenWidth") or 412),
        "screen_height": int(identity.get("screenHeight") or 915),
        "avail_width": int(identity.get("screenWidth") or 412),
        "avail_height": int(identity.get("screenHeight") or 915),
        "color_depth": 24,
        "pixel_ratio": float(identity.get("dpr") or 1),
        "hardware_concurrency": int(identity.get("hardwareConcurrency") or 8),
        "device_memory": identity.get("deviceMemory") or 8,
        "max_touch_points": int(identity.get("maxTouchPoints") or 0),
        "webgl_vendor": identity.get("webglVendor", ""),
        "webgl_renderer": identity.get("webglRenderer", ""),
        "canvas_noise": seed32,
        "audio_noise": seed32,
        "mobile": is_android,
        "model": identity.get("model", ""),
        "platform_version": (str(identity.get("androidVersion", "")) + ".0.0"
                             if identity.get("androidVersion") else ""),
    }
    p = env.get("proxy") or {}
    ptype = p.get("type", "none")
    proxy = None
    proxy_node = ""
    if ptype in ("node", "singbox-json"):
        proxy_node = p.get("link", "")
    elif ptype in ("http", "https", "socks5"):
        proxy = {"scheme": ptype, "host": p.get("host", ""),
                 "port": int(p.get("port") or 0),
                 "username": p.get("user", ""), "password": p.get("pass", "")}
    profile = {
        "id": uuid_mod.uuid4().hex[:12],
        "uuid": env.get("uuid") or str(uuid_mod.uuid4()),
        "name": env.get("name") or "未命名环境",
        "notes": env.get("note", ""),
        "created_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        "created_at_ms": int(env.get("createdAt") or now_ms()),
        "updated_at": int(env.get("updatedAt") or now_ms()),
        "proxy": proxy,
        "proxy_node": proxy_node,
        "start_url": env.get("lastUrl", ""),
        "bookmarks": env.get("bookmarks", []),
        "visited_domains": env.get("visitedDomains", []),
        "sync_seed": seed_int,
        "sync_identity": identity,
        "fingerprint": fingerprint,
    }
    profile.update(account_from_sync(env))
    if env.get("cookies"):
        # Written into the browser by the extension on next launch.
        profile["pending_cookies"] = env["cookies"]
    return profile


# ------------------------------------------------------------------ groups
# Profile-side group dict: {uuid, name, member_uuids, created_at, updated_at,
# messages:[{id, ts, sender, text}]}. Sync keys: memberUuids / createdAt /
# updatedAt. Members are environment UUIDs and may span platforms.
def _normalize_messages(messages):
    """Dedupe by id (keep the copy with the larger ts), sort by ts."""
    by_id = {}
    for m in messages or []:
        if not isinstance(m, dict):
            continue
        sender = m.get("sender")
        msg = {
            "id": str(m.get("id") or uuid_mod.uuid4()),
            "ts": _coerce_ms(m.get("ts")),
            "sender": "我" if sender is None else str(sender),
            "text": "" if m.get("text") is None else str(m.get("text")),
        }
        cur = by_id.get(msg["id"])
        if cur is None or msg["ts"] > cur["ts"]:
            by_id[msg["id"]] = msg
    return sorted(by_id.values(), key=lambda m: (m["ts"], m["id"]))


def _member_uuids(group):
    members = group.get("member_uuids")
    if members is None:
        members = group.get("memberUuids")
    seen, out = set(), []
    for u in members or []:
        u = str(u)
        if u and u not in seen:
            seen.add(u)
            out.append(u)
    return out


def group_to_sync(group):
    """Profile-side group dict -> sync group dict."""
    return {
        "uuid": str(group.get("uuid") or uuid_mod.uuid4()),
        "name": str(group.get("name") or ""),
        "memberUuids": _member_uuids(group),
        "createdAt": _coerce_ms(group.get("created_at",
                                           group.get("createdAt"))),
        "updatedAt": _coerce_ms(group.get("updated_at",
                                           group.get("updatedAt"))),
        "messages": _normalize_messages(group.get("messages")),
    }


def group_from_sync(group):
    """Sync group dict (either key style tolerated) -> profile-side dict."""
    return {
        "uuid": str(group.get("uuid") or uuid_mod.uuid4()),
        "name": str(group.get("name") or ""),
        "member_uuids": _member_uuids(group),
        "created_at": _coerce_ms(group.get("createdAt",
                                            group.get("created_at"))),
        "updated_at": _coerce_ms(group.get("updatedAt",
                                            group.get("updated_at"))),
        "messages": _normalize_messages(group.get("messages")),
    }


def merge_groups(local_groups, incoming_groups):
    """Merge incoming sync groups into local profile-side groups by uuid.

    New groups are added; on conflict the side with the newer updatedAt
    wins for name/members, while messages from both sides are merged
    (deduped by id, sorted by ts). Returns (merged_profile_side, stats)
    with stats {added, updated, kept, messages_added}. Inputs are not
    mutated."""
    merged = [group_from_sync(g) for g in local_groups or []]
    by_uuid = {g["uuid"]: g for g in merged}
    stats = {"added": 0, "updated": 0, "kept": 0, "messages_added": 0}
    for raw in incoming_groups or []:
        if not isinstance(raw, dict):
            continue
        incoming = group_from_sync(raw)
        cur = by_uuid.get(incoming["uuid"])
        if cur is None:
            merged.append(incoming)
            by_uuid[incoming["uuid"]] = incoming
            stats["added"] += 1
            continue
        known_ids = {m["id"] for m in cur["messages"]}
        stats["messages_added"] += sum(
            1 for m in incoming["messages"] if m["id"] not in known_ids)
        messages = _normalize_messages(cur["messages"] + incoming["messages"])
        created = [t for t in (cur["created_at"], incoming["created_at"]) if t]
        if incoming["updated_at"] > cur["updated_at"]:
            winner = incoming
            stats["updated"] += 1
        else:
            winner = cur
            stats["kept"] += 1
        winner["messages"] = messages
        winner["created_at"] = min(created) if created else 0
        winner["updated_at"] = max(cur["updated_at"], incoming["updated_at"])
        merged[merged.index(cur)] = winner
        by_uuid[winner["uuid"]] = winner
    return merged, stats


# ------------------------------------------------------------------ export
def build_export(profiles, include_cookies=True, app="desktop", groups=None,
                 proxy_pool=None):
    root = {
        "format": FORMAT,
        "version": VERSION,
        "exportedAt": now_ms(),
        "app": app,
        "environments": [profile_to_sync_env(p, include_cookies) for p in profiles],
    }
    if groups is not None:
        root["groups"] = [group_to_sync(g) for g in groups]
    if proxy_pool is not None:
        root["proxyPool"] = proxypool.normalize_pool(proxy_pool)
    return json.dumps(root, ensure_ascii=False, indent=2)


def _parse_root(text):
    root = json.loads(text)
    if not isinstance(root, dict) or root.get("format") != FORMAT:
        raise ValueError("不是本应用的导出文件（format 不匹配）")
    if int(root.get("version", 0)) > VERSION:
        raise ValueError(f"导出文件版本 v{root.get('version')} 高于本应用支持的 v{VERSION}")
    return root


def parse_export(text):
    root = _parse_root(text)
    envs = root.get("environments")
    if not isinstance(envs, list):
        raise ValueError("导出文件缺少 environments")
    return envs


def parse_groups(text):
    """Sync-format groups from an export file; [] when absent (old files)."""
    root = _parse_root(text)
    groups = root.get("groups")
    if not isinstance(groups, list):
        return []
    return [group_to_sync(group_from_sync(g)) for g in groups
            if isinstance(g, dict)]


def parse_proxy_pool(text):
    """Sync-format proxy pool from an export file; empty pool when absent
    (old files without the proxyPool key import without error)."""
    root = _parse_root(text)
    return proxypool.normalize_pool(root.get("proxyPool"))


def merge_proxy_pool(local_pool, incoming_pool):
    """Merge incoming proxy pool into local by id, newer updatedAt wins.
    Returns (merged_pool, stats) — see proxypool.merge_pool."""
    return proxypool.merge_pool(local_pool, incoming_pool)


# ------------------------------------------------------------------- merge
def preview(local_profiles, incoming_envs):
    by_uuid = {profile_uuid(p): p for p in local_profiles}
    new = conflict = newer = 0
    for env in incoming_envs:
        cur = by_uuid.get(env.get("uuid"))
        if cur is None:
            new += 1
        else:
            conflict += 1
            if int(env.get("updatedAt") or 0) > int(cur.get("updated_at") or 0):
                newer += 1
    return {"new": new, "conflict": conflict, "import_newer": newer,
            "total": len(incoming_envs)}


def merge(local_profiles, incoming_envs, policy="keep"):
    """policy: keep | overwrite | copy. Returns (merged_profiles, stats)."""
    merged = list(local_profiles)
    by_uuid = {profile_uuid(p): p for p in merged}
    stats = {"added": 0, "overwritten": 0, "kept": 0, "copied": 0}
    for env in incoming_envs:
        cur = by_uuid.get(env.get("uuid"))
        if cur is None:
            prof = sync_env_to_profile(env)
            merged.append(prof)
            by_uuid[prof["uuid"]] = prof
            stats["added"] += 1
        elif policy == "keep":
            stats["kept"] += 1
        elif policy == "overwrite":
            prof = sync_env_to_profile(env)
            prof["id"] = cur["id"]  # keep local browser data dir
            merged[merged.index(cur)] = prof
            by_uuid[prof["uuid"]] = prof
            stats["overwritten"] += 1
        elif policy == "copy":
            prof = sync_env_to_profile(env)
            prof["uuid"] = str(uuid_mod.uuid4())
            prof["name"] = prof["name"] + "（导入副本）"
            prof["updated_at"] = now_ms()
            merged.append(prof)
            by_uuid[prof["uuid"]] = prof
            stats["copied"] += 1
        else:
            raise ValueError(f"未知冲突策略: {policy}")
    return merged, stats
