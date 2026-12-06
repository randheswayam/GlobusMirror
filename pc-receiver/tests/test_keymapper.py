# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 TAN GLOBUS AI
"""Unit tests for the keymapper and view<->phone coordinate mapping. Run: python -m unittest discover tests"""
import os
import sys
import tempfile
import unittest
from pathlib import Path

os.environ.setdefault("SDL_VIDEODRIVER", "dummy")
os.environ.setdefault("SDL_AUDIODRIVER", "dummy")
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import numpy as np  # noqa: E402
import pygame  # noqa: E402

import keymapper as km  # noqa: E402
import airmirror_receiver as recv  # noqa: E402

pygame.init()
RECT = (0, 0, 1000, 500)


def key(event_type, k):
    return pygame.event.Event(event_type, key=k, mod=0)


class MappingTest(unittest.TestCase):
    def _shown(self, img, rotation, crop):
        """Reproduce the receiver: crop first, then np.rot90 for the view rotation."""
        h, w = img.shape[:2]
        if crop:
            fy0, fy1, fx0, fx1 = crop
            img = img[int(fy0 * h):int(fy1 * h), int(fx0 * w):int(fx1 * w)]
        k = {0: 0, 90: 3, 180: 2, 270: 1}[rotation]
        return np.rot90(img, k=k)

    def test_click_lands_on_same_phone_pixel_for_every_rotation_and_crop(self):
        H, W = 400, 800
        for crop in (None, (0.1, 0.9, 0.2, 0.8)):
            for rotation in (0, 90, 180, 270):
                for (r, c) in ((100, 300), (250, 500), (60, 200)):
                    img = np.zeros((H, W), np.uint8)
                    img[r, c] = 255
                    shown = self._shown(img, rotation, crop)
                    rr, cc = np.argwhere(shown == 255)[0]
                    sh, sw = shown.shape
                    u, v = (cc + 0.5) / sw, (rr + 0.5) / sh
                    x, y = recv.map_view_to_phone(u, v, rotation, crop)
                    self.assertAlmostEqual(x, (c + 0.5) / W, delta=2.0 / W, msg=f"rot={rotation} crop={crop}")
                    self.assertAlmostEqual(y, (r + 0.5) / H, delta=2.0 / H, msg=f"rot={rotation} crop={crop}")

    def test_inverse_roundtrip(self):
        for crop in (None, (0.05, 0.95, 0.1, 0.9)):
            for rotation in (0, 90, 180, 270):
                x, y = recv.map_view_to_phone(0.3, 0.7, rotation, crop)
                u, v = recv.map_phone_to_view(x, y, rotation, crop)
                self.assertAlmostEqual(u, 0.3, places=6)
                self.assertAlmostEqual(v, 0.7, places=6)


class KeyMapperTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        d = Path(self.tmp.name)
        km.CONFIG_DIR = d
        km.PROFILE_DIR = d / "keymaps"
        km.SETTINGS_FILE = d / "keymapper.json"
        km.LEGACY_KEYMAP_FILE = d / "keymap.json"
        self.sent = []
        self.m = km.KeyMapper(lambda a, p, x, y: self.sent.append((a, p, round(x, 3), round(y, 3))))
        self.m.toggle_enabled()
        self.sent.clear()

    def tearDown(self):
        self.tmp.cleanup()

    def test_mapped_key_is_held_until_released(self):
        self.assertTrue(self.m.handle_event(key(pygame.KEYDOWN, pygame.K_r), RECT))
        self.assertEqual([s[0] for s in self.sent], [km.INPUT_DOWN])
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_r), RECT)  # auto-repeat ignored
        self.assertEqual(len(self.sent), 1)
        self.m.handle_event(key(pygame.KEYUP, pygame.K_r), RECT)
        self.assertEqual([s[0] for s in self.sent], [km.INPUT_DOWN, km.INPUT_UP])
        self.assertEqual(self.sent[0][1], self.sent[1][1])

    def test_two_keys_use_different_fingers(self):
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_r), RECT)
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_e), RECT)
        self.assertNotEqual(self.sent[0][1], self.sent[1][1])

    def test_game_mode_swallows_unmapped_and_shortcut_keys(self):
        for k in (pygame.K_q, pygame.K_s, pygame.K_o, pygame.K_k, pygame.K_b):
            self.assertTrue(self.m.handle_event(key(pygame.KEYDOWN, k), RECT), pygame.key.name(k))

    def test_disabled_keymapper_passes_keys_to_receiver(self):
        self.m.toggle_enabled()
        self.assertFalse(self.m.handle_event(key(pygame.KEYDOWN, pygame.K_q), RECT))

    def test_wasd_moves_stick_and_releases(self):
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_w), RECT)
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_d), RECT)
        self.m.handle_event(key(pygame.KEYUP, pygame.K_w), RECT)
        self.m.handle_event(key(pygame.KEYUP, pygame.K_d), RECT)
        acts = [s[0] for s in self.sent]
        self.assertEqual(acts[0], km.INPUT_DOWN)
        self.assertEqual(acts[-1], km.INPUT_UP)
        self.assertTrue(all(s[1] == km.PTR_DPAD for s in self.sent))
        d = self.m.keymap["dpad"]
        self.assertGreater(self.sent[2][2], d["cx"])  # W+D: moved right
        self.assertLess(self.sent[2][3], d["cy"])  # and up

    def test_release_all_lifts_every_finger(self):
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_w), RECT)
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_r), RECT)
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_e), RECT)
        downs = {s[1] for s in self.sent if s[0] == km.INPUT_DOWN}
        self.sent.clear()
        self.m.release_all()
        ups = {s[1] for s in self.sent if s[0] == km.INPUT_UP}
        self.assertEqual(downs, ups)

    def test_edit_mode_add_rebind_delete_and_persist(self):
        self.m.toggle_edit_mode()
        click = pygame.event.Event(pygame.MOUSEBUTTONDOWN, button=1, pos=(100, 100))
        self.m.handle_event(click, RECT)  # empty spot
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_q), RECT)
        self.assertIn("q", self.m.keymap["keys"])
        self.assertAlmostEqual(self.m.keymap["keys"]["q"]["x"], 0.1, places=3)
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_x), RECT)  # rebind selected q -> x
        self.assertNotIn("q", self.m.keymap["keys"])
        self.assertIn("x", self.m.keymap["keys"])
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_DELETE), RECT)
        self.assertNotIn("x", self.m.keymap["keys"])
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_F5), RECT)  # reserved: never bound
        self.assertNotIn("f5", self.m.keymap["keys"])
        self.m.handle_event(click, RECT)
        self.m.handle_event(key(pygame.KEYDOWN, pygame.K_v), RECT)
        self.m.toggle_edit_mode()  # saves
        reloaded = km.KeyMapper(lambda *a: None)
        self.assertIn("v", reloaded.keymap["keys"])

    def test_profiles_are_separate_and_remembered(self):
        self.m.keymap["keys"]["p"] = {"x": 0.5, "y": 0.5, "label": "P"}
        self.m.save()
        self.m.next_profile()
        self.assertEqual(self.m.profile_idx, 2)
        self.assertNotIn("p", self.m.keymap["keys"])
        reloaded = km.KeyMapper(lambda *a: None)
        self.assertEqual(reloaded.profile_idx, 2)
        for _ in range(4):
            reloaded.next_profile()
        self.assertEqual(reloaded.profile_idx, 1)
        self.assertIn("p", reloaded.keymap["keys"])

    def test_sensitivity_is_clamped(self):
        for _ in range(100):
            self.m.adjust_sensitivity(2.0)
        self.assertLessEqual(self.m.keymap["aim"]["sensitivity"], 0.02)
        for _ in range(200):
            self.m.adjust_sensitivity(0.5)
        self.assertGreaterEqual(self.m.keymap["aim"]["sensitivity"], 0.0003)

    def test_fire_button_never_sends_duplicate_downs(self):
        self.m.aim_lock = True
        press = pygame.event.Event(pygame.MOUSEBUTTONDOWN, button=1, pos=(10, 10))
        release = pygame.event.Event(pygame.MOUSEBUTTONUP, button=1, pos=(10, 10))
        for e in (press, press, release, release):
            self.m.handle_event(e, RECT)
        fire = [s[0] for s in self.sent if s[1] == km.PTR_FIRE]
        self.assertEqual(fire, [km.INPUT_DOWN, km.INPUT_UP])

    def test_clicks_use_view_mapping(self):
        self.m.toggle_enabled()  # off: mouse acts as a finger
        self.m.view_to_phone = lambda u, v: recv.map_view_to_phone(u, v, 90, None)
        self.m.handle_event(pygame.event.Event(pygame.MOUSEBUTTONDOWN, button=1, pos=(250, 100)), RECT)
        a, p, x, y = self.sent[-1]
        self.assertEqual((x, y), (0.2, 0.75))


if __name__ == "__main__":
    unittest.main()
