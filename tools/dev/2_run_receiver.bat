@echo off
rem GlobusMirror: start the PC receiver from source and keep a copy of its output in
rem tools\dev\logs\receiver.log.
call "%~dp0_env.bat"
cd /d "%ROOT%\pc-receiver"
if not exist ".venv\Scripts\python.exe" (
  python -m venv .venv
  ".venv\Scripts\python.exe" -m pip install -r requirements.txt
)
set "PATH=%LOCALAPPDATA%\Android\Sdk\platform-tools;%PATH%"
powershell -NoProfile -ExecutionPolicy Bypass -Command "& '.venv\Scripts\python.exe' -u airmirror_receiver.py %* 2>&1 | Tee-Object -FilePath '%LOGS%\receiver.log'"
pause
