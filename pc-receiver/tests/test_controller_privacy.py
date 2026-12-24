# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 TAN GLOBUS AI
"""Tests for controller input, privacy mode and USB re-plug behaviour. Run: python -m unittest discover tests"""
import os
import socket
import struct
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

os.environ.setdefault("SDL_VIDEODRIVER", "dummy")
os.environ.setdefault("SDL_AUDIODRIVER", "dummy")
_home = tempfile.mkdtemp(prefix="globusmirror-test-")
os.environ["HOME"] = _home
os.environ["USERPROFILE"] = _home
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import pygame  # noqa: E402

import airmirror_receiver as recv  # noqa: E402
import controller as ctl  # noqa: E402
import keymapper as km  # noqa: E402

pygame.init()
recv.LOG_DIR = Path(_home) / "logs"  # never write test output into the real receiver logs
recv._start_phone_log = lambda *a, **k: None  # tests must not start real adb logcat processes


class Recorder:
    def __init__(self):
        self.events = []

    def __call__(self, action, ptr, x, y):
        self.events.append((action, ptr, round(x, 3), round(y, 3)))

    def actions(self, ptr):
        return [e[0] for e in self.events if e[1] == ptr]


def make_mapper():
    km.PROFILE_DIR = Path(tempfile.mkdtemp()) / "keymaps"
    km.SETTINGS_FILE = km.PROFILE_DIR.parent / "keymapper.json"
    rec = Recorder()
    m = km.KeyMapper(rec)
    return m, rec


def joy_axis(axis, value, iid=0):
    return pygame.event.Event(pygame.JOYAXISMOTION, axis=axis, value=value, instance_id=iid, joy=iid)


def joy_button(button, down, iid=0):
    t = pygame.JOYBUTTONDOWN if down else pygame.JOYBUTTONUP
    return pygame.event.Event(t, button=button, instance_id=iid, joy=iid)


class DeadzoneTest(unittest.TestCase):
    def test_small_drift_ignored_and_full_tilt_reaches_one(self):
        self.assertEqual(ctl.radial_deadzone(0.1, 0.1, 0.18), (0.0, 0.0))
        x, y = ctl.radial_deadzone(1.0, 0.0, 0.18)
        self.assertAlmostEqual(x, 1.0)
        self.assertEqual(y, 0.0)

    def test_axis_and_trigger_normalisation(self):
        self.assertAlmostEqual(ctl.normalize_axis(32767), 1.0)
        self.assertAlmostEqual(ctl.normalize_axis(-0.5), -0.5)
        self.assertAlmostEqual(ctl.normalize_trigger(-1.0, from_joystick=True), 0.0)
        self.assertAlmostEqual(ctl.normalize_trigger(1.0, from_joystick=True), 1.0)
        self.assertAlmostEqual(ctl.normalize_trigger(32767, from_joystick=False), 1.0)


class ControllerTest(unittest.TestCase):
    def setUp(self):
        self.m, self.rec = make_mapper()
        self.pad = ctl.ControllerInput(self.m)
        self.pad.devices[0] = object()  # pretend a plain joystick is connected

    def test_first_input_turns_keymapper_on(self):
        self.assertFalse(self.m.enabled)
        self.pad.handle_event(joy_axis(ctl.AXIS_LX, 0.9))
        self.assertTrue(self.m.enabled)

    def test_left_stick_moves_joystick_and_releases_in_centre(self):
        self.pad.handle_event(joy_axis(ctl.AXIS_LX, 1.0))
        self.assertEqual(self.rec.actions(km.PTR_DPAD)[:2], [km.INPUT_DOWN, km.INPUT_MOVE])
        last = [e for e in self.rec.events if e[1] == km.PTR_DPAD][-1]
        dpad = self.m.keymap["dpad"]
        self.assertGreater(last[2], dpad["cx"])  # pushed right
        self.pad.handle_event(joy_axis(ctl.AXIS_LX, 0.0))
        self.assertEqual(self.rec.actions(km.PTR_DPAD)[-1], km.INPUT_UP)

    def test_half_tilt_moves_less_than_full_tilt(self):
        self.pad.handle_event(joy_axis(ctl.AXIS_LX, 0.5))
        half = [e for e in self.rec.events if e[1] == km.PTR_DPAD][-1][2]
        self.pad.handle_event(joy_axis(ctl.AXIS_LX, 1.0))
        full = [e for e in self.rec.events if e[1] == km.PTR_DPAD][-1][2]
        self.assertLess(half, full)

    def test_triggers_hold_fire_and_ads(self):
        self.pad.handle_event(joy_axis(ctl.AXIS_RT, 1.0))
        self.pad.handle_event(joy_axis(ctl.AXIS_LT, 1.0))
        self.assertEqual(self.rec.actions(km.PTR_FIRE), [km.INPUT_DOWN])
        self.assertEqual(self.rec.actions(km.PTR_ADS), [km.INPUT_DOWN])
        self.pad.handle_event(joy_axis(ctl.AXIS_RT, -1.0))
        self.assertEqual(self.rec.actions(km.PTR_FIRE), [km.INPUT_DOWN, km.INPUT_UP])

    def test_button_presses_bound_screen_spot_and_holds(self):
        self.pad.handle_event(joy_button(0, True))  # A -> "space"
        space = self.m.keymap["keys"]["space"]
        downs = [e for e in self.rec.events if e[0] == km.INPUT_DOWN]
        self.assertEqual((downs[-1][2], downs[-1][3]), (round(space["x"], 3), round(space["y"], 3)))
        self.assertIn("space", self.m.held_keys)
        self.pad.handle_event(joy_button(0, False))
        self.assertNotIn("space", self.m.held_keys)

    def test_right_stick_aims_continuously_then_lifts(self):
        self.pad.handle_event(joy_axis(ctl.AXIS_RX, 1.0))
        t = 100.0
        for _ in range(5):
            t += 0.016
            self.pad.tick(0.016, now=t)
        moves = [e for e in self.rec.events if e[1] == km.PTR_AIM and e[0] == km.INPUT_MOVE]
        self.assertEqual(len(moves), 5)
        self.assertGreater(moves[-1][2], moves[0][2])
        self.pad.handle_event(joy_axis(ctl.AXIS_RX, 0.0))
        self.pad.tick(0.016, now=t + 0.5)
        self.assertEqual(self.rec.actions(km.PTR_AIM)[-1], km.INPUT_UP)

    def test_edit_mode_binds_controller_button_to_selected_spot(self):
        self.m.toggle_edit_mode()
        self.m.selected = "key:g"
        self.pad.handle_event(joy_button(1, True))  # B
        self.assertEqual(self.m.keymap["pad"]["b"], "g")
        self.assertEqual(self.rec.events, [])  # nothing sent to the phone in edit mode

    def test_disconnect_releases_everything(self):
        self.pad.handle_event(joy_axis(ctl.AXIS_RT, 1.0))
        self.pad.handle_event(joy_button(0, True))
        self.pad._close(0)
        self.assertFalse(self.m.fire_held)
        self.assertEqual(self.m.held_keys, {})

    def test_hat_is_dpad(self):
        self.pad.handle_event(pygame.event.Event(pygame.JOYHATMOTION, hat=0, value=(0, 1), instance_id=0, joy=0))
        self.assertIn("1", self.m.held_keys)  # D-pad up -> "1"
        self.pad.handle_event(pygame.event.Event(pygame.JOYHATMOTION, hat=0, value=(0, 0), instance_id=0, joy=0))
        self.assertNotIn("1", self.m.held_keys)

    def test_rebinding_key_keeps_controller_binding(self):
        self.m.toggle_edit_mode()
        self.m.selected = "key:space"
        self.m.handle_event(pygame.event.Event(pygame.KEYDOWN, key=pygame.K_j, mod=0), (0, 0, 100, 100))
        self.assertEqual(self.m.keymap["pad"]["a"], "j")

    def test_profile_with_pad_survives_save_and_reload(self):
        self.m.keymap["pad"]["start"] = "g"
        self.m.keymap["pad_aim_speed"] = 2.5
        self.m.save()
        again = self.m._load_profile(self.m.profile_idx)
        self.assertEqual(again["pad"]["start"], "g")
        self.assertEqual(again["pad_aim_speed"], 2.5)

    def test_inactive_session_does_not_wake_keymapper_but_tracks_devices(self):
        self.pad.handle_event(joy_axis(ctl.AXIS_LX, 0.9), active=False)
        self.assertFalse(self.m.enabled)
        self.assertEqual(self.rec.events, [])

    def test_blocked_controller_resyncs_trigger_when_resumed(self):
        self.pad.handle_event(joy_axis(ctl.AXIS_RT, 1.0))
        self.assertTrue(self.pad.fire)
        self.m.set_blocked(True)
        self.pad.tick(0.016)
        self.assertFalse(self.pad.fire)
        self.m.set_blocked(False)
        self.pad.handle_event(joy_axis(ctl.AXIS_RT, 1.0))
        self.assertEqual(self.rec.actions(km.PTR_FIRE)[-1], km.INPUT_DOWN)


class KeymapperPrivacyTest(unittest.TestCase):
    def test_blocked_sends_no_new_touches_but_lifts_held_ones(self):
        m, rec = make_mapper()
        m.toggle_enabled()
        m.handle_event(pygame.event.Event(pygame.KEYDOWN, key=pygame.K_SPACE, mod=0), (0, 0, 100, 100))
        rec.events.clear()
        m.set_blocked(True)
        self.assertTrue(rec.events and all(e[0] == km.INPUT_UP for e in rec.events))
        rec.events.clear()
        m.handle_event(pygame.event.Event(pygame.KEYDOWN, key=pygame.K_c, mod=0), (0, 0, 100, 100))
        m.handle_event(pygame.event.Event(pygame.MOUSEBUTTONDOWN, button=1, pos=(50, 50)), (0, 0, 100, 100))
        self.assertEqual([e for e in rec.events if e[0] != km.INPUT_UP], [])
        self.assertNotIn("c", m.held_keys)
        self.assertFalse(m.fire_held)
        self.assertFalse(m.aim_active)
        m.set_blocked(False)
        m.handle_event(pygame.event.Event(pygame.KEYDOWN, key=pygame.K_c, mod=0), (0, 0, 100, 100))
        self.assertIn("c", m.held_keys)
        self.assertEqual(rec.events[-1][0], km.INPUT_DOWN)


def _pair(port, code):
    s = socket.create_connection(("127.0.0.1", port))
    cb, nb = code.encode(), b"Test Phone"
    recv.write_tcp_message(s, recv.MSG_PAIR_REQUEST, struct.pack(">I", len(cb)) + cb + struct.pack(">I", len(nb)) + nb)
    t, p = recv.read_tcp_message(s)
    return s, p


class ReceiverPrivacyTest(unittest.TestCase):
    PORT = 38183

    @classmethod
    def setUpClass(cls):
        cls.state = recv.ReceiverState("654321", 38184, 38185)
        threading.Thread(target=recv.tcp_control_loop, args=(cls.state, cls.PORT), daemon=True).start()
        time.sleep(0.4)

    def _wait(self, cond, timeout=2.0):
        end = time.time() + timeout
        while time.time() < end:
            if cond():
                return True
            time.sleep(0.02)
        return False

    def test_privacy_message_blocks_input_and_audio(self):
        st = self.state
        s, p = _pair(self.PORT, st.pairing_code)
        self.assertEqual(p[0], recv.PAIR_OK)
        t, tok = recv.read_tcp_message(s)
        self.assertEqual(t, recv.MSG_SHELL_INPUT_TOKEN)
        self.assertEqual(tok.decode(), st.shell_token)
        self.assertTrue(self._wait(lambda: st.control_client is not None))
        self.assertEqual(st.transport, "USB")  # 127.0.0.1 = adb reverse tunnel
        st.pcm_buf.extend(b"\x01" * 100)
        recv.write_tcp_message(s, recv.MSG_PRIVACY, b"\x01")
        self.assertTrue(self._wait(lambda: st.privacy))
        self.assertEqual(len(st.pcm_buf), 0)  # queued sound from the other app is dropped

        s.settimeout(0.3)
        st.send_input_event(km.INPUT_DOWN, 5, 0.5, 0.5)
        with self.assertRaises(socket.timeout):
            recv.read_tcp_message(s)  # nothing reached the phone
        st.send_input_event(km.INPUT_UP, 5, 0.5, 0.5)
        t, _ = recv.read_tcp_message(s)
        self.assertEqual(t, recv.MSG_INPUT_EVENT)  # a lift is still allowed

        recv.write_tcp_message(s, recv.MSG_PRIVACY, b"\x00")
        self.assertTrue(self._wait(lambda: not st.privacy))
        t, _ = recv.read_tcp_message(s)
        self.assertEqual(t, recv.MSG_REQUEST_KEYFRAME)  # fresh picture when back in game
        s.close()


class ShellTokenTest(unittest.TestCase):
    def test_wrong_code_never_receives_touch_server_token(self):
        st = recv.ReceiverState("222333", 1, 2)
        port = 38283
        threading.Thread(target=recv.tcp_control_loop, args=(st, port), daemon=True).start()
        time.sleep(0.4)
        s, p = _pair(port, "000000")
        self.assertEqual(p[0], recv.PAIR_INVALID_CODE)
        s.settimeout(0.5)
        try:
            data = s.recv(64)
        except socket.timeout:
            data = b""
        self.assertEqual(data, b"")  # connection closed, no token
        s.close()
        st.running = False

    def test_server_command_carries_token_and_rejects_odd_tokens(self):
        cmds = []
        orig = recv.subprocess.Popen
        try:
            recv.subprocess.Popen = lambda cmd, **kw: cmds.append(cmd)
            recv._start_shell_input_server("adb", "SER", 0, "a" * 32)
            recv._start_shell_input_server("adb", "SER", 0, "bad; rm -rf /")
        finally:
            recv.subprocess.Popen = orig
        self.assertEqual(len(cmds), 1)
        self.assertIn("ShellInputServer " + "a" * 32, cmds[0][-1])


class UsbStateHelpTest(unittest.TestCase):
    def test_unauthorized_phone_is_explained(self):
        st = recv.ReceiverState("111111", 1, 2)
        saved = (recv.subprocess.run, recv.find_adb_executable)

        class Res:
            def __init__(self, out):
                self.stdout = out

        try:
            recv.subprocess.run = lambda cmd, **kw: Res("List of devices attached\n10BG3X1CXJ003YN\tunauthorized\n")
            recv.find_adb_executable = lambda: "adb"
            threading.Thread(target=recv.usb_adb_watcher, args=(st, 1, 2), daemon=True).start()
            time.sleep(1.0)
            self.assertIn("Allow USB debugging", st.usb_status)
            self.assertEqual(st.usb_devices, 0)
        finally:
            st.running = False
            time.sleep(0.9)
            recv.subprocess.run, recv.find_adb_executable = saved


class WirelessAdbTest(unittest.TestCase):
    def test_wireless_debugging_starts_touch_server_but_not_app(self):
        st = recv.ReceiverState("111111", 1, 2)
        started, provisioned = [], []
        saved = (recv._start_shell_input_server, recv._provision_usb_device, recv._start_phone_log,
                 recv.subprocess.run, recv.find_adb_executable)

        class Res:
            def __init__(self, out):
                self.stdout = out

        def fake_run(cmd, **kw):
            if cmd[1:] == ["devices"]:
                return Res("List of devices attached\n192.168.1.6:40001\tdevice\n")
            return Res("")

        try:
            recv._start_shell_input_server = lambda adb, serial, flags, token: started.append((serial, token))
            recv._provision_usb_device = lambda *a, **k: provisioned.append(a[1])
            recv._start_phone_log = lambda *a, **k: None
            recv.subprocess.run = fake_run
            recv.find_adb_executable = lambda: "adb"
            threading.Thread(target=recv.usb_adb_watcher, args=(st, 1, 2), daemon=True).start()
            time.sleep(1.2)
            self.assertEqual(started, [("192.168.1.6:40001", st.shell_token)])
            self.assertEqual(provisioned, [])
        finally:
            st.running = False
            time.sleep(0.9)
            (recv._start_shell_input_server, recv._provision_usb_device, recv._start_phone_log,
             recv.subprocess.run, recv.find_adb_executable) = saved


class UsbReplugTest(unittest.TestCase):
    def test_replug_while_streaming_does_not_launch_app(self):
        st = recv.ReceiverState("111111", 1, 2)
        calls = []
        orig_provision, orig_run, orig_find = recv._provision_usb_device, recv.subprocess.run, recv.find_adb_executable

        class Res:
            def __init__(self, out):
                self.stdout = out

        def fake_run(cmd, **kw):
            if cmd[1:] == ["devices"]:
                return Res("List of devices attached\nABC123\tdevice\n")
            return Res("")

        try:
            recv._provision_usb_device = lambda *a, **k: calls.append(a[1])
            recv.subprocess.run = fake_run
            recv.find_adb_executable = lambda: "adb"
            st.connected_device = "Phone (Wi-Fi)"  # already streaming over Wi-Fi
            t = threading.Thread(target=recv.usb_adb_watcher, args=(st, 1, 2), daemon=True)
            t.start()
            time.sleep(1.2)
            self.assertEqual(calls, [])
            self.assertEqual(st.usb_devices, 1)
        finally:
            st.running = False
            time.sleep(0.9)
            recv._provision_usb_device, recv.subprocess.run, recv.find_adb_executable = (
                orig_provision, orig_run, orig_find)

    def test_first_plug_when_idle_launches_app(self):
        st = recv.ReceiverState("111111", 1, 2)
        calls = []
        orig_provision, orig_run, orig_find = recv._provision_usb_device, recv.subprocess.run, recv.find_adb_executable

        class Res:
            def __init__(self, out):
                self.stdout = out

        def fake_run(cmd, **kw):
            if cmd[1:] == ["devices"]:
                return Res("List of devices attached\nXYZ789\tdevice\n")
            return Res("")

        try:
            recv._provision_usb_device = lambda *a, **k: calls.append(a[1])
            recv.subprocess.run = fake_run
            recv.find_adb_executable = lambda: "adb"
            t = threading.Thread(target=recv.usb_adb_watcher, args=(st, 1, 2), daemon=True)
            t.start()
            time.sleep(1.2)
            self.assertEqual(calls, ["XYZ789"])
        finally:
            st.running = False
            time.sleep(0.9)
            recv._provision_usb_device, recv.subprocess.run, recv.find_adb_executable = (
                orig_provision, orig_run, orig_find)


class ScreensRenderTest(unittest.TestCase):
    def test_ready_and_privacy_screens_draw_without_errors(self):
        screen = pygame.display.set_mode((1280, 720))
        fonts = {
            "title": pygame.font.SysFont(None, 40), "code": pygame.font.SysFont(None, 64),
            "body": pygame.font.SysFont(None, 20), "label": pygame.font.SysFont(None, 15),
            "small": pygame.font.SysFont(None, 16),
        }
        st = recv.ReceiverState("123456", 1, 2)
        recv.draw_ready_screen(screen, fonts, st, ["192.168.1.5"], 27183, pad_connected=True)
        narrow = pygame.display.set_mode((405, 720))
        recv.draw_ready_screen(narrow, fonts, st, ["192.168.1.5", "172.17.144.1"], 27183, pad_connected=False)
        recv.draw_privacy_screen(screen, fonts)
        # privacy screen must be (almost) pure black so nothing leaks into OBS
        px = pygame.surfarray.array3d(screen)
        self.assertGreater((px.sum(axis=2) == 0).mean(), 0.95)


if __name__ == "__main__":
    unittest.main()
