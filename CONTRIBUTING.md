# Contributing to GlobusMirror

Thanks for helping make GlobusMirror the lowest-latency, best-looking way to mirror an Android game to a PC.

## Ground rules
- By submitting a contribution you agree that it is licensed under **GPL-3.0-only**, the same as the project, and that you have the right to submit it.
- **Sign off every commit** (Developer Certificate of Origin, https://developercertificate.org): use `git commit -s`, which adds `Signed-off-by: Your Name <email>`. Pull requests without a sign-off can't be merged.
- Keep the SPDX header at the top of every source file:
  ```
  // SPDX-License-Identifier: GPL-3.0-only
  // Copyright (C) 2026 TAN GLOBUS AI
  ```
  If you add a substantial new file you may add your own `Copyright (C) <year> <you>` line below it.
- Don't add telemetry, ads, accounts, cloud servers or anything that sends data off the local network.
- Don't commit secrets, keystores, `local.properties` or `paired_devices.json`.

## Performance first
GlobusMirror is for gaming, so **latency and image quality come first**. For any change on the streaming path (encoder, transport, decoder, rendering), say in the pull request:
- What you measured (glass-to-glass latency, FPS, dropped frames, bitrate) before and after.
- The phone model, Android version, PC and network (5 GHz Wi-Fi, hotspot or USB).

Changes that add buffering, extra copies or extra threads on the frame path need a clear reason.

## Development setup
**Android app:** Android Studio (latest stable), JDK 17.
```
./gradlew testDebugUnitTest assembleDebug
```
**PC receiver:** Python 3.12 or newer on Windows.
```
cd pc-receiver
python -m venv .venv
.venv\Scripts\activate
pip install -r requirements.txt
python airmirror_receiver.py
```

## Protocol changes
The TCP control and UDP media formats are defined in `app/src/main/java/com/randheswayam/airmirror/protocol/AirMirrorProtocol.kt` and mirrored in `pc-receiver/airmirror_receiver.py`. Any change must update **both** sides plus `ProtocolTest.kt`, and use a new message id rather than changing an existing one.

## Pull request flow
1. Open an issue first for large changes, so the approach can be agreed.
2. Fork, create a branch from `main` and keep the change focused.
3. Make sure CI passes (unit tests, APK build, EXE build).
4. A maintainer reviews it. The maintainer has final say over what is merged and released.
