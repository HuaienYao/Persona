@echo off
chcp 65001 >nul
title 千面 Persona
echo 千面 Persona 启动中…
cd /d %~dp0
where py >nul 2>nul
if %errorlevel%==0 (
  py -3 app.py
) else (
  python app.py
)
if %errorlevel% neq 0 (
  echo.
  echo 启动失败。最常见原因：没装 Python，或安装时没勾选 tcl/tk。
  echo 请到 https://www.python.org/downloads/ 下载安装，勾选 "Add python.exe to PATH"。
  pause
)
