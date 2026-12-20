@echo off
rem GlobusMirror: record the phone's GlobusMirror log to tools\dev\logs\phone.log.
rem Leave this window open while testing; close it when done.
call "%~dp0_env.bat"
"%ADB%" logcat -c
echo Recording phone log to tools\dev\logs\phone.log ... (close this window to stop)
"%ADB%" logcat -v time MirrorForegroundSvc:V AirMirrorA11y:V AudioCaptureSender:V VideoEncoder:V NsdDiscovery:V AndroidRuntime:E *:S > "%LOGS%\phone.log"
