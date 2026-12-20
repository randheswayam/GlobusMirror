@rem Shared settings for the GlobusMirror developer scripts.
set "ROOT=%~dp0..\.."
set "LOGS=%~dp0logs"
if not exist "%LOGS%" mkdir "%LOGS%"
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
set "ADB=adb"
if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
