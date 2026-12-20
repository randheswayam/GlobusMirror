# GlobusMirror

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE) [![Build](https://github.com/randheswayam/GlobusMirror/actions/workflows/build.yml/badge.svg)](https://github.com/randheswayam/GlobusMirror/actions/workflows/build.yml)

Wireless Android screen mirror for **OBS Studio** — inspired by `scrcpy`, designed wireless-first over 5 GHz Wi-Fi (or phone hotspot) so a loose USB cable never interrupts a gaming or recording session.

## Project Structure

- `app/` — Android Studio Kotlin + Jetpack Compose sender app (`MediaProjection`, hardware `MediaCodec` H.264/H.265, `ForegroundService`, `NsdManager` mDNS discovery, auto-reconnect, optional Android 10+ internal game audio capture).
- `pc-receiver/` — Lightweight Python PC receiver (`PyAV` / FFmpeg + `pygame` / SDL2 + `zeroconf` mDNS) with a clean `GlobusMirror` window for OBS Window Capture.

## Quick Start

### 1. Run the PC Receiver (Windows)
**Easiest:** download `GlobusMirror.exe` from the [Releases page](https://github.com/randheswayam/GlobusMirror/releases) and run it.

**From source:** double-click `pc-receiver\run_receiver.bat` (or run from PowerShell):
```powershell
cd pc-receiver
.\run_receiver.bat
```
On first run, it creates a `.venv`, installs `av`, `pygame`, `zeroconf`, and `numpy`, and displays a **6-digit pairing code** and your PC's local IP.

**Receiver Hotkeys:**
- `B` — Borderless window (recommended for clean OBS Window Capture) · `F` / `F11` — Fullscreen
- `S` — Stats overlay: FPS, **end-to-end latency** (phone capture → PC screen), Mbps, dropped frames, stream resolution, codec, GPU/CPU decoding
- `O` — Side menu (quality, resolution, FPS, aspect, rotate, crop) · `H` / `V` — Horizontal or vertical view · `R` — Rotate · `C` — Crop black bars
- `Q` — Quit (`Esc` never quits; it only leaves aim lock, edit mode, the menu or fullscreen)

**Keymapper (keyboard and mouse to touch):**
- `F7` — Keymapper on/off · `F8` — Aim lock (mouse-look, left click = fire, right click = ADS) · `F9` — Edit layout · `F10` — Next profile (5 profiles, one per game)
- **Game mode:** while the keymapper is on, every plain key goes to the game. Use **`Ctrl` + key** for the receiver shortcuts above (for example `Ctrl+S` for stats, `Ctrl+Q` to quit).
- Keys are **held** like real fingers (hold to sprint or fire), and several keys work at once.
- **Edit mode (`F9`):** drag buttons to move them · click an empty spot and press any key to add a button · click a button and press a key to rebind it · `Delete` removes it.
- `Ctrl+↑` / `Ctrl+↓` — Aim sensitivity (saved per profile). `WASD` is the movement stick.

**Game controller (Xbox, PlayStation and others, plugged into the PC):**
- Left stick moves (half tilt walks), right stick aims, right trigger fires, left trigger aims down sights.
- Buttons, bumpers and the D-pad press the same on-screen spots as the keyboard keys (A = `Space`, B = `C`, X = `R`, Y = `E`, LB = `G`, RB = `Z`, D-pad up/right = `1`/`2`, Back = `Tab`).
- Rebind in edit mode (`F9`): click an on-screen button, then press a controller button. Bindings are saved per profile.
- The keymapper turns on by itself the first time you touch the controller.

> The keymapper and controller need the **GlobusMirror accessibility service** enabled on the phone (Settings → Accessibility → GlobusMirror). It replays touches sent by your paired PC and tells the app which app is in front (for games-only privacy). It never reads what is on the screen.

### Games-only privacy
GlobusMirror is made for games. When you leave the game (home screen, chats, a banking app, the notification shade), the PC window turns black with "Paused for privacy", game audio stops and PC input is ignored, so OBS never records your other apps. The stream resumes the moment you return to the game. Games are detected from Android's game category; use **Manage games** in the app to add a game it missed, or tap **"... is a game: allow it"** on the status card. You can switch the feature off in the app.

### 2. Build & Install the Android App
Download `GlobusMirror.apk` from the [Releases page](https://github.com/randheswayam/GlobusMirror/releases), or open this project in **Android Studio** and click **Run** on your Android 7.0+ device (internal audio needs Android 10+), or build the debug APK via Gradle:
```powershell
.\gradlew.bat assembleDebug
```
The APK is output to `app\build\outputs\apk\debug\app-debug.apk`.

### 3. Pair & Mirror
1. Make sure your phone and PC are on the **same 5 GHz Wi-Fi** network (or connect your PC to your phone's 5 GHz hotspot for lowest latency).
2. Open **GlobusMirror** on your phone. Your PC appears under **Discovered on Wi-Fi** (or tap **Manual IP**).
3. Tap **Pair**, enter the 6-digit code shown on your PC, and accept the Android screen-capture prompt.
4. Next time, tap **Connect** for one-tap mirroring (the PC remembers your phone).

### 4. Capture in OBS Studio
1. In OBS **Sources**, add **Window Capture**.
2. Select `[GlobusMirror.exe]: GlobusMirror` (or `[python.exe]: GlobusMirror` when running from source).
3. Press `B` in the GlobusMirror window to hide the title bar for a clean borderless feed.

## Notes & Limitations
- **Why Wi-Fi instead of Bluetooth for video?** Bluetooth bandwidth is too low for 720p/1080p60 gaming video; GlobusMirror uses Wi-Fi (TCP control + low-latency UDP media) for video/audio.
- **Internal Audio (Android 10+):** Some games opt out of `AudioPlaybackCapture`. If a game blocks internal audio, disable the audio toggle in GlobusMirror settings.
- **Battery Optimization:** If Android kills the stream in the background, disable battery optimization for GlobusMirror in Android Settings.
- **USB mode (lowest latency):** with USB debugging enabled and `adb` installed, plug the phone in. The receiver sets up `adb reverse` automatically and the app switches video and audio to the cable without stopping the stream.
- **GPU decoding:** the receiver decodes on the CPU by default (lowest latency, no frame buffering). Start it with `--gpu` to try D3D11VA GPU decoding on Windows; it falls back to the CPU automatically.
- **Unplugging USB mid-game:** the stream moves to Wi-Fi within about a second, with sound, as long as the phone is on the same Wi-Fi or hotspot as the PC. The app shows **Wi-Fi backup ready** while on USB when this will work. Plugging the cable back in moves the stream to USB again without interrupting the game.
- **Packet loss recovery:** if a Wi-Fi packet is lost, the PC asks the phone for a fresh keyframe immediately, so the picture recovers in about one round trip instead of smearing until the next scheduled keyframe.

## Intended Use

GlobusMirror is built for **gamers and creators**: low-latency, high-quality mirroring of your own phone to your own PC for playing, streaming and recording. Please:
- Only mirror devices you own or have clear permission to use. Never use GlobusMirror to watch or control someone else's phone without their knowledge.
- Respect the rules of the games you play. Keyboard-to-touch mapping may not be allowed in some competitive or ranked modes.

This section states the project's purpose and the author's wishes. The legal terms are those of the GPL-3.0 license below.

## Contributing

Contributions are welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) and the [Code of Conduct](CODE_OF_CONDUCT.md) first. Latency and image-quality improvements are especially welcome.

## License

Copyright (C) 2026 TAN GLOBUS AI.

GlobusMirror is free software licensed under the **GNU General Public License v3.0** ([LICENSE](LICENSE), SPDX `GPL-3.0-only`). You can use, study, share and modify it, but any version you distribute, including APK and EXE builds, must stay under GPL-3.0 with its full source code available and its copyright notices intact. See [NOTICE](NOTICE) and, for the libraries this project uses, [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

The **GlobusMirror** name and logo are not covered by the GPL. Forks must use a different name. See [TRADEMARKS.md](TRADEMARKS.md). Official builds are published only on this repository's Releases page.
