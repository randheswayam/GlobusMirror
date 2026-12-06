# Third-Party Notices

This project's own source code is Copyright (C) 2026 TAN GLOBUS AI and is licensed under GPL-3.0-only (see `LICENSE` and `NOTICE`).

The components below are not part of this project's source code. They belong to their respective authors and are used under their own licenses. Each one is downloaded by the build tools (Gradle or pip) and is not stored in this repository. Binary releases (the Android APK and the Windows EXE) include some of them; their license texts ship inside those packages or are linked below.

All the licenses listed here allow use in a GPL-3.0 program. Before each release, check the license file that ships with each dependency's version, because a project can change its license between versions.

## Android app (`app/`)

| Component | License |
|---|---|
| AndroidX Core, Activity, Lifecycle | Apache License 2.0 |
| Jetpack Compose (UI, Material 3, Material Icons) | Apache License 2.0 |
| Kotlin standard library, kotlinx.coroutines | Apache License 2.0 |
| JUnit 4 (tests only, not shipped) | Eclipse Public License 1.0 |
| AndroidX Test, Espresso (tests only, not shipped) | Apache License 2.0 |
| Gradle Wrapper (`gradlew`, `gradle/wrapper/`) | Apache License 2.0 |

Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0

## PC receiver (`pc-receiver/`)

| Component | License |
|---|---|
| PyAV (`av`) | BSD 3-Clause |
| FFmpeg libraries bundled in the PyAV wheels | LGPL 2.1 or later (as built for PyAV) |
| pygame-ce | LGPL 2.1 |
| SDL 2, bundled in pygame-ce | zlib License |
| python-zeroconf | LGPL 2.1 |
| NumPy | BSD 3-Clause |
| python-sounddevice | MIT |
| PortAudio, bundled in sounddevice | MIT-style PortAudio license |
| PyInstaller bootloader (Windows EXE only) | GPL 2.0 with the PyInstaller bootloader exception |

### LGPL components in the Windows EXE

The Windows EXE bundles LGPL libraries (FFmpeg, pygame-ce, python-zeroconf). As the LGPL requires, the full source code of this program and the list of exact dependency versions (`pc-receiver/requirements.txt`) are published in this repository. You can rebuild the EXE with your own modified versions of those libraries by following the build steps in `.github/workflows/build.yml`.

## Trademarks

Android is a trademark of Google LLC. Windows is a trademark of Microsoft Corporation. OBS Studio is a project of the OBS Project. Mentioning these names only describes what this software works with; it does not mean they endorse this project.
