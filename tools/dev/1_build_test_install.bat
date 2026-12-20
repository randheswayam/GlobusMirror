@echo off
rem GlobusMirror: run the Android unit tests, build the debug APK and install it on the
rem USB-connected phone. Everything is written to tools\dev\logs\build.log.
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
echo === adb devices === >> "%LOGS%\build.log"
"%ADB%" devices -l >> "%LOGS%\build.log" 2>&1
echo === install === >> "%LOGS%\build.log"
"%ADB%" install -r -d "app\build\outputs\apk\debug\app-debug.apk" >> "%LOGS%\build.log" 2>&1
if errorlevel 1 (
  echo INSTALL_RESULT=FAILED >> "%LOGS%\build.log"
  echo Install FAILED: is the phone plugged in with USB debugging allowed?
) else (
  echo INSTALL_RESULT=OK >> "%LOGS%\build.log"
  echo Installed GlobusMirror on the phone.
)
"%ADB%" shell getprop ro.product.model >> "%LOGS%\build.log" 2>&1
"%ADB%" shell getprop ro.build.version.release >> "%LOGS%\build.log" 2>&1
pause
