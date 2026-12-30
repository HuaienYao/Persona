#!/bin/sh
cd "$(dirname "$0")" || exit 1
if ! command -v python3 >/dev/null 2>&1; then
  echo "没找到 python3。请从 https://www.python.org/downloads/ 安装 Python 3.10+（自带 Tkinter）。"
  read -r -p "按回车关闭…" _
  exit 1
fi
echo "千面 Persona 启动中…"
exec python3 app.py "$@"
