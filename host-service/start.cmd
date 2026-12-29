@echo off
setlocal
cd /d "%~dp0"
setlocal
set "DOUYA_ANTHROPIC_API_KEY="
set "DOUYA_ANTHROPIC_MODEL="
set "DOUYA_ANTHROPIC_BASE_URL="
set "DOUYA_GEMINI_API_KEY="
set "DOUYA_GEMINI_MODEL="
set "DOUYA_GEMINI_BASE_URL="
chcp 65001 >nul
where.exe node.exe >nul 2>nul
if errorlevel 1 goto missing
node.exe -e "var v=process.versions.node.split('.');process.exit(+v[0]>22 || +v[0]===22 && +v[1]>=13 ? 0 : 1)" 2>nul
if errorlevel 1 goto outdated
endlocal
if exist "host-service\host.cjs" cd /d "host-service"
node.exe host.cjs
if errorlevel 1 goto failed
exit /b 0
:missing
echo 没有找到 Node.js。
goto help
:outdated
echo 当前 Node.js 版本过低或无法运行。
node.exe --version 2>nul
:help
echo 请到 https://nodejs.org/ 下载并安装 Node.js 长期支持版（至少 22.13）。
echo 安装后关闭当前窗口，重新打开豆芽电脑端。
:failed
pause
exit /b 1
