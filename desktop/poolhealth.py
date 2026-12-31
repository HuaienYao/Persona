"""代理池连通性健康（v0.5.4.3，与手机版 PoolHealth 同口径）。

打开程序后台轻量探测每个池节点（经节点自身转发，绝不直连回退，
不串扰账号出口），结果按链接缓存 30 分钟，避免每次打开全测。
纯逻辑可单测；实际探测由 ipquality.check_connectivity 完成。
"""
import time

UNKNOWN, CHECKING, OK, FAIL = 0, 1, 2, 3
TTL_MS = 30 * 60 * 1000
MAX_PARALLEL = 3
TIMEOUT = 6
PROBE_HOST = "www.gstatic.com"


def now_ms():
    return int(time.time() * 1000)


def key_of(link):
    """缓存键：链接去掉 #显示名（与手机版 dedupeKey 一致）。"""
    s = str(link or "").strip()
    return s.split("#", 1)[0]


def needs_check(entry, now, force=False):
    if force:
        return True
    if not entry:
        return True
    if entry.get("status") == CHECKING:
        return False
    if entry.get("status") == UNKNOWN:
        return True
    return now - int(entry.get("at") or 0) >= TTL_MS


def due_nodes(nodes, cache, now, force=False):
    out = []
    for n in nodes or []:
        link = str(n.get("link") or "").strip()
        if not link:
            continue
        if needs_check((cache or {}).get(key_of(link)), now, force):
            out.append(n)
    return out


def summary(nodes, cache):
    """[ok, fail, checking, unknown]"""
    r = [0, 0, 0, 0]
    for n in nodes or []:
        e = (cache or {}).get(key_of(n.get("link")))
        s = e.get("status", UNKNOWN) if e else UNKNOWN
        r[{OK: 0, FAIL: 1, CHECKING: 2}.get(s, 3)] += 1
    return r


def for_account_link(link, cache):
    if not str(link or "").strip() or not cache:
        return None
    return cache.get(key_of(link))


def label(entry, en=False):
    if not entry or entry.get("status") == UNKNOWN:
        return "Not checked" if en else "未检测"
    s = entry.get("status")
    if s == CHECKING:
        return "Checking…" if en else "检测中…"
    if s == OK:
        ms = entry.get("millis", -1)
        return ("● Reachable" if en else "● 连通") + (
            f" · {int(ms)}ms" if ms is not None and ms >= 0 else "")
    if s == FAIL:
        return "● Unreachable" if en else "● 连不上"
    return "Not checked" if en else "未检测"
