#!/usr/bin/env python3
"""
千面 Persona（电脑版 v0.5.5.1，Qianmian）

用你电脑上已安装的 Chrome / Edge / Brave / Chromium，
为每个账号创建一个相互隔离的浏览器环境：
  - 独立的 user-data-dir（Cookie、缓存、本地存储、登录状态互不干扰）
  - 独立代理 IP（每个环境可绑一个 HTTP / SOCKS5 代理）
  - 一致的指纹参数（UA、语言、时区、屏幕、CPU、内存、WebGL 显卡、
    Canvas / Audio 噪声种子等，同一环境每次启动保持不变）

只依赖 Python 标准库，不需要 pip install 任何东西。
适用于管理你自己的账号、隐私测试。注册请手动完成，
本工具不做验证码 / 手机验证绕过，也不做批量自动注册。
"""

import argparse
import copy
import json
import os
import random
import re
import shutil
import string
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path
from urllib.parse import unquote, urlparse

APP_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(APP_DIR))
import appearance  # noqa: E402
import cloudsync  # noqa: E402
import ipquality  # noqa: E402
import nodeparse  # noqa: E402
import proxypool  # noqa: E402
import singboxcore  # noqa: E402
import syncformat  # noqa: E402
APP_VERSION = "0.5.5.1"
DEFAULT_CHROME_MAJOR = 156


def chrome_major_of(version):
    """'130.0.6723.103' -> 130；解析不了 -> None。"""
    try:
        return int(str(version).strip().split(".")[0])
    except (ValueError, AttributeError):
        return None


def is_valid_chrome_version(version):
    return bool(version) and bool(
        re.fullmatch(r"\d{2,3}(\.\d+){1,3}", str(version).strip()))

# ---------------------------------------------------------------------------
# 地区预设：语言、时区必须和代理 IP 所在地一致，否则一眼假
# ---------------------------------------------------------------------------
REGIONS = [
    {"id": "us-east", "label": "美国东部 (纽约)", "language": "en-US",
     "languages": ["en-US", "en"], "timezone": "America/New_York"},
    {"id": "us-central", "label": "美国中部 (芝加哥)", "language": "en-US",
     "languages": ["en-US", "en"], "timezone": "America/Chicago"},
    {"id": "us-west", "label": "美国西部 (洛杉矶)", "language": "en-US",
     "languages": ["en-US", "en"], "timezone": "America/Los_Angeles"},
    {"id": "uk", "label": "英国 (伦敦)", "language": "en-GB",
     "languages": ["en-GB", "en"], "timezone": "Europe/London"},
    {"id": "de", "label": "德国 (柏林)", "language": "de-DE",
     "languages": ["de-DE", "de", "en-US", "en"], "timezone": "Europe/Berlin"},
    {"id": "jp", "label": "日本 (东京)", "language": "ja-JP",
     "languages": ["ja-JP", "ja", "en-US", "en"], "timezone": "Asia/Tokyo"},
    {"id": "hk", "label": "中国香港", "language": "zh-HK",
     "languages": ["zh-HK", "zh", "en-US", "en"], "timezone": "Asia/Hong_Kong"},
    {"id": "tw", "label": "中国台湾 (台北)", "language": "zh-TW",
     "languages": ["zh-TW", "zh", "en-US", "en"], "timezone": "Asia/Taipei"},
    {"id": "sg", "label": "新加坡", "language": "en-SG",
     "languages": ["en-SG", "en", "zh-CN", "zh"], "timezone": "Asia/Singapore"},
    {"id": "cn", "label": "中国大陆 (上海)", "language": "zh-CN",
     "languages": ["zh-CN", "zh"], "timezone": "Asia/Shanghai"},
    {"id": "au", "label": "澳大利亚 (悉尼)", "language": "en-AU",
     "languages": ["en-AU", "en"], "timezone": "Australia/Sydney"},
    {"id": "ca", "label": "加拿大 (多伦多)", "language": "en-CA",
     "languages": ["en-CA", "en", "fr-CA"], "timezone": "America/Toronto"},
    {"id": "kr", "label": "韩国 (首尔)", "language": "ko-KR",
     "languages": ["ko-KR", "ko", "en-US", "en"], "timezone": "Asia/Seoul"},
]
REGION_BY_ID = {r["id"]: r for r in REGIONS}

# ---------------------------------------------------------------------------
# 自定义环境信息：与安卓端共用同一批模板口径（地区预设 / 机型模板 /
# 常用时区 / 常用语言 / 一致性提醒规则保持一致，同步格式不变）
# ---------------------------------------------------------------------------
COMMON_TIMEZONES = [
    "America/New_York", "America/Chicago", "America/Denver",
    "America/Los_Angeles", "America/Anchorage", "Pacific/Honolulu",
    "America/Toronto", "America/Vancouver", "America/Mexico_City",
    "America/Sao_Paulo", "Europe/London", "Europe/Paris",
    "Europe/Berlin", "Europe/Moscow", "Asia/Dubai", "Asia/Karachi",
    "Asia/Kolkata", "Asia/Bangkok", "Asia/Singapore", "Asia/Shanghai",
    "Asia/Hong_Kong", "Asia/Taipei", "Asia/Tokyo", "Asia/Seoul",
    "Australia/Sydney", "Australia/Perth", "Pacific/Auckland", "UTC",
]
COMMON_LANGUAGES = [
    "en-US", "en-GB", "en-SG", "en-AU", "en-CA", "ja-JP", "zh-CN",
    "zh-HK", "zh-TW", "ko-KR", "de-DE", "fr-FR", "es-ES", "pt-BR",
    "ru-RU", "ar-AE", "hi-IN", "th-TH", "vi-VN", "id-ID",
]
# 安卓机型模板（与安卓 Env.DEVICES 完全一致；故意不含真机 Ace 2 Pro）
DEVICE_TEMPLATES = [
    {"brand": "Google", "model": "Pixel 8", "screen_width": 412, "screen_height": 915,
     "dpr": 2.625, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (ARM)",
     "webgl_renderer": "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)"},
    {"brand": "Google", "model": "Pixel 8 Pro", "screen_width": 448, "screen_height": 998,
     "dpr": 2.25, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (ARM)",
     "webgl_renderer": "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)"},
    {"brand": "Google", "model": "Pixel 7", "screen_width": 412, "screen_height": 915,
     "dpr": 2.625, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (ARM)",
     "webgl_renderer": "ANGLE (ARM, Mali-G710, OpenGL ES 3.2)"},
    {"brand": "Google", "model": "Pixel 7a", "screen_width": 412, "screen_height": 915,
     "dpr": 2.625, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (ARM)",
     "webgl_renderer": "ANGLE (ARM, Mali-G710, OpenGL ES 3.2)"},
    {"brand": "samsung", "model": "SM-S911B", "screen_width": 360, "screen_height": 780,
     "dpr": 3.0, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (Qualcomm)",
     "webgl_renderer": "ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)"},
    {"brand": "samsung", "model": "SM-S921B", "screen_width": 360, "screen_height": 780,
     "dpr": 3.0, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (Qualcomm)",
     "webgl_renderer": "ANGLE (Qualcomm, Adreno (TM) 750, OpenGL ES 3.2)"},
    {"brand": "samsung", "model": "SM-A546B", "screen_width": 384, "screen_height": 832,
     "dpr": 2.8125, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (ARM)",
     "webgl_renderer": "ANGLE (ARM, Mali-G68, OpenGL ES 3.2)"},
    {"brand": "Xiaomi", "model": "23127PN0CC", "screen_width": 393, "screen_height": 873,
     "dpr": 2.75, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (Qualcomm)",
     "webgl_renderer": "ANGLE (Qualcomm, Adreno (TM) 750, OpenGL ES 3.2)"},
    {"brand": "Xiaomi", "model": "2211133C", "screen_width": 393, "screen_height": 873,
     "dpr": 2.75, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (Qualcomm)",
     "webgl_renderer": "ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)"},
    {"brand": "OnePlus", "model": "CPH2581", "screen_width": 412, "screen_height": 919,
     "dpr": 2.625, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (Qualcomm)",
     "webgl_renderer": "ANGLE (Qualcomm, Adreno (TM) 750, OpenGL ES 3.2)"},
    {"brand": "motorola", "model": "motorola edge 40", "screen_width": 412, "screen_height": 915,
     "dpr": 2.625, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (ARM)",
     "webgl_renderer": "ANGLE (ARM, Mali-G610, OpenGL ES 3.2)"},
    {"brand": "Sony", "model": "XQ-DQ54", "screen_width": 360, "screen_height": 800,
     "dpr": 3.0, "cores": 8, "memory": 8, "webgl_vendor": "Google Inc. (Qualcomm)",
     "webgl_renderer": "ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)"},
]


def device_template_labels():
    return [f"{d['brand']} {d['model']}" for d in DEVICE_TEMPLATES]


def languages_for(language):
    """语言 -> 默认 languages 列表，与安卓 Env.languagesFor 同口径。"""
    lang = (language or "").strip()
    if not lang:
        return ["en-US", "en"]
    for r in REGIONS:
        if r["language"].lower() == lang.lower():
            return list(r["languages"])
    parts = lang.split("-")
    base = parts[0].lower()
    if base == "en":
        return [lang, "en"]
    if len(parts) > 1:
        return [lang, base, "en-US", "en"]
    return [lang, "en-US", "en"]


def is_valid_timezone(tz):
    """IANA 时区名校验。Windows 无 tzdata 时退化为格式+常用表校验。"""
    t = (tz or "").strip()
    if not t:
        return False
    if t in ("UTC", "GMT"):
        return True
    try:
        from zoneinfo import available_timezones
        zones = available_timezones()
    except Exception:
        zones = set()
    if zones:
        return t in zones
    return bool(re.fullmatch(r"[A-Za-z_]+(/[A-Za-z_+-]+)+", t))


def is_valid_language(language):
    return bool(re.fullmatch(r"[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*",
                             (language or "").strip()))


def _expected_timezones(lang):
    lower = lang.lower()
    if lower.startswith("ja"):
        return ["Asia/Tokyo"]
    if lower.startswith("ko"):
        return ["Asia/Seoul"]
    if lower == "zh-hk":
        return ["Asia/Hong_Kong"]
    if lower == "zh-tw":
        return ["Asia/Taipei"]
    if lower in ("zh-cn", "zh"):
        return ["Asia/Shanghai", "Asia/Chongqing", "Asia/Urumqi"]
    if lower == "en-us":
        return ["America/", "Pacific/Honolulu"]
    if lower == "en-gb":
        return ["Europe/London"]
    if lower == "en-sg":
        return ["Asia/Singapore"]
    if lower == "en-au":
        return ["Australia/"]
    if lower == "en-ca":
        return ["America/"]
    if lower.startswith("de"):
        return ["Europe/Berlin", "Europe/Vienna", "Europe/Zurich"]
    if lower.startswith("fr"):
        return ["Europe/Paris"]
    if lower.startswith("es"):
        return ["Europe/Madrid", "America/"]
    if lower.startswith("pt-br"):
        return ["America/Sao_Paulo", "America/"]
    if lower.startswith("ru"):
        return ["Europe/Moscow", "Asia/"]
    if lower.startswith("th"):
        return ["Asia/Bangkok"]
    if lower.startswith("vi"):
        return ["Asia/Ho_Chi_Minh"]
    if lower.startswith("id"):
        return ["Asia/Jakarta", "Asia/Makassar", "Asia/Jayapura"]
    if lower.startswith("hi"):
        return ["Asia/Kolkata"]
    if lower.startswith("ar"):
        return ["Asia/Dubai", "Asia/Riyadh", "Africa/Cairo"]
    return None


def consistency_warning(language, timezone):
    """语言地区与时区明显不一致时返回提醒文案，否则 None（不阻止保存）。"""
    lang = (language or "").strip()
    tz = (timezone or "").strip()
    expected = _expected_timezones(lang)
    if not expected or not tz:
        return None
    for e in expected:
        if tz.startswith(e) if e.endswith("/") else tz == e:
            return None
    return (f"提示：语言 {lang} 与时区 {tz} 地区不一致，网站可能因此怀疑。"
            "建议用地区预设成套设置，或确认代理 IP 所在地与时区一致。")


def apply_region_preset(fp, region_id):
    """地区预设：时区+语言+languages 成套对齐，其余指纹不动。"""
    region = REGION_BY_ID.get(region_id)
    if region is None:
        raise ValueError(f"未知地区预设: {region_id}")
    fp["region"] = region["id"]
    fp["language"] = region["language"]
    fp["languages"] = list(region["languages"])
    fp["timezone"] = region["timezone"]
    return fp


def build_android_ua(model, android_version="15", chrome_version="131.0.6778.135"):
    return (f"Mozilla/5.0 (Linux; Android {android_version}; {model}) "
            f"AppleWebKit/537.36 (KHTML, like Gecko) Chrome/{chrome_version} "
            "Mobile Safari/537.36")


def apply_device_template(fp, index, android_version="15", chrome_version=None):
    """机型模板：品牌/机型/屏幕/DPR/CPU/内存/WebGL 成套套用，UA 重建。"""
    if not (0 <= index < len(DEVICE_TEMPLATES)):
        raise ValueError(f"机型模板下标不对: {index}")
    d = DEVICE_TEMPLATES[index]
    if chrome_version is None:
        m = re.search(r"Chrome/([\d.]+)", fp.get("user_agent", ""))
        chrome_version = m.group(1) if m else "131.0.6778.135"
    fp.update({
        "os": "android", "platform": "Linux armv8l", "ua_platform": "Android",
        "mobile": True, "model": d["model"], "brand": d["brand"],
        "android_version": str(android_version),
        "screen_width": d["screen_width"], "screen_height": d["screen_height"],
        "avail_width": d["screen_width"], "avail_height": d["screen_height"],
        "pixel_ratio": d["dpr"], "hardware_concurrency": d["cores"],
        "device_memory": d["memory"], "max_touch_points": 5,
        "webgl_vendor": d["webgl_vendor"], "webgl_renderer": d["webgl_renderer"],
        "user_agent": build_android_ua(d["model"], android_version, chrome_version),
        "platform_version": f"{android_version}.0.0",
    })
    return fp


def apply_custom_identity(profile, updates):
    """
    把自定义环境信息写回 profile：fingerprint 与 sync_identity 同步更新
    （同步导出优先用 sync_identity，只改 fingerprint 会被旧值覆盖）。
    updates 可含: timezone/language/languages/brand/model/android_version/
    chrome_version/user_agent/screen_width/screen_height/dpr/
    hardware_concurrency/device_memory/webgl_vendor/webgl_renderer/seed
    校验失败抛 ValueError 且不改动 profile。返回一致性提醒或 None。
    """
    fp = profile["fingerprint"]
    identity = dict(profile.get("sync_identity") or {})
    new_fp = dict(fp)
    new_identity = dict(identity)

    tz = str(updates.get("timezone", fp["timezone"])).strip()
    if not is_valid_timezone(tz):
        raise ValueError(f"时区不合法，请输入 IANA 时区名，如 Asia/Tokyo（收到: {tz}）")
    lang = str(updates.get("language", fp["language"])).strip()
    if not is_valid_language(lang):
        raise ValueError(f"语言格式不对，如 ja-JP / en-US / zh-CN（收到: {lang}）")
    langs = updates.get("languages")
    if isinstance(langs, str):
        langs = [x.strip() for x in langs.split(",") if x.strip()]
    if not langs:
        langs = languages_for(lang)

    def _num(key, cast, lo, hi, label):
        raw = updates.get(key, None)
        if raw is None or raw == "":
            return None
        try:
            v = cast(raw)
        except (TypeError, ValueError):
            raise ValueError(f"{label} 不是数字: {raw}")
        if not (lo <= v <= hi):
            raise ValueError(f"{label} 超出合理范围 {lo}-{hi}: {v}")
        return v

    screen_w = _num("screen_width", int, 100, 4000, "屏幕宽")
    screen_h = _num("screen_height", int, 100, 4000, "屏幕高")
    dpr = _num("dpr", float, 0.5, 5, "DPR")
    cores = _num("hardware_concurrency", int, 1, 32, "CPU 核数")
    mem = _num("device_memory", float, 0.25, 64, "内存")
    if mem is not None and mem == int(mem):
        mem = int(mem)

    seed_int = None
    if updates.get("seed") not in (None, ""):
        try:
            seed_int = int(str(updates["seed"]).strip(), 0)
        except ValueError:
            raise ValueError(f"指纹种子不是整数: {updates['seed']}")
        # 归一到有符号 64 位，与安卓 long 一致
        seed_int &= (1 << 64) - 1
        if seed_int >= (1 << 63):
            seed_int -= 1 << 64

    brand = str(updates.get("brand", identity.get("brand", fp.get("brand", "")))).strip()
    model = str(updates.get("model", identity.get("model", fp.get("model", "")))).strip()
    android_version = str(updates.get(
        "android_version", identity.get("androidVersion", fp.get("android_version", "")))).strip()
    chrome_version = str(updates.get(
        "chrome_version", identity.get("chromeVersion", ""))).strip()
    if not chrome_version:
        m = re.search(r"Chrome/([\d.]+)", fp.get("user_agent", ""))
        chrome_version = m.group(1) if m else "131.0.6778.135"
    ua = str(updates.get("user_agent", fp.get("user_agent", ""))).strip()
    # UA 没改但机型/版本改了（安卓身份）-> 重建 UA 保持一致
    if (not ua or ua == fp.get("user_agent")) and model and (
            model != identity.get("model", fp.get("model", ""))
            or android_version != str(identity.get("androidVersion", ""))):
        if fp.get("os") == "android" or android_version:
            ua = build_android_ua(model, android_version or "15", chrome_version)
    if not ua:
        ua = fp.get("user_agent", "")
    # Chrome 版本改了但 UA 没手动改 -> UA 里的 Chrome/x 跟着换，
    # chrome_major（UA-CH brands 用）同步更新，否则三处版本矛盾被标红
    if updates.get("chrome_version") and ua == fp.get("user_agent", ""):
        ua = re.sub(r"Chrome/[\d.]+", f"Chrome/{chrome_version}", ua, count=1)

    new_fp.update({
        "timezone": tz, "language": lang, "languages": langs,
        "brand": brand, "model": model, "android_version": android_version,
        "chrome_version": chrome_version,
        "chrome_major": chrome_major_of(chrome_version) or fp.get("chrome_major"),
        "user_agent": ua,
    })
    if screen_w is not None:
        new_fp["screen_width"] = screen_w
        new_fp["avail_width"] = screen_w
    if screen_h is not None:
        new_fp["screen_height"] = screen_h
        new_fp["avail_height"] = screen_h
    if dpr is not None:
        new_fp["pixel_ratio"] = dpr
    if cores is not None:
        new_fp["hardware_concurrency"] = cores
    if mem is not None:
        new_fp["device_memory"] = mem
    if updates.get("webgl_vendor") is not None:
        new_fp["webgl_vendor"] = str(updates["webgl_vendor"]).strip()
    if updates.get("webgl_renderer") is not None:
        new_fp["webgl_renderer"] = str(updates["webgl_renderer"]).strip()
    if seed_int is not None:
        new_fp["seed"] = format(seed_int & 0xFFFFFFFFFFFFFFFF, "016x")
        new_fp["canvas_noise"] = seed_int & 0xFFFFFFFF
        new_fp["audio_noise"] = seed_int & 0xFFFFFFFF
    # region 跟随时区（能匹配到预设时），方便界面显示
    for r in REGIONS:
        if r["timezone"] == tz and r["language"] == lang:
            new_fp["region"] = r["id"]
            break

    if identity:
        new_identity.update({
            "brand": brand, "model": model,
            "androidVersion": android_version, "chromeVersion": chrome_version,
            "userAgent": ua, "language": lang, "languages": ",".join(langs),
            "timezone": tz,
            "screenWidth": new_fp["screen_width"],
            "screenHeight": new_fp["screen_height"],
            "dpr": new_fp["pixel_ratio"],
            "hardwareConcurrency": new_fp["hardware_concurrency"],
            "deviceMemory": new_fp["device_memory"],
            "webglVendor": new_fp["webgl_vendor"],
            "webglRenderer": new_fp["webgl_renderer"],
            "maxTouchPoints": new_fp.get("max_touch_points", 0),
        })

    profile["fingerprint"] = new_fp
    if identity:
        profile["sync_identity"] = new_identity
    if seed_int is not None:
        profile["sync_seed"] = seed_int
    profile["updated_at"] = syncformat.now_ms()
    return consistency_warning(lang, tz)


WINDOWS_GPUS = [
    ("Google Inc. (NVIDIA)",
     "ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 (0x00002882) Direct3D11 vs_5_0 ps_5_0, D3D11)"),
    ("Google Inc. (NVIDIA)",
     "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 (0x00002504) Direct3D11 vs_5_0 ps_5_0, D3D11)"),
    ("Google Inc. (NVIDIA)",
     "ANGLE (NVIDIA, NVIDIA GeForce GTX 1660 Ti (0x00002182) Direct3D11 vs_5_0 ps_5_0, D3D11)"),
    ("Google Inc. (Intel)",
     "ANGLE (Intel, Intel(R) UHD Graphics 770 (0x00004680) Direct3D11 vs_5_0 ps_5_0, D3D11)"),
    ("Google Inc. (Intel)",
     "ANGLE (Intel, Intel(R) Iris(R) Xe Graphics (0x000046A6) Direct3D11 vs_5_0 ps_5_0, D3D11)"),
    ("Google Inc. (AMD)",
     "ANGLE (AMD, AMD Radeon RX 6600 (0x000073FF) Direct3D11 vs_5_0 ps_5_0, D3D11)"),
]
MAC_GPUS = [
    ("Google Inc. (Apple)",
     "ANGLE (Apple, ANGLE Metal Renderer: Apple M1, Unspecified Version)"),
    ("Google Inc. (Apple)",
     "ANGLE (Apple, ANGLE Metal Renderer: Apple M2, Unspecified Version)"),
    ("Google Inc. (Apple)",
     "ANGLE (Apple, ANGLE Metal Renderer: Apple M3, Unspecified Version)"),
]
WINDOWS_SCREENS = [(1920, 1080), (1536, 864), (1440, 900), (1366, 768),
                   (2560, 1440), (1680, 1050), (1600, 900)]
MAC_SCREENS = [(1512, 982), (1728, 1117), (1440, 900), (1280, 800), (1920, 1080)]


def make_fingerprint(os_kind="windows", region_id="us-east",
                     chrome_major=DEFAULT_CHROME_MAJOR, seed=None,
                     chrome_version=None):
    """生成一套内部一致的指纹参数。同一 seed 永远生成同一套。

    chrome_version 给定时用精确版本（对齐本机浏览器，Sec-CH-UA 请求头
    带的是真机版本，模板版本差太远会被检测标红）。
    """
    seed = seed or uuid.uuid4().hex
    rng = random.Random(seed)
    region = REGION_BY_ID.get(region_id, REGIONS[0])
    if chrome_version and is_valid_chrome_version(chrome_version):
        version = chrome_version.strip()
        major = chrome_major_of(version)
    else:
        major = int(chrome_major)
        build = rng.randint(6000, 7200)
        patch = rng.randint(50, 220)
        version = f"{major}.0.{build}.{patch}"

    if os_kind == "macos":
        ua = (f"Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
              f"AppleWebKit/537.36 (KHTML, like Gecko) "
              f"Chrome/{version} Safari/537.36")
        platform = "MacIntel"
        ua_platform = "macOS"
        gpu_vendor, gpu_renderer = rng.choice(MAC_GPUS)
        width, height = rng.choice(MAC_SCREENS)
        pixel_ratio = rng.choice([2, 2, 1])
        cores = rng.choice([8, 8, 10, 12])
    else:
        os_kind = "windows"
        ua = (f"Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
              f"AppleWebKit/537.36 (KHTML, like Gecko) "
              f"Chrome/{version} Safari/537.36")
        platform = "Win32"
        ua_platform = "Windows"
        gpu_vendor, gpu_renderer = rng.choice(WINDOWS_GPUS)
        width, height = rng.choice(WINDOWS_SCREENS)
        pixel_ratio = rng.choice([1, 1, 1, 1.25, 1.5])
        cores = rng.choice([4, 6, 8, 8, 12, 16])

    return {
        "seed": seed,
        "os": os_kind,
        "region": region["id"],
        "user_agent": ua,
        "platform": platform,
        "ua_platform": ua_platform,
        "chrome_major": major,
        "chrome_version": version,
        "language": region["language"],
        "languages": region["languages"],
        "timezone": region["timezone"],
        "screen_width": width,
        "screen_height": height,
        "avail_width": width,
        "avail_height": height - rng.choice([0, 40, 48]) if os_kind == "windows" else height,
        "color_depth": 24,
        "pixel_ratio": pixel_ratio,
        "hardware_concurrency": cores,
        # Chrome 把 navigator.deviceMemory 上限封在 8，写 16 反而露馅
        "device_memory": rng.choice([4, 8, 8]),
        "max_touch_points": 0,
        "webgl_vendor": gpu_vendor,
        "webgl_renderer": gpu_renderer,
        "canvas_noise": int(seed[:8], 16) if all(c in "0123456789abcdef" for c in seed[:8].lower()) else rng.randint(1, 2**31),
        "audio_noise": int(seed[:8], 16) if all(c in "0123456789abcdef" for c in seed[:8].lower()) else rng.randint(1, 2**31),
        "mobile": False,
        "model": "",
        "platform_version": "15.0.0" if os_kind == "windows" else "14.5.0",
    }


# ---------------------------------------------------------------------------
# 代理解析：支持 http://user:pass@host:port / socks5://host:port /
#           host:port / host:port:user:pass 四种写法
# ---------------------------------------------------------------------------
def parse_proxy(text):
    text = (text or "").strip()
    if not text:
        return None
    if "://" in text:
        u = urlparse(text)
        scheme = (u.scheme or "http").lower()
        if scheme not in ("http", "https", "socks5", "socks4"):
            raise ValueError(f"不支持的代理协议: {scheme}（只支持 http/https/socks5/socks4）")
        if not u.hostname or not u.port:
            raise ValueError("代理格式不对，应为 scheme://[user:pass@]host:port")
        return {"scheme": scheme, "host": u.hostname, "port": int(u.port),
                "username": unquote(u.username or ""), "password": unquote(u.password or "")}
    parts = text.split(":")
    if len(parts) == 2:
        host, port = parts
        username = password = ""
    elif len(parts) == 4:
        host, port, username, password = parts
    else:
        raise ValueError("代理格式不对，支持 host:port 或 host:port:user:pass 或完整 URL")
    if not host or not port.isdigit():
        raise ValueError("代理 host/port 不对")
    return {"scheme": "http", "host": host, "port": int(port),
            "username": username, "password": password}


def proxy_to_text(proxy):
    if not proxy:
        return ""
    auth = ""
    if proxy.get("username"):
        auth = f"{proxy['username']}:{proxy.get('password', '')}@"
    return f"{proxy['scheme']}://{auth}{proxy['host']}:{proxy['port']}"


def proxy_masked(proxy):
    if not proxy:
        return "（无代理，用本机 IP）"
    auth = f"{proxy['username']}:***@" if proxy.get("username") else ""
    return f"{proxy['scheme']}://{auth}{proxy['host']}:{proxy['port']}"


def parse_proxy_or_node(text):
    """返回 (proxy_dict_or_None, node_link_str)。节点链接/sing-box JSON 走 sing-box。"""
    text = (text or "").strip()
    if not text:
        return None, ""
    if text.startswith("{") or nodeparse.is_node_link(text):
        # 先验证能解析，错了当场报错而不是启动时才发现
        if text.startswith("{"):
            nodeparse.parse_singbox_json(text)
        else:
            nodeparse.parse_link(text)
        return None, text
    return parse_proxy(text), ""


def proxy_display(profile):
    if profile.get("proxy_node"):
        link = profile["proxy_node"]
        kind = "sing-box JSON" if link.strip().startswith("{") else link.split("://")[0].upper() + " 节点"
        return kind + "（sing-box 转发）"
    return proxy_masked(profile.get("proxy"))


# ---------------------------------------------------------------------------
# 叠号式账号信息（v0.3.0）：平台标签 / 主页 / 置顶 / 额度 / 群组
# 额度口径三家通用：剩余 / 已用 / 总额 / 单位 / 重置时间，-1 = 未设置。
# 电脑版手动录入 + 保存提取规则配置（随同步文件走，安卓端执行抓取）；
# 不预置任何平台的内部接口或选择器，规则需登录后在额度页核对再填。
# ---------------------------------------------------------------------------
PLATFORM_PRESETS = {
    "Muse": "https://muse.ai/",
    "Gemini": "https://gemini.google.com/",
    "ChatGPT": "https://chatgpt.com/",
}
# Muse 用量在 muse.ai 登录后设置「通用」→「使用情况」页内面板
# （无独立链接；/subscriptions 跳转帮助中心无数字），额度页预置
# 主页、安卓端「从当前页面抓取」为主路径。Gemini/ChatGPT 用量在
# 各自设置里看，留空手动录入。
PLATFORM_QUOTA_URLS = {
    "Muse": "https://muse.ai/",
    "Gemini": "",
    "ChatGPT": "",
}
# Muse 额度正则预置（已使用 x%，剩余=100-已用，安卓端解析）
MUSE_QUOTA_REGEX = r"已使用\s*(\d+(?:\.\d+)?)\s*%"
# 正则模板示例（组 1 = 数字）：只是示例，未在真实平台页面验证，
# 需登录后打开额度页核对数字写法再用/改。
QUOTA_REGEX_TEMPLATES = [
    ("Muse 已使用百分比（已使用 x%，剩余自动=100−已用）",
     r"已使用\s*(\d+(?:\.\d+)?)\s*%"),
    ("剩余百分比（remaining/剩余 x%）",
     r"(?:remaining|剩余)[^0-9]{0,20}([0-9]+(?:\.[0-9]+)?)\s*%"),
    ("已用百分比（used/已用 x%，抓到的是已用）",
     r"(?:used|已用)[^0-9]{0,20}([0-9]+(?:\.[0-9]+)?)\s*%"),
    ("x/y 格式（取 x）", r"([0-9]+(?:\.[0-9]+)?)\s*/\s*[0-9]+"),
    ("任意百分比（x%）", r"([0-9]+(?:\.[0-9]+)?)\s*%"),
    ("任意数字", r"([0-9]+(?:\.[0-9]+)?)"),
]


def quota_url_for_platform(platform_tag):
    return PLATFORM_QUOTA_URLS.get((platform_tag or "").strip(), "")


def quota_page_hint(platform_tag):
    tag = (platform_tag or "").strip()
    if tag == "Muse":
        return ("Muse 用量在 muse.ai 登录后的设置「通用」→「使用情况」"
                "卡片里（页内面板，无独立链接）。电脑版不能从当前页抓取，"
                "请在安卓端打开使用情况面板后点「从当前页面抓取」，"
                "或在此手动录入。")
    if tag == "Gemini":
        return ("Gemini 没有公开额度页，用量在账号/订阅设置里看，"
                "请手动录入（或自己填一个能看到数字的页面 URL）。")
    if tag == "ChatGPT":
        return ("ChatGPT 没有公开额度页，用量/限额在设置里看，"
                "请手动录入（或自己填一个能看到数字的页面 URL）。")
    return "自定义平台：填一个登录后能看到额度数字的页面 URL，或直接手动录入。"


def preset_quota_url(platform_tag, current_quota_url):
    """选平台预设时应自动填的额度页：当前为空或仍是某预设值才套用，
    用户手填的额度页不覆盖（返回 None 表示不改）。"""
    preset = PLATFORM_QUOTA_URLS.get((platform_tag or "").strip())
    if preset is None:
        return None
    current = (current_quota_url or "").strip()
    if (not current or current in PLATFORM_QUOTA_URLS.values()
            or current == "https://muse.ai/subscriptions"):
        return preset
    return None
DEFAULT_PLATFORM = "Muse"
PLATFORM_FILTERS = ["全部", "Muse", "Gemini", "ChatGPT", "其他"]


def account_defaults():
    """旧 profile / 旧导入的账号字段默认值（平台标签留空，不强改）。"""
    return {key: default for key, _sync, default in syncformat.ACCOUNT_FIELDS}


def ensure_account_fields(profile):
    for key, default in account_defaults().items():
        profile.setdefault(key, default)
    return profile


def _quota_num(profile, key):
    value = profile.get(key)
    if value is None or isinstance(value, bool):
        return -1
    try:
        return float(value)
    except (TypeError, ValueError):
        return -1


def quota_effective_remaining(profile):
    """有效剩余：优先手填 remaining；未填但 total 与 used 都填了则推导
    total-used；都没有返回 None。"""
    remaining = _quota_num(profile, "quota_remaining")
    if remaining >= 0:
        return remaining
    total = _quota_num(profile, "quota_total")
    used = _quota_num(profile, "quota_used")
    if total >= 0 and used >= 0:
        return total - used
    return None


AI_HOME_PREFIXES = ("https://muse.ai/", "https://muse.ai",
                    "https://www.muse.ai/",
                    "https://gemini.google.com/",
                    "https://gemini.google.com",
                    "https://chatgpt.com/", "https://chatgpt.com")


# 已知邮箱/办公域名：明显非 AI 平台。按 host 后缀匹配
# （outlook.live.com、mail.qq.com 都算）。不整站封 google.com，
# 否则误伤 gemini.google.com，只封 mail.google.com / gmail。
NON_AI_HOST_SUFFIXES = (
    "outlook.com", "live.com", "hotmail.com", "microsoft.com",
    "microsoftonline.com", "office.com", "office365.com", "msn.com",
    "mail.google.com", "gmail.com", "googlemail.com",
    "mail.yahoo.com", "yahoo.com", "icloud.com", "me.com",
    "qq.com", "163.com", "126.com", "proton.me", "protonmail.com",
    "zoho.com", "aol.com", "gmx.com", "yandex.com", "yandex.ru",
    "mail.ru", "sina.com", "sohu.com", "aliyun.com", "foxmail.com",
)


def _host_of(url):
    u = (url or "").strip().lower()
    if "://" in u:
        u = u.split("://", 1)[1]
    if "@" in u:
        u = u.rsplit("@", 1)[1]
    for sep in "/?#:":
        u = u.split(sep, 1)[0]
    return u[4:] if u.startswith("www.") else u


def is_clearly_non_ai_url(url):
    host = _host_of(url)
    return bool(host) and any(
        host == s or host.endswith("." + s) for s in NON_AI_HOST_SUFFIXES)


def is_clearly_non_ai_name(name):
    """名称本身明确是邮箱类才算（Outlook / Gmail 2 / QQ邮箱）；
    「Outlook注册的Claude」是 Muse 账号，不误伤。"""
    n = re.sub(r"[\s\-_·:：]+", " ", (name or "").strip().lower()).strip()
    return bool(re.fullmatch(
        r"(outlook|hotmail|gmail|google mail|yahoo mail|icloud mail"
        r"|qq邮箱|163邮箱|126邮箱|foxmail|proton mail)"
        r"( 账号| 邮箱| mail| \d+)?", n))


def is_clearly_non_ai_account(profile):
    """不管平台标签如何都明显非 AI：新建默认选 Muse，用户加 Outlook
    账号没改平台就会留 Muse 标签+Outlook 主页/名称，额度仍须隐藏且
    不自动抓取。主页优先；没主页才看起始页，Muse 账号只是去 Outlook
    收过验证码不会被误伤。"""
    if is_clearly_non_ai_name(profile.get("name")):
        return True
    home = (profile.get("home_url") or "").strip()
    if home:
        return is_clearly_non_ai_url(home)
    return is_clearly_non_ai_url(profile.get("start_url"))


def normalize_quota_display(value):
    mode = (value or "").strip().lower()
    return mode if mode in ("show", "hide") else ""


def normalize_auto_approve(value):
    mode = (value or "").strip().lower()
    return mode if mode in ("on", "off") else ""


def is_muse_profile(profile):
    """是否为 Muse 账号（按标签或主场/起始网址识别，排除明显非 AI）。"""
    if not profile or is_clearly_non_ai_account(profile):
        return False
    tag = (profile.get("platform_tag") or "").strip().lower()
    if tag == "muse":
        return True
    if tag:
        return False
    for key in ("home_url", "start_url", "quota_url"):
        url = (profile.get(key) or "").strip().lower()
        if url.startswith(("https://muse.ai/", "https://muse.ai",
                           "https://www.muse.ai/")):
            return True
    return False


def show_quota(profile):
    """额度只对 AI 平台（Muse / Gemini / ChatGPT 预设）显示。

    自定义/其他账号隐藏全部额度元素（卡片、看板、菜单、自动抓取），
    已存额度数据保留，切回 AI 平台恢复显示。明确的非预设标签优先；
    只有空标签的老账号才按主页/起始页的 AI 网址识别。明显非 AI 的
    主页/名称（Outlook、Gmail 等）优先于残留的预设标签。
    """
    # 每账号手动开关优先：show 显示 / hide 隐藏，空 = 自动判定。
    mode = normalize_quota_display(profile.get("quota_display"))
    if mode == "show":
        return True
    if mode == "hide":
        return False
    if is_clearly_non_ai_account(profile):
        return False
    tag = (profile.get("platform_tag") or "").strip()
    if tag:
        return tag in PLATFORM_PRESETS
    for key in ("home_url", "start_url"):
        url = (profile.get(key) or "").strip().lower()
        if url.startswith(AI_HOME_PREFIXES):
            return True
    return (profile.get("quota_url") or "").strip().lower().startswith(
        ("https://muse.ai/", "https://muse.ai"))


def quota_low(profile):
    """额度将耗尽：有效剩余 <= 阈值（阈值已设置），或剩余占比 < 10%。"""
    if not show_quota(profile):
        return False
    remaining = quota_effective_remaining(profile)
    if remaining is None:
        return False
    threshold = _quota_num(profile, "quota_threshold")
    if threshold >= 0 and remaining <= threshold:
        return True
    total = _quota_num(profile, "quota_total")
    return total > 0 and remaining / total < 0.1


def fmt_quota_num(value):
    num = float(value)
    return str(int(num)) if num == int(num) else f"{num:g}"


def fmt_ms(ms):
    try:
        ms = int(ms or 0)
    except (TypeError, ValueError):
        ms = 0
    if not ms:
        return ""
    return time.strftime("%Y-%m-%d %H:%M", time.localtime(ms / 1000))


def quota_bar_text(profile, width=14):
    """额度进度条（文本版）：剩余占比 ████░░░░░░ 80%，颜色分级见安卓端。
    未录入返回空串。"""
    remaining = quota_effective_remaining(profile)
    total = _quota_num(profile, "quota_total")
    if remaining is None or total <= 0:
        return ""
    frac = max(0.0, min(1.0, remaining / total))
    filled = round(frac * width)
    return "█" * filled + "░" * (width - filled) + f" {round(frac * 100)}%"


def quota_summary(profile):
    """一句话额度摘要，如「额度 剩余 30/100 %（已用 70）⚠ 将耗尽」。"""
    remaining = quota_effective_remaining(profile)
    total = _quota_num(profile, "quota_total")
    used = _quota_num(profile, "quota_used")
    unit = profile.get("quota_unit") or "%"
    if remaining is None and used < 0 and total < 0:
        return "额度未录入"
    parts = []
    if remaining is not None:
        derived = _quota_num(profile, "quota_remaining") < 0
        text = f"剩余 {fmt_quota_num(remaining)}"
        if total >= 0:
            text += f"/{fmt_quota_num(total)}"
        text += f" {unit}" + ("（推导）" if derived else "")
        parts.append(text)
    elif total >= 0:
        parts.append(f"总额 {fmt_quota_num(total)} {unit}")
    if used >= 0:
        parts.append(f"已用 {fmt_quota_num(used)} {unit}")
    bar = quota_bar_text(profile)
    summary = "额度 " + (bar + " " if bar else "") + "，".join(parts)
    reset = fmt_ms(profile.get("quota_reset_at"))
    if reset:
        summary += f"，重置 {reset}"
    if quota_low(profile):
        summary += " ⚠ 将耗尽"
    return summary


def approval_badge(profile):
    """待审批徽标：approval_pending_at > 0 时显示。只提醒，不自动点击。"""
    return " ⏳待审批" if (profile.get("approval_pending_at") or 0) > 0 else ""


def profile_list_label(profile):
    """账号列表一行：置顶标记 + 名称 + [平台] + 待审批徽标 + 额度摘要。"""
    label = ("📌 " if profile.get("pinned") else "") + profile["name"]
    tag = (profile.get("platform_tag") or "").strip()
    if tag:
        label += f" [{tag}]"
    group = (profile.get("group") or "").strip()
    if group:
        label += f" 〈{group}〉"
    note = (profile.get("notes") or "").strip()
    if note:
        label += f" · {note}"
    label += approval_badge(profile)
    if show_quota(profile) and (quota_effective_remaining(profile) is not None
            or _quota_num(profile, "quota_total") >= 0):
        label += " · " + quota_summary(profile).removeprefix("额度 ")
    return label


def profile_matches_platform(profile, platform_filter):
    if not platform_filter or platform_filter == "全部":
        return True
    tag = (profile.get("platform_tag") or "").strip()
    if platform_filter == "其他":
        return tag not in PLATFORM_PRESETS
    return tag == platform_filter


def profile_matches_group(profile, group_filter):
    """group_filter: None/'全部' = all; '' = ungrouped; else exact label."""
    if group_filter is None or group_filter == "全部":
        return True
    return (profile.get("group") or "").strip() == group_filter.strip()


def group_counts(profiles):
    counts = {}
    for p in profiles:
        g = (p.get("group") or "").strip()
        if g:
            counts[g] = counts.get(g, 0) + 1
    return counts


def normalize_cookie_domain(domain):
    d = (domain or "").strip().lower()
    for prefix in ("https://", "http://"):
        if d.startswith(prefix):
            d = d[len(prefix):]
    d = d.split("/")[0].split(":")[0]
    return d


def parse_cookie_import(text, default_domain=""):
    """Parse pasted cookies (header string or EditThisCookie JSON array)
    into pending_cookies items [{url, cookie}] for extension injection.
    Cookies are login credentials: store only locally / encrypted sync."""
    s = (text or "").strip()
    if not s:
        raise ValueError("请先粘贴 Cookie 内容")
    default_domain = normalize_cookie_domain(default_domain)
    items = []  # (name, value, domain, path, secure)
    if s[0] in "[{":
        try:
            data = json.loads(s)
        except ValueError as e:
            raise ValueError(f"JSON 解析失败：{e}")
        if isinstance(data, dict):
            data = data.get("cookies") or [data]
        for i, o in enumerate(data):
            if not isinstance(o, dict):
                continue
            name = str(o.get("name") or "").strip()
            if not name:
                continue
            domain = normalize_cookie_domain(o.get("domain")) or default_domain
            if not domain:
                raise ValueError(f"第 {i + 1} 条 Cookie 没有域名，请填写域名")
            items.append((name, str(o.get("value") or ""), domain,
                          str(o.get("path") or "/"),
                          bool(o.get("secure", True))))
    else:
        if not default_domain:
            raise ValueError("Cookie 头字符串没有域名信息，请填写域名（如 muse.ai）")
        attrs = {"path", "domain", "expires", "max-age", "secure",
                 "httponly", "samesite"}
        for part in s.split(";"):
            part = part.strip()
            if "=" not in part:
                continue
            name, value = part.split("=", 1)
            name = name.strip()
            if not name or name.lower() in attrs:
                continue
            items.append((name, value.strip(), default_domain, "/", True))
    if not items:
        raise ValueError("没解析到 Cookie，应为 name=value; ... 或 JSON 数组")
    by_url = {}
    for name, value, domain, path, secure in items:
        host = domain[1:] if domain.startswith(".") else domain
        url = f"https://{host}{path if path.startswith('/') else '/'}"
        by_url.setdefault(url, []).append(f"{name}={value}")
    return [{"url": url, "cookie": "; ".join(pairs)}
            for url, pairs in by_url.items()]


def sorted_profiles(profiles):
    """置顶在前，其次最近活跃，其余保持原顺序（稳定排序）。"""
    return sorted(profiles, key=lambda p: (
        not p.get("pinned"), -(p.get("last_active_at") or 0)))


def parse_quota_number(text, label="额度"):
    """表单/CLI 输入 -> 数字；空 = -1（未设置）。"""
    text = str(text).strip() if text is not None else ""
    if text in ("", "-1"):
        return -1
    try:
        num = float(text)
    except ValueError:
        raise ValueError(f"{label}要填数字（留空表示未设置）: {text}")
    if num < 0:
        raise ValueError(f"{label}不能为负数（留空表示未设置）")
    return int(num) if num == int(num) else num


def parse_reset_time(text):
    """重置时间输入 -> 毫秒时间戳；空 = 0。接受
    'YYYY-MM-DD HH:MM[:SS]' / 'YYYY-MM-DD'（本机时区）或毫秒时间戳。"""
    text = str(text).strip() if text is not None else ""
    if not text:
        return 0
    if text.isdigit() and len(text) >= 12:
        return int(text)
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
        try:
            return int(time.mktime(time.strptime(text, fmt)) * 1000)
        except ValueError:
            continue
    raise ValueError(f"重置时间格式不对，应为 2027-01-01 09:00: {text}")


def apply_quota_fields(profile, values):
    """把额度字段写入 profile 并刷新 quota_updated_at / updated_at。
    values 键为 profile 侧字段名，值已是数字/字符串。"""
    for key in ("quota_remaining", "quota_used", "quota_total",
                "quota_reset_at", "quota_note", "quota_url",
                "quota_selector", "quota_regex", "quota_threshold",
                "quota_unit"):
        if key in values:
            profile[key] = values[key]
    if not profile.get("quota_unit"):
        profile["quota_unit"] = "%"
    profile["quota_updated_at"] = syncformat.now_ms()
    profile["updated_at"] = syncformat.now_ms()
    return profile


def create_group(store, name, member_uuids):
    """建群（成员可跨平台）；成员传环境 UUID 列表。"""
    name = (name or "").strip()
    if not name:
        raise ValueError("群组名称不能为空")
    if any(g["name"] == name for g in store.groups):
        raise ValueError(f"已经有叫「{name}」的群组了，换个名字")
    now = syncformat.now_ms()
    group = {
        "uuid": str(uuid.uuid4()),
        "name": name,
        "member_uuids": list(dict.fromkeys(member_uuids or [])),
        "created_at": now,
        "updated_at": now,
        "messages": [],
    }
    store.groups.append(group)
    store.save_groups()
    return group


def add_group_message(store, group, text, sender="我"):
    """往群组本地历史追加一条消息（电脑版不做广播填充）。"""
    text = (text or "").strip()
    if not text:
        raise ValueError("消息不能为空")
    now = syncformat.now_ms()
    msg = {"id": str(uuid.uuid4()), "ts": now, "sender": sender, "text": text}
    group.setdefault("messages", []).append(msg)
    group["updated_at"] = now
    store.save_groups()
    return msg


def group_member_names(store, group):
    by_uuid = {syncformat.profile_uuid(p): p["name"] for p in store.profiles}
    return [by_uuid.get(u, f"（已删除 {u[:8]}）")
            for u in group.get("member_uuids", [])]


def group_history_text(store, group):
    lines = [f"群组：{group['name']}",
             f"成员：{'、'.join(group_member_names(store, group)) or '（无）'}",
             ""]
    for m in group.get("messages", []):
        when = time.strftime("%Y-%m-%d %H:%M:%S",
                              time.localtime((m.get("ts") or 0) / 1000))
        lines.append(f"[{when}] {m.get('sender') or '我'}: {m.get('text', '')}")
    if not group.get("messages"):
        lines.append("（暂无消息）")
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# 环境存储：data/profiles.json + data/profiles/<id>/（浏览器数据）
# 注意：代理密码以明文存在 profiles.json 里，只放自己电脑，别外传这个文件夹。
# ---------------------------------------------------------------------------
def data_dir(override=None):
    if override:
        return Path(override).expanduser()
    env = os.environ.get("FP_BROWSER_DATA")
    return Path(env).expanduser() if env else APP_DIR / "data"


class Store:
    def __init__(self, root=None):
        self.root = data_dir(root)
        self.root.mkdir(parents=True, exist_ok=True)
        (self.root / "profiles").mkdir(exist_ok=True)
        (self.root / "extensions").mkdir(exist_ok=True)
        self.file = self.root / "profiles.json"
        self.profiles = self._load()
        # 群组单独存 groups.json，不动旧 profiles.json 结构
        self.groups_file = self.root / "groups.json"
        self.groups = self._load_groups()
        # 代理池单独存 proxypool.json（节点/订阅含凭据，只放自己电脑）
        self.proxy_pool_file = self.root / "proxypool.json"
        self.proxy_pool = self._load_proxy_pool()
        # 数据变更回调（账号同步自动推送用）；suppress_change 时不触发，
        # 避免拉取合并落盘又立刻触发推送（由调用方决定是否推送收敛）。
        self.on_change = None
        self.suppress_change = False

    def _notify_change(self):
        if self.on_change and not self.suppress_change:
            try:
                self.on_change()
            except Exception:
                pass  # 自动同步失败不能影响正常保存

    def _load(self):
        if self.file.exists():
            try:
                return json.loads(self.file.read_text(encoding="utf-8"))
            except (ValueError, OSError):
                backup = self.file.with_suffix(f".bak-{int(time.time())}.json")
                shutil.copy(self.file, backup)
        return []

    def save(self):
        tmp = self.file.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.profiles, ensure_ascii=False, indent=2),
                       encoding="utf-8")
        tmp.replace(self.file)
        self._notify_change()

    def _load_groups(self):
        if self.groups_file.exists():
            try:
                data = json.loads(self.groups_file.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    data = data.get("groups", [])
                if isinstance(data, list):
                    return [syncformat.group_from_sync(g) for g in data
                            if isinstance(g, dict)]
            except (ValueError, OSError):
                backup = self.groups_file.with_suffix(
                    f".bak-{int(time.time())}.json")
                try:
                    shutil.copy(self.groups_file, backup)
                except OSError:
                    pass
        return []

    def _load_proxy_pool(self):
        if self.proxy_pool_file.exists():
            try:
                data = json.loads(
                    self.proxy_pool_file.read_text(encoding="utf-8"))
                return proxypool.normalize_pool(data)
            except (ValueError, OSError):
                backup = self.proxy_pool_file.with_suffix(
                    f".bak-{int(time.time())}.json")
                try:
                    shutil.copy(self.proxy_pool_file, backup)
                except OSError:
                    pass
        return {"nodes": [], "subscriptions": []}

    def save_proxy_pool(self):
        self.proxy_pool = proxypool.normalize_pool(self.proxy_pool)
        tmp = self.proxy_pool_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.proxy_pool, ensure_ascii=False,
                                  indent=2), encoding="utf-8")
        tmp.replace(self.proxy_pool_file)
        self._notify_change()

    def save_groups(self):
        tmp = self.groups_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.groups, ensure_ascii=False, indent=2),
                       encoding="utf-8")
        tmp.replace(self.groups_file)
        self._notify_change()

    def get(self, profile_id):
        for p in self.profiles:
            if p["id"] == profile_id or p["name"] == profile_id:
                return p
        # 支持只输 id 前几位
        matches = [p for p in self.profiles if p["id"].startswith(profile_id)]
        return matches[0] if len(matches) == 1 else None

    def create(self, name, region_id="us-east", os_kind="windows",
               proxy_text="", start_url="", chrome_major=None,
               notes="", browser_path=None, platform_tag=DEFAULT_PLATFORM,
               home_url=None, pinned=False, timezone="", language="", group="",
               quota_display="", auto_approve=""):
        # 创建时定型环境要素：地区预设成套，时区/语言可单独覆盖，
        # 校验不过直接报错、不创建（首次打开前就生效）
        timezone = (timezone or "").strip()
        language = (language or "").strip()
        if timezone and not is_valid_timezone(timezone):
            raise ValueError(f"时区不合法，请输入 IANA 时区名，如 Asia/Tokyo（收到: {timezone}）")
        if language and not is_valid_language(language):
            raise ValueError(f"语言格式不对，如 ja-JP / en-US / zh-CN（收到: {language}）")
        name = (name or "").strip() or f"环境-{len(self.profiles) + 1}"
        if any(p["name"] == name for p in self.profiles):
            raise ValueError(f"已经有叫「{name}」的环境了，换个名字")
        proxy, proxy_node = parse_proxy_or_node(proxy_text)
        profile = {
            "id": uuid.uuid4().hex[:12],
            "uuid": str(uuid.uuid4()),
            "name": name,
            "created_at": time.strftime("%Y-%m-%d %H:%M:%S"),
            "created_at_ms": syncformat.now_ms(),
            "updated_at": syncformat.now_ms(),
            "proxy": proxy,
            "proxy_node": proxy_node,
            "start_url": (start_url or "").strip(),
            "notes": notes,
            "bookmarks": [],
            "visited_domains": [],
            # 叠号式账号字段：新建默认 Muse + 官方主页 + % 单位
            **account_defaults(),
            "platform_tag": (platform_tag or "").strip(),
            "home_url": (home_url.strip() if isinstance(home_url, str)
                         else PLATFORM_PRESETS.get(
                             (platform_tag or "").strip(), "")),
            # Muse 额度页预置主页+正则（当前页抓取在安卓端），
            # Gemini/ChatGPT 留空手动录入；数字保持未录入（-1）
            "quota_url": quota_url_for_platform(platform_tag),
            "quota_regex": (MUSE_QUOTA_REGEX
                            if (platform_tag or "").strip() == "Muse"
                            else ""),
            "pinned": bool(pinned),
            "group": (group or "").strip(),
            "quota_display": normalize_quota_display(quota_display),
            "auto_approve": normalize_auto_approve(auto_approve),
            "fingerprint": make_fingerprint(
                os_kind, region_id,
                chrome_major or DEFAULT_CHROME_MAJOR,
                chrome_version=(detect_browser_version(browser_path)
                                if chrome_major is None else None)),
        }
        if timezone or language:
            fp = profile["fingerprint"]
            if timezone:
                fp["timezone"] = timezone
            if language and language != fp["language"]:
                fp["language"] = language
                fp["languages"] = languages_for(language)
            for r in REGIONS:
                if r["timezone"] == fp["timezone"] and r["language"] == fp["language"]:
                    fp["region"] = r["id"]
                    break
        self.profiles.append(profile)
        self.save()
        return profile

    def delete(self, profile_id, wipe_data=True):
        p = self.get(profile_id)
        if not p:
            raise ValueError(f"找不到环境: {profile_id}")
        self.profiles = [x for x in self.profiles if x["id"] != p["id"]]
        self.save()
        # 同步从群组成员里移除该账号
        removed_uuid = p.get("uuid")
        if removed_uuid and any(removed_uuid in g.get("member_uuids", [])
                                for g in self.groups):
            for g in self.groups:
                if removed_uuid in g["member_uuids"]:
                    g["member_uuids"] = [u for u in g["member_uuids"]
                                          if u != removed_uuid]
                    g["updated_at"] = syncformat.now_ms()
            self.save_groups()
        if wipe_data:
            shutil.rmtree(self.profile_dir(p), ignore_errors=True)
            shutil.rmtree(self.extension_dir(p), ignore_errors=True)
        return p

    def profile_dir(self, profile):
        return self.root / "profiles" / profile["id"]

    def extension_dir(self, profile):
        return self.root / "extensions" / profile["id"]


# ---------------------------------------------------------------------------
# 指纹注入扩展：每个环境生成一份，启动时用 --load-extension 加载
# ---------------------------------------------------------------------------
CONTENT_JS = r"""
(() => {
  const CFG = __CONFIG_JSON__;
  const define = (obj, prop, value) => {
    try {
      Object.defineProperty(obj, prop, {
        get: () => value, configurable: true, enumerable: true,
      });
    } catch (e) {}
  };

  // ---- navigator 基础项 ----
  const navProto = Object.getPrototypeOf(navigator);
  define(navProto, 'userAgent', CFG.user_agent);
  define(navProto, 'appVersion', CFG.user_agent.replace('Mozilla/', ''));
  define(navProto, 'platform', CFG.platform);
  define(navProto, 'language', CFG.language);
  define(navProto, 'languages', Object.freeze([...CFG.languages]));
  define(navProto, 'hardwareConcurrency', CFG.hardware_concurrency);
  define(navProto, 'deviceMemory', CFG.device_memory);
  define(navProto, 'maxTouchPoints', CFG.max_touch_points);
  define(navProto, 'vendor', 'Google Inc.');
  define(navProto, 'webdriver', undefined);

  // ---- User-Agent Client Hints（和 UA 保持一致）----
  const brands = [
    { brand: 'Chromium', version: String(CFG.chrome_major) },
    { brand: 'Google Chrome', version: String(CFG.chrome_major) },
    { brand: 'Not_A Brand', version: '99' },
  ];
  const uaData = {
    brands, mobile: !!CFG.mobile, platform: CFG.ua_platform,
    getHighEntropyValues: (hints) => Promise.resolve({
      architecture: CFG.mobile ? 'arm' : 'x86', bitness: '64', brands, mobile: !!CFG.mobile, model: CFG.model || '',
      platform: CFG.ua_platform,
      platformVersion: CFG.platform_version || '15.0.0',
      uaFullVersion: CFG.user_agent.match(/Chrome\/([\d.]+)/)[1],
      fullVersionList: brands.map(b => ({
        brand: b.brand,
        version: b.brand === 'Not_A Brand' ? '99.0.0.0'
          : CFG.user_agent.match(/Chrome\/([\d.]+)/)[1],
      })),
    }),
    toJSON: () => ({ brands, mobile: !!CFG.mobile, platform: CFG.ua_platform }),
  };
  define(navProto, 'userAgentData', uaData);

  // ---- 屏幕 ----
  const screenProto = Object.getPrototypeOf(screen);
  define(screenProto, 'width', CFG.screen_width);
  define(screenProto, 'height', CFG.screen_height);
  define(screenProto, 'availWidth', CFG.avail_width);
  define(screenProto, 'availHeight', CFG.avail_height);
  define(screenProto, 'colorDepth', CFG.color_depth);
  define(screenProto, 'pixelDepth', CFG.color_depth);
  define(window, 'devicePixelRatio', CFG.pixel_ratio);

  // ---- 时区：Intl 默认时区/语言 + Date 本地时间全套（与安卓端同脚本）----
  // native 外观的 Function.prototype.toString（同安卓 mark 机制）
  const patchedFns = new WeakMap();
  const origFnToString = Function.prototype.toString;
  const mark = (fn, name) => {
    try { patchedFns.set(fn, 'function ' + (name || fn.name || '') + '() { [native code] }'); } catch (e) {}
    return fn;
  };
  const fnToString = function toString() {
    if (patchedFns.has(this)) return patchedFns.get(this);
    return origFnToString.call(this);
  };
  mark(fnToString, 'toString');
  Function.prototype.toString = fnToString;
  CFG.tz = CFG.timezone;
  CFG.lang = CFG.language;
  // ---- timezone: Intl default zone/locale + full Date local-time surface ----
  // Injecting the env zone as the *default* (explicit timeZone/locale still
  // respected) keeps resolvedOptions/format/formatToParts consistent, and
  // patching Date's local getters/setters/string forms stops the real
  // device zone leaking through toString()/getHours()/etc.
  try{(function(){
  var TZ=CFG.tz,LANG=CFG.lang;
  var OrigDTF=Intl.DateTimeFormat;
  var DP=Date.prototype;
  var origGetTime=DP.getTime,origSetTime=DP.setTime;
  var fmtWall=new OrigDTF('en-US',{timeZone:TZ,hourCycle:'h23',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit'});
  var fmtName=new OrigDTF(LANG,{timeZone:TZ,hour:'numeric',timeZoneName:'long'});
  function pad2(n){return (n<10?'0':'')+n;}
  function utcMs(y,mo,d,h,mi,s,ms){var t=new Date(0);t.setUTCFullYear(y,mo-1,d);t.setUTCHours(h,mi,s,ms);return t.getTime();}
  function wallParts(timeMs){
    var parts=fmtWall.formatToParts(new Date(timeMs)),w={ms:((timeMs%1000)+1000)%1000};
    for(var i=0;i<parts.length;i++){var p=parts[i];
      if(p.type==='year')w.y=+p.value;else if(p.type==='month')w.mo=+p.value;
      else if(p.type==='day')w.d=+p.value;else if(p.type==='hour')w.h=(+p.value)%24;
      else if(p.type==='minute')w.mi=+p.value;else if(p.type==='second')w.s=+p.value;}
    return w;
  }
  function offsetMinAt(timeMs){ // env zone offset east of UTC, DST-aware
    var w=wallParts(timeMs);
    return Math.round((utcMs(w.y,w.mo,w.d,w.h,w.mi,w.s,0)-(timeMs-w.ms))/60000);
  }
  function wallToUtc(w){
    if(!isFinite(w.y+w.mo+w.d+w.h+w.mi+w.s+w.ms))return NaN;
    var guess=utcMs(w.y,w.mo,w.d,w.h,w.mi,w.s,w.ms);
    var off=offsetMinAt(guess),utc=guess-off*60000,off2=offsetMinAt(utc);
    if(off2!==off){
      var utc2=guess-off2*60000,w2=wallParts(utc2);
      var norm=new Date(guess);
      // DST fall-back: utc2 lands on the requested wall time, use it.
      // DST spring-forward gap: neither does; keep utc (shifts forward,
      // matching native Chrome).
      if(w2.y===norm.getUTCFullYear()&&w2.mo===norm.getUTCMonth()+1&&w2.d===norm.getUTCDate()
        &&w2.h===norm.getUTCHours()&&w2.mi===norm.getUTCMinutes()&&w2.s===norm.getUTCSeconds())utc=utc2;
    }
    return utc;
  }
  function tzName(timeMs){
    try{var parts=fmtName.formatToParts(new Date(timeMs));
      for(var i=0;i<parts.length;i++)if(parts[i].type==='timeZoneName')return parts[i].value;
    }catch(e){}
    return '';
  }
  function gmtStr(offMin){
    var sign=offMin<0?'-':'+',a=Math.abs(offMin);
    return 'GMT'+sign+pad2(Math.floor(a/60))+pad2(a%60);
  }
  var WD=['Sun','Mon','Tue','Wed','Thu','Fri','Sat'];
  var MN=['Jan','Feb','Mar','Apr','May','Jun','Jul','Aug','Sep','Oct','Nov','Dec'];
  function padYear(y){
    if(y>=0&&y<=9999)return ('000'+y).slice(-4);
    var a=Math.abs(y),s=('00000'+a).slice(-6);
    return (y<0?'-':'+')+s;
  }
  function dateParts(self){ // null for Invalid Date; throws for non-Date this
    var t=origGetTime.call(self);
    if(isNaN(t))return null;
    var w=wallParts(t);
    w.wd=new Date(utcMs(w.y,w.mo,w.d,0,0,0,0)).getUTCDay();
    w.off=offsetMinAt(t);w.t=t;
    return w;
  }
  function timeStr(w){
    var name=tzName(w.t);
    return pad2(w.h)+':'+pad2(w.mi)+':'+pad2(w.s)+' '+gmtStr(w.off)+(name?' ('+name+')':'');
  }
  // Intl.DateTimeFormat: default zone/locale = env, explicit values respected
  function DateTimeFormat(){
    var locales=arguments[0],options=arguments[1];
    if(locales===undefined)locales=LANG;
    if(options===undefined)options={timeZone:TZ};
    else if(options!==null){
      var opts=Object.assign({},options);
      if(opts.timeZone===undefined)opts.timeZone=TZ;
      options=opts;
    } // options===null: pass through so native throws as usual
    return new OrigDTF(locales,options);
  }
  DateTimeFormat.prototype=OrigDTF.prototype;
  try{Object.defineProperty(OrigDTF.prototype,'constructor',{value:DateTimeFormat,writable:true,configurable:true});}catch(e){}
  DateTimeFormat.supportedLocalesOf=mark(function supportedLocalesOf(){return OrigDTF.supportedLocalesOf.apply(OrigDTF,arguments);},'supportedLocalesOf');
  mark(DateTimeFormat,'DateTimeFormat');
  Intl.DateTimeFormat=DateTimeFormat;
  // Date local-time surface
  DP.getTimezoneOffset=mark(function getTimezoneOffset(){
    var t=origGetTime.call(this);
    return isNaN(t)?NaN:-offsetMinAt(t);
  },'getTimezoneOffset');
  DP.toString=mark(function toString(){
    var w=dateParts(this);if(!w)return 'Invalid Date';
    return WD[w.wd]+' '+MN[w.mo-1]+' '+pad2(w.d)+' '+padYear(w.y)+' '+timeStr(w);
  },'toString');
  DP.toDateString=mark(function toDateString(){
    var w=dateParts(this);if(!w)return 'Invalid Date';
    return WD[w.wd]+' '+MN[w.mo-1]+' '+pad2(w.d)+' '+padYear(w.y);
  },'toDateString');
  DP.toTimeString=mark(function toTimeString(){
    var w=dateParts(this);if(!w)return 'Invalid Date';
    return timeStr(w);
  },'toTimeString');
  function localeArgs(args){
    var locales=args[0],options=args[1];
    if(locales===undefined)locales=LANG;
    if(options===undefined)options={timeZone:TZ};
    else if(options!==null){
      var opts=Object.assign({},options);
      if(opts.timeZone===undefined)opts.timeZone=TZ;
      options=opts;
    }
    return [locales,options];
  }
  var origTLS=DP.toLocaleString,origTLDS=DP.toLocaleDateString,origTLTS=DP.toLocaleTimeString;
  DP.toLocaleString=mark(function toLocaleString(){var a=localeArgs(arguments);return origTLS.call(this,a[0],a[1]);},'toLocaleString');
  DP.toLocaleDateString=mark(function toLocaleDateString(){var a=localeArgs(arguments);return origTLDS.call(this,a[0],a[1]);},'toLocaleDateString');
  DP.toLocaleTimeString=mark(function toLocaleTimeString(){var a=localeArgs(arguments);return origTLTS.call(this,a[0],a[1]);},'toLocaleTimeString');
  // local getters
  function getter(field){
    return function(){
      var t=origGetTime.call(this);
      if(isNaN(t))return NaN;
      var w=wallParts(t);
      if(field==='wd')return new Date(utcMs(w.y,w.mo,w.d,0,0,0,0)).getUTCDay();
      if(field==='mo')return w.mo-1;
      if(field==='yr')return w.y-1900;
      return w[field];
    };
  }
  var getters={getFullYear:'y',getYear:'yr',getMonth:'mo',getDate:'d',getDay:'wd',getHours:'h',getMinutes:'mi',getSeconds:'s'};
  for(var gname in getters){
    var gfn=getter(getters[gname]);
    try{Object.defineProperty(gfn,'name',{value:gname});}catch(e){}
    DP[gname]=mark(gfn,gname);
  }
  // local setters (interpret wall time in env zone)
  function applySet(self,mutate,revive){
    var t=origGetTime.call(self);
    if(isNaN(t)&&!revive)return NaN;
    // revive (setFullYear/setYear on Invalid Date): native spec bases the
    // fields on the UTC epoch, then interprets them as local wall time.
    var w=isNaN(t)?{y:1970,mo:1,d:1,h:0,mi:0,s:0,ms:0}:wallParts(t);
    mutate(w);
    return origSetTime.call(self,wallToUtc(w));
  }
  DP.setMilliseconds=mark(function setMilliseconds(ms){var a=arguments;return applySet(this,function(w){w.ms=+a[0];});},'setMilliseconds');
  DP.setSeconds=mark(function setSeconds(s,ms){var a=arguments;return applySet(this,function(w){w.s=+a[0];if(a.length>1)w.ms=+a[1];});},'setSeconds');
  DP.setMinutes=mark(function setMinutes(mi,s,ms){var a=arguments;return applySet(this,function(w){w.mi=+a[0];if(a.length>1)w.s=+a[1];if(a.length>2)w.ms=+a[2];});},'setMinutes');
  DP.setHours=mark(function setHours(h,mi,s,ms){var a=arguments;return applySet(this,function(w){w.h=+a[0];if(a.length>1)w.mi=+a[1];if(a.length>2)w.s=+a[2];if(a.length>3)w.ms=+a[3];});},'setHours');
  DP.setDate=mark(function setDate(d){var a=arguments;return applySet(this,function(w){w.d=+a[0];});},'setDate');
  DP.setMonth=mark(function setMonth(mo,d){var a=arguments;return applySet(this,function(w){w.mo=+a[0]+1;if(a.length>1)w.d=+a[1];});},'setMonth');
  DP.setFullYear=mark(function setFullYear(y,mo,d){var a=arguments;return applySet(this,function(w){w.y=+a[0];if(a.length>1)w.mo=+a[1]+1;if(a.length>2)w.d=+a[2];},true);},'setFullYear');
  DP.setYear=mark(function setYear(y){var a=arguments;return applySet(this,function(w){var v=+a[0];w.y=(v>=0&&v<=99)?1900+v:v;},true);},'setYear');
  })();}catch(e){}

  // ---- Canvas 噪声（同一种子每次结果一致，不同环境结果不同）----
  // 与安卓端 FingerprintScript 相同的 hash32 噪声算法：同种子同结果
  const hash32 = (seed, n) => {
    n = (n ^ seed) >>> 0;
    n = Math.imul(n ^ (n >>> 16), 2246822519);
    n = Math.imul(n ^ (n >>> 13), 3266489917);
    return (n ^ (n >>> 16)) >>> 0;
  };
  const perturb = (data, seed) => {
    const step = Math.max(1, Math.floor(data.length / 4096)) * 4;
    for (let i = 0; i + 2 < data.length; i += step) {
      const h = hash32(seed, i);
      data[i] = (data[i] + (h % 3) - 1) & 255;
      data[i + 1] = (data[i + 1] + ((h >>> 3) % 3) - 1) & 255;
      data[i + 2] = (data[i + 2] + ((h >>> 6) % 3) - 1) & 255;
    }
  };
  const origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
  CanvasRenderingContext2D.prototype.getImageData = function (...args) {
    const result = origGetImageData.apply(this, args);
    try { perturb(result.data, CFG.canvas_noise); } catch (e) {}
    return result;
  };
  const origToDataURL = HTMLCanvasElement.prototype.toDataURL;
  HTMLCanvasElement.prototype.toDataURL = function (...args) {
    try {
      const ctx = this.getContext('2d');
      if (ctx && this.width > 0 && this.height > 0 &&
          this.width <= 4000 && this.height <= 4000) {
        const original = origGetImageData.call(ctx, 0, 0, this.width, this.height);
        const copy = new ImageData(new Uint8ClampedArray(original.data),
          original.width, original.height);
        perturb(copy.data, CFG.canvas_noise);
        ctx.putImageData(copy, 0, 0);
        const url = origToDataURL.apply(this, args);
        ctx.putImageData(original, 0, 0);
        return url;
      }
    } catch (e) {}
    return origToDataURL.apply(this, args);
  };

  // ---- WebGL 显卡 ----
  const patchWebGL = (proto) => {
    if (!proto) return;
    const orig = proto.getParameter;
    proto.getParameter = function (param) {
      if (param === 37445) return CFG.webgl_vendor;    // UNMASKED_VENDOR_WEBGL
      if (param === 37446) return CFG.webgl_renderer;  // UNMASKED_RENDERER_WEBGL
      return orig.call(this, param);
    };
  };
  patchWebGL(window.WebGLRenderingContext && WebGLRenderingContext.prototype);
  patchWebGL(window.WebGL2RenderingContext && WebGL2RenderingContext.prototype);

  // ---- Audio 噪声 ----
  const seenBuffers = new WeakSet();
  if (window.AudioBuffer) {
    const origGetChannelData = AudioBuffer.prototype.getChannelData;
    AudioBuffer.prototype.getChannelData = function (channel) {
      const data = origGetChannelData.call(this, channel);
      if (!seenBuffers.has(this)) {
        seenBuffers.add(this);
        for (let i = 0; i < data.length; i += 500) {
          data[i] += ((hash32(CFG.audio_noise, i) % 100) / 100 - 0.5) * 1e-7;
        }
      }
      return data;
    };
  }

  // ---- permissions 一致性（常见检测点）----
  if (navigator.permissions && navigator.permissions.query) {
    const origQuery = navigator.permissions.query.bind(navigator.permissions);
    navigator.permissions.query = (params) => {
      if (params && params.name === 'notifications' && window.Notification) {
        return Promise.resolve({ state: Notification.permission, onchange: null });
      }
      return origQuery(params);
    };
  }
})();
"""

BACKGROUND_JS = r"""
const PROXY = __PROXY_JSON__;
const PENDING_COOKIES = __COOKIES_JSON__;
// 同步导入的 Cookie 在浏览器启动时写入（安卓端按域名收集的 name=value）
if (PENDING_COOKIES && PENDING_COOKIES.length) {
  for (const item of PENDING_COOKIES) {
    for (const pair of String(item.cookie || '').split(';')) {
      const eq = pair.indexOf('=');
      if (eq <= 0) continue;
      const name = pair.slice(0, eq).trim();
      const value = pair.slice(eq + 1).trim();
      if (!name) continue;
      try {
        chrome.cookies.set({
          url: item.url, name, value, path: '/',
          secure: String(item.url).startsWith('https://'),
        });
      } catch (e) {}
    }
  }
}
if (PROXY) {
  chrome.proxy.settings.set({
    value: {
      mode: 'fixed_servers',
      rules: {
        singleProxy: { scheme: PROXY.scheme, host: PROXY.host, port: PROXY.port },
        bypassList: ['localhost', '127.0.0.1'],
      },
    },
    scope: 'regular',
  });
  if (PROXY.username) {
    // 只有 http/https 代理支持这种账号密码认证；socks5 带密码 Chrome 不支持，
    // 那种代理请先用本地转发工具转成 http，或换 http 代理。
    chrome.webRequest.onAuthRequired.addListener(
      () => ({ authCredentials: { username: PROXY.username, password: PROXY.password } }),
      { urls: ['<all_urls>'] },
      ['blocking']
    );
  }
}
"""


def build_extension(store, profile, use_extension_proxy=True):
    ext_dir = store.extension_dir(profile)
    ext_dir.mkdir(parents=True, exist_ok=True)
    fp = profile["fingerprint"]
    manifest = {
        "manifest_version": 3,
        "name": f"Profile {profile['name']}",
        "version": "1.0",
        "permissions": ["proxy", "webRequest", "webRequestAuthProvider", "cookies"],
        "host_permissions": ["<all_urls>"],
        "background": {"service_worker": "background.js"},
        "content_scripts": [{
            "matches": ["<all_urls>"],
            "js": ["content.js"],
            "run_at": "document_start",
            "all_frames": True,
            "world": "MAIN",
        }],
    }
    (ext_dir / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    (ext_dir / "content.js").write_text(
        CONTENT_JS.replace("__CONFIG_JSON__", json.dumps(fp)), encoding="utf-8")
    proxy_for_ext = profile.get("proxy") if use_extension_proxy else None
    (ext_dir / "background.js").write_text(
        BACKGROUND_JS.replace("__PROXY_JSON__", json.dumps(proxy_for_ext))
        .replace("__COOKIES_JSON__",
                 json.dumps(profile.get("pending_cookies") or [])),
        encoding="utf-8")
    return ext_dir


# ---------------------------------------------------------------------------
# 浏览器探测与启动
# ---------------------------------------------------------------------------
def browser_candidates(system=None, environ=None):
    """Chrome/Edge/Brave/Chromium 候选路径（纯函数，可单测 Win/Mac 分支）。"""
    system = system or sys.platform
    environ = os.environ if environ is None else environ
    candidates = []
    if system.startswith("win"):
        roots = [environ.get("ProgramFiles", r"C:\Program Files"),
                 environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)"),
                 environ.get("LocalAppData", "")]
        for root in roots:
            if not root:
                continue
            candidates += [
                rf"{root}\Google\Chrome\Application\chrome.exe",
                rf"{root}\Microsoft\Edge\Application\msedge.exe",
                rf"{root}\BraveSoftware\Brave-Browser\Application\brave.exe",
                rf"{root}\Chromium\Application\chrome.exe",
            ]
    elif system == "darwin":
        candidates = [
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
            "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
            "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser",
            "/Applications/Chromium.app/Contents/MacOS/Chromium",
            str(Path.home() / "Applications/Google Chrome.app/Contents/MacOS/Google Chrome"),
        ]
    else:
        for name in ("google-chrome", "google-chrome-stable", "chromium",
                     "chromium-browser", "brave-browser", "microsoft-edge"):
            found = shutil.which(name)
            if found:
                candidates.append(found)
    return candidates


def find_browser(explicit=None):
    if explicit:
        if Path(explicit).exists():
            return explicit
        raise ValueError(f"指定的浏览器不存在: {explicit}")
    env = os.environ.get("FP_BROWSER_PATH")
    if env and Path(env).exists():
        return env
    for c in browser_candidates():
        if c and Path(c).exists():
            return c
    return None


def detect_browser_version(browser_path=None, system=None):
    """检测本机 Chrome/Edge/Brave/Chromium 的真实版本，如 '143.0.7499.34'。

    新建/换指纹时把模板 Chrome 版本对齐到它：Sec-CH-UA 请求头带的是
    真机版本且改不了，模板差太远会被 BrowserScan 等标红。
    检测不到返回 None（调用方回退 DEFAULT_CHROME_MAJOR）。
    """
    system = system or sys.platform
    try:
        path = find_browser(browser_path)
    except ValueError:
        return None
    if not path:
        return None
    p = Path(path)
    # macOS: .app/Contents/Info.plist
    if ".app/" in str(p) or str(p).endswith(".app"):
        try:
            import plistlib
            app_dir = Path(str(p).split(".app/")[0] + ".app")
            with open(app_dir / "Contents" / "Info.plist", "rb") as f:
                v = plistlib.load(f).get("CFBundleShortVersionString", "")
            if is_valid_chrome_version(v):
                return v.strip()
        except Exception:
            pass
    # Windows: Application 目录下有版本号子目录（如 143.0.7499.34）
    if system.startswith("win"):
        try:
            versions = [d.name for d in p.parent.iterdir()
                        if d.is_dir() and is_valid_chrome_version(d.name)]
            if versions:
                return max(versions,
                           key=lambda v: [int(x) for x in v.split(".")])
        except Exception:
            pass
        return None  # Windows 上 --version 不可靠且可能拉起浏览器，不试
    # Linux 等: --version 输出 'Google Chrome 143.0.7499.34'
    try:
        out = subprocess.run([str(p), "--version"], capture_output=True,
                             text=True, timeout=5).stdout
        m = re.search(r"(\d{2,3}(?:\.\d+){3})", out)
        if m and is_valid_chrome_version(m.group(1)):
            return m.group(1)
    except Exception:
        pass
    return None


def align_profile_chrome(profile, version=None, browser_path=None):
    """把已有环境的 Chrome 版本对齐到本机浏览器（或指定 version）。

    机型/系统/种子不变，只换 chrome_version + UA 里的 Chrome/x +
    chrome_major。返回 (旧大版本, 新版本)；检测不到版本抛 ValueError。
    """
    version = version or detect_browser_version(browser_path)
    if not version or not is_valid_chrome_version(version):
        raise ValueError("未能检测到本机浏览器版本，请在自定义环境信息里"
                         "手动填 Chrome 版本")
    old_major = profile["fingerprint"].get("chrome_major")
    apply_custom_identity(profile, {"chrome_version": version.strip()})
    return old_major, version.strip()


CHECK_URLS = {
    "ippure": "https://ippure.com/",
    "browserleaks": "https://browserleaks.com/canvas",
    "whoer": "https://whoer.net/",
}


def launch_command(store, profile, browser_path=None, url=None, local_socks_port=None,
                   debug_port=None):
    browser = find_browser(browser_path)
    if not browser:
        raise ValueError(
            "没找到 Chrome / Edge / Brave / Chromium。请先安装 Chrome，"
            "或在界面里手动指定浏览器路径（chrome.exe 的位置）。")
    ext_dir = build_extension(store, profile,
                              use_extension_proxy=local_socks_port is None)
    fp = profile["fingerprint"]
    profile_dir = store.profile_dir(profile)
    profile_dir.mkdir(parents=True, exist_ok=True)
    args = [
        browser,
        f"--user-data-dir={profile_dir}",
        f"--load-extension={ext_dir}",
        f"--disable-extensions-except={ext_dir}",
        "--no-first-run",
        "--no-default-browser-check",
        "--disable-blink-features=AutomationControlled",
        # WebRTC 只走代理，防止真实 IP 从 UDP 漏出去
        "--force-webrtc-ip-handling-policy=disable_non_proxied_udp",
        "--enforce-webrtc-ip-permission-check",
        f"--lang={fp['language']}",
        f"--window-size={fp['screen_width']},{fp['screen_height']}",
        f"--user-agent={fp['user_agent']}",
    ]
    proxy = profile.get("proxy")
    if local_socks_port:
        # 节点/带认证代理经本地 sing-box 出口，浏览器只连 127.0.0.1
        args.append(f"--proxy-server=socks5://127.0.0.1:{local_socks_port}")
    elif proxy:
        scheme = "socks5" if proxy["scheme"].startswith("socks") else "http"
        args.append(f"--proxy-server={scheme}://{proxy['host']}:{proxy['port']}")
    if debug_port:
        # CDP 本地调试端口（额度自动获取/审批检测/广播填充用，只绑本机）
        args.append(f"--remote-debugging-port={debug_port}")
        args.append("--remote-debugging-address=127.0.0.1")
    target = (url or profile.get("start_url") or profile.get("home_url")
              or "about:blank")
    args.append(target)
    env = dict(os.environ)
    env["TZ"] = fp["timezone"]
    env["LANG"] = fp["language"].replace("-", "_") + ".UTF-8"
    return args, env


_live_cores = []  # 保持 sing-box 进程引用，浏览器关闭后由 watcher 停掉


def needs_singbox(profile):
    """节点链接、HTTPS 代理、带账号密码的 SOCKS5 都需要 sing-box 转发
    （Chrome 本身不支持 socks5 认证，https 代理也走核心最稳）。"""
    if profile.get("proxy_node"):
        return True
    proxy = profile.get("proxy")
    if not proxy:
        return False
    if proxy["scheme"] == "https":
        return True
    if proxy["scheme"].startswith("socks") and proxy.get("username"):
        return True
    return False


def outbound_for_profile(profile):
    if profile.get("proxy_node"):
        link = profile["proxy_node"].strip()
        if link.startswith("{"):
            return nodeparse.parse_singbox_json(link)
        return nodeparse.parse_link(link)
    proxy = profile["proxy"]
    return nodeparse.parse_link(proxy_to_text(proxy))


def launch(store, profile, browser_path=None, url=None, debug_port=None):
    core = None
    local_port = None
    if needs_singbox(profile):
        core_path = singboxcore.find_core()
        if not core_path:
            raise ValueError(
                "这个环境需要 sing-box 核心转发节点，但电脑上还没装。"
                "点界面上的「下载 sing-box 核心」，或命令行运行 "
                "python app.py download-core（从 SagerNet 官方 GitHub 下载并校验）。")
        local_port = singboxcore.pick_free_port()
        config = nodeparse.build_config(outbound_for_profile(profile), local_port)
        core = singboxcore.SingBoxProcess(
            core_path, config, store.profile_dir(profile) / "sing-box")
        core.start()  # 失败直接报错，绝不退回直连泄露真实 IP
        _live_cores.append(core)
    try:
        args, env = launch_command(store, profile, browser_path, url,
                                   local_socks_port=local_port,
                                   debug_port=debug_port)
    except Exception:
        if core:
            core.stop()
        raise
    kwargs = {"env": env, "stdout": subprocess.DEVNULL,
              "stderr": subprocess.DEVNULL}
    if sys.platform.startswith("win"):
        kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
    else:
        kwargs["start_new_session"] = True
    proc = subprocess.Popen(args, **kwargs)
    if core:
        def _watch():
            proc.wait()
            core.stop()
            if core in _live_cores:
                _live_cores.remove(core)
        threading.Thread(target=_watch, daemon=True).start()
    profile["updated_at"] = syncformat.now_ms()
    profile["last_active_at"] = syncformat.now_ms()
    store.save()
    return args


def preset_home_url(platform_tag, current_home_url):
    """选平台预设时应自动填的主页：当前为空或仍是某预设值才套用，
    用户手改过的自定义主页不覆盖（返回 None 表示不改）。"""
    preset = PLATFORM_PRESETS.get((platform_tag or "").strip())
    if not preset:
        return None
    current = (current_home_url or "").strip()
    if not current or current in PLATFORM_PRESETS.values():
        return preset
    return None


def profile_summary(profile):
    fp = profile["fingerprint"]
    region = REGION_BY_ID.get(fp["region"], {})
    tag = (profile.get("platform_tag") or "").strip()
    account_line = f"  平台: {tag or '（未设置）'}"
    if profile.get("pinned"):
        account_line += "  📌置顶"
    if (profile.get("approval_pending_at") or 0) > 0:
        account_line += (f"  ⏳待审批（自 {fmt_ms(profile['approval_pending_at'])}，"
                         "请手动处理）")
    if profile.get("home_url"):
        account_line += f"  主页: {profile['home_url']}"
    last_active = fmt_ms(profile.get("last_active_at"))
    if last_active:
        account_line += f"  最近活跃: {last_active}"
    quota_line = ""
    if show_quota(profile):
        quota_line = f"  {quota_summary(profile)}"
        if profile.get("quota_note"):
            quota_line += f"（{profile['quota_note']}）"
        quota_line += "\n"
    return (
        f"{profile['name']}  [{profile['id']}]\n"
        f"{account_line}\n"
        f"{quota_line}"
        f"  地区: {region.get('label', fp['region'])}  语言: {fp['language']}  "
        f"时区: {fp['timezone']}\n"
        f"  系统: {fp['ua_platform']}  Chrome {fp['chrome_major']}  "
        f"屏幕: {fp['screen_width']}x{fp['screen_height']}  "
        f"CPU: {fp['hardware_concurrency']}核  内存: {fp['device_memory']}GB\n"
        f"  显卡: {fp['webgl_renderer']}\n"
        f"  代理: {proxy_display(profile)}\n"
        f"  起始页: {profile.get('start_url') or profile.get('home_url') or '（空白页）'}"
    )


# ---------------------------------------------------------------------------
# 账号同步（v0.5.1，自建 Cloudflare Worker，见 cloudsync.py）
# ---------------------------------------------------------------------------
def cloud_config_from_args(store, args):
    """合并已保存配置与命令行 --url/--id/--password（命令行优先）。
    传了任一参数且没加 --no-save 时保存回配置（密码加密落盘）。"""
    cfg = cloudsync.load_config(store.root)
    given = False
    if getattr(args, "url", None):
        cfg["worker_url"] = args.url.strip()
        given = True
    if getattr(args, "id", None):
        cfg["sync_id"] = args.id.strip()
        given = True
    if getattr(args, "password", None):
        cfg["password"] = args.password
        given = True
    if getattr(args, "auto", None) is not None:
        cfg["auto"] = bool(args.auto)
        given = True
    if given and not getattr(args, "no_save", False):
        cloudsync.save_config(store.root, cfg)
    return cfg


def cloud_require_config(cfg):
    if not cfg.get("worker_url"):
        raise ValueError("还没配置 Worker 地址：加 --url https://你的Worker域名，"
                         "或先在图形界面「账号同步」里填好保存")
    if not cloudsync.is_valid_sync_id(cfg.get("sync_id")):
        raise ValueError("还没配置同步 ID（8–64 位字母/数字/_/-）：加 --id，"
                         "或先在图形界面「账号同步」里生成保存")
    if not cfg.get("password"):
        raise ValueError("还没配置同步密码：加 --password，"
                         "或先在图形界面「账号同步」里填好保存")


def cloud_record_result(store, cfg, status_text, remote_updated_at=0):
    cfg["last_sync_at"] = syncformat.now_ms()
    cfg["last_sync_status"] = status_text
    if remote_updated_at:
        cfg["last_remote_updated_at"] = remote_updated_at
    cloudsync.save_config(store.root, cfg)


# ---------------------------------------------------------------------------
# 命令行（不带参数运行则打开图形界面）
# ---------------------------------------------------------------------------
def cli(argv):
    parser = argparse.ArgumentParser(
        description=f"千面 Persona（电脑版 v{APP_VERSION}）")
    parser.add_argument("--data-dir", help="数据目录，默认 ./data")
    parser.add_argument("--browser-path", help="Chrome/Edge 的可执行文件路径")
    parser.add_argument("--tk", action="store_true",
                        help="使用旧版 Tk 界面（默认新版卡片式 Web UI）")
    sub = parser.add_subparsers(dest="cmd")
    sub.add_parser("list", help="列出所有环境")
    c = sub.add_parser("create", help="新建环境")
    c.add_argument("name")
    c.add_argument("--region", default="us-east",
                   choices=[r["id"] for r in REGIONS])
    c.add_argument("--os", default="windows", choices=["windows", "macos"])
    c.add_argument("--proxy", default="",
                   help="http://user:pass@host:port / socks5://host:port / vless:// 等节点链接")
    c.add_argument("--url", default="", help="启动时打开的网址，如注册页")
    c.add_argument("--chrome-major", type=int, default=None,
                   help="不填则自动检测本机浏览器版本并对齐")
    c.add_argument("--platform", default=DEFAULT_PLATFORM,
                   help="平台标签：Muse / Gemini / ChatGPT 或自定义（默认 Muse）")
    c.add_argument("--home-url", default=None,
                   help="账号主页 URL（不填按平台预设自动填）")
    c.add_argument("--pinned", action="store_true", help="置顶该账号")
    c.add_argument("--timezone", default="",
                   help="创建时定型时区（IANA 名，可空=按地区预设）")
    c.add_argument("--language", default="",
                   help="创建时定型语言（如 ja-JP，可空=按地区预设）")
    c.add_argument("--group", default="", help="自定义分组（自由输入）")
    c.add_argument("--note", default="", help="备注")
    ic = sub.add_parser("import-cookies",
                        help="导入 Cookie（头字符串或 EditThisCookie JSON）")
    ic.add_argument("profile")
    ic.add_argument("--domain", default="",
                    help="域名（可空，默认平台域名）")
    ic.add_argument("--file", default="",
                    help="从文件读 Cookie 内容（不填则从标准输入读）")
    for name in ("show", "delete"):
        p = sub.add_parser(name)
        p.add_argument("profile")
    ln = sub.add_parser("launch", help="启动环境")
    ln.add_argument("profile")
    ln.add_argument("--url", default="")
    ln.add_argument("--check", choices=list(CHECK_URLS),
                    help="启动后打开检测页: ippure / browserleaks / whoer")
    ln.add_argument("--dry-run", action="store_true",
                    help="只打印启动命令，不真的打开浏览器")
    ex = sub.add_parser("export", help="导出同步文件（与安卓端共用格式）")
    ex.add_argument("--out", required=True, help="输出 .fbrowser 文件路径")
    ex.add_argument("--password", default="", help="加密密码（推荐）")
    ex.add_argument("--plain", action="store_true", help="明文导出（不推荐）")
    ex.add_argument("--profile", default="", help="只导出某个环境（默认全部）")
    im = sub.add_parser("import", help="导入同步文件")
    im.add_argument("file")
    im.add_argument("--password", default="")
    im.add_argument("--policy", default="keep",
                    choices=["keep", "overwrite", "copy"],
                    help="冲突策略: keep 保留本机 / overwrite 覆盖 / copy 另存副本")
    cu = sub.add_parser("custom", help="自定义环境信息（时区/语言/机型/高级项）")
    cu.add_argument("profile")
    cu.add_argument("--region", choices=[r["id"] for r in REGIONS],
                    help="地区预设：时区+语言成套套用")
    cu.add_argument("--timezone", help="IANA 时区名，如 Asia/Tokyo")
    cu.add_argument("--language", help="语言，如 ja-JP")
    cu.add_argument("--languages", help="语言列表，逗号分隔（不填按语言自动生成）")
    cu.add_argument("--device", help="机型模板：下标或机型名，如 0 或 'Pixel 8'")
    cu.add_argument("--brand", help="品牌")
    cu.add_argument("--model", help="机型")
    cu.add_argument("--android-version", help="安卓版本，如 15（建议与手机真机安卓版本一致，旧版本配新 Chrome 易被风控）")
    cu.add_argument("--chrome-version", help="Chrome 版本")
    cu.add_argument("--ua", help="User-Agent（留空按机型自动生成）")
    cu.add_argument("--screen", help="屏幕宽x高，如 412x915")
    cu.add_argument("--dpr", type=float, help="DPR")
    cu.add_argument("--cores", type=int, help="CPU 核数")
    cu.add_argument("--memory", type=float, help="内存 deviceMemory GB")
    cu.add_argument("--webgl-vendor", help="WebGL vendor")
    cu.add_argument("--webgl-renderer", help="WebGL renderer")
    cu.add_argument("--seed", help="指纹种子（整数）")
    cu.add_argument("--align-chrome", action="store_true",
                    help="把 Chrome 版本一键对齐到本机浏览器真实版本")
    cu.add_argument("--platform", help="平台标签：Muse / Gemini / ChatGPT 或自定义")
    cu.add_argument("--home-url", help="账号主页 URL")
    cu.add_argument("--pinned", action="store_true", default=None,
                    help="置顶该账号")
    cu.add_argument("--no-pinned", action="store_false", dest="pinned",
                    help="取消置顶")
    qu = sub.add_parser("quota", help="查看/设置某账号额度（不带设置项则只查看）")
    qu.add_argument("profile", nargs="?", default="",
                    help="环境名/id；省略则汇总全部账号额度")
    qu.add_argument("--remaining", help="剩余（数字，空字符串清除）")
    qu.add_argument("--used", help="已用")
    qu.add_argument("--total", help="总额")
    qu.add_argument("--unit", help="单位，如 %% / tokens")
    qu.add_argument("--reset-at", help="重置时间，如 '2027-01-01 09:00'（空清除）")
    qu.add_argument("--note", help="额度备注")
    qu.add_argument("--url", help="额度页 URL（提取规则，安卓端执行抓取）")
    qu.add_argument("--selector", help="额度提取 CSS 选择器（需登录后核对）")
    qu.add_argument("--regex", help="额度提取正则（需登录后核对）")
    qu.add_argument("--threshold", help="将耗尽阈值：剩余 <= 该值标红提醒")
    gr = sub.add_parser("groups", help="列出群组（成员可跨平台）")
    gr.add_argument("--history", default="",
                    help="打印某群组本地消息历史（群名）")
    for name, help_text in [
            ("sync-push", "账号同步：加密上传全部环境+群组到自建 Worker"),
            ("sync-pull", "账号同步：从 Worker 下载解密并按 UUID+updatedAt 合并"),
            ("sync-status", "账号同步：查看配置、Worker 健康与远端状态")]:
        sp = sub.add_parser(name, help=help_text)
        sp.add_argument("--url", default="",
                        help="Worker 地址，如 https://xxx.workers.dev"
                             "（不填读已保存配置；填了会保存）")
        sp.add_argument("--id", default="",
                        help="同步 ID（8–64 位字母/数字/_/-，各端相同）")
        sp.add_argument("--password", default="",
                        help="同步密码（各端相同，加密保存到本地配置）")
        sp.add_argument("--auto", action="store_true", default=None,
                        help="开启自动同步（图形界面启动拉取、变更后推送）")
        sp.add_argument("--no-auto", action="store_false", dest="auto",
                        help="关闭自动同步")
        sp.add_argument("--no-save", action="store_true",
                        help="本次参数不保存到本地配置")
    sub.add_parser("download-core", help="下载官方 sing-box 核心（节点转发用）")
    args = parser.parse_args(argv)

    if not args.cmd:
        if args.tk:
            return run_gui_tk(args.data_dir, args.browser_path)
        return run_gui(args.data_dir, args.browser_path)

    store = Store(args.data_dir)
    try:
        if args.cmd == "list":
            if not store.profiles:
                print("还没有环境。用 create 新建，或直接运行程序打开图形界面。")
            for p in store.profiles:
                print(profile_summary(p))
        elif args.cmd == "create":
            p = store.create(args.name, args.region, args.os, args.proxy,
                             args.url, args.chrome_major,
                             browser_path=args.browser_path,
                             platform_tag=args.platform,
                             home_url=args.home_url, pinned=args.pinned,
                             timezone=args.timezone, language=args.language,
                             group=args.group, notes=args.note)
            build_extension(store, p)
            print("已创建:\n" + profile_summary(p))
        elif args.cmd == "import-cookies":
            p = store.get(args.profile)
            if not p:
                raise ValueError(f"找不到环境: {args.profile}")
            text = (Path(args.file).read_text(encoding="utf-8")
                    if args.file else sys.stdin.read())
            from urllib.parse import urlparse
            domain = args.domain or (
                urlparse(p.get("home_url") or "").hostname or "")
            pending = parse_cookie_import(text, domain)
            urls = {item["url"] for item in pending}
            p["pending_cookies"] = [
                i for i in (p.get("pending_cookies") or [])
                if i.get("url") not in urls] + pending
            p["updated_at"] = syncformat.now_ms()
            store.save()
            build_extension(store, p)
            count = sum(len(i["cookie"].split(";")) for i in pending)
            print(f"已导入 {count} 条 Cookie 到「{p['name']}」，"
                  "启动该环境即登录态。")
        elif args.cmd == "show":
            p = store.get(args.profile)
            if not p:
                raise ValueError(f"找不到环境: {args.profile}")
            print(profile_summary(p))
        elif args.cmd == "delete":
            p = store.delete(args.profile)
            print(f"已删除环境「{p['name']}」及其浏览器数据。")
        elif args.cmd == "launch":
            p = store.get(args.profile)
            if not p:
                raise ValueError(f"找不到环境: {args.profile}")
            url = CHECK_URLS[args.check] if args.check else (args.url or None)
            if args.dry_run:
                cmd, env = launch_command(store, p, args.browser_path, url)
                print(json.dumps({"command": cmd, "TZ": env["TZ"]},
                                 ensure_ascii=False, indent=2))
            else:
                launch(store, p, args.browser_path, url)
                print(f"已启动环境「{p['name']}」。")
        elif args.cmd == "export":
            profiles = store.profiles
            if args.profile:
                p = store.get(args.profile)
                if not p:
                    raise ValueError(f"找不到环境: {args.profile}")
                profiles = [p]
            if not profiles:
                raise ValueError("没有可导出的环境")
            plain = syncformat.build_export(
                profiles, include_cookies=True, groups=store.groups,
                proxy_pool=store.proxy_pool)
            if args.plain:
                print("警告：明文导出包含节点凭据，请妥善保管文件。", file=sys.stderr)
                text = plain
            else:
                if not args.password:
                    raise ValueError("请用 --password 设置加密密码，或加 --plain 明文导出")
                text = syncformat.encrypt_text(plain, args.password)
            Path(args.out).write_text(text, encoding="utf-8")
            store.save()  # 保存可能新生成的 uuid
            print(f"已导出 {len(profiles)} 个环境、{len(store.groups)} 个群组、"
                  f"代理池 {len(store.proxy_pool['nodes'])} 个节点到 {args.out}")
        elif args.cmd == "import":
            text = Path(args.file).read_text(encoding="utf-8")
            if syncformat.is_encrypted(text):
                if not args.password:
                    raise ValueError("文件已加密，请用 --password 提供密码")
                text = syncformat.decrypt_text(text, args.password)
            envs = syncformat.parse_export(text)
            pv = syncformat.preview(store.profiles, envs)
            print(f"文件含 {pv['total']} 个环境：新增 {pv['new']}，冲突 {pv['conflict']}"
                  f"（导入较新 {pv['import_newer']}），策略={args.policy}")
            merged, stats = syncformat.merge(store.profiles, envs, args.policy)
            store.profiles = merged
            store.save()
            incoming_groups = syncformat.parse_groups(text)
            group_stats = {"added": 0, "updated": 0, "kept": 0,
                           "messages_added": 0}
            if incoming_groups:
                store.groups, group_stats = syncformat.merge_groups(
                    store.groups, incoming_groups)
                store.save_groups()
            # 代理池合并按 id、updatedAt 新者胜（旧文件无此键为空池）
            store.proxy_pool, pool_stats = syncformat.merge_proxy_pool(
                store.proxy_pool, syncformat.parse_proxy_pool(text))
            store.save_proxy_pool()
            for p in merged:
                build_extension(store, p)
            print(f"导入完成：新增 {stats['added']}，覆盖 {stats['overwritten']}，"
                  f"保留本机 {stats['kept']}，副本 {stats['copied']}；"
                  f"群组新增 {group_stats['added']}，更新 {group_stats['updated']}，"
                  f"保留 {group_stats['kept']}，新消息 {group_stats['messages_added']}；"
                  f"代理池节点新增 {pool_stats['nodes']['added']}，"
                  f"更新 {pool_stats['nodes']['updated']}")
        elif args.cmd == "custom":
            p = store.get(args.profile)
            if not p:
                raise ValueError(f"找不到环境: {args.profile}")
            fp = p["fingerprint"]
            if args.region:
                apply_region_preset(fp, args.region)
            if args.device is not None:
                idx = None
                if str(args.device).isdigit():
                    idx = int(args.device)
                else:
                    for i, d in enumerate(DEVICE_TEMPLATES):
                        if args.device in (d["model"], f"{d['brand']} {d['model']}"):
                            idx = i
                            break
                if idx is None:
                    raise ValueError("机型模板不存在，可选: "
                                     + " / ".join(device_template_labels()))
                apply_device_template(fp, idx)
            updates = {}
            for key, val in [
                    ("timezone", args.timezone), ("language", args.language),
                    ("languages", args.languages), ("brand", args.brand),
                    ("model", args.model),
                    ("android_version", args.android_version),
                    ("chrome_version", args.chrome_version),
                    ("user_agent", args.ua), ("dpr", args.dpr),
                    ("hardware_concurrency", args.cores),
                    ("device_memory", args.memory),
                    ("webgl_vendor", args.webgl_vendor),
                    ("webgl_renderer", args.webgl_renderer),
                    ("seed", args.seed)]:
                if val is not None:
                    updates[key] = val
            if args.screen:
                m = re.fullmatch(r"(\d+)x(\d+)", args.screen.strip())
                if not m:
                    raise ValueError("屏幕格式不对，应为 412x915")
                updates["screen_width"] = int(m.group(1))
                updates["screen_height"] = int(m.group(2))
            if args.align_chrome:
                ver = detect_browser_version(args.browser_path)
                if not ver:
                    raise ValueError("未能检测到本机浏览器版本，"
                                     "请用 --chrome-version 手动指定")
                updates.setdefault("chrome_version", ver)
            account_changed = (args.platform is not None
                               or args.home_url is not None
                               or args.pinned is not None)
            if args.platform is not None:
                p["platform_tag"] = args.platform.strip()
                if args.home_url is None:
                    preset = preset_home_url(p["platform_tag"],
                                             p.get("home_url"))
                    if preset:
                        p["home_url"] = preset
                preset_q = preset_quota_url(p["platform_tag"],
                                            p.get("quota_url"))
                if preset_q is not None:
                    p["quota_url"] = preset_q
            if args.home_url is not None:
                p["home_url"] = args.home_url.strip()
            if args.pinned is not None:
                p["pinned"] = bool(args.pinned)
            if (not updates and not args.region and args.device is None
                    and not args.align_chrome):
                if not account_changed:
                    raise ValueError("没有要修改的项，用 --help 看 custom 参数")
                p["updated_at"] = syncformat.now_ms()
                store.save()
                print("已更新账号信息:\n" + profile_summary(p))
                return 0
            # 先把预设/模板结果并入 updates 再统一校验落盘
            for key, fp_key in [("timezone", "timezone"), ("language", "language"),
                                ("languages", "languages"), ("brand", "brand"),
                                ("model", "model"), ("user_agent", "user_agent"),
                                ("screen_width", "screen_width"),
                                ("screen_height", "screen_height"),
                                ("dpr", "pixel_ratio"),
                                ("hardware_concurrency", "hardware_concurrency"),
                                ("device_memory", "device_memory"),
                                ("webgl_vendor", "webgl_vendor"),
                                ("webgl_renderer", "webgl_renderer")]:
                updates.setdefault(key, fp.get(fp_key))
            if fp.get("android_version"):
                updates.setdefault("android_version", fp["android_version"])
            warning = apply_custom_identity(p, updates)
            store.save()
            build_extension(store, p)
            print("已更新环境信息:\n" + profile_summary(p))
            if warning:
                print(warning)
        elif args.cmd == "quota":
            setters = {
                "quota_remaining": (args.remaining, "剩余"),
                "quota_used": (args.used, "已用"),
                "quota_total": (args.total, "总额"),
                "quota_threshold": (args.threshold, "阈值"),
            }
            text_setters = {
                "quota_unit": args.unit, "quota_note": args.note,
                "quota_url": args.url, "quota_selector": args.selector,
                "quota_regex": args.regex,
            }
            has_setter = (any(v is not None for v, _ in setters.values())
                          or any(v is not None for v in text_setters.values())
                          or args.reset_at is not None)
            if not args.profile:
                if has_setter:
                    raise ValueError("设置额度要指定环境名，如 quota 账号1 --remaining 30")
                ai = [p for p in store.profiles if show_quota(p)]
                low = [p for p in ai if quota_low(p)]
                print(f"AI 平台账号 {len(ai)} 个，额度将耗尽 {len(low)} 个"
                      "（自定义账号不显示额度）")
                for p in sorted_profiles(ai):
                    print(f"{profile_list_label(p)}"
                          + (f"（{p['quota_note']}）" if p.get("quota_note") else ""))
                return 0
            p = store.get(args.profile)
            if not p:
                raise ValueError(f"找不到环境: {args.profile}")
            ensure_account_fields(p)
            if has_setter:
                values = {}
                for key, (raw, label) in setters.items():
                    if raw is not None:
                        values[key] = parse_quota_number(raw, label)
                for key, raw in text_setters.items():
                    if raw is not None:
                        values[key] = raw.strip()
                if args.reset_at is not None:
                    values["quota_reset_at"] = parse_reset_time(args.reset_at)
                apply_quota_fields(p, values)
                store.save()
            print(profile_summary(p))
            if p.get("quota_url") or p.get("quota_selector") \
                    or p.get("quota_regex"):
                print(f"  提取规则: URL={p.get('quota_url') or '-'} "
                      f"选择器={p.get('quota_selector') or '-'} "
                      f"正则={p.get('quota_regex') or '-'}"
                      "（安卓端执行抓取，电脑版只配置/同步）")
        elif args.cmd == "groups":
            if args.history:
                group = next((g for g in store.groups
                              if g["name"] == args.history), None)
                if not group:
                    raise ValueError(f"找不到群组: {args.history}")
                print(group_history_text(store, group), end="")
            elif not store.groups:
                print("还没有群组。用图形界面「群组」建群，或导入带群组的同步文件。")
            else:
                for g in store.groups:
                    print(f"{g['name']}  [{g['uuid'][:8]}]  "
                          f"成员: {'、'.join(group_member_names(store, g)) or '（无）'}  "
                          f"消息: {len(g.get('messages', []))} 条")
        elif args.cmd in ("sync-push", "sync-pull", "sync-status"):
            cfg = cloud_config_from_args(store, args)
            if args.cmd == "sync-status":
                print(f"Worker 地址: {cfg.get('worker_url') or '（未配置）'}")
                print(f"同步 ID: {cfg.get('sync_id') or '（未配置）'}")
                print(f"同步密码: {'已保存（加密）' if cfg.get('password') else '（未配置）'}")
                print(f"自动同步: {'开' if cfg.get('auto') else '关'}")
                print(f"上次同步: {cloudsync.fmt_time_ms(cfg.get('last_sync_at') or 0)}"
                      + (f"（{cfg['last_sync_status']}）"
                         if cfg.get("last_sync_status") else ""))
                if cfg.get("worker_url"):
                    health = cloudsync.health_check(cfg["worker_url"])
                    print(f"Worker 健康检查: 正常 {health}")
                if cloudsync.config_ready(cfg):
                    remote = cloudsync.remote_status(
                        cfg["worker_url"], cfg["sync_id"], cfg["password"])
                    if remote["exists"]:
                        print(f"远端数据: {cloudsync.fmt_time_ms(remote['updated_at'])}"
                              f" 由 {remote['device'] or '未知设备'} 上传，"
                              f"约 {remote['blob_bytes']} 字节（密文）")
                    else:
                        print("远端数据: 暂无（还没上传过，先 sync-push）")
                return 0
            cloud_require_config(cfg)
            if args.cmd == "sync-push":
                result = cloudsync.push(cfg["worker_url"], cfg["sync_id"],
                                        cfg["password"], store.profiles,
                                        store.groups,
                                        proxy_pool=store.proxy_pool)
                store.save()  # 保存可能新生成的 uuid
                if result.get("warning"):
                    print(result["warning"], file=sys.stderr)
                cloud_record_result(
                    store, cfg,
                    f"已上传 {result['env_count']} 个环境、"
                    f"{result['group_count']} 个群组",
                    result["updated_at"])
                print(f"已加密上传 {result['env_count']} 个环境、"
                      f"{result['group_count']} 个群组到 Worker"
                      f"（{cloudsync.fmt_time_ms(result['updated_at'])}）。"
                      "服务端只存密文。")
            else:  # sync-pull
                got = cloudsync.pull_and_merge(
                    cfg["worker_url"], cfg["sync_id"], cfg["password"],
                    store.profiles, store.groups,
                    proxy_pool=store.proxy_pool)
                if got is None:
                    print("远端暂无数据：先在任一端 sync-push 上传，"
                          "或检查同步 ID 是否填对。")
                    return 0
                merged, merged_groups, merged_pool, stats, meta = got
                store.profiles = merged
                store.groups = merged_groups
                store.proxy_pool = merged_pool
                store.save()
                store.save_groups()
                store.save_proxy_pool()
                for p in merged:
                    build_extension(store, p)
                if meta.get("warning"):
                    print(meta["warning"], file=sys.stderr)
                g = stats["groups"]
                cloud_record_result(
                    store, cfg,
                    f"已下载合并（新增 {stats['added']}，"
                    f"覆盖 {stats['overwritten']}，保留 {stats['kept']}）",
                    meta["updated_at"])
                print(f"下载合并完成（远端 {cloudsync.fmt_time_ms(meta['updated_at'])}"
                      f" 由 {meta['device'] or '未知设备'} 上传）："
                      f"新增 {stats['added']}，覆盖 {stats['overwritten']}，"
                      f"保留本机 {stats['kept']}；群组新增 {g['added']}，"
                      f"更新 {g['updated']}，新消息 {g['messages_added']}。")
        elif args.cmd == "download-core":
            path = singboxcore.download_core(print)
            print(f"sing-box 核心已就绪: {path}")
    except ValueError as e:
        print(f"错误: {e}", file=sys.stderr)
        return 1
    return 0


# ---------------------------------------------------------------------------
# 图形界面（Tkinter，标准库自带）
# ---------------------------------------------------------------------------
def run_gui(data_root=None, browser_path=None):
    """默认新版 Web UI（卡片式，与手机版同审美）；失败回退 Tk 旧界面。"""
    try:
        import webui
        return webui.run_web_gui(sys.modules[__name__], data_root,
                                 browser_path)
    except Exception as e:
        print(f"Web UI 启动失败（{e}），回退旧界面。", file=sys.stderr)
        return run_gui_tk(data_root, browser_path)


def run_gui_tk(data_root=None, browser_path=None):
    try:
        import tkinter as tk
        from tkinter import filedialog, messagebox, simpledialog, ttk
    except ImportError:
        print("你的 Python 没带 Tkinter 图形库。Windows 官方版 Python 自带，"
              "请从 python.org 重新安装并勾选 tcl/tk；或用命令行模式，"
              "运行 python app.py --help 看用法。", file=sys.stderr)
        return 1

    store = Store(data_root)
    config_file = store.root / "config.json"
    config = {}
    if config_file.exists():
        try:
            config = json.loads(config_file.read_text(encoding="utf-8"))
        except ValueError:
            config = {}

    # v0.5.1 外观：深浅模式（跟随系统/浅/深）× 4 套主题 × 中英切换，
    # 三者正交、持久化到 config.json 的 appearance 键（见 appearance.py）。
    # 跟随系统靠标准库探测（macOS defaults / Windows 注册表 / Linux
    # gsettings），Tkinter 本身读不到；探测不到默认浅色。
    settings = appearance.normalize_settings(config.get("appearance"))

    def tr(key, **fmt):
        return appearance.t(settings["language"], key, **fmt)

    i18n_widgets = []    # (widget, 文案key)：切语言时批量刷新
    muted_widgets = []   # 次要文字色控件：切深浅/主题时刷新
    surface_widgets = []  # 非 ttk 控件（Listbox/Text）：手动配色

    def reg(widget, key):
        widget.configure(text=tr(key))
        i18n_widgets.append((widget, key))
        return widget

    root = tk.Tk()
    root.geometry("1020x680")
    root.minsize(900, 580)
    style = ttk.Style(root)
    try:
        style.theme_use("clam")
    except tk.TclError:
        pass

    def apply_appearance():
        system_dark = (appearance.detect_system_dark()
                       if settings["mode"] == "system" else None)
        colors = appearance.palette(settings["mode"], settings["theme"],
                                    system_dark)
        root.configure(background=colors["bg"])
        style.configure(".", background=colors["bg"],
                        foreground=colors["text"], font=("", 11))
        style.configure("TFrame", background=colors["bg"])
        style.configure("TLabel", background=colors["bg"],
                        foreground=colors["text"])
        style.configure("TButton", background=colors["surface"],
                        foreground=colors["text"],
                        bordercolor=colors["border"],
                        padding=(12, 7), relief="flat")
        style.map("TButton", background=[("active", colors["accent_soft"])])
        style.configure("Accent.TButton", background=colors["accent"],
                        foreground=colors["on_accent"], padding=(14, 8))
        style.map("Accent.TButton",
                  background=[("active", colors["accent_active"])])
        style.configure("TEntry", fieldbackground=colors["surface"],
                        foreground=colors["text"],
                        bordercolor=colors["border"], padding=(8, 6))
        style.configure("TCombobox", fieldbackground=colors["surface"],
                        foreground=colors["text"],
                        bordercolor=colors["border"], padding=(8, 5))
        style.configure("TCheckbutton", background=colors["bg"],
                        foreground=colors["text"])
        style.configure("TRadiobutton", background=colors["bg"],
                        foreground=colors["text"])
        for widget in surface_widgets:
            try:
                widget.configure(
                    background=colors["surface"], foreground=colors["text"],
                    insertbackground=colors["text"],
                    selectbackground=colors["accent"],
                    selectforeground=colors["on_accent"])
            except tk.TclError:
                pass
        for widget in muted_widgets:
            try:
                widget.configure(foreground=colors["muted"])
            except tk.TclError:
                pass
        return colors

    def refresh_texts():
        root.title(f"{tr('app_title')} v{APP_VERSION}")
        for widget, key in i18n_widgets:
            try:
                widget.configure(text=tr(key))
            except tk.TclError:
                pass

    mode_var = tk.StringVar(value=settings["mode"])
    theme_var = tk.StringVar(value=settings["theme"])
    language_var = tk.StringVar(value=settings["language"])

    def set_setting(key, value):
        settings[key] = value
        appearance.save_settings(config_file, settings, config)
        apply_appearance()
        refresh_texts()
        build_menu()
        status_var.set(tr("appearance_saved")
                       + (tr("mode_system_note")
                          if key == "mode" and value == "system" else ""))

    def build_menu():
        menubar = tk.Menu(root)
        settings_menu = tk.Menu(menubar, tearoff=0)
        mode_menu = tk.Menu(settings_menu, tearoff=0)
        for mode in appearance.MODES:
            mode_menu.add_radiobutton(
                label=tr(f"mode_{mode}"), value=mode, variable=mode_var,
                command=lambda m=mode: set_setting("mode", m))
        settings_menu.add_cascade(label=tr("menu_mode"), menu=mode_menu)
        theme_menu = tk.Menu(settings_menu, tearoff=0)
        for theme_id, theme_def in appearance.THEMES.items():
            label = theme_def["label_en" if settings["language"] == "en"
                              else "label_zh"]
            theme_menu.add_radiobutton(
                label=label, value=theme_id, variable=theme_var,
                command=lambda th=theme_id: set_setting("theme", th))
        settings_menu.add_cascade(label=tr("menu_theme"), menu=theme_menu)
        language_menu = tk.Menu(settings_menu, tearoff=0)
        for lang in appearance.LANGUAGES:
            language_menu.add_radiobutton(
                label=tr(f"lang_{lang}"), value=lang,
                variable=language_var,
                command=lambda lg=lang: set_setting("language", lg))
        settings_menu.add_cascade(label=tr("menu_language"),
                                  menu=language_menu)
        menubar.add_cascade(label=tr("menu_settings"), menu=settings_menu)
        root.config(menu=menubar)

    apply_appearance()
    refresh_texts()
    build_menu()

    region_labels = [r["label"] for r in REGIONS]
    label_to_region = {r["label"]: r["id"] for r in REGIONS}

    browser_var = tk.StringVar(
        value=browser_path or config.get("browser_path") or find_browser() or "")
    name_var = tk.StringVar()
    region_var = tk.StringVar(value=region_labels[0])
    tz_var = tk.StringVar(value=REGIONS[0]["timezone"])
    lang_var = tk.StringVar(value=REGIONS[0]["language"])
    os_var = tk.StringVar(value="Windows")
    proxy_var = tk.StringVar()
    pool_choice_var = tk.StringVar(value="（手填 / 不选）")
    ip_result_var = tk.StringVar()
    ip_check_state = {"running": False, "suggested_region": None}
    # 测速目标选择（自动按账号平台/主页，可手动切平台/自定义域名）
    IP_TARGET_LABELS = ["自动（按账号平台/主页）", "Muse · muse.ai",
                        "Gemini · gemini.google.com",
                        "ChatGPT · chatgpt.com",
                        "Outlook · outlook.live.com", "自定义域名…"]
    IP_TARGET_CHOICES = ["auto", "Muse", "gemini", "chatgpt",
                         "outlook", "custom"]
    ip_target_var = tk.StringVar(value=IP_TARGET_LABELS[0])
    ip_target_custom_var = tk.StringVar()
    url_var = tk.StringVar()
    platform_var = tk.StringVar(value=DEFAULT_PLATFORM)
    home_var = tk.StringVar(value=PLATFORM_PRESETS[DEFAULT_PLATFORM])
    pinned_var = tk.BooleanVar(value=False)
    quota_display_var = tk.StringVar(value="自动")
    QUOTA_DISPLAY_LABELS = {"": "自动", "show": "显示额度", "hide": "隐藏额度"}
    group_var = tk.StringVar()
    note_var = tk.StringVar()
    group_filter_var = tk.StringVar(value="全部")
    filter_var = tk.StringVar(value="全部")
    status_var = tk.StringVar(value=tr("status_default"))

    top = ttk.Frame(root, padding=8)
    top.pack(fill="x")
    reg(ttk.Label(top), "browser_path").pack(side="left")
    ttk.Entry(top, textvariable=browser_var).pack(side="left", fill="x", expand=True, padx=6)

    def browse_browser():
        path = filedialog.askopenfilename(title="选择 Chrome / Edge 可执行文件")
        if path:
            browser_var.set(path)
            save_config()

    def save_config():
        config["browser_path"] = browser_var.get().strip()
        config["appearance"] = settings
        config_file.write_text(json.dumps(config, ensure_ascii=False, indent=2),
                               encoding="utf-8")

    reg(ttk.Button(top, command=browse_browser), "browse").pack(side="left")

    body = ttk.Frame(root, padding=(8, 0, 8, 8))
    body.pack(fill="both", expand=True)
    left = ttk.Frame(body)
    left.pack(side="left", fill="y")
    reg(ttk.Label(left), "account_envs").pack(anchor="w")
    filter_combo = ttk.Combobox(left, textvariable=filter_var,
                                values=PLATFORM_FILTERS, state="readonly",
                                width=12)
    filter_combo.pack(anchor="w", pady=(2, 0))
    group_filter_combo = ttk.Combobox(
        left, textvariable=group_filter_var, values=["全部"],
        state="readonly", width=12)
    group_filter_combo.pack(anchor="w", pady=(2, 0))
    listbox = tk.Listbox(left, width=38, exportselection=False)
    listbox.pack(fill="y", expand=True, pady=4)
    surface_widgets.append(listbox)

    right = ttk.Frame(body, padding=(12, 0, 0, 0))
    right.pack(side="left", fill="both", expand=True)
    form = ttk.Frame(right)
    form.pack(fill="x")
    platform_combo = ttk.Combobox(
        form, textvariable=platform_var, values=list(PLATFORM_PRESETS))
    region_combo = ttk.Combobox(
        form, textvariable=region_var, values=region_labels, state="readonly")
    pool_combo = ttk.Combobox(
        form, textvariable=pool_choice_var, values=["（手填 / 不选）"],
        state="readonly")
    rows = [
        ("env_name", ttk.Entry(form, textvariable=name_var)),
        ("platform", platform_combo),
        ("home_url", ttk.Entry(form, textvariable=home_var)),
        ("pinned", reg(ttk.Checkbutton(form, variable=pinned_var),
                       "pinned_account")),
        ("quota_display", ttk.Combobox(
            form, textvariable=quota_display_var, state="readonly",
            values=["自动", "显示额度", "隐藏额度"])),
        ("group", ttk.Combobox(form, textvariable=group_var, values=[])),
        ("note", ttk.Entry(form, textvariable=note_var)),
        ("region", region_combo),
        ("timezone",
         ttk.Combobox(form, textvariable=tz_var, values=COMMON_TIMEZONES)),
        ("language",
         ttk.Combobox(form, textvariable=lang_var, values=COMMON_LANGUAGES)),
        ("os",
         ttk.Combobox(form, textvariable=os_var, values=["Windows", "macOS"],
                      state="readonly")),
        ("proxy_optional", ttk.Entry(form, textvariable=proxy_var)),
        ("pool_select", pool_combo),
        ("start_url_optional", ttk.Entry(form, textvariable=url_var)),
    ]
    # 测速查 IP：按钮+结果区紧跟代理输入框下方（v0.5.3）
    ip_check_frame = ttk.Frame(form)
    ttk.Label(ip_check_frame, text="测速目标").pack(side="left")
    ttk.Combobox(ip_check_frame, textvariable=ip_target_var,
                 values=IP_TARGET_LABELS, state="readonly",
                 width=24).pack(side="left", padx=(4, 6))
    ttk.Entry(ip_check_frame, textvariable=ip_target_custom_var,
              width=18).pack(side="left", padx=(0, 6))
    ip_check_btn = reg(ttk.Button(ip_check_frame), "btn_ip_speed")
    ip_check_btn.pack(side="left")
    apply_region_btn = reg(ttk.Button(ip_check_frame), "btn_apply_region")
    apply_region_btn.pack(side="left", padx=(8, 0))
    apply_region_btn.configure(state="disabled")
    ip_result_label = ttk.Label(form, textvariable=ip_result_var,
                                wraplength=560, justify="left")
    row_idx = 0
    for label_key, widget in rows:
        reg(ttk.Label(form), label_key).grid(
            row=row_idx, column=0, sticky="w", pady=3)
        widget.grid(row=row_idx, column=1, sticky="ew", pady=3, padx=(8, 0))
        row_idx += 1
        if label_key == "proxy_optional":
            ip_check_frame.grid(row=row_idx, column=1, sticky="w",
                                pady=(0, 2), padx=(8, 0))
            row_idx += 1
            ip_result_label.grid(row=row_idx, column=1, sticky="w",
                                 padx=(8, 0))
            row_idx += 1
    form.columnconfigure(1, weight=1)
    for hint_key in ("platform_hint", "proxy_hint"):
        hint = reg(ttk.Label(form), hint_key)
        muted_widgets.append(hint)
        hint.grid(row=row_idx, column=1, sticky="w")
        row_idx += 1

    # ---- 代理池下拉（账号表单选节点，保存链接快照） ----
    pool_choice_map = {}

    def refresh_pool_choices():
        pool_choice_map.clear()
        labels = ["（手填 / 不选）"]
        for label, node in proxypool.pool_choice_labels(
                store.proxy_pool["nodes"]):
            labels.append(label)
            pool_choice_map[label] = node
        pool_combo.configure(values=labels)
        if pool_choice_var.get() not in labels:
            pool_choice_var.set("（手填 / 不选）")

    def on_pool_choice(_event=None):
        node = pool_choice_map.get(pool_choice_var.get())
        if node:
            # 写入链接快照：之后订阅刷新/节点删除都不影响这个账号
            proxy_var.set(proxypool.account_proxy_text(node))
            status_var.set(f"已从代理池选用「{node['name']}」，"
                           "保存/创建后生效（存的是链接快照）。")

    pool_combo.bind("<<ComboboxSelected>>", on_pool_choice)
    refresh_pool_choices()

    # ---- 测速查 IP（留空直连测本机出口；填代理只走代理，失败不回退直连） ----
    def start_ip_check(text, set_result, set_busy, target=None):
        """text 为代理/节点文本，空 = 直连（本机出口）。
        set_result(text, suggested_region|None)，set_busy(bool)。
        解析错误立即报错，不发任何请求。代理池测速传节点 link（非空）。"""
        try:
            target = ipquality.parse_proxy_link(text)
        except ValueError as e:
            set_result(f"⚠ {e}", None)
            return
        direct = target["kind"] == "direct"
        set_busy(True)
        set_result("正在直连测速查 IP（本机出口连接数据源，约几秒）…"
                   if direct else
                   "正在测速查 IP（经代理/节点连接数据源，约几秒）…", None)

        def work():
            try:
                result = ipquality.probe(text, timeout=10, target=target)
            except Exception as e:  # 文案已区分直连/代理，代理失败不回退直连
                label = "直连测速失败" if direct else "测速失败"
                root.after(0, finish, f"{label}：{e}", None)
                return
            check = ipquality.check_consistency(
                result["merged"], tz_var.get().strip(),
                lang_var.get().strip(), REGIONS)
            text_out = ipquality.format_report(result)
            suggested = None
            if check["warning"]:
                text_out += "\n" + check["warning"]
                suggested = check["suggested_region"]
            root.after(0, finish, text_out, suggested)

        def finish(text_out, suggested):
            set_busy(False)
            set_result(text_out, suggested)

        threading.Thread(target=work, daemon=True).start()

    def run_form_ip_check():
        if ip_check_state["running"]:
            return

        def set_result(text_out, suggested):
            ip_result_var.set(text_out)
            ip_check_state["suggested_region"] = suggested
            apply_region_btn.configure(
                state="normal" if suggested else "disabled")

        def set_busy(busy):
            ip_check_state["running"] = busy
            ip_check_btn.configure(state="disabled" if busy else "normal")

        try:
            choice = IP_TARGET_CHOICES[
                IP_TARGET_LABELS.index(ip_target_var.get())]
            target = ipquality.resolve_target(
                choice, ip_target_custom_var.get(), platform_var.get(),
                home_var.get(), name_var.get())
        except (ValueError, IndexError) as e:
            set_result(f"⚠ {e}", None)
            return
        start_ip_check(proxy_var.get().strip(), set_result, set_busy,
                       target=target)

    def apply_suggested_region():
        region = REGION_BY_ID.get(ip_check_state["suggested_region"] or "")
        if not region:
            return
        region_var.set(region["label"])
        tz_var.set(region["timezone"])
        lang_var.set(region["language"])
        apply_region_btn.configure(state="disabled")
        status_var.set(f"已套用地区预设「{region['label']}」"
                       f"（{region['timezone']} / {region['language']}），"
                       "保存/创建后生效。")

    ip_check_btn.configure(command=run_form_ip_check)
    apply_region_btn.configure(command=apply_suggested_region)

    def apply_platform_preset(_event=None):
        preset = preset_home_url(platform_var.get(), home_var.get())
        if preset:
            home_var.set(preset)

    def apply_region_choice(_event=None):
        region = REGION_BY_ID.get(label_to_region.get(region_var.get(), ""))
        if region:
            tz_var.set(region["timezone"])
            lang_var.set(region["language"])

    region_combo.bind("<<ComboboxSelected>>", apply_region_choice)
    platform_combo.bind("<<ComboboxSelected>>", apply_platform_preset)
    platform_combo.bind("<FocusOut>", apply_platform_preset)

    detail = tk.Text(right, height=9, wrap="word")
    detail.pack(fill="both", expand=True, pady=(10, 0))
    detail.configure(state="disabled")
    surface_widgets.append(detail)

    displayed = []  # 当前筛选/排序下列表对应的 profile（与 listbox 同序）

    def selected():
        sel = listbox.curselection()
        if not sel:
            return None
        return displayed[sel[0]] if sel[0] < len(displayed) else None

    def refresh(select_id=None):
        displayed.clear()
        groups = group_counts(store.profiles)
        group_filter_combo.configure(
            values=["全部"] + list(groups) + (["未分组"] if any(
                not (p.get("group") or "").strip()
                for p in store.profiles) else []))
        gf = group_filter_var.get()
        gf = "" if gf == "未分组" else gf
        displayed.extend(
            p for p in sorted_profiles(store.profiles)
            if profile_matches_platform(p, filter_var.get())
            and profile_matches_group(p, gf))
        listbox.delete(0, "end")
        for p in displayed:
            listbox.insert("end", profile_list_label(p))
            if quota_low(p):
                listbox.itemconfig("end", foreground="#C00000")
        if select_id:
            for i, p in enumerate(displayed):
                if p["id"] == select_id:
                    listbox.selection_set(i)
                    show_profile(p)
                    return
        detail.configure(state="normal")
        detail.delete("1.0", "end")
        detail.configure(state="disabled")

    def on_filter_change(_event=None):
        cur = selected()
        refresh(cur["id"] if cur else None)

    filter_combo.bind("<<ComboboxSelected>>", on_filter_change)
    group_filter_combo.bind("<<ComboboxSelected>>", on_filter_change)

    def show_profile(p):
        ensure_account_fields(p)
        name_var.set(p["name"])
        platform_var.set(p.get("platform_tag") or "")
        home_var.set(p.get("home_url") or "")
        pinned_var.set(bool(p.get("pinned")))
        quota_display_var.set(QUOTA_DISPLAY_LABELS.get(
            normalize_quota_display(p.get("quota_display")), "自动"))
        group_var.set(p.get("group") or "")
        note_var.set(p.get("notes") or "")
        fp = p["fingerprint"]
        region_var.set(REGION_BY_ID.get(fp["region"], REGIONS[0])["label"])
        tz_var.set(fp.get("timezone", ""))
        lang_var.set(fp.get("language", ""))
        os_var.set("macOS" if fp["os"] == "macos" else "Windows")
        proxy_var.set(p.get("proxy_node") or proxy_to_text(p.get("proxy")))
        pool_choice_var.set("（手填 / 不选）")
        for label, node in pool_choice_map.items():
            if node["link"] == proxy_var.get().strip():
                pool_choice_var.set(label)
                break
        url_var.set(p.get("start_url") or "")
        detail.configure(state="normal")
        detail.delete("1.0", "end")
        detail.insert("end", profile_summary(p))
        detail.configure(state="disabled")

    def on_select(_event=None):
        p = selected()
        if p:
            show_profile(p)

    listbox.bind("<<ListboxSelect>>", on_select)

    def form_values():
        return {
            "name": name_var.get().strip(),
            "platform": platform_var.get().strip(),
            "home_url": home_var.get().strip(),
            "pinned": bool(pinned_var.get()),
            "quota_display": {"显示额度": "show", "隐藏额度": "hide"}.get(
                quota_display_var.get(), ""),
            "group": group_var.get().strip(),
            "note": note_var.get().strip(),
            "region": label_to_region[region_var.get()],
            "timezone": tz_var.get().strip(),
            "language": lang_var.get().strip(),
            "os": "macos" if os_var.get() == "macOS" else "windows",
            "proxy": proxy_var.get().strip(),
            "url": url_var.get().strip(),
        }

    def guard(fn):
        def wrapped():
            try:
                fn()
            except ValueError as e:
                messagebox.showerror("出错了", str(e))
        return wrapped

    @guard
    def create_profile(open_browser=False):
        # 仅创建：停留在列表，先配好代理/要素再首次打开；
        # 创建并打开：建好立刻启动。要素在创建时定型。
        v = form_values()
        p = store.create(v["name"], v["region"], v["os"], v["proxy"], v["url"],
                         browser_path=browser_var.get().strip() or None,
                         platform_tag=v["platform"], home_url=v["home_url"],
                         pinned=v["pinned"], timezone=v["timezone"],
                         language=v["language"], group=v["group"],
                         notes=v["note"], quota_display=v["quota_display"])
        build_extension(store, p)
        refresh(p["id"])
        if open_browser:
            save_config()
            launch(store, p, browser_var.get().strip() or None)
            status_var.set(f"已新建并打开「{p['name']}」。")
        else:
            status_var.set(f"已创建「{p['name']}」，未打开。配好代理/要素后点「启动环境」首次登录。")

    @guard
    def save_profile():
        p = selected()
        if not p:
            raise ValueError("先在左边选一个环境")
        v = form_values()
        if not v["name"]:
            raise ValueError("环境名称不能为空")
        if any(x["name"] == v["name"] and x["id"] != p["id"]
               for x in store.profiles):
            raise ValueError(f"已经有叫「{v['name']}」的环境了")
        fp = p["fingerprint"]
        if v["os"] != fp["os"] and fp["os"] in ("windows", "macos"):
            if not messagebox.askyesno(
                    "确认",
                    "改系统会重新生成整套指纹（等于换一台电脑），"
                    "已登录的账号可能要重新验证。继续吗？"):
                return
            p["fingerprint"] = make_fingerprint(v["os"], v["region"],
                                                fp["chrome_major"])
            p.pop("sync_identity", None)
            p.pop("sync_seed", None)
        elif v["region"] != fp["region"]:
            # 改地区只套用时区+语言预设，保留机型/种子等其余身份
            apply_region_preset(p["fingerprint"], v["region"])
            apply_custom_identity(p, {
                "timezone": p["fingerprint"]["timezone"],
                "language": p["fingerprint"]["language"],
                "languages": p["fingerprint"]["languages"],
            })
        if (v["timezone"] and v["timezone"] != p["fingerprint"]["timezone"]) or \
                (v["language"] and v["language"] != p["fingerprint"]["language"]):
            apply_custom_identity(p, {
                "timezone": v["timezone"] or p["fingerprint"]["timezone"],
                "language": v["language"] or p["fingerprint"]["language"],
            })
        p["name"] = v["name"]
        p["platform_tag"] = v["platform"]
        p["home_url"] = v["home_url"]
        preset_q = preset_quota_url(v["platform"], p.get("quota_url"))
        if preset_q is not None:
            p["quota_url"] = preset_q
        p["pinned"] = v["pinned"]
        p["quota_display"] = normalize_quota_display(v["quota_display"])
        p["group"] = v["group"]
        p["notes"] = v["note"]
        p["proxy"], p["proxy_node"] = parse_proxy_or_node(v["proxy"])
        p["start_url"] = v["url"]
        p["updated_at"] = syncformat.now_ms()
        store.save()
        build_extension(store, p)
        refresh(p["id"])
        status_var.set(f"已保存「{p['name']}」的修改，下次启动生效。")

    @guard
    def copy_profile():
        p = selected()
        if not p:
            raise ValueError("先在左边选一个环境")
        fp = p["fingerprint"]
        new = store.create(p["name"] + "-副本", fp["region"], fp["os"],
                           p.get("proxy_node") or proxy_to_text(p.get("proxy")),
                           p.get("start_url") or "", fp["chrome_major"],
                           platform_tag=p.get("platform_tag") or "",
                           home_url=p.get("home_url") or "")
        build_extension(store, new)
        refresh(new["id"])
        status_var.set("已复制（新指纹，Cookie 不复制，代理相同记得改）。")

    @guard
    def regen_fingerprint():
        p = selected()
        if not p:
            raise ValueError("先在左边选一个环境")
        if not messagebox.askyesno(
                "确认", "重新生成指纹后，这个环境看起来像换了一台电脑，"
                        "已登录账号可能触发验证。继续吗？"):
            return
        fp = p["fingerprint"]
        real_ver = detect_browser_version(browser_var.get().strip() or None)
        p["fingerprint"] = make_fingerprint(
            fp["os"], fp["region"],
            chrome_major_of(real_ver) or fp["chrome_major"],
            chrome_version=real_ver)
        p.pop("sync_identity", None)
        p.pop("sync_seed", None)
        p["updated_at"] = syncformat.now_ms()
        store.save()
        build_extension(store, p)
        refresh(p["id"])
        status_var.set(f"「{p['name']}」已换新指纹"
                       + (f"（Chrome 已对齐本机 {real_ver}）。" if real_ver else "。"))

    @guard
    def delete_profile():
        p = selected()
        if not p:
            raise ValueError("先在左边选一个环境")
        if not messagebox.askyesno(
                "确认删除",
                f"删除环境「{p['name']}」？它的 Cookie 和登录状态会一起删掉，"
                "找不回来。"):
            return
        store.delete(p["id"])
        refresh()
        status_var.set(f"已删除「{p['name']}」。")

    def do_launch(url=None):
        p = selected()
        if not p:
            messagebox.showerror("出错了", "先在左边选一个环境")
            return
        try:
            save_config()
            launch(store, p, browser_var.get().strip() or None, url)
            status_var.set(f"已启动「{p['name']}」"
                           + ("（检测页）" if url else "") + "。")
        except ValueError as e:
            messagebox.showerror("启动失败", str(e))

    @guard
    def open_data_folder():
        path = str(store.root)
        if sys.platform.startswith("win"):
            os.startfile(path)  # noqa: S606 - 打开自己的数据目录
        elif sys.platform == "darwin":
            subprocess.Popen(["open", path])
        else:
            subprocess.Popen(["xdg-open", path])

    @guard
    def export_sync():
        if not store.profiles:
            raise ValueError("还没有环境可导出")
        password = simpledialog.askstring(
            "导出同步", "设置导出密码（与安卓/另一台电脑导入时相同）：",
            show="*", parent=root)
        if password is None:
            return
        if not password:
            if not messagebox.askyesno(
                    "明文导出警告",
                    "不设密码将明文导出，文件包含节点凭据。确定明文导出？"):
                return
        path = filedialog.asksaveasfilename(
            title="保存同步文件", defaultextension=".fbrowser",
            filetypes=[("同步文件", "*.fbrowser"), ("全部文件", "*.*")])
        if not path:
            return
        plain = syncformat.build_export(
            store.profiles, include_cookies=True, groups=store.groups,
            proxy_pool=store.proxy_pool)
        text = syncformat.encrypt_text(plain, password) if password else plain
        Path(path).write_text(text, encoding="utf-8")
        store.save()
        status_var.set(f"已导出 {len(store.profiles)} 个环境、"
                       f"{len(store.groups)} 个群组、代理池 "
                       f"{len(store.proxy_pool['nodes'])} 个节点到 {path}，"
                       "传到手机/另一台电脑导入即可。")

    @guard
    def import_sync():
        path = filedialog.askopenfilename(
            title="选择同步文件",
            filetypes=[("同步文件", "*.fbrowser *.json"), ("全部文件", "*.*")])
        if not path:
            return
        text = Path(path).read_text(encoding="utf-8")
        if syncformat.is_encrypted(text):
            password = simpledialog.askstring(
                "导入同步", "输入导出时设置的密码：", show="*", parent=root)
            if password is None:
                return
            text = syncformat.decrypt_text(text, password)
        envs = syncformat.parse_export(text)
        pv = syncformat.preview(store.profiles, envs)
        choice = messagebox.askyesnocancel(
            "导入预览",
            f"文件含 {pv['total']} 个环境：新增 {pv['new']} 个，冲突 {pv['conflict']} 个"
            f"（导入版本较新 {pv['import_newer']} 个）。\n\n"
            "是 = 用导入覆盖冲突环境\n否 = 保留本机冲突环境\n取消 = 不导入")
        if choice is None:
            return
        policy = "overwrite" if choice else "keep"
        merged, stats = syncformat.merge(store.profiles, envs, policy)
        store.profiles = merged
        store.save()
        incoming_groups = syncformat.parse_groups(text)
        group_stats = {"added": 0, "updated": 0, "kept": 0, "messages_added": 0}
        if incoming_groups:
            store.groups, group_stats = syncformat.merge_groups(
                store.groups, incoming_groups)
            store.save_groups()
        store.proxy_pool, pool_stats = syncformat.merge_proxy_pool(
            store.proxy_pool, syncformat.parse_proxy_pool(text))
        store.save_proxy_pool()
        refresh_pool_choices()
        for p in merged:
            build_extension(store, p)
        refresh(merged[0]["id"] if merged else None)
        status_var.set(f"导入完成：新增 {stats['added']}，覆盖 {stats['overwritten']}，"
                       f"保留本机 {stats['kept']}；群组新增 {group_stats['added']}，"
                       f"更新 {group_stats['updated']}，新消息 "
                       f"{group_stats['messages_added']}；代理池节点新增 "
                       f"{pool_stats['nodes']['added']}，更新 "
                       f"{pool_stats['nodes']['updated']}。")

    # ---- 账号同步（v0.5.1）：手动上传/下载 + 自动同步 ----
    # 自动同步：开关开启且配置完整时，启动拉取合并；数据变更后节流
    # （8 秒安静期）推送；退出前若有未推送变更则同步推送一次。
    cloud_dirty = {"value": False}

    def cloud_run(work, on_done, on_error=None):
        """网络操作放线程，回调回主线程。"""
        def runner():
            try:
                result = work()
            except Exception as e:  # CloudSyncError 等，中文信息直接展示
                root.after(0, on_error or
                           (lambda err: messagebox.showerror(
                               tr("sync_title"), str(err))), e)
                return
            root.after(0, on_done, result)
        threading.Thread(target=runner, daemon=True).start()

    def cloud_push_now(cfg, report):
        """report(text) 展示结果。快照深拷贝，避免线程里读到一半被改。"""
        profiles = copy.deepcopy(store.profiles)
        groups = copy.deepcopy(store.groups)
        pool = copy.deepcopy(store.proxy_pool)

        def work():
            return cloudsync.push(cfg["worker_url"], cfg["sync_id"],
                                  cfg["password"], profiles, groups,
                                  proxy_pool=pool)

        def done(result):
            cloud_dirty["value"] = False
            store.suppress_change = True
            try:
                store.save()  # 保存可能新生成的 uuid
            finally:
                store.suppress_change = False
            cloud_record_result(
                store, cfg,
                f"已上传 {result['env_count']} 个环境、"
                f"{result['group_count']} 个群组", result["updated_at"])
            report(tr("sync_uploaded", envs=result["env_count"],
                      groups=result["group_count"],
                      time=cloudsync.fmt_time_ms(result["updated_at"])))
        cloud_run(work, done,
                  lambda e: report(tr("sync_auto_failed", error=e))
                  if report is status_var.set else
                  messagebox.showerror(tr("sync_title"), str(e)))

    def cloud_pull_now(cfg, report, auto=False):
        def work():
            return cloudsync.pull_plain(cfg["worker_url"], cfg["sync_id"],
                                        cfg["password"])

        def done(got):
            if got is None:
                report(tr("sync_no_remote"))
                return
            plain, meta = got
            (merged, merged_groups, merged_pool,
             stats) = cloudsync.merge_cloud_payload(
                store.profiles, store.groups, plain,
                proxy_pool=store.proxy_pool)
            store.profiles = merged
            store.groups = merged_groups
            store.proxy_pool = merged_pool
            store.suppress_change = True
            try:
                store.save()
                store.save_groups()
                store.save_proxy_pool()
            finally:
                store.suppress_change = False
            refresh_pool_choices()
            for p in merged:
                build_extension(store, p)
            refresh(merged[0]["id"] if merged else None)
            g = stats["groups"]
            cloud_record_result(
                store, cfg,
                f"已下载合并（新增 {stats['added']}，"
                f"覆盖 {stats['overwritten']}，保留 {stats['kept']}）",
                meta["updated_at"])
            report(tr("sync_downloaded", added=stats["added"],
                      overwritten=stats["overwritten"], kept=stats["kept"],
                      g_added=g["added"], g_updated=g["updated"],
                      g_msgs=g["messages_added"]))
            # 拉取合并带来了新数据时推送收敛，让远端也是合并后的全集
            pool_stats = stats.get("proxy_pool", {}).get("nodes", {})
            if auto and (stats["added"] or stats["overwritten"]
                         or g["added"] or g["updated"]
                         or g["messages_added"]
                         or pool_stats.get("added")
                         or pool_stats.get("updated")):
                cloud_dirty["value"] = True
                auto_pusher.schedule()
        cloud_run(work, done,
                  lambda e: report(tr("sync_auto_failed", error=e))
                  if auto else
                  messagebox.showerror(tr("sync_title"), str(e)))

    def auto_push():
        cfg = cloudsync.load_config(store.root)
        if cfg.get("auto") and cloudsync.config_ready(cfg):
            cloud_push_now(cfg, status_var.set)

    auto_pusher = cloudsync.ThrottledPusher(
        lambda: root.after(0, auto_push), delay=8.0)

    def on_store_change():
        cloud_dirty["value"] = True
        cfg = cloudsync.load_config(store.root)
        if cfg.get("auto") and cloudsync.config_ready(cfg):
            auto_pusher.schedule()

    store.on_change = on_store_change

    @guard
    def account_sync_dialog():
        cfg = cloudsync.load_config(store.root)
        win = tk.Toplevel(root)
        win.title(tr("sync_title"))
        win.geometry("560x430")
        win.transient(root)
        frame = ttk.Frame(win, padding=14)
        frame.pack(fill="both", expand=True)
        url_var2 = tk.StringVar(value=cfg.get("worker_url", ""))
        id_var = tk.StringVar(value=cfg.get("sync_id", ""))
        pw_var = tk.StringVar(value=cfg.get("password", ""))
        auto_var = tk.BooleanVar(value=bool(cfg.get("auto")))
        last_text = (f"{cloudsync.fmt_time_ms(cfg['last_sync_at'])}"
                     f"（{cfg['last_sync_status']}）"
                     if cfg.get("last_sync_at") else tr("sync_never"))
        dialog_status = tk.StringVar(
            value=tr("sync_last", status=last_text))

        def report(text):
            dialog_status.set(text)
            status_var.set(text)

        rows = [(tr("sync_worker_url"),
                 ttk.Entry(frame, textvariable=url_var2)),
                (tr("sync_id"), ttk.Entry(frame, textvariable=id_var)),
                (tr("sync_password"),
                 ttk.Entry(frame, textvariable=pw_var, show="*"))]
        for i, (label, widget) in enumerate(rows):
            ttk.Label(frame, text=label).grid(
                row=i, column=0, sticky="w", pady=4)
            widget.grid(row=i, column=1, sticky="ew", pady=4, padx=(8, 0))
        frame.columnconfigure(1, weight=1)
        ttk.Button(frame, text=tr("sync_generate"),
                   command=lambda: id_var.set(
                       cloudsync.generate_sync_id())).grid(
                           row=1, column=2, padx=(8, 0))
        ttk.Checkbutton(frame, variable=auto_var,
                        text=tr("sync_auto")).grid(
                            row=3, column=1, sticky="w", pady=4)
        hint = ttk.Label(frame, text=tr("sync_hint"), wraplength=500)
        muted_widgets.append(hint)
        hint.grid(row=4, column=0, columnspan=3, sticky="w", pady=(6, 2))
        ttk.Label(frame, textvariable=dialog_status,
                  wraplength=500).grid(row=5, column=0, columnspan=3,
                                       sticky="w", pady=(6, 2))

        def collect(require_full):
            new_cfg = cloudsync.load_config(store.root)
            new_cfg["worker_url"] = url_var2.get().strip()
            new_cfg["sync_id"] = id_var.get().strip()
            new_cfg["password"] = pw_var.get()
            new_cfg["auto"] = bool(auto_var.get())
            if new_cfg["worker_url"]:
                url, warning = cloudsync.normalize_worker_url(
                    new_cfg["worker_url"])
                new_cfg["worker_url"] = url
                if warning:
                    report(warning)
            if new_cfg["sync_id"] and not cloudsync.is_valid_sync_id(
                    new_cfg["sync_id"]):
                raise ValueError("同步 ID 格式不对：8–64 位，只能用字母、"
                                 "数字、下划线和连字符。")
            if require_full:
                cloud_require_config(new_cfg)
            cloudsync.save_config(store.root, new_cfg)
            return new_cfg

        def guard_dialog(fn):
            def wrapped():
                try:
                    fn()
                except ValueError as e:
                    messagebox.showerror(tr("sync_title"), str(e),
                                         parent=win)
            return wrapped

        @guard_dialog
        def save_only():
            collect(require_full=False)
            report(tr("sync_saved"))

        @guard_dialog
        def upload():
            new_cfg = collect(require_full=True)
            report(tr("sync_uploading"))
            cloud_push_now(new_cfg, report)

        @guard_dialog
        def download():
            new_cfg = collect(require_full=True)
            report(tr("sync_downloading"))
            cloud_pull_now(new_cfg, report)

        @guard_dialog
        def check():
            new_cfg = collect(require_full=True)
            report(tr("sync_checking"))

            def work():
                cloudsync.health_check(new_cfg["worker_url"])
                return cloudsync.remote_status(
                    new_cfg["worker_url"], new_cfg["sync_id"],
                    new_cfg["password"])

            def done(remote):
                if remote["exists"]:
                    report(tr("sync_remote_exists",
                              time=cloudsync.fmt_time_ms(
                                  remote["updated_at"]),
                              device=remote["device"] or "desktop",
                              size=remote["blob_bytes"]))
                else:
                    report(tr("sync_remote_empty"))
            cloud_run(work, done,
                      lambda e: messagebox.showerror(
                          tr("sync_title"), str(e), parent=win))

        btns = ttk.Frame(frame)
        btns.grid(row=6, column=0, columnspan=3, sticky="w", pady=(12, 0))
        for text_key, cmd in [("sync_save_config", save_only),
                              ("sync_upload", upload),
                              ("sync_download", download),
                              ("sync_check", check),
                              ("sync_close", win.destroy)]:
            ttk.Button(btns, text=tr(text_key), command=cmd).pack(
                side="left", padx=(0, 6))
        apply_appearance()

    def download_core_gui():
        if singboxcore.find_core():
            messagebox.showinfo("sing-box 核心",
                                f"已安装：{singboxcore.find_core()}")
            return
        if not messagebox.askyesno(
                "下载 sing-box 核心",
                "节点环境（VLESS/VMess 等）需要 sing-box 核心转发。\n"
                "将从 SagerNet 官方 GitHub 下载适合本机的版本（约 30MB）"
                "并校验 SHA-256，放到程序目录。继续吗？"):
            return
        status_var.set("正在下载 sing-box 核心…")

        def work():
            try:
                path = singboxcore.download_core(
                    lambda msg: root.after(0, status_var.set, msg))
                root.after(0, status_var.set, f"sing-box 核心已就绪：{path}")
            except Exception as e:
                root.after(0, messagebox.showerror, "下载失败", str(e))
        threading.Thread(target=work, daemon=True).start()


    @guard
    def custom_identity_dialog():
        p = selected()
        if not p:
            raise ValueError("先在左边选一个环境")
        fp = p["fingerprint"]
        identity = p.get("sync_identity") or {}
        win = tk.Toplevel(root)
        win.title(f"自定义环境信息 · {p['name']}")
        win.geometry("560x720")
        win.transient(root)
        canvas = tk.Canvas(win)
        scrollbar = ttk.Scrollbar(win, orient="vertical", command=canvas.yview)
        frame = ttk.Frame(canvas, padding=12)
        frame.bind("<Configure>",
                   lambda e: canvas.configure(scrollregion=canvas.bbox("all")))
        canvas.create_window((0, 0), window=frame, anchor="nw", width=520)
        canvas.configure(yscrollcommand=scrollbar.set)
        canvas.pack(side="left", fill="both", expand=True)
        scrollbar.pack(side="right", fill="y")

        vars_ = {}
        row = [0]

        def add_row(label, widget):
            ttk.Label(frame, text=label).grid(
                row=row[0], column=0, sticky="w", pady=3)
            widget.grid(row=row[0], column=1, sticky="ew", pady=3, padx=(8, 0))
            row[0] += 1
            return widget

        def entry(key, value):
            vars_[key] = tk.StringVar(value="" if value is None else str(value))
            return ttk.Entry(frame, textvariable=vars_[key])

        def combo(key, value, values, readonly=False):
            vars_[key] = tk.StringVar(value="" if value is None else str(value))
            return ttk.Combobox(frame, textvariable=vars_[key], values=values,
                                state="readonly" if readonly else "normal")

        frame.columnconfigure(1, weight=1)
        ttk.Label(frame, text="—— 地区 / 时区 / 语言 ——").grid(
            row=row[0], column=0, columnspan=2, sticky="w", pady=(0, 4))
        row[0] += 1
        region_combo = add_row("地区预设", combo(
            "region_preset", "（选择后点套用）",
            ["（选择后点套用）"] + region_labels, readonly=True))

        def apply_region():
            label = vars_["region_preset"].get()
            if label not in label_to_region:
                return
            r = REGION_BY_ID[label_to_region[label]]
            vars_["timezone"].set(r["timezone"])
            vars_["language"].set(r["language"])
            vars_["languages"].set(",".join(r["languages"]))
        add_row("", ttk.Button(frame, text="套用地区预设", command=apply_region))
        add_row("时区（可输入 IANA 名）",
                combo("timezone", fp["timezone"], COMMON_TIMEZONES))
        add_row("语言（可输入，如 ja-JP）",
                combo("language", fp["language"], COMMON_LANGUAGES))
        add_row("语言列表 languages",
                entry("languages", ",".join(fp["languages"])))
        warn_var = tk.StringVar()
        ttk.Label(frame, textvariable=warn_var, foreground="#B26A00",
                  wraplength=480).grid(row=row[0], column=0, columnspan=2,
                                       sticky="w", pady=2)
        row[0] += 1

        def refresh_warning(*_a):
            warn_var.set(consistency_warning(
                vars_["language"].get(), vars_["timezone"].get()) or "")
        vars_["language"].trace_add("write", refresh_warning)
        vars_["timezone"].trace_add("write", refresh_warning)

        def auto_languages(*_a):
            vars_["languages"].set(
                ",".join(languages_for(vars_["language"].get())))
        # 语言改动自动生成 languages（用户仍可再手改 languages）
        vars_["language"].trace_add("write", auto_languages)
        refresh_warning()

        ttk.Label(frame, text="—— 机型模板 ——").grid(
            row=row[0], column=0, columnspan=2, sticky="w", pady=(10, 4))
        row[0] += 1
        add_row("机型模板", combo(
            "device_preset", "（选择后点套用）",
            ["（选择后点套用）"] + device_template_labels(), readonly=True))

        def apply_device():
            label = vars_["device_preset"].get()
            labels = device_template_labels()
            if label not in labels:
                return
            probe = dict(fp)
            apply_device_template(
                probe, labels.index(label),
                android_version=vars_["android_version"].get().strip() or "15")
            vars_["brand"].set(probe["brand"])
            vars_["model"].set(probe["model"])
            vars_["screen_width"].set(probe["screen_width"])
            vars_["screen_height"].set(probe["screen_height"])
            vars_["dpr"].set(probe["pixel_ratio"])
            vars_["hardware_concurrency"].set(probe["hardware_concurrency"])
            vars_["device_memory"].set(probe["device_memory"])
            vars_["webgl_vendor"].set(probe["webgl_vendor"])
            vars_["webgl_renderer"].set(probe["webgl_renderer"])
            vars_["user_agent"].set(probe["user_agent"])
        add_row("", ttk.Button(frame, text="套用机型模板", command=apply_device))

        ttk.Label(frame, text="—— 高级（手动改） ——").grid(
            row=row[0], column=0, columnspan=2, sticky="w", pady=(10, 4))
        row[0] += 1
        add_row("品牌 brand", entry(
            "brand", identity.get("brand", fp.get("brand", ""))))
        add_row("机型 model", entry(
            "model", identity.get("model", fp.get("model", ""))))
        add_row("安卓版本（建议与手机真机一致）", entry(
            "android_version",
            identity.get("androidVersion", fp.get("android_version", "")) or "15"))
        chrome_m = re.search(r"Chrome/([\d.]+)", fp.get("user_agent", ""))
        add_row("Chrome 版本", entry(
            "chrome_version",
            identity.get("chromeVersion",
                         chrome_m.group(1) if chrome_m else "")))
        def align_chrome():
            ver = detect_browser_version(browser_var.get().strip() or None)
            if not ver:
                messagebox.showerror(
                    "出错了", "未能检测到本机浏览器版本，请手动填 Chrome 版本",
                    parent=win)
                return
            vars_["chrome_version"].set(ver)
            vars_["user_agent"].set(re.sub(
                r"Chrome/[\d.]+", f"Chrome/{ver}",
                vars_["user_agent"].get(), count=1))
        add_row("", ttk.Button(
            frame, text="一键对齐本机浏览器 Chrome 版本（保存后生效）",
            command=align_chrome))
        add_row("User-Agent", entry("user_agent", fp["user_agent"]))
        add_row("屏幕宽", entry("screen_width", fp["screen_width"]))
        add_row("屏幕高", entry("screen_height", fp["screen_height"]))
        add_row("DPR", entry("dpr", fp["pixel_ratio"]))
        add_row("CPU 核数", entry(
            "hardware_concurrency", fp["hardware_concurrency"]))
        add_row("内存 GB", entry("device_memory", fp["device_memory"]))
        add_row("WebGL vendor", entry("webgl_vendor", fp["webgl_vendor"]))
        add_row("WebGL renderer", entry("webgl_renderer", fp["webgl_renderer"]))
        seed_val = p.get("sync_seed")
        if seed_val is None:
            try:
                seed_val = int(str(fp.get("seed", "0"))[:16], 16)
                if seed_val >= (1 << 63):
                    seed_val -= 1 << 64
            except ValueError:
                seed_val = 0
        add_row("指纹种子 seed", entry("seed", seed_val))

        def reseed():
            vars_["seed"].set(random.randint(-(1 << 63), (1 << 63) - 1))
        add_row("", ttk.Button(frame, text="重新随机种子", command=reseed))

        def save_custom():
            try:
                updates = {k: vars_[k].get().strip() for k in (
                    "timezone", "language", "languages", "brand", "model",
                    "android_version", "chrome_version", "user_agent",
                    "screen_width", "screen_height", "dpr",
                    "hardware_concurrency", "device_memory",
                    "webgl_vendor", "webgl_renderer", "seed")}
                # 套用了机型模板时身份变安卓，同步 platform 等字段
                if vars_["device_preset"].get() in device_template_labels():
                    apply_device_template(
                        p["fingerprint"],
                        device_template_labels().index(
                            vars_["device_preset"].get()),
                        android_version=updates["android_version"] or "15")
                warning = apply_custom_identity(p, updates)
            except ValueError as e:
                messagebox.showerror("出错了", str(e), parent=win)
                return
            store.save()
            build_extension(store, p)
            refresh(p["id"])
            status_var.set(f"已保存「{p['name']}」的自定义环境信息，"
                           "下次启动生效，同步导出会带上新值。")
            if warning:
                messagebox.showwarning("一致性提醒", warning, parent=win)
            win.destroy()

        btns = ttk.Frame(frame)
        btns.grid(row=row[0], column=0, columnspan=2, pady=(14, 0))
        ttk.Button(btns, text="保存", command=save_custom).pack(
            side="left", padx=(0, 8))
        ttk.Button(btns, text="取消", command=win.destroy).pack(side="left")

    @guard
    def cookie_import_dialog():
        p = selected()
        if not p:
            raise ValueError("先在左边选一个环境（新建时先点「仅创建」）")
        win = tk.Toplevel(root)
        win.title(f"导入 Cookie · {p['name']}")
        win.geometry("560x420")
        frame = ttk.Frame(win, padding=12)
        frame.pack(fill="both", expand=True)
        ttk.Label(frame, text="粘贴 Cookie 头（name=value; ...）或 "
                              "EditThisCookie 导出的 JSON 数组").pack(anchor="w")
        text = tk.Text(frame, height=10, wrap="word")
        text.pack(fill="both", expand=True, pady=(4, 8))
        row = ttk.Frame(frame)
        row.pack(fill="x")
        ttk.Label(row, text="域名（可空，默认平台域名）").pack(side="left")
        from urllib.parse import urlparse
        default_domain = urlparse(p.get("home_url") or "").hostname or ""
        domain_var = tk.StringVar(value=default_domain)
        ttk.Entry(row, textvariable=domain_var).pack(
            side="left", fill="x", expand=True, padx=(6, 0))
        ttk.Label(frame, text="⚠ Cookie 等同登录凭证，只存本机与加密同步，"
                              "不要发给任何人。导入后下次启动该环境即登录态。",
                  wraplength=520).pack(anchor="w", pady=(8, 0))

        def do_import():
            try:
                pending = parse_cookie_import(
                    text.get("1.0", "end"), domain_var.get())
            except ValueError as e:
                messagebox.showerror("导入失败", str(e), parent=win)
                return
            existing = p.get("pending_cookies") or []
            urls = {item["url"] for item in pending}
            p["pending_cookies"] = [i for i in existing
                                    if i.get("url") not in urls] + pending
            p["updated_at"] = syncformat.now_ms()
            store.save()
            build_extension(store, p)
            count = sum(len(i["cookie"].split(";")) for i in pending)
            status_var.set(f"已导入 {count} 条 Cookie 到「{p['name']}」，"
                           "启动该环境即登录态。")
            win.destroy()

        btns = ttk.Frame(frame, padding=(0, 10, 0, 0))
        btns.pack(fill="x")
        ttk.Button(btns, text="导入", command=do_import).pack(
            side="left", padx=(0, 8))
        ttk.Button(btns, text="取消", command=win.destroy).pack(side="left")

    def quota_dashboard():
        win = tk.Toplevel(root)
        win.title("额度看板")
        win.geometry("880x600")
        win.transient(root)
        header_var = tk.StringVar()
        ttk.Label(win, textvariable=header_var, padding=(10, 8),
                  font=("", 11, "bold")).pack(anchor="w")
        dash_list = tk.Listbox(win, height=12, exportselection=False)
        dash_list.pack(fill="x", padx=10)
        dash_displayed = []

        form = ttk.Frame(win, padding=10)
        form.pack(fill="x")
        form.columnconfigure(1, weight=1)
        form.columnconfigure(3, weight=1)
        field_specs = [
            ("quota_remaining", "剩余", "num"),
            ("quota_used", "已用", "num"),
            ("quota_total", "总额", "num"),
            ("quota_unit", "单位（% / tokens 等）", "text"),
            ("quota_reset_at", "重置时间（2027-01-01 09:00）", "reset"),
            ("quota_threshold", "将耗尽阈值", "num"),
            ("quota_note", "备注", "text"),
            ("quota_url", "额度页 URL", "text"),
            ("quota_selector", "提取选择器（CSS）", "text"),
            ("quota_regex", "提取正则", "text"),
        ]
        vars_ = {}
        for i, (key, label, _kind) in enumerate(field_specs):
            col = (i % 2) * 2
            row_i = i // 2
            ttk.Label(form, text=label).grid(
                row=row_i, column=col, sticky="w", pady=3, padx=(0, 6))
            vars_[key] = tk.StringVar()
            ttk.Entry(form, textvariable=vars_[key]).grid(
                row=row_i, column=col + 1, sticky="ew", pady=3, padx=(0, 12))
        hint_var = tk.StringVar()
        ttk.Label(win, foreground="#666", wraplength=840, padding=(10, 0),
                  textvariable=hint_var).pack(anchor="w")
        ttk.Label(
            win, foreground="#666", wraplength=840, padding=(10, 0),
            text="剩余留空时，若总额与已用都填了会自动推导剩余；额度数字"
                 "不预填，未录入就显示未录入。提取规则（URL/选择器/正则）"
                 "只配置并随同步文件走；Muse 额度由安卓端登录后自动获取并同步过来，电脑版手动校准。正则模板只是"
                 "示例，未在真实平台验证，需登录后打开额度页核对再用。").pack(
                     anchor="w")
        template_row = ttk.Frame(win, padding=(10, 4))
        template_row.pack(fill="x")
        ttk.Label(template_row, text="正则模板示例：").pack(side="left")
        template_var = tk.StringVar()
        template_combo = ttk.Combobox(
            template_row, textvariable=template_var, state="readonly",
            width=52, values=[label for label, _rx in QUOTA_REGEX_TEMPLATES])
        template_combo.pack(side="left")

        def apply_template(_event=None):
            for label, rx in QUOTA_REGEX_TEMPLATES:
                if label == template_var.get():
                    vars_["quota_regex"].set(rx)
        template_combo.bind("<<ComboboxSelected>>", apply_template)

        def dash_selected():
            sel = dash_list.curselection()
            if not sel or sel[0] >= len(dash_displayed):
                return None
            return dash_displayed[sel[0]]

        def fill_form(p):
            ensure_account_fields(p)
            for key, _label, kind in field_specs:
                value = p.get(key)
                if kind == "num":
                    vars_[key].set("" if _quota_num(p, key) < 0
                                   else fmt_quota_num(value))
                elif kind == "reset":
                    vars_[key].set(fmt_ms(value))
                else:
                    vars_[key].set(value or "")
            if not vars_["quota_url"].get().strip():
                vars_["quota_url"].set(
                    quota_url_for_platform(p.get("platform_tag")))
            hint_var.set(quota_page_hint(p.get("platform_tag")))

        def refresh_dash(select_id=None):
            dash_displayed.clear()
            dash_displayed.extend(sorted_profiles(
                [p for p in store.profiles if show_quota(p)]))
            low = [p for p in dash_displayed if quota_low(p)]
            pending = [p for p in dash_displayed
                       if (p.get("approval_pending_at") or 0) > 0]
            header_var.set(f"AI 平台账号 {len(dash_displayed)} 个"
                           "（自定义账号不显示额度），"
                           f"额度将耗尽 {len(low)} 个"
                           + ("（⚠ 标红）" if low else "")
                           + (f"，⏳待审批 {len(pending)} 个（请手动处理）"
                              if pending else ""))
            dash_list.delete(0, "end")
            for p in dash_displayed:
                tag = (p.get("platform_tag") or "").strip()
                line = ("📌 " if p.get("pinned") else "") + p["name"]
                if tag:
                    line += f" [{tag}]"
                line += approval_badge(p)
                line += " · " + quota_summary(p)
                if p.get("quota_note"):
                    line += f"（{p['quota_note']}）"
                dash_list.insert("end", line)
                if quota_low(p):
                    dash_list.itemconfig("end", foreground="#C00000")
            if select_id:
                for i, p in enumerate(dash_displayed):
                    if p["id"] == select_id:
                        dash_list.selection_set(i)
                        fill_form(p)
                        return

        def on_dash_select(_event=None):
            p = dash_selected()
            if p:
                fill_form(p)

        dash_list.bind("<<ListboxSelect>>", on_dash_select)

        def save_quota():
            p = dash_selected()
            if not p:
                messagebox.showerror("出错了", "先在上面选一个账号", parent=win)
                return
            try:
                values = {}
                for key, label, kind in field_specs:
                    raw = vars_[key].get().strip()
                    if kind == "num":
                        values[key] = parse_quota_number(raw, label)
                    elif kind == "reset":
                        values[key] = parse_reset_time(raw)
                    else:
                        values[key] = raw
            except ValueError as e:
                messagebox.showerror("出错了", str(e), parent=win)
                return
            apply_quota_fields(p, values)
            store.save()
            refresh_dash(p["id"])
            refresh(p["id"])
            status_var.set(f"已保存「{p['name']}」的额度：{quota_summary(p)}")

        btns = ttk.Frame(win, padding=(10, 6))
        btns.pack(fill="x")
        ttk.Button(btns, text="保存额度", command=save_quota).pack(
            side="left", padx=(0, 8))
        ttk.Button(btns, text="关闭", command=win.destroy).pack(side="left")
        cur = selected()
        refresh_dash(cur["id"] if cur else
                     (dash_displayed[0]["id"] if store.profiles else None))

    def groups_dialog():
        win = tk.Toplevel(root)
        win.title("群组")
        win.geometry("820x580")
        win.transient(root)
        ttk.Label(
            win, foreground="#666", wraplength=780, padding=(10, 8),
            text="广播填充请在安卓端操作，电脑端可管理群组与历史。"
                 "群组成员可跨平台（Muse / Gemini / ChatGPT / 自定义混选）。"
                 "这里发的消息只记入本地历史，随同步文件合并到其他端。"
        ).pack(anchor="w")
        body_g = ttk.Frame(win, padding=(10, 0, 10, 10))
        body_g.pack(fill="both", expand=True)
        left_g = ttk.Frame(body_g)
        left_g.pack(side="left", fill="y")
        ttk.Label(left_g, text="群组列表").pack(anchor="w")
        group_list = tk.Listbox(left_g, width=30, exportselection=False)
        group_list.pack(fill="y", expand=True, pady=4)
        right_g = ttk.Frame(body_g, padding=(12, 0, 0, 0))
        right_g.pack(side="left", fill="both", expand=True)
        members_var = tk.StringVar(value="成员：（未选群组）")
        ttk.Label(right_g, textvariable=members_var,
                  wraplength=520).pack(anchor="w")
        history = tk.Text(right_g, height=16, wrap="word")
        history.pack(fill="both", expand=True, pady=(6, 6))
        history.configure(state="disabled")
        send_row = ttk.Frame(right_g)
        send_row.pack(fill="x")
        msg_var = tk.StringVar()
        ttk.Entry(send_row, textvariable=msg_var).pack(
            side="left", fill="x", expand=True, padx=(0, 6))

        def group_selected():
            sel = group_list.curselection()
            if not sel or sel[0] >= len(store.groups):
                return None
            return store.groups[sel[0]]

        def refresh_groups(select_uuid=None):
            group_list.delete(0, "end")
            for g in store.groups:
                group_list.insert(
                    "end", f"{g['name']}（{len(g.get('member_uuids', []))} 人，"
                           f"{len(g.get('messages', []))} 条消息）")
            target = None
            if select_uuid:
                for i, g in enumerate(store.groups):
                    if g["uuid"] == select_uuid:
                        group_list.selection_set(i)
                        target = g
                        break
            show_group(target)

        def show_group(g):
            history.configure(state="normal")
            history.delete("1.0", "end")
            if g:
                members_var.set(
                    "成员：" + ("、".join(group_member_names(store, g))
                               or "（无）"))
                history.insert("end", group_history_text(store, g))
            else:
                members_var.set("成员：（未选群组）")
            history.configure(state="disabled")

        def on_group_select(_event=None):
            show_group(group_selected())

        group_list.bind("<<ListboxSelect>>", on_group_select)

        def new_group():
            name = simpledialog.askstring("新建群组", "群组名称：", parent=win)
            if name is None:
                return
            if not name.strip():
                messagebox.showerror("出错了", "群组名称不能为空", parent=win)
                return
            if any(g["name"] == name.strip() for g in store.groups):
                messagebox.showerror(
                    "出错了", f"已经有叫「{name.strip()}」的群组了", parent=win)
                return
            picker = tk.Toplevel(win)
            picker.title(f"选择成员 · {name.strip()}")
            picker.geometry("420x420")
            picker.transient(win)
            ttk.Label(picker, padding=(10, 8),
                      text="勾选成员（可跨平台，Ctrl/Shift 多选）：").pack(anchor="w")
            member_list = tk.Listbox(picker, selectmode="extended",
                                     exportselection=False)
            member_list.pack(fill="both", expand=True, padx=10)
            for p in sorted_profiles(store.profiles):
                member_list.insert("end", profile_list_label(p))
            ordered = sorted_profiles(store.profiles)

            def confirm_members():
                member_uuids = [syncformat.profile_uuid(ordered[i])
                                for i in member_list.curselection()]
                try:
                    group = create_group(store, name, member_uuids)
                except ValueError as e:
                    messagebox.showerror("出错了", str(e), parent=picker)
                    return
                store.save()  # 保存可能新生成的环境 uuid
                picker.destroy()
                refresh_groups(group["uuid"])
                status_var.set(f"已建群「{group['name']}」，"
                               f"{len(member_uuids)} 名成员。")

            btns = ttk.Frame(picker, padding=10)
            btns.pack(fill="x")
            ttk.Button(btns, text="建群", command=confirm_members).pack(
                side="left", padx=(0, 8))
            ttk.Button(btns, text="取消", command=picker.destroy).pack(
                side="left")

        def delete_group():
            g = group_selected()
            if not g:
                messagebox.showerror("出错了", "先选一个群组", parent=win)
                return
            if not messagebox.askyesno(
                    "确认删除",
                    f"删除群组「{g['name']}」及其本地消息历史？", parent=win):
                return
            store.groups = [x for x in store.groups if x["uuid"] != g["uuid"]]
            store.save_groups()
            refresh_groups()
            status_var.set(f"已删除群组「{g['name']}」。")

        def send_message(_event=None):
            g = group_selected()
            if not g:
                messagebox.showerror("出错了", "先选一个群组", parent=win)
                return
            try:
                add_group_message(store, g, msg_var.get())
            except ValueError as e:
                messagebox.showerror("出错了", str(e), parent=win)
                return
            msg_var.set("")
            refresh_groups(g["uuid"])

        def export_history():
            g = group_selected()
            if not g:
                messagebox.showerror("出错了", "先选一个群组", parent=win)
                return
            path = filedialog.asksaveasfilename(
                title="导出群组历史", defaultextension=".txt",
                initialfile=f"{g['name']}-历史.txt",
                filetypes=[("文本文件", "*.txt"), ("全部文件", "*.*")],
                parent=win)
            if not path:
                return
            Path(path).write_text(group_history_text(store, g),
                                  encoding="utf-8")
            status_var.set(f"已导出群组「{g['name']}」历史到 {path}。")

        ttk.Button(send_row, text="发本地消息",
                   command=send_message).pack(side="left")
        msg_entry = send_row.winfo_children()[0]
        msg_entry.bind("<Return>", send_message)
        btns = ttk.Frame(left_g)
        btns.pack(fill="x")
        ttk.Button(btns, text="新建群组", command=new_group).pack(
            side="left", padx=(0, 6))
        ttk.Button(btns, text="删除群组", command=delete_group).pack(
            side="left")
        btns2 = ttk.Frame(right_g, padding=(0, 6, 0, 0))
        btns2.pack(fill="x")
        ttk.Button(btns2, text="导出历史为文本",
                   command=export_history).pack(side="left", padx=(0, 8))
        ttk.Button(btns2, text="关闭", command=win.destroy).pack(side="left")
        refresh_groups(store.groups[0]["uuid"] if store.groups else None)

    def proxy_pool_dialog():
        """代理池管理（v0.5.3）：节点/订阅增删、搜索筛选、测速查IP。
        账号选用节点存链接快照，订阅刷新不影响已绑账号。"""
        win = tk.Toplevel(root)
        win.title("代理池")
        win.geometry("960x660")
        win.transient(root)
        ttk.Label(
            win, foreground="#666", wraplength=920, padding=(10, 8),
            text="节点/订阅含凭据，只存本机数据目录与加密同步，不要外传。"
                 "订阅链接通常含 token 凭据，不要发给别人。"
                 "账号选用节点时存链接快照，订阅刷新后节点消失也不影响账号。"
        ).pack(anchor="w")
        body_p = ttk.Frame(win, padding=(10, 0, 10, 6))
        body_p.pack(fill="both", expand=True)

        # 左：订阅列表
        left_p = ttk.Frame(body_p)
        left_p.pack(side="left", fill="y")
        ttk.Label(left_p, text="订阅").pack(anchor="w")
        sub_list = tk.Listbox(left_p, width=26, exportselection=False)
        sub_list.pack(fill="y", expand=True, pady=4)
        surface_widgets.append(sub_list)
        sub_btns = ttk.Frame(left_p)
        sub_btns.pack(fill="x")

        # 右：搜索/筛选 + 节点列表
        right_p = ttk.Frame(body_p, padding=(12, 0, 0, 0))
        right_p.pack(side="left", fill="both", expand=True)
        filter_row = ttk.Frame(right_p)
        filter_row.pack(fill="x")
        ttk.Label(filter_row, text="搜索").pack(side="left")
        search_var = tk.StringVar()
        ttk.Entry(filter_row, textvariable=search_var, width=22).pack(
            side="left", padx=(4, 10))
        ttk.Label(filter_row, text="来源").pack(side="left")
        source_filter_var = tk.StringVar(value="全部")
        source_combo = ttk.Combobox(filter_row, textvariable=source_filter_var,
                                    values=["全部", "手动添加"],
                                    state="readonly", width=14)
        source_combo.pack(side="left", padx=(4, 10))
        ttk.Label(filter_row, text="协议").pack(side="left")
        proto_filter_var = tk.StringVar(value="全部")
        proto_combo = ttk.Combobox(filter_row, textvariable=proto_filter_var,
                                   values=["全部"], state="readonly", width=12)
        proto_combo.pack(side="left", padx=(4, 0))
        node_list = tk.Listbox(right_p, exportselection=False)
        node_list.pack(fill="both", expand=True, pady=6)
        surface_widgets.append(node_list)
        pool_result_var = tk.StringVar()
        ttk.Label(right_p, textvariable=pool_result_var, wraplength=640,
                  justify="left").pack(anchor="w")
        pool_target_var = tk.StringVar(value=IP_TARGET_LABELS[0])
        pool_target_custom_var = tk.StringVar()
        target_row = ttk.Frame(right_p)
        target_row.pack(fill="x", pady=(6, 0))
        ttk.Label(target_row, text="测速目标").pack(side="left")
        ttk.Combobox(target_row, textvariable=pool_target_var,
                     values=IP_TARGET_LABELS, state="readonly",
                     width=24).pack(side="left", padx=(4, 6))
        ttk.Entry(target_row, textvariable=pool_target_custom_var,
                  width=18).pack(side="left")
        displayed_nodes = []

        def selected_node():
            sel = node_list.curselection()
            if not sel or sel[0] >= len(displayed_nodes):
                return None
            return displayed_nodes[sel[0]]

        def selected_sub():
            sel = sub_list.curselection()
            subs = store.proxy_pool["subscriptions"]
            if not sel or sel[0] >= len(subs):
                return None
            return subs[sel[0]]

        def refresh_pool(select_node_id=None):
            pool = store.proxy_pool
            sub_list.delete(0, "end")
            for sub in pool["subscriptions"]:
                count = sum(1 for n in pool["nodes"]
                            if n["source"] == sub["id"])
                sub_list.insert("end", f"{sub['name']}（{count} 节点）")
            source_combo.configure(
                values=["全部", "手动添加"]
                + [s["name"] for s in pool["subscriptions"]])
            protos = sorted({proxypool.protocol_of(n["link"])
                             for n in pool["nodes"]})
            proto_combo.configure(values=["全部"] + protos)
            source_filter = ""
            if source_filter_var.get() == "手动添加":
                source_filter = "manual"
            elif source_filter_var.get() != "全部":
                sub = next((s for s in pool["subscriptions"]
                            if s["name"] == source_filter_var.get()), None)
                source_filter = sub["id"] if sub else ""
            proto_filter = ("" if proto_filter_var.get() == "全部"
                            else proto_filter_var.get())
            displayed_nodes.clear()
            displayed_nodes.extend(proxypool.filter_nodes(
                pool["nodes"], query=search_var.get(),
                source_filter=source_filter, protocol_filter=proto_filter))
            node_list.delete(0, "end")
            for node in displayed_nodes:
                node_list.insert(
                    "end", proxypool.node_label(node, pool["subscriptions"]))
            if select_node_id:
                for i, node in enumerate(displayed_nodes):
                    if node["id"] == select_node_id:
                        node_list.selection_set(i)
                        break
            refresh_pool_choices()

        def save_pool(select_node_id=None):
            store.save_proxy_pool()
            refresh_pool(select_node_id)

        search_var.trace_add("write", lambda *_a: refresh_pool())
        source_combo.bind("<<ComboboxSelected>>",
                          lambda _e: refresh_pool())
        proto_combo.bind("<<ComboboxSelected>>", lambda _e: refresh_pool())

        def add_single():
            link = simpledialog.askstring(
                "添加节点", "粘贴节点/代理链接（vless://、socks5:// 等）：",
                parent=win)
            if link is None:
                return
            link = link.strip()
            if not link:
                messagebox.showerror("出错了", "链接不能为空", parent=win)
                return
            try:
                ipquality.parse_proxy_link(link)  # 先验证能解析
            except ValueError as e:
                messagebox.showerror("出错了", str(e), parent=win)
                return
            name = simpledialog.askstring(
                "添加节点", "节点名称（可空，自动取链接里的名字）：",
                parent=win)
            if name is None:
                return
            node = proxypool.make_node(link, name=name)
            nodes, added, _skipped = proxypool.add_nodes(
                store.proxy_pool["nodes"], [node])
            if not added:
                messagebox.showinfo("代理池", "这个链接已在代理池里了。",
                                    parent=win)
                return
            store.proxy_pool["nodes"] = nodes
            save_pool(node["id"])
            status_var.set(f"已添加节点「{node['name']}」到代理池。")

        def add_batch():
            dlg = tk.Toplevel(win)
            dlg.title("批量添加节点")
            dlg.geometry("620x420")
            dlg.transient(win)
            ttk.Label(dlg, padding=(10, 8), wraplength=590,
                      text="每行一个节点/代理链接粘贴进来（也支持整段 "
                           "base64 订阅内容），重复链接自动跳过。").pack(
                               anchor="w")
            text = tk.Text(dlg, height=14, wrap="word")
            text.pack(fill="both", expand=True, padx=10)
            surface_widgets.append(text)

            def confirm():
                try:
                    links = proxypool.parse_pasted_links(
                        text.get("1.0", "end"))
                except ValueError as e:
                    messagebox.showerror("出错了", str(e), parent=dlg)
                    return
                new_nodes = [proxypool.make_node(link) for link in links]
                nodes, added, skipped = proxypool.add_nodes(
                    store.proxy_pool["nodes"], new_nodes)
                store.proxy_pool["nodes"] = nodes
                save_pool()
                status_var.set(f"批量添加完成：新增 {added} 个节点，"
                               f"跳过重复 {skipped} 个。")
                dlg.destroy()

            btns = ttk.Frame(dlg, padding=10)
            btns.pack(fill="x")
            ttk.Button(btns, text="添加", command=confirm).pack(
                side="left", padx=(0, 8))
            ttk.Button(btns, text="取消", command=dlg.destroy).pack(
                side="left")
            apply_appearance()

        def fetch_and_apply(sub, is_new):
            """线程拉取订阅并落池；失败明确报错。"""
            pool_result_var.set(f"正在拉取订阅「{sub['name']}」…")

            def work():
                try:
                    links = proxypool.fetch_subscription(sub["url"])
                except ValueError as e:
                    root.after(0, lambda err=e: (
                        pool_result_var.set(""),
                        messagebox.showerror("订阅拉取失败", str(err),
                                             parent=win)))
                    return
                root.after(0, apply_links, links)

            def apply_links(links):
                nodes, stats = proxypool.refresh_subscription_nodes(
                    store.proxy_pool["nodes"], sub["id"], links)
                store.proxy_pool["nodes"] = nodes
                if is_new:
                    store.proxy_pool["subscriptions"].append(sub)
                else:
                    for s in store.proxy_pool["subscriptions"]:
                        if s["id"] == sub["id"]:
                            s["updatedAt"] = proxypool.now_ms()
                save_pool()
                pool_result_var.set(
                    f"订阅「{sub['name']}」{'添加' if is_new else '刷新'}完成："
                    f"新增 {stats['added']}，保留 {stats['kept']}，"
                    f"移除 {stats['removed']} 个节点。")

            threading.Thread(target=work, daemon=True).start()

        def add_subscription():
            url = simpledialog.askstring(
                "添加订阅",
                "订阅链接（http/https，支持 base64 与明文订阅）：\n"
                "⚠ 订阅链接通常含 token 凭据，不要发给别人。",
                parent=win)
            if url is None:
                return
            name = simpledialog.askstring(
                "添加订阅", "订阅名称（可空，默认用域名）：", parent=win)
            if name is None:
                return
            try:
                sub = proxypool.make_subscription(name, url)
            except ValueError as e:
                messagebox.showerror("出错了", str(e), parent=win)
                return
            if any(s["url"] == sub["url"]
                   for s in store.proxy_pool["subscriptions"]):
                messagebox.showinfo("代理池", "这个订阅链接已添加过了。",
                                    parent=win)
                return
            fetch_and_apply(sub, is_new=True)

        def refresh_subscription():
            sub = selected_sub()
            if not sub:
                messagebox.showerror("出错了", "先在左边选一个订阅",
                                     parent=win)
                return
            fetch_and_apply(sub, is_new=False)

        def delete_subscription():
            sub = selected_sub()
            if not sub:
                messagebox.showerror("出错了", "先在左边选一个订阅",
                                     parent=win)
                return
            if not messagebox.askyesno(
                    "确认删除",
                    f"删除订阅「{sub['name']}」及其节点？"
                    "已选用这些节点的账号存的是链接快照，不受影响。",
                    parent=win):
                return
            store.proxy_pool["subscriptions"] = [
                s for s in store.proxy_pool["subscriptions"]
                if s["id"] != sub["id"]]
            store.proxy_pool["nodes"] = [
                n for n in store.proxy_pool["nodes"]
                if n["source"] != sub["id"]]
            save_pool()
            status_var.set(f"已删除订阅「{sub['name']}」及其节点。")

        def test_node():
            node = selected_node()
            if not node:
                messagebox.showerror("出错了", "先选一个节点", parent=win)
                return
            pool_result_var.set(f"「{node['name']}」测速中…")

            def set_result(text_out, _suggested):
                pool_result_var.set(f"「{node['name']}」\n{text_out}")

            try:
                choice = IP_TARGET_CHOICES[
                    IP_TARGET_LABELS.index(pool_target_var.get())]
                target = ipquality.resolve_target(
                    choice, pool_target_custom_var.get())
            except (ValueError, IndexError) as e:
                pool_result_var.set(f"⚠ {e}")
                return
            start_ip_check(node["link"], set_result, lambda _busy: None,
                           target=target)

        def delete_node():
            node = selected_node()
            if not node:
                messagebox.showerror("出错了", "先选一个节点", parent=win)
                return
            if not messagebox.askyesno(
                    "确认删除", f"从代理池删除节点「{node['name']}」？"
                    "已选用它的账号存的是链接快照，不受影响。", parent=win):
                return
            store.proxy_pool["nodes"] = [
                n for n in store.proxy_pool["nodes"]
                if n["id"] != node["id"]]
            save_pool()
            status_var.set(f"已删除节点「{node['name']}」。")

        def rename_node():
            node = selected_node()
            if not node:
                messagebox.showerror("出错了", "先选一个节点", parent=win)
                return
            name = simpledialog.askstring(
                "重命名节点", "节点名称：", initialvalue=node["name"],
                parent=win)
            if name is None:
                return
            note = simpledialog.askstring(
                "节点备注", "备注（可空）：", initialvalue=node["note"],
                parent=win)
            if note is None:
                return
            store.proxy_pool["nodes"] = proxypool.rename_node(
                store.proxy_pool["nodes"], node["id"],
                name=name, note=note)
            save_pool(node["id"])
            status_var.set(f"已更新节点「{name.strip() or node['name']}」。")

        def use_node():
            node = selected_node()
            if not node:
                messagebox.showerror("出错了", "先选一个节点", parent=win)
                return
            proxy_var.set(proxypool.account_proxy_text(node))
            for label, mapped in pool_choice_map.items():
                if mapped["id"] == node["id"]:
                    pool_choice_var.set(label)
                    break
            status_var.set(f"已选用代理池节点「{node['name']}」填入表单，"
                           "保存/创建后生效（存链接快照）。")
            win.destroy()

        for text_label, cmd in [("添加订阅", add_subscription),
                                ("刷新", refresh_subscription),
                                ("删除", delete_subscription)]:
            ttk.Button(sub_btns, text=text_label, command=cmd).pack(
                side="left", padx=(0, 6))
        node_btns = ttk.Frame(right_p, padding=(0, 8, 0, 0))
        node_btns.pack(fill="x")
        for text_label, cmd in [("添加单个", add_single),
                                ("批量粘贴", add_batch),
                                ("测速查 IP", test_node),
                                ("选用到表单", use_node),
                                ("重命名/备注", rename_node),
                                ("删除节点", delete_node),
                                ("关闭", win.destroy)]:
            ttk.Button(node_btns, text=text_label, command=cmd).pack(
                side="left", padx=(0, 6))
        refresh_pool()
        apply_appearance()

    buttons = ttk.Frame(right)
    buttons.pack(fill="x", pady=(10, 0))
    button_rows = [
        [("btn_create_open", lambda: create_profile(True)),
         ("btn_create", create_profile),
         ("btn_save", save_profile),
         ("btn_custom", custom_identity_dialog),
         ("btn_launch", lambda: do_launch()),
         ("btn_ip_check", lambda: do_launch(CHECK_URLS["ippure"])),
         ("btn_copy", copy_profile),
         ("btn_regen", regen_fingerprint),
         ("btn_delete", delete_profile)],
        [("btn_proxy_pool", proxy_pool_dialog),
         ("btn_cookie", cookie_import_dialog),
         ("btn_quota", quota_dashboard),
         ("btn_groups", groups_dialog),
         ("btn_export", export_sync),
         ("btn_import", import_sync),
         ("btn_account_sync", account_sync_dialog),
         ("btn_download_core", download_core_gui),
         ("btn_data_folder", open_data_folder)],
    ]
    for row_buttons in button_rows:
        row_frame = ttk.Frame(buttons)
        row_frame.pack(fill="x", pady=(0, 6))
        for text_key, cmd in row_buttons:
            reg(ttk.Button(row_frame, command=cmd), text_key).pack(
                side="left", padx=(0, 6))

    status_label = ttk.Label(root, textvariable=status_var, padding=(8, 4))
    muted_widgets.append(status_label)
    status_label.pack(fill="x")
    apply_appearance()
    refresh(store.profiles[0]["id"] if store.profiles else None)

    def on_close():
        # 自动同步：退出前有未推送变更则同步推送一次（最多等超时时长）
        cfg = cloudsync.load_config(store.root)
        if (cloud_dirty["value"] and cfg.get("auto")
                and cloudsync.config_ready(cfg)):
            auto_pusher.cancel()
            try:
                result = cloudsync.push(
                    cfg["worker_url"], cfg["sync_id"], cfg["password"],
                    copy.deepcopy(store.profiles),
                    copy.deepcopy(store.groups),
                    proxy_pool=copy.deepcopy(store.proxy_pool))
                cloud_record_result(store, cfg, "退出前自动上传",
                                    result["updated_at"])
            except Exception as e:
                if not messagebox.askyesno(
                        tr("sync_title"),
                        tr("sync_exit_push_failed", error=e)):
                    return
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    # 自动同步：启动后拉取合并（不阻塞界面打开）
    startup_cfg = cloudsync.load_config(store.root)
    if startup_cfg.get("auto") and cloudsync.config_ready(startup_cfg):
        root.after(300, lambda: cloud_pull_now(startup_cfg,
                                               status_var.set, auto=True))
    root.mainloop()
    return 0


if __name__ == "__main__":
    sys.exit(cli(sys.argv[1:]))
