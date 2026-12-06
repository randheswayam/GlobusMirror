# GlobusMirror — Production Readiness Plan

_Owner: randheswayam · Created 2026-12-08 · Status: Phase 1 and the core of Phase 2 implemented (2026-12-08). **Awaiting on-device verification** (build in Android Studio, then the test matrix in Phase 3)._

Goal: every feature works at every supported resolution and frame rate, over both USB and Wi-Fi, with keymapping good enough for real competitive play. Then ship it as a stable, signed open-source release.

This plan follows the project lifecycle **Build → Deploy → Evaluate → Maintain**.

---

## 1. Audit findings (2026-12-08)

Sources: a code review of the input, settings and streaming paths, plus the receiver and phone logs from real sessions on a vivo V2538 (Dec 6–7).

**Already confirmed working in the logs:** USB and Wi-Fi streaming, H.264 and H.265, GPU decoding, rotation, the encoder-limit clamp, and automatic USB-to-Wi-Fi fallback.

| # | Area | Problem | Effect for the user | Severity |
|---|---|---|---|---|
| F1 | Phone touch engine | When a held touch moves, each new path must start where the last one ended. The code started it at the new position instead. | Aim, joystick and drags are unreliable or cancelled; only taps work well | **Critical** |
| F2 | PC keymapper | `Q`, `Esc`, `K`, `O`, `S`, `C`, `R`, `B`, `F`, `H`, `V` also trigger receiver shortcuts | `Q`/`Esc` close the receiver mid-game; `S`/`C`/`R` toggle stats, crop or rotation | **Critical** |
| F3 | PC keymapper | Mapped keys only send a 30 ms tap | Hold-to-sprint, hold-to-fire, crouch-hold and long-press don't work | **Critical** |
| F4 | PC keymapper | All keys share one touch ID | Two keys pressed together cancel each other | High |
| F5 | Phone control link | Settings changes and stop messages wrote through a separate writer, unsynchronised with the heartbeat | The control stream can be corrupted after rotation or a settings change, forcing a reconnect | High |
| F6 | Phone settings | Changing resolution, FPS, bitrate, codec or audio on the phone mid-stream only saved it for next time | "Settings don't work" while streaming | High |
| F7 | PC side menu | Every change from the menu force-enabled audio | Audio turns back on after being disabled | Medium |
| F8 | PC decoder | A codec change (H.264 ↔ H.265) didn't request a fresh keyframe | Black or corrupt picture for up to 2 s after switching codec | Medium |
| F9 | PC input mapping | Touch positions ignored the PC-side rotate (`R`) and crop (`C`) views | Clicks and keys land in the wrong place when rotate or crop is on | Medium |
| F10 | PC keymapper | Fixed key list only; no way to add, remove or rebind keys, and no per-game profiles | Can't adapt the keymap to games other than the default layout | High (product) |
| F11 | Resolution labels | Presets above the phone's native resolution are capped silently, and the menu highlights a preset by long edge | Picking 1440p or 2160p looks broken (same picture), and the menu highlights the wrong preset | Low |

---

## 2. Phases

### Phase 1 — Fix what's broken (Build) · _implemented, needs device verification_
- [x] F1 Rewrite the phone gesture engine: correct path continuation, per-finger state, re-press of a finger still down, up to 10 fingers.
- [x] F2 Game mode: while the keymapper is on, all plain keys go to the game. Receiver shortcuts move to **Ctrl+key** and the F-keys. `Esc` never quits.
- [x] F3 Hold support: key down → finger down, key up → finger up.
- [x] F4 Separate, stable touch ID per mapped key.
- [x] F5 One shared, synchronised control writer on the phone.
- [x] F6 Phone setting changes apply live: resolution, FPS, bitrate, codec, audio.
- [x] F7 The PC side menu keeps the phone's current audio setting.
- [x] F8 Request a keyframe whenever the PC decoder is recreated.
- [x] F9 Map clicks and keys correctly with rotate and crop.
- [x] F11 Highlight presets by short edge; show the actual stream resolution in the stats overlay.
- [x] Extra (found while fixing): the phone dropped joystick moves that came less than 14 ms apart, so the stick could stay pointing the wrong way. Moves are now merged instead.
- [x] Extra: phone settings were greyed out while streaming; they're now enabled and apply live.
- [x] Extra: crop mode (on by default) disabled the fast scaled decode; crop now works on fractions, so both work together.
- [x] Extra: the stats overlay showed "GPU" even when FFmpeg fell back to software; it now reports the real decoder.

### Phase 2 — Keymapper features (Build)
- [x] Bind **any** key: in edit mode (`F9`), click an empty spot and press a key.
- [x] Rebind (click a button, press a new key) and delete (click a button, press `Delete`).
- [x] **5 profiles**, one per game (`F10` cycles; saved in `~/.airmirror/keymaps/`).
- [x] Aim sensitivity: `Ctrl+↑` / `Ctrl+↓`, saved per profile.
- [ ] Mouse wheel and middle button as bindable inputs.
- [ ] Swipe/drag bindings (for example a key that swipes up to jump in some games).
- [ ] Import and export profiles; share them on GitHub Discussions.
- [ ] Phone-side keymap editor that uses a live screenshot.

### Phase 3 — Verify everything (Evaluate)
Automated (CI, every push):
- [x] Receiver streaming tests: pairing, heartbeat and clock, UDP and USB decode, packet loss, sender restart, scaled decode (`tests/stream_integration.py`, in CI).
- [x] Keymapper unit tests: hold, multi-key, game mode, rotation and crop mapping (pixel-exact), edit mode, profile save and load (`pc-receiver/tests`, run in CI on Windows).
- [ ] Android unit tests for gesture path continuation (pure-logic part extracted from the service).

**Manual test matrix**, run before every release on at least 3 phones (low-end, mid, flagship) and 2 PCs (integrated and dedicated GPU):

| Dimension | Values |
|---|---|
| Transport | USB, Wi-Fi 5 GHz, phone hotspot |
| Resolution | 720p, 1080p, 1440p, 2160p (capped to native) |
| FPS | Auto, 30, 60, 90, 120 |
| Codec | H.264, H.265 |
| Orientation | portrait, landscape, rotate mid-stream |
| Keymapper | off, on, aim lock, edit mode, 2+ keys held together |
| Decoder | GPU, CPU (`--no-gpu`) |

Every cell must pass three things: the picture appears within 3 s, there's no growing lag over 15 minutes, and touch input lands accurately. Record latency, FPS and drops from the `S` overlay for each run.

- [ ] 15-minute soak test on each transport.
- [ ] 1-hour soak test (memory and latency must not grow).
- [ ] Beta with external testers using `build_tester_package.bat` and `TESTING.md`; collect `receiver.log` and `phone.log`.

### Phase 4 — Release (Deploy)
- [ ] Version scheme: `MAJOR.MINOR.PATCH`, with `versionName` and `versionCode` set from the git tag.
- [ ] Release keystore; signed APK built in CI from secrets.
- [ ] Windows code-signing certificate, so SmartScreen stops warning (decision needed: cost vs. benefit).
- [ ] Windows installer (optional) with Firewall rules and an optional `platform-tools` download.
- [ ] GitHub repo public, with branch protection, issue templates and a first tagged release `v1.0.0`.
- [ ] Distribution decision for the Android app (see Risks): GitHub Releases or F-Droid first.

### Phase 5 — Operate (Maintain)
- [ ] Triage issues weekly; label them `bug`, `latency`, `keymapper` or `device-specific`.
- [ ] A per-device compatibility list, built from tester reports.
- [ ] Regression check against the test matrix before every release.
- [ ] Roadmap candidates: an OBS source plugin (no window capture needed), multiple phones, a macOS/Linux receiver.

---

## 3. Definition of done for "production"
1. Every row of the test matrix passes on the reference devices.
2. No Critical or High findings open.
3. Keymapper: hold, multi-key, aim lock, profiles and edit mode all work, and none of the receiver's shortcuts collide with game keys.
4. Signed builds, a tester guide, a changelog, and a tagged GitHub release.

## 4. Risks and decisions
- **Google Play policy:** GlobusMirror sends keymapped touches through an Android AccessibilityService. Google Play restricts that API to accessibility purposes, so a Play Store listing could be rejected. **Recommendation:** distribute through GitHub Releases (and possibly F-Droid) first. Keep the keymapper optional; mirroring works without it.
- **Game anti-cheat:** some online games may treat injected touch input as a third-party tool. Keep the warning in the docs; mirroring itself isn't affected.
- **Protected content:** apps that block screen capture (`FLAG_SECURE`) stay black by design. This can't and shouldn't be bypassed.
- **Python receiver performance:** decoding 1440p+ at 120 fps on low-end PCs may be CPU-bound even with GPU decode. Long-term option: a native receiver (Rust or C++ with D3D11 rendering).
- **No measured numbers yet:** latency and FPS targets will be set from beta-test measurements. No figures are claimed until measured.
