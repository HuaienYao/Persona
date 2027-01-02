#!/usr/bin/env python3
"""千面 Persona 电脑版 Web UI（v0.5.4：界面按手机版重做）。

标准库本地服务：只监听 127.0.0.1 随机端口，随机 token 校验，
用本机 Chrome/Edge 的 --app 窗口打开（无浏览器时回退系统默认浏览器）。
不引入任何需 pip 安装的依赖，Windows/Mac 双击启动方式不变。

自动化（经 CDP，只对本程序启动的账号窗口）：
- 额度自动获取：后台标签白名单导航 更多→设置→通用 读「已使用 x%」
- 审批卡检测：只读扫描，卡片标红提醒，绝不自动点击
- 群聊广播：填入输入框，绝不发送
"""
import copy
import json
import os
import secrets
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

APP_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(APP_DIR))
import appearance  # noqa: E402
import cloudsync  # noqa: E402
import ipquality  # noqa: E402
import poolhealth  # noqa: E402
import proxypool  # noqa: E402
import singboxcore  # noqa: E402
import syncformat  # noqa: E402
import updatecheck  # noqa: E402
try:
    import cdp
except Exception:  # CDP 模块缺失时界面照常，自动化降级为不可用
    cdp = None

A = None  # app 模块，由 run_web_gui 注入（避免 __main__ 双份加载）


def _now_ms():
    return syncformat.now_ms()


class WebUI:
    def __init__(self, app_module, data_root=None, browser_path=None):
        global A
        A = app_module
        self.store = A.Store(data_root)
        self.config_file = self.store.root / "config.json"
        self.config = {}
        if self.config_file.exists():
            try:
                self.config = json.loads(
                    self.config_file.read_text(encoding="utf-8"))
            except ValueError:
                self.config = {}
        self.settings = appearance.normalize_settings(
            self.config.get("appearance"))
        self.browser_path = (browser_path
                             or self.config.get("browser_path") or "")
        self.lock = threading.RLock()
        self.running = {}          # profile_id -> CDP port
        self.approval_ours = set()  # 本程序检测置位的待审批
        self.last_heartbeat = 0.0
        self.heartbeat_seen = False
        self.token = secrets.token_urlsafe(24)
        self.cloud_dirty = False
        # 代理池连通性（v0.5.4.3）：按链接缓存，存 config 不进同步
        self.pool_health = {}
        raw_health = self.config.get("pool_health") or {}
        if isinstance(raw_health, dict):
            for k, v in raw_health.items():
                if isinstance(v, dict):
                    st = v.get("status", poolhealth.UNKNOWN)
                    if st == poolhealth.CHECKING:
                        st = poolhealth.UNKNOWN
                    self.pool_health[k] = {
                        "status": st, "millis": v.get("millis", -1),
                        "at": v.get("at", 0), "error": v.get("error", "")}
        self.pool_health_enabled = bool(
            self.config.get("pool_health_enabled", True))
        self.pool_health_running = False
        # 审批检测与 Muse 自动审批设置（v0.5.5，用户可随时开关）
        self.approval_detect_enabled = bool(
            self.config.get("approval_detect_enabled", True))
        self.approval_auto_enabled = bool(
            self.config.get("approval_auto_enabled", False))
        default_kws = (cdp.DEFAULT_APPROVAL_KEYWORDS if cdp
                       else "允许,允許,批准,許可,承認,Allow,Approve,허용")
        self.approval_keywords = str(
            self.config.get("approval_keywords") or default_kws)
        self._quota_inflight = set()  # 正在刷新额度的账号，防叠开后台标签
        self._quota_last_attempt = {}  # profile_id -> 上次尝试 ms（失败也节流）
        self._quota_epoch = _now_ms()  # 首次到期也按账号错峰
        self.approval_history = []
        self.auto_approved_counts = {}
        self.last_auto_approved = {}
        self._last_click_cooldown = {}
        self.auto_pusher = cloudsync.ThrottledPusher(self._auto_push, 8.0)
        self.store.on_change = self._on_store_change
        self._stop = threading.Event()

    # ------------------------------------------------------------ 配置
    def save_config(self):
        self.config["browser_path"] = self.browser_path
        self.config["pool_health_enabled"] = self.pool_health_enabled
        self.config["approval_detect_enabled"] = self.approval_detect_enabled
        self.config["approval_auto_enabled"] = self.approval_auto_enabled
        self.config["approval_keywords"] = self.approval_keywords
        self.config["pool_health"] = {
            k: v for k, v in self.pool_health.items()
            if v.get("status") != poolhealth.CHECKING}
        appearance.save_settings(self.config_file, self.settings,
                                 config=self.config)

    def browser(self):
        return self.browser_path.strip() or None

    def effective_auto_approve(self, p):
        """判断某账号当前是否启用自动点击允许。"""
        mode = A.normalize_auto_approve(p.get("auto_approve"))
        if mode == "off":
            return False
        if mode == "on":
            return True
        return bool(self.approval_auto_enabled) and A.is_muse_profile(p)

    # ------------------------------------------------------------ 视图
    def profile_view(self, p):
        A.ensure_account_fields(p)
        fp = p.get("fingerprint") or {}
        remaining = A.quota_effective_remaining(p)
        total = A._quota_num(p, "quota_total")
        pct = None
        if remaining is not None and total > 0:
            pct = max(0.0, min(100.0, remaining / total * 100))
        port = self.running.get(p["id"])
        return {
            "id": p["id"], "uuid": p.get("uuid", ""), "name": p["name"],
            "platform": (p.get("platform_tag") or "").strip(),
            "is_muse": A.is_muse_profile(p),
            "show_quota": A.show_quota(p),
            "quota_display": A.normalize_quota_display(p.get("quota_display")),
            "auto_approve": A.normalize_auto_approve(p.get("auto_approve")),
            "effective_auto_approve": self.effective_auto_approve(p),
            "auto_approved_count": self.auto_approved_counts.get(p["id"], 0),
            "last_auto_approved": self.last_auto_approved.get(p["id"]),
            "group": (p.get("group") or "").strip(),
            "note": p.get("notes") or "",
            "pinned": bool(p.get("pinned")),
            "home_url": p.get("home_url") or "",
            "start_url": p.get("start_url") or "",
            "proxy_text": p.get("proxy_node") or A.proxy_to_text(p.get("proxy")),
            "proxy_display": A.proxy_display(p),
            "bound_node_unreachable": (
                (poolhealth.for_account_link(
                    p.get("proxy_node") or "", self.pool_health) or {}
                 ).get("status") == poolhealth.FAIL),
            "region": fp.get("region", ""), "os": fp.get("os", "windows"),
            "timezone": fp.get("timezone", ""), "language": fp.get("language", ""),
            "chrome_major": fp.get("chrome_major"),
            "summary": A.profile_summary(p),
            "running": bool(port and cdp and cdp.is_alive(port)),
            "approval_pending_at": p.get("approval_pending_at") or 0,
            "last_active_at": p.get("last_active_at") or 0,
            "quota": {
                "remaining": remaining, "total": total if total >= 0 else None,
                "used": (A._quota_num(p, "quota_used")
                         if A._quota_num(p, "quota_used") >= 0 else None),
                "unit": p.get("quota_unit") or "%", "pct": pct,
                "low": A.quota_low(p),
                "reset_at": p.get("quota_reset_at") or 0,
                "note": p.get("quota_note") or "",
                "updated_at": p.get("quota_updated_at") or 0,
                "failed_at": p.get("quota_fetch_failed_at") or 0,
                "url": p.get("quota_url") or "",
                "selector": p.get("quota_selector") or "",
                "regex": p.get("quota_regex") or "",
                "threshold": p.get("quota_threshold", -1),
                "summary": A.quota_summary(p),
            },
            "fingerprint": {k: fp.get(k) for k in (
                "seed", "brand", "model", "android_version", "chrome_version",
                "user_agent", "screen_width", "screen_height", "pixel_ratio",
                "hardware_concurrency", "device_memory", "webgl_vendor",
                "webgl_renderer", "languages", "ua_platform")},
        }

    def state(self):
        with self.lock:
            profiles = [self.profile_view(p)
                        for p in A.sorted_profiles(self.store.profiles)]
            cloud = cloudsync.load_config(self.store.root)
            return {
                "version": A.APP_VERSION,
                "settings": self.settings,
                "themes": appearance.THEMES,
                "browser_path": self.browser_path,
                "browser_found": bool(A.find_browser(self.browser()))
                if not self.browser() else True,
                "core_found": bool(singboxcore.find_core()),
                "profiles": profiles,
                "groups": self.store.groups,
                "pool": self.store.proxy_pool,
                "pool_health": self.pool_health,
                "pool_health_enabled": self.pool_health_enabled,
                "pool_health_summary": poolhealth.summary(
                    self.store.proxy_pool.get("nodes", []),
                    self.pool_health),
                "approval": {
                    "detect_enabled": self.approval_detect_enabled,
                    "auto_enabled": self.approval_auto_enabled,
                    "keywords": self.approval_keywords,
                    "history": list(self.approval_history),
                    "total_auto_approved": sum(
                        self.auto_approved_counts.values()),
                },
                "regions": A.REGIONS,
                "devices": A.device_template_labels(),
                "timezones": A.COMMON_TIMEZONES,
                "languages": A.COMMON_LANGUAGES,
                "platforms": A.PLATFORM_PRESETS,
                "data_dir": str(self.store.root),
                "cloud": {
                    "worker_url": cloud.get("worker_url", ""),
                    "sync_id": cloud.get("sync_id", ""),
                    "auto": bool(cloud.get("auto")),
                    "ready": cloudsync.config_ready(cloud),
                    "last_status": cloud.get("last_sync_status", ""),
                    "last_at": cloud.get("last_sync_at", 0),
                },
                "cdp_available": cdp is not None,
            }

    def _get(self, pid):
        p = self.store.get(pid or "")
        if not p:
            raise ValueError("找不到这个账号")
        return p

    # ------------------------------------------------------------ 账号
    def act_create(self, v):
        with self.lock:
            p = self.store.create(
                v.get("name", ""), v.get("region") or "us-east",
                v.get("os") or "windows", v.get("proxy", ""),
                v.get("url", ""), browser_path=self.browser(),
                platform_tag=v.get("platform", "Muse"),
                home_url=(v.get("home_url") or None),
                pinned=bool(v.get("pinned")),
                timezone=v.get("timezone", ""), language=v.get("language", ""),
                group=v.get("group", ""), notes=v.get("note", ""),
                quota_display=v.get("quota_display", ""),
                auto_approve=v.get("auto_approve", ""))
            if v.get("device") not in (None, "", -1):
                A.apply_device_template(p["fingerprint"], int(v["device"]))
                self.store.save()
            A.build_extension(self.store, p)
            if v.get("open"):
                self._launch(p)
            return {"id": p["id"], "msg": f"已创建「{p['name']}」"}

    def act_update(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            name = (v.get("name") or "").strip()
            if not name:
                raise ValueError("账号名称不能为空")
            if any(x["name"] == name and x["id"] != p["id"]
                   for x in self.store.profiles):
                raise ValueError(f"已经有叫「{name}」的账号了")
            fp = p["fingerprint"]
            os_kind = v.get("os") or fp["os"]
            if os_kind != fp["os"] and fp["os"] in ("windows", "macos"):
                if not v.get("confirm_os_change"):
                    return {"need_confirm": "os_change",
                            "msg": "改系统会重新生成整套指纹（等于换一台电脑），"
                                   "已登录账号可能要重新验证。"}
                p["fingerprint"] = A.make_fingerprint(
                    os_kind, v.get("region") or fp["region"],
                    fp["chrome_major"])
                p.pop("sync_identity", None)
                p.pop("sync_seed", None)
            elif v.get("region") and v["region"] != fp["region"]:
                A.apply_region_preset(p["fingerprint"], v["region"])
                A.apply_custom_identity(p, {
                    "timezone": p["fingerprint"]["timezone"],
                    "language": p["fingerprint"]["language"],
                    "languages": p["fingerprint"]["languages"]})
            tz = (v.get("timezone") or "").strip()
            lang = (v.get("language") or "").strip()
            if (tz and tz != p["fingerprint"]["timezone"]) or \
                    (lang and lang != p["fingerprint"]["language"]):
                A.apply_custom_identity(p, {
                    "timezone": tz or p["fingerprint"]["timezone"],
                    "language": lang or p["fingerprint"]["language"]})
            if v.get("device") not in (None, "", -1):
                A.apply_device_template(p["fingerprint"], int(v["device"]))
            p["name"] = name
            p["platform_tag"] = (v.get("platform") or "").strip()
            p["home_url"] = (v.get("home_url") or "").strip()
            preset_q = A.preset_quota_url(p["platform_tag"],
                                          p.get("quota_url"))
            if preset_q is not None:
                p["quota_url"] = preset_q
            p["pinned"] = bool(v.get("pinned"))
            p["quota_display"] = A.normalize_quota_display(
                v.get("quota_display"))
            if "auto_approve" in v:
                p["auto_approve"] = A.normalize_auto_approve(
                    v.get("auto_approve"))
            p["group"] = (v.get("group") or "").strip()
            p["notes"] = v.get("note", "")
            p["proxy"], p["proxy_node"] = A.parse_proxy_or_node(
                v.get("proxy", ""))
            p["start_url"] = (v.get("url") or "").strip()
            p["updated_at"] = _now_ms()
            self.store.save()
            A.build_extension(self.store, p)
            return {"msg": f"已保存「{p['name']}」，下次启动生效"}

    def act_delete(self, v):
        with self.lock:
            p = self.store.delete(v.get("id"))
            self.running.pop(p["id"], None)
            return {"msg": f"已删除「{p['name']}」"}

    def act_copy(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            fp = p["fingerprint"]
            new = self.store.create(
                p["name"] + "-副本", fp["region"], fp["os"],
                p.get("proxy_node") or A.proxy_to_text(p.get("proxy")),
                p.get("start_url") or "", fp["chrome_major"],
                platform_tag=p.get("platform_tag") or "",
                home_url=p.get("home_url") or "",
                group=p.get("group") or "", notes=p.get("notes") or "")
            A.build_extension(self.store, new)
            return {"id": new["id"],
                    "msg": "已复制（新指纹，Cookie 不复制，代理相同记得改）"}

    def act_regen(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            fp = p["fingerprint"]
            real = A.detect_browser_version(self.browser())
            p["fingerprint"] = A.make_fingerprint(
                fp["os"], fp["region"],
                A.chrome_major_of(real) or fp["chrome_major"],
                chrome_version=real)
            p.pop("sync_identity", None)
            p.pop("sync_seed", None)
            p["updated_at"] = _now_ms()
            self.store.save()
            A.build_extension(self.store, p)
            return {"msg": f"「{p['name']}」已换新指纹"}

    def act_pin(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            p["pinned"] = not p.get("pinned")
            p["updated_at"] = _now_ms()
            self.store.save()
            return {"msg": "已置顶" if p["pinned"] else "已取消置顶"}

    def _launch(self, p, url=None):
        port = singboxcore.pick_free_port() if cdp else None
        A.launch(self.store, p, self.browser(), url, debug_port=port)
        if port:
            self.running[p["id"]] = port
        return port

    def act_launch(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            url = v.get("url") or None
            if v.get("check"):
                url = A.CHECK_URLS.get(v["check"])
            self.save_config()
            self._launch(p, url)
            return {"msg": f"已启动「{p['name']}」"}

    def act_custom(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            updates = {k: v[k] for k in (
                "timezone", "language", "languages", "brand", "model",
                "android_version", "chrome_version", "user_agent",
                "screen_width", "screen_height", "dpr",
                "hardware_concurrency", "device_memory", "webgl_vendor",
                "webgl_renderer", "seed") if v.get(k) not in (None, "")}
            if v.get("region"):
                A.apply_region_preset(p["fingerprint"], v["region"])
                updates.setdefault("timezone", p["fingerprint"]["timezone"])
                updates.setdefault("language", p["fingerprint"]["language"])
            warn = A.apply_custom_identity(p, updates)
            p["updated_at"] = _now_ms()
            self.store.save()
            A.build_extension(self.store, p)
            return {"msg": "环境信息已保存" + (f"（提醒：{warn}）" if warn else "")}

    def act_align_chrome(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            old, new = A.align_profile_chrome(p, browser_path=self.browser())
            p["updated_at"] = _now_ms()
            self.store.save()
            A.build_extension(self.store, p)
            return {"msg": f"Chrome 版本已对齐本机 {new}（原大版本 {old}）"}

    def act_cookie_import(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            cookies = A.parse_cookie_import(v.get("text", ""),
                                            v.get("domain", ""))
            if not cookies:
                raise ValueError("没解析出 Cookie，请粘贴 Cookie 头字符串"
                                 "或 Cookie-Editor 导出的 JSON")
            p["pending_cookies"] = cookies
            p["updated_at"] = _now_ms()
            self.store.save()
            A.build_extension(self.store, p)
            return {"msg": f"已导入 {len(cookies)} 条 Cookie，"
                           "启动该账号即写入登录态"}

    # ------------------------------------------------------------ 额度
    def act_quota_save(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            A.apply_quota_fields(p, v)
            p["updated_at"] = _now_ms()
            self.store.save()
            return {"msg": "额度已保存"}

    def _cdp_port(self, p):
        port = self.running.get(p["id"])
        if not cdp or not port or not cdp.is_alive(port):
            raise ValueError("该账号窗口未运行（或不是从千面启动的），"
                             "先点卡片启动账号再刷新额度")
        return port

    def quota_refresh(self, p, allow_background=True):
        """CDP 后台标签白名单导航读额度。成功返回解析 dict。

        标签必须是不激活的后台标签（new_background_tab）：旧版用
        /json/new 建前台标签，Mac 上每 10 分钟自动刷新就把
        muse.ai 切到用户眼前。同一账号同时只跑一个刷新。
        """
        with self.lock:
            if p["id"] in self._quota_inflight:
                raise ValueError("额度刷新进行中，稍后再试")
            self._quota_inflight.add(p["id"])
        try:
            return self._quota_refresh_inner(p, allow_background)
        finally:
            with self.lock:
                self._quota_inflight.discard(p["id"])

    def _quota_from_existing_tab(self, p, port):
        """优先复用账号已有 muse.ai 标签只读额度：正文已有用量直接读，
        或在该页上下文同源直读已学到的接口（quota_api_path，手机同步
        过来）。不开新标签、不导航、不点击用户页面。读不到返回 None，
        由后台标签白名单导航兜底。"""
        try:
            tabs = cdp.muse_tabs(port)
        except Exception:
            return None
        for tab in tabs[:3]:
            try:
                client = cdp.CDPClient(tab["webSocketDebuggerUrl"])
            except Exception:
                continue
            try:
                r = client.evaluate(cdp.QUOTA_READONLY_JS, timeout=10)
                if isinstance(r, dict) and r.get("usage_text"):
                    parsed = cdp.parse_usage_text(r["usage_text"])
                    if parsed and parsed.get("used_percent") is not None:
                        return parsed
                api_path = (p.get("quota_api_path") or "").strip()
                if api_path:
                    r = client.evaluate(
                        cdp.quota_api_fetch_js(api_path), timeout=15)
                    if isinstance(r, dict) and r.get("status") == 200:
                        parsed = (cdp.parse_usage_json(r.get("body"))
                                  or cdp.parse_usage_text(r.get("body")))
                        if parsed and parsed.get("used_percent") is not None:
                            return parsed
            except Exception:
                continue
            finally:
                client.close()
        return None

    def _quota_refresh_inner(self, p, allow_background=True):
        port = self._cdp_port(p)
        parsed = self._quota_from_existing_tab(p, port)
        if parsed:
            return parsed
        if not allow_background:
            # 自动刷新轻量静默：无可用标签就跳过等下轮，不开新标签
            # 占内存、不弹窗不抢焦点；手动刷新才后台标签兜底。
            raise ValueError("无可用 muse.ai 标签，自动刷新跳过")
        # 手动刷新且没有可用已有标签：后台标签白名单导航兜底
        tab = cdp.new_background_tab(port, "https://muse.ai/")
        tab_id = tab.get("id")
        try:
            client = cdp.CDPClient(tab["webSocketDebuggerUrl"])
            try:
                deadline = time.time() + 45
                while time.time() < deadline:
                    time.sleep(1.2)
                    r = client.evaluate(cdp.QUOTA_STEP_JS, timeout=10)
                    if not isinstance(r, dict):
                        continue
                    if r.get("usage_text"):
                        parsed = cdp.parse_usage_text(r["usage_text"])
                        if parsed and parsed.get("used_percent") is not None:
                            return parsed
                    if not r.get("clicked"):
                        # 还没加载完或找不到白名单入口：再等几轮
                        continue
                raise ValueError("没读到额度（可能未登录，或页面结构变了）；"
                                 "可手动录入")
            finally:
                client.close()
        finally:
            # 无论成功失败都关后台标签，关不掉隔半秒再试一次，
            # 不给用户留一个自己冒出来的 muse.ai 标签。
            if tab_id:
                for attempt in range(2):
                    try:
                        if cdp.close_tab(port, tab_id):
                            break
                    except Exception:
                        pass
                    if attempt == 0:
                        time.sleep(0.5)

    def act_quota_refresh(self, v):
        with self.lock:
            p = self._get(v.get("id"))
            self._quota_last_attempt[p["id"]] = _now_ms()
        if not A.show_quota(p):
            raise ValueError("自定义/非 AI 平台账号不显示额度")
        try:
            parsed = self.quota_refresh(p, allow_background=not v.get("auto"))
        except Exception:
            with self.lock:
                p["quota_fetch_failed_at"] = _now_ms()
                self.store.save()
            raise
        with self.lock:
            p["quota_used"] = parsed["used_percent"]
            p["quota_total"] = 100
            p["quota_remaining"] = parsed["remaining_percent"]
            p["quota_unit"] = "%"
            if parsed.get("extra_text"):
                p["quota_note"] = parsed["extra_text"]
            if parsed.get("reset_text"):
                p["quota_note"] = ((p.get("quota_note") or "") +
                                   f" 重置：{parsed['reset_text']}").strip()
            p["quota_updated_at"] = _now_ms()
            p["quota_fetch_failed_at"] = 0
            p["updated_at"] = _now_ms()
            self.store.save()
        return {"msg": f"额度已更新：剩余 {parsed['remaining_percent']:g}%"}

    # ------------------------------------------------------------ 测速/代理池
    def act_ip_check(self, v):
        # 代理留空 = 直连测本机出口；填了代理/节点只走代理，失败不回退直连。
        # 代理池测速传的是节点 link（非空），语义不变。
        text = (v.get("proxy") or "").strip()
        target = ipquality.resolve_target(
            v.get("target_choice"), v.get("target_custom"),
            v.get("platform"), v.get("home_url"), v.get("name"))
        result = ipquality.probe(text, target=target)
        out = {"result": result, "report": ipquality.format_report(result),
               "mode": result.get("mode"), "direct": bool(result.get("direct")),
               "warning": None, "suggested_region": None,
               "suggested_preset": None}
        tz = (v.get("timezone") or "").strip()
        lang = (v.get("language") or "").strip()
        if tz or lang:
            check = ipquality.check_consistency(
                result["merged"], tz, lang, A.REGIONS)
            out["warning"] = check["warning"]
            out["suggested_region"] = check["suggested_region"]
            preset = next((r for r in A.REGIONS
                           if r["id"] == check["suggested_region"]), None)
            if preset and check["warning"]:
                out["suggested_preset"] = {
                    "id": preset["id"], "label": preset["label"],
                    "timezone": preset["timezone"],
                    "language": preset["language"]}
        return out

    def act_pool_add(self, v):
        with self.lock:
            links = proxypool.parse_pasted_links(v.get("text", ""))
            if not links:
                raise ValueError("没解析出节点链接（一行一个）")
            nodes = [proxypool.make_node(x) for x in links]
            self.store.proxy_pool["nodes"], added, _skipped = proxypool.add_nodes(
                self.store.proxy_pool["nodes"], nodes)
            self.store.save_proxy_pool()
            return {"msg": f"已添加 {added} 个节点"}

    def act_pool_sub_add(self, v):
        url = (v.get("url") or "").strip()
        if not url:
            raise ValueError("填订阅链接")
        text = proxypool.fetch_subscription(url)
        links = proxypool.parse_subscription_text(text)
        if not links:
            raise ValueError("订阅里没解析出节点")
        with self.lock:
            sub = proxypool.make_subscription(v.get("name", ""), url)
            self.store.proxy_pool["subscriptions"].append(sub)
            nodes = [proxypool.make_node(x, source=sub["id"]) for x in links]
            self.store.proxy_pool["nodes"], added, _skipped = proxypool.add_nodes(
                self.store.proxy_pool["nodes"], nodes)
            self.store.save_proxy_pool()
            return {"msg": f"订阅已添加，{added} 个节点"}

    def act_pool_sub_refresh(self, v):
        with self.lock:
            sub = next((s for s in self.store.proxy_pool["subscriptions"]
                        if s["id"] == v.get("id")), None)
        if not sub:
            raise ValueError("找不到这个订阅")
        text = proxypool.fetch_subscription(sub["url"])
        links = proxypool.parse_subscription_text(text)
        with self.lock:
            self.store.proxy_pool["nodes"], stats = \
                proxypool.refresh_subscription_nodes(
                    self.store.proxy_pool["nodes"], sub["id"], links)
            sub["updatedAt"] = _now_ms()
            self.store.save_proxy_pool()
            return {"msg": f"订阅已刷新：{stats}"}

    def act_pool_delete(self, v):
        with self.lock:
            if v.get("kind") == "sub":
                sid = v.get("id")
                self.store.proxy_pool["subscriptions"] = [
                    s for s in self.store.proxy_pool["subscriptions"]
                    if s["id"] != sid]
                self.store.proxy_pool["nodes"] = [
                    n for n in self.store.proxy_pool["nodes"]
                    if n.get("source") != sid]
            else:
                self.store.proxy_pool["nodes"] = [
                    n for n in self.store.proxy_pool["nodes"]
                    if n["id"] != v.get("id")]
            self.store.save_proxy_pool()
            return {"msg": "已删除"}

    def act_pool_rename(self, v):
        with self.lock:
            self.store.proxy_pool["nodes"] = proxypool.rename_node(
                self.store.proxy_pool["nodes"], v.get("id"),
                name=v.get("name"), note=v.get("note"))
            self.store.save_proxy_pool()
            return {"msg": "已保存"}

    # ------------------------------------------------------------ 群组
    def act_group_create(self, v):
        with self.lock:
            g = A.create_group(self.store, v.get("name", ""),
                               v.get("members") or [])
            return {"id": g["uuid"], "msg": f"群组「{g['name']}」已创建"}

    def act_group_delete(self, v):
        with self.lock:
            self.store.groups = [g for g in self.store.groups
                                 if g["uuid"] != v.get("id")]
            self.store.save_groups()
            return {"msg": "群组已删除"}

    def act_group_message(self, v):
        with self.lock:
            g = next((x for x in self.store.groups
                      if x["uuid"] == v.get("id")), None)
            if not g:
                raise ValueError("找不到群组")
            A.add_group_message(self.store, g, v.get("text", ""))
            return {"msg": "已记录"}

    def act_group_broadcast(self, v):
        """广播填充：逐个运行中成员窗口填入输入框，绝不发送。"""
        text = (v.get("text") or "").strip()
        if not text:
            raise ValueError("先写广播内容")
        with self.lock:
            g = next((x for x in self.store.groups
                      if x["uuid"] == v.get("id")), None)
            if not g:
                raise ValueError("找不到群组")
            members = [p for p in self.store.profiles
                       if p.get("uuid") in g.get("member_uuids", [])]
            A.add_group_message(self.store, g, text)
        results = []
        for p in members:
            port = self.running.get(p["id"])
            if not cdp or not port or not cdp.is_alive(port):
                results.append({"name": p["name"], "ok": False,
                                "why": "窗口未运行"})
                continue
            try:
                targets = cdp.page_targets(port)
                if not targets:
                    raise ValueError("无页面")
                client = cdp.CDPClient(targets[0]["webSocketDebuggerUrl"])
                try:
                    r = client.evaluate(cdp.broadcast_fill_js(text),
                                        timeout=10)
                finally:
                    client.close()
                ok = bool(isinstance(r, dict) and r.get("ok"))
                results.append({"name": p["name"], "ok": ok,
                                "why": "" if ok else "没找到输入框"})
            except Exception as e:
                results.append({"name": p["name"], "ok": False,
                                "why": str(e)[:80]})
        done = sum(1 for r in results if r["ok"])
        return {"results": results,
                "msg": f"已填充 {done}/{len(results)} 个账号，"
                       "请到各窗口确认后手动发送"}

    # ------------------------------------------------------------ 同步
    def act_export(self, v):
        with self.lock:
            if not self.store.profiles:
                raise ValueError("还没有账号可导出")
            plain = syncformat.build_export(
                self.store.profiles, include_cookies=True,
                groups=self.store.groups, proxy_pool=self.store.proxy_pool)
            password = v.get("password") or ""
            text = (syncformat.encrypt_text(plain, password)
                    if password else plain)
            return {"filename": "persona-sync.fbrowser", "text": text,
                    "msg": f"已导出 {len(self.store.profiles)} 个账号"}

    def _import_plain(self, v):
        text = v.get("text") or ""
        if syncformat.is_encrypted(text):
            if not v.get("password"):
                return None
            text = syncformat.decrypt_text(text, v["password"])
        return text

    def act_import_preview(self, v):
        text = self._import_plain(v)
        if text is None:
            return {"need_password": True}
        envs = syncformat.parse_export(text)
        with self.lock:
            pv = syncformat.preview(self.store.profiles, envs)
        return {"preview": pv}

    def act_import_apply(self, v):
        text = self._import_plain(v)
        if text is None:
            return {"need_password": True}
        envs = syncformat.parse_export(text)
        policy = v.get("policy") or "keep"
        with self.lock:
            merged, stats = syncformat.merge(self.store.profiles, envs,
                                             policy)
            self.store.profiles = merged
            self.store.save()
            incoming = syncformat.parse_groups(text)
            if incoming:
                self.store.groups, _ = syncformat.merge_groups(
                    self.store.groups, incoming)
                self.store.save_groups()
            self.store.proxy_pool, _ = syncformat.merge_proxy_pool(
                self.store.proxy_pool, syncformat.parse_proxy_pool(text))
            self.store.save_proxy_pool()
            for p in merged:
                A.build_extension(self.store, p)
        return {"msg": f"导入完成：新增 {stats['added']}，"
                       f"覆盖 {stats['overwritten']}，保留 {stats['kept']}"}

    # ------------------------------------------------------------ 云同步
    def _cloud_cfg(self, v=None, save=False):
        cfg = cloudsync.load_config(self.store.root)
        if v:
            for key in ("worker_url", "sync_id"):
                if v.get(key):
                    cfg[key] = v[key].strip()
            if v.get("password"):
                cfg["password"] = v["password"]
            if "auto" in v:
                cfg["auto"] = bool(v["auto"])
            if save:
                cloudsync.save_config(self.store.root, cfg,
                                      password=cfg.get("password", ""))
        return cfg

    def act_cloud_save(self, v):
        cfg = self._cloud_cfg(v, save=True)
        return {"msg": "同步配置已保存",
                "ready": cloudsync.config_ready(cfg)}

    def act_cloud_gen_id(self, v):
        return {"sync_id": cloudsync.generate_sync_id()}

    def act_cloud_test(self, v):
        cfg = self._cloud_cfg(v, save=True)
        cloudsync.validate_credentials(cfg["worker_url"], cfg["sync_id"],
                                       cfg["password"])
        cloudsync.health_check(cfg["worker_url"])
        status = cloudsync.remote_status(cfg["worker_url"], cfg["sync_id"],
                                         cfg["password"])
        return {"msg": f"连接正常，远端状态：{status}"}

    def _cloud_push(self, cfg):
        with self.lock:
            result = cloudsync.push(
                cfg["worker_url"], cfg["sync_id"], cfg["password"],
                copy.deepcopy(self.store.profiles),
                copy.deepcopy(self.store.groups),
                proxy_pool=copy.deepcopy(self.store.proxy_pool))
        A.cloud_record_result(self.store, cfg, "已上传",
                              result["updated_at"])
        self.cloud_dirty = False
        return result

    def act_cloud_push(self, v):
        cfg = self._cloud_cfg(v, save=True)
        cloudsync.validate_credentials(cfg["worker_url"], cfg["sync_id"],
                                       cfg["password"])
        self._cloud_push(cfg)
        return {"msg": "已上传到云端（端到端加密）"}

    def act_cloud_pull(self, v):
        cfg = self._cloud_cfg(v, save=True)
        cloudsync.validate_credentials(cfg["worker_url"], cfg["sync_id"],
                                       cfg["password"])
        with self.lock:
            self.store.suppress_change = True
            try:
                got = cloudsync.pull_and_merge(
                    cfg["worker_url"], cfg["sync_id"], cfg["password"],
                    self.store.profiles, self.store.groups,
                    proxy_pool=self.store.proxy_pool)
                if got is None:
                    return {"msg": "远端暂无数据：先在任一端上传，"
                                   "或检查同步 ID 是否填对。"}
                # 带 proxy_pool 时返回 5 元组（末尾 meta），勿按 4 个解包
                profiles, groups, pool, stats, meta = got
                self.store.profiles = profiles
                self.store.groups = groups
                self.store.proxy_pool = pool
                self.store.save()
                self.store.save_groups()
                self.store.save_proxy_pool()
                for p in profiles:
                    A.build_extension(self.store, p)
            finally:
                self.store.suppress_change = False
        A.cloud_record_result(self.store, cfg, "已下载合并",
                              meta.get("updated_at") or None)
        return {"msg": f"已下载合并：新增 {stats['added']}，"
                       f"覆盖 {stats['overwritten']}，"
                       f"保留本机 {stats['kept']}"}

    def act_cloud_clear(self, v):
        cfg = self._cloud_cfg(v, save=True)
        cloudsync.delete_remote(cfg["worker_url"], cfg["sync_id"],
                                cfg["password"])
        return {"msg": "云端数据已清除"}

    def _on_store_change(self):
        cfg = cloudsync.load_config(self.store.root)
        if cfg.get("auto") and cloudsync.config_ready(cfg):
            self.cloud_dirty = True
            self.auto_pusher.schedule()

    def _auto_push(self):
        cfg = cloudsync.load_config(self.store.root)
        if cfg.get("auto") and cloudsync.config_ready(cfg):
            try:
                self._cloud_push(cfg)
            except Exception:
                pass

    # ------------------------------------------------------------ 其它
    def act_pool_health_check(self, v):
        self.maybe_pool_health_check(force=bool(v.get("force")))
        return {"msg": "正在检测代理池连通性…"}

    def maybe_pool_health_check(self, force=False):
        """后台轻量探测到期节点（并发限流、缓存节流、绝不直连）。"""
        if self.pool_health_running:
            return
        if not force and not self.pool_health_enabled:
            return
        nodes = list(self.store.proxy_pool.get("nodes", []))
        due = poolhealth.due_nodes(nodes, self.pool_health,
                                   poolhealth.now_ms(), force)
        if not due:
            return
        self.pool_health_running = True
        for n in due:
            self.pool_health[poolhealth.key_of(n["link"])] = {
                "status": poolhealth.CHECKING, "millis": -1,
                "at": poolhealth.now_ms(), "error": ""}

        def probe(node):
            t0 = poolhealth.now_ms()
            try:
                ms = ipquality.check_connectivity(
                    node["link"], timeout=poolhealth.TIMEOUT)
            except ipquality.CoreMissingError as e:
                return {"status": poolhealth.UNKNOWN, "millis": -1,
                        "at": poolhealth.now_ms(), "error": str(e)}
            except Exception as e:
                return {"status": poolhealth.FAIL,
                        "millis": poolhealth.now_ms() - t0,
                        "at": poolhealth.now_ms(),
                        "error": str(e)[:120]}
            if ms is None:
                return {"status": poolhealth.FAIL,
                        "millis": poolhealth.now_ms() - t0,
                        "at": poolhealth.now_ms(), "error": "连不上"}
            return {"status": poolhealth.OK, "millis": int(ms),
                    "at": poolhealth.now_ms(), "error": ""}

        def run():
            from concurrent.futures import ThreadPoolExecutor
            try:
                with ThreadPoolExecutor(
                        max_workers=poolhealth.MAX_PARALLEL) as ex:
                    results = list(ex.map(probe, due))
                with self.lock:
                    for node, res in zip(due, results):
                        self.pool_health[
                            poolhealth.key_of(node["link"])] = res
                    self.save_config()
            finally:
                self.pool_health_running = False

        threading.Thread(target=run, daemon=True).start()

    def act_settings(self, v):
        self.settings = appearance.normalize_settings(v)
        if "browser_path" in v:
            self.browser_path = (v["browser_path"] or "").strip()
        if "pool_health_enabled" in v:
            self.pool_health_enabled = bool(v["pool_health_enabled"])
            if self.pool_health_enabled:
                self.maybe_pool_health_check()
        self.save_config()
        return {"settings": self.settings, "msg": "设置已保存"}

    def act_approval_settings(self, v):
        with self.lock:
            if "detect_enabled" in v:
                self.approval_detect_enabled = bool(v["detect_enabled"])
            if "auto_enabled" in v:
                self.approval_auto_enabled = bool(v["auto_enabled"])
            if "keywords" in v:
                kw = (v.get("keywords") or "").strip()
                default_kws = (cdp.DEFAULT_APPROVAL_KEYWORDS if cdp
                               else "允许,允許,批准,許可,承認,Allow,Approve,허용")
                self.approval_keywords = kw or default_kws
            if v.get("clear_history"):
                self.approval_history.clear()
                self.auto_approved_counts.clear()
                self.last_auto_approved.clear()
            if not self.approval_detect_enabled:
                for p in self.store.profiles:
                    if p.get("approval_pending_at"):
                        p["approval_pending_at"] = 0
                self.approval_ours.clear()
                self.store.save()
            self.save_config()
            msg = ("审批设置已保存 · Muse 自动审批："
                   + ("已开启" if self.approval_auto_enabled else "已关闭"))
            return {"msg": msg}

    def act_toggle_auto_approve(self, v):
        with self.lock:
            pid = v.get("id")
            if pid:
                p = self._get(pid)
                if "mode" in v:
                    mode = A.normalize_auto_approve(v.get("mode"))
                else:
                    mode = "off" if self.effective_auto_approve(p) else "on"
                p["auto_approve"] = mode
                p["updated_at"] = _now_ms()
                self.store.save()
                eff = self.effective_auto_approve(p)
                return {
                    "auto_approve": mode,
                    "effective": eff,
                    "msg": f"「{p['name']}」自动审批："
                           + ("已开启（自动点允许）" if eff else "已关闭（仅提醒）"),
                }
            self.approval_auto_enabled = not self.approval_auto_enabled
            self.save_config()
            return {
                "auto_enabled": self.approval_auto_enabled,
                "msg": ("Muse 全自动审批已开启：检测到审批卡将自动点击允许"
                        if self.approval_auto_enabled
                        else "Muse 全自动审批已关闭：改为只提醒不自动点"),
            }

    def act_update_check(self, v):
        # Direct fetch of the official repo's latest release; never
        # through an account proxy. Failure raises -> UI shows it.
        rel = updatecheck.fetch_latest()
        rel["current"] = A.APP_VERSION
        rel["newer"] = updatecheck.is_newer(rel["version"], A.APP_VERSION)
        rel["repo_url"] = updatecheck.REPO_URL
        import platform as _platform
        rel["platform"] = updatecheck.platform_key(
            sys.platform, _platform.machine())
        rel["asset_names"] = updatecheck.ASSETS
        return {"update": rel}

    def act_download_core(self, v):
        path = singboxcore.download_core()
        return {"msg": f"sing-box 核心已就绪：{path}"}

    def act_open_data(self, v):
        path = str(self.store.root)
        if sys.platform.startswith("win"):
            os.startfile(path)  # noqa: S606
        elif sys.platform == "darwin":
            subprocess.Popen(["open", path])
        else:
            subprocess.Popen(["xdg-open", path])
        return {"msg": "已打开数据目录"}

    # ------------------------------------------------------------ 后台自动化
    def _poll_approval_once(self):
        if not cdp:
            return
        for pid, port in list(self.running.items()):
            if not cdp.is_alive(port):
                continue
            with self.lock:
                p = self.store.get(pid)
                if not p:
                    continue
                auto = self.effective_auto_approve(p)
                detect = self.approval_detect_enabled
                kws = self.approval_keywords
            if not auto and not detect:
                with self.lock:
                    p = self.store.get(pid)
                    if p and pid in self.approval_ours:
                        p["approval_pending_at"] = 0
                        self.approval_ours.discard(pid)
                        self.store.save()
                continue
            found = False
            auto_clicked = None
            try:
                script = (cdp.muse_auto_approve_js(kws) if auto
                          else cdp.APPROVAL_DETECT_JS)
                targets = cdp.page_targets(port)
                if auto:
                    targets = sorted(
                        targets,
                        key=lambda t: (
                            0 if "muse.ai" in (t.get("url") or "").lower()
                            else 1),
                    )[:20]
                else:
                    targets = targets[:12]
                for t in targets:
                    client = cdp.CDPClient(t["webSocketDebuggerUrl"])
                    try:
                        r = client.evaluate(script, timeout=5)
                        if auto and isinstance(r, dict) \
                                and r.get("action") == "click" \
                                and r.get("x") is not None \
                                and r.get("y") is not None:
                            label = str(r.get("label") or "Allow")
                            ck_key = (pid, label)
                            now_mono = time.monotonic()
                            if now_mono - self._last_click_cooldown.get(
                                    ck_key, 0.0) >= 2.5:
                                cdp.dispatch_trusted_click(
                                    client, r["x"], r["y"], timeout=5)
                                if int(r.get("tries") or 0) >= 1:
                                    try:
                                        client.evaluate(
                                            cdp.muse_auto_approve_fallback_js(
                                                r.get("ts") or ""),
                                            timeout=3)
                                    except Exception:
                                        pass
                                self._last_click_cooldown[ck_key] = now_mono
                                auto_clicked = {
                                    "ts": _now_ms(),
                                    "id": pid,
                                    "label": label,
                                    "host": str(r.get("host") or "muse.ai"),
                                }
                            found = False
                            break
                    finally:
                        client.close()
                    if not auto and isinstance(r, dict) and r.get("found"):
                        found = True
                        break
            except Exception:
                continue
            with self.lock:
                p = self.store.get(pid)
                if not p:
                    continue
                if auto_clicked:
                    auto_clicked["name"] = p["name"]
                    self.auto_approved_counts[pid] = (
                        self.auto_approved_counts.get(pid, 0) + 1)
                    self.last_auto_approved[pid] = auto_clicked
                    self.approval_history.insert(0, auto_clicked)
                    del self.approval_history[30:]
                    if p.get("approval_pending_at"):
                        p["approval_pending_at"] = 0
                        self.approval_ours.discard(pid)
                        self.store.save()
                elif found and not p.get("approval_pending_at"):
                    p["approval_pending_at"] = _now_ms()
                    self.approval_ours.add(pid)
                    self.store.save()
                elif not found and pid in self.approval_ours:
                    p["approval_pending_at"] = 0
                    self.approval_ours.discard(pid)
                    self.store.save()

    def _approval_loop(self):
        while True:
            with self.lock:
                fast = any(
                    self.effective_auto_approve(p)
                    for p in self.store.profiles
                    if p["id"] in self.running)
            if self._stop.wait(1.5 if fast else 4.0):
                break
            self._poll_approval_once()

    QUOTA_INTERVAL_MS = 10 * 60 * 1000

    def _quota_due(self, p, now=None):
        """距上次成功/失败/尝试都超过间隔才到期；按账号 id 错峰 0-5 分钟，
        多账号不在同一分钟一起开后台标签。失败不更新 quota_updated_at，
        旧逻辑会每分钟重试，故失败时间与尝试时间一并节流。"""
        now = _now_ms() if now is None else now
        last = max(p.get("quota_updated_at") or 0,
                   p.get("quota_fetch_failed_at") or 0,
                   self._quota_last_attempt.get(p["id"], 0))
        stagger = (sum(p["id"].encode()) % 300) * 1000
        if not last:  # 从未刷过：启动后错峰 0-5 分钟再首刷
            return now - self._quota_epoch > stagger
        return now - last > self.QUOTA_INTERVAL_MS + stagger

    def _quota_targets(self, now=None):
        return [p for p in self.store.profiles
                if A.show_quota(p)
                and (p.get("platform_tag") or "") == "Muse"
                and p["id"] in self.running
                and p["id"] not in self._quota_inflight
                and self._quota_due(p, now)]

    def _quota_loop(self):
        while not self._stop.wait(60):
            if not cdp:
                continue
            with self.lock:
                targets = self._quota_targets()
            for p in targets:
                # 自动刷新只复用已有标签：没有就静默跳过、不记尝试，
                # 下一分钟仅轻量查一次标签列表，用户打开 muse.ai
                # 后即可读；不开新标签占内存。
                port = self.running.get(p["id"])
                try:
                    if not port or not cdp.muse_tabs(port):
                        continue
                except Exception:
                    continue
                self._quota_last_attempt[p["id"]] = _now_ms()
                try:
                    self.act_quota_refresh({"id": p["id"], "auto": True})
                except Exception:
                    pass  # 失败已记 quota_fetch_failed_at，10 分钟后再试

    CLOUD_POLL_SECONDS = 30

    def _cloud_poll_once(self):
        """准实时同步一轮：自动同步开启时查云端更新时间，
        有新版才下载合并（界面靠既有 3.5 秒状态轮询自动刷新）。
        本机有未推送改动时跳过本轮——推送路径会先拉合并再上传，
        避免本地新改动被旧云端覆盖。返回是否执行了下载合并。"""
        cfg = cloudsync.load_config(self.store.root)
        if not cfg.get("auto") or not cloudsync.config_ready(cfg):
            return False
        if self.cloud_dirty:
            return False
        meta = cloudsync.remote_meta(cfg["worker_url"], cfg["sync_id"],
                                     cfg["password"])
        known = int(cfg.get("last_remote_updated_at") or 0)
        if not meta["exists"] or meta["updated_at"] <= known:
            return False
        self.act_cloud_pull({})
        return True

    def _cloud_sync_loop(self):
        while not self._stop.wait(self.CLOUD_POLL_SECONDS):
            try:
                self._cloud_poll_once()
            except Exception:
                pass  # 网络抖动静默，下一轮再试

    def start_background(self):
        # 界面先出、重活后做：启动瞬间不和 Chrome 窗口抢 CPU/网络。
        # 审批/额度/同步轮询本身先等待一轮；代理池探测与启动拉取
        # 分别延后到窗口基本就绪之后（Mac 首次打开尤其明显）。
        threading.Thread(target=self._approval_loop, daemon=True).start()
        threading.Timer(10, self.maybe_pool_health_check).start()
        threading.Thread(target=self._quota_loop, daemon=True).start()
        threading.Thread(target=self._cloud_sync_loop, daemon=True).start()
        cfg = cloudsync.load_config(self.store.root)
        if cfg.get("auto") and cloudsync.config_ready(cfg):
            def _pull():
                try:
                    self.act_cloud_pull({})
                except Exception:
                    pass
            threading.Timer(6, _pull).start()


ACTIONS = {name[4:]: name for name in dir(WebUI) if name.startswith("act_")}


def make_handler(ui):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *args):
            pass

        def _send(self, code, body, ctype="application/json; charset=utf-8"):
            data = body if isinstance(body, bytes) else body.encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)

        def _authorized(self):
            host = (self.headers.get("Host") or "").split(":")[0]
            if host not in ("127.0.0.1", "localhost"):
                return False
            return self.headers.get("X-Persona-Token") == ui.token

        def do_GET(self):
            if self.path in ("/", "/index.html"):
                html = HTML.replace("__TOKEN__", ui.token)
                self._send(200, html, "text/html; charset=utf-8")
            elif self.path == "/favicon.ico":
                self._send(204, b"")
            else:
                self._send(404, json.dumps({"error": "not found"}))

        def do_POST(self):
            if not self._authorized():
                self._send(403, json.dumps({"error": "forbidden"}))
                return
            try:
                length = int(self.headers.get("Content-Length") or 0)
                payload = json.loads(self.rfile.read(length) or b"{}")
            except (ValueError, OSError):
                self._send(400, json.dumps({"error": "bad json"}))
                return
            action = self.path.rsplit("/", 1)[-1]
            try:
                if action == "heartbeat":
                    ui.last_heartbeat = time.time()
                    ui.heartbeat_seen = True
                    result = {"ok": True}
                elif action == "state":
                    result = ui.state()
                elif action in ACTIONS:
                    result = getattr(ui, ACTIONS[action])(payload)
                else:
                    self._send(404, json.dumps({"error": "unknown action"}))
                    return
                self._send(200, json.dumps(result, ensure_ascii=False))
            except Exception as e:  # 界面显示错误原文，不吞
                self._send(200, json.dumps(
                    {"error": str(e) or e.__class__.__name__},
                    ensure_ascii=False))

    return Handler


def run_web_gui(app_module, data_root=None, browser_path=None,
                open_window=True):
    ui = WebUI(app_module, data_root, browser_path)
    server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(ui))
    port = server.server_address[1]
    url = f"http://127.0.0.1:{port}/"
    print(f"千面 Persona 电脑版已启动：{url}（关闭窗口即退出）")
    if open_window:
        browser = app_module.find_browser(ui.browser())
        if browser:
            profile = ui.store.root / "webui-window"
            profile.mkdir(parents=True, exist_ok=True)
            subprocess.Popen(
                [browser, f"--app={url}", "--window-size=1320,880",
                 f"--user-data-dir={profile}", "--no-first-run",
                 "--no-default-browser-check"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        else:
            webbrowser.open(url)
    # 窗口先拉起，后台自动化随后启动，不阻塞首屏
    ui.start_background()
    # 心跳看门狗：窗口关闭后自动退出（首次心跳前不计时）
    def watchdog():
        while True:
            time.sleep(3)
            if ui.heartbeat_seen and time.time() - ui.last_heartbeat > 15:
                break
        cfg = cloudsync.load_config(ui.store.root)
        if ui.cloud_dirty and cfg.get("auto") \
                and cloudsync.config_ready(cfg):
            try:
                ui.auto_pusher.flush()
            except Exception:
                pass
        ui._stop.set()
        server.shutdown()
    threading.Thread(target=watchdog, daemon=True).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


HTML = r'''<!DOCTYPE html>
<html lang="zh"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>千面 Persona</title>
<style>
*{box-sizing:border-box;margin:0;padding:0}
:root{--accent:#6C5CE7;--accent2:#4834c9;--on-accent:#fff;--bg:#f3f4fa;--surface:#fff;
--text:#17191c;--muted:#6b7280;--border:#e4e6f2;--soft:#ece9ff;--danger:#e5484d;
--ok:#1f9d63;--warn:#e8a13a;--radius:18px;
--shadow:0 1px 2px rgba(30,27,75,.05),0 10px 30px rgba(30,27,75,.07);
--shadow-hover:0 2px 4px rgba(30,27,75,.06),0 18px 42px rgba(30,27,75,.13)}
body.dark{--bg:#12141a;--surface:#1f222b;--text:#f2f3f5;--muted:#9aa0aa;
--border:#303645;--soft:#2e2a4a;
--shadow:0 1px 2px rgba(0,0,0,.3),0 10px 30px rgba(0,0,0,.32);
--shadow-hover:0 2px 4px rgba(0,0,0,.35),0 18px 42px rgba(0,0,0,.45)}
body{font-family:"Segoe UI","PingFang SC","Microsoft YaHei",system-ui,sans-serif;
background:var(--bg);color:var(--text);min-height:100vh;-webkit-font-smoothing:antialiased}
@supports(background:color-mix(in srgb,red 10%,white)){
body{background:radial-gradient(900px 420px at 85% -120px,color-mix(in srgb,var(--accent) 14%,transparent),transparent 65%),
radial-gradient(700px 380px at -120px 30%,color-mix(in srgb,var(--accent) 8%,transparent),transparent 65%),var(--bg)}}
::selection{background:var(--soft)}
button{font:inherit;cursor:pointer;border:0;background:none;color:inherit}
button:focus-visible,input:focus-visible,select:focus-visible,textarea:focus-visible{
outline:2px solid var(--accent);outline-offset:2px}
input,select,textarea{font:inherit;color:var(--text);background:var(--surface);
border:1.5px solid var(--border);border-radius:11px;padding:9px 12px;width:100%;
transition:border-color .15s,box-shadow .15s}
input:hover,select:hover,textarea:hover{border-color:color-mix(in srgb,var(--accent) 35%,var(--border))}
input:focus,select:focus,textarea:focus{outline:none;border-color:var(--accent);
box-shadow:0 0 0 3.5px var(--soft)}
label{font-size:12.5px;color:var(--muted);display:block;margin:13px 0 5px;font-weight:600;letter-spacing:.02em}
header{background:radial-gradient(640px 220px at 88% -60px,rgba(255,255,255,.28),transparent 65%),
linear-gradient(122deg,var(--accent),var(--accent2));color:#fff;
padding:20px 28px 15px;position:sticky;top:0;z-index:30;
box-shadow:0 10px 32px rgba(30,27,75,.24)}
.hrow{display:flex;align-items:center;gap:15px;flex-wrap:wrap;max-width:1380px;margin:auto}
.logo{width:47px;height:47px;border-radius:14px;background:rgba(255,255,255,.18);
border:1px solid rgba(255,255,255,.35);box-shadow:inset 0 1px 0 rgba(255,255,255,.35),0 6px 16px rgba(0,0,0,.16);
display:grid;place-items:center;font-size:24px;font-weight:800;backdrop-filter:blur(4px)}
h1{font-size:23px;letter-spacing:1.5px;line-height:1.15}h1 small{font-size:11.5px;opacity:.85;letter-spacing:3.5px;margin-left:8px;font-weight:700}
.hstats{opacity:.92;font-size:12.5px;margin-top:2px;font-variant-numeric:tabular-nums}
.hsp{flex:1}
.hbtn{background:rgba(255,255,255,.15);border:1px solid rgba(255,255,255,.22);color:#fff;
padding:8px 16px;border-radius:999px;font-size:13.5px;font-weight:600;transition:.16s}
.hbtn:hover{background:rgba(255,255,255,.28);transform:translateY(-1px)}
nav{display:flex;gap:4px;margin:15px 0 0 max(0px,calc((100% - 1380px)/2));background:rgba(255,255,255,.13);
border:1px solid rgba(255,255,255,.16);border-radius:999px;padding:4px;width:fit-content}
nav button{color:#fff;opacity:.78;padding:6px 19px;border-radius:999px;font-weight:700;font-size:14.5px;transition:.16s}
nav button:hover{opacity:1}
nav button.on{background:#fff;color:var(--accent2);opacity:1;box-shadow:0 3px 10px rgba(0,0,0,.18)}
main{max-width:1380px;margin:auto;padding:22px 28px 112px}
.toolbar{display:flex;gap:10px;flex-wrap:wrap;align-items:center;margin-bottom:14px}
.search{flex:1;min-width:210px;position:relative}
.search input{border-radius:999px;padding:10px 14px 10px 39px;background:var(--surface);box-shadow:var(--shadow)}
.search span{position:absolute;left:15px;top:10px;color:var(--muted)}
.chips{display:flex;gap:7px;flex-wrap:wrap;margin-bottom:11px}
.chip{padding:6px 15px;border-radius:999px;background:var(--surface);border:1.5px solid var(--border);
font-size:13px;font-weight:600;color:var(--muted);transition:.16s}
.chip:hover{border-color:color-mix(in srgb,var(--accent) 45%,var(--border));color:var(--text);transform:translateY(-1px)}
.chip.on{background:linear-gradient(120deg,var(--accent),var(--accent2));border-color:transparent;
color:var(--on-accent);box-shadow:0 5px 14px color-mix(in srgb,var(--accent) 38%,transparent)}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(310px,1fr));gap:14px}
.card{background:var(--surface);border-radius:var(--radius);padding:14px 16px;box-shadow:var(--shadow);
border:1px solid var(--border);transition:transform .18s,box-shadow .18s,border-color .18s;position:relative;
display:flex;flex-direction:column;height:100%}
.card:hover{transform:translateY(-3px);box-shadow:var(--shadow-hover);
border-color:color-mix(in srgb,var(--accent) 32%,var(--border))}
.card.approval{border-color:var(--danger);box-shadow:0 0 0 1px var(--danger),var(--shadow)}
.crow{display:flex;gap:11px;align-items:flex-start}
.avatar{width:40px;height:40px;border-radius:50%;display:grid;place-items:center;color:#fff;
font-size:17px;font-weight:800;flex:none;
box-shadow:0 6px 16px rgba(0,0,0,.2),inset 0 1px 0 rgba(255,255,255,.35)}
.cname{font-size:15px;font-weight:800;display:flex;gap:6px;align-items:center;flex-wrap:wrap;letter-spacing:.01em}
.tag{font-size:11px;padding:2.5px 9px;border-radius:999px;font-weight:700;background:var(--soft);color:var(--accent2)}
body.dark .tag{color:#c9c2ff}
.tag.run{background:#dcf5e8;color:var(--ok)}body.dark .tag.run{background:#173a29}
.tag.auto{background:#e3f7ee;color:#16834e;border:1px solid rgba(31,157,99,.25)}body.dark .tag.auto{background:#153626;color:#72e0a5;border-color:rgba(114,224,165,.24)}
.tag.manual{background:var(--bg);color:var(--muted);border:1px solid var(--border)}
.tag.appr{background:#fde3e4;color:var(--danger);animation:pulse 1.2s infinite}
@keyframes pulse{50%{opacity:.55}}
.meta{color:var(--muted);font-size:12px;margin-top:4px;line-height:1.5;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;word-break:break-all}
.meta-list{margin-top:6px;display:flex;flex-direction:column;gap:2px}
.meta-row{display:flex;align-items:center;gap:6px;color:var(--muted);font-size:12px;line-height:1.45;min-width:0}
.meta-row span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.meta-row.err{color:var(--danger);font-weight:600}
.qbar{height:6px;background:var(--soft);border-radius:99px;overflow:hidden;margin:10px 0 5px;
box-shadow:inset 0 1px 3px rgba(30,27,75,.14)}
.qfill{height:100%;border-radius:99px;min-width:0;
background:linear-gradient(90deg,var(--ok),#35c47f);box-shadow:inset 0 1px 0 rgba(255,255,255,.4);
transition:width .55s cubic-bezier(.22,.8,.3,1)}
.qfill.mid{background:linear-gradient(90deg,#dd9226,#f2c14e)}
.qfill.low{background:linear-gradient(90deg,var(--danger),#ff7a7e)}
.qtext{font-size:12.5px;color:var(--muted);display:flex;justify-content:space-between;font-variant-numeric:tabular-nums}
.qtext b{color:var(--text)}
.cacts{display:flex;gap:7px;margin-top:auto;padding-top:12px}
.btn{padding:7px 14px;border-radius:11px;font-weight:700;font-size:13.5px;background:var(--soft);
color:var(--accent2);transition:transform .15s,filter .15s,box-shadow .15s}body.dark .btn{color:#c9c2ff}
.appr-bar{display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin-left:auto}
.appr-pill{display:inline-flex;align-items:center;gap:7px;padding:7px 14px;border-radius:999px;font-size:12.5px;
font-weight:700;border:1.5px solid var(--border);background:var(--surface);color:var(--text);box-shadow:var(--shadow);transition:.16s}
.appr-pill:hover{transform:translateY(-1px);border-color:color-mix(in srgb,var(--accent) 45%,var(--border))}
.appr-pill .dot{width:8px;height:8px;border-radius:50%;background:var(--muted);flex:none}
.appr-pill.on{background:linear-gradient(120deg,#169c5b,#1f9d63);border-color:transparent;color:#fff;
box-shadow:0 6px 16px rgba(31,157,99,.3)}
.appr-pill.on .dot{background:#a7ffcf;box-shadow:0 0 0 3px rgba(167,255,207,.28)}
.fsec{font-size:11.5px;font-weight:800;letter-spacing:.08em;color:var(--accent);margin:18px 0 4px;padding-top:12px;
border-top:1px dashed var(--border)}
.switch-row{display:flex;align-items:center;justify-content:space-between;gap:14px;padding:12px 14px;border-radius:14px;
background:var(--bg);border:1px solid var(--border);margin-top:10px}
.switch-row input[type=checkbox]{width:auto;transform:scale(1.25);accent-color:var(--accent);flex:none}
.hist-list{display:flex;flex-direction:column;gap:8px;margin-top:8px;max-height:220px;overflow:auto}
.hist-item{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:9px 12px;border-radius:11px;
background:var(--bg);border:1px solid var(--border);font-size:12.5px}
.btn:hover{filter:brightness(.965);transform:translateY(-1px)}
.btn:active{transform:translateY(0)}
.btn.primary{background:linear-gradient(120deg,var(--accent),var(--accent2));color:var(--on-accent);flex:1;
box-shadow:0 6px 16px color-mix(in srgb,var(--accent) 36%,transparent)}
.btn.primary:hover{filter:brightness(1.07)}
.btn.danger{background:#fde3e4;color:var(--danger)}body.dark .btn.danger{background:#3d1e22}
.btn:disabled{opacity:.5;cursor:wait;transform:none}
.fab{position:fixed;right:30px;bottom:30px;background:linear-gradient(120deg,var(--accent),var(--accent2));
color:#fff;padding:15px 27px;border-radius:999px;font-weight:800;font-size:15.5px;
box-shadow:0 14px 34px color-mix(in srgb,var(--accent) 48%,transparent),inset 0 1px 0 rgba(255,255,255,.3);
z-index:40;transition:transform .16s,filter .16s}
.fab:hover{transform:translateY(-2px);filter:brightness(1.06)}
.empty{text-align:center;color:var(--muted);padding:64px 24px;font-size:14.5px;line-height:2;
background:color-mix(in srgb,var(--surface) 62%,transparent);border:1.5px dashed var(--border);border-radius:var(--radius)}
.mask{position:fixed;inset:0;background:rgba(14,11,36,.5);z-index:50;display:none;
align-items:flex-end;justify-content:center;backdrop-filter:blur(3px)}
.mask.show{display:flex}
.sheet{background:var(--surface);width:min(640px,96vw);max-height:92vh;overflow:auto;
border-radius:24px 24px 0 0;padding:8px 27px 27px;animation:up .22s ease;
box-shadow:0 28px 70px rgba(10,8,40,.35);scrollbar-width:thin}
@media(min-width:760px){.mask{align-items:center}.sheet{border-radius:24px}}
@keyframes up{from{transform:translateY(36px);opacity:.6}}
.handle{width:44px;height:5px;border-radius:99px;background:var(--border);margin:10px auto 15px}
.sheet h2{font-size:19.5px;margin-bottom:4px;letter-spacing:.01em}.sheet .sub{color:var(--muted);font-size:13px;line-height:1.55}
.frow{display:grid;grid-template-columns:1fr 1fr;gap:0 14px}
.plats{display:flex;gap:8px;flex-wrap:wrap;margin-top:4px}
.plat{padding:9px 18px;border-radius:12px;border:2px solid var(--border);font-weight:700;color:var(--muted);transition:.15s}
.plat:hover{border-color:color-mix(in srgb,var(--accent) 45%,var(--border));color:var(--text)}
.plat.on{color:#fff;border-color:transparent;box-shadow:0 6px 16px rgba(0,0,0,.18)}
.sacts{display:flex;gap:10px;margin-top:22px;flex-wrap:wrap}.sacts .btn{flex:1;padding:12px}
.toast{position:fixed;left:50%;bottom:34px;transform:translateX(-50%) translateY(80px);
background:#1d1f26;color:#fff;padding:12px 22px;border-radius:999px;z-index:99;font-size:14px;
transition:.25s;max-width:90vw;box-shadow:0 12px 34px rgba(0,0,0,.32)}
.toast.show{transform:translateX(-50%)}
.toast.err{background:var(--danger)}
.list{display:flex;flex-direction:column;gap:11px}
.rowcard{background:var(--surface);border:1px solid var(--border);border-radius:15px;padding:15px 18px;
box-shadow:var(--shadow);display:flex;gap:12px;align-items:center;flex-wrap:wrap;
transition:transform .16s,box-shadow .16s,border-color .16s}
.rowcard:hover{transform:translateY(-2px);box-shadow:var(--shadow-hover);
border-color:color-mix(in srgb,var(--accent) 28%,var(--border))}
.rowcard .grow{flex:1;min-width:200px}
.small{font-size:12.5px;color:var(--muted);line-height:1.65;word-break:break-all}
.result{background:var(--bg);border:1px solid var(--border);border-radius:14px;
padding:14px 16px;font-size:13px;white-space:pre-wrap;word-break:break-all;margin-top:12px;line-height:1.75}
.result.err{color:var(--danger);border-color:color-mix(in srgb,var(--danger) 35%,var(--border));
background:color-mix(in srgb,var(--danger) 6%,var(--surface))}
.ip-wrap{animation:ipIn .45s cubic-bezier(.2,.9,.3,1.15) both;margin-top:12px}
@keyframes ipIn{from{opacity:0;transform:translateY(14px) scale(.985)}}
.ipcard{white-space:normal;position:relative;overflow:hidden;
background:linear-gradient(135deg,color-mix(in srgb,var(--accent) 9%,var(--surface)),var(--surface) 58%);
border:1px solid color-mix(in srgb,var(--accent) 26%,var(--border));
border-radius:18px;padding:17px 18px 15px;box-shadow:var(--shadow)}
.ipcard::before{content:"";position:absolute;inset:0 0 auto;height:3px;
background:linear-gradient(90deg,var(--accent),var(--accent2),var(--ok));
background-size:200% 100%;animation:ipSheen 3.2s linear infinite}
@keyframes ipSheen{to{background-position:-200% 0}}
.ip-head{display:flex;gap:9px;align-items:center;flex-wrap:wrap;margin-bottom:13px}
.ip-badge{display:inline-flex;gap:6px;align-items:center;font-size:12px;font-weight:800;
padding:4.5px 13px;border-radius:999px;letter-spacing:.03em;color:#fff;
background:linear-gradient(120deg,var(--accent),var(--accent2));
box-shadow:0 5px 14px color-mix(in srgb,var(--accent) 38%,transparent)}
.ip-badge::before{content:"";width:7px;height:7px;border-radius:50%;background:#7dffb0;
box-shadow:0 0 0 0 rgba(60,220,130,.55);animation:ipDot 1.8s infinite}
@keyframes ipDot{70%{box-shadow:0 0 0 6px rgba(60,220,130,0)}100%{box-shadow:0 0 0 0 rgba(60,220,130,0)}}
.ip-badge.direct{background:linear-gradient(120deg,#f2b63c,#e08a00);color:#fff8e6;
box-shadow:0 5px 14px rgba(232,161,58,.4)}
.ip-place{font-size:16px;font-weight:800;display:flex;gap:7px;align-items:center}
.ip-place .flag{font-size:22px;line-height:1}
.ip-addr{font-size:12.5px;color:var(--muted);font-variant-numeric:tabular-nums;word-break:break-all}
.ip-chain{display:flex;align-items:flex-start;gap:4px;margin:4px 2px 2px}
.chain-node{flex:0 0 84px;text-align:center;min-width:0}
.chain-ico{width:47px;height:47px;margin:0 auto;border-radius:50%;display:grid;place-items:center;
font-size:19px;font-weight:800;background:var(--surface);color:var(--accent2);
border:2px solid color-mix(in srgb,var(--accent) 45%,var(--border));
box-shadow:0 6px 16px rgba(30,27,75,.13),inset 0 1px 0 rgba(255,255,255,.5)}
body.dark .chain-ico{color:#c9c2ff}
.chain-ico.exit{color:var(--ok);border-color:color-mix(in srgb,var(--ok) 55%,var(--border));font-size:21px}
.chain-ico.bad{color:var(--danger);border-color:color-mix(in srgb,var(--danger) 55%,var(--border))}
.chain-title{font-size:12.5px;font-weight:800;margin-top:6px}
.chain-sub{font-size:11px;color:var(--muted);line-height:1.45;word-break:break-word;font-variant-numeric:tabular-nums}
.chain-link{flex:1;position:relative;height:2px;margin-top:24px;border-radius:2px;
background:repeating-linear-gradient(90deg,color-mix(in srgb,var(--accent) 55%,transparent) 0 6px,transparent 6px 12px);
background-size:24px 2px;animation:ipDash .7s linear infinite}
@keyframes ipDash{to{background-position-x:24px}}
.chain-link span{position:absolute;left:50%;top:-17px;transform:translateX(-50%);
font-size:10.5px;color:var(--muted);font-weight:700;white-space:nowrap}
.chain-link::after{content:"";position:absolute;top:50%;left:0;width:8px;height:8px;border-radius:50%;
background:var(--accent);box-shadow:0 0 10px color-mix(in srgb,var(--accent) 80%,transparent);
transform:translate(-50%,-50%);animation:ipTravel 1.9s ease-in-out infinite}
.chain-link.l2::after{animation-delay:.95s;background:var(--ok)}
@keyframes ipTravel{0%{left:2%;opacity:0}18%{opacity:1}82%{opacity:1}100%{left:98%;opacity:0}}
.ip-loading .chain-node{opacity:.45;transition:opacity .3s}
.ip-loading .chain-node .chain-ico{animation:nodePulse 1.9s ease-in-out infinite}
.ip-loading .chain-node:nth-child(3){animation-delay:.6s}
.ip-loading .chain-node:nth-child(5){animation-delay:1.2s}
.ip-loading .chain-node:nth-child(3) .chain-ico{animation-delay:.6s}
.ip-loading .chain-node:nth-child(5) .chain-ico{animation-delay:1.2s}
@keyframes nodePulse{0%,55%,100%{transform:scale(1);box-shadow:0 6px 16px rgba(30,27,75,.13)}
18%{transform:scale(1.16);border-color:var(--accent);
box-shadow:0 0 0 7px color-mix(in srgb,var(--accent) 18%,transparent),0 10px 22px rgba(30,27,75,.2)}}
.ip-stage{display:flex;justify-content:space-between;gap:10px;margin-top:13px;
font-size:12.5px;color:var(--muted);font-weight:600}
.ip-stage b{color:var(--text);font-variant-numeric:tabular-nums}
.scan{height:6px;border-radius:99px;background:var(--soft);overflow:hidden;margin-top:8px;
box-shadow:inset 0 1px 3px rgba(30,27,75,.15)}
.scan i{display:block;height:100%;width:38%;border-radius:99px;
background:linear-gradient(90deg,var(--accent),var(--ok));animation:scanMove 1.25s ease-in-out infinite alternate}
@keyframes scanMove{from{transform:translateX(-15%)}to{transform:translateX(175%)}}
.skel{margin-top:14px;display:flex;flex-direction:column;gap:9px}
.skel i{display:block;height:13px;border-radius:7px;
background:linear-gradient(100deg,var(--soft) 35%,color-mix(in srgb,var(--surface) 65%,var(--soft)) 50%,var(--soft) 65%);
background-size:220% 100%;animation:skelMove 1.3s linear infinite}
.skel i:nth-child(2){width:78%;animation-delay:.15s}.skel i:nth-child(3){width:56%;animation-delay:.3s}
@keyframes skelMove{to{background-position-x:-220%}}
.ip-result .chain-node{animation:nodePop .55s cubic-bezier(.2,1.4,.4,1) both;animation-delay:calc(var(--i)*.16s)}
@keyframes nodePop{from{opacity:0;transform:translateY(10px) scale(.7)}}
.ip-status{margin-top:11px;font-size:13.5px;font-weight:800;color:var(--ok);
animation:tagIn .45s .4s both;font-variant-numeric:tabular-nums}
.ip-status.bad{color:var(--danger)}
.ip-quality{display:flex;gap:17px;align-items:center;margin-top:14px;padding:15px 16px;
background:color-mix(in srgb,var(--surface) 72%,var(--soft));border:1px solid var(--border);
border-radius:16px;animation:tagIn .5s .3s both}
.ring-wrap{position:relative;width:92px;height:92px;flex:none}
.ring-svg{display:block;width:92px;height:92px;transform:rotate(-90deg)}
.ring-svg circle{fill:none;stroke-width:9;stroke-linecap:round}
.ring-svg .track{stroke:var(--soft)}
.ring-svg .prog{stroke:var(--c,var(--ok));stroke-dasharray:226.2;stroke-dashoffset:var(--off,226.2);
animation:ringFill 1.15s .35s cubic-bezier(.22,.8,.3,1) both;
filter:drop-shadow(0 3px 6px color-mix(in srgb,var(--c,var(--ok)) 45%,transparent))}
@keyframes ringFill{from{stroke-dashoffset:226.2}}
.ring-center{position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;line-height:1}
.ring-center b{font-size:25px;font-variant-numeric:tabular-nums}
.ring-center i{font-style:normal;font-size:10px;color:var(--muted);font-weight:800;letter-spacing:.14em}
.ip-qmain{flex:1;min-width:0}
.bar-row{display:grid;grid-template-columns:52px 1fr 44px;gap:9px;align-items:center;
font-size:12px;font-weight:700;color:var(--muted);margin:5px 0;font-variant-numeric:tabular-nums}
.bar-row b{color:var(--text);text-align:right}
.meter{height:9px;border-radius:99px;background:var(--soft);overflow:hidden;
box-shadow:inset 0 1px 3px rgba(30,27,75,.16)}
.meter i{display:block;height:100%;width:var(--w,0%);border-radius:99px;
background:linear-gradient(90deg,var(--ok),#35c47f);box-shadow:inset 0 1px 0 rgba(255,255,255,.45);
animation:meterFill 1s .45s cubic-bezier(.22,.8,.3,1) both}
.meter.risk i{background:linear-gradient(90deg,#f2c14e,var(--danger))}
.meter.fraud i{background:var(--fc,var(--ok))}
@keyframes meterFill{from{width:0}}
.ippure{display:flex;align-items:baseline;gap:10px;margin-top:9px;flex-wrap:wrap}
.ippure .lab{font-size:12px;font-weight:800;letter-spacing:.06em;color:var(--muted)}
.ippure-num{font-size:31px;font-weight:900;line-height:1;color:var(--fc,var(--ok));
font-variant-numeric:tabular-nums;text-shadow:0 4px 16px color-mix(in srgb,var(--fc,var(--ok)) 35%,transparent)}
.ippure .hint{font-size:11.5px;color:var(--muted)}
.ippure-na{font-size:19px;font-weight:900;color:var(--muted)}
.ip-tags{display:flex;flex-wrap:wrap;gap:7px;margin-top:13px}
.ip-tag{font-size:12px;font-weight:800;padding:5px 12px;border-radius:999px;
background:var(--soft);color:var(--accent2);border:1px solid transparent;
animation:tagIn .45s both;animation-delay:calc(.45s + var(--i)*.07s)}
body.dark .ip-tag{color:#c9c2ff}
.ip-tag.good{background:#dcf5e8;color:var(--ok)}body.dark .ip-tag.good{background:#173a29}
.ip-tag.bad{background:#fde3e4;color:var(--danger)}body.dark .ip-tag.bad{background:#3d1e22}
.ip-tag.warn{background:#fff0cf;color:#8a5f00}body.dark .ip-tag.warn{background:#3d3312;color:#f2c14e}
.ip-tag.strong{background:linear-gradient(120deg,var(--accent),var(--accent2));color:#fff}
@keyframes tagIn{from{opacity:0;transform:translateY(9px) scale(.94)}}
.ip-meta{margin-top:11px;font-size:12px;color:var(--muted);line-height:1.7;word-break:break-all;
animation:tagIn .45s .85s both}
.ip-warn{display:block;margin-top:12px;padding:11px 14px;border-radius:12px;font-size:13px;line-height:1.65;
color:#7a5200;font-weight:700;border:1.5px solid #eec25e;
background:repeating-linear-gradient(45deg,#fff6dd 0 14px,#fff0c4 14px 28px);
animation:warnIn .5s .55s cubic-bezier(.2,1.3,.4,1) both}
body.dark .ip-warn{color:#f2c14e;border-color:#6b5a1e;
background:repeating-linear-gradient(45deg,#332b10 0 14px,#3d3312 14px 28px)}
@keyframes warnIn{from{opacity:0;transform:translateX(-14px)}55%{transform:translateX(4px)}}
.ip-apply{margin-top:10px;padding:9px 18px;animation:tagIn .45s .7s both}
.ip-details{margin-top:12px;font-size:12.5px}
.ip-details summary{cursor:pointer;color:var(--muted);font-weight:700;padding:4px 0}
.ip-report{font-size:12.5px;white-space:pre-wrap;word-break:break-all;line-height:1.8;
font-variant-numeric:tabular-nums;background:var(--bg);border:1px solid var(--border);
border-radius:12px;padding:11px 14px;margin-top:6px}
.ip-error{animation:ipShake .45s both}
@keyframes ipShake{20%{transform:translateX(-6px)}45%{transform:translateX(5px)}70%{transform:translateX(-3px)}}
@media(max-width:560px){.chain-node{flex-basis:64px}.ip-quality{flex-direction:column;align-items:flex-start}}
.score{display:inline-grid;place-items:center;width:56px;height:56px;border-radius:50%;
font-weight:800;font-size:17px;color:#fff;flex:none}
.menu{position:absolute;right:14px;top:56px;background:var(--surface);border-radius:14px;
box-shadow:0 16px 44px rgba(10,8,40,.24);padding:7px;z-index:20;min-width:185px;border:1px solid var(--border)}
.menu button{display:block;width:100%;text-align:left;padding:9px 13px;border-radius:9px;font-size:13.5px;font-weight:600;transition:.13s}
.menu button:hover{background:var(--soft)}.menu button.danger{color:var(--danger)}
.check{display:flex;gap:9px;align-items:center;font-size:14px;margin:13px 0;color:var(--text);font-weight:600}
.check input{width:auto;transform:scale(1.25);accent-color:var(--accent)}
.swatches{display:flex;gap:10px;margin-top:6px}
.sw{width:42px;height:42px;border-radius:50%;border:3px solid transparent;cursor:pointer;transition:.15s}
.sw:hover{transform:scale(1.08)}
.sw.on{border-color:var(--text)}
.msg{background:var(--bg);border:1px solid var(--border);border-radius:12px;padding:10px 14px;margin:8px 0;font-size:13.5px;line-height:1.6}
select.sort{width:auto;border-radius:999px;font-weight:600;box-shadow:var(--shadow)}

/* ---- launch splash (v0.5.4): particles, fanning cards, glowing
   fingerprint, shine wordmark, then fade into the main UI ---- */
#splash{position:fixed;inset:0;z-index:200;display:grid;place-items:center;overflow:hidden;
background:radial-gradient(720px 460px at 50% 42%,rgba(255,255,255,.20),transparent 65%),
linear-gradient(135deg,#2B1055,var(--accent) 55%,#3D5AFE);color:#fff;cursor:pointer;
transition:opacity .38s ease,transform .38s ease}
#splash.bye{opacity:0;transform:translateY(26px);pointer-events:none}
#splash .stars{position:absolute;inset:0}
#splash .star{position:absolute;width:3px;height:3px;border-radius:50%;background:#fff;
box-shadow:0 0 8px rgba(255,255,255,.9);animation:starIn .9s cubic-bezier(.22,.8,.3,1) both,twinkle 1.1s .9s ease-in-out infinite alternate}
@keyframes starIn{from{transform:translate(var(--dx),var(--dy)) scale(.4);opacity:0}
to{transform:translate(0,0) scale(1);opacity:.95}}
@keyframes twinkle{from{opacity:.45}to{opacity:1}}
#splash .stage{position:relative;text-align:center;animation:pushIn 1.6s cubic-bezier(.22,.8,.3,1) both}
@keyframes pushIn{from{transform:scale(1.07)}to{transform:scale(1)}}
#splash .cards{position:relative;width:132px;height:143px;margin:0 auto}
#splash .lcard{position:absolute;inset:0;border-radius:29px;box-shadow:0 22px 44px rgba(10,6,50,.38)}
#splash .lc1{background:#2B1055;animation:fan1 1.25s cubic-bezier(.22,.9,.3,1) both}
#splash .lc2{background:#3D5AFE;animation:fan2 1.25s cubic-bezier(.22,.9,.3,1) both}
#splash .lc3{background:linear-gradient(135deg,#fff,#E9E6FF);display:grid;place-items:center;
animation:fan3 1.25s cubic-bezier(.22,.9,.3,1) both}
@keyframes fan1{0%{transform:translateY(120px) rotate(0);opacity:0}
45%{transform:translate(-74px,10px) rotate(-22deg);opacity:1}
100%{transform:translate(20px,-20px) rotate(6deg);opacity:1}}
@keyframes fan2{0%{transform:translateY(120px);opacity:0}
45%{transform:translate(0,-18px);opacity:1}
100%{transform:translate(10px,-10px) rotate(3deg);opacity:1}}
@keyframes fan3{0%{transform:translateY(120px) rotate(0) scaleX(1);opacity:0}
30%{transform:translate(74px,10px) rotate(22deg) scaleX(.14);opacity:1}
60%{transform:translate(30px,2px) rotate(9deg) scaleX(.85)}
100%{transform:translate(0,0) rotate(0) scaleX(1);opacity:1}}
#splash .ring{position:absolute;left:50%;top:50%;width:150px;height:150px;margin:-75px;
border:2px solid rgba(255,255,255,.5);border-radius:50%;opacity:0;
animation:ringPulse 1s .75s ease-out both}
#splash .ring.r2{animation-delay:1.02s}
@keyframes ringPulse{0%{transform:scale(.55);opacity:.55}100%{transform:scale(1.9);opacity:0}}
#splash svg.fp{width:86px;height:93px;overflow:visible}
#splash svg.fp path{fill:none;stroke:#2B1055;stroke-width:5;stroke-linecap:round;
stroke-dasharray:340;stroke-dashoffset:340;filter:drop-shadow(0 0 5px rgba(108,92,231,.85));
animation:fpDraw .65s ease-out both}
#splash svg.fp path:nth-child(1){animation-delay:.55s}
#splash svg.fp path:nth-child(2){animation-delay:.70s}
#splash svg.fp path:nth-child(3){animation-delay:.85s}
#splash svg.fp path:nth-child(4){animation-delay:1.0s}
#splash svg.fp line{stroke:#2B1055;stroke-width:6;stroke-linecap:round;
stroke-dasharray:60;stroke-dashoffset:60;animation:fpDraw .35s 1.12s ease-out both}
@keyframes fpDraw{to{stroke-dashoffset:0}}
#splash .word{margin-top:34px;font-size:42px;font-weight:800;letter-spacing:3px;position:relative;
display:inline-block;overflow:hidden;animation:wordUp .55s .85s cubic-bezier(.22,.9,.3,1) both}
#splash .word small{font-size:16px;letter-spacing:7px;margin-left:14px;font-weight:700;opacity:.92}
#splash .word::after{content:"";position:absolute;inset:0;
background:linear-gradient(105deg,transparent 32%,rgba(255,255,255,.75) 50%,transparent 68%);
transform:translateX(-130%);animation:shine .7s 1.12s ease both}
@keyframes shine{to{transform:translateX(130%)}}
@keyframes wordUp{from{opacity:0;transform:translateY(26px)}to{opacity:1;transform:none}}
#splash .slogan{margin-top:9px;font-size:14px;opacity:.85;letter-spacing:1px;
animation:wordUp .55s 1.02s cubic-bezier(.22,.9,.3,1) both}
body.just-launched .card{animation:cardPop .5s cubic-bezier(.2,1.25,.35,1) both}
body.just-launched .card:nth-child(2){animation-delay:.07s}
body.just-launched .card:nth-child(3){animation-delay:.14s}
body.just-launched .card:nth-child(4){animation-delay:.21s}
body.just-launched .card:nth-child(n+5){animation-delay:.28s}
@keyframes cardPop{from{opacity:0;transform:translateY(34px) scale(.97)}}
@media(prefers-reduced-motion:reduce){*{transition:none!important;animation:none!important}}
</style></head><body>
<div id="splash" role="presentation" aria-hidden="true">
<div class="stars" id="splash-stars"></div>
<div class="stage"><div class="cards">
<div class="ring"></div><div class="ring r2"></div>
<div class="lcard lc1"></div><div class="lcard lc2"></div>
<div class="lcard lc3"><svg class="fp" viewBox="0 0 100 108">
<path d="M14 92 V54 a36 39 0 0 1 72 0 V92"/>
<path d="M26 96 V56 a24 26 0 0 1 48 0 V96"/>
<path d="M38 99 V58 a12 13 0 0 1 24 0 V99"/>
<path d="M50 62 v37"/><line x1="50" y1="34" x2="50" y2="58"/>
</svg></div></div>
<div class="word">千面<small>PERSONA</small></div>
<div class="slogan">千人千面 · 每个账号一张独立的脸</div>
</div></div>
<header><div class="hrow">
<div class="logo">千</div>
<div><h1>千面<small>PERSONA</small></h1><div class="hstats" id="hstats"></div></div>
<div class="hsp"></div>
<button class="hbtn" onclick="openSync()" id="b-sync">⇅ 同步</button>
<button class="hbtn" onclick="openSettings()" id="b-set">⚙ 设置</button>
</div>
<nav id="nav"></nav></header>
<main id="main"></main>
<button class="fab" id="fab" onclick="openAccount()">＋ 新建账号</button>
<div class="mask" id="mask" onclick="if(event.target===this)closeSheet()">
<div class="sheet" id="sheet"></div></div>
<div class="toast" id="toast"></div>
<script>
const TOKEN="__TOKEN__";
let S=null,view="accounts",platF="全部",groupF="全部",query="",sortBy="recent",filtersOpen=true,apprOnly=false,lastSeenApprTs=0;
const PCOLOR={Muse:"linear-gradient(135deg,#d97757,#b85c3e)",Gemini:"linear-gradient(135deg,#4285f4,#7b5cf0)",
ChatGPT:"linear-gradient(135deg,#10a37f,#0b7a5e)"};
const I18N={zh:{accounts:"账号",quota:"额度",pool:"代理池",groups:"群组",sync:"⇅ 同步",set:"⚙ 设置",
new:"＋ 新建账号",search:"搜索账号 / 备注 / 分组…",launch:"▶ 启动",edit:"编辑",all:"全部",
running:"运行中",approval:"🔴 待审批",noquota:"额度未录入",remain:"剩余",
autoOn:"Muse 自动审批：已开启",autoOff:"Muse 自动审批：已关闭",autoBadge:"⚡ 自动允许",manualBadge:"🛡 仅手动",
rules:"审批规则/日志"},
en:{accounts:"Accounts",quota:"Quota",pool:"Proxy Pool",groups:"Groups",sync:"⇅ Sync",set:"⚙ Settings",
new:"＋ New Account",search:"Search name / note / group…",launch:"▶ Launch",edit:"Edit",all:"All",
running:"Running",approval:"🔴 Approval",noquota:"No quota yet",remain:"Left",
autoOn:"Muse Auto-Approve: ON",autoOff:"Muse Auto-Approve: OFF",autoBadge:"⚡ Auto-Allow",manualBadge:"🛡 Manual",
rules:"Rules & Log"}};
const t=k=>(I18N[S?.settings.language]||I18N.zh)[k]||k;
const esc=s=>String(s??"").replace(/[&<>"']/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));
async function api(action,body={}){
 const r=await fetch("/api/"+action,{method:"POST",headers:{"Content-Type":"application/json",
 "X-Persona-Token":TOKEN},body:JSON.stringify(body)});
 const d=await r.json(); if(d.error) throw new Error(d.error); return d;}
let toastTimer;
function toast(msg,err){const el=document.getElementById("toast");el.textContent=msg;
 el.className="toast show"+(err?" err":"");clearTimeout(toastTimer);
 toastTimer=setTimeout(()=>el.className="toast",3600);}
async function act(action,body,refresh=true){try{const d=await api(action,body);
 if(d.msg)toast(d.msg); if(refresh)await load(); return d;}
 catch(e){toast(e.message,true);throw e;}}
async function load(){S=await api("state");
 const latest=(S.approval?.history||[])[0];
 if(latest&&latest.ts>lastSeenApprTs){
  if(lastSeenApprTs>0)toast(`⚡ 已自动允许「${latest.name}」（${latest.label}）`);
  lastSeenApprTs=latest.ts;}
 applyTheme();render();}
function applyTheme(){const st=S.settings,th=S.themes[st.theme];
 const dark=st.mode==="dark"||(st.mode==="system"&&matchMedia("(prefers-color-scheme: dark)").matches);
 document.body.classList.toggle("dark",dark);
 const r=document.documentElement.style;
 r.setProperty("--accent",th.accent);r.setProperty("--accent2",th.accent_active);
 r.setProperty("--on-accent",th.on_accent);
 r.setProperty("--soft",dark?th.accent_soft_dark:th.accent_soft_light);
 document.getElementById("b-sync").textContent=t("sync");
 document.getElementById("b-set").textContent=(typeof updateKnown!=="undefined"&&updateKnown?"🔴 ":"")+t("set");
 document.getElementById("fab").textContent=t("new");}
function fmtMs(ms){if(!ms)return"";const d=new Date(ms);
 return `${d.getMonth()+1}-${String(d.getDate()).padStart(2,"0")} ${String(d.getHours()).padStart(2,"0")}:${String(d.getMinutes()).padStart(2,"0")}`;}
function quotaHTML(p){const q=p.quota;
 if(q.pct===null)return `<div class="qtext" style="margin-top:13px"><span>${t("noquota")}</span><span>${q.failed_at?"⚠ "+fmtMs(q.failed_at):""}</span></div>`;
 const cls=q.pct<10||q.low?"low":q.pct<30?"mid":"";
 return `<div class="qbar"><div class="qfill ${cls}" style="width:${q.pct}%"></div></div>
 <div class="qtext"><span>${t("remain")} <b>${q.remaining}${esc(q.unit)}</b>${q.total?"/"+q.total:""}</span>
 <span>${Math.round(q.pct)}%${q.reset_at?" · ↻"+fmtMs(q.reset_at):""}${q.updated_at?" · "+fmtMs(q.updated_at):""}</span></div>`;}
function render(){const nav=document.getElementById("nav");
 nav.innerHTML=["accounts","quota","pool","groups"].map(v=>
 `<button class="${view===v?"on":""}" onclick="view='${v}';render()">${t(v)}</button>`).join("");
 const run=S.profiles.filter(p=>p.running).length;
 const appr=S.profiles.filter(p=>p.approval_pending_at).length;
 const autoCnt=S.approval?.total_auto_approved||0;
 const poolFail=(S.pool_health_summary||[0,0])[1]||0;
 document.getElementById("hstats").textContent=
 `${S.profiles.length} 个账号 · ${run} 运行中${S.approval?.auto_enabled?" · ⚡ Muse 自动审批开":""}${autoCnt?"（已允许 "+autoCnt+" 次）":""}${appr?" · 🔴 "+appr+" 待审批":""}${poolFail?" · ⚠ 代理池 "+poolFail+" 个节点连不上":""} · v${S.version}`;
 document.getElementById("fab").style.display=view==="accounts"?"":"none";
 ({accounts:renderAccounts,quota:renderQuota,pool:renderPool,groups:renderGroups})[view]();}
function filtered(){let ps=S.profiles.filter(p=>{
 const plat=platF==="全部"||(platF==="其他"?!PCOLOR[p.platform]:p.platform===platF);
 const grp=groupF==="全部"||(groupF==="未分组"?!p.group:p.group===groupF);
 const ap=!apprOnly||!!p.approval_pending_at;
 const q=query.toLowerCase();
 const hit=!q||(p.name+p.note+p.group+p.platform+p.proxy_display).toLowerCase().includes(q);
 return plat&&grp&&ap&&hit;});
 if(sortBy==="name")ps.sort((a,b)=>a.name.localeCompare(b.name));
 else if(sortBy==="quota")ps.sort((a,b)=>((a.show_quota?a.quota.pct:null)??999)-((b.show_quota?b.quota.pct:null)??999));
 else ps.sort((a,b)=>(b.pinned-a.pinned)||(b.last_active_at-a.last_active_at));
 return ps;}
function filterSummaryHTML(){
 const active=[query?`搜索「${query}」`:"",platF!=="全部"?platF:"",groupF!=="全部"?groupF:"",apprOnly?"仅看待审批":""].filter(Boolean);
 return active.length?`<span class="small">筛选中：${esc(active.join(" · "))} <a href="#" onclick="query='';platF='全部';groupF='全部';apprOnly=false;renderAccounts();return false">清除</a></span>`:"";
}
function updateAccountGrid(){
 const ps=filtered();
 const fs=document.getElementById("filter-status");
 if(fs)fs.innerHTML=filterSummaryHTML();
 const grid=document.getElementById("accounts-grid");
 if(!grid)return;
 grid.innerHTML=ps.length?`<div class="grid">${ps.map(cardHTML).join("")}</div>`
 :`<div class="empty">${S.profiles.length?"没有匹配的账号，试试清除筛选":"还没有账号<br>点右下角「新建账号」，选好地区时区和代理再首次登录"}</div>`;
}
function renderAccounts(){const groups=[...new Set(S.profiles.map(p=>p.group).filter(Boolean))];
 const chips=(vals,cur,fn)=>vals.map(v=>`<button class="chip ${cur===v?"on":""}" onclick="${fn}('${esc(v)}')">${esc(v)}</button>`).join("");
 const active=[query?`搜索「${query}」`:"",platF!=="全部"?platF:"",groupF!=="全部"?groupF:"",apprOnly?"仅看待审批":""].filter(Boolean);
 const appr=S.profiles.filter(p=>p.approval_pending_at).length;
 const poolFail=(S.pool_health_summary||[0,0])[1]||0;
 const poolChecking=(S.pool_health_summary||[0,0,0])[2]||0;
 const autoOn=!!S.approval?.auto_enabled;
 document.getElementById("main").innerHTML=`
 <div class="toolbar" style="margin-bottom:10px">
 <button class="btn" style="flex:none" onclick="filtersOpen=!filtersOpen;renderAccounts()">${filtersOpen?"▾ 收起筛选":"▸ 展开筛选"}${active.length?"（"+active.length+"）":""}</button>
 <span id="filter-status">${filterSummaryHTML()}</span>
 ${appr?`<button class="btn danger" style="flex:none;padding:6px 12px;font-size:12.5px" onclick="apprOnly=!apprOnly;renderAccounts()">🔴 ${appr} 待审批${apprOnly?"（查看全部）":""}</button>`:""}
 ${poolFail?`<span class="small" style="color:#e5484d;cursor:pointer" onclick="view='pool';render()">⚠ 代理池 ${poolFail} 个节点连不上 · 查看</span>`
 :poolChecking?`<span class="small">正在检测代理池连通性…（${poolChecking} 个）</span>`:""}
 <div class="appr-bar">
  <button class="appr-pill ${autoOn?"on":""}" onclick="act('toggle_auto_approve',{})" title="点击一键开启或关闭 Muse 全自动审批（自动点允许）">
   <span class="dot"></span><span>${autoOn?t("autoOn"):t("autoOff")}</span>
  </button>
  <button class="btn" style="flex:none;padding:7px 12px;font-size:12.5px" onclick="openApprovalSettings()">⚙ ${t("rules")}</button>
 </div>
 </div>
 ${filtersOpen?`<div class="toolbar"><div class="search"><span>🔍</span>
 <input id="acc-search" placeholder="${t("search")}" value="${esc(query)}" oninput="query=this.value;updateAccountGrid()"></div>
 <select class="sort" onchange="sortBy=this.value;updateAccountGrid()">
 <option value="recent" ${sortBy==="recent"?"selected":""}>最近活跃</option>
 <option value="name" ${sortBy==="name"?"selected":""}>名称</option>
 <option value="quota" ${sortBy==="quota"?"selected":""}>额度低优先</option></select></div>
 <div class="chips">${chips(["全部","Muse","Gemini","ChatGPT","其他"],platF,"setPlat")}</div>
 ${groups.length?`<div class="chips">${chips(["全部",...groups,"未分组"],groupF,"setGroup")}</div>`:""}`:""}
 <div id="accounts-grid"></div>`;
 updateAccountGrid();}
function setPlat(v){platF=v;renderAccounts();}
function setGroup(v){groupF=v;renderAccounts();}
function cardHTML(p){const col=PCOLOR[p.platform]||"linear-gradient(135deg,var(--accent),var(--accent2))";
 const autoTag=p.effective_auto_approve
  ?`<span class="tag auto">${t("autoBadge")}${p.auto_approved_count?" · "+p.auto_approved_count:""}</span>`
  :(p.auto_approve==="off"?`<span class="tag manual">${t("manualBadge")}</span>`:"");
 return `<div class="card ${p.approval_pending_at?"approval":""}">
 <div class="crow"><div class="avatar" style="background:${col}">${esc((p.name||"?")[0].toUpperCase())}</div>
 <div style="flex:1;min-width:0"><div class="cname">${p.pinned?"📌":""}${esc(p.name)}
 ${p.platform?`<span class="tag">${esc(p.platform)}</span>`:""}
 ${p.group?`<span class="tag">${esc(p.group)}</span>`:""}
 ${p.running?`<span class="tag run">● ${t("running")}</span>`:""}
 ${autoTag}
 ${p.approval_pending_at?`<span class="tag appr">${t("approval")}</span>`:""}</div>
 <div class="meta-list">
  <div class="meta-row" title="${esc(p.timezone+" · "+p.language)}"><span>◷ ${esc(p.timezone)} · ${esc(p.language)}</span></div>
  <div class="meta-row" title="${esc(p.proxy_display)}"><span>⤴ ${esc(p.proxy_display)}</span></div>
  ${p.note?`<div class="meta-row" title="${esc(p.note)}"><span>📝 ${esc(p.note)}</span></div>`:""}
  ${p.bound_node_unreachable?'<div class="meta-row err"><span>⚠ 绑定的代理节点连不上（代理池检测）</span></div>':""}
 </div></div>
 <button style="font-size:20px;color:var(--muted);padding:4px 8px;flex:none" onclick="toggleMenu(event,'${p.id}')">⋯</button></div>
 <div id="menu-${p.id}"></div>
 ${p.show_quota?quotaHTML(p):""}
 <div class="cacts"><button class="btn primary" onclick="act('launch',{id:'${p.id}'})">${t("launch")}</button>
 <button class="btn" onclick="openAccount('${p.id}')">${t("edit")}</button>
 ${p.show_quota?`<button class="btn" onclick="refreshQuota('${p.id}',this)">↻ 额度</button>`:""}</div></div>`;}
function toggleMenu(ev,id){ev.stopPropagation();const p=S.profiles.find(x=>x.id===id);
 const el=document.getElementById("menu-"+id);
 if(el.innerHTML){el.innerHTML="";return;}
 document.querySelectorAll("[id^=menu-]").forEach(m=>m.innerHTML="");
 el.innerHTML=`<div class="menu">
 <button onclick="act('toggle_auto_approve',{id:'${id}'})">${p.effective_auto_approve?"🛡 关闭此号自动审批":"⚡ 开启此号自动审批"}</button>
 <button onclick="act('pin',{id:'${id}'})">${p.pinned?"取消置顶":"📌 置顶"}</button>
 ${p.show_quota?`<button onclick="openQuota('${id}')">额度录入</button>`:""}
 <button onclick="openCustom('${id}')">环境信息（高级）</button>
 <button onclick="openCookie('${id}')">导入 Cookie</button>
 <button onclick="act('launch',{id:'${id}',check:'ippure'})">打开 IPPure 检测</button>
 <button onclick="act('copy',{id:'${id}'})">复制环境</button>
 <button onclick="if(confirm('换指纹等于换一台电脑，已登录账号可能要重新验证。继续？'))act('regen',{id:'${id}'})">换指纹</button>
 <button class="danger" onclick="if(confirm('删除「${esc(p.name)}」？Cookie 和登录状态一起删，找不回来。'))act('delete',{id:'${id}'})">删除账号</button></div>`;
 setTimeout(()=>document.addEventListener("click",()=>el.innerHTML="",{once:true}),0);}
async function refreshQuota(id,btn){btn.disabled=true;btn.textContent="获取中…";
 try{await act("quota_refresh",{id});}catch(e){await load();}}
function sheet(html){document.getElementById("sheet").innerHTML=
 `<div class="handle"></div>`+html;document.getElementById("mask").classList.add("show");}
function closeSheet(){document.getElementById("mask").classList.remove("show");}
const val=id=>document.getElementById(id)?.value??"";
let formPlat="Muse";
function openAccount(id){const p=id?S.profiles.find(x=>x.id===id):null;
 formPlat=p?p.platform||"Muse":"Muse";
 const groups=[...new Set(S.profiles.map(x=>x.group).filter(Boolean))];
 sheet(`<h2>${p?"编辑账号":"新建账号"}</h2><div class="sub">${p?"保存后下次启动生效":"要素创建时定型，首次打开前生效"}</div>
 <label>平台</label><div class="plats" id="plats"></div>
 <div class="small" style="margin-top:6px">Muse / Gemini / ChatGPT 显示额度；Outlook、Gmail 等非 AI 账号选「自定义」，不显示额度、不自动抓取（主页是邮箱域名时即使标签残留 Muse 也隐藏）。</div>
 <div class="frow"><div><label>账号名称</label><input id="f-name" value="${esc(p?.name||"")}" placeholder="如 Muse-01"></div>
 <div><label>分组（可自定义）</label><input id="f-group" list="glist" value="${esc(p?.group||"")}">
 <datalist id="glist">${groups.map(g=>`<option value="${esc(g)}">`).join("")}</datalist></div></div>
 <label>备注</label><input id="f-note" value="${esc(p?.note||"")}">
 <div class="frow"><div><label>显示额度</label><select id="f-quota-display">
 <option value="" ${!p?.quota_display?"selected":""}>自动（AI 显示 / 非 AI 隐藏）</option>
 <option value="show" ${p?.quota_display==="show"?"selected":""}>显示额度</option>
 <option value="hide" ${p?.quota_display==="hide"?"selected":""}>隐藏额度</option></select></div>
 <div><label>Muse 自动审批（自动点允许）</label><select id="f-auto-approve">
 <option value="" ${!p?.auto_approve?"selected":""}>跟随全局（当前：${S.approval?.auto_enabled?"开启":"关闭"}）</option>
 <option value="on" ${p?.auto_approve==="on"?"selected":""}>始终自动允许</option>
 <option value="off" ${p?.auto_approve==="off"?"selected":""}>仅提醒不自动点</option></select></div></div>
 <div class="fsec">环境与指纹</div>
 <div class="frow"><div><label>地区预设（时区+语言）</label><select id="f-region" onchange="regionPick()">
 ${S.regions.map(r=>`<option value="${r.id}" ${p&&p.region===r.id?"selected":""}>${esc(r.label)}</option>`).join("")}</select></div>
 <div><label>系统</label><select id="f-os">
 <option value="windows" ${p?.os==="windows"?"selected":""}>Windows</option>
 <option value="macos" ${p?.os==="macos"?"selected":""}>macOS</option></select></div></div>
 <div class="frow"><div><label>时区</label><input id="f-tz" list="tzlist" value="${esc(p?.timezone||"America/New_York")}">
 <datalist id="tzlist">${S.timezones.map(z=>`<option value="${z}">`).join("")}</datalist></div>
 <div><label>语言</label><input id="f-lang" list="langlist" value="${esc(p?.language||"en-US")}">
 <datalist id="langlist">${S.languages.map(z=>`<option value="${z}">`).join("")}</datalist></div></div>
 <label>机型模板（可选，安卓身份）</label><select id="f-device"><option value="">不套用</option>
 ${S.devices.map((d,i)=>`<option value="${i}">${esc(d)}</option>`).join("")}</select>
 <label>主页 URL</label><input id="f-home" value="${esc(p?.home_url||S.platforms[formPlat]||"")}">
 <div class="fsec">代理与测速</div>
 <label>代理 / 节点链接（vless:// vmess:// trojan:// ss:// hysteria2:// socks5:// http://，留空直连）</label>
 <textarea id="f-proxy" rows="2" placeholder="粘贴代理或节点链接；留空 = 直连（测本机出口）">${esc(p?.proxy_text||"")}</textarea>
 ${S.pool.nodes.length?`<label>从代理池选择</label><select onchange="if(this.value)document.getElementById('f-proxy').value=this.value">
 <option value="">— 选择节点 —</option>${S.pool.nodes.map(n=>`<option value="${esc(n.link)}">${esc(n.name||n.link.slice(0,40))}</option>`).join("")}</select>`:""}
 <label>测速目标</label><select id="f-ip-target" onchange="document.getElementById('f-ip-target-custom').style.display=this.value==='custom'?'':'none'">
 <option value="auto">自动（按账号平台/主页）</option>
 <option value="Muse">Muse · muse.ai</option>
 <option value="gemini">Gemini · gemini.google.com</option>
 <option value="chatgpt">ChatGPT · chatgpt.com</option>
 <option value="outlook">Outlook · outlook.live.com</option>
 <option value="custom">自定义域名…</option></select>
 <input id="f-ip-target-custom" placeholder="自定义测速域名（如 example.com）" style="display:none;margin-top:6px">
 <div class="sacts" style="margin-top:12px"><button class="btn" onclick="ipCheck('f-proxy','ip-result',this)">⚡ 测速查 IP</button></div>
 <div class="small" style="margin-top:6px">代理留空测速 = 直连测本机出口（质量卡标注「直连（本机出口）」）；填了代理/节点只走代理，失败不回退直连。</div>
 <div id="ip-result"></div>
 <label class="check"><input type="checkbox" id="f-pin" ${p?.pinned?"checked":""}> 置顶</label>
 <div class="sacts">${p?`<button class="btn primary" onclick="saveAccount('${p.id}')">保存</button>`
 :`<button class="btn" onclick="saveAccount(null,false)">仅创建</button>
   <button class="btn primary" onclick="saveAccount(null,true)">创建并打开</button>`}
 <button class="btn" onclick="closeSheet()">取消</button></div>`);
 renderPlats();}
function renderPlats(){document.getElementById("plats").innerHTML=
 ["Muse","Gemini","ChatGPT","自定义"].map(x=>{
 const col={Muse:"#c96a4a",Gemini:"#4285f4",ChatGPT:"#10a37f"}[x]||"#888";
 return `<button class="plat ${formPlat===x||(x==="自定义"&&!PCOLOR[formPlat])?"on":""}"
 style="${formPlat===x?`background:${col}`:""}" onclick="pickPlat('${x}')">${x}</button>`;}).join("");}
function pickPlat(x){formPlat=x==="自定义"?"":x;renderPlats();
 const home=document.getElementById("f-home");
 if(S.platforms[x]&&(!home.value||Object.values(S.platforms).includes(home.value)))home.value=S.platforms[x];}
function regionPick(){const r=S.regions.find(x=>x.id===val("f-region"));
 if(r){document.getElementById("f-tz").value=r.timezone;
 document.getElementById("f-lang").value=r.language;}}
async function saveAccount(id,open){const body={id,name:val("f-name"),platform:formPlat,
 group:val("f-group"),note:val("f-note"),region:val("f-region"),os:val("f-os"),
 timezone:val("f-tz"),language:val("f-lang"),device:val("f-device"),
 home_url:val("f-home"),proxy:val("f-proxy"),
 quota_display:val("f-quota-display"),
 auto_approve:val("f-auto-approve"),
 pinned:document.getElementById("f-pin").checked,open};
 try{let d=await act(id?"update":"create",body);
 if(d.need_confirm){if(confirm(d.msg)){body.confirm_os_change=true;
 d=await act("update",body);}else return;}
 closeSheet();}catch(e){}}
let ipSuggestedPreset=null;
function applyIpRegion(){const p=ipSuggestedPreset;if(!p)return;
 const reg=document.getElementById("f-region");if(reg)reg.value=p.id;
 const tz=document.getElementById("f-tz");if(tz)tz.value=p.timezone;
 const lang=document.getElementById("f-lang");if(lang)lang.value=p.language;
 toast(`已套用地区预设「${p.label}」（${p.timezone} / ${p.language}），保存后生效`);}
const reducedMotion=()=>matchMedia("(prefers-reduced-motion: reduce)").matches;
function countUp(el){const target=parseFloat(el.dataset.count);
 const suffix=el.dataset.suffix||"",dec=parseInt(el.dataset.dec||"0");
 if(reducedMotion()||isNaN(target)){el.textContent=target.toFixed(dec)+suffix;return;}
 const t0=performance.now(),dur=950;
 const tick=now=>{const k=Math.min(1,(now-t0)/dur),e=1-Math.pow(1-k,3);
  el.textContent=(target*e).toFixed(dec)+suffix;
  if(k<1)requestAnimationFrame(tick);};
 requestAnimationFrame(tick);}
function animateIpCard(box){box.querySelectorAll("[data-count]").forEach(countUp);}
function flagEmoji(cc){cc=(cc||"").trim().toUpperCase();
 if(cc.length!==2)return"🌐";
 return String.fromCodePoint(...[...cc].map(c=>0x1F1E6+c.charCodeAt(0)-65));}
function chainHTML(midTitle,midSub,midIcon,claudeSub,claudeBad,direct,targetLabel){
 return `<div class="ip-chain">
 <div class="chain-node" style="--i:0"><div class="chain-ico">⌘</div>
 <div class="chain-title">本机</div><div class="chain-sub">当前设备</div></div>
 <div class="chain-link"><span>${direct?"直连":"代理落地"}</span></div>
 <div class="chain-node" style="--i:1"><div class="chain-ico exit">${midIcon}</div>
 <div class="chain-title">${midTitle}</div><div class="chain-sub">${midSub}</div></div>
 <div class="chain-link l2"><span>探测</span></div>
 <div class="chain-node" style="--i:2"><div class="chain-ico${claudeBad?" bad":" exit"}">●</div>
 <div class="chain-title">${esc(targetLabel||"Muse")}</div><div class="chain-sub">${claudeSub}</div></div></div>`;}
function startIpLoading(outEl,direct,targetLabel){
 const tl=targetLabel||"Muse";
 const stages=direct?["直连探测本机出口…","IPPure + 三源交叉验证…",`测 ${tl} 延迟…`,"汇总质量评分…"]
  :["经代理建立链路…","探测落地出口…","IPPure + 三源交叉验证…",`测 ${tl} 延迟…`,"汇总质量评分…"];
 outEl.innerHTML=`<div class="ip-wrap"><div class="ipcard ip-loading">
 <div class="ip-head"><span class="ip-badge${direct?" direct":""}">${direct?"直连（本机出口）":"代理出口"}</span>
 <span class="ip-addr">${direct?"未经代理，测本机出口":"只走代理，失败不回退直连"}</span></div>
 ${chainHTML(direct?"直连出口":"落地节点","探测中…","◎","等待…",false,direct,tl)}
 <div class="ip-stage"><span class="ip-stage-text">${stages[0]}</span>
 <span>已用 <b class="ip-elapsed">0.0s</b></span></div>
 <div class="scan"><i></i></div>
 <div class="skel"><i></i><i></i><i></i></div></div></div>`;
 const t0=Date.now();let si=0;
 const el=outEl.querySelector(".ip-elapsed"),st=outEl.querySelector(".ip-stage-text");
 const timer=setInterval(()=>{if(el)el.textContent=((Date.now()-t0)/1000).toFixed(1)+"s";},100);
 const rot=setInterval(()=>{si=Math.min(si+1,stages.length-1);
  if(st)st.textContent=stages[si];},1500);
 return ()=>{clearInterval(timer);clearInterval(rot);};}
function ipTypeLabel(m){const f=m.flags||{};
 if(f.tor||f.proxy||f.vpn)return"代理/VPN";
 if(f.hosting)return"机房";
 if(f.mobile)return"移动";
 if(m.is_residential===true)return"住宅ISP";
 return"未知";}
function ipResultHTML(d){
 const r=d.result||{},m=r.merged||{},q=r.quality||{},f=m.flags||{};
 const isDirect=d.direct||r.mode==="direct";
 const score=q.score,risk=score==null?null:100-score;
 const fraud=m.fraud_score;
 const place=[m.country,m.city].filter(Boolean).join(" · ")||"未知地区";
 const flag=flagEmoji(m.country_code);
 const ms=r.target_ms??r.claude_ms;
 const tgt=r.target||{label:"Muse",host:"muse.ai"};
 const tgtDisp=tgt.label===tgt.host?tgt.host:`${tgt.label}（${tgt.host}）`;
 const scoreCol=score==null?"var(--muted)":score>=75?"var(--ok)":score>=55?"var(--warn)":"var(--danger)";
 const fraudCol=fraud==null?"var(--muted)":fraud<=25?"var(--ok)":fraud<60?"var(--warn)":"var(--danger)";
 const ringOff=score==null?226.2:226.2*(1-Math.max(0,Math.min(100,score))/100);
 const band=score==null?"评分未知":score>=90?"极纯净":score>=75?"纯净":score>=55?"一般":score>=35?"较脏":"高风险";
 const native=m.is_broadcast===false?["原生 IP","good"]:m.is_broadcast===true?["广播 IP","warn"]:["原生未知",""];
 const tags=[[band,"strong"],[ipTypeLabel(m),ipTypeLabel(m)==="住宅ISP"?"good":ipTypeLabel(m)==="机房"||ipTypeLabel(m)==="代理/VPN"?"bad":""],native];
 const flagTag=(v,good,bad,unk)=>v==null?[unk,""]:v?[bad,"bad"]:[good,"good"];
 tags.push(flagTag((f.proxy==null&&f.vpn==null)?null:!!(f.proxy||f.vpn),
  "✓ 代理/VPN 干净","✗ 已知代理/VPN","代理/VPN 未知"));
 tags.push(flagTag(f.tor,"✓ 非 Tor","✗ Tor 出口","Tor 未知"));
 tags.push(flagTag(f.hosting,"✓ 非机房托管","✗ 机房托管","机房未知"));
 if(risk!=null)tags.push([`风险评估 ${risk}/100`,risk<=25?"good":risk>=60?"bad":"warn"]);
 const claudeSub=ms==null?"未连通":`<span data-count="${Math.round(ms)}" data-suffix="ms">0ms</span>`;
 const status=ms==null?`<div class="ip-status bad">✗ 未连通 ${esc(tgtDisp)}（出口已测得，延迟超时/失败）</div>`
  :`<div class="ip-status">✓ 已${isDirect?"直连":"通过落地节点"}连通 ${esc(tgtDisp)} · 延迟 <span data-count="${Math.round(ms)}" data-suffix="ms">0ms</span></div>`;
 const ippure=fraud==null
  ?`<div class="ippure"><span class="lab">IPPure 系数</span><span class="ippure-na">暂不可用</span>
    <span class="hint">数据源未返回，不编造</span></div>`
  :`<div class="ippure" style="--fc:${fraudCol}"><span class="lab">IPPure 系数</span>
    <span class="ippure-num" data-count="${fraud}" data-dec="${Number.isInteger(fraud)?0:1}">0</span>
    <span class="hint">越低越纯净</span></div>
    <div class="bar-row"><span>系数</span><div class="meter fraud" style="--fc:${fraudCol};--w:${Math.max(2,Math.min(100,fraud))}%"><i></i></div><b>${fraud}</b></div>`;
 const bars=score==null
  ?`<div class="bar-row"><span>纯净度</span><div class="meter"><i style="--w:0%"></i></div><b>未知</b></div>
    <div class="small">数据源未返回代理/VPN/机房等标记，不编造分数</div>`
  :`<div class="bar-row"><span>纯净度</span><div class="meter" style="--w:${score}%"><i></i></div><b>${score}</b></div>
    <div class="bar-row"><span>风险</span><div class="meter risk" style="--w:${risk}%"><i></i></div><b>${risk}</b></div>`;
 return `<div class="ip-wrap"><div class="ipcard ip-result">
 <div class="ip-head"><span class="ip-badge${isDirect?" direct":""}">${isDirect?"直连（本机出口）":r.mode==="node"?"节点出口":"代理出口"}</span>
 <span class="ip-place"><span class="flag">${flag}</span>${esc(place)}</span>
 <span class="ip-addr">${esc(m.ip||"未知IP")}</span></div>
 ${chainHTML(isDirect?"直连出口":"落地节点",esc(place),flag,claudeSub,ms==null,isDirect,tgt.label)}
 ${status}
 <div class="ip-quality"><div class="ring-wrap">
 <svg class="ring-svg" viewBox="0 0 84 84"><circle class="track" cx="42" cy="42" r="36"/>
 <circle class="prog" cx="42" cy="42" r="36" style="--c:${scoreCol};--off:${ringOff.toFixed(1)}"/></svg>
 <div class="ring-center"><b>${score==null?"?":`<span data-count="${score}">0</span>`}</b><i>纯净度</i></div></div>
 <div class="ip-qmain">${bars}${ippure}</div></div>
 <div class="ip-tags">${tags.map((tg,i)=>`<span class="ip-tag ${tg[1]}" style="--i:${i}">${esc(tg[0])}</span>`).join("")}</div>
 <div class="ip-meta">${esc([m.isp,m.asn].filter(Boolean).join(" ")||"ISP 未知")}${m.timezone?" · "+esc(m.timezone):""}
 · 数据源 ${r.sources_ok}/${r.sources_total} 源交叉验证${r.source_errors?.length?"（失败: "+esc(r.source_errors.join("；"))+"）":""}
 ${m.ip_mismatch?"<br>⚠ 各数据源出口 IP 不一致（"+esc([...new Set(m.ips||[])].join(", "))+"），出口可能轮换/分流":""}
 ${r.system_proxy?"<br>注: 本机设有系统代理，直连请求经系统代理发出（与直连启动浏览器的实际出口一致）":""}</div>
 ${d.warning?`<span class="ip-warn">${esc(d.warning)}</span>`:""}
 ${ipSuggestedPreset?`<button class="btn primary ip-apply" style="flex:none" onclick="applyIpRegion()">一键套用「${esc(ipSuggestedPreset.label)}」预设</button>`:""}
 <details class="ip-details"><summary>详细报告（扣分依据 / 标记 / 数据源）</summary>
 <div class="ip-report">${esc(d.report||"")}</div></details>
 </div></div>`;}
function scrollIpIntoView(out,force){if(!out)return;
 requestAnimationFrame(()=>{const r=out.getBoundingClientRect();
  const box=out.closest(".sheet");const b=box?box.getBoundingClientRect():null;
  const top=b?Math.max(0,b.top):0,bottom=b?Math.min(innerHeight,b.bottom):innerHeight;
  const fully=r.top>=top&&r.bottom<=bottom;
  if(force||!fully)out.scrollIntoView({behavior:matchMedia("(prefers-reduced-motion: reduce)").matches?"auto":"smooth",block:r.height>bottom-top?"start":"end"});});}
function ipTargetLabel(choice,custom){return {Muse:"Muse",gemini:"Gemini",
 chatgpt:"ChatGPT",outlook:"Outlook"}[choice]||
 (choice==="custom"?(custom||"自定义域名"):null);}
async function ipCheck(inputId,outId,btn){const direct=!val(inputId).trim();
 const out=document.getElementById(outId);
 btn.disabled=true;btn.textContent=direct?"直连测速中…":"测速中…";
 const stop=startIpLoading(out,direct,
  ipTargetLabel(val("f-ip-target"),val("f-ip-target-custom"))||undefined);
 scrollIpIntoView(out,true);
 try{const d=await api("ip_check",{proxy:val(inputId),
 timezone:val("f-tz"),language:val("f-lang"),
 target_choice:val("f-ip-target"),target_custom:val("f-ip-target-custom"),
 platform:formPlat,home_url:val("f-home"),name:val("f-name")});
 ipSuggestedPreset=d.suggested_preset||null;
 out.innerHTML=ipResultHTML(d);animateIpCard(out);
 }catch(e){out.innerHTML=direct?
 `<div class="result err ip-error">直连测速失败：${esc(e.message)}</div>`
 :`<div class="result err ip-error">测速失败：${esc(e.message)}（未直连，不漏本机 IP）</div>`;}
 finally{stop();scrollIpIntoView(out,false);}
 btn.disabled=false;btn.textContent="⚡ 测速查 IP";}
function renderQuota(){const ps=S.profiles.filter(p=>p.show_quota).sort((a,b)=>(a.quota.pct??999)-(b.quota.pct??999));
 const low=ps.filter(p=>p.quota.low||(p.quota.pct!==null&&p.quota.pct<10)).length;
 document.getElementById("main").innerHTML=`
 <div class="rowcard" style="margin-bottom:16px;background:linear-gradient(120deg,var(--accent),var(--accent2));color:#fff">
 <div class="grow"><b style="font-size:17px">额度看板</b><div style="opacity:.9;font-size:13px">
 ${ps.length} 个 AI 平台账号 · ${low} 个将耗尽 · Muse 账号运行中自动刷新（白名单导航读使用情况）· 自定义账号不显示额度</div></div></div>
 <div class="grid">${ps.map(p=>`<div class="card"><div class="crow">
 <div class="avatar" style="background:${PCOLOR[p.platform]||"var(--accent)"}">${esc(p.name[0].toUpperCase())}</div>
 <div style="flex:1"><div class="cname">${esc(p.name)} ${p.platform?`<span class="tag">${esc(p.platform)}</span>`:""}</div>
 <div class="meta">${esc(p.quota.summary)}${p.quota.note?"<br>"+esc(p.quota.note):""}</div></div></div>
 ${quotaHTML(p)}
 <div class="cacts"><button class="btn primary" onclick="refreshQuota('${p.id}',this)">↻ 自动获取</button>
 <button class="btn" onclick="openQuota('${p.id}')">手动录入</button></div></div>`).join("")}</div>`;}
function openQuota(id){const p=S.profiles.find(x=>x.id===id),q=p.quota;
 sheet(`<h2>额度 · ${esc(p.name)}</h2><div class="sub">Muse 可自动获取；Gemini/ChatGPT 手动录入</div>
 <div class="frow"><div><label>剩余</label><input id="q-rem" type="number" step="any" value="${q.remaining??""}"></div>
 <div><label>已用</label><input id="q-used" type="number" step="any" value="${q.used??""}"></div></div>
 <div class="frow"><div><label>总额</label><input id="q-total" type="number" step="any" value="${q.total??""}"></div>
 <div><label>单位</label><input id="q-unit" value="${esc(q.unit)}"></div></div>
 <div class="frow"><div><label>重置时间</label><input id="q-reset" placeholder="2027-01-06 09:00"></div>
 <div><label>将耗尽阈值</label><input id="q-thr" type="number" step="any" value="${q.threshold>=0?q.threshold:""}"></div></div>
 <label>备注</label><input id="q-note" value="${esc(q.note)}">
 <div class="sacts"><button class="btn primary" onclick="saveQuota('${id}')">保存</button>
 <button class="btn" onclick="closeSheet()">取消</button></div>`);}
async function saveQuota(id){const num=x=>val(x)===""?-1:Number(val(x));
 const reset=val("q-reset");
 await act("quota_save",{id,quota_remaining:num("q-rem"),quota_used:num("q-used"),
 quota_total:num("q-total"),quota_unit:val("q-unit")||"%",quota_note:val("q-note"),
 quota_threshold:num("q-thr"),
 quota_reset_at:reset?new Date(reset.replace(" ","T")).getTime():undefined});
 closeSheet();}
function openCookie(id){const p=S.profiles.find(x=>x.id===id);
 sheet(`<h2>导入 Cookie · ${esc(p.name)}</h2>
 <div class="sub">粘贴 Cookie 头字符串或 Cookie-Editor 导出的 JSON，启动账号即写入登录态。
 Cookie 等于登录凭据，只保存在本机，别发给任何人。</div>
 <label>域名（可空，默认平台域名）</label><input id="c-domain" placeholder="muse.ai">
 <label>Cookie 内容</label><textarea id="c-text" rows="7"></textarea>
 <div class="sacts"><button class="btn primary" onclick="act('cookie_import',{id:'${id}',domain:val('c-domain'),text:val('c-text')}).then(closeSheet)">导入</button>
 <button class="btn" onclick="closeSheet()">取消</button></div>`);}
function openCustom(id){const p=S.profiles.find(x=>x.id===id),f=p.fingerprint;
 sheet(`<h2>环境信息 · ${esc(p.name)}</h2><div class="sub">${esc(p.summary)}</div>
 <div class="frow"><div><label>时区</label><input id="x-tz" value="${esc(p.timezone)}"></div>
 <div><label>语言</label><input id="x-lang" value="${esc(p.language)}"></div></div>
 <div class="frow"><div><label>品牌</label><input id="x-brand" value="${esc(f.brand||"")}"></div>
 <div><label>机型</label><input id="x-model" value="${esc(f.model||"")}"></div></div>
 <div class="frow"><div><label>安卓版本（建议与真机一致）</label><input id="x-av" value="${esc(f.android_version||"")}"></div>
 <div><label>Chrome 版本</label><input id="x-cv" value="${esc(f.chrome_version||"")}"></div></div>
 <div class="frow"><div><label>屏幕宽</label><input id="x-sw" type="number" value="${f.screen_width||""}"></div>
 <div><label>屏幕高</label><input id="x-sh" type="number" value="${f.screen_height||""}"></div></div>
 <div class="frow"><div><label>CPU 核数</label><input id="x-cores" type="number" value="${f.hardware_concurrency||""}"></div>
 <div><label>内存 GB</label><input id="x-mem" type="number" step="any" value="${f.device_memory||""}"></div></div>
 <label>WebGL 渲染器</label><input id="x-gl" value="${esc(f.webgl_renderer||"")}">
 <label>User-Agent（留空自动）</label><textarea id="x-ua" rows="2">${esc(f.user_agent||"")}</textarea>
 <div class="sacts"><button class="btn" onclick="act('align_chrome',{id:'${id}'}).then(closeSheet)">Chrome 对齐本机</button>
 <button class="btn primary" onclick="saveCustom('${id}')">保存</button>
 <button class="btn" onclick="closeSheet()">取消</button></div>`);}
async function saveCustom(id){await act("custom",{id,timezone:val("x-tz"),language:val("x-lang"),
 brand:val("x-brand"),model:val("x-model"),android_version:val("x-av"),
 chrome_version:val("x-cv"),screen_width:val("x-sw"),screen_height:val("x-sh"),
 hardware_concurrency:val("x-cores"),device_memory:val("x-mem"),
 webgl_renderer:val("x-gl"),user_agent:val("x-ua")});closeSheet();}
let poolQuery="";
function healthLabel(n){const h=(S.pool_health||{})[String(n.link||"").split("#")[0]];
 if(!h||!h.status)return '<span style="color:var(--muted)">未检测</span>';
 if(h.status===1)return '<span style="color:var(--muted)">检测中…</span>';
 if(h.status===2)return `<span style="color:#2e9e5b">● 连通${h.millis>=0?" · "+h.millis+"ms":""}</span>`;
 if(h.status===3)return '<span style="color:#e5484d">● 连不上</span>';
 return '<span style="color:var(--muted)">未检测</span>';}
async function togglePoolHealth(){await act("settings",
 {...S.settings,pool_health_enabled:!S.pool_health_enabled});}
function renderPool(){const nodes=S.pool.nodes.filter(n=>
 !poolQuery||(n.name+n.link+n.note).toLowerCase().includes(poolQuery.toLowerCase()));
 document.getElementById("main").innerHTML=`
 <div class="toolbar"><div class="search"><span>🔍</span>
 <input placeholder="搜索节点…" value="${esc(poolQuery)}" oninput="poolQuery=this.value;renderPool();const i=document.querySelector('.search input');i.focus();i.setSelectionRange(i.value.length,i.value.length)"></div>
 <button class="btn primary" style="flex:none" onclick="openPoolAdd()">＋ 添加节点</button>
 <button class="btn" onclick="openSubAdd()">订阅链接</button>
 <select id="pool-ip-target" style="flex:none" onchange="document.getElementById('pool-ip-target-custom').style.display=this.value==='custom'?'':'none'">
 <option value="auto">测速目标：自动（Muse）</option>
 <option value="Muse">Muse · muse.ai</option>
 <option value="gemini">Gemini · gemini.google.com</option>
 <option value="chatgpt">ChatGPT · chatgpt.com</option>
 <option value="outlook">Outlook · outlook.live.com</option>
 <option value="custom">自定义域名…</option></select>
 <input id="pool-ip-target-custom" placeholder="自定义测速域名" style="display:none;flex:none;width:170px"></div>
 <div class="toolbar" style="margin-bottom:8px"><span class="small" ${((S.pool_health_summary||[])[1]>0)?'style="color:#e5484d"':""}>
 连通性：${(S.pool_health_summary||[0,0,0,0])[0]} 通 · ${(S.pool_health_summary||[0,0,0,0])[1]} 连不上${(S.pool_health_summary||[])[2]?" · 检测中 "+S.pool_health_summary[2]:""}</span>
 <button class="btn" style="flex:none" onclick="act('pool_health_check',{force:true})">全部检测</button>
 <button class="btn" style="flex:none" onclick="togglePoolHealth()">自动检测：${S.pool_health_enabled?"开":"关"}</button></div>
 ${S.pool.subscriptions.map(s=>`<div class="rowcard" style="margin-bottom:10px">
 <div class="grow"><b>📡 ${esc(s.name||"订阅")}</b><div class="small">${esc(s.url)}</div></div>
 <button class="btn" onclick="act('pool_sub_refresh',{id:'${s.id}'})">刷新</button>
 <button class="btn danger" onclick="if(confirm('删除订阅及其节点？'))act('pool_delete',{kind:'sub',id:'${s.id}'})">删除</button></div>`).join("")}
 <div class="list">${nodes.length?nodes.map(n=>`<div class="rowcard">
 <div class="grow"><b>${esc(n.name||"未命名节点")}</b>
 <div class="small">${esc(n.link.slice(0,90))}${n.note?"<br>📝 "+esc(n.note):""}<br>${healthLabel(n)}</div>
 <div id="pool-ip-${n.id}"></div></div>
 <button class="btn" onclick="poolTest('${n.id}',this)">⚡ 测速</button>
 <button class="btn" onclick="poolRename('${n.id}')">改名</button>
 <button class="btn danger" onclick="if(confirm('删除该节点？'))act('pool_delete',{id:'${n.id}'})">删除</button>
 </div>`).join(""):`<div class="empty">代理池是空的<br>添加节点或订阅链接，新建账号时直接选</div>`}</div>`;}
async function poolTest(id,btn){const n=S.pool.nodes.find(x=>x.id===id);
 const out=document.getElementById("pool-ip-"+id);
 btn.disabled=true;btn.textContent="测速中…";
 const stop=startIpLoading(out,false,
  ipTargetLabel(val("pool-ip-target"),val("pool-ip-target-custom"))||undefined);
 scrollIpIntoView(out,true);
 try{const d=await api("ip_check",{proxy:n.link,
 target_choice:val("pool-ip-target"),
 target_custom:val("pool-ip-target-custom")});
 ipSuggestedPreset=null;
 out.innerHTML=ipResultHTML(d);animateIpCard(out);}
 catch(e){out.innerHTML=
 `<div class="result err ip-error">失败：${esc(e.message)}（未直连，不漏本机 IP）</div>`;}
 finally{stop();scrollIpIntoView(out,false);}
 btn.disabled=false;btn.textContent="⚡ 测速";}
function poolRename(id){const n=S.pool.nodes.find(x=>x.id===id);
 sheet(`<h2>节点改名</h2><label>名称</label><input id="pn-name" value="${esc(n.name||"")}">
 <label>备注</label><input id="pn-note" value="${esc(n.note||"")}">
 <div class="sacts"><button class="btn primary" onclick="act('pool_rename',{id:'${id}',name:val('pn-name'),note:val('pn-note')}).then(closeSheet)">保存</button>
 <button class="btn" onclick="closeSheet()">取消</button></div>`);}
function openPoolAdd(){sheet(`<h2>添加节点</h2><div class="sub">一行一个，可批量粘贴</div>
 <label>节点链接</label><textarea id="pa-text" rows="6" placeholder="vless://…&#10;hysteria2://…"></textarea>
 <div class="sacts"><button class="btn primary" onclick="act('pool_add',{text:val('pa-text')}).then(closeSheet)">添加</button>
 <button class="btn" onclick="closeSheet()">取消</button></div>`);}
function openSubAdd(){sheet(`<h2>添加订阅</h2><div class="sub">支持 base64 与明文订阅；订阅链接含凭据，只存本机与加密同步</div>
 <label>名称</label><input id="sa-name" placeholder="如 我的机场">
 <label>订阅链接</label><textarea id="sa-url" rows="3"></textarea>
 <div class="sacts"><button class="btn primary" onclick="act('pool_sub_add',{name:val('sa-name'),url:val('sa-url')}).then(closeSheet)">拉取并添加</button>
 <button class="btn" onclick="closeSheet()">取消</button></div>`);}
function renderGroups(){document.getElementById("main").innerHTML=`
 <div class="toolbar"><div style="flex:1;font-weight:800;font-size:17px">群组</div>
 <button class="btn primary" style="flex:none" onclick="openGroupCreate()">＋ 新建群组</button></div>
 <div class="list">${S.groups.length?S.groups.map(g=>{
 const members=S.profiles.filter(p=>g.member_uuids.includes(p.uuid));
 return `<div class="rowcard" style="align-items:flex-start"><div class="grow">
 <b style="font-size:16px">${esc(g.name)}</b>
 <div class="small">${members.map(m=>esc(m.name)+(m.running?" ●":"")).join("、")||"无成员"} · ${(g.messages||[]).length} 条记录</div>
 ${(g.messages||[]).slice(-3).map(m=>`<div class="msg">${esc(m.text)}<div class="small">${fmtMs(m.ts)}</div></div>`).join("")}
 <div style="display:flex;gap:8px;margin-top:10px"><input id="gb-${g.uuid}" placeholder="广播内容（填入各账号输入框，不自动发送）" style="flex:1">
 <button class="btn primary" style="flex:none" onclick="broadcast('${g.uuid}')">广播填充</button></div></div>
 <button class="btn danger" onclick="if(confirm('删除群组「${esc(g.name)}」？'))act('group_delete',{id:'${g.uuid}'})">删除</button></div>`;}).join("")
 :`<div class="empty">还没有群组<br>建群后可把一句话广播填充到多个账号窗口，你逐个确认发送</div>`}</div>`;}
async function broadcast(uuid){const text=val("gb-"+uuid);
 const d=await act("group_broadcast",{id:uuid,text});
 if(d.results)toast(d.msg);}
function openGroupCreate(){sheet(`<h2>新建群组</h2><label>群名</label><input id="gc-name">
 <label>成员（可跨平台）</label>
 ${S.profiles.map(p=>`<label class="check"><input type="checkbox" class="gc-m" value="${p.uuid}"> ${esc(p.name)} ${p.platform?"["+esc(p.platform)+"]":""}</label>`).join("")}
 <div class="sacts"><button class="btn primary" onclick="groupCreate()">创建</button>
 <button class="btn" onclick="closeSheet()">取消</button></div>`);}
async function groupCreate(){const members=[...document.querySelectorAll(".gc-m:checked")].map(x=>x.value);
 await act("group_create",{name:val("gc-name"),members});closeSheet();}
function openSync(){const c=S.cloud;
 sheet(`<h2>同步</h2><div class="sub">与手机版共用格式；云同步为自建 Cloudflare Worker，端到端加密</div>
 <label>导出（加密文件）</label>
 <div style="display:flex;gap:8px"><input id="sy-pass" type="password" placeholder="导出密码（推荐设置）" style="flex:1">
 <button class="btn primary" style="flex:none" onclick="doExport()">导出文件</button></div>
 <label>导入</label>
 <div style="display:flex;gap:8px"><input type="file" id="sy-file" style="flex:1">
 <input id="sy-ipass" type="password" placeholder="导入密码" style="flex:1"></div>
 <div class="sacts" style="margin-top:10px"><button class="btn" onclick="doImport('keep')">导入（冲突保留本机）</button>
 <button class="btn" onclick="doImport('overwrite')">导入（冲突覆盖）</button></div>
 <hr style="border:0;border-top:1.5px solid var(--border);margin:22px 0 4px">
 <label>Cloudflare Worker 地址</label><input id="cl-url" value="${esc(c.worker_url)}" placeholder="https://persona-sync.你的子域.workers.dev">
 <label>同步 ID（各端相同）</label>
 <div style="display:flex;gap:8px"><input id="cl-id" value="${esc(c.sync_id)}" style="flex:1">
 <button class="btn" style="flex:none" onclick="genSyncId()">生成</button></div>
 <label>同步密码（各端相同，加密保存本机）</label><input id="cl-pass" type="password" placeholder="${c.ready?"已保存，留空不改":"设置同步密码"}">
 <label class="check"><input type="checkbox" id="cl-auto" ${c.auto?"checked":""}> 自动同步（启动拉取、变更推送）</label>
 <div class="small">${c.last_status?"上次："+esc(c.last_status)+" "+fmtMs(c.last_at):""}</div>
 <div class="sacts"><button class="btn" onclick="cloudAct('cloud_test')">测试连接</button>
 <button class="btn primary" onclick="cloudAct('cloud_push')">⬆ 上传</button>
 <button class="btn primary" onclick="cloudAct('cloud_pull')">⬇ 下载合并</button></div>
 <div class="sacts"><button class="btn danger" onclick="if(confirm('清除云端全部同步数据？'))cloudAct('cloud_clear')">清除云端</button>
 <button class="btn" onclick="closeSheet()">关闭</button></div>`);}
async function genSyncId(){const d=await api("cloud_gen_id");
 document.getElementById("cl-id").value=d.sync_id;}
function cloudBody(){return{worker_url:val("cl-url"),sync_id:val("cl-id"),
 password:val("cl-pass"),auto:document.getElementById("cl-auto").checked};}
async function cloudAct(a){await act(a,cloudBody());}
async function doExport(){const d=await act("export",{password:val("sy-pass")},false);
 const a=document.createElement("a");
 a.href=URL.createObjectURL(new Blob([d.text],{type:"text/plain"}));
 a.download=d.filename;a.click();}
async function doImport(policy){const f=document.getElementById("sy-file").files[0];
 if(!f){toast("先选同步文件",true);return;}
 const text=await f.text();const password=val("sy-ipass");
 const pv=await act("import_preview",{text,password},false);
 if(pv.need_password){toast("文件已加密，填导入密码",true);return;}
 if(!confirm(`文件含 ${pv.preview.total} 个账号：新增 ${pv.preview.new}，冲突 ${pv.preview.conflict}。继续导入？`))return;
 await act("import_apply",{text,password,policy});closeSheet();}
function openSettings(){const st=S.settings,ap=S.approval||{};
 sheet(`<h2>设置</h2>
 <label>深浅模式</label><div class="plats">${[["system","跟随系统"],["light","浅色"],["dark","深色"]]
 .map(([v,l])=>`<button class="plat ${st.mode===v?"on":""}" style="${st.mode===v?"background:var(--accent)":""}"
 onclick="saveSettings({mode:'${v}'})">${l}</button>`).join("")}</div>
 <label>主题</label><div class="swatches">${Object.entries(S.themes).map(([k,th])=>
 `<div class="sw ${st.theme===k?"on":""}" title="${esc(th.label_zh)}" style="background:${th.accent}"
 onclick="saveSettings({theme:'${k}'})"></div>`).join("")}</div>
 <label>语言 Language</label><div class="plats">${[["zh","中文"],["en","English"]]
 .map(([v,l])=>`<button class="plat ${st.language===v?"on":""}" style="${st.language===v?"background:var(--accent)":""}"
 onclick="saveSettings({language:'${v}'})">${l}</button>`).join("")}</div>
 <label>浏览器路径（留空自动找 Chrome/Edge）</label>
 <div style="display:flex;gap:8px"><input id="st-browser" value="${esc(S.browser_path)}" style="flex:1">
 <button class="btn" style="flex:none" onclick="saveSettings({browser_path:val('st-browser')})">保存</button></div>
 <div class="small" style="margin-top:8px">浏览器：${S.browser_found?"已找到":"未找到，请安装 Chrome 或填路径"} ·
 sing-box 核心：${S.core_found?"已就绪":"未下载（节点转发需要）"}<br>数据目录：${esc(S.data_dir)}</div>
 <label>Muse 自动审批与检测</label>
 <div class="switch-row"><div><b>${ap.auto_enabled?"⚡ Muse 全自动审批已开启":"🛡 当前为仅提醒模式"}</b>
 <div class="small">全局开关 · 可按账号覆盖 · 最近已自动允许 ${ap.total_auto_approved||0} 次</div></div>
 <button class="btn" style="flex:none" onclick="openApprovalSettings()">设置与日志</button></div>
 <label>代理池连通性检测</label>
 <label class="check"><input type="checkbox" ${S.pool_health_enabled?"checked":""}
 onchange="act('settings',{...S.settings,pool_health_enabled:this.checked}).then(()=>{closeSheet();openSettings();})">
 打开程序自动检测代理池节点，连不上小字提醒</label>
 <label>关于与更新</label>
 <div class="small">千面 Persona v${S.version} · github.com/HuaienYao/Persona</div>
 <div class="sacts" style="justify-content:flex-start">
 <button class="btn" onclick="checkUpdate()">${updateKnown?"🔴 ":""}检查更新</button>
 <button class="btn" onclick="window.open('https://github.com/HuaienYao/Persona','_blank')">GitHub 项目</button></div>
 <div class="sacts"><button class="btn" onclick="act('download_core',{},false).then(()=>load())">下载 sing-box 核心</button>
 <button class="btn" onclick="act('open_data',{},false)">打开数据目录</button>
 <button class="btn primary" onclick="closeSheet()">关闭</button></div>`);}
function openApprovalSettings(){const ap=S.approval||{detect_enabled:true,auto_enabled:false,keywords:"允许,批准,Allow,Approve",history:[]};
 const hist=ap.history||[];
 sheet(`<h2>Muse 自动审批与检测</h2>
 <div class="sub">开启后，Muse 页面（muse.ai）出现审批卡时自动通过真实鼠标事件点击允许，无需人工逐个确认；关闭时仅标红提醒。</div>
 <div class="switch-row"><div><b>⚡ Muse 全自动审批（自动点允许）</b>
 <div class="small">仅在 muse.ai 域名且匹配审批卡片上下文（含拒绝/取消配对或审批语义）时点击；排除通知/定位/麦克风等浏览器权限。</div></div>
 <input type="checkbox" id="ap-auto" ${ap.auto_enabled?"checked":""}></div>
 <div class="switch-row"><div><b>🔴 未开启自动审批时检测并标红提醒</b>
 <div class="small">后台每 4 秒扫描运行中的账号标签页，发现疑似审批按钮时卡片标红。</div></div>
 <input type="checkbox" id="ap-detect" ${ap.detect_enabled!==false?"checked":""}></div>
 <label>匹配按钮关键词（逗号分隔）</label>
 <div style="display:flex;gap:8px"><input id="ap-kw" value="${esc(ap.keywords||"允许,批准,Allow,Approve")}" style="flex:1">
 <button class="btn" style="flex:none" onclick="document.getElementById('ap-kw').value='允许,批准,Allow,Approve'">恢复默认</button></div>
 <div class="fsec">最近自动审批记录（${hist.length}）</div>
 ${hist.length?`<div class="hist-list">${hist.map(h=>`<div class="hist-item">
 <div><b>⚡ ${esc(h.name||h.id)}</b> · <span class="tag auto" style="padding:1px 7px">${esc(h.label)}</span>
 <div class="small">${esc(h.host||"muse.ai")}</div></div>
 <span class="small">${fmtMs(h.ts)}</span></div>`).join("")}</div>`
 :`<div class="small" style="margin-top:6px">暂无自动审批记录（启动 Muse 账号并开启开关后出现审批卡会自动记录在这里）</div>`}
 <div class="sacts">
 ${hist.length?`<button class="btn danger" onclick="act('approval_settings',{clear_history:true}).then(()=>openApprovalSettings())">清空记录</button>`:""}
 <button class="btn primary" onclick="saveApprovalSettings()">保存设置</button>
 <button class="btn" onclick="closeSheet()">关闭</button></div>`);}
async function saveApprovalSettings(){
 await act("approval_settings",{
  auto_enabled:document.getElementById("ap-auto").checked,
  detect_enabled:document.getElementById("ap-detect").checked,
  keywords:val("ap-kw")});
 closeSheet();}
let updateKnown=null;
async function checkUpdate(){toast("正在检查 GitHub…");
 try{const d=await act("update_check",{},false);showUpdate(d.update);}
 catch(e){toast("检查更新失败（直连）："+e.message,true);}}
function fmtPub(iso){if(!iso||iso.length<16)return "";
 const d=new Date(iso);return isNaN(d)?iso.slice(0,10):
 d.getFullYear()+"-"+String(d.getMonth()+1).padStart(2,"0")+"-"+
 String(d.getDate()).padStart(2,"0")+" "+String(d.getHours()).padStart(2,"0")+
 ":"+String(d.getMinutes()).padStart(2,"0");}
function showUpdate(u){updateKnown=u.newer?u.version:null;markUpdateDot();
 const asset=u.assets[u.asset_names[u.platform]]||u.assets[u.asset_names.macos]||u.assets[u.asset_names.lightweight];
 const dl=asset?asset.url:u.html_url;
 sheet(`<h2>检查更新</h2><div class="sub">github.com/HuaienYao/Persona</div>
 <div style="font-size:17px;font-weight:700;margin-top:10px">${u.newer?`发现新版 v${esc(u.version)}`:"已是最新版"}</div>
 <div class="small" style="margin-top:6px">当前 v${esc(u.current)}<br>最新 v${esc(u.version)}${u.published_at?" · 发布于 "+esc(fmtPub(u.published_at)):""}</div>
 <label>更新说明</label>
 <div style="max-height:42vh;overflow:auto;white-space:pre-wrap;font-size:13px;line-height:1.6;background:var(--soft);border-radius:14px;padding:12px 14px">${esc(u.notes||"（无更新说明）")}</div>
 <div class="sacts">
 ${u.newer?`<button class="btn primary" onclick="window.open('${dl}','_blank')">下载更新</button>
 <button class="btn" onclick="window.open('${u.html_url}','_blank')">去项目页面</button>`:
 `<button class="btn primary" onclick="window.open('${u.html_url}','_blank')">去项目页面</button>`}
 <button class="btn" onclick="closeSheet()">稍后</button></div>`);}
function markUpdateDot(){const b=document.getElementById("b-set");
 if(b)b.textContent=(updateKnown?"🔴 ":"")+"⚙ 设置";}
async function silentUpdateCheck(){try{const d=await act("update_check",{},false);
 updateKnown=d.update.newer?d.update.version:null;markUpdateDot();}catch(e){}}
async function saveSettings(patch){const d=await act("settings",
 {...S.settings,...patch},false);S.settings=d.settings;await load();openSettings();}
addEventListener("keydown",e=>{if(e.key==="Escape"&&document.getElementById("mask").classList.contains("show"))closeSheet();});

/* launch splash (v0.5.4): ~1.6s, click/key to skip, reduced-motion skips */
(function(){const sp=document.getElementById("splash");if(!sp)return;
 if(matchMedia("(prefers-reduced-motion: reduce)").matches){sp.remove();return;}
 const box=document.getElementById("splash-stars");
 for(let i=0;i<110;i++){const d=document.createElement("i");d.className="star";
  const a=Math.random()*6.283,r=150+Math.random()*46;
  d.style.left=`calc(50% + ${Math.cos(a)*r}px)`;d.style.top=`calc(42% + ${Math.sin(a)*r}px)`;
  d.style.setProperty("--dx",(Math.random()*110-55)+"vw");
  d.style.setProperty("--dy",(Math.random()*110-55)+"vh");
  d.style.animationDelay=(Math.random()*.25)+"s,"+(.9+Math.random()*.5)+"s";
  const sz=2+Math.random()*2.6;d.style.width=d.style.height=sz+"px";box.appendChild(d);}
 let done=false;
 const finish=()=>{if(done)return;done=true;
  document.body.classList.add("just-launched");
  sp.classList.add("bye");setTimeout(()=>sp.remove(),420);
  setTimeout(()=>document.body.classList.remove("just-launched"),1400);};
 sp.addEventListener("click",finish);
 addEventListener("keydown",finish,{once:true});
 setTimeout(finish,1600);})();
setInterval(()=>api("heartbeat").catch(()=>{}),3000);api("heartbeat").catch(()=>{});
setInterval(()=>{if(!document.getElementById("mask").classList.contains("show")
 &&!document.querySelector(".menu"))load().catch(()=>{});},3500);
load().then(()=>{setTimeout(silentUpdateCheck,2500);const h=location.hash.slice(1);
 if(["quota","pool","groups"].includes(h)){view=h;render();}
 if(h==="new")openAccount();}).catch(e=>toast(e.message,true));
</script>
</body></html>'''

