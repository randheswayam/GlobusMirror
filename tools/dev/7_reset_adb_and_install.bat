@echo off
rem GlobusMirror: reset adb and install with time limits. Log: tools\dev\logs\install_fix.log
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0install_tools.ps1"
echo.
echo Done. Tell Claude what this window says.
pause
