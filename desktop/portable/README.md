# 绿色免装版构建说明

产物（不进仓库，放交付目录）：
- `persona-desktop-windows-portable.zip`：`千面.exe`（Go 启动器，带千面图标）
  + `app/`（程序源码）+ `runtime/`（Python 3.12 运行时），数据在 exe 旁 `data/`。
- `persona-desktop-macos-arm64.zip`：`千面.app`（Apple Silicon 专用，
  单 arm64 运行时，启动快，M 系列推荐）。
- `persona-desktop-macos-portable.zip`：`千面.app`（Apple Silicon + Intel
  双架构运行时，启动脚本按 `uname -m` 选择，Intel Mac 用），数据在
  `~/Library/Application Support/千面 Persona/data/`。
- 轻量版 `fingerprint-browser-desktop.zip` 也由同一脚本打包。

## 构建前置（官方源 + 哈希校验）

工作目录 `~/workspace/.portable-build/`（脚本内 BUILD 路径）：

1. Python 运行时：astral-sh/python-build-standalone 官方 Release
   （构建时用 20261215 / CPython 3.12.16）的
   `x86_64-pc-windows-msvc`、`aarch64-apple-darwin`、
   `x86_64-apple-darwin` 三个 `install_only.tar.gz`，用同 Release 的
   `SHA256SUMS` 校验后解到 `x-win/`、`x-mac-arm/`、`x-mac-x64/`。
2. 千面图标：由 `qianmian-icon.png` 生成 `qianmian.ico` / `qianmian.icns`
   （Pillow）。
3. Windows 启动器：官方 Go 工具链（go.dev，校验 sha256）+
   `goversioninfo` 生成图标资源后
   `GOOS=windows GOARCH=amd64 go build -ldflags "-s -w -H windowsgui"`
   编 `launcher/main.go` 为 `千面.exe`。
4. 跑 `python3 build_portable.py all`（深裁运行时 pip/Tk/unittest 等、
   程序字节码预编译，
   中文文件名带 UTF-8 标志打包，保留 Mac 符号链接/可执行位）。

无代码签名证书：Windows SmartScreen / Mac Gatekeeper 首次打开需手动放行，
方法写在各包 `README-先看我.md`。Chrome/Edge 不打包；sing-box 核心仍按需下载。
