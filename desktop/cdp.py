#!/usr/bin/env python3
"""
千面 Persona（电脑版）Chrome DevTools Protocol 客户端。

只依赖 Python 标准库，Win/Mac 双平台。供 webui 通过 Chrome 的
--remote-debugging-port 连接已启动的环境页面：

  - 最小 WebSocket 客户端（ws://127.0.0.1，握手 / masked 帧 /
    分片与大帧接收 / ping-pong / close / 超时），不依赖第三方库；
  - CDPClient.call / evaluate；
  - /json/* HTTP 辅助（列标签、新建、关闭、存活探测）；
  - 三段高层页面脚本（纯 JS 字符串常量，方便单测）：
      APPROVAL_DETECT_JS  只读扫描审批按钮，绝不点击；
      broadcast_fill_js   广播填充输入框，绝不发送；
      QUOTA_STEP_JS       白名单导航一步读额度，黑名单永不点。

安全约定：审批只提醒不代点；广播只填充不发送；额度导航只点
白名单精确文本（更多/设置/通用/使用情况 及英文），每步只点一个。
"""

import base64
import hashlib
import http.client
import json
import os
import re
import socket
import struct
import threading
import time
from urllib.parse import quote, urlparse

_WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_MAX_FRAME_PAYLOAD = 128 * 1024 * 1024  # 单帧上限，防异常大帧吃光内存
_OP_CONTINUATION = 0x0
_OP_TEXT = 0x1
_OP_BINARY = 0x2
_OP_CLOSE = 0x8
_OP_PING = 0x9
_OP_PONG = 0xA
_KNOWN_OPCODES = (_OP_CONTINUATION, _OP_TEXT, _OP_BINARY,
                  _OP_CLOSE, _OP_PING, _OP_PONG)


class CDPError(Exception):
    """CDP / WebSocket / HTTP 辅助的统一异常。"""


class CDPTimeout(CDPError, TimeoutError):
    """等待响应超时（同时是 TimeoutError，方便调用方 except）。"""


# ---------------------------------------------------------------------------
# WebSocket 帧编解码（纯函数，方便单测）
# ---------------------------------------------------------------------------

def encode_frame(payload, opcode=_OP_TEXT, fin=True, mask_key=None):
    """把 payload 编成一帧 bytes。

    客户端发帧必须 masked：mask_key=None 时随机生成 4 字节掩码；
    传 4 字节 bytes 用指定掩码（单测）；传 b"" 表示不掩码
    （仅用于单测里模拟服务端帧，真实客户端发送不要用）。
    """
    if isinstance(payload, str):
        payload = payload.encode("utf-8")
    else:
        payload = bytes(payload)
    if mask_key is None:
        mask_key = os.urandom(4)
    elif mask_key and len(mask_key) != 4:
        raise ValueError("mask_key 必须是 4 字节或 b''")
    first = (0x80 if fin else 0x00) | (opcode & 0x0F)
    mask_bit = 0x80 if mask_key else 0x00
    length = len(payload)
    if length < 126:
        header = struct.pack("!BB", first, mask_bit | length)
    elif length <= 0xFFFF:
        header = struct.pack("!BBH", first, mask_bit | 126, length)
    else:
        header = struct.pack("!BBQ", first, mask_bit | 127, length)
    if not mask_key:
        return header + payload
    masked = bytes(b ^ mask_key[i % 4] for i, b in enumerate(payload))
    return header + bytes(mask_key) + masked


def _try_parse_frame(buf):
    """从 buf 头部解析一帧。

    返回 (fin, opcode, payload_bytes, consumed)；数据不完整返回 None；
    协议错误（未知 opcode / 控制帧分片或超长 / 帧过大）抛 CDPError。
    """
    if len(buf) < 2:
        return None
    first, second = buf[0], buf[1]
    fin = bool(first & 0x80)
    opcode = first & 0x0F
    masked = bool(second & 0x80)
    length = second & 0x7F
    offset = 2
    if length == 126:
        if len(buf) < offset + 2:
            return None
        length = struct.unpack_from("!H", buf, offset)[0]
        offset += 2
    elif length == 127:
        if len(buf) < offset + 8:
            return None
        length = struct.unpack_from("!Q", buf, offset)[0]
        offset += 8
    if opcode not in _KNOWN_OPCODES:
        raise CDPError(f"未知 WebSocket opcode: {opcode}")
    if opcode >= 0x8 and (not fin or length > 125):
        raise CDPError("非法控制帧（分片或 payload 超过 125 字节）")
    if length > _MAX_FRAME_PAYLOAD:
        raise CDPError(f"WebSocket 帧过大: {length} 字节")
    mask_key = b""
    if masked:
        if len(buf) < offset + 4:
            return None
        mask_key = bytes(buf[offset:offset + 4])
        offset += 4
    if len(buf) < offset + length:
        return None
    payload = bytes(buf[offset:offset + length])
    if mask_key:
        payload = bytes(b ^ mask_key[i % 4] for i, b in enumerate(payload))
    return fin, opcode, payload, offset + length


class _WebSocket:
    """已完成握手的最小 WebSocket 连接（文本消息收发）。"""

    def __init__(self, sock, buffered=b""):
        self._sock = sock
        self._buf = bytearray(buffered)  # 握手响应后多读到的字节
        self._closed = False
        self._send_lock = threading.Lock()

    # -- 发送 -------------------------------------------------------------
    def _send_frame(self, opcode, payload=b""):
        if self._closed:
            raise CDPError("WebSocket 已关闭")
        frame = encode_frame(payload, opcode=opcode)
        with self._send_lock:
            try:
                self._sock.sendall(frame)
            except OSError as exc:
                self._closed = True
                raise CDPError(f"WebSocket 发送失败: {exc}") from exc

    def send_text(self, text):
        self._send_frame(_OP_TEXT, text.encode("utf-8"))

    # -- 接收 -------------------------------------------------------------
    def _recv_frame(self, deadline):
        while True:
            parsed = _try_parse_frame(self._buf)
            if parsed is not None:
                fin, opcode, payload, consumed = parsed
                del self._buf[:consumed]
                return fin, opcode, payload
            if deadline is not None:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise CDPTimeout("等待 WebSocket 数据超时")
                self._sock.settimeout(remaining)
            else:
                self._sock.settimeout(None)
            try:
                chunk = self._sock.recv(65536)
            except socket.timeout as exc:
                raise CDPTimeout("等待 WebSocket 数据超时") from exc
            except OSError as exc:
                self._closed = True
                raise CDPError(f"WebSocket 接收失败: {exc}") from exc
            if not chunk:
                self._closed = True
                raise CDPError("WebSocket 连接已被对端关闭")
            self._buf += chunk

    def recv_text(self, deadline=None):
        """收一条完整文本消息：拼分片、自动回 pong、处理 close。"""
        fragments = bytearray()
        started = False
        while True:
            fin, opcode, payload = self._recv_frame(deadline)
            if opcode == _OP_PING:
                self._send_frame(_OP_PONG, payload)
                continue
            if opcode == _OP_PONG:
                continue
            if opcode == _OP_CLOSE:
                try:
                    self._send_frame(_OP_CLOSE, payload[:2])
                except CDPError:
                    pass
                self._closed = True
                raise CDPError("WebSocket 已被对端关闭")
            if opcode in (_OP_TEXT, _OP_BINARY):
                if started:
                    raise CDPError("分片消息未结束又收到新数据帧")
                started = True
                fragments += payload
            elif opcode == _OP_CONTINUATION:
                if not started:
                    raise CDPError("收到无起始帧的 continuation 帧")
                fragments += payload
            if fin and started:
                try:
                    return bytes(fragments).decode("utf-8")
                except UnicodeDecodeError as exc:
                    raise CDPError(f"WebSocket 消息不是 UTF-8: {exc}") from exc

    def close(self):
        if self._closed:
            try:
                self._sock.close()
            except OSError:
                pass
            return
        try:
            self._send_frame(_OP_CLOSE, struct.pack("!H", 1000))
        except CDPError:
            pass
        self._closed = True
        try:
            self._sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self._sock.close()
        except OSError:
            pass


def _ws_connect(ws_url, timeout=10):
    """连接 ws://host:port/path 并完成握手，返回 _WebSocket。"""
    parsed = urlparse(ws_url)
    if parsed.scheme != "ws":
        raise CDPError(f"只支持 ws:// 地址（本机调试端口）: {ws_url!r}")
    host = parsed.hostname
    if not host:
        raise CDPError(f"ws_url 缺少主机名: {ws_url!r}")
    port = parsed.port or 80
    path = parsed.path or "/"
    if parsed.query:
        path += "?" + parsed.query
    deadline = None if timeout is None else time.monotonic() + timeout
    try:
        sock = socket.create_connection((host, port), timeout=timeout)
    except OSError as exc:
        raise CDPError(f"连接 {host}:{port} 失败: {exc}") from exc
    try:
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        host_header = host if port == 80 else f"{host}:{port}"
        request = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host_header}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n"
            "\r\n"
        )
        sock.sendall(request.encode("ascii"))
        buf = bytearray()
        while b"\r\n\r\n" not in buf:
            if deadline is not None:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise CDPTimeout("WebSocket 握手超时")
                sock.settimeout(remaining)
            try:
                chunk = sock.recv(4096)
            except socket.timeout as exc:
                raise CDPTimeout("WebSocket 握手超时") from exc
            if not chunk:
                raise CDPError("WebSocket 握手时连接被关闭")
            buf += chunk
            if len(buf) > 65536:
                raise CDPError("WebSocket 握手响应过大")
        head, _, leftover = bytes(buf).partition(b"\r\n\r\n")
        lines = head.decode("iso-8859-1").split("\r\n")
        if " 101" not in lines[0]:
            raise CDPError(f"WebSocket 握手被拒绝: {lines[0]}")
        expected = base64.b64encode(
            hashlib.sha1((key + _WS_GUID).encode("ascii")).digest()
        ).decode("ascii")
        accept = None
        for line in lines[1:]:
            name, _, value = line.partition(":")
            if name.strip().lower() == "sec-websocket-accept":
                accept = value.strip()
                break
        if accept != expected:
            raise CDPError("WebSocket 握手 Sec-WebSocket-Accept 校验失败")
    except BaseException:
        try:
            sock.close()
        except OSError:
            pass
        raise
    return _WebSocket(sock, leftover)


# ---------------------------------------------------------------------------
# CDP 客户端
# ---------------------------------------------------------------------------

class CDPClient:
    """一个页面 target 的 CDP 连接（webSocketDebuggerUrl）。"""

    def __init__(self, ws_url, timeout=10):
        self.ws_url = ws_url
        self._ws = _ws_connect(ws_url, timeout=timeout)
        self._next_id = 0
        self._lock = threading.Lock()
        self._closed = False

    def __enter__(self):
        return self

    def __exit__(self, *exc_info):
        self.close()
        return False

    def call(self, method, params=None, timeout=10):
        """发一条 CDP 命令，返回 result dict；协议 error 抛 CDPError。

        期间收到的事件（无 id 或 id 不匹配）跳过。timeout 秒内没等到
        响应抛 CDPTimeout；timeout=None 表示一直等。
        """
        with self._lock:
            if self._closed:
                raise CDPError("CDPClient 已关闭")
            self._next_id += 1
            msg_id = self._next_id
            payload = json.dumps(
                {"id": msg_id, "method": method, "params": params or {}},
                ensure_ascii=False,
            )
            deadline = None if timeout is None else time.monotonic() + timeout
            try:
                self._ws.send_text(payload)
                while True:
                    text = self._ws.recv_text(deadline)
                    try:
                        msg = json.loads(text)
                    except ValueError:
                        continue
                    if not isinstance(msg, dict) or msg.get("id") != msg_id:
                        continue  # 事件或别的响应，跳过
                    if "error" in msg:
                        err = msg.get("error") or {}
                        detail = err.get("message") or str(err)
                        code = err.get("code")
                        suffix = f" (code {code})" if code is not None else ""
                        raise CDPError(f"{method} 失败: {detail}{suffix}")
                    result = msg.get("result")
                    return result if isinstance(result, dict) else {}
            except CDPError:
                if self._ws._closed:
                    self._closed = True
                raise

    def evaluate(self, expression, timeout=10):
        """在页面里执行 JS 表达式，返回 JS 返回值（returnByValue）。

        awaitPromise=True，Promise 会等它 resolve。JS 抛异常时抛
        CDPError，消息带异常描述；返回 undefined 时返回 None。
        """
        result = self.call(
            "Runtime.evaluate",
            {
                "expression": expression,
                "returnByValue": True,
                "awaitPromise": True,
            },
            timeout=timeout,
        )
        exc = result.get("exceptionDetails")
        if exc:
            inner = exc.get("exception") or {}
            desc = inner.get("description") or exc.get("text") or "JS 异常"
            raise CDPError(str(desc))
        remote = result.get("result") or {}
        if remote.get("subtype") == "error":
            raise CDPError(str(remote.get("description") or "JS 异常"))
        return remote.get("value")

    def close(self):
        """关闭连接（幂等）。"""
        self._closed = True
        self._ws.close()


# ---------------------------------------------------------------------------
# /json/* HTTP 辅助
# ---------------------------------------------------------------------------

def _http_request(port, method, path, timeout):
    """对 127.0.0.1:{port} 发一个 HTTP 请求，返回 (status, 解析后的 body)。

    body 能解析成 JSON 就返回对象，否则返回文本。连接层错误抛 CDPError。
    """
    conn = http.client.HTTPConnection("127.0.0.1", int(port), timeout=timeout)
    try:
        conn.request(method, path)
        resp = conn.getresponse()
        raw = resp.read()
        status = resp.status
    except (OSError, http.client.HTTPException) as exc:
        raise CDPError(f"{method} http://127.0.0.1:{port}{path} 失败: {exc}") from exc
    finally:
        conn.close()
    text = raw.decode("utf-8", "replace")
    try:
        return status, json.loads(text)
    except ValueError:
        return status, text


def list_targets(port, timeout=3):
    """GET /json/list，返回 target dict 列表。"""
    status, body = _http_request(port, "GET", "/json/list", timeout)
    if status != 200 or not isinstance(body, list):
        raise CDPError(f"/json/list 返回异常: HTTP {status} {body!r:.200}")
    return body


def page_targets(port, timeout=3):
    """只返回 type=page 且带 webSocketDebuggerUrl 的 target。"""
    return [
        t for t in list_targets(port, timeout=timeout)
        if isinstance(t, dict)
        and t.get("type") == "page"
        and t.get("webSocketDebuggerUrl")
    ]


def new_tab(port, url, timeout=5):
    """新建标签页打开 url，返回新 target dict。

    注意：/json/new 建的是前台激活标签，浏览器会切过去打扰用户；
    后台任务（如额度刷新）请用 new_background_tab，不要用这个。
    新版 Chrome 要求 PUT /json/new?{url}，旧版只认 GET，PUT 非 200
    时回退 GET。
    """
    path = "/json/new?" + quote(str(url), safe="")
    status, body = _http_request(port, "PUT", path, timeout)
    if status != 200:
        status, body = _http_request(port, "GET", path, timeout)
    if status != 200 or not isinstance(body, dict):
        raise CDPError(f"/json/new 返回异常: HTTP {status} {body!r:.200}")
    return body


def browser_ws_url(port, timeout=3):
    """GET /json/version 取浏览器级 webSocketDebuggerUrl，没有返回 None。"""
    try:
        status, body = _http_request(port, "GET", "/json/version", timeout)
    except CDPError:
        return None
    if status == 200 and isinstance(body, dict):
        ws = body.get("webSocketDebuggerUrl")
        if ws:
            return str(ws)
    return None


def _browser_call(port, method, params, timeout=5):
    """经浏览器级 CDP 连接发一条命令（如 Target.createTarget）。"""
    ws = browser_ws_url(port, timeout=min(timeout, 3))
    if not ws:
        raise CDPError("拿不到浏览器级 CDP 地址（/json/version 无 "
                       "webSocketDebuggerUrl）")
    client = CDPClient(ws, timeout=timeout)
    try:
        return client.call(method, params, timeout=timeout)
    finally:
        client.close()


def new_background_tab(port, url, timeout=5):
    """新建不激活的后台标签打开 url，返回 target dict（含 ws 地址）。

    走浏览器级 Target.createTarget(background=True)：标签在后台
    创建、不抢焦点、不切到前台（Mac 上 /json/new 会把窗口切过去）。
    失败直接抛 CDPError，绝不回退 /json/new 前台标签打扰用户；
    已创建但拿不到 ws 地址时先关掉再抛，不留残留标签。
    """
    result = _browser_call(
        port, "Target.createTarget",
        {"url": str(url), "background": True}, timeout=timeout)
    target_id = result.get("targetId") if isinstance(result, dict) else None
    if not target_id:
        raise CDPError(f"Target.createTarget 未返回 targetId: {result!r:.200}")
    deadline = time.monotonic() + timeout
    try:
        while True:
            for t in list_targets(port, timeout=3):
                if (isinstance(t, dict) and t.get("id") == target_id
                        and t.get("webSocketDebuggerUrl")):
                    return t
            if time.monotonic() >= deadline:
                raise CDPError("后台标签已创建但一直拿不到调试地址")
            time.sleep(0.2)
    except BaseException:
        try:
            close_tab(port, target_id)
        except Exception:
            pass
        raise


def close_tab(port, target_id, timeout=3):
    """关闭 target_id 对应的标签页；成功 True，否则 False。

    先走浏览器级 Target.closeTarget（对后台标签同样有效），
    不行再回退 HTTP /json/close，双通道确保不留残留标签。
    """
    try:
        result = _browser_call(
            port, "Target.closeTarget", {"targetId": str(target_id)},
            timeout=timeout)
        if isinstance(result, dict) and result.get("success"):
            return True
    except Exception:
        pass
    try:
        path = "/json/close/" + quote(str(target_id), safe="")
        status, _body = _http_request(port, "GET", path, timeout)
        return status == 200
    except Exception:
        return False


def is_alive(port, timeout=0.5):
    """快速探测调试端口是否活着（GET /json/version），任何失败都 False。"""
    try:
        status, _body = _http_request(port, "GET", "/json/version", timeout)
    except Exception:
        return False
    return status == 200


# ---------------------------------------------------------------------------
# 高层页面脚本（纯 JS 字符串常量 + 解析函数）
# ---------------------------------------------------------------------------

# 只读扫描审批按钮：只报告、不操作页面。文本 trim 后等于关键词，或以
# 关键词开头且长度 <= 12；排除“允许通知”这类无关按钮。
APPROVAL_DETECT_JS = r"""
(() => {
  const KEYWORDS = ['允许', '允許', '批准', '許可', '承認', 'Allow', 'Approve', '허용', '승인'];
  const EXCLUDE = ['通知', 'notification', '麦克风', '麥克風', 'マイク', '마이크',
    '摄像头', '攝影機', '攝像頭', 'カメラ', '카메라',
    '剪贴板', '剪貼簿', '剪貼板', 'クリップボード', '클립보드'];
  const NEG = ['不许', '不允許', '不允许', '不許可', '許可しない', '拒绝', '拒絕', '拒否', '거부', 'don\'t allow', 'disallow'];
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    if (!r || r.width <= 0 || r.height <= 0) return false;
    const s = window.getComputedStyle(el);
    return s.display !== 'none' && s.visibility !== 'hidden' && s.opacity !== '0';
  };
  const textOf = (el) => ((el.innerText || el.textContent || el.value ||
    el.getAttribute('aria-label') || '') + '').trim().replace(/\s+/g, ' ');
  const texts = [];
  const els = document.querySelectorAll('button, [role="button"]');
  for (const el of els) {
    if (!visible(el)) continue;
    const t = textOf(el);
    if (!t || t.length > 12) continue;
    const low = t.toLowerCase();
    if (EXCLUDE.some((x) => low.includes(x))) continue;
    if (NEG.some((x) => low.includes(x))) continue;
    const hit = KEYWORDS.some((k) => t === k ||
      (t.length <= 12 && (low.startsWith(k.toLowerCase()) || low.includes(k.toLowerCase()))));
    if (hit && !texts.includes(t)) texts.push(t);
  }
  return {found: texts.length > 0, texts: texts};
})()
""".strip()

DEFAULT_APPROVAL_KEYWORDS = "允许,允許,批准,許可,承認,Allow,Approve,허용"


def parse_approval_keywords(keywords=None):
    """解析逗号/分号分隔的审批按钮关键词，空时回退默认值。"""
    raw = DEFAULT_APPROVAL_KEYWORDS if keywords is None else str(keywords)
    out = [x.strip() for x in re.split(r"[,，;；]+", raw) if x.strip()]
    return out or ["允许", "允許", "批准", "許可", "承認", "Allow", "Approve", "허용"]


# Muse 自动审批脚本模板：
# - 仅在 muse.ai（或显式放开域名测试时）定位审批卡上的允许/批准按钮（支持简繁中文、英文、日语、韩语等）；
# - 先排除否定词（不允许/許可しない/Don't allow）与通知/定位/麦克风/摄像头/剪贴板/Cookie 等权限提示；
# - 必须满足审批上下文或同容器内存在拒绝/取消配对按钮，防止误点；
# - 优先选精确/单次允许（如「允許一次」「1回のみ許可」「Allow once」），打 3 秒冷却标记后返回视口坐标。
MUSE_AUTO_APPROVE_JS_TEMPLATE = r"""
(() => {
  const RAW_KEYWORDS = __KEYWORDS_JSON__;
  const MUSE_ONLY = __MUSE_ONLY__;
  const host = (location.hostname || '').toLowerCase();
  if (MUSE_ONLY && !(host === 'muse.ai' || host.endsWith('.muse.ai'))) {
    return {action: 'skip_domain', host};
  }
  const SYN = [['允许', '允許'], ['确认', '確認'], ['授权', '授權']];
  const ALLOW_GRP = ['允许', '允許', '許可', 'allow', '허용'];
  const APPROVE_GRP = ['批准', '承認', 'approve', '승인'];
  const KEYWORDS = [];
  const addKw = (v) => { if (v && !KEYWORDS.includes(v)) KEYWORDS.push(v); };
  for (const k of RAW_KEYWORDS) {
    if (!k) continue;
    addKw(k);
    for (const [a, b] of SYN) {
      if (k.includes(a)) addKw(k.replaceAll(a, b));
      if (k.includes(b)) addKw(k.replaceAll(b, a));
    }
    const kl = k.toLowerCase();
    if (ALLOW_GRP.some((x) => kl === x)) ALLOW_GRP.forEach(addKw);
    if (APPROVE_GRP.some((x) => kl === x)) APPROVE_GRP.forEach(addKw);
  }
  const EXCLUDE = ['通知', 'notification', 'cookie', '位置', 'location', '位置情報', '위치',
    '麦克风', '麥克風', 'microphone', 'マイク', '마이크',
    '摄像头', '攝影機', '攝像頭', 'camera', 'カメラ', '카메라',
    '剪贴板', '剪貼簿', '剪貼板', 'clipboard', 'クリップボード', '클립보드'];
  const CTX_WORDS = ['审批', '審批', '批准', '允许', '允許', '权限', '權限',
    '请求', '請求', '授权', '授權', '确认', '確認', '分享资讯', '分享資訊',
    '分享信息', '需要批准', '工具', '命令', '执行', '執行',
    '許可', '承認', '権限', 'リクエスト', '要求', '共有', '情報', 'ツール',
    'コマンド', '実行', '確認', '承認が必要',
    '허용', '승인', '권한', '요청', '공유', '도구', '명령', '실행', '확인',
    'approve', 'approval', 'permission', 'allow', 'share',
    'request', 'consent', 'tool', 'command', 'execute', 'run'];
  const REJECT_WORDS = ['拒绝', '拒絕', '不允许', '不允許', '不批准', '不同意',
    '取消', '否认', '否認', '驳回', '駁回', '禁止',
    '拒否', '許可しない', '不許可', '承認しない', 'キャンセル', 'ブロック', '却下', '同意しない',
    '거부', '거절', '허용 안 함', '허용안함', '허용하지 않음', '취소', '차단',
    'deny', 'decline', 'reject', 'cancel', 'disallow', "don't allow", 'do not allow', 'block', 'refuse'];
  const ONCE_WORDS = ['一次', 'once', '今回のみ', '1回のみ', '今回だけ', '1回だけ', '한 번', '한번', '이번만'];
  const ALWAYS_WORDS = ['一律', 'always', '常に', 'いつも', '항상', '모든', '永遠', '永久'];
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    if (!r || r.width < 20 || r.height < 14) return false;
    const s = window.getComputedStyle(el);
    return s.display !== 'none' && s.visibility !== 'hidden'
      && s.opacity !== '0' && s.pointerEvents !== 'none';
  };
  const disabled = (el) => !!el.disabled
    || (el.getAttribute && el.getAttribute('aria-disabled') === 'true');
  const textOf = (el) => ((el.innerText || el.textContent || el.value
    || el.getAttribute('aria-label') || '') + '').trim().replace(/\s+/g, ' ');
  const SEL = 'button, [role="button"], input[type="button"], input[type="submit"]';
  const collectButtons = (root, out, seen) => {
    if (!root || !root.querySelectorAll) return;
    for (const el of root.querySelectorAll(SEL)) {
      if (!seen.has(el)) { seen.add(el); out.push(el); }
    }
    for (const el of root.querySelectorAll('*')) {
      if (el.shadowRoot) collectButtons(el.shadowRoot, out, seen);
    }
  };
  const els = [];
  collectButtons(document, els, new Set());
  const now = Date.now();
  let best = null;
  for (const el of els) {
    if (!visible(el) || disabled(el)) continue;
    const ts = Number(el.dataset && el.dataset.personaApprTs || 0);
    if (ts && now - ts < 3000) continue;
    const t = textOf(el);
    if (!t || t.length > 24) continue;
    const low = t.toLowerCase();
    if (EXCLUDE.some((x) => low.includes(x))) continue;
    if (REJECT_WORDS.some((w) => low === w || low.includes(w))) continue;
    const exact = KEYWORDS.some((k) => low === k.toLowerCase());
    const prefix = !exact && t.length <= 24
      && KEYWORDS.some((k) => low.startsWith(k.toLowerCase()));
    const contains = !exact && !prefix && t.length <= 24
      && KEYWORDS.some((k) => low.includes(k.toLowerCase()));
    if (!exact && !prefix && !contains) continue;
    let node = el, ctx = '', hasReject = false;
    for (let d = 0; d < 6 && node; d++) {
      node = node.parentElement || (node.getRootNode && node.getRootNode().host) || null;
      if (!node) break;
      const nt = (node.innerText || node.textContent || '').trim();
      if (nt && nt.length > ctx.length) ctx = nt;
      const sibs = node.querySelectorAll ? node.querySelectorAll(SEL) : [];
      if (sibs.length >= 2 && sibs.length <= 8) {
        for (const s of sibs) {
          if (s === el || !visible(s)) continue;
          const st = textOf(s).toLowerCase();
          if (REJECT_WORDS.some((w) => st === w || st.startsWith(w) || st.includes(w))) {
            hasReject = true;
            break;
          }
        }
      }
      if (hasReject && ctx.length > 16) break;
    }
    const ctxLow = ctx.toLowerCase();
    const hasCtx = CTX_WORDS.some((w) => ctxLow.includes(w));
    if (!hasReject && !hasCtx) continue;
    let score = (exact ? 4 : prefix ? 1 : 0) + (hasReject ? 1 : 0);
    if (ONCE_WORDS.some((w) => low.includes(w))) score += 3;
    if (!ALWAYS_WORDS.some((w) => low.includes(w))) score += 2;
    if (!best || score > best.score) best = {el, t, hasReject, score};
  }
  if (!best) return {action: 'none', host};
  const {el, t, hasReject} = best;
  try {
    el.scrollIntoView({block: 'center', inline: 'center', behavior: 'instant'});
  } catch (e) {
    try { el.scrollIntoView(false); } catch (e2) {}
  }
  try { if (el.focus) el.focus({preventScroll: true}); } catch (e) {}
  const r = el.getBoundingClientRect();
  if (!r || r.width <= 0 || r.height <= 0) return {action: 'none', host};
  const tries = Number(el.dataset && el.dataset.personaApprTries || 0);
  if (el.dataset) {
    el.dataset.personaApprTs = String(now);
    el.dataset.personaApprTries = String(tries + 1);
  }
  return {
    action: 'click',
    label: t,
    x: Math.round(r.left + r.width / 2),
    y: Math.round(r.top + r.height / 2),
    host,
    has_reject: hasReject,
    tries,
    ts: String(now),
  };
})()
""".strip()


def muse_auto_approve_js(keywords=None, muse_only=True):
    """生成 Muse 自动审批探测并准备坐标点击的 JS 脚本。"""
    kws = json.dumps(parse_approval_keywords(keywords), ensure_ascii=False)
    return (MUSE_AUTO_APPROVE_JS_TEMPLATE
            .replace("__KEYWORDS_JSON__", kws, 1)
            .replace("__MUSE_ONLY__", "true" if muse_only else "false", 1))


def muse_auto_approve_fallback_js(ts_token=""):
    """当上一次 CDP 坐标点击未能触发时，退回 DOM click() 兜底点击。"""
    tok = json.dumps(str(ts_token or ""))
    return (
        "(() => { try {"
        f" const tok = {tok};"
        " const els = document.querySelectorAll('[data-persona-appr-ts]');"
        " for (const el of els) {"
        "   if (!tok || (el.dataset && el.dataset.personaApprTs === tok)) {"
        "     el.click(); return {clicked: true};"
        "   }"
        " }"
        " return {clicked: false};"
        "} catch (e) { return {clicked: false}; } })()"
    )


def dispatch_trusted_click(client, x, y, timeout=5):
    """通过 CDP Input.dispatchMouseEvent 发送真实左键点击（isTrusted=true）。"""
    px = int(round(float(x)))
    py = int(round(float(y)))
    client.call("Input.dispatchMouseEvent", {
        "type": "mouseMoved", "x": px, "y": py,
    }, timeout=timeout)
    client.call("Input.dispatchMouseEvent", {
        "type": "mousePressed", "x": px, "y": py,
        "button": "left", "buttons": 1, "clickCount": 1,
    }, timeout=timeout)
    client.call("Input.dispatchMouseEvent", {
        "type": "mouseReleased", "x": px, "y": py,
        "button": "left", "buttons": 0, "clickCount": 1,
    }, timeout=timeout)
    return True

# 广播填充模板：__TEXT_JSON__ 处由 broadcast_fill_js 安全嵌入 JSON 字符串。
# 只把文本填进可见的最大输入框（textarea / input / contenteditable /
# ProseMirror），填充后停住等用户自己处理。
BROADCAST_FILL_JS_TEMPLATE = r"""
(() => {
  const TEXT = __TEXT_JSON__;
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    if (!r || r.width <= 0 || r.height <= 0) return false;
    const s = window.getComputedStyle(el);
    return s.display !== 'none' && s.visibility !== 'hidden' && s.opacity !== '0';
  };
  const fireInput = (el) => {
    try {
      el.dispatchEvent(new InputEvent('input',
        {bubbles: true, inputType: 'insertText', data: TEXT}));
    } catch (e) {
      el.dispatchEvent(new Event('input', {bubbles: true}));
    }
  };
  const sel = 'textarea, input[type="text"], input:not([type]), ' +
    '[contenteditable="true"], [contenteditable=""], .ProseMirror, ' +
    '[role="textbox"]';
  let best = null;
  let bestArea = -1;
  for (const el of document.querySelectorAll(sel)) {
    if (!visible(el) || el.disabled || el.readOnly) continue;
    if (el.getAttribute && el.getAttribute('aria-disabled') === 'true') continue;
    const r = el.getBoundingClientRect();
    const area = r.width * r.height;
    if (area > bestArea) { best = el; bestArea = area; }
  }
  if (!best) return {ok: false, kind: null};
  best.focus();
  const tag = (best.tagName || '').toLowerCase();
  if (tag === 'textarea' || tag === 'input') {
    const proto = tag === 'textarea'
      ? window.HTMLTextAreaElement.prototype
      : window.HTMLInputElement.prototype;
    const desc = Object.getOwnPropertyDescriptor(proto, 'value');
    if (desc && desc.set) desc.set.call(best, TEXT);
    else best.value = TEXT;
    fireInput(best);
    return {ok: true, kind: tag};
  }
  let inserted = false;
  try {
    document.execCommand('selectAll', false, null);
    inserted = document.execCommand('insertText', false, TEXT);
  } catch (e) {
    inserted = false;
  }
  if (!inserted) {
    best.textContent = TEXT;
    fireInput(best);
  }
  return {ok: true, kind: 'contenteditable'};
})()
""".strip()


def broadcast_fill_js(text):
    """把 text 以 JSON 字符串安全嵌入广播填充脚本，返回完整 JS。"""
    encoded = json.dumps(str(text), ensure_ascii=False)
    encoded = encoded.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    return BROADCAST_FILL_JS_TEMPLATE.replace("__TEXT_JSON__", encoded, 1)


# 额度导航一步：页面已有“已使用 x% / used x%”就截取片段返回；
# 否则按白名单顺序精确匹配可见可点击元素、只点第一个命中的；
# 黑名单文本永不点；精确相等保证“更多”不会误点“更多选项”。
QUOTA_STEP_JS = r"""
(() => {
  const WHITELIST = ['更多', '设置', '通用', '使用情况',
                     'More', 'Settings', 'General', 'Usage'];
  const BLACKLIST = ['允许', '批准', '确认', '删除', '移除', '创建', '编辑',
                     '发送', '购买', '订阅', '升级', '退出', '注销',
                     'Allow', 'Approve', 'Confirm', 'Delete', 'Remove',
                     'Create', 'Edit', 'Send', 'Purchase', 'Buy',
                     'Subscribe', 'Upgrade', 'Log out', 'Logout', 'Sign out'];
  const bodyText = (document.body && document.body.innerText) || '';
  const m = bodyText.match(/已使用\s*\d+(?:\.\d+)?\s*%|used\s*\d+(?:\.\d+)?\s*%/i);
  if (m) {
    const start = Math.max(0, m.index - 200);
    const snippet = bodyText.slice(start, m.index + m[0].length + 800).trim();
    return {usage_text: snippet, clicked: null};
  }
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    if (!r || r.width <= 0 || r.height <= 0) return false;
    const s = window.getComputedStyle(el);
    return s.display !== 'none' && s.visibility !== 'hidden' && s.opacity !== '0';
  };
  const textOf = (el) => ((el.innerText || el.textContent || el.value ||
    el.getAttribute('aria-label') || '') + '').trim().replace(/\s+/g, ' ');
  const els = Array.from(document.querySelectorAll(
    'button, a, [role="button"], [role="menuitem"], [role="tab"], ' +
    '[role="link"], [role="option"], summary, ' +
    'input[type="button"], input[type="submit"]'));
  for (const label of WHITELIST) {
    const cands = [];
    for (const el of els) {
      if (!visible(el) || el.disabled) continue;
      if (el.getAttribute && el.getAttribute('aria-disabled') === 'true') continue;
      const t = textOf(el);
      const exact = (t === label) ||
        (t.toLowerCase() === label.toLowerCase());
      if (!exact) continue;
      const low = t.toLowerCase();
      if (BLACKLIST.some((b) => low.includes(b.toLowerCase()))) continue;
      const r = el.getBoundingClientRect();
      cands.push({el: el, area: r.width * r.height});
    }
    if (cands.length) {
      cands.sort((a, b) => a.area - b.area);
      cands[0].el.click();
      return {clicked: label, usage_text: null};
    }
  }
  return {clicked: null, usage_text: null};
})()
""".strip()


# ---------------------------------------------------------------------------
# 额度文本解析
# ---------------------------------------------------------------------------

_USED_RE = re.compile(
    r"(?:已使用|已用)\s*(\d+(?:\.\d+)?)\s*%"
    r"|\bused\s*(\d+(?:\.\d+)?)\s*%"
    r"|(\d+(?:\.\d+)?)\s*%\s*used\b",
    re.IGNORECASE,
)
_RESET_KEYWORD_RE = re.compile(
    r"周限额重置时间|限额重置时间|重置时间|重置日期|下次重置|重置"
    r"|reset\s+date|resets?|renews?|renewal",
    re.IGNORECASE,
)
_DATE_RE = re.compile(
    r"\d{4}[-/]\d{1,2}[-/]\d{1,2}(?:\s+\d{1,2}:\d{2})?"
    r"|\d{1,2}月\d{1,2}日(?:\s*(?:上午|下午)?\s*\d{1,2}:\d{2})?"
    r"|(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)[a-z]*\.?"
    r"\s+\d{1,2}(?:st|nd|rd|th)?(?:,\s*\d{4})?"
    r"|\d{1,2}\s+(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)"
    r"[a-z]*\.?(?:\s+\d{4})?",
    re.IGNORECASE,
)
_EXTRA_RE = re.compile(
    r"剩余\s*[\d,]+(?:\.\d+)?\s*亿\s*个?\s*词元"
    r"|[\d,]+(?:\.\d+)?\s*亿\s*个?\s*词元"
    r"|剩余\s*[\d,]+(?:\.\d+)?\s*个?\s*词元"
    r"|extra\s+[\d,]+(?:\.\d+)?\s*(?:credits?|tokens?)",
    re.IGNORECASE,
)


def _clean_num(value):
    """30.0 -> 30，33.333 -> 33.33（保留两位，方便 JSON 显示）。"""
    value = round(float(value), 2)
    return int(value) if value == int(value) else value


def parse_usage_text(text):
    """解析额度页文本，返回 dict 或 None（什么数字都没解析到）。

    返回 {used_percent, remaining_percent, reset_text, extra_text}：
      - 已使用 x% / used x% -> used_percent，remaining = 100 - used；
      - 重置日期（周限额重置时间：1月6日 / resets Jan 6 等）-> reset_text 原文；
      - 额外额度（剩余 x 亿个词元）-> extra_text 原文；
      - 没解析到的字段为 None；三样全无（无数字）返回 None。
    """
    if not text or not isinstance(text, str):
        return None
    used = None
    m = _USED_RE.search(text)
    if m:
        raw = next(g for g in m.groups() if g is not None)
        used = _clean_num(raw)
    reset_text = None
    km = _RESET_KEYWORD_RE.search(text)
    if km:
        window = text[km.start():km.start() + 80]
        dm = _DATE_RE.search(window)
        if dm:
            reset_text = re.sub(r"\s+", " ", window[:dm.end()]).strip()
        # No recognisable date after the keyword: leave reset_text
        # empty rather than showing a residual fragment.
    extra_text = None
    em = _EXTRA_RE.search(text)
    if em:
        extra_text = re.sub(r"\s+", " ", em.group(0)).strip()
    if used is None and reset_text is None and extra_text is None:
        return None
    return {
        "used_percent": used,
        "remaining_percent": None if used is None else _clean_num(100 - used),
        "reset_text": reset_text,
        "extra_text": extra_text,
    }


# ---------------------------------------------------------------------------
# 复用已有 muse.ai 标签只读额度（不开新标签、不导航、不点击用户页面）
# ---------------------------------------------------------------------------

def muse_tabs(port, timeout=3):
    """账号窗口里已有的 muse.ai 页面标签（不新建）。"""
    from urllib.parse import urlparse
    out = []
    for t in page_targets(port, timeout=timeout):
        try:
            host = (urlparse(t.get("url") or "").hostname or "").lower()
        except ValueError:
            continue
        if host == "muse.ai" or host.endswith(".muse.ai"):
            out.append(t)
    return out


# 只读：页面正文里已有用量文字才截取返回，绝不点击/导航。
QUOTA_READONLY_JS = r"""
(() => {
  const bodyText = (document.body && document.body.innerText) || '';
  const m = bodyText.match(/已使用\s*\d+(?:\.\d+)?\s*%|used\s*\d+(?:\.\d+)?\s*%/i);
  if (!m) return {usage_text: null};
  const start = Math.max(0, m.index - 200);
  return {usage_text: bodyText.slice(start, m.index + m[0].length + 800).trim()};
})()
""".strip()


def quota_api_fetch_js(path):
    """在已有 muse.ai 页上下文同源直读已学到的用量接口（带登录态）。

    path 只允许站内绝对路径，JS 侧再校验同源；不改页面、不导航。
    """
    p = str(path or "").strip()
    if not p.startswith("/") or p.startswith("//") or "://" in p:
        raise ValueError("额度接口路径不合法")
    return (
        "(async () => { try {"
        " const u = new URL(%s, location.href);"
        " if (u.origin !== location.origin) return {status: 0, body: ''};"
        " const r = await fetch(u.pathname, {credentials: 'include',"
        " headers: {'accept': 'application/json'}});"
        " const t = await r.text();"
        " return {status: r.status, body: t.slice(0, 20000)};"
        " } catch (e) { return {status: 0, body: ''}; } })()"
        % json.dumps(p))


def parse_usage_json(body):
    """解析用量接口 JSON（与安卓 parseMuseUsageJson 同规则），无数字返回 None。"""
    if not body or not isinstance(body, str):
        return None
    def num(keys):
        m = re.search(r'"(?:%s)"\s*:\s*(-?\d+(?:\.\d+)?)' % keys,
                      body, re.IGNORECASE)
        return float(m.group(1)) if m else None
    used = num(r"usedPercent|usagePercent|percentUsed|usedPercentage"
               r"|usagePercentage|used_percent|percent_used")
    if used is None:
        frac = num(r"usedFraction|usageFraction|usedRatio|usageRatio")
        if frac is not None:
            used = frac * 100 if frac <= 1 else frac
    if used is None:
        rem = num(r"remainingPercent|percentRemaining"
                  r"|remainingPercentage|remaining_percent")
        if rem is not None:
            used = 100 - rem
    if used is None:
        u = num(r"usedAmount|usedTokens|usedCredits|usedUnits|consumed")
        total = num(r"totalAmount|totalTokens|totalCredits|totalUnits"
                    r"|limit|quota")
        if u is not None and total:
            used = u / total * 100
    if used is None or used < 0 or used > 100:
        return None
    reset_text = None
    m = re.search(r'"(?:resetAt|resetsAt|reset_at|renewsAt|renewalDate'
                  r'|periodEnd|expiresAt)"\s*:\s*"(\d{4})-(\d{2})-(\d{2})',
                  body)
    if m:
        reset_text = "%d月%d日" % (int(m.group(2)), int(m.group(3)))
    extra = num(r"extraRemaining|extraCredits|creditsRemaining"
                r"|tokensRemaining|bonusRemaining|extraTokens")
    extra_text = None
    if extra and extra > 0:
        extra_text = ("剩余 %g 亿个词元" % (extra / 1e8) if extra >= 1e8
                      else "剩余 %g 词元" % extra)
    return {"used_percent": _clean_num(used),
            "remaining_percent": _clean_num(100 - used),
            "reset_text": reset_text, "extra_text": extra_text}
