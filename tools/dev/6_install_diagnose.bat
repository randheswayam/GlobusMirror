@echo off
rem GlobusMirror: install with the phone's own system log recorded, so the real reason for a
rem failure is visible. Log: tools\dev\logs\install_diag.log
call "%~dp0_env.bat"
cd /d "%ROOT%"
set "D=%LOGS%\install_diag.log"
echo === %date% %time% === > "%D%"
echo --- device --- >> "%D%"
"%ADB%" devices -l >> "%D%" 2>&1
"%ADB%" shell getprop ro.build.version.release >> "%D%" 2>&1
"%ADB%" shell getprop ro.vivo.os.build.display.id >> "%D%" 2>&1
echo --- existing install --- >> "%D%"
"%ADB%" shell pm list packages --user 0 -i com.randheswayam.airmirror >> "%D%" 2>&1
"%ADB%" shell dumpsys package com.randheswayam.airmirror | findstr /c:"versionName" /c:"signatures" /c:"installerPackageName" >> "%D%" 2>&1
echo --- settings --- >> "%D%"
"%ADB%" shell settings get global verifier_verify_adb_installs >> "%D%" 2>&1
"%ADB%" shell settings get global package_verifier_enable >> "%D%" 2>&1
"%ADB%" shell settings get secure install_non_market_apps >> "%D%" 2>&1
"%ADB%" shell df /data | findstr /v Filesystem >> "%D%" 2>&1
"%ADB%" logcat -c
echo.
echo ===============================================================
echo  NOW LOOK AT YOUR PHONE (unlocked, screen on).
echo  vivo shows an "Install via USB" pop-up, sometimes with a short
echo  countdown or your vivo account password. Tap INSTALL / ALLOW.
echo  Do not press any key in this window while it says "Installing".
echo ===============================================================
echo Installing...
echo --- install --- >> "%D%"
"%ADB%" install --no-streaming --user 0 -r -d app\build\outputs\apk\debug\app-debug.apk >> "%D%" 2>&1
if errorlevel 1 (echo INSTALL_RESULT=FAILED >> "%D%" & echo Install FAILED) else (echo INSTALL_RESULT=OK >> "%D%" & echo Installed GlobusMirror.)
echo --- phone system log --- >> "%D%"
"%ADB%" logcat -d -v time | findstr /i "PackageManager PackageInstaller InstallVerif vivo.*install INSTALL_FAILED installd adbd" >> "%D%" 2>&1
echo Done. Tell Claude what this window says.
pause
