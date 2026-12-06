# GlobusMirror — Project Workflow & Audit

_Generated 2026-12-06. Based on reading key source files and outlines only; the large files (`MirrorForegroundService.kt`, `AirMirrorScreen.kt`, `airmirror_receiver.py`) were read by structure, not line by line._

## 1. What the project is

GlobusMirror mirrors an Android phone screen (and optionally internal audio) to a Windows PC, mainly for capture in **OBS Studio**. Wi-Fi first, with automatic USB fallback over `adb reverse`. The PC can also send touch input back to the phone (keyboard-to-touch keymapper for games).

| Part | Tech | Location |
|---|---|---|
| Android sender | Kotlin, Jetpack Compose, MediaProjection, MediaCodec (H.264 / H.265), Foreground Service, NsdManager, AccessibilityService | `app/` |
| PC receiver | Python: PyAV (FFmpeg decode), pygame-ce (window), zeroconf (mDNS), sounddevice (audio), numpy | `pc-receiver/` |
| Distribution | Gradle debug APK and a PyInstaller single-file `GlobusMirror.exe` | GitHub Actions `.github/workflows/build.yml` |

Toolchain: AGP 9.4.1, Kotlin 2.2.10, Compose BOM 2026.02.01, compile/target SDK 37, minSdk 24.

## 2. Network ports & protocol

| Channel | Port | Transport |
|---|---|---|
| Control (pairing, config, heartbeat, input, remote settings) | 27183 | TCP |
| Video | 27184 | UDP (Wi-Fi) or TCP (USB) |
| Audio | 27185 | UDP (Wi-Fi) or TCP over the video port (USB) |
| Discovery | mDNS `_airmirror._tcp` | multicast |

**TCP framing:** `int32 length | byte type | payload` (max 1 MiB).

| Type | Message | Direction |
|---|---|---|
| 0x01 / 0x02 | Pair request / response (code or saved token → token + media ports) | Phone ↔ PC |
| 0x03 | Stream config (w, h, fps, codec, bitrate, audio, sample rate, channels) | Phone → PC |
| 0x04 / 0x05 | Heartbeat ping / pong (timestamp → latency) | both |
| 0x06 | Stop stream | both |
| 0x07 | Input event (down / move / up / tap, pointer id, normalized x,y) | PC → Phone |
| 0x08 | Remote settings (resolution, fps, bitrate, audio) | PC → Phone |

**UDP framing:** 20-byte header with magic `"AM"`, stream id (video / audio), flags (keyframe, end of frame), payload ≤ 1300 bytes per packet. The PC reassembles frames (`UdpFrameReassembler`, up to 4 pending frames).

## 3. End-to-end workflow

```mermaid
sequenceDiagram
    participant PC as PC Receiver (Python)
    participant Phone as Android App
    PC->>PC: Start, show 6-digit code + IP, advertise mDNS, start ADB watcher
    Phone->>Phone: NsdDiscoveryManager finds PC (or Manual IP)
    Phone->>PC: TCP 27183 PAIR_REQUEST (code or saved token)
    PC-->>Phone: PAIR_RESPONSE (token, video/audio ports)
    Phone->>Phone: MediaProjection consent → ForegroundService
    Phone->>PC: STREAM_CONFIG
    loop Streaming
        Phone->>PC: H.264/H.265 frames (UDP 27184 or TCP via USB)
        Phone->>PC: PCM audio (UDP 27185), Android 10+
        PC->>Phone: HEARTBEAT ping/pong
        PC->>Phone: INPUT_EVENT (keymapper / mouse) → AccessibilityService gestures
        PC->>Phone: REMOTE_SETTINGS (side menu) → encoder reconfigure
    end
    Note over Phone,PC: Cable plugged in → adb reverse → service switches transport to TCP automatically
```

### Android side (`app/src/main/java/com/randheswayam/airmirror/`)
1. **`MainActivity` + `ui/AirMirrorScreen`** — discovered PCs, pair/connect, quality presets, codec, audio toggle, live stats.
2. **`discovery/NsdDiscoveryManager`** — mDNS lookup of PCs.
3. **`data/MirrorPreferences`** — saves config and pairing tokens per PC.
4. **`service/MirrorForegroundService`** — the core: control socket, pairing, heartbeat loop, stats loop, wake lock, notification, orientation listener (reconfigures encoder on rotation), USB tunnel detection and transport switching, reconnect.
5. **`streaming/VideoEncoder`** — MediaCodec with low-latency flags, realtime priority, 2-s keyframe interval (1-s on fallback), keyframe requests, dropped-frame counting.
6. **`streaming/UdpMediaSender` / `TcpMediaSender` / `AudioCaptureSender`** — media transport behind the `MediaSender` interface.
7. **`input/AirMirrorAccessibilityService`** — turns PC input events into `dispatchGesture` strokes (multi-pointer batching).
8. **`service/MirrorStateHolder`** — shared state flow for the UI.

Presets: Performance (720p60, 6 Mbps), HD (1080p60, 10 Mbps, default), FHD+ (1440p60, 16 Mbps), Custom. 4K is defined as a resolution option.

### PC side (`pc-receiver/`)
- **`airmirror_receiver.py`** — pairing (tokens in `paired_devices.json` under the config dir), mDNS advertiser, TCP control loop, UDP video loop with a decode worker thread, UDP audio loop (sounddevice callback), TCP media loop for USB, ADB watcher that runs `adb reverse` for any USB device, pygame window with hotkeys, borderless, fullscreen, rotate, black-bar crop, stats HUD.
- **`keymapper.py`** — keyboard-to-touch mapping with D-pad, aim lock, editable on-screen targets, saved to JSON.
- **`side_menu.py`** — in-window menu for quality, resolution, fps, aspect, rotate, crop (sends REMOTE_SETTINGS).
- **`run_receiver.bat`** — creates `.venv`, installs requirements, runs the receiver.
- **`GlobusMirror.spec` / `dist/GlobusMirror.exe`** — PyInstaller build (about 58 MB, built 2026-12-05 16:01).

## 4. Build & run

```powershell
# PC
cd pc-receiver
.\run_receiver.bat            # or dist\GlobusMirror.exe

# Android
.\gradlew.bat testDebugUnitTest assembleDebug
# → app\build\outputs\apk\debug\app-debug.apk
```
CI (on push or PR to `main`, or tags `v*`): Ubuntu builds the APK and runs unit tests; Windows builds `GlobusMirror.exe`. Both are uploaded as workflow artifacts.

## 5. What Antigravity did (reconstructed timeline)

There is **no git repository** in this folder, so there is no commit history. The timeline below comes from file modification times. The project began as the Android Studio Compose template on Dec 3; everything after that is assumed to be agent work, but your own edits in the same window can't be told apart. Antigravity's own plans and walkthroughs (if any) are stored outside this folder, normally under `C:\Users\Admin\.gemini\antigravity\`.

| When | Phase | Files |
|---|---|---|
| Dec 3 14:31 | Android Studio template created | theme files, gradle wrapper, example tests |
| Dec 4 08:15–08:19 | Phase 1: foundation | `libs.versions.toml`, `app/build.gradle.kts`, `NsdDiscoveryManager`, `MirrorStateHolder`, `ProtocolTest`, `README.md` |
| Dec 4 08:42–08:58 | PC receiver setup & repo hygiene | `requirements.txt`, `run_receiver.bat`, `.gitignore`, `LICENSE`, `SECURITY.md`, CI workflow |
| Dec 4 09:41 | Media transport | `MediaSender`, `TcpMediaSender`, `AudioCaptureSender` |
| Dec 4 12:46–12:50 | Phase 2: config, UI, remote control | `MirrorConfig` (presets), `MirrorPreferences`, `MainActivity`, `AirMirrorScreen` (615 lines), `AndroidManifest`, protocol extended (input + remote settings), `keymapper.py`, `side_menu.py` |
| Dec 5 15:57–16:01 | Phase 3: input, USB, performance, packaging | `AirMirrorAccessibilityService`, `UdpMediaSender`, `VideoEncoder` (low-latency tuning), `MirrorForegroundService` (USB auto-switch, 744 lines), `airmirror_receiver.py` (about 900 lines), `GlobusMirror.spec`, `dist/GlobusMirror.exe` built |

Overall the architecture is sound and consistent: ports and message ids match on both sides, both sides handle USB fallback, and the protocol has tests.

## 6. Issues found

### Should fix
1. **Wrong help text for ports** — `airmirror_receiver.py` lines 678–680 say defaults are 55555 / 55556 / 55557, but the real constants are 27183 / 27184 / 27185. Only the `help=` strings are wrong.
2. **No version control.** There's no `.git`, so Antigravity's changes can't be reviewed, diffed or rolled back, and the CI workflow will never run. Run `git init` and make a first commit now (the `.gitignore` is already correct).
3. **README is out of date.** It doesn't mention USB mode and `adb reverse`, the keymapper, the side menu, the accessibility service setup, the H.265 option or the prebuilt `GlobusMirror.exe`. The OBS step says `[python.exe]: GlobusMirror`, which becomes `[GlobusMirror.exe]: GlobusMirror` when using the EXE. It says "Android 8+" but `minSdk` is 24 (Android 7.0).
4. **Security of remote input (needs checking).** The PC can inject touches through the AccessibilityService and change stream settings. Make sure `INPUT_EVENT` and `REMOTE_SETTINGS` are only accepted after a successful pair on the same socket. Pairing and media are plain TCP and UDP with no encryption, and tokens sit in plain JSON. That's acceptable on a home LAN but should be stated in `SECURITY.md`.

### Nice to have
5. ~~`applicationId` was `com.example.airmirror`~~ (fixed). The Play Store rejects `com.example`, so change it before any release.
6. CI builds only a **debug** APK with no signing or release step, and nothing attaches the outputs to a GitHub Release when you push a tag.
7. CI uses Python 3.12 but the local `.venv` runs Python 3.14 (from the `cpython-314` caches). Pin one version.
8. Test coverage is thin: 2 Kotlin protocol tests and no Python tests (UDP reassembler and keymapper would be easy to test).
9. `dist/GlobusMirror.exe` (58 MB) and `.venv` live inside the project. They're already in `.gitignore`, so this is fine.

## 6a. Fixed on 2026-12-06
- Port help text corrected (27183 / 27184 / 27185).
- Package and applicationId renamed to `com.randheswayam.airmirror`.
- Pairing: secure random code (`secrets`), constant-time compare, new code after 5 wrong guesses.
- PC receiver only accepts UDP media from the paired phone's IP.
- Heartbeat replies now use the control-socket send lock, so they can't interleave with input events.
- Latency and quality: the encoded-frame queue went from 24 to 4 frames. On a lost or overflowed frame, the receiver waits for a keyframe instead of decoding corrupted frames, and sends the new `MSG_REQUEST_KEYFRAME` (0x09) so the phone sends an IDR immediately. The decoder uses the FFmpeg `low_delay` flag.
- Input and remote settings confirmed to be processed only after a successful pair.
- Licensing: GPL-3.0-only (official text), NOTICE, TRADEMARKS.md, SPDX headers on every source file.
- Open-source files: CONTRIBUTING (DCO sign-off), Code of Conduct, issue and PR templates, updated README and SECURITY.
- CI: signed release APK when signing secrets exist; on tags `v*`, a GitHub Release with the APK, EXE and SHA256 checksums.

## 6b. Performance pass (2026-12-06)
- Receiver frame path about 5x faster: no per-frame `tobytes()` copy, and scaling happens during colour conversion (FAST_BILINEAR) in the decoder thread.
- GPU (D3D11VA) decoding with automatic CPU fallback (`--no-gpu` to disable).
- End-to-end latency in the stats HUD. The phone sends its monotonic clock in heartbeats, and USB video carries capture timestamps (`STREAM_VIDEO_TS` 0x03).
- Faster reconnects: retries at 0.3, 0.6 and 1.2 s, then every 2 s. Heartbeat every 0.5 s, 2-s read and connect timeouts, USB check about once a second.
- USB to Wi-Fi fallback using the PC LAN IP sent in the pair response.

## 7. Suggested next steps
1. `git init` and an initial commit, so you have a baseline before more agent edits.
2. Fix the port help strings and update the README.
3. Check that input and remote settings are gated on pairing.
4. Change the package id, then add a signed release build to CI.
