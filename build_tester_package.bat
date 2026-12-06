@echo off
REM ============================================================
REM  GlobusMirror - build a tester package (zip) on Windows
REM  Produces: release\GlobusMirror-<version>-windows.zip
REM ============================================================
setlocal
cd /d "%~dp0"
set VERSION=1.0.0-test
set OUT=release\GlobusMirror-%VERSION%
set ZIP=release\GlobusMirror-%VERSION%-windows.zip

if exist "%OUT%" rmdir /s /q "%OUT%"
if exist "%ZIP%" del /q "%ZIP%"
mkdir "%OUT%" || goto :fail

echo.
echo [1/4] Building the Android app (APK)...
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
call gradlew.bat assembleDebug || goto :fail
copy /y "app\build\outputs\apk\debug\app-debug.apk" "%OUT%\GlobusMirror.apk" >nul || goto :fail

echo.
echo [2/4] Building the Windows receiver (GlobusMirror.exe)...
pushd pc-receiver
if not exist ".venv\Scripts\python.exe" python -m venv .venv
".venv\Scripts\python.exe" -m pip install --quiet -r requirements.txt pyinstaller || (popd & goto :fail)
".venv\Scripts\python.exe" -m PyInstaller --noconfirm --onefile --windowed --name GlobusMirror --collect-all av --collect-all sounddevice --hidden-import zeroconf._utils.ipaddress airmirror_receiver.py || (popd & goto :fail)
popd
copy /y "pc-receiver\dist\GlobusMirror.exe" "%OUT%\GlobusMirror.exe" >nul || goto :fail

echo.
echo [3/4] Adding the tester guide and license...
copy /y "TESTING.md" "%OUT%\README - Start Here.md" >nul
copy /y "LICENSE" "%OUT%\LICENSE.txt" >nul
copy /y "NOTICE" "%OUT%\NOTICE.txt" >nul

echo.
echo [4/4] Creating the zip...
powershell -NoProfile -Command "Compress-Archive -Path %OUT%\* -DestinationPath %ZIP% -Force" || goto :fail

echo.
echo Done: %CD%\%ZIP%
explorer /select,"%CD%\%ZIP%"
pause
exit /b 0

:fail
echo.
echo BUILD FAILED - see the messages above.
pause
exit /b 1
