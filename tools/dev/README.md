# Developer test scripts (Windows)

Double-click these in File Explorer, in order. Each writes a log to `tools\dev\logs\`.

1. `1_build_test_install.bat`: Android unit tests, debug APK build, install on the USB phone.
2. `2_run_receiver.bat`: starts the PC receiver from source.
3. `3_phone_logs.bat`: records the phone's GlobusMirror log while you test.
4. `4_receiver_tests.bat`: runs the PC receiver test suite on Windows.
