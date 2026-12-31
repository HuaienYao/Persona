"""
外观设置（v0.5.1）：深浅模式 × 主题 × 界面语言，三者正交、持久化。

- 深浅模式：system（跟随系统）/ light（浅色）/ dark（深色）。
  Tkinter 本身读不到系统深浅，这里用标准库尽量探测：
  macOS `defaults read -g AppleInterfaceStyle`、
  Windows 注册表 AppsUseLightTheme、
  Linux `gsettings get org.gnome.desktop.interface color-scheme`。
  都探测不到时默认浅色（界面会注明）。
- 主题 4 套：deep-purple 深空紫（默认）/ ink-gold 墨黑金 /
  ocean-blue 海洋蓝 / sakura-pink 樱花粉。只换强调色系，
  与深浅模式任意组合。
- 语言：zh 中文 / en English，覆盖主要界面文案（主窗口、菜单、
  账号同步对话框）；环境详情、额度/群组等深层文案暂仍中文。

设置存数据目录 config.json 的 "appearance" 键（与 browser_path 同文件，
互不覆盖）。
"""
import json
import subprocess
import sys
from pathlib import Path

MODES = ("system", "light", "dark")
LANGUAGES = ("zh", "en")
DEFAULTS = {"mode": "system", "theme": "deep-purple", "language": "zh"}

# 每套主题：强调色 / 强调色按下态 / 强调色浅底（按钮 hover、选中底）/
# 强调色上的文字色。浅底分深浅两版。
THEMES = {
    "deep-purple": {
        "label_zh": "深空紫", "label_en": "Deep Purple",
        "accent": "#6C5CE7", "accent_active": "#5A4BD1",
        "accent_soft_light": "#ECE9FF", "accent_soft_dark": "#2E2A4A",
        "on_accent": "#FFFFFF",
    },
    "ink-gold": {
        "label_zh": "墨黑金", "label_en": "Ink Gold",
        "accent": "#C9A227", "accent_active": "#A9871F",
        "accent_soft_light": "#F5ECD2", "accent_soft_dark": "#3A3220",
        "on_accent": "#1A1A1A",
    },
    "ocean-blue": {
        "label_zh": "海洋蓝", "label_en": "Ocean Blue",
        "accent": "#1B7FC1", "accent_active": "#14679E",
        "accent_soft_light": "#E1F0FA", "accent_soft_dark": "#1E3444",
        "on_accent": "#FFFFFF",
    },
    "sakura-pink": {
        "label_zh": "樱花粉", "label_en": "Sakura Pink",
        "accent": "#E5639A", "accent_active": "#CF4C85",
        "accent_soft_light": "#FCE7F0", "accent_soft_dark": "#422631",
        "on_accent": "#FFFFFF",
    },
}

# 深浅两套中性色（与主题正交组合）
NEUTRALS = {
    "light": {"bg": "#F6F7F9", "surface": "#FFFFFF", "text": "#17191C",
              "muted": "#666666", "border": "#E5E7EB"},
    "dark": {"bg": "#16181D", "surface": "#22252C", "text": "#F2F3F5",
             "muted": "#9AA0AA", "border": "#33373F"},
}


def palette(mode, theme, system_dark=None):
    """解析出实际配色 dict：mode/theme 非法值回退默认；
    mode=system 时按 system_dark（None=探测不到→浅色）决定。"""
    resolved = resolve_mode(mode, system_dark)
    theme_def = THEMES.get(theme, THEMES[DEFAULTS["theme"]])
    colors = dict(NEUTRALS[resolved])
    colors.update({
        "mode": resolved,
        "accent": theme_def["accent"],
        "accent_active": theme_def["accent_active"],
        "accent_soft": theme_def[f"accent_soft_{resolved}"],
        "on_accent": theme_def["on_accent"],
    })
    return colors


def resolve_mode(mode, system_dark=None):
    """mode -> 实际 'light'/'dark'。system 且探测不到（None）→ 浅色。"""
    if mode == "dark":
        return "dark"
    if mode == "light":
        return "light"
    return "dark" if system_dark else "light"


def detect_system_dark():
    """探测系统深色模式：True/False，探测不到返回 None。"""
    try:
        if sys.platform == "darwin":
            out = subprocess.run(
                ["defaults", "read", "-g", "AppleInterfaceStyle"],
                capture_output=True, text=True, timeout=3)
            if out.returncode == 0:
                return out.stdout.strip().lower() == "dark"
            return False  # 读不到该键 = 浅色（macOS 默认）
        if sys.platform.startswith("win"):
            import winreg
            key = winreg.OpenKey(
                winreg.HKEY_CURRENT_USER,
                r"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize")
            value, _ = winreg.QueryValueEx(key, "AppsUseLightTheme")
            return int(value) == 0
        out = subprocess.run(
            ["gsettings", "get", "org.gnome.desktop.interface",
             "color-scheme"],
            capture_output=True, text=True, timeout=3)
        if out.returncode == 0 and "dark" in out.stdout.lower():
            return True
        if out.returncode == 0 and out.stdout.strip():
            return False
    except Exception:
        pass
    return None


# ------------------------------------------------------------------ 设置存取
def normalize_settings(raw):
    """把任意来源的设置 dict 规范化：非法值回退默认，缺失补默认。"""
    raw = raw if isinstance(raw, dict) else {}
    return {
        "mode": raw.get("mode") if raw.get("mode") in MODES
                else DEFAULTS["mode"],
        "theme": raw.get("theme") if raw.get("theme") in THEMES
                 else DEFAULTS["theme"],
        "language": raw.get("language") if raw.get("language") in LANGUAGES
                    else DEFAULTS["language"],
    }


def load_settings(config_file):
    """从 config.json 读 appearance 设置（文件不存在/损坏→默认）。"""
    try:
        data = json.loads(Path(config_file).read_text(encoding="utf-8"))
    except (ValueError, OSError):
        data = {}
    return normalize_settings(data.get("appearance") if isinstance(data, dict)
                              else None)


def save_settings(config_file, settings, config=None):
    """把 appearance 设置写回 config.json，保留其它键（如 browser_path）。
    config 为调用方已持有的完整配置 dict 时直接在其上更新并落盘。"""
    path = Path(config_file)
    if config is None:
        try:
            config = json.loads(path.read_text(encoding="utf-8"))
            if not isinstance(config, dict):
                config = {}
        except (ValueError, OSError):
            config = {}
    config["appearance"] = normalize_settings(settings)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(config, ensure_ascii=False, indent=2),
                    encoding="utf-8")
    return config


# ------------------------------------------------------------------ 界面文案
# 主要界面文案中英对照。两表键必须一一对齐（测试覆盖）。
STRINGS = {
    "zh": {
        "app_title": "千面 Persona",
        "menu_settings": "设置",
        "menu_mode": "深浅模式",
        "mode_system": "跟随系统",
        "mode_light": "浅色",
        "mode_dark": "深色",
        "menu_theme": "主题",
        "menu_language": "语言",
        "lang_zh": "中文",
        "lang_en": "English",
        "browser_path": "浏览器路径:",
        "browse": "浏览…",
        "account_envs": "账号环境（置顶在前）",
        "env_name": "环境名称",
        "platform": "平台标签",
        "home_url": "主页 URL",
        "pinned": "置顶",
        "quota_display": "显示额度",
        "pinned_account": "置顶该账号",
        "group": "分组（可选）",
        "note": "备注（可选）",
        "region": "地区（跟代理 IP 一致）",
        "timezone": "时区（创建时定型）",
        "language": "语言（创建时定型）",
        "os": "操作系统",
        "proxy_optional": "代理（可空）",
        "pool_select": "从代理池选",
        "btn_ip_speed": "测速查 IP",
        "btn_apply_region": "一键套用地区预设",
        "btn_proxy_pool": "代理池",
        "start_url_optional": "起始网址（可空）",
        "platform_hint": "平台可选 Muse / Gemini / ChatGPT 或手输自定义；选预设自动填主页（手改过的主页不覆盖）",
        "proxy_hint": "代理: http://user:pass@host:port / socks5://host:port / vless:// vmess:// 等节点链接",
        "status_default": "新建环境 → 填代理 → 启动。地区要和代理 IP 所在地一致。",
        "btn_create": "仅创建",
        "btn_create_open": "创建并打开",
        "btn_save": "保存修改",
        "btn_custom": "自定义环境信息",
        "btn_launch": "启动环境",
        "btn_ip_check": "打开 IP 检测",
        "btn_copy": "复制",
        "btn_regen": "换指纹",
        "btn_delete": "删除",
        "btn_cookie": "导入 Cookie",
        "btn_quota": "额度看板",
        "btn_groups": "群组",
        "btn_export": "导出同步",
        "btn_import": "导入同步",
        "btn_account_sync": "账号同步",
        "btn_download_core": "下载 sing-box 核心",
        "btn_data_folder": "数据文件夹",
        "sync_title": "账号同步（自建 Cloudflare）",
        "sync_worker_url": "Worker 地址",
        "sync_id": "同步 ID",
        "sync_generate": "生成",
        "sync_password": "同步密码",
        "sync_auto": "自动同步（启动拉取、变更后推送）",
        "sync_save_config": "保存配置",
        "sync_upload": "上传（推送）",
        "sync_download": "下载（拉取合并）",
        "sync_check": "检查状态",
        "sync_close": "关闭",
        "sync_hint": "先部署配套 Cloudflare Worker 拿到地址（见 Worker 包 README）；各端填同一同步 ID + 密码。服务端只存密文，密码丢失不可恢复。",
        "sync_last": "上次同步：{status}",
        "sync_never": "从未同步",
        "sync_saved": "账号同步配置已保存。",
        "sync_uploading": "正在上传…",
        "sync_downloading": "正在下载…",
        "sync_checking": "正在检查远端状态…",
        "sync_uploaded": "已上传 {envs} 个环境、{groups} 个群组（{time}）。",
        "sync_no_remote": "远端暂无数据，先在一端点「上传」。",
        "sync_downloaded": "下载合并完成：新增 {added}，覆盖 {overwritten}，保留本机 {kept}；群组新增 {g_added}，更新 {g_updated}，新消息 {g_msgs}。",
        "sync_remote_exists": "远端有数据：{time} 由 {device} 上传，约 {size} 字节。",
        "sync_remote_empty": "远端暂无数据（还没上传过）。",
        "sync_auto_pull_done": "自动同步：已拉取合并远端数据。",
        "sync_auto_failed": "自动同步失败：{error}",
        "sync_exit_push_failed": "退出前自动推送失败：{error}\n仍要退出吗？（未推送的变更下次启动/手动上传再同步）",
        "appearance_saved": "外观设置已保存。",
        "mode_system_note": "跟随系统：探测不到系统深浅时默认浅色。",
    },
    "en": {
        "app_title": "Qianmian Persona",
        "menu_settings": "Settings",
        "menu_mode": "Appearance",
        "mode_system": "Follow System",
        "mode_light": "Light",
        "mode_dark": "Dark",
        "menu_theme": "Theme",
        "menu_language": "Language",
        "lang_zh": "中文",
        "lang_en": "English",
        "browser_path": "Browser path:",
        "browse": "Browse…",
        "account_envs": "Accounts (pinned first)",
        "env_name": "Environment name",
        "platform": "Platform tag",
        "home_url": "Home URL",
        "pinned": "Pinned",
        "quota_display": "Show quota",
        "pinned_account": "Pin this account",
        "group": "Group (optional)",
        "note": "Note (optional)",
        "region": "Region (match proxy IP)",
        "timezone": "Timezone (fixed at creation)",
        "language": "Language (fixed at creation)",
        "os": "Operating system",
        "proxy_optional": "Proxy (optional)",
        "pool_select": "Pick from Pool",
        "btn_ip_speed": "Test IP",
        "btn_apply_region": "Apply Region Preset",
        "btn_proxy_pool": "Proxy Pool",
        "start_url_optional": "Start URL (optional)",
        "platform_hint": "Platform: Muse / Gemini / ChatGPT or custom; presets fill the home URL (manual edits are kept)",
        "proxy_hint": "Proxy: http://user:pass@host:port / socks5://host:port / vless:// vmess:// node links",
        "status_default": "Create environment → set proxy → launch. Region must match the proxy IP location.",
        "btn_create": "Create only",
        "btn_create_open": "Create & open",
        "btn_save": "Save Changes",
        "btn_custom": "Customize Identity",
        "btn_launch": "Launch",
        "btn_ip_check": "Open IP Check",
        "btn_copy": "Copy",
        "btn_regen": "New Fingerprint",
        "btn_delete": "Delete",
        "btn_cookie": "Import Cookies",
        "btn_quota": "Quota Board",
        "btn_groups": "Groups",
        "btn_export": "Export Sync",
        "btn_import": "Import Sync",
        "btn_account_sync": "Account Sync",
        "btn_download_core": "Download sing-box Core",
        "btn_data_folder": "Data Folder",
        "sync_title": "Account Sync (self-hosted Cloudflare)",
        "sync_worker_url": "Worker URL",
        "sync_id": "Sync ID",
        "sync_generate": "Generate",
        "sync_password": "Sync password",
        "sync_auto": "Auto sync (pull on start, push on change)",
        "sync_save_config": "Save Config",
        "sync_upload": "Upload (Push)",
        "sync_download": "Download (Pull & Merge)",
        "sync_check": "Check Status",
        "sync_close": "Close",
        "sync_hint": "Deploy the companion Cloudflare Worker first to get its URL (see the Worker package README); use the same Sync ID + password on every device. The server only stores ciphertext; a lost password cannot be recovered.",
        "sync_last": "Last sync: {status}",
        "sync_never": "never synced",
        "sync_saved": "Account sync config saved.",
        "sync_uploading": "Uploading…",
        "sync_downloading": "Downloading…",
        "sync_checking": "Checking remote status…",
        "sync_uploaded": "Uploaded {envs} environments and {groups} groups ({time}).",
        "sync_no_remote": "No remote data yet; upload from one device first.",
        "sync_downloaded": "Pull & merge done: {added} added, {overwritten} overwritten, {kept} kept local; groups +{g_added}/updated {g_updated}, {g_msgs} new messages.",
        "sync_remote_exists": "Remote data exists: uploaded {time} by {device}, ~{size} bytes.",
        "sync_remote_empty": "No remote data yet (nothing uploaded).",
        "sync_auto_pull_done": "Auto sync: remote data pulled and merged.",
        "sync_auto_failed": "Auto sync failed: {error}",
        "sync_exit_push_failed": "Auto push before exit failed: {error}\nExit anyway? (Unpushed changes will sync on next start or manual upload.)",
        "appearance_saved": "Appearance settings saved.",
        "mode_system_note": "Follow System: falls back to light when the system mode cannot be detected.",
    },
}


def t(language, key, **fmt):
    """取文案；语言/键缺失时回退中文，再缺失返回键名本身。"""
    table = STRINGS.get(language, STRINGS["zh"])
    text = table.get(key, STRINGS["zh"].get(key, key))
    return text.format(**fmt) if fmt else text
