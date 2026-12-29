@echo off
rem SPDX-License-Identifier: GPL-3.0-or-later
setlocal EnableExtensions DisableDelayedExpansion
set "NODE_OPTIONS="
set "NODE_PATH="
set "NODE_V8_COVERAGE="
set "NODE_COMPILE_CACHE="
set "NODE_REDIRECT_WARNINGS="
set "NODE_INSPECT_RESUME_ON_START="
set "NODE_DEBUG="
set "NODE_DEBUG_NATIVE="
set "NODE_REPL_HISTORY="
set "NODE_TLS_REJECT_UNAUTHORIZED="
chcp 65001 >nul
cd /d "%~dp0" || goto missing
if not exist "%~dp0runtime\node.exe" goto missing
if not exist "%~dp0host-service\portable.cjs" goto missing
"%~dp0runtime\node.exe" --no-global-search-paths --require "%~dp0host-service\portable.cjs" "%~dp0host-service\host.cjs" %*
if errorlevel 1 goto failed
exit /b 0
:missing
echo 请在本地完整解压豆芽电脑端，保留 runtime 目录。
:failed
echo 请确认已下载适合这台电脑的 Windows 版本。
pause
exit /b 1
