# GlobusMirror: reset adb and install the debug APK with a time limit on every step, so nothing
# hangs and the log shows exactly which step the phone refused. Log: tools\dev\logs\install_fix.log
$ErrorActionPreference = "Continue"
$root = Resolve-Path "$PSScriptRoot\..\.."
$logs = "$PSScriptRoot\logs"
New-Item -ItemType Directory -Force -Path $logs | Out-Null
$log = "$logs\install_fix.log"
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) { $adb = "adb" }
$apk = "$root\app\build\outputs\apk\debug\app-debug.apk"
"=== $(Get-Date) ===" | Out-File $log -Encoding utf8

function Step($name, $argList, $timeoutSec) {
    "--- $name (adb $argList)" | Out-File $log -Append -Encoding utf8
    Write-Host "$name ..."
    $out = "$logs\_step_out.txt"; $err = "$logs\_step_err.txt"
    $p = Start-Process -FilePath $adb -ArgumentList $argList -NoNewWindow -PassThru `
        -RedirectStandardOutput $out -RedirectStandardError $err
    if (-not $p.WaitForExit($timeoutSec * 1000)) {
        try { $p.Kill() } catch {}
        "TIMEOUT after $timeoutSec s" | Out-File $log -Append -Encoding utf8
        Get-Content $out, $err -ErrorAction SilentlyContinue | Out-File $log -Append -Encoding utf8
        Write-Host "  -> timed out" -ForegroundColor Yellow
        return $false
    }
    Get-Content $out, $err -ErrorAction SilentlyContinue | Out-File $log -Append -Encoding utf8
    "exit=$($p.ExitCode)" | Out-File $log -Append -Encoding utf8
    return ($p.ExitCode -eq 0)
}

Step "Stopping adb server" "kill-server" 15 | Out-Null
Start-Sleep -Seconds 2
Step "Starting adb server" "start-server" 20 | Out-Null
Step "Waiting for phone" "wait-for-device" 30 | Out-Null
Step "Device list" "devices -l" 10 | Out-Null
Step "Android version" "shell getprop ro.build.version.release" 10 | Out-Null
Step "Package manager responds" "shell cmd package list packages com.randheswayam" 20 | Out-Null
Step "Old install sessions" "shell cmd package list sessions" 20 | Out-Null

Write-Host ""
Write-Host "NOW WATCH THE PHONE (unlocked): tap INSTALL / ALLOW if a pop-up appears." -ForegroundColor Cyan
$ok = Step "Install (streamed)" "install -r -d `"$apk`"" 120
if (-not $ok) { $ok = Step "Install (no streaming)" "install --no-streaming -r -d `"$apk`"" 120 }
if (-not $ok) {
    if (Step "Copy APK to phone" "push `"$apk`" /data/local/tmp/globusmirror.apk" 60) {
        $ok = Step "Install from phone storage" "shell pm install -r -d /data/local/tmp/globusmirror.apk" 120
    }
}
Step "Installed version" "shell dumpsys package com.randheswayam.airmirror" 20 | Out-Null
Step "Copy APK to phone Download folder (manual install fallback)" "push `"$apk`" /sdcard/Download/GlobusMirror-debug.apk" 60 | Out-Null
"--- phone log about installs" | Out-File $log -Append -Encoding utf8
Step "Phone install log" "logcat -d -v time -t 400 PackageManager:V PackageInstaller:V *:S" 20 | Out-Null
if ($ok) { "INSTALL_RESULT=OK" | Out-File $log -Append -Encoding utf8; Write-Host "Installed GlobusMirror." -ForegroundColor Green }
else { "INSTALL_RESULT=FAILED" | Out-File $log -Append -Encoding utf8; Write-Host "Install did not finish. Claude will read the log." -ForegroundColor Yellow }
Remove-Item "$logs\_step_out.txt", "$logs\_step_err.txt" -ErrorAction SilentlyContinue
