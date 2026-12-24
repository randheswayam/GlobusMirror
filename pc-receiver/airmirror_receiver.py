#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 TAN GLOBUS AI
"""
GlobusMirror PC Receiver (Offline Wi-Fi, Hotspot & Instant USB, OBS-ready)
Receives low-latency H.264/H.265 video and PCM audio over USB (adb reverse) or offline LAN/Wi-Fi.
"""

import argparse
import hmac
import json
import os
import queue
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from collections import deque
from fractions import Fraction
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import av
import numpy as np
import pygame
from zeroconf import ServiceInfo, Zeroconf

from controller import ControllerInput
from keymapper import KeyMapper
from side_menu import SideMenu

try:
    import sounddevice as sd
except ImportError:
    sd = None

# Protocol constants (must match AirMirrorProtocol.kt)
DEFAULT_CONTROL_PORT = 27183
DEFAULT_VIDEO_PORT = 27184
DEFAULT_AUDIO_PORT = 27185

DISCOVER_REQ = b"AIRMIRROR_DISCOVER_V1"
DISCOVER_RESP_PREFIX = "AIRMIRROR_PC_V1"

MSG_PAIR_REQUEST = 0x01
MSG_PAIR_RESPONSE = 0x02
MSG_STREAM_CONFIG = 0x03
MSG_HEARTBEAT_PING = 0x04
MSG_HEARTBEAT_PONG = 0x05
MSG_STOP_STREAM = 0x06
MSG_INPUT_EVENT = 0x07
MSG_REMOTE_SETTINGS = 0x08
MSG_REQUEST_KEYFRAME = 0x09
MSG_SHELL_INPUT_TOKEN = 0x0B  # PC -> phone: secret for the PC-started touch server (USB)
MSG_PRIVACY = 0x0A  # phone -> PC: 1 = a non-game app is in front (show black), 0 = back in game

PAIR_OK = 0x00
PAIR_INVALID_CODE = 0x01

UDP_MAGIC = 0x414D
UDP_HEADER_FMT = ">HBBIHHq"  # 20 bytes
UDP_HEADER_SIZE = 20

STREAM_VIDEO = 0x01
STREAM_AUDIO = 0x02
STREAM_VIDEO_TS = 0x03
FLAG_KEYFRAME = 0x01
FLAG_END_OF_FRAME = 0x02

_US = Fraction(1, 1_000_000)
_HWACCEL = {"on": False}  # CPU slice decoder is zero-buffer by default; --gpu enables D3D11VA

CONFIG_DIR = Path.home() / ".airmirror"
PAIRED_FILE = CONFIG_DIR / "paired_devices.json"
USB_TOKEN_KEY = "__usb_auto_token__"


# ---------------------------------------------------------------------- logging
# The receiver keeps its own log, plus the phone's GlobusMirror log over USB, in a "logs" folder
# next to the program (or next to this script), however it was started.
LOG_DIR = (Path(sys.executable).parent if getattr(sys, "frozen", False) else Path(__file__).parent) / "logs"


class _Tee:
    """Copies everything printed to the log file (and to the console, if there is one)."""

    def __init__(self, stream, path: Path) -> None:
        self.stream = stream
        self.file = open(path, "a", encoding="utf-8", buffering=1)

    def write(self, data: str) -> int:
        if self.stream is not None:
            try:
                self.stream.write(data)
            except Exception:
                pass
        try:
            self.file.write(data)
        except Exception:
            pass
        return len(data)

    def flush(self) -> None:
        for f in (self.stream, self.file):
            try:
                if f is not None:
                    f.flush()
            except Exception:
                pass


def _start_file_logging() -> None:
    try:
        LOG_DIR.mkdir(parents=True, exist_ok=True)
        path = LOG_DIR / "receiver.log"
        if path.exists() and path.stat().st_size > 5_000_000:
            path.unlink()
        sys.stdout = _Tee(sys.stdout, path)
        sys.stderr = _Tee(sys.stderr, path)
        print(f"\n===== GlobusMirror receiver started {time.strftime('%Y-%m-%d %H:%M:%S')} =====")
    except Exception:
        pass


_PHONE_LOGGERS: Dict[str, subprocess.Popen] = {}


def _start_phone_log(adb: str, serial: str, creation_flags: int) -> None:
    """Record the phone's GlobusMirror log while it is plugged in (logs/phone.log)."""
    old = _PHONE_LOGGERS.get(serial)
    if old is not None and old.poll() is None:
        return
    try:
        LOG_DIR.mkdir(parents=True, exist_ok=True)
        out = open(LOG_DIR / "phone.log", "a", encoding="utf-8", errors="replace")
        out.write(f"\n===== phone {serial} {time.strftime('%Y-%m-%d %H:%M:%S')} =====\n")
        out.flush()
        _PHONE_LOGGERS[serial] = subprocess.Popen(
            [adb, "-s", serial, "logcat", "-v", "time", "-T", "1",
             "MirrorForegroundSvc:V", "AirMirrorA11y:V", "AudioCaptureSender:V", "VideoEncoder:V",
             "AndroidRuntime:E", "*:S"],
            stdout=out, stderr=subprocess.STDOUT, creationflags=creation_flags,
        )
    except Exception as exc:
        print(f"[USB] Phone log unavailable: {exc}")


def _is_usable_lan_ip(ip: str) -> bool:
    if not ip or ip.startswith("127.") or ip.startswith("169.254.") or ip == "0.0.0.0":
        return False
    parts = ip.split(".")
    return len(parts) == 4 and all(p.isdigit() and 0 <= int(p) <= 255 for p in parts)


def _ip_priority(ip: str) -> int:
    # Prefer physical Wi-Fi / Router / Android Hotspot / Windows Hotspot subnets over virtual switches
    if ip.startswith("192.168.56."):  # VirtualBox host-only
        return 40
    if ip.startswith("192.168."):
        return 10
    if ip.startswith("10."):
        return 20
    if ip.startswith("172."):
        second = int(ip.split(".")[1])
        return 30 if 16 <= second <= 31 else 25
    return 35


def get_lan_ips() -> List[str]:
    """Discover all active local IPv4 addresses 100% offline (no internet gateway required)."""
    found: List[str] = []

    # 1. OS routing table probes against private LAN / Mobile Hotspot / USB-tether subnets (zero packets sent)
    probe_targets = (
        "192.168.43.1",   # Android Wi-Fi hotspot
        "192.168.137.1",  # Windows Mobile Hotspot
        "192.168.42.129", # Android USB tethering
        "192.168.1.1",
        "192.168.0.1",
        "172.20.10.1",
        "10.0.0.1",
        "10.255.255.255",
    )
    for target in probe_targets:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect((target, 80))
            ip = s.getsockname()[0]
            if _is_usable_lan_ip(ip) and ip not in found:
                found.append(ip)
        except OSError:
            pass
        finally:
            s.close()

    # 2. Hostname adapter enumeration (works even with no default route at all)
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if _is_usable_lan_ip(ip) and ip not in found:
                found.append(ip)
    except OSError:
        pass

    found.sort(key=_ip_priority)
    return found


def get_local_ip() -> str:
    ips = get_lan_ips()
    return ips[0] if ips else "127.0.0.1"


def load_paired_tokens() -> Dict[str, str]:
    if not PAIRED_FILE.exists():
        return {}
    try:
        data = json.loads(PAIRED_FILE.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def save_paired_token(token: str, device_name: str) -> None:
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    data = load_paired_tokens()
    data[token] = device_name
    PAIRED_FILE.write_text(json.dumps(data, indent=2), encoding="utf-8")


def get_or_create_usb_token() -> str:
    """Persistent token pushed to USB-authorized phones via ADB for instant zero-code pairing."""
    data = load_paired_tokens()
    for tok, label in data.items():
        if label == USB_TOKEN_KEY and len(tok) >= 24:
            return tok
    tok = secrets.token_hex(16)
    save_paired_token(tok, USB_TOKEN_KEY)
    return tok


def read_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("Socket closed")
        buf.extend(chunk)
    return bytes(buf)


def read_tcp_message(sock: socket.socket) -> Tuple[int, bytes]:
    (total_len,) = struct.unpack(">I", read_exact(sock, 4))
    if total_len < 1 or total_len > 1024 * 1024:
        raise ValueError(f"Invalid TCP frame length: {total_len}")
    raw = read_exact(sock, total_len)
    return raw[0], raw[1:]


def write_tcp_message(sock: socket.socket, msg_type: int, payload: bytes) -> None:
    header = struct.pack(">IB", 1 + len(payload), msg_type)
    sock.sendall(header + payload)


class ReceiverState:
    def __init__(self, pairing_code: str, video_port: int, audio_port: int) -> None:
        self.pairing_code = pairing_code
        self.video_port = video_port
        self.audio_port = audio_port
        self.connected_device: Optional[str] = None
        self.last_disconnect_mono: float = 0.0
        self.explicit_stop: bool = True
        self.codec_name: str = "h264"
        self.stream_width: int = 1280
        self.stream_height: int = 720
        self.target_fps: int = 60
        self.fps: int = 0
        self.bitrate_kbps: int = 0
        self.dropped_frames: int = 0
        self.running: bool = True
        self.frame_queue: queue.Queue = queue.Queue(maxsize=2)
        self.pcm_buf: bytearray = bytearray()
        self.pcm_lock = threading.Lock()
        self.control_client: Optional[socket.socket] = None
        self.control_send_lock = threading.Lock()
        self.lock = threading.Lock()
        self.remote_config_version: int = 0
        self.remote_res_idx: int = 1
        self.remote_fps: int = 0
        self.remote_bitrate_mbps: int = 10
        self.remote_quality_idx: int = 1
        self.client_ip: Optional[str] = None
        self.last_client_ip: Optional[str] = None
        self.audio_enabled: bool = True
        self.decode_box: Optional[Tuple[int, int]] = None
        self.source_size: Optional[Tuple[int, int]] = None
        self.decoder_kind: str = "CPU"
        self.clock_samples: deque = deque(maxlen=31)
        self.clock_offset_us: Optional[float] = None
        self.latency_ms: float = 0.0
        self.failed_pair_attempts: int = 0
        # Privacy mode: the phone left the game, so the PC shows black, mutes and sends no input.
        self.privacy: bool = False
        self.transport: str = ""  # "USB" or "Wi-Fi" while connected
        self.adb_path: Optional[str] = None
        self.usb_devices: int = 0
        self.usb_status: str = ""  # why a plugged-in phone can't be used yet (shown on screen)
        # Secret for the phone-side ShellInputServer. Only the paired GlobusMirror app receives it
        # (over this authenticated control connection), so no other phone app can inject touches.
        self.shell_token: str = secrets.token_hex(16)
        self._last_keyframe_request: float = 0.0

    def accepts_udp_from(self, ip: str) -> bool:
        if self.client_ip is not None:
            return ip == self.client_ip
        # Allow in-flight UDP packets during brief (<6.0s) reconnect / USB->Wi-Fi switch
        if (
            not self.explicit_stop
            and self.last_client_ip == ip
            and (time.monotonic() - self.last_disconnect_mono) < 6.0
        ):
            return True
        return False

    def request_keyframe(self) -> None:
        now = time.monotonic()
        if now - self._last_keyframe_request < 0.25:
            return
        self._last_keyframe_request = now
        sock = self.control_client
        if sock is None:
            return
        try:
            with self.control_send_lock:
                write_tcp_message(sock, MSG_REQUEST_KEYFRAME, b"")
        except OSError:
            pass

    def send_input_event(self, action: int, pointer_id: int, norm_x: float, norm_y: float) -> None:
        sock = self.control_client
        if sock is None:
            return
        if self.privacy and action != 2:  # never touch a non-game app; lifting a finger is fine
            self._count_input(blocked=True)
            return
        self._count_input(blocked=False)
        payload = struct.pack(">BBff", action & 0xFF, pointer_id & 0xFF, norm_x, norm_y)
        try:
            with self.control_send_lock:
                write_tcp_message(sock, MSG_INPUT_EVENT, payload)
        except OSError:
            pass

    def _count_input(self, blocked: bool) -> None:
        """Logs, at most every 5 s, how many touches went to the phone (for troubleshooting)."""
        if blocked:
            self._inputs_blocked = getattr(self, "_inputs_blocked", 0) + 1
        else:
            self._inputs_sent = getattr(self, "_inputs_sent", 0) + 1
        now = time.monotonic()
        if now - getattr(self, "_inputs_logged", 0.0) >= 5.0:
            self._inputs_logged = now
            print(f"[Input] {getattr(self, '_inputs_sent', 0)} touches sent to the phone, "
                  f"{getattr(self, '_inputs_blocked', 0)} held back (privacy) in the last few seconds")
            self._inputs_sent = 0
            self._inputs_blocked = 0

    def send_remote_settings(
        self, res_idx: int, fps: int, bitrate_mbps: int, audio_enabled: Optional[bool] = None
    ) -> None:
        if audio_enabled is None:
            audio_enabled = self.audio_enabled
        sock = self.control_client
        if sock is None:
            return
        payload = struct.pack(
            ">BBIB",
            res_idx & 0xFF,
            fps & 0xFF,
            bitrate_mbps * 1_000_000,
            1 if audio_enabled else 0,
        )
        try:
            with self.control_send_lock:
                write_tcp_message(sock, MSG_REMOTE_SETTINGS, payload)
        except OSError:
            pass


class UdpFrameReassembler:
    """Reassembles fragmented UDP frames with low-latency stale-frame eviction."""

    def __init__(self, max_pending: int = 6) -> None:
        self.max_pending = max_pending
        self.frames: Dict[int, dict] = {}
        self.last_completed_id: int = -1
        self.dropped_count: int = 0
        self.last_pts: Optional[int] = None

    def push_packet(self, data: bytes) -> Optional[Tuple[int, bytes, bool]]:
        if len(data) < UDP_HEADER_SIZE:
            return None
        magic, _stype, flags, frame_id, frag_idx, frag_count, pts_us = struct.unpack(
            UDP_HEADER_FMT, data[:UDP_HEADER_SIZE]
        )
        if magic != UDP_MAGIC or frag_count == 0 or frag_idx >= frag_count:
            return None
        if frame_id <= self.last_completed_id:
            if flags & FLAG_KEYFRAME:
                self.frames.clear()
                self.last_completed_id = -1
            else:
                return None

        payload = data[UDP_HEADER_SIZE:]
        entry = self.frames.get(frame_id)
        if entry is None:
            if len(self.frames) >= self.max_pending:
                oldest_id = min(self.frames.keys())
                if oldest_id < frame_id:
                    del self.frames[oldest_id]
            entry = {
                "frags": [None] * frag_count,
                "received": 0,
                "frag_count": frag_count,
                "is_key": bool(flags & FLAG_KEYFRAME),
                "pts": pts_us,
            }
            self.frames[frame_id] = entry

        if entry["frags"][frag_idx] is None:
            entry["frags"][frag_idx] = payload
            entry["received"] += 1

        if entry["received"] == entry["frag_count"]:
            full_data = b"".join(entry["frags"])
            is_key = entry["is_key"]
            self.last_pts = entry.get("pts")
            del self.frames[frame_id]
            for fid in [fid for fid in self.frames if fid < frame_id]:
                del self.frames[fid]
            if self.last_completed_id >= 0 and frame_id > self.last_completed_id + 1:
                self.dropped_count += frame_id - self.last_completed_id - 1
            self.last_completed_id = frame_id
            return frame_id, full_data, is_key
        return None


def start_mdns_advertiser(lan_ips: List[str], port: int) -> Optional[Zeroconf]:
    valid_ips = [ip for ip in lan_ips if _is_usable_lan_ip(ip)]
    if not valid_ips:
        print("[mDNS] Offline / USB-only mode (waiting for LAN/Hotspot interface)")
        return None
    try:
        zc = Zeroconf()
        hostname = socket.gethostname()
        info = ServiceInfo(
            "_airmirror._tcp.local.",
            f"{hostname}._airmirror._tcp.local.",
            addresses=[socket.inet_aton(ip) for ip in valid_ips],
            port=port,
            properties={"name": hostname, "v": "2"},
        )
        zc.register_service(info)
        print(f"[mDNS] Advertising '{hostname}' on {', '.join(valid_ips)}:{port}")
        return zc
    except Exception as exc:
        print(f"[mDNS] Advertiser unavailable ({exc}); UDP broadcast & USB remain active")
        return None


def stop_mdns_advertiser(zc: Optional[Zeroconf]) -> None:
    if zc is None:
        return
    try:
        zc.unregister_all_services()
        zc.close()
    except Exception:
        pass


def _bind_server_socket(sock: socket.socket, addr: Tuple[str, int]) -> None:
    """Use SO_EXCLUSIVEADDRUSE on Windows so a second receiver instance cannot hijack active ports."""
    if sys.platform == "win32" and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
    else:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(addr)


def udp_discovery_loop(state: ReceiverState, control_port: int) -> None:
    """100% offline LAN / Mobile Hotspot / USB-tether UDP broadcast discovery responder."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        _bind_server_socket(sock, ("0.0.0.0", control_port))
    except OSError as exc:
        print(f"[Discovery] UDP port {control_port} unavailable: {exc}")
        sock.close()
        return
    sock.settimeout(0.8)
    hostname = socket.gethostname()
    reply = f"{DISCOVER_RESP_PREFIX}|{hostname}|{control_port}".encode("utf-8")

    while state.running:
        try:
            data, src = sock.recvfrom(256)
        except socket.timeout:
            continue
        except OSError:
            break
        if data.strip() == DISCOVER_REQ:
            try:
                sock.sendto(reply, src)
            except OSError:
                pass
    sock.close()


def tcp_control_loop(state: ReceiverState, control_port: int) -> None:
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    _bind_server_socket(server, ("0.0.0.0", control_port))
    server.listen(8)
    server.settimeout(1.0)
    print(f"[TCP] Control server listening on port {control_port}")

    while state.running:
        try:
            client, addr = server.accept()
        except socket.timeout:
            continue
        except OSError:
            break

        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        threading.Thread(
            target=handle_control_client,
            args=(state, client, addr),
            daemon=True,
        ).start()
    server.close()


def _preset_index_from_dimensions(w: int, h: int) -> int:
    short_side = min(w, h)
    long_side = max(w, h)
    if short_side > 1456 or long_side > 3300:
        return 3  # 2160p / 4K UHD class (e.g. 3840x2160 or 3840x1728 on 20:9)
    if short_side > 1104 or long_side > 2500:
        return 2  # 1440p class
    if short_side > 736 or long_side > 1700:
        return 1  # 1080p class
    return 0      # 720p class


def handle_control_client(state: ReceiverState, client: socket.socket, addr: Tuple[str, int]) -> None:
    explicit_stop = False
    try:
        client.settimeout(8.0)
        msg_type, payload = read_tcp_message(client)
        if msg_type != MSG_PAIR_REQUEST:
            return
        print(f"[TCP] Pair request from {addr[0]}:{addr[1]}")

        (code_len,) = struct.unpack(">I", payload[:4])
        code_or_token = payload[4 : 4 + code_len].decode("utf-8", errors="replace")
        (name_len,) = struct.unpack(">I", payload[4 + code_len : 8 + code_len])
        device_name = payload[8 + code_len : 8 + code_len + name_len].decode("utf-8", errors="replace")

        paired_tokens = load_paired_tokens()
        if code_or_token in paired_tokens:
            auth_token = code_or_token
        elif hmac.compare_digest(code_or_token.encode("utf-8"), state.pairing_code.encode("utf-8")):
            state.failed_pair_attempts = 0
            auth_token = secrets.token_hex(16)
            save_paired_token(auth_token, device_name)
            print(f"[Pair] Paired new device: {device_name}")
        else:
            print(f"[Pair] Rejected invalid code from {device_name} ({addr[0]})")
            state.failed_pair_attempts += 1
            if state.failed_pair_attempts >= 5:
                state.pairing_code = f"{secrets.randbelow(1_000_000):06d}"
                state.failed_pair_attempts = 0
                print(f"[Pair] Too many failed attempts. New pairing code: {state.pairing_code}")
            resp = struct.pack(">BIHH", PAIR_INVALID_CODE, 0, 0, 0)
            write_tcp_message(client, MSG_PAIR_RESPONSE, resp)
            return

        old_client: Optional[socket.socket] = None
        mode_tag = "USB" if addr[0] == "127.0.0.1" else addr[0]
        with state.lock:
            if state.control_client is not None and state.control_client is not client:
                old_client = state.control_client
            state.connected_device = f"{device_name} ({mode_tag})"
            state.control_client = client
            state.client_ip = addr[0]
            if addr[0] != "127.0.0.1":
                state.last_client_ip = addr[0]
            state.explicit_stop = False
            state.transport = "USB" if addr[0] == "127.0.0.1" else "Wi-Fi"
            if old_client is None:
                state.privacy = False

        if old_client is not None:
            try:
                old_client.close()
            except OSError:
                pass

        token_bytes = auth_token.encode("utf-8")
        # Send all usable LAN/Hotspot IPs (comma-separated) so a phone on Wi-Fi or Hotspot
        # finds the right interface immediately when USB is unplugged, even on multi-NIC PCs.
        all_lan_ips = ",".join(get_lan_ips())
        lan_ip = all_lan_ips.encode("utf-8")
        resp = struct.pack(
            f">BI{len(token_bytes)}sHHI{len(lan_ip)}s",
            PAIR_OK,
            len(token_bytes),
            token_bytes,
            state.video_port,
            state.audio_port,
            len(lan_ip),
            lan_ip,
        )
        write_tcp_message(client, MSG_PAIR_RESPONSE, resp)
        # Unlock the phone's USB touch server for this (paired) app only.
        with state.control_send_lock:
            write_tcp_message(client, MSG_SHELL_INPUT_TOKEN, state.shell_token.encode("ascii"))
        client.settimeout(None)

        while state.running:
            mtype, mpayload = read_tcp_message(client)
            if mtype == MSG_STREAM_CONFIG:
                w, h, fps, codec_id, bitrate_bps, audio_en, _sr, _ch = struct.unpack(
                    ">HHBBIBIB", mpayload[:16]
                )
                r_idx = _preset_index_from_dimensions(w, h)
                mbps = max(1, bitrate_bps // 1_000_000)
                if (r_idx, fps, mbps) == (0, 60, 6):
                    q_idx = 0
                elif (r_idx, fps, mbps) == (1, 60, 10):
                    q_idx = 1
                elif (r_idx, fps, mbps) == (2, 60, 16):
                    q_idx = 2
                else:
                    q_idx = -1

                with state.lock:
                    state.audio_enabled = bool(audio_en)
                    state.stream_width = w
                    state.stream_height = h
                    state.target_fps = fps
                    state.codec_name = "hevc" if codec_id == 1 else "h264"
                    state.remote_res_idx = r_idx
                    state.remote_fps = fps
                    state.remote_bitrate_mbps = mbps
                    state.remote_quality_idx = q_idx
                    state.remote_config_version += 1
                print(
                    f"[Stream] {w}x{h} @ {fps}fps | {state.codec_name} | "
                    f"{mbps}Mbps | audio={'on' if audio_en else 'off'} ({mode_tag})"
                )
            elif mtype == MSG_HEARTBEAT_PING:
                if len(mpayload) >= 20:
                    phone_mono_us, rtt_ms = struct.unpack(">qI", mpayload[8:20])
                    state.clock_samples.append(_now_us() - phone_mono_us - rtt_ms * 500)
                    ordered = sorted(state.clock_samples)
                    state.clock_offset_us = ordered[len(ordered) // 2]
                with state.control_send_lock:
                    write_tcp_message(client, MSG_HEARTBEAT_PONG, mpayload)
            elif mtype == MSG_PRIVACY:
                private = bool(mpayload[:1] == b"\x01")
                if private != state.privacy:
                    state.privacy = private
                    with state.pcm_lock:
                        state.pcm_buf.clear()
                    print(f"[Privacy] {'Phone left the game: PC shows black' if private else 'Back in game'}")
                if not private:
                    state.request_keyframe()
            elif mtype == MSG_STOP_STREAM:
                explicit_stop = True
                print(f"[TCP] {device_name} stopped streaming")
                break
    except (ConnectionError, OSError, ValueError):
        pass
    finally:
        with state.lock:
            if state.control_client is client:
                state.connected_device = None
                state.control_client = None
                state.client_ip = None
                state.last_disconnect_mono = time.monotonic()
                state.explicit_stop = explicit_stop
                state.transport = ""
                if explicit_stop:
                    state.privacy = False
        client.close()


def map_view_to_phone(
    u: float, v: float, rotation_deg: int, crop: Optional[Tuple[float, float, float, float]]
) -> Tuple[float, float]:
    """Position in the shown picture (0..1) -> phone screen position (0..1)."""
    if rotation_deg == 90:
        x, y = v, 1.0 - u
    elif rotation_deg == 180:
        x, y = 1.0 - u, 1.0 - v
    elif rotation_deg == 270:
        x, y = 1.0 - v, u
    else:
        x, y = u, v
    if crop is not None:
        fy0, fy1, fx0, fx1 = crop
        x = fx0 + x * (fx1 - fx0)
        y = fy0 + y * (fy1 - fy0)
    return x, y


def map_phone_to_view(
    x: float, y: float, rotation_deg: int, crop: Optional[Tuple[float, float, float, float]]
) -> Tuple[float, float]:
    """Inverse of map_view_to_phone."""
    if crop is not None:
        fy0, fy1, fx0, fx1 = crop
        x = (x - fx0) / max(fx1 - fx0, 1e-6)
        y = (y - fy0) / max(fy1 - fy0, 1e-6)
    if rotation_deg == 90:
        return 1.0 - y, x
    if rotation_deg == 180:
        return 1.0 - x, 1.0 - y
    if rotation_deg == 270:
        return y, 1.0 - x
    return x, y


def _now_us() -> int:
    return time.monotonic_ns() // 1000


def _create_codec_context(codec_name: str, use_hw: bool) -> Tuple["av.CodecContext", str]:
    if use_hw and sys.platform == "win32":
        try:
            from av.codec.hwaccel import HWAccel

            ctx = av.CodecContext.create(
                codec_name, "r", hwaccel=HWAccel(device_type="d3d11va", allow_software_fallback=True)
            )
            try:
                ctx.options = {"flags": "low_delay"}
            except Exception:
                pass
            return ctx, "GPU"
        except Exception as exc:
            print(f"[Decoder] GPU decoding unavailable ({exc}); using CPU")
            _HWACCEL["on"] = False

    ctx = av.CodecContext.create(codec_name, "r")
    ctx.thread_count = min(8, max(2, os.cpu_count() or 4))
    ctx.thread_type = "SLICE"
    try:
        ctx.options = {"flags": "low_delay", "flags2": "fast"}
    except Exception:
        pass
    return ctx, "CPU"


class LowLatencyDecoder:
    """Zero-buffer slice-threaded video decoder with optional D3D11VA acceleration."""

    def __init__(self, codec_name: str, state: ReceiverState) -> None:
        self.codec_name = codec_name
        self.state = state
        self.errors = 0
        self.empty_packets = 0
        self.ctx, self.kind = _create_codec_context(codec_name, _HWACCEL["on"])
        state.decoder_kind = self.kind

    def decode(self, data: bytes, pts_us: Optional[int] = None) -> list:
        pkt = av.Packet(data)
        if pts_us is not None:
            pkt.pts = pts_us
            pkt.time_base = _US
        try:
            frames = self.ctx.decode(pkt)
            self.errors = 0
            if self.kind == "GPU":
                self.empty_packets = 0 if frames else self.empty_packets + 1
                if self.empty_packets >= 12:
                    self._fall_back_to_cpu()
            return frames
        except Exception:
            self.errors += 1
            if self.kind == "GPU" and self.errors >= 3:
                self._fall_back_to_cpu()
            raise

    def _fall_back_to_cpu(self) -> None:
        _HWACCEL["on"] = False
        self.ctx, self.kind = _create_codec_context(self.codec_name, False)
        self.state.decoder_kind = self.kind
        self.errors = 0
        self.empty_packets = 0
        self.state.request_keyframe()


def _frame_to_rgb(state: ReceiverState, frame: "av.VideoFrame") -> np.ndarray:
    fw, fh = frame.width, frame.height
    if state.source_size != (fw, fh):
        print(f"[Video] Decoded picture is now {fw}x{fh} (phone announced {state.stream_width}x{state.stream_height})")
    state.source_size = (fw, fh)
    box = state.decode_box
    if box:
        scale = min(box[0] / max(fw, 1), box[1] / max(fh, 1), 1.0)
        tw, th = max(2, int(fw * scale)) & ~1, max(2, int(fh * scale)) & ~1
        if scale < 0.999 and (tw, th) != (fw, fh):
            return frame.to_ndarray(width=tw, height=th, format="rgb24", interpolation="FAST_BILINEAR")
    return frame.to_ndarray(format="rgb24")


def _push_frame(state: ReceiverState, rgb: np.ndarray, pts_us: Optional[int]) -> None:
    if state.frame_queue.full():
        try:
            state.frame_queue.get_nowait()
        except queue.Empty:
            pass
    try:
        state.frame_queue.put_nowait((rgb, pts_us))
    except queue.Full:
        pass


def udp_video_loop(state: ReceiverState) -> None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8 * 1024 * 1024)
    _bind_server_socket(sock, ("0.0.0.0", state.video_port))
    sock.settimeout(0.5)
    print(f"[UDP] Video receiver listening on port {state.video_port}")

    reassembler = UdpFrameReassembler(max_pending=6)
    encoded_queue: queue.Queue = queue.Queue(maxsize=4)
    need_keyframe = True
    need_keyframe_since = time.monotonic()
    last_dropped = 0

    bytes_window = 0
    frames_window = 0
    last_stat_time = time.monotonic()
    stat_lock = threading.Lock()

    def decode_worker() -> None:
        nonlocal frames_window
        active_codec_name = state.codec_name
        codec_ctx = LowLatencyDecoder(active_codec_name, state)

        while state.running:
            if state.codec_name != active_codec_name:
                active_codec_name = state.codec_name
                codec_ctx = LowLatencyDecoder(active_codec_name, state)
                state.request_keyframe()

            try:
                frame_bytes, frame_pts = encoded_queue.get(timeout=0.2)
            except queue.Empty:
                continue

            try:
                for frame in codec_ctx.decode(frame_bytes, frame_pts):
                    rgb = _frame_to_rgb(state, frame)
                    with stat_lock:
                        frames_window += 1
                    _push_frame(state, rgb, frame.pts)
            except av.error.InvalidDataError:
                pass
            except Exception as exc:
                print(f"[Decoder] {exc}", file=sys.stderr)

    threading.Thread(target=decode_worker, daemon=True).start()

    while state.running:
        try:
            pkt_data, src = sock.recvfrom(4096)
        except socket.timeout:
            continue
        except OSError:
            break

        if not state.accepts_udp_from(src[0]):
            continue

        bytes_window += len(pkt_data)
        assembled = reassembler.push_packet(pkt_data)
        if assembled is not None:
            _, frame_bytes, is_key = assembled
            if reassembler.dropped_count != last_dropped:
                last_dropped = reassembler.dropped_count
                if not need_keyframe:
                    need_keyframe = True
                    need_keyframe_since = time.monotonic()
            if encoded_queue.full():
                while not encoded_queue.empty():
                    try:
                        encoded_queue.get_nowait()
                    except queue.Empty:
                        break
                if not need_keyframe:
                    need_keyframe = True
                    need_keyframe_since = time.monotonic()
            if is_key:
                need_keyframe = False
            elif need_keyframe and time.monotonic() - need_keyframe_since > 0.4:
                need_keyframe = False
            if need_keyframe:
                state.request_keyframe()
            else:
                try:
                    encoded_queue.put_nowait((frame_bytes, reassembler.last_pts))
                except queue.Full:
                    pass

        now = time.monotonic()
        if now - last_stat_time >= 1.0:
            elapsed = now - last_stat_time
            with stat_lock:
                f_win = frames_window
                frames_window = 0
            with state.lock:
                state.fps = int(f_win / elapsed)
                state.bitrate_kbps = int((bytes_window * 8) / (elapsed * 1000))
                state.dropped_frames = reassembler.dropped_count
            bytes_window = 0
            last_stat_time = now

    sock.close()


def udp_audio_loop(state: ReceiverState) -> None:
    if sd is None:
        return

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 512 * 1024)
    _bind_server_socket(sock, ("0.0.0.0", state.audio_port))
    sock.settimeout(0.5)

    reassembler = UdpFrameReassembler(max_pending=8)
    pcm_buf = state.pcm_buf
    buf_lock = state.pcm_lock
    prebuffer_bytes = 3840 * 3   # 60ms jitter pre-buffer (48kHz stereo 16-bit)
    max_buf_bytes = 3840 * 12    # 240ms latency cap
    primed = False

    def audio_callback(outdata, frames, _time_info, _status) -> None:
        nonlocal primed
        needed = frames * 4
        with buf_lock:
            if not primed:
                if len(pcm_buf) < prebuffer_bytes:
                    outdata[:] = b"\x00" * needed
                    return
                primed = True
            if len(pcm_buf) >= needed:
                outdata[:] = pcm_buf[:needed]
                del pcm_buf[:needed]
            else:
                avail = len(pcm_buf)
                if avail > 0:
                    outdata[:avail] = pcm_buf[:]
                    pcm_buf.clear()
                outdata[avail:] = b"\x00" * (needed - avail)
                primed = False

    stream = None
    try:
        stream = sd.RawOutputStream(
            samplerate=48000,
            channels=2,
            dtype="int16",
            blocksize=960,
            latency="low",
            callback=audio_callback,
        )
        stream.start()
    except Exception as exc:
        print(f"[Audio] Output unavailable: {exc}", file=sys.stderr)
        sock.close()
        return

    try:
        while state.running:
            try:
                pkt_data, src = sock.recvfrom(2048)
            except socket.timeout:
                continue
            except OSError:
                break
            if not state.accepts_udp_from(src[0]):
                continue

            assembled = reassembler.push_packet(pkt_data)
            if assembled is not None:
                _, pcm_bytes, _ = assembled
                if state.privacy:
                    continue
                with buf_lock:
                    pcm_buf.extend(pcm_bytes)
                    if len(pcm_buf) > max_buf_bytes:
                        del pcm_buf[: len(pcm_buf) - prebuffer_bytes]
    finally:
        if stream is not None:
            try:
                stream.stop()
                stream.close()
            except Exception:
                pass
        sock.close()


def find_adb_executable() -> Optional[str]:
    adb = shutil.which("adb")
    if adb:
        return adb
    app_dir = Path(sys.executable).parent if getattr(sys, "frozen", False) else Path(__file__).parent
    candidates = [
        app_dir / "platform-tools" / "adb.exe",
        app_dir / "adb.exe",
    ] + [
        Path(os.environ[v]) / "platform-tools" / "adb.exe"
        for v in ("ANDROID_HOME", "ANDROID_SDK_ROOT")
        if os.environ.get(v)
    ] + [
        Path.home() / "AppData" / "Local" / "Android" / "Sdk" / "platform-tools" / "adb.exe",
        Path("C:/Android/Sdk/platform-tools/adb.exe"),
    ]
    for c in candidates:
        if c.exists():
            return str(c)
    return None


def _start_shell_input_server(adb: str, serial: str, creation_flags: int, token: str) -> None:
    """Start scrcpy-style ShellInputServer (UID 2000) on phone loopback 127.0.0.1:27186 for BGMI multi-touch.

    The server only accepts clients that present `token`; the receiver gives that token to the
    paired GlobusMirror app over the control connection.
    """
    if not token.isalnum():
        return
    shell_cmd = (
        "p=$(pm path --user 0 com.randheswayam.airmirror 2>/dev/null | head -n 1 | cut -d: -f2); "
        "[ -z \"$p\" ] && p=$(pm path com.randheswayam.airmirror 2>/dev/null | head -n 1 | cut -d: -f2); "
        "if [ -n \"$p\" ]; then "
        f"CLASSPATH=\"$p\" nohup app_process / com.randheswayam.airmirror.input.ShellInputServer {token} >/dev/null 2>&1 & "
        "fi"
    )
    try:
        subprocess.Popen(
            [adb, "-s", serial, "shell", shell_cmd],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=creation_flags,
        )
    except Exception:
        pass


def _provision_usb_device(
    adb: str,
    serial: str,
    usb_token: str,
    control_port: int,
    creation_flags: int,
) -> None:
    """Instant USB setup: push pairing token + auto-start intent directly to MainActivity."""
    hostname = socket.gethostname()
    all_lan_ips = ",".join(get_lan_ips())
    cmd = [
        adb, "-s", serial, "shell", "am", "start",
        "-f", "0x24000000",
        "-n", "com.randheswayam.airmirror/.MainActivity",
        "--es", "usb_token", usb_token,
        "--es", "pc_name", hostname,
        "--ei", "pc_port", str(control_port),
        "--ez", "auto_connect", "true",
    ]
    if all_lan_ips:
        cmd.extend(["--es", "pc_lan_ip", all_lan_ips])
    try:
        subprocess.run(
            cmd,
            capture_output=True,
            timeout=5,
            creationflags=creation_flags,
        )
    except Exception as exc:
        print(f"[USB] Auto-launch warning: {exc}")


USB_STATE_HELP = {
    "unauthorized": "waiting for permission. Unlock the phone and tap ALLOW on 'Allow USB debugging?' "
                    "(tick 'Always allow from this computer'). No pop-up? Developer options -> Revoke USB "
                    "debugging authorisations, then replug.",
    "offline": "adb sees the phone but it is offline. Unplug and plug the cable back in; if it stays "
               "offline, turn USB debugging off and on.",
    "no": "Windows has no permission for this phone. Reinstall the phone's USB driver or try another port.",
    "authorizing": "the phone is being authorised, wait a moment...",
    "recovery": "the phone is in recovery mode.",
    "sideload": "the phone is in sideload mode.",
}
USB_NO_PHONE_HELP = (
    "Check: a data cable (not charge-only), Developer options -> USB debugging ON, and on vivo also "
    "'USB debugging (Security settings)'. In the phone's USB notification choose 'File transfer'."
)


def usb_adb_watcher(state: ReceiverState, control_port: int, video_port: int) -> None:
    adb = find_adb_executable()
    if not adb:
        print("[USB] adb not found: USB mode disabled (place platform-tools next to GlobusMirror.exe)")
        return
    print(f"[USB] Ready for instant USB connection ({adb})")
    state.adb_path = adb
    usb_token = get_or_create_usb_token()
    last_devices: set = set()
    last_wireless: set = set()
    creation_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    last_states: Dict[str, str] = {}
    started_at = time.monotonic()
    told_no_phone = False
    last_error = ""

    while state.running:
        try:
            res = subprocess.run(
                [adb, "devices"],
                capture_output=True,
                text=True,
                timeout=6,
                creationflags=creation_flags,
            )
            current = set()
            wireless = set()
            states: Dict[str, str] = {}
            for line in res.stdout.splitlines()[1:]:
                parts = line.strip().split()
                if len(parts) >= 2:
                    states[parts[0]] = parts[1]
            # Explain every phone that adb sees but can't use yet (it used to be ignored silently).
            for serial, st_name in states.items():
                if last_states.get(serial) != st_name and st_name != "device":
                    msg = USB_STATE_HELP.get(st_name, f"adb reports '{st_name}'. Unplug and plug the cable back in.")
                    print(f"[USB] Phone {serial}: {msg}")
                    state.usb_status = msg
            for serial in set(last_states) - set(states):
                print(f"[USB] {serial} is no longer listed by adb")
            last_states = states
            if not states and not told_no_phone and time.monotonic() - started_at > 10:
                told_no_phone = True
                state.usb_status = USB_NO_PHONE_HELP
                print(f"[USB] No phone found over USB yet. {USB_NO_PHONE_HELP}")
            if states:
                told_no_phone = False
            last_error = ""
            for line in res.stdout.splitlines()[1:]:
                parts = line.strip().split()
                if len(parts) >= 2 and parts[1] == "device":
                    serial = parts[0]
                    if "._adb" in serial or ":" in serial:
                        wireless.add(serial)  # wireless debugging: no adb reverse, but touch server works
                        continue
                    current.add(serial)
            for serial in wireless - last_wireless:
                print(f"[ADB] Wireless debugging device {serial}: starting the touch server for keymapping")
                _start_phone_log(adb, serial, creation_flags)
                _start_shell_input_server(adb, serial, creation_flags, state.shell_token)
            last_wireless = wireless

            for serial in current:
                listed = subprocess.run(
                    [adb, "-s", serial, "reverse", "--list"],
                    capture_output=True,
                    text=True,
                    timeout=3,
                    creationflags=creation_flags,
                ).stdout
                missing = [p for p in (control_port, video_port) if f"tcp:{p} tcp:{p}" not in listed]
                for port in missing:
                    subprocess.run(
                        [adb, "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"],
                        capture_output=True,
                        timeout=3,
                        creationflags=creation_flags,
                    )
                if serial not in last_devices:
                    _start_phone_log(adb, serial, creation_flags)
                    _start_shell_input_server(adb, serial, creation_flags, state.shell_token)
                    busy = state.connected_device is not None or (
                        not state.explicit_stop and time.monotonic() - state.last_disconnect_mono < 10.0
                    )
                    if busy:
                        # Already streaming (e.g. over Wi-Fi): the phone switches to USB by itself
                        # within a second. Don't open the app on the phone, it would hide the game.
                        print(f"[USB] Cable plugged in: {serial} (stream moves to USB automatically)")
                    else:
                        print(f"[USB] Instant-pairing USB device {serial}")
                        _provision_usb_device(adb, serial, usb_token, control_port, creation_flags)

            for serial in last_devices - current:
                print(f"[USB] Cable unplugged: {serial} (stream continues over Wi-Fi if available)")
            last_devices = current
            state.usb_devices = len(current)
            if current:
                state.usb_status = ""
        except Exception as exc:
            err = f"{type(exc).__name__}: {exc}"
            if err != last_error:
                last_error = err
                print(f"[USB] adb did not answer ({err}). If Android Studio is open, its adb may be busy; "
                      f"close Android Studio's device tools or run 'adb kill-server'.")
        time.sleep(0.8)


def tcp_media_loop(state: ReceiverState) -> None:
    """Receives video & audio over TCP (used automatically when USB adb reverse is active)."""
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    _bind_server_socket(server, ("127.0.0.1", state.video_port))
    server.listen(8)
    server.settimeout(1.0)
    print(f"[TCP] USB Media server listening on 127.0.0.1:{state.video_port}")

    while state.running:
        try:
            client, _ = server.accept()
        except socket.timeout:
            continue
        except OSError:
            break
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        threading.Thread(target=_handle_tcp_media_client, args=(state, client), daemon=True).start()
    server.close()


def _handle_tcp_media_client(state: ReceiverState, client: socket.socket) -> None:
    active_codec_name = state.codec_name
    codec_ctx = LowLatencyDecoder(active_codec_name, state)

    bytes_window = 0
    frames_window = 0
    last_stat_time = time.monotonic()

    try:
        while state.running:
            if state.codec_name != active_codec_name:
                active_codec_name = state.codec_name
                codec_ctx = LowLatencyDecoder(active_codec_name, state)
                state.request_keyframe()

            stream_type, payload = read_tcp_message(client)
            bytes_window += len(payload)
            if stream_type in (STREAM_VIDEO, STREAM_VIDEO_TS):
                pts_us = None
                if stream_type == STREAM_VIDEO_TS and len(payload) > 8:
                    (pts_us,) = struct.unpack(">q", payload[:8])
                    payload = payload[8:]
                try:
                    for frame in codec_ctx.decode(payload, pts_us):
                        rgb = _frame_to_rgb(state, frame)
                        frames_window += 1
                        _push_frame(state, rgb, frame.pts)
                except av.error.InvalidDataError:
                    pass
                except Exception as exc:
                    print(f"[USB] Decode error: {exc}", file=sys.stderr)
            elif stream_type == STREAM_AUDIO:
                if state.privacy:
                    continue
                with state.pcm_lock:
                    state.pcm_buf.extend(payload)
                    if len(state.pcm_buf) > 3840 * 12:
                        del state.pcm_buf[: len(state.pcm_buf) - 3840 * 3]

            now = time.monotonic()
            # Audio arrives on its own connection over USB: only the video connection reports
            # stats, otherwise the audio thread would overwrite the FPS with 0.
            if stream_type != STREAM_AUDIO and now - last_stat_time >= 1.0:
                elapsed = now - last_stat_time
                with state.lock:
                    state.fps = int(frames_window / elapsed)
                    state.bitrate_kbps = int((bytes_window * 8) / (elapsed * 1000))
                bytes_window = 0
                frames_window = 0
                last_stat_time = now
    except (ConnectionError, OSError, ValueError):
        pass
    finally:
        client.close()


# ---------------------------------------------------------------------- screens
ACCENT = (110, 210, 255)
BG = (14, 16, 22)
CARD = (26, 30, 40)
MUTED = (150, 160, 176)
OK_GREEN = (90, 220, 140)
WARN = (255, 190, 90)


def _card(screen: pygame.Surface, rect: pygame.Rect) -> None:
    pygame.draw.rect(screen, CARD, rect, border_radius=14)


def _fit_text(font: pygame.font.Font, text: str, max_w: int) -> str:
    if max_w <= 0 or font.size(text)[0] <= max_w:
        return text
    ell = "..."
    lo, hi = 0, len(text)
    while lo < hi:
        mid = (lo + hi + 1) // 2
        if font.size(text[:mid] + ell)[0] <= max_w:
            lo = mid
        else:
            hi = mid - 1
    return text[:lo] + ell


def draw_ready_screen(screen, fonts, state: "ReceiverState", lan_ips, port: int, pad_connected: bool) -> None:
    """Waiting screen: pairing code plus the status of each way to connect."""
    screen.fill(BG)
    sw, sh = screen.get_size()
    cx = sw // 2
    y = max(24, sh // 2 - 230)
    title = fonts["title"].render("GlobusMirror", True, (240, 244, 250))
    screen.blit(title, title.get_rect(midtop=(cx, y)))
    sub_text = _fit_text(
        fonts["body"],
        "Low-latency game mirroring. Open GlobusMirror on your phone to connect.",
        sw - 32,
    )
    sub = fonts["body"].render(sub_text, True, MUTED)
    screen.blit(sub, sub.get_rect(midtop=(cx, y + 52)))

    code_card = pygame.Rect(0, 0, min(520, sw - 40), 130)
    code_card.midtop = (cx, y + 96)
    _card(screen, code_card)
    lbl = fonts["label"].render("WI-FI PAIRING CODE", True, MUTED)
    screen.blit(lbl, lbl.get_rect(midtop=(cx, code_card.top + 14)))
    code = " ".join([state.pairing_code[:3], state.pairing_code[3:]])
    code_s = fonts["code"].render(code, True, ACCENT)
    screen.blit(code_s, code_s.get_rect(midtop=(cx, code_card.top + 38)))

    rows = []
    if state.adb_path is None:
        rows.append(("USB", "adb not found: put platform-tools next to GlobusMirror.exe", WARN))
    elif state.usb_devices:
        rows.append(("USB", "Phone detected: connecting automatically", OK_GREEN))
    elif state.usb_status:
        rows.append(("USB", state.usb_status, WARN))
    else:
        rows.append(("USB", "Plug in your phone (USB debugging on) for the lowest latency", MUTED))
    if lan_ips:
        rows.append(("Wi-Fi", f"Ready on {', '.join(lan_ips)} (port {port}). 5 GHz Wi-Fi recommended", OK_GREEN))
    else:
        rows.append(("Wi-Fi", "No network: connect this PC to Wi-Fi or your phone's hotspot", WARN))
    rows.append(("Controller", "Connected: it works as soon as the game starts" if pad_connected
                 else "Optional: plug in an Xbox or PlayStation controller", OK_GREEN if pad_connected else MUTED))

    status_card = pygame.Rect(0, 0, min(760, sw - 40), 30 + 34 * len(rows))
    status_card.midtop = (cx, code_card.bottom + 18)
    _card(screen, status_card)
    ry = status_card.top + 16
    text_x = status_card.left + min(150, max(110, status_card.width // 4))
    max_text_w = max(40, status_card.right - text_x - 16)
    for name, text, color in rows:
        pygame.draw.circle(screen, color, (status_card.left + 26, ry + 11), 6)
        n = fonts["label"].render(name.upper(), True, (230, 234, 240))
        screen.blit(n, (status_card.left + 42, ry + 2))
        t = fonts["body"].render(_fit_text(fonts["body"], text, max_text_w), True, MUTED)
        screen.blit(t, (text_x, ry))
        ry += 34

    hint_str = _fit_text(
        fonts["small"],
        "Ctrl+O menu | Ctrl+S stats | B borderless for OBS | F7 keymapper | F8 aim | F9 edit | F10 profile",
        sw - 24,
    )
    hint = fonts["small"].render(hint_str, True, (110, 120, 135))
    screen.blit(hint, hint.get_rect(midtop=(cx, status_card.bottom + 16)))


def draw_privacy_screen(screen, fonts) -> None:
    """Shown (and captured by OBS) while the phone is outside a game: pure black plus a note."""
    screen.fill((0, 0, 0))
    sw, sh = screen.get_size()
    t = fonts["body"].render("Paused for privacy", True, (200, 205, 215))
    screen.blit(t, t.get_rect(center=(sw // 2, sh // 2 - 14)))
    s2 = fonts["small"].render(
        "Stream resumes when you return to your game (or allow it in Manage games)",
        True,
        (105, 110, 120),
    )
    screen.blit(s2, s2.get_rect(center=(sw // 2, sh // 2 + 16)))


def draw_center_message(screen, fonts, title: str, body: str) -> None:
    screen.fill(BG)
    sw, sh = screen.get_size()
    t = fonts["title"].render(title, True, (240, 244, 250))
    screen.blit(t, t.get_rect(center=(sw // 2, sh // 2 - 24)))
    b = fonts["body"].render(body, True, MUTED)
    screen.blit(b, b.get_rect(center=(sw // 2, sh // 2 + 22)))


def main() -> None:
    parser = argparse.ArgumentParser(description="GlobusMirror PC Receiver (Offline LAN, Hotspot & USB)")
    parser.add_argument("--port", type=int, default=DEFAULT_CONTROL_PORT, help="TCP/UDP control port (default: 27183)")
    parser.add_argument("--video-port", type=int, default=DEFAULT_VIDEO_PORT, help="Video port (default: 27184)")
    parser.add_argument("--audio-port", type=int, default=DEFAULT_AUDIO_PORT, help="Audio port (default: 27185)")
    parser.add_argument("--gpu", action="store_true", help="Enable experimental D3D11VA GPU video decoding")
    parser.add_argument("--borderless", action="store_true", help="Start in borderless mode for OBS Window Capture")
    args = parser.parse_args()
    _start_file_logging()
    if args.gpu:
        _HWACCEL["on"] = True

    # Ensure no older GlobusMirror / python receiver process is already holding the control port.
    try:
        probe_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        _bind_server_socket(probe_sock, ("0.0.0.0", args.port))
        probe_sock.close()
    except OSError:
        print(f"[Error] Port {args.port} is already in use by another GlobusMirror window. Close the other window first.")
        return

    pairing_code = f"{secrets.randbelow(1_000_000):06d}"
    lan_ips = get_lan_ips()
    local_ip = lan_ips[0] if lan_ips else "Offline (USB Ready)"
    print("=" * 56)
    print("  GlobusMirror PC Receiver (Offline Wi-Fi, Hotspot & USB)")
    print(f"  LAN IP       : {', '.join(lan_ips) if lan_ips else 'USB Only (No LAN active)'}")
    print(f"  Pairing Code : {pairing_code}  (USB pairs automatically)")
    print("  Hotkeys      : [B] Borderless [F] Fullscreen [H]/[V] View [R] Rotate [C] Crop [S] Stats [O] Menu [Q] Quit")
    print("  Keymapper    : [F7] On/Off [F8] Aim lock [F9] Edit [F10] Profile [Ctrl+Up/Down] Sensitivity")
    print("=" * 56)

    state = ReceiverState(pairing_code, args.video_port, args.audio_port)
    zc = start_mdns_advertiser(lan_ips, args.port)
    last_net_check = time.monotonic()

    threading.Thread(target=tcp_control_loop, args=(state, args.port), daemon=True).start()
    threading.Thread(target=udp_discovery_loop, args=(state, args.port), daemon=True).start()
    threading.Thread(target=udp_video_loop, args=(state,), daemon=True).start()
    threading.Thread(target=udp_audio_loop, args=(state,), daemon=True).start()
    threading.Thread(target=tcp_media_loop, args=(state,), daemon=True).start()
    threading.Thread(target=usb_adb_watcher, args=(state, args.port, args.video_port), daemon=True).start()

    pygame.init()
    win_w, win_h = 1280, 720
    borderless = args.borderless
    fullscreen = False
    show_stats = False
    view_mode = "auto"
    aspect_mode = "auto"
    rotation_deg = 0
    auto_crop = True
    keymapper = KeyMapper(state.send_input_event)
    pad = ControllerInput(keymapper)
    side_menu = SideMenu()
    video_rect: Tuple[int, int, int, int] = (0, 0, win_w, win_h)

    quality_idx = 1
    res_idx = 1
    fps_val = 0
    bitrate_mbps = 10
    last_remote_cfg_ver = 0

    stable_crop_shape: Optional[Tuple[int, int]] = None
    stable_crop_rect: Optional[Tuple[float, float, float, float]] = None
    pending_crop_rect: Optional[Tuple[float, float, float, float]] = None
    pending_crop_count = 0
    status_until = 0.0
    last_pad_toast_until = 0.0
    toast_text = ""

    def show_km_toast(duration: float = 2.5) -> None:
        nonlocal status_until, toast_text
        status_until = time.monotonic() + duration
        toast_text = keymapper.status_text

    def apply_quality_preset(idx: int) -> None:
        nonlocal quality_idx, res_idx, fps_val, bitrate_mbps
        presets = {0: (0, 60, 6), 1: (1, 60, 10), 2: (2, 60, 16)}
        r, f, b = presets[idx]
        quality_idx, res_idx, fps_val, bitrate_mbps = idx, r, f, b
        state.send_remote_settings(res_idx, fps_val, bitrate_mbps)

    def apply_res(idx: int) -> None:
        nonlocal quality_idx, res_idx, bitrate_mbps
        bitrates = {0: 6, 1: 10, 2: 16, 3: 24}
        quality_idx = -1
        res_idx = idx
        bitrate_mbps = bitrates.get(idx, 10)
        state.send_remote_settings(res_idx, fps_val, bitrate_mbps)

    def apply_fps(val: int) -> None:
        nonlocal quality_idx, fps_val
        quality_idx = -1
        fps_val = val
        state.send_remote_settings(res_idx, fps_val, bitrate_mbps)

    def select_aspect(mode: str) -> None:
        nonlocal aspect_mode, last_video_shape
        aspect_mode = mode
        last_video_shape = None

    def toggle_borderless() -> None:
        nonlocal borderless, fullscreen, screen
        borderless = not borderless
        fullscreen = False
        screen = create_window(win_w, win_h)

    def rotate_90() -> None:
        nonlocal rotation_deg, last_video_shape
        rotation_deg = (rotation_deg + 90) % 360
        last_video_shape = None

    def toggle_crop() -> None:
        nonlocal auto_crop, last_video_shape
        auto_crop = not auto_crop
        last_video_shape = None

    def toggle_stats() -> None:
        nonlocal show_stats
        show_stats = not show_stats

    def toggle_audio() -> None:
        state.audio_enabled = not state.audio_enabled
        state.send_remote_settings(res_idx, fps_val, bitrate_mbps, audio_enabled=state.audio_enabled)

    def cycle_profile() -> None:
        keymapper.next_profile()
        show_km_toast()

    def toggle_hints() -> None:
        keymapper.show_hints = not keymapper.show_hints

    def fit_window_size(src_w: int, src_h: int) -> Tuple[int, int]:
        is_landscape = src_w >= src_h
        if aspect_mode == "16:9":
            return (1280, 720) if is_landscape else (405, 720)
        if aspect_mode == "4:3":
            return (960, 720) if is_landscape else (540, 720)
        if view_mode == "horizontal":
            target_w = 1280
            target_h = max(320, int(target_w * (src_h / max(src_w, 1))))
            if target_h > 860:
                target_h = 720
                target_w = max(480, int(target_h * (src_w / max(src_h, 1))))
            return target_w, target_h
        if view_mode == "vertical":
            target_h = 800
            target_w = max(320, int(target_h * (src_w / max(src_h, 1))))
            return target_w, target_h
        scale = min(1280 / max(src_w, 1), 800 / max(src_h, 1), 1.0)
        return max(320, int(src_w * scale)), max(320, int(src_h * scale))

    def crop_area(rect: Optional[Tuple[float, float, float, float]]) -> float:
        if rect is None:
            return 1.0
        fy0, fy1, fx0, fx1 = rect
        return (fy1 - fy0) * (fx1 - fx0)

    def crop_black_bars(arr: np.ndarray) -> np.ndarray:
        nonlocal stable_crop_shape, stable_crop_rect, pending_crop_rect, pending_crop_count
        h, w, _ = arr.shape
        src_key = state.source_size
        if stable_crop_shape != src_key:
            stable_crop_shape = src_key
            stable_crop_rect = None
            pending_crop_rect = None
            pending_crop_count = 0

        step = 8 if min(h, w) >= 400 else 4
        sample = arr[::step, ::step].max(axis=2)
        row_active = np.where(sample.max(axis=1) > 6)[0]
        col_active = np.where(sample.max(axis=0) > 6)[0]
        if row_active.size > 4 and col_active.size > 4:
            fy0 = max(0.0, (int(row_active[0]) * step - 4) / h)
            fy1 = min(1.0, ((int(row_active[-1]) + 1) * step + 4) / h)
            fx0 = max(0.0, (int(col_active[0]) * step - 4) / w)
            fx1 = min(1.0, ((int(col_active[-1]) + 1) * step + 4) / w)
            if (fy1 - fy0) >= 0.45 and (fx1 - fx0) >= 0.45:
                cand = (fy0, fy1, fx0, fx1)
                tol = 0.015
                if stable_crop_rect is None:
                    stable_crop_rect = cand
                    pending_crop_rect = None
                    pending_crop_count = 0
                elif all(abs(a - b) <= tol for a, b in zip(cand, stable_crop_rect)):
                    pending_crop_rect = None
                    pending_crop_count = 0
                else:
                    if pending_crop_rect is not None and all(
                        abs(a - b) <= tol for a, b in zip(cand, pending_crop_rect)
                    ):
                        pending_crop_count += 1
                    else:
                        pending_crop_rect = cand
                        pending_crop_count = 1
                    if pending_crop_count >= 15:
                        stable_crop_rect = cand
                        pending_crop_rect = None
                        pending_crop_count = 0

        if stable_crop_rect is not None and crop_area(stable_crop_rect) < 0.995:
            fy0, fy1, fx0, fx1 = stable_crop_rect
            return arr[
                int(fy0 * h) : max(int(fy0 * h) + 2, int(fy1 * h)),
                int(fx0 * w) : max(int(fx0 * w) + 2, int(fx1 * w)),
            ]
        return arr

    def active_crop() -> Optional[Tuple[float, float, float, float]]:
        if auto_crop and stable_crop_rect is not None and crop_area(stable_crop_rect) < 0.995:
            return stable_crop_rect
        return None

    keymapper.view_to_phone = lambda u, v: map_view_to_phone(u, v, rotation_deg, active_crop())
    keymapper.phone_to_view = lambda x, y: map_phone_to_view(x, y, rotation_deg, active_crop())

    def create_window(w: int, h: int) -> pygame.Surface:
        flags = pygame.RESIZABLE
        if fullscreen:
            flags = pygame.FULLSCREEN
        elif borderless:
            flags = pygame.NOFRAME
        surf = pygame.display.set_mode((w, h), flags)
        pygame.display.set_caption("GlobusMirror")
        return surf

    screen = create_window(win_w, win_h)
    pad.init()
    font_small = pygame.font.SysFont("Consolas", 16)
    fonts = {
        "title": pygame.font.SysFont("Segoe UI", 40, bold=True),
        "code": pygame.font.SysFont("Consolas", 64, bold=True),
        "body": pygame.font.SysFont("Segoe UI", 20),
        "label": pygame.font.SysFont("Segoe UI", 15, bold=True),
        "small": font_small,
    }
    clock = pygame.time.Clock()

    last_video_shape: Optional[Tuple[int, int]] = None
    last_frame_surf: Optional[pygame.Surface] = None
    last_frame_buf: Optional[np.ndarray] = None
    shown_pts: Optional[int] = None
    last_frame_pos: Tuple[int, int] = (0, 0)

    try:
        while state.running:
            now_mono = time.monotonic()
            # Dynamically track offline Wi-Fi / Hotspot adapter changes without restarting the app
            if state.connected_device is None and (now_mono - last_net_check) >= 3.0:
                last_net_check = now_mono
                new_ips = get_lan_ips()
                if new_ips != lan_ips:
                    lan_ips = new_ips
                    local_ip = lan_ips[0] if lan_ips else "Offline (USB Ready)"
                    stop_mdns_advertiser(zc)
                    zc = start_mdns_advertiser(lan_ips, args.port)

            in_reconnect_grace = (
                state.connected_device is None
                and not state.explicit_stop
                and last_frame_surf is not None
                and (now_mono - state.last_disconnect_mono) < 6.0
            )
            session_active = state.connected_device is not None or in_reconnect_grace

            keymapper.set_blocked(state.privacy)
            for event in pygame.event.get():
                hotkey = None
                ctrl = bool(getattr(event, "mod", 0) & pygame.KMOD_CTRL)
                if pad.handle_event(event, active=session_active):
                    if pad.status_text and pad.status_until > last_pad_toast_until:
                        last_pad_toast_until = pad.status_until
                        status_until = max(status_until, pad.status_until)
                        toast_text = pad.status_text
                    continue
                if event.type == pygame.QUIT:
                    state.running = False
                elif event.type == pygame.VIDEORESIZE and not fullscreen:
                    win_w, win_h = event.w, event.h
                    screen = create_window(win_w, win_h)
                elif (
                    event.type == pygame.MOUSEBUTTONDOWN
                    and event.button == 1
                    and not keymapper.aim_lock
                    and side_menu.handle_click(event.pos)
                ):
                    continue
                elif event.type == pygame.KEYDOWN and event.key == pygame.K_F7:
                    keymapper.toggle_enabled()
                    show_km_toast()
                elif event.type == pygame.KEYDOWN and event.key == pygame.K_F8:
                    if not keymapper.enabled:
                        keymapper.toggle_enabled()
                    keymapper.set_aim_lock(not keymapper.aim_lock)
                elif event.type == pygame.KEYDOWN and event.key == pygame.K_F9:
                    keymapper.toggle_edit_mode()
                elif event.type == pygame.KEYDOWN and event.key == pygame.K_F10:
                    keymapper.next_profile()
                    show_km_toast()
                elif event.type == pygame.KEYDOWN and event.key == pygame.K_F11:
                    fullscreen = not fullscreen
                    screen = create_window(win_w, win_h)
                elif event.type == pygame.KEYDOWN and event.key == pygame.K_ESCAPE:
                    if keymapper.aim_lock:
                        keymapper.set_aim_lock(False)
                    elif keymapper.edit_mode:
                        keymapper.toggle_edit_mode()
                    elif side_menu.open:
                        side_menu.open = False
                    elif fullscreen:
                        fullscreen = False
                        screen = create_window(win_w, win_h)
                elif event.type == pygame.KEYDOWN and ctrl and not keymapper.edit_mode:
                    hotkey = event.key
                elif session_active and keymapper.handle_event(event, video_rect):
                    continue
                elif event.type == pygame.KEYDOWN and not keymapper.enabled and not keymapper.edit_mode:
                    hotkey = event.key

                if hotkey is None:
                    continue
                if hotkey == pygame.K_q:
                    state.running = False
                elif hotkey == pygame.K_o:
                    side_menu.open = not side_menu.open
                elif hotkey == pygame.K_k:
                    keymapper.toggle_enabled()
                    show_km_toast()
                elif hotkey == pygame.K_UP and ctrl:
                    keymapper.adjust_sensitivity(1.15)
                    show_km_toast()
                elif hotkey == pygame.K_DOWN and ctrl:
                    keymapper.adjust_sensitivity(1 / 1.15)
                    show_km_toast()
                elif hotkey == pygame.K_b:
                    borderless = not borderless
                    fullscreen = False
                    screen = create_window(win_w, win_h)
                elif hotkey == pygame.K_f:
                    fullscreen = not fullscreen
                    screen = create_window(win_w, win_h)
                elif hotkey == pygame.K_s:
                    show_stats = not show_stats
                elif hotkey == pygame.K_h:
                    view_mode = "horizontal"
                    last_video_shape = None
                    if not fullscreen:
                        win_w, win_h = 1280, 720
                        screen = create_window(win_w, win_h)
                elif hotkey == pygame.K_v:
                    view_mode = "vertical"
                    last_video_shape = None
                    if not fullscreen:
                        win_w, win_h = 405, 720
                        screen = create_window(win_w, win_h)
                elif hotkey == pygame.K_a:
                    view_mode = "auto"
                    aspect_mode = "auto"
                    last_video_shape = None
                elif hotkey == pygame.K_m:
                    aspect_mode = {"auto": "16:9", "16:9": "4:3", "4:3": "auto"}[aspect_mode]
                    last_video_shape = None
                elif hotkey == pygame.K_r:
                    rotation_deg = (rotation_deg + 90) % 360
                    last_video_shape = None
                elif hotkey == pygame.K_c:
                    auto_crop = not auto_crop
                    last_video_shape = None

            if state.remote_config_version != last_remote_cfg_ver:
                with state.lock:
                    last_remote_cfg_ver = state.remote_config_version
                    res_idx = state.remote_res_idx
                    fps_val = state.remote_fps
                    bitrate_mbps = state.remote_bitrate_mbps
                    quality_idx = state.remote_quality_idx

            box_w, box_h = screen.get_size()
            if active_crop() is not None:
                state.decode_box = None
            elif rotation_deg in (90, 270):
                state.decode_box = (box_h, box_w)
            else:
                state.decode_box = (box_w, box_h)

            try:
                if state.privacy:
                    # Never show (or let OBS record) anything while the phone is outside a game.
                    while True:
                        state.frame_queue.get_nowait()
                rgb, frame_pts = state.frame_queue.get_nowait()
                shown_pts = frame_pts
                if auto_crop:
                    rgb = crop_black_bars(rgb)
                if rotation_deg == 90:
                    rgb = np.rot90(rgb, k=3)
                elif rotation_deg == 180:
                    rgb = np.rot90(rgb, k=2)
                elif rotation_deg == 270:
                    rgb = np.rot90(rgb, k=1)
                if not rgb.flags["C_CONTIGUOUS"]:
                    rgb = np.ascontiguousarray(rgb)

                h, w, _ = rgb.shape
                if active_crop() is not None or state.source_size is None:
                    vw, vh = w, h
                else:
                    vw, vh = state.source_size
                    if rotation_deg in (90, 270):
                        vw, vh = vh, vw
                if (
                    not fullscreen
                    and (
                        last_video_shape is None
                        or abs(last_video_shape[0] - vw) > 48
                        or abs(last_video_shape[1] - vh) > 48
                    )
                ):
                    last_video_shape = (vw, vh)
                    win_w, win_h = fit_window_size(vw, vh)
                    screen = create_window(win_w, win_h)

                last_frame_buf = rgb
                frame_surf = pygame.image.frombuffer(rgb, (w, h), "RGB")
                sw, sh = screen.get_size()
                if aspect_mode != "auto":
                    if not fullscreen:
                        video_rect = (0, 0, sw, sh)
                        last_frame_surf = pygame.transform.scale(frame_surf, (sw, sh))
                        last_frame_pos = (0, 0)
                    else:
                        tr = (16.0 / 9.0) if aspect_mode == "16:9" else (4.0 / 3.0)
                        if w < h:
                            tr = 1.0 / tr
                        if (sw / max(sh, 1)) > tr:
                            dh = sh
                            dw = max(1, int(sh * tr))
                        else:
                            dw = sw
                            dh = max(1, int(sw / tr))
                        ox, oy = (sw - dw) // 2, (sh - dh) // 2
                        video_rect = (ox, oy, dw, dh)
                        last_frame_surf = pygame.transform.scale(frame_surf, (dw, dh))
                        last_frame_pos = (ox, oy)
                elif (w, h) != (sw, sh):
                    scale = min(sw / max(w, 1), sh / max(h, 1))
                    dw, dh = max(1, int(w * scale)), max(1, int(h * scale))
                    ox, oy = (sw - dw) // 2, (sh - dh) // 2
                    video_rect = (ox, oy, dw, dh)
                    if abs(dw - w) <= 2 and abs(dh - h) <= 2:
                        last_frame_surf = frame_surf
                        video_rect = (ox, oy, w, h)
                    else:
                        last_frame_surf = pygame.transform.scale(frame_surf, (dw, dh))
                    last_frame_pos = (ox, oy)
                else:
                    video_rect = (0, 0, sw, sh)
                    last_frame_surf = frame_surf
                    last_frame_pos = (0, 0)
            except queue.Empty:
                pass

            if not session_active:
                last_frame_surf = None
                last_frame_buf = None
                draw_ready_screen(
                    screen, fonts, state, lan_ips, args.port, pad.connected,
                )
            elif state.privacy:
                last_frame_surf = None
                draw_privacy_screen(screen, fonts)
            elif last_frame_surf is not None:
                screen.fill((0, 0, 0))
                screen.blit(last_frame_surf, last_frame_pos)
            else:
                draw_center_message(screen, fonts, "Connected", "Waiting for the first picture from your phone...")

            if session_active:
                keymapper.draw_overlay(screen, font_small, video_rect, borderless=borderless)

            side_menu.draw(
                screen,
                font_small,
                font_small,
                borderless=borderless,
                quality_idx=quality_idx,
                res_idx=res_idx,
                fps_val=fps_val,
                aspect_mode=aspect_mode,
                keymap_on=keymapper.enabled,
                aim_lock=keymapper.aim_lock,
                edit_mode=keymapper.edit_mode,
                auto_crop=auto_crop,
                show_stats=show_stats,
                show_hints=keymapper.show_hints,
                audio_on=state.audio_enabled,
                profile_label=f"P{keymapper.profile_idx} [F10]",
                on_select_quality=apply_quality_preset,
                on_select_res=apply_res,
                on_select_fps=apply_fps,
                on_select_aspect=select_aspect,
                on_toggle_keymap=keymapper.toggle_enabled,
                on_toggle_aim=lambda: (
                    keymapper.toggle_enabled() if not keymapper.enabled else None,
                    keymapper.set_aim_lock(not keymapper.aim_lock),
                ),
                on_toggle_edit=keymapper.toggle_edit_mode,
                on_toggle_hints=toggle_hints,
                on_next_profile=cycle_profile,
                on_toggle_borderless=toggle_borderless,
                on_rotate=rotate_90,
                on_toggle_crop=toggle_crop,
                on_toggle_stats=toggle_stats,
                on_toggle_audio=toggle_audio,
            )

            if show_stats and session_active:
                km_str = " | KeyMap:ON" if keymapper.enabled else ""
                if pad.connected:
                    km_str += " | Pad"
                if state.transport:
                    km_str += f" | {state.transport}"
                aim_str = " | AIM" if keymapper.aim_lock else ""
                lat_str = f"{state.latency_ms:.0f} ms | " if state.latency_ms > 0 else ""
                hud = (
                    f"{state.fps} fps | {lat_str}{state.bitrate_kbps / 1000:.1f} Mbps | "
                    f"drops {state.dropped_frames} | {state.stream_width}x{state.stream_height} "
                    f"{state.codec_name.upper()} {state.decoder_kind} | "
                    f"Aspect:{aspect_mode}{km_str}{aim_str}"
                )
                hud_surf = font_small.render(hud, True, (0, 255, 140), (0, 0, 0))
                screen.blit(hud_surf, (12, 12))

            if now_mono < status_until and toast_text:
                toast = font_small.render(toast_text, True, (255, 255, 255), (0, 0, 0))
                screen.blit(toast, toast.get_rect(midtop=(screen.get_width() // 2, 12)))

            pad.tick(clock.get_time() / 1000.0)
            pygame.display.flip()
            if shown_pts is not None and state.clock_offset_us is not None:
                lat_ms = (_now_us() - (shown_pts + state.clock_offset_us)) / 1000.0
                if -50.0 < lat_ms < 5000.0:
                    state.latency_ms = lat_ms if state.latency_ms == 0 else state.latency_ms * 0.9 + lat_ms * 0.1
            shown_pts = None
            clock.tick(240)
    finally:
        state.running = False
        stop_mdns_advertiser(zc)
        for proc in _PHONE_LOGGERS.values():
            try:
                proc.terminate()
            except Exception:
                pass
        pygame.quit()


if __name__ == "__main__":
    main()
