<div align="center">

<img src="assets/icon.png" width="128" alt="千面 Persona 图标">

# 千面 · Persona

**千人千面，每个账号一张独立的脸。**
*One device, a thousand faces — a lightweight fingerprint browser for multi-account management.*

安卓指纹浏览器 + Windows/macOS 电脑配套 · 不限环境 · 强隔离 · 占用极小 · 无账号无遥测

[![Version](https://img.shields.io/badge/version-v0.5.5.1-6d4bd8)](#版本历程)
[![Android](https://img.shields.io/badge/Android-8.0%2B-3ddc84)](#安装)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue)](#许可证)

</div>

---

## 这是什么

千面 Persona 是为**注册和管理多个账号**而做的指纹浏览器，目标平台 Muse / Gemini / ChatGPT 等 AI 服务。每个账号一个独立环境：独立的 Cookie/存储隔离、独立的设备指纹身份、独立的代理出口，互不关联。安卓端基于系统 WebView（不打包 Chromium 内核），lite 版 APK 仅约 0.2 MB；电脑版与安卓共用同一套加密同步格式，环境身份在三端保持一致。

> 截图：账号首页 / 沉浸全屏 / 额度看板（待补充，欢迎 PR）

## 功能

- **不限环境数量**：每环境独立 WebView 多 Profile，Cookie / LocalStorage / IndexedDB / Service Worker 完全隔离；删除环境即删除其全部数据。
- **指纹伪装**：固定种子生成内部一致的设备身份（机型、UA、语言、时区、屏幕、DPR、CPU、内存、WebGL、Canvas/Audio 噪声、WebRTC 中和）；时区覆盖 Intl/Date 格式化与夏令时；Chrome 版本自动对齐真机 WebView。
- **环境自定义**：13 个地区预设（时区+语言成套对齐）、12 款机型模板、时区/语言/UA/屏幕等高级项手改，不一致时给出提醒。
- **测速查 IP + 代理池（v0.5.3）**：新建/编辑账号粘贴链接后经代理实际出口探测，叠号式质量卡（链路/延迟/出口 IP/纯净度评分环/住宅·机房·原生判定），测速目标默认按账号平台/主页（Outlook 测 outlook.live.com、自定义测主页域名），可手动切换平台或自定义域名，数据源 IPPure 官方接口 + ip-api/ipwho.is/ipapi.co 四源交叉、失败降级不编造，绝不直连回退；代理池支持单节点/批量/订阅（base64+明文）管理与账号选节点（链接快照），随加密同步。
- **代理与节点**：直连 / HTTP / HTTPS / SOCKS5（可带认证）；full 版内嵌 sing-box 内核，支持 VLESS / VMess / Trojan / Shadowsocks / Hysteria2 / TUIC / AnyTLS 分享链接与高级 JSON。本地 SOCKS 入站，不走 VPN/TUN，不与系统代理客户端冲突；代理失败绝不回退直连。
- **叠号式多账号**：账号卡片首页（平台色标、额度进度条、在线/待审批/自动允许徽标）、保活池默认 3 个账号同时在线（不同出口的后台账号自动暂停，防串代理）、本地群聊广播填充（填入输入框，用户确认后逐个发送）、审批卡检测提醒与可选 **Muse 全自动审批**（默认关闭，用户可按全局或单账号自行开启，自动点击允许并记录日志）。
- **额度自动获取**：Muse 账号登录后、刷新、切回时后台静默读取使用情况，接口直读优先，更新额度看板进度条（绿/黄/红分级、重置日期、额外额度）。
- **多端同步**：密码加密的导出/导入文件（AES-256-GCM + PBKDF2-HMAC-SHA256），安卓 / Windows / macOS 同格式，UUID 合并与冲突处理。
- **自建账号同步**：可选部署自己的 Cloudflare Worker + D1（见 [`cloudflare-sync-worker/`](cloudflare-sync-worker/)），同步 ID + 密码、端到端加密，服务端只存密文；安卓与电脑版均支持上传/下载/自动同步。
- **界面**：沉浸全屏网页 + 可拖动悬浮球、底部抽屉菜单；暗黑模式三档（跟随系统/浅色/深色）、4 套主题（深空紫/墨黑金/海洋蓝/樱花粉）、中英双语切换。
- **隐私**：无账号、无遥测、无广告、无验证码绕过。

## 安装

### 安卓

| | lite 版 | full 版 |
|---|---|---|
| APK 大小 | 约 0.2 MB | 约 27 MB（安装后约 85 MB） |
| 直连 / HTTP / HTTPS / SOCKS5 | ✅ | ✅ |
| sing-box 节点（VLESS/VMess 等） | ❌ | ✅ |

安装包在 [`releases/`](releases/) 目录。两版同包名（`com.hirosi.fpbrowser`）同签名，可覆盖安装切换、数据保留。要求 Android 8.0+；full 版仅 arm64-v8a。APK 为自签名侧载，不在应用商店上架：下载后点开安装，按系统提示允许「安装未知应用」即可。

> 历史版本说明：开发过程中各版本 APK 以同名文件覆盖交付，未单独留存；版本演进见 [CHANGELOG.md](CHANGELOG.md)。

### 电脑版（Windows / macOS）

分两个类别，数据格式完全相同、可互拷迁移：

| 类别 | 包 | 大小 | 适合 |
|---|---|---|---|
| 轻量版 | `fingerprint-browser-desktop.zip` | 约 100–200KB | 已装 Python 3.10+：解压后 Windows 双击 `启动.bat`，macOS 双击 `start.command`；Win/Mac/Linux 通用 |
| 绿色免装版（Windows） | `persona-desktop-windows-portable.zip` | 约 18MB（带 Python 运行时） | 不想装 Python：解压双击 `千面.exe` |
| 绿色免装版（Mac Apple Silicon） | `persona-desktop-macos-arm64.zip` | 约 15MB（arm64 原生运行时） | 不想装 Python：解压双击 `千面.app`，M 系列芯片推荐、启动快 |
| 绿色免装版（Mac 通用） | `persona-desktop-macos-portable.zip` | 约 28MB（双架构运行时） | Intel Mac 用这个 |

绿色版无代码签名，首次打开会有未知开发者警告，放行方法见包内 README。两类都使用本机 Chrome/Edge（浏览器不打包），每环境独立数据目录与代理；节点功能按需下载官方 sing-box 核心（用户点击确认后下载并校验 SHA-256）。界面为与手机版同审美的卡片式 Web UI，支持测速查 IP（含直连）、代理池、额度自动获取、审批提醒与 Muse 自动审批、群聊广播填充。

## 使用说明

1. **新建账号**：首页右下角「＋新建账号」，选平台预设（Muse / Gemini / ChatGPT / 自定义），可在创建时选地区预设/时区/语言/机型（不选则随机，创建时定型、首次打开前生效）；「创建并打开」直接进账号，「仅创建」停留在列表、先配好代理再首次登录。
2. **配代理**：长按账号 → 编辑 → 代理。填 HTTP/HTTPS/SOCKS5 地址或粘贴节点分享链接。**一号一环境一 IP**，时区/语言与出口地区对齐，注册后不要频繁换地区。
3. **自定义环境**：编辑 →「环境信息」，地区预设一键对齐时区语言，机型模板成套切换，高级项可手改。
4. **自查**：菜单「指纹自查页」核对 UA/时区/语言/Canvas/WebGL 是否随环境变化且稳定。注意 Google「my time zone」等结果按出口 IP 定位，改浏览器时区不会变，需配对应地区代理。
5. **额度**：Muse 账号登录后自动获取，看板与卡片以进度条显示；Gemini/ChatGPT 无公开用量页，手动录入。
6. **同步**：菜单「导出同步」设密码生成加密文件，另一台设备「导入同步」选文件输密码，按 UUID 合并（保留本机/覆盖/另存副本）。导出文件可能含节点凭据与登录 Cookie，务必加密并妥善保管。
   - **账号同步（Cloudflare）**：按 [`cloudflare-sync-worker/README.md`](cloudflare-sync-worker/README.md) 部署自己的 Worker + D1（免费、无需域名），把 workers.dev 地址填进 App「账号同步」，各端设相同同步 ID 与密码即可上传/下载/自动同步。数据端到端加密，服务端只见密文；**密码丢失数据不可恢复**。
7. **群聊**：建本地群组拉多个账号，广播消息填入各账号输入框，逐个确认发送。

## 架构与已知限制

如实说明，避免误用：

- 安卓端是**系统 WebView + JS 层指纹伪装 + 多 Profile 数据隔离**，不是 Chromium 内核级指纹浏览器。`X-Requested-With` 包名请求头、Accept-Language 请求头、TLS 指纹无法改写，真实 GPU 渲染特征可能泄露。
- 每个账号仍需独立、干净的代理 IP；指纹伪装不能替代 IP 隔离。建议先用小号测试。
- Cookie 导出受系统限制（只能按已访问域名收集），LocalStorage/IndexedDB 无法完整迁移，个别站点导入后可能需要重新登录。
- WebView 的 ProxyController 是全局的：不同出口的后台账号会暂停以防串代理，代价是后台不收消息。
- 额度接口直读靠首次监听页面请求学习接口地址；平台改版可能失效，此时自动回退页面导航读取。
- 不做验证码绕过、批量注册自动化；审批默认只提醒不自动点击，用户可在设置中按需开启 Muse 全自动审批（仅限 `muse.ai` 且带防误点校验与审计日志）。

## 构建

安卓端为纯 Java、程序化 UI，不依赖 Gradle/Kotlin，手动 `aapt2`/`javac`/`d8`/`zipalign`/`apksigner` 构建：

```bash
cd android
./build.sh lite   # 或 full / both
```

需要 JDK 17 与 Android SDK（platform 34、build-tools）。full 版需要 sing-box 官方 `libbox`（arm64）放入对应目录，详见 `android/README.md`。签名密钥不在仓库内，请自备 keystore。

电脑版为 Python 标准库实现，`python3 app.py` 直接运行：默认打开与手机版同审美的卡片式 Web UI（本地 127.0.0.1 随机端口 + token 校验，Chrome/Edge `--app` 窗口），旧 Tk 界面可用 `--tk` 回退；经 CDP 支持 Muse 额度自动获取、审批卡检测提醒与可选 Muse 自动审批、群聊广播填充（只填不发）。测试：

```bash
cd desktop && python3 -m unittest discover tests
```

## 版本历程

见 [CHANGELOG.md](CHANGELOG.md)。当前版本 **v0.5.5.1**（2026-12-31）。

## 许可证

本项目以 **GPL-3.0** 发布。full 版内嵌 [sing-box](https://github.com/SagerNet/sing-box) 内核（GPL-3.0，SagerNet），其源码与许可证见上游仓库；电脑版按需下载的 sing-box 核心同样来自官方发布。

## 免责声明

本软件仅供个人账号管理与学习研究使用。使用者应遵守各平台服务条款与当地法律法规；因多账号使用导致的账号限制、封禁或其他后果由使用者自行承担。软件按「现状」提供，不作任何担保。

---

<div align="center"><sub>千面 Persona · Qianmian — 千人千面，每个账号一张独立的脸</sub></div>
