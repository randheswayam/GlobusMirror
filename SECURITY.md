# Security Policy

## Local-Only Architecture & Data Privacy
- **No cloud servers, no accounts, no telemetry, and no ads.**
- All video, audio, and control traffic stays strictly on your local Wi-Fi network (or phone hotspot).
- **Pairing Protection:** Every receiver session generates a fresh 6-digit one-time pairing code. Unpaired devices are rejected. After 5 wrong guesses the code is replaced with a new one, so it can't be brute-forced.
- **Media source check:** The PC receiver only accepts video and audio packets from the IP address of the phone that is paired and connected. Packets from any other address are dropped.
- **Remote input:** Touch input and settings from the PC are only processed after a successful pair, and only on the phone's own outgoing connection to that PC.
- **Local Credentials:** Paired device tokens are generated randomly per device (`secrets.token_hex(16)`) and stored only on your local machine (`~/.airmirror/paired_devices.json`) and in Android private app storage (`MODE_PRIVATE`). Never commit these files to GitHub.

## Network Recommendations
- Use GlobusMirror on trusted private networks (home 5 GHz Wi-Fi or your phone's WPA2/WPA3 hotspot), as the v1 UDP media stream is unencrypted for minimum latency.
- When prompted by Windows Defender Firewall, allow `GlobusMirror.exe` on **Private networks** only (not Public networks).

## Official Builds
Only download GlobusMirror from https://github.com/randheswayam/GlobusMirror/releases. Builds from other sites may be modified.

## Reporting a Vulnerability
If you discover a security issue, please open a private security advisory on GitHub rather than posting exploit details in a public issue.
