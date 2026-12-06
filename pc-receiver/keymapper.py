# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 TAN GLOBUS AI
"""
KeyMapper for the GlobusMirror PC Receiver.

Maps PC keyboard and mouse input to Android touches. All positions are normalized phone
coordinates (0.0..1.0), so a layout works at every resolution and window size.

Features
- WASD movement stick (dpad), mouse-look aim lock (F8), left-click fire, right-click ADS
- Any key can be bound to a screen position; keys are HELD (down/up), not just tapped
- Several keys at once (each binding has its own touch pointer)
- Edit mode (F9): drag buttons, click an empty spot + press a key to add a binding,
  click a button + press a key to rebind, Delete/Backspace to remove
- 5 profiles (one per game), F10 cycles; aim sensitivity per profile (Ctrl+Up / Ctrl+Down)
"""

import json
import math
from pathlib import Path
from typing import Callable, Dict, Optional, Tuple

import pygame

INPUT_DOWN = 0
INPUT_MOVE = 1
INPUT_UP = 2
INPUT_TAP = 3

# Touch pointer ids. Android accepts up to 10-20 simultaneous strokes.
PTR_DPAD, PTR_AIM, PTR_FIRE, PTR_ADS, PTR_MOUSE = 0, 1, 2, 3, 4
PTR_KEYS_FIRST, PTR_KEYS_COUNT = 5, 15

CONFIG_DIR = Path.home() / ".airmirror"
PROFILE_DIR = CONFIG_DIR / "keymaps"
SETTINGS_FILE = CONFIG_DIR / "keymapper.json"
LEGACY_KEYMAP_FILE = CONFIG_DIR / "keymap.json"
PROFILE_COUNT = 5

DEFAULT_KEYMAP = {
    "dpad": {"cx": 0.16, "cy": 0.72, "radius": 0.08},
    "aim": {"cx": 0.68, "cy": 0.45, "sensitivity": 0.0022},
    "fire": {"x": 0.87, "y": 0.72},
    "ads": {"x": 0.90, "y": 0.46},
    "keys": {
        "space": {"x": 0.91, "y": 0.60, "label": "SPACE"},
        "c": {"x": 0.83, "y": 0.84, "label": "C"},
        "z": {"x": 0.92, "y": 0.86, "label": "Z"},
        "r": {"x": 0.76, "y": 0.86, "label": "R"},
        "e": {"x": 0.68, "y": 0.56, "label": "E"},
        "1": {"x": 0.44, "y": 0.88, "label": "1"},
        "2": {"x": 0.56, "y": 0.88, "label": "2"},
        "tab": {"x": 0.12, "y": 0.88, "label": "TAB"},
        "g": {"x": 0.66, "y": 0.88, "label": "G"},
    },
}

MOVE_KEYS = {pygame.K_w: "w", pygame.K_a: "a", pygame.K_s: "s", pygame.K_d: "d"}
# Keys that can never be bound: movement, Esc, and the F-keys (receiver controls).
RESERVED_KEYS = set(MOVE_KEYS) | {pygame.K_ESCAPE} | {
    getattr(pygame, f"K_F{i}") for i in range(1, 13)
}
DELETE_KEYS = {pygame.K_DELETE, pygame.K_BACKSPACE}

Mapper = Callable[[float, float], Tuple[float, float]]


def _identity(x: float, y: float) -> Tuple[float, float]:
    return x, y


def _clamp01(v: float) -> float:
    return max(0.0, min(1.0, v))


class KeyMapper:
    def __init__(self, send_input: Callable[[int, int, float, float], None]) -> None:
        self.send_input = send_input
        self.enabled = False
        self.edit_mode = False
        self.aim_lock = False
        # Set by the receiver: view (window) <-> phone coordinates, aware of rotate/crop.
        self.view_to_phone: Mapper = _identity
        self.phone_to_view: Mapper = _identity

        self.profile_idx = self._load_settings()
        self.keymap = self._load_profile(self.profile_idx)

        # Runtime state
        self.wasd_held = {"w": False, "a": False, "s": False, "d": False}
        self.dpad_active = False
        self.aim_pos = [self.keymap["aim"]["cx"], self.keymap["aim"]["cy"]]
        self.aim_active = False
        self.fire_held = False
        self.ads_held = False
        self.mouse_touch_active = False
        self.held_keys: Dict[str, int] = {}
        self.drag_target: Optional[str] = None
        self.selected: Optional[str] = None
        self.last_click: Optional[Tuple[float, float]] = None
        self.status_text = ""

    # ------------------------------------------------------------------ profiles
    def _load_settings(self) -> int:
        try:
            idx = int(json.loads(SETTINGS_FILE.read_text(encoding="utf-8")).get("profile", 1))
            return idx if 1 <= idx <= PROFILE_COUNT else 1
        except Exception:
            return 1

    def _save_settings(self) -> None:
        try:
            CONFIG_DIR.mkdir(parents=True, exist_ok=True)
            SETTINGS_FILE.write_text(json.dumps({"profile": self.profile_idx}), encoding="utf-8")
        except OSError:
            pass

    @staticmethod
    def _profile_file(idx: int) -> Path:
        return PROFILE_DIR / f"profile{idx}.json"

    def _load_profile(self, idx: int) -> dict:
        path = self._profile_file(idx)
        candidates = [path]
        if idx == 1:
            candidates.append(LEGACY_KEYMAP_FILE)  # keymap from older versions
        for c in candidates:
            try:
                if c.exists():
                    data = json.loads(c.read_text(encoding="utf-8"))
                    return self._normalize(data)
            except Exception:
                pass
        return self._normalize({})

    @staticmethod
    def _normalize(data: dict) -> dict:
        base = json.loads(json.dumps(DEFAULT_KEYMAP))
        for k in ("dpad", "aim", "fire", "ads"):
            if isinstance(data.get(k), dict):
                base[k].update(data[k])
        if isinstance(data.get("keys"), dict):
            base["keys"] = {
                str(name): {
                    "x": _clamp01(float(v.get("x", 0.5))),
                    "y": _clamp01(float(v.get("y", 0.5))),
                    "label": str(v.get("label", str(name).upper()))[:8],
                }
                for name, v in data["keys"].items()
                if isinstance(v, dict)
            }
        if data.get("name"):
            base["name"] = str(data["name"])[:32]
        return base

    def save(self) -> None:
        try:
            PROFILE_DIR.mkdir(parents=True, exist_ok=True)
            self._profile_file(self.profile_idx).write_text(json.dumps(self.keymap, indent=2), encoding="utf-8")
        except OSError:
            pass

    @property
    def profile_name(self) -> str:
        return self.keymap.get("name") or f"Profile {self.profile_idx}"

    def next_profile(self) -> None:
        self.release_all()
        self.save()
        self.profile_idx = self.profile_idx % PROFILE_COUNT + 1
        self.keymap = self._load_profile(self.profile_idx)
        self.aim_pos = [self.keymap["aim"]["cx"], self.keymap["aim"]["cy"]]
        self.selected = None
        self._save_settings()
        self.status_text = f"Keymap: {self.profile_name}"

    def adjust_sensitivity(self, factor: float) -> None:
        aim = self.keymap["aim"]
        aim["sensitivity"] = max(0.0003, min(0.02, aim["sensitivity"] * factor))
        self.save()
        self.status_text = f"Aim sensitivity: {aim['sensitivity'] * 1000:.2f}"

    # ------------------------------------------------------------------ state
    def toggle_enabled(self) -> None:
        self.enabled = not self.enabled
        if not self.enabled:
            self.set_aim_lock(False)
            self.release_all()
        self.status_text = f"Keymapper {'ON' if self.enabled else 'OFF'} ({self.profile_name})"

    def toggle_edit_mode(self) -> None:
        self.edit_mode = not self.edit_mode
        self.release_all()
        self.selected = None
        self.drag_target = None
        if self.edit_mode:
            self.set_aim_lock(False)
        else:
            self.save()

    def set_aim_lock(self, active: bool) -> None:
        self.aim_lock = active
        try:
            pygame.event.set_grab(active)
            pygame.mouse.set_visible(not active)
        except pygame.error:
            pass
        if not active:
            if self.aim_active:
                self.send_input(INPUT_UP, PTR_AIM, self.aim_pos[0], self.aim_pos[1])
                self.aim_active = False
            self._release_buttons()

    def _release_buttons(self) -> None:
        if self.fire_held:
            f = self.keymap["fire"]
            self.send_input(INPUT_UP, PTR_FIRE, f["x"], f["y"])
            self.fire_held = False
        if self.ads_held:
            a = self.keymap["ads"]
            self.send_input(INPUT_UP, PTR_ADS, a["x"], a["y"])
            self.ads_held = False

    def release_all(self) -> None:
        """Lift every finger. Called on disable, profile switch, edit mode and focus loss."""
        for k in self.wasd_held:
            self.wasd_held[k] = False
        if self.dpad_active:
            d = self.keymap["dpad"]
            self.send_input(INPUT_UP, PTR_DPAD, d["cx"], d["cy"])
            self.dpad_active = False
        if self.aim_active:
            self.send_input(INPUT_UP, PTR_AIM, self.aim_pos[0], self.aim_pos[1])
            self.aim_active = False
        self._release_buttons()
        for name, ptr in list(self.held_keys.items()):
            cfg = self.keymap["keys"].get(name)
            if cfg:
                self.send_input(INPUT_UP, ptr, cfg["x"], cfg["y"])
        self.held_keys.clear()
        if self.mouse_touch_active:
            self.send_input(INPUT_UP, PTR_MOUSE, 0.5, 0.5)
            self.mouse_touch_active = False

    # ------------------------------------------------------------------ input helpers
    @staticmethod
    def key_name(key: int) -> str:
        return pygame.key.name(key) or f"key{key}"

    def _pointer_for(self, name: str) -> int:
        """Stable, distinct pointer per binding, so several keys can be held together."""
        used = set(self.held_keys.values())
        names = sorted(self.keymap["keys"])
        preferred = PTR_KEYS_FIRST + (names.index(name) if name in names else 0) % PTR_KEYS_COUNT
        if preferred not in used:
            return preferred
        for i in range(PTR_KEYS_COUNT):
            p = PTR_KEYS_FIRST + i
            if p not in used:
                return p
        return preferred

    def _update_dpad(self) -> None:
        dx = (1.0 if self.wasd_held["d"] else 0.0) - (1.0 if self.wasd_held["a"] else 0.0)
        dy = (1.0 if self.wasd_held["s"] else 0.0) - (1.0 if self.wasd_held["w"] else 0.0)
        dpad = self.keymap["dpad"]
        if dx == 0.0 and dy == 0.0:
            if self.dpad_active:
                self.send_input(INPUT_UP, PTR_DPAD, dpad["cx"], dpad["cy"])
                self.dpad_active = False
            return
        length = math.hypot(dx, dy)
        nx = max(0.01, min(0.99, dpad["cx"] + (dx / length) * dpad["radius"]))
        ny = max(0.01, min(0.99, dpad["cy"] + (dy / length) * dpad["radius"]))
        if not self.dpad_active:
            self.send_input(INPUT_DOWN, PTR_DPAD, dpad["cx"], dpad["cy"])
            self.dpad_active = True
        self.send_input(INPUT_MOVE, PTR_DPAD, nx, ny)

    # ------------------------------------------------------------------ events
    def handle_event(self, event: pygame.event.Event, video_rect: Tuple[int, int, int, int]) -> bool:
        """Returns True if the event was consumed by the KeyMapper."""
        vx, vy, vw, vh = video_rect
        if vw <= 0 or vh <= 0:
            return False

        def to_phone(px: int, py: int) -> Tuple[float, float]:
            u = _clamp01((px - vx) / vw)
            v = _clamp01((py - vy) / vh)
            x, y = self.view_to_phone(u, v)
            return _clamp01(x), _clamp01(y)

        if event.type == getattr(pygame, "WINDOWFOCUSLOST", -1):
            self.release_all()
            return False

        if self.edit_mode:
            return self._handle_edit(event, to_phone)

        # Mouse acts as a finger when aim lock is off
        if not self.enabled or not self.aim_lock:
            if event.type == pygame.MOUSEBUTTONDOWN and event.button == 1:
                nx, ny = to_phone(*event.pos)
                self.mouse_touch_active = True
                self.send_input(INPUT_DOWN, PTR_MOUSE, nx, ny)
                return True
            if event.type == pygame.MOUSEMOTION and self.mouse_touch_active:
                nx, ny = to_phone(*event.pos)
                self.send_input(INPUT_MOVE, PTR_MOUSE, nx, ny)
                return True
            if event.type == pygame.MOUSEBUTTONUP and event.button == 1 and self.mouse_touch_active:
                nx, ny = to_phone(*event.pos)
                self.mouse_touch_active = False
                self.send_input(INPUT_UP, PTR_MOUSE, nx, ny)
                return True

        if not self.enabled:
            return False

        if event.type in (pygame.KEYDOWN, pygame.KEYUP):
            is_down = event.type == pygame.KEYDOWN
            if event.key in MOVE_KEYS:
                self.wasd_held[MOVE_KEYS[event.key]] = is_down
                self._update_dpad()
                return True
            name = self.key_name(event.key)
            cfg = self.keymap["keys"].get(name)
            if cfg is not None:
                if is_down and name not in self.held_keys:
                    ptr = self._pointer_for(name)
                    self.held_keys[name] = ptr
                    self.send_input(INPUT_DOWN, ptr, cfg["x"], cfg["y"])
                elif not is_down and name in self.held_keys:
                    self.send_input(INPUT_UP, self.held_keys.pop(name), cfg["x"], cfg["y"])
            # Game mode: every plain key belongs to the game (receiver shortcuts need Ctrl / F-keys).
            return True

        if self.aim_lock:
            if event.type == pygame.MOUSEMOTION:
                dx, dy = event.rel
                if dx or dy:
                    aim = self.keymap["aim"]
                    sens = aim["sensitivity"]
                    if not self.aim_active:
                        self.aim_pos = [aim["cx"], aim["cy"]]
                        self.send_input(INPUT_DOWN, PTR_AIM, self.aim_pos[0], self.aim_pos[1])
                        self.aim_active = True
                    self.aim_pos[0] += dx * sens
                    self.aim_pos[1] += dy * sens
                    if not (0.25 <= self.aim_pos[0] <= 0.96 and 0.10 <= self.aim_pos[1] <= 0.85):
                        # Out of the look area: lift and re-centre the swipe
                        self.send_input(INPUT_UP, PTR_AIM, self.aim_pos[0], self.aim_pos[1])
                        self.aim_pos = [aim["cx"], aim["cy"]]
                        self.send_input(INPUT_DOWN, PTR_AIM, self.aim_pos[0], self.aim_pos[1])
                    else:
                        self.send_input(INPUT_MOVE, PTR_AIM, self.aim_pos[0], self.aim_pos[1])
                return True
            if event.type in (pygame.MOUSEBUTTONDOWN, pygame.MOUSEBUTTONUP):
                down = event.type == pygame.MOUSEBUTTONDOWN
                act = INPUT_DOWN if down else INPUT_UP
                if event.button == 1:
                    f = self.keymap["fire"]
                    if down != self.fire_held:
                        self.fire_held = down
                        self.send_input(act, PTR_FIRE, f["x"], f["y"])
                    return True
                if event.button == 3:
                    a = self.keymap["ads"]
                    if down != self.ads_held:
                        self.ads_held = down
                        self.send_input(act, PTR_ADS, a["x"], a["y"])
                    return True
        return False

    def _handle_edit(self, event: pygame.event.Event, to_phone) -> bool:
        if event.type == pygame.MOUSEBUTTONDOWN and event.button == 1:
            nx, ny = to_phone(*event.pos)
            hit = self._hit_test(nx, ny)
            self.selected = hit
            self.drag_target = hit
            self.last_click = (nx, ny)
            self.status_text = (
                f"Selected {hit.split(':', 1)[-1].upper()}: drag to move, press a key to rebind, Delete to remove"
                if hit else "Empty spot: press a key to bind it here"
            )
            return True
        if event.type == pygame.MOUSEMOTION and self.drag_target is not None:
            nx, ny = to_phone(*event.pos)
            self._move_target(self.drag_target, nx, ny)
            return True
        if event.type == pygame.MOUSEBUTTONUP and event.button == 1:
            self.drag_target = None
            self.save()
            return True
        if event.type == pygame.KEYDOWN:
            if event.key in DELETE_KEYS:
                if self.selected and self.selected.startswith("key:"):
                    name = self.selected.split(":", 1)[1]
                    self.keymap["keys"].pop(name, None)
                    self.status_text = f"Removed {name.upper()}"
                    self.selected = None
                    self.save()
                return True
            if event.key in RESERVED_KEYS:
                return event.key not in (pygame.K_ESCAPE,) and not (pygame.K_F1 <= event.key <= pygame.K_F12)
            name = self.key_name(event.key)
            label = name.upper() if len(name) <= 6 else name[:6].upper()
            if self.selected and self.selected.startswith("key:"):
                old = self.selected.split(":", 1)[1]
                pos = self.keymap["keys"].pop(old, {"x": 0.5, "y": 0.5})
                self.keymap["keys"][name] = {"x": pos["x"], "y": pos["y"], "label": label}
                self.selected = f"key:{name}"
                self.status_text = f"Rebound {old.upper()} -> {label}"
            elif self.selected is None and self.last_click is not None:
                x, y = self.last_click
                self.keymap["keys"][name] = {"x": x, "y": y, "label": label}
                self.selected = f"key:{name}"
                self.status_text = f"Bound {label}"
            else:
                return True
            self.save()
            return True
        return event.type in (pygame.KEYUP, pygame.MOUSEMOTION, pygame.MOUSEBUTTONUP)

    def _hit_test(self, nx: float, ny: float) -> Optional[str]:
        thresh = 0.045
        d = self.keymap["dpad"]
        if math.hypot(nx - d["cx"], ny - d["cy"]) < d["radius"]:
            return "dpad"
        for name in ("aim", "fire", "ads"):
            pt = self.keymap[name]
            px = pt.get("cx", pt.get("x", 0.5))
            py = pt.get("cy", pt.get("y", 0.5))
            if math.hypot(nx - px, ny - py) < thresh:
                return name
        for kname, pt in self.keymap["keys"].items():
            if math.hypot(nx - pt["x"], ny - pt["y"]) < thresh:
                return f"key:{kname}"
        return None

    def _move_target(self, target: str, nx: float, ny: float) -> None:
        if target in ("dpad", "aim"):
            self.keymap[target]["cx"] = nx
            self.keymap[target]["cy"] = ny
        elif target in ("fire", "ads"):
            self.keymap[target]["x"] = nx
            self.keymap[target]["y"] = ny
        elif target.startswith("key:"):
            k = target.split(":", 1)[1]
            if k in self.keymap["keys"]:
                self.keymap["keys"][k]["x"] = nx
                self.keymap["keys"][k]["y"] = ny

    # ------------------------------------------------------------------ drawing
    def draw_overlay(
        self,
        screen: pygame.Surface,
        font: pygame.font.Font,
        video_rect: Tuple[int, int, int, int],
    ) -> None:
        vx, vy, vw, vh = video_rect
        if vw <= 0 or vh <= 0 or not self.edit_mode:
            return

        def to_px(nx: float, ny: float) -> Tuple[int, int]:
            u, v = self.phone_to_view(nx, ny)
            return int(vx + u * vw), int(vy + v * vh)

        def badge(pos, text, color, radius, selected=False):
            pygame.draw.circle(screen, color, pos, radius, 4 if selected else 2)
            t = font.render(text, True, color, (20, 20, 20))
            screen.blit(t, t.get_rect(center=pos))

        d = self.keymap["dpad"]
        badge(to_px(d["cx"], d["cy"]), "WASD", (0, 200, 255), max(24, int(d["radius"] * min(vw, vh))),
              self.selected == "dpad")
        for name, text, color in (
            ("aim", "AIM (F8)", (255, 200, 0)),
            ("fire", "LMB FIRE", (255, 80, 80)),
            ("ads", "RMB ADS", (180, 120, 255)),
        ):
            pt = self.keymap[name]
            badge(to_px(pt.get("cx", pt.get("x", 0.5)), pt.get("cy", pt.get("y", 0.5))), text, color, 22,
                  self.selected == name)
        for kname, pt in self.keymap["keys"].items():
            badge(to_px(pt["x"], pt["y"]), pt.get("label", kname.upper()), (80, 255, 140), 18,
                  self.selected == f"key:{kname}")

        help_lines = [
            f"EDIT KEYMAP - {self.profile_name}   (F9 save & exit, F10 next profile)",
            "Click empty spot + press key = add | Click button + key = rebind | Delete = remove | Drag = move",
        ]
        if self.status_text:
            help_lines.append(self.status_text)
        y = vy + vh - 22 * len(help_lines) - 8
        for line in help_lines:
            t = font.render(line, True, (255, 255, 255), (0, 0, 0))
            screen.blit(t, (vx + 8, y))
            y += 22
