@echo off
rem GlobusMirror: run the Android unit tests, build the debug APK, then install it on the
rem USB-connected phone (via 5_install_only.bat). Build log: tools\dev\logs\build.log
call "%~dp0_env.bat"
cd /d "%ROOT%"
echo Building and testing... (log: tools\dev\logs\build.log)
echo === %date% %time% === > "%LOGS%\build.log"
echo JAVA_HOME=%JAVA_HOME% >> "%LOGS%\build.log"
call gradlew.bat --console=plain testDebugUnitTest assembleDebug >> "%LOGS%\build.log" 2>&1
if errorlevel 1 (
  echo BUILD_RESULT=FAILED >> "%LOGS%\build.log"
  echo.
  echo Build or tests FAILED. Claude will read the log.
  pause
  exit /b 1
)
echo BUILD_RESULT=OK >> "%LOGS%\build.log"
echo Build and tests OK.
copy /y "app\build\outputs\apk\debug\app-debug.apk" "%~dp0GlobusMirror-debug.apk" >nul
echo A copy for manual install is at tools\dev\GlobusMirror-debug.apk
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0install_tools.ps1"
pause
