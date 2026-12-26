@echo off
setlocal
cd /d "%~dp0"
chcp 65001 >nul
where.exe node.exe >nul 2>nul
if errorlevel 1 (
  echo 请先从 https://nodejs.org 安装 Node.js 长期支持版，然后重新打开。
  pause
  exit /b 1
)
if exist "host-service\host.cjs" cd /d "host-service"
node.exe host.cjs
if errorlevel 1 pause
