@echo off
rem GlobusMirror: run the PC receiver test suite on Windows. Log: tools\dev\logs\receiver_tests.log
call "%~dp0_env.bat"
cd /d "%ROOT%\pc-receiver"
set SDL_VIDEODRIVER=dummy
set SDL_AUDIODRIVER=dummy
".venv\Scripts\python.exe" -m unittest discover -s tests -v > "%LOGS%\receiver_tests.log" 2>&1
if errorlevel 1 (echo TESTS_RESULT=FAILED >> "%LOGS%\receiver_tests.log" & echo Tests FAILED) else (echo TESTS_RESULT=OK >> "%LOGS%\receiver_tests.log" & echo All tests passed)
pause
