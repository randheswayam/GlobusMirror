@echo off
rem GlobusMirror: install the already-built debug APK on the USB phone. Log: tools\dev\logs\install.log
rem vivo / OPPO phones often reject adb's default "streamed" install with an empty error,
rem so this falls back to the classic push-then-install mode.
call "%~dp0_env.bat"
cd /d "%ROOT%"
set "APK=app\build\outputs\apk\debug\app-debug.apk"
echo === %date% %time% === > "%LOGS%\install.log"
"%ADB%" devices -l >> "%LOGS%\install.log" 2>&1
echo Installing... keep the phone unlocked and tap Install / Allow if it asks.
echo --- streamed install --- >> "%LOGS%\install.log"
"%ADB%" install --user 0 -r -d "%APK%" >> "%LOGS%\install.log" 2>&1
if not errorlevel 1 goto ok
echo --- no-streaming install --- >> "%LOGS%\install.log"
"%ADB%" install --no-streaming --user 0 -r -d "%APK%" >> "%LOGS%\install.log" 2>&1
if not errorlevel 1 goto ok
echo --- manual push + pm install --- >> "%LOGS%\install.log"
"%ADB%" push "%APK%" /data/local/tmp/globusmirror.apk >> "%LOGS%\install.log" 2>&1
"%ADB%" shell pm install --user 0 -r -d /data/local/tmp/globusmirror.apk >> "%LOGS%\install.log" 2>&1
"%ADB%" shell pm list packages --user 0 com.randheswayam.airmirror | findstr /c:"airmirror" >nul
if not errorlevel 1 goto ok
echo INSTALL_RESULT=FAILED >> "%LOGS%\install.log"
echo Install FAILED. Claude will read tools\dev\logs\install.log
pause
exit /b 1
:ok
echo INSTALL_RESULT=OK >> "%LOGS%\install.log"
"%ADB%" shell dumpsys package com.randheswayam.airmirror | findstr /c:"versionName" /c:"lastUpdateTime" >> "%LOGS%\install.log" 2>&1
echo Installed GlobusMirror on the phone.
pause
