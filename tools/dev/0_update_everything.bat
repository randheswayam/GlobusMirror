@echo off
rem GlobusMirror: one click to update everything.
rem  1. Android unit tests + build the phone app, 2. install it on the USB phone,
rem  3. rebuild pc-receiver\dist\GlobusMirror.exe, 4. start the receiver.
rem Logs: tools\dev\logs\ and pc-receiver\dist\logs\
call "%~dp0_env.bat"
cd /d "%ROOT%"
echo [1/4] Building and testing the phone app...
echo === %date% %time% === > "%LOGS%\build.log"
call gradlew.bat --console=plain testDebugUnitTest assembleDebug >> "%LOGS%\build.log" 2>&1
if errorlevel 1 (
  echo BUILD_RESULT=FAILED >> "%LOGS%\build.log"
  echo Phone app build FAILED. Tell Claude "build failed".
  pause
  exit /b 1
)
echo BUILD_RESULT=OK >> "%LOGS%\build.log"
copy /y "app\build\outputs\apk\debug\app-debug.apk" "%~dp0GlobusMirror-debug.apk" >nul

echo [2/4] Installing on the phone (keep it unlocked, tap Install if asked)...
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0install_tools.ps1"

echo [3/4] Rebuilding the PC receiver (GlobusMirror.exe)...
taskkill /im GlobusMirror.exe /f >nul 2>&1
cd /d "%ROOT%\pc-receiver"
".venv\Scripts\python.exe" -m PyInstaller --noconfirm --onefile --windowed --name GlobusMirror --collect-all av --collect-all sounddevice --hidden-import zeroconf._utils.ipaddress airmirror_receiver.py > "%LOGS%\exe_build.log" 2>&1
if errorlevel 1 (
  echo EXE_RESULT=FAILED >> "%LOGS%\exe_build.log"
  echo Receiver build FAILED, starting it from source instead.
  start "GlobusMirror receiver" "%~dp02_run_receiver.bat"
  pause
  exit /b 1
)
echo EXE_RESULT=OK >> "%LOGS%\exe_build.log"

echo [4/4] Starting GlobusMirror on the PC...
start "" "%ROOT%\pc-receiver\dist\GlobusMirror.exe"
echo.
echo Done. Open GlobusMirror on the phone and tap Connect, then open your game.
pause
