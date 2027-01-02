# 千面 Persona（电脑版 v0.5.5.1 · Windows / Mac）

千人千面——与安卓版配套的电脑端（v0.5.0 起与安卓版同名「千面 Persona」）：用你电脑上已安装的 Chrome / Edge / Brave / Chromium，
给每个账号一个相互隔离的浏览器环境，并与手机**共用同一套同步文件格式**。

- **独立数据目录**：每环境独立 `--user-data-dir`，Cookie/缓存/登录态互不干扰
- **独立代理/节点**：HTTP / HTTPS / SOCKS5（可带认证），以及
  VLESS / VMess / Trojan / Shadowsocks / Hysteria2 / TUIC / AnyTLS 节点链接
  （经 sing-box 核心本地转发，只影响这个浏览器窗口，不接管全机流量）
- **一致的指纹**：UA、语言、时区、屏幕、CPU、内存、WebGL、Canvas/Audio 噪声种子；
  从手机同步过来的环境保持**同一指纹种子与设备参数**，手机电脑身份一致
- **无账号同步**：加密导出/导入文件（AES-256-GCM），安卓/Windows/Mac 三端互通
- **账号同步（v0.5.1）**：自建 Cloudflare Worker 端到端加密同步，
  同步 ID + 密码、服务端只存密文，可开自动同步（见下）
- **外观（v0.5.1）**：深浅模式（跟随系统/浅色/深色）× 4 套主题
  （深空紫/墨黑金/海洋蓝/樱花粉）× 中英切换，菜单「设置」里调、自动保存
- **测速查 IP（v0.5.3）**：表单代理框下方点「测速查 IP」查出口 IP、
  纯净度评分（透明扣分）、住宅/机房/代理类型、原生/广播、IPPure 系数
  与到测速目标的延迟（默认按账号平台/主页：Outlook 测 outlook.live.com、自定义测主页域名，可手动切换平台或自定义域名，代理池测速同样可选）；**代理留空 = 直连测本机出口**（质量卡标注
  「直连（本机出口）」，本机设有系统代理时经系统代理发出并注明），
  填了代理/节点只走代理、失败不回退直连；时区语言与出口不一致时提醒
  并可一键套用地区预设。节点测速需先下载 sing-box 核心
- **代理池（v0.5.3）**：管理节点与订阅（base64/明文订阅、刷新、搜索筛选、
  单个测速），账号表单可从代理池选节点（存链接快照）；代理池随同步
  导出/导入与账号同步一起走
- 只依赖 Python 标准库，不用 `pip install` 任何东西（AES-GCM 为内置纯 Python 实现）

> **时区说明（v0.2.1）**：时区设置只改浏览器报告的时区（Intl、Date.toString、getTimezoneOffset 等，自查页有四项实测可核对）。Google 搜 `my time zone` 这类结果是按**出口 IP 的地理位置**在服务端生成的，改时区不会变——想让它显示东京，必须给该环境配日本代理/节点，不能直连。

> **BrowserScan 怎么读（v0.2.1）**：
> - **IP Time Zone** 是出口 IP 的地理位置时区，**Time Zone** 是浏览器报告的时区，
>   两项不是一回事；想两项一致就给环境配对应地区代理/节点。
> - **language** 项读的是 **Accept-Language 请求头**。电脑版启动时带了
>   `--lang=环境语言`，请求头一般会跟随环境语言；安卓版 WebView 改不了请求头，
>   那边显示系统语言是已知限制。
> - **Browser** 版本：新建/换指纹时会自动检测本机 Chrome/Edge 真实版本并对齐
>   （Sec-CH-UA 请求头带的是真机版本、改不了，模板版本差太远会被标红）。
>   已有环境在「自定义环境信息」里有一键对齐按钮，
>   命令行可用 `python app.py custom 环境名 --align-chrome`。

## 两个类别（选一个）

| 类别 | 包 | 大小 | 适用 |
|---|---|---|---|
| 轻量版 | `fingerprint-browser-desktop.zip` | 约 100–200KB | 已装 Python 3.10+，或愿意装；Win/Mac/Linux 通用 |
| 绿色免装版（Windows） | `persona-desktop-windows-portable.zip` | 几十 MB（带 Python 运行时） | 不想装 Python：解压双击 `千面.exe` |
| 绿色免装版（Mac Apple Silicon） | `persona-desktop-macos-arm64.zip` | 约 15MB（arm64 原生运行时，M 系列芯片推荐，启动快） | 不想装 Python：解压双击 `千面.app` |
| 绿色免装版（Mac 通用） | `persona-desktop-macos-portable.zip` | 约 28MB（双架构运行时，Intel Mac 用这个） | 不想装 Python：解压双击 `千面.app` |

绿色版仍需本机有 Chrome / Edge（浏览器不打包）；sing-box 核心仍不预装，
用到节点时在界面里点「下载 sing-box 核心」按需下载（官方源 + 校验）。
绿色版无代码签名证书，首次打开会有未知开发者警告，放行方法见包内
`README-先看我.md`（Windows：SmartScreen「更多信息」→「仍要运行」；
Mac：右键 `千面.app` →「打开」，或系统设置「隐私与安全性」→「仍要打开」）。

数据兼容：三类包数据格式完全相同。轻量版数据在程序旁 `data/`；
绿色 Windows 版数据在 `千面.exe` 旁 `data/`（整个文件夹一起移动）；
绿色 Mac 版数据在 `~/Library/Application Support/千面 Persona/data/`。
迁移 = 关掉程序后把旧 `data/` 里的内容整体拷到新位置（账号、Cookie、
代理池、同步配置都在里面；含代理凭据明文，别外传）。

## 安装与运行（轻量版）

### Windows

1. 装 [Python 3.10+](https://www.python.org/downloads/)，安装时勾选
   *Add python.exe to PATH*，tcl/tk 保持默认勾选；装好 Chrome 或 Edge。
2. 解压本包，双击 `启动.bat`。
3. 双击后会打开卡片式管理窗口（与手机版同风格）。浏览器路径一般
   自动识别；找不到就在「设置」里手动填
   `C:\Program Files\Google\Chrome\Application\chrome.exe`。

### macOS（Intel 与 Apple Silicon 都支持）

1. 装 Python 3.10+（python.org 官方包）和 Chrome 或 Edge。
2. 解压后双击 `start.command`。若提示「无法打开，因为来自身份不明的开发者」
   （Gatekeeper）：右键点 `start.command` →「打开」→ 再点「打开」；
   或在终端执行 `chmod +x start.command && ./start.command`。
3. Apple Silicon / Intel 会自动识别，下载 sing-box 核心时自动选对架构包。

### Linux

`./start.sh`（需 Chrome/Chromium；旧 Tk 界面加 `--tk`，需 python3-tk）。

## 使用

1. 填环境名称，选**地区**（必须和代理 IP 所在地一致），填代理或节点链接，
   点「新建环境」。
2. 选中环境点「启动环境」。先点「打开 IP 检测」确认 IP/时区/语言对得上，
   再注册/登录账号。
3. 一个账号固定一个环境、一个 IP；环境建好别乱改地区/指纹。

### 自定义环境信息（v0.2.0 新增）

选中环境后点「自定义环境信息」：

- **地区预设**一键套用（美国东部/中部/西部、日本、新加坡、中国香港/台湾/大陆、
  英国、德国、澳大利亚、加拿大、韩国），时区+语言+languages 成套对齐；
  主界面改地区也只套用预设，不再整套重随机指纹；
- **时区**可从常用列表选或手动输入 IANA 时区名（如 `Asia/Tokyo`，保存时校验）；
  **语言**可选手输（如 `ja-JP`），languages 自动生成；
- **机型模板**（与安卓端同一批 12 款 Pixel/三星/小米/一加等）一键套用，
  屏幕/DPR/CPU/内存/WebGL/UA 成套跟随，套用后环境变为安卓身份，
  与手机同步后身份一致；
- **高级项**可手动改品牌/机型/安卓版本/Chrome 版本/UA/屏幕/DPR/CPU/内存/
  WebGL/指纹种子（可重新随机）；
- 语言与时区地区不一致时有提醒（不强制阻止）。

命令行同样可改，例如：

```bash
python app.py custom 环境名 --region jp --device "Pixel 8" --screen 400x900
python app.py custom 环境名 --timezone Asia/Tokyo --language ja-JP --seed 12345
```

### 叠号式账号 / 额度 / 群组（v0.3.0 新增）

每个环境就是一个账号，带平台标签、主页、置顶与额度信息，与安卓端共用
同一套同步格式（旧文件无这些字段时自动用默认值，平台标签留空不强改）：

- **平台预设**：Muse（https://muse.ai/）、Gemini
  （https://gemini.google.com/）、ChatGPT（https://chatgpt.com/）+ 可手输
  自定义平台。新建默认 Muse；选预设自动填主页，你手改过的主页不会被覆盖。
  账号列表可按平台筛选（全部 / Muse / Gemini / ChatGPT / 其他），
  置顶账号排在前面，列表直接显示平台标签与额度摘要，额度将耗尽的标红 ⚠。
- **额度看板**：点「额度看板」汇总账号总数、将耗尽数，逐账号看
  剩余 / 已用 / 总额 / 单位（% 或 tokens 等）/ 重置时间 / 备注，
  选中即可编辑保存。剩余留空但总额与已用都填了，会自动推导剩余。
  将耗尽判定：剩余 ≤ 你设的阈值，或剩余占比 < 10%。
- **额度录入边界**：电脑版是**手动录入 + 提取规则配置**（额度页 URL /
  CSS 选择器 / 正则随同步文件走，由安卓端执行抓取）。额度数字不预填，
  未录入显示「未录入」。**三平台都没有可预置的公开额度抓取页**：
  Muse 用量在 muse.ai 登录后设置「通用」→「使用情况」页内面板
  （`/subscriptions` 跳转帮助中心、无数字）；电脑版不能从当前页抓取，
  请在安卓端打开使用情况面板点「从当前页面抓取」，或在此手动录入。
  Gemini 用量在账号/订阅设置、ChatGPT 用量/限额在设置里看，同样
  手动录入。看板里有正则模板示例（未在真实平台验证），规则需你登录后
  在能看到数字的页面核对再填，填错只会抓不到，不会乱填数字。
- **群组**：点「群组」建群（成员可跨平台混选）、看本地消息历史、
  发本地消息、导出历史为文本文件。**广播填充请在安卓端操作**——电脑版
  浏览器窗口内填充不可靠，所以电脑端只管理群组与历史；消息随同步文件
  在三端按 id 去重合并。
- **待审批提醒**：账号若有待处理的审批（如 Muse 对话审批卡），安卓端
  检测到后会在同步数据里标记，电脑版账号列表与额度看板显示「⏳待审批」
  徽标提醒。**审批只能你手动点**：本应用只检测提醒，**不自动点击 /
  模拟点击 / 绕过任何审批**。

> **Gemini / ChatGPT 登录风控提醒**：这两家登录风控严，请坚持
> **一号一环境一 IP**，环境建好后不要频繁切换出口 IP / 地区，
> 语言时区与 IP 所在地保持一致；新环境先打开 IP 检测确认再登录。

命令行同样可管额度与群组：

```bash
python app.py quota                       # 汇总全部账号额度
python app.py quota 账号1 --used 95 --total 100 --note 周额度 --reset-at "2027-01-01 09:00"
python app.py custom 账号1 --platform Gemini --pinned
python app.py groups                      # 列出群组
python app.py groups --history 群名        # 看本地消息历史
```

代理/节点填法（代理输入框都支持）：

```
http://user:pass@1.2.3.4:8080
https://user:pass@proxy.example.com:8443
socks5://user:pass@1.2.3.4:1080
vless://…  vmess://…  trojan://…  ss://…  hysteria2://…  tuic://…  anytls://…
1.2.3.4:8080            （host:port，按 HTTP 代理）
1.2.3.4:8080:user:pass
```

也可以直接粘贴 sing-box outbound JSON（高级模式）。

**节点需要 sing-box 核心**：点界面「下载 sing-box 核心」，会从 SagerNet 官方
GitHub Releases 下载适合本机系统/架构的版本（约 30 MB）、校验 SHA-256 后
放到程序目录 `sing-box/`。不会静默下载；已装 sing-box 并在 PATH 里也可直接用。
核心只在启动节点环境时运行，浏览器窗口关闭后自动停止；本地只开
127.0.0.1 SOCKS 入站，不用 TUN、不改系统代理。核心启动失败时不会退回直连。

## 手机 ⇄ 电脑同步（无账号，导出/导入）

v0.1 只做加密文件同步，不连任何服务器：

1. 一端点「导出同步」，设密码，保存 `.fbrowser` 文件
   （默认 AES-256-GCM 加密；明文导出会警告）。
2. 用微信/Telegram/网盘/U 盘把文件传到另一端。
3. 另一端点「导入同步」，选文件，输密码，看预览（新增/冲突数量），
   选冲突策略：覆盖或保留本机（命令行还支持另存副本）。
4. 导入的环境指纹种子、设备参数、代理/节点、书签与手机上一致。

同步内容：环境 UUID、名称/备注、指纹种子与设备参数、代理与节点配置、
书签、最后 URL、访问过的域名、可收集的 Cookie，以及 v0.3.0 的账号信息
（平台标签/主页/置顶/额度与提取规则/待审批标记）和群组（含本地消息历史，
合并时消息按 id 去重）。同步格式仍为 v1 向后兼容扩展：旧版应用会忽略
这些新字段，旧文件导入新版自动补默认值。
电脑端导入的 Cookie 会在该环境下次启动时由扩展写入浏览器。

**登录态的现实**：安卓端只能按访问过的域名收集 Cookie，
LocalStorage/IndexedDB 无法导出；电脑端导出暂不收集 Cookie
（Chrome Cookie 库加密存储）。所以同步保证的是环境身份 + 代理完整，
个别站点可能仍需重新登录，不要指望 100% 迁移登录态。

同步格式 v1（`.fbrowser`，JSON 带 format/version/UUID/updatedAt）三端一致。

## 账号同步（v0.5.1，自建 Cloudflare Worker）

不想手动传文件时，用自建 Worker 同步：数据在本机加密后才上传，
服务端只存密文和 token 哈希，看不到你的环境/代理/密码。

1. **先部署 Worker**：按配套 Worker 包的 README 部署到你自己的
   Cloudflare 账号，拿到 Worker 地址（如 `https://xxx.workers.dev`）。
2. 点主界面「账号同步」：填 Worker 地址，点「生成」随机生成一个
   同步 ID（或自己填 8–64 位字母/数字/_/-），设同步密码，保存配置。
3. 另一端（安卓/另一台电脑）填**同一个** Worker 地址、同步 ID 和密码。
4. 一端点「上传（推送）」，另一端点「下载（拉取合并）」。
   合并按环境 UUID + updatedAt：较新者覆盖、较旧保留本机、新环境新增；
   群组消息按 id 去重合并。「检查状态」可看远端何时由哪端上传。
5. **自动同步**：对话框里勾选后，程序启动自动拉取合并，数据变更后
   节流推送（约 8 秒安静期合并成一次），退出前有未推送变更会再推一次。

命令行同样可同步（参数填了会保存到本地配置，之后可省略）：

```bash
python app.py sync-push --url https://xxx.workers.dev --id 你的同步ID --password 你的密码 --auto
python app.py sync-pull
python app.py sync-status
```

**安全说明（重要）**：

- 同步密码同时用于派生访问 token 和加密数据（AES-256-GCM，
  与导出文件同一套）。**密码丢失不可恢复**——服务端只有密文，
  没有任何找回渠道；同步 ID 和密码都要自己记好（建议存密码管理器）。
- 改密码等于换一套 token，旧数据无法用新密码访问；要换密码先在
  旧密码下下载合并，再用新密码重新上传。
- 本机保存的同步密码不明文落盘：用数据目录里的本地随机密钥文件
  `.cloudsync.key`（权限 600）加密后存 `cloudsync.json`。
  但拿到整个数据目录的人仍能解出密码——数据目录本来就含代理凭据，
  请整体保管，不要外传、不要放公开网盘。
- Worker 地址必须 https（http 仅允许 localhost 本地调试）。

## 外观设置（v0.5.1）

菜单「设置」里三项，互相独立、自动保存（`data/config.json`）：

- **深浅模式**：跟随系统 / 浅色 / 深色。跟随系统靠标准库探测
  （macOS 系统外观、Windows 注册表、Linux gsettings），
  Tkinter 本身读不到；探测不到时默认浅色。切换系统深浅后
  需重启程序或重选一次才生效（不做实时监听）。
- **主题**：深空紫（默认）/ 墨黑金 / 海洋蓝 / 樱花粉，
  强调色、按钮 hover/选中色、标题栏配色随之变化，与深浅任意组合。
- **语言**：中文 / English，覆盖主要界面文案（主窗口、菜单、
  账号同步对话框）；环境详情、额度/群组等深层文案暂仍中文。

## 命令行（可选）

```bash
python app.py list
python app.py create 账号1 --region jp --os windows \
    --proxy "vless://…" --url https://example.com/register
python app.py launch 账号1 --check ippure
python app.py download-core
python app.py export --out sync.fbrowser --password 你的密码
python app.py import sync.fbrowser --password 你的密码 --policy overwrite
python app.py sync-push --url https://xxx.workers.dev --id 同步ID --password 你的密码
python app.py sync-pull
python app.py sync-status
python app.py delete 账号1
```

`--policy`：`keep` 保留本机 / `overwrite` 覆盖 / `copy` 另存副本。

## 数据在哪

程序旁边的 `data/`：`profiles.json` 环境配置（**代理/节点凭据明文**，
只放自己电脑，别外传），`groups.json` 群组与本地消息历史，
`config.json` 浏览器路径与外观设置，
`cloudsync.json` 账号同步配置（密码加密保存）+ `.cloudsync.key` 本地密钥，
`profiles/<id>/` 每环境浏览器数据，
`extensions/<id>/` 自动生成的指纹扩展，`sing-box/` 下载的核心（如有）。

## 局限（先说清楚）

扩展注入 + 启动参数方案，不是改浏览器内核：字体列表、TLS 指纹（JA3）、
真实 GPU 深层参数改不了，注入脚本有被深检测识破的可能。
从手机同步的安卓身份在电脑 Chrome 上会呈现手机 UA/屏幕参数，
这是「同一环境身份一致」的取舍；想要桌面身份请在电脑端新建环境再同步回手机。

指纹只是隔离的一层：注册仍需每环境独立干净的代理 IP，语言/时区与 IP 一致。
不做验证码/手机验证绕过，不做批量注册自动化，注册请手动完成。

## 常见问题

**启动没反应/找不到浏览器**：界面顶部手动填 Chrome 可执行文件路径
（Win: `chrome.exe`；Mac: `/Applications/Google Chrome.app/Contents/MacOS/Google Chrome`）。

**节点环境启动失败**：先点「下载 sing-box 核心」；再检查链接是否完整、
节点是否可用。报错会显示 sing-box 的配置校验信息。

**Mac 双击没反应**：见上面 Gatekeeper 说明；或终端 `python3 app.py` 看报错。

**两个环境打开成同一窗口**：浏览器路径别填快捷方式，填 exe/本体路径。


> v0.5.0：品牌「千面 Persona」；额度摘要带文本进度条（████░░░░ 80%）。Muse 额度自动获取在安卓端执行，同步过来后电脑版看板直接显示，电脑版可手动校准。
>
> v0.5.1：账号同步（自建 Cloudflare Worker，端到端加密，手动/自动推送拉取，CLI `sync-push`/`sync-pull`/`sync-status`）；外观设置（深浅模式跟随系统/浅/深 × 深空紫/墨黑金/海洋蓝/樱花粉 4 套主题 × 中英切换，菜单「设置」）。
>
> v0.5.3：测速查 IP（代理留空直连测本机出口、填代理只走代理不回退，查出口纯净度/类型/原生广播/IPPure 系数/Muse 延迟，时区语言不一致提醒+一键套用地区预设）；代理池（节点/订阅管理、base64/明文订阅、搜索筛选、账号表单选节点存快照，随同步导出/导入与 Cloudflare 同步）。
