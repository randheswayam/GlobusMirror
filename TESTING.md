# GlobusMirror — Tester Guide

Thanks for testing **GlobusMirror**. It mirrors your Android phone's screen and game audio to a Windows PC with very low latency, for playing, streaming and recording games (for example in OBS Studio).

This is a **test build**. Please report anything that doesn't work (see [Reporting a problem](#reporting-a-problem)).

---

## What's in this zip

| File | What it is |
|---|---|
| `GlobusMirror.exe` | The Windows receiver. It shows your phone's screen on the PC. |
| `GlobusMirror.apk` | The Android app. It sends your screen to the PC. |
| `README - Start Here.md` | This guide. |
| `LICENSE.txt`, `NOTICE.txt` | License (GPL-3.0) and copyright. |

## Requirements

- **PC:** Windows 10 or 11 (64-bit).
- **Phone:** Android 7.0 or newer. Game audio needs **Android 10 or newer**.
- **Connection**, one of:
  - **Wi-Fi:** phone and PC on the **same network**, ideally **5 GHz** Wi-Fi. Or connect the PC to the phone's hotspot.
  - **USB cable (lowest latency):** a data cable plus Google's free `adb` tool (see [USB setup](#4-optional-usb-cable-mode-lowest-latency)).

---

## 1. Install the phone app

1. Copy `GlobusMirror.apk` to your phone (USB, Google Drive, WhatsApp to yourself, etc.) and open it.
2. If Android asks, allow **"Install unknown apps"** for the app you opened it with.
3. If Google Play Protect warns that the app is unknown, tap **More details → Install anyway**. Test builds aren't on the Play Store yet, so this warning is expected.

## 2. Start the PC receiver

1. Unzip the whole folder somewhere, for example `Desktop\GlobusMirror`. Don't run the EXE from inside the zip.
2. Double-click **`GlobusMirror.exe`**.
3. If **Windows SmartScreen** says "Windows protected your PC", click **More info → Run anyway**. The test build isn't code-signed yet.
4. If **Windows Firewall** asks, tick **Private networks** and click **Allow**. Without this, Wi-Fi mode can't connect.
5. The GlobusMirror window shows a **6-digit pairing code** and the PC's IP address.

## 3. Connect over Wi-Fi

1. Open **GlobusMirror** on the phone.
2. Under **Discovered on Wi-Fi**, tap **Pair** next to your PC. If the PC isn't listed, tap **Manual IP** and type the IP shown in the PC window.
3. Enter the **6-digit code** from the PC window.
4. When Android asks to start recording or casting, allow it. If it offers a choice, pick **"Entire screen"**, not "A single app". Otherwise other apps and games show up black on the PC.
5. Your phone screen appears on the PC. Next time, just tap **Connect**; no code is needed.

## 4. Optional: USB cable mode (lowest latency)

USB gives the lowest and most stable latency, which is best for competitive games.

**One-time setup on the PC:**
1. Download **"SDK Platform-Tools for Windows"** from Google: <https://developer.android.com/tools/releases/platform-tools>
2. Unzip it so that the **`platform-tools` folder sits next to `GlobusMirror.exe`**:
   ```
   GlobusMirror\
     GlobusMirror.exe
     platform-tools\
       adb.exe
       ...
   ```

**One-time setup on the phone:**
1. Go to **Settings → About phone** and tap **Build number** 7 times to unlock Developer options.
2. Go to **Settings → Developer options** and turn on **USB debugging**.
3. Plug the phone into the PC. When the phone asks **"Allow USB debugging?"**, tick **Always allow** and tap **Allow**.

**Then:**
1. Start `GlobusMirror.exe` with the cable plugged in.
2. On the phone, the **USB cable** card shows **PC via USB**. Tap **Pair** or **Connect**.
3. If you unplug the cable while streaming, GlobusMirror continues over Wi-Fi automatically. Plug it back in and it switches back to USB.

## 5. Use it with OBS Studio (optional)

1. In OBS, go to **Sources → + → Window Capture**.
2. Select **`[GlobusMirror.exe]: GlobusMirror`**.
3. Press **`B`** in the GlobusMirror window for a clean, borderless picture.

---

## Controls in the PC window

| Key | Action |
|---|---|
| `S` | Show or hide stats: FPS, **latency**, bitrate, dropped frames, resolution, codec, GPU or CPU |
| `O` | Open the side menu (quality, resolution, FPS, aspect, rotate, crop) |
| `B` | Borderless window (for OBS) |
| `F` / `F11` | Fullscreen |
| `H` / `V` | Horizontal or vertical view |
| `R` / `C` | Rotate the view / crop black bars |
| `Q` | Quit (`Esc` never quits) |

**Keymapper (play with keyboard and mouse):**

| Key | Action |
|---|---|
| `F7` | Keymapper on/off |
| `F8` | Aim lock: the mouse moves the camera, left click fires, right click aims (ADS) |
| `F9` | Edit layout: drag buttons; click an empty spot and press a key to add one; click a button and press a key to rebind; `Delete` removes it |
| `F10` | Next profile (5 profiles, e.g. one per game) |
| `W` `A` `S` `D` | Movement stick |
| `Ctrl` + `↑` / `↓` | Aim sensitivity |

While the keymapper is on, **every plain key goes to the game**. Use **`Ctrl` + key** for the window shortcuts (e.g. `Ctrl+S` stats, `Ctrl+Q` quit).

The keymapper needs **Accessibility** permission on the phone: in the app, tap **Enable** on the "PC KeyMapper" card and turn on GlobusMirror.

**Recommended settings for games:** in the phone app, choose **HD** (1080p), **60 or 90 FPS**, codec **H.264**. Use higher settings only if the stats (`S`) show steady FPS and low latency.

> ⚠️ **Keymapper and online games:** some games' anti-cheat may treat keyboard-to-touch input as a third-party tool, which can lead to account bans. Test the keymapper only on a spare account. Plain screen mirroring isn't affected.

---

## What to test

Please try as many of these as you can:

- [ ] Wi-Fi: pair, mirror, then reconnect with **Connect** (no code)
- [ ] USB cable mode
- [ ] Unplug the cable while streaming (should continue on Wi-Fi)
- [ ] Rotate the phone (portrait to landscape)
- [ ] Every resolution (720p, 1080p, 1440p, 2160p) and FPS (30, 60, 90, 120) — change them **while streaming**, both in the phone app and in the PC side menu (`O`)
- [ ] Switch codec H.264 ↔ H.265 while streaming
- [ ] Keymapper: hold a key (e.g. sprint), two keys at once, WASD + mouse aim together, add/rebind/delete a key in `F9`, switch profile with `F10`
- [ ] 2–3 different games, including at least one fast shooter or racing game
- [ ] Game audio on the PC (Android 10+)
- [ ] Press `S`: note the **latency (ms)**, **FPS** and **GPU/CPU**
- [ ] OBS Window Capture
- [ ] Play for 15+ minutes: any freezes, disconnects or growing delay?

## Reporting a problem

Please send:

1. **What happened** and what you expected.
2. **Phone model and Android version**, and your **PC's CPU and GPU**.
3. **Wi-Fi or USB**, and the quality settings you used.
4. A screenshot of the stats overlay (`S`), if the stream was running.
5. The two log files next to `GlobusMirror.exe`:
   - `receiver.log`: what the PC receiver did (always created).
   - `phone.log`: what the phone app did (created only in USB mode).

If you have a GitHub account, open an issue at <https://github.com/randheswayam/GlobusMirror/issues> and attach the logs. Otherwise send them to the person who shared this test build with you.

## Troubleshooting

| Problem | Fix |
|---|---|
| PC not listed on the phone | Both devices on the same Wi-Fi? Allow GlobusMirror on **Private networks** in Windows Firewall, or use **Manual IP**. |
| "Invalid code" | Use the code shown **right now** in the PC window. It changes each time GlobusMirror starts, and after 5 wrong tries. |
| Black screen, audio works | Stop mirroring, start again and choose **"Entire screen"**. A few apps block screen capture on purpose; that can't be bypassed. |
| No "PC via USB" card | Check that `platform-tools` is next to `GlobusMirror.exe`, USB debugging is on, and the debugging prompt was accepted. Try another cable or USB port, not a hub. |
| Choppy or laggy | Use USB or 5 GHz Wi-Fi, and choose **HD**, **60 FPS**, **H.264**. Close heavy apps on the PC. |
| Stream stops in the background | In Android Settings, turn off battery optimization for GlobusMirror. |

---

GlobusMirror · Copyright (C) 2026 TAN GLOBUS AI · Free software under the GNU GPL v3. See `LICENSE.txt` and `NOTICE.txt`.
Official builds are only published at <https://github.com/randheswayam/GlobusMirror>.
