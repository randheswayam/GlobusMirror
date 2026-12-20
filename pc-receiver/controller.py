# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 TAN GLOBUS AI
"""
Game controller support for the GlobusMirror PC Receiver.

Plug an Xbox, PlayStation or other controller into the PC and play phone games with it:
- Left stick  -> movement joystick (analog: half tilt = walk)
- Right stick -> look / aim (continuous, speed set per profile)
- Right trigger -> fire, left trigger -> aim down sights
- Buttons, bumpers and D-pad -> the same on-screen spots as keyboard keys (profile "pad" bindings)

Uses SDL's GameController API when available, so every supported controller reports the same
Xbox-style layout. Unknown devices fall back to the plain joystick API with XInput ordering.
"""

import math
import time
from typing import Dict, Optional, Tuple

import pygame

try:  # pygame-ce ships SDL's GameController API here
    from pygame._sdl2 import controller as sdl_controller
except Exception:  # pragma: no cover - depends on the pygame build
    sdl_controller = None

STICK_DEADZONE = 0.18
AIM_DEADZONE = 0.12
TRIGGER_ON = 0.45
TRIGGER_OFF = 0.30
# Look speed at full right-stick tilt, in phone screen widths per second (before pad_aim_speed).
AIM_SPEED = 0.85
AIM_IDLE_RELEASE_S = 0.12

# SDL GameController button order (SDL_CONTROLLER_BUTTON_*)
SDL_BUTTONS = (
    "a", "b", "x", "y", "back", "guide", "start", "leftstick", "rightstick",
    "leftshoulder", "rightshoulder", "dpup", "dpdown", "dpleft", "dpright",
)
# Plain joystick fallback: XInput button order as SDL reports it on Windows
JOY_BUTTONS = (
    "a", "b", "x", "y", "leftshoulder", "rightshoulder", "back", "start", "leftstick", "rightstick",
)
# Axis ids are the same in both APIs for XInput-style pads: LX, LY, RX, RY, LT, RT
AXIS_LX, AXIS_LY, AXIS_RX, AXIS_RY, AXIS_LT, AXIS_RT = range(6)


def radial_deadzone(x: float, y: float, deadzone: float) -> Tuple[float, float]:
    """Removes stick drift and rescales so movement starts smoothly at the dead zone edge."""
    mag = math.hypot(x, y)
    if mag < deadzone:
        return 0.0, 0.0
    scaled = min(1.0, (mag - deadzone) / (1.0 - deadzone))
    return x / mag * scaled, y / mag * scaled


def normalize_axis(raw: float) -> float:
    """SDL reports -32768..32767 (sticks) or 0..32767 (triggers); pygame joysticks report -1..1."""
    if abs(raw) > 1.5:
        raw = raw / 32767.0
    return max(-1.0, min(1.0, raw))


def normalize_trigger(raw: float, from_joystick: bool) -> float:
    v = normalize_axis(raw)
    # Plain joystick triggers rest at -1 and go to +1.
    return (v + 1.0) / 2.0 if from_joystick else max(0.0, v)


class ControllerInput:
    """Turns controller events into KeyMapper actions."""

    def __init__(self, keymapper) -> None:
        self.km = keymapper
        self.axes: Dict[int, Dict[int, float]] = {}
        self.devices: Dict[int, object] = {}  # instance id -> Controller or Joystick
        self.game_controllers: set = set()  # instance ids handled by the GameController API
        self.fire = False
        self.ads = False
        self.last_aim_input = 0.0
        self.pad_aiming = False
        self.status_text = ""
        self.status_until = 0.0
        self._init_ok = False

    # ------------------------------------------------------------------ setup
    def init(self) -> None:
        try:
            pygame.joystick.init()
            if sdl_controller is not None:
                sdl_controller.init()
            self._init_ok = True
        except Exception as exc:
            print(f"[Controller] Unavailable: {exc}")
            return
        for idx in range(pygame.joystick.get_count()):
            self._open(idx)

    @property
    def connected(self) -> bool:
        return bool(self.devices)

    def _toast(self, text: str) -> None:
        self.status_text = text
        self.status_until = time.monotonic() + 3.0
        print(f"[Controller] {text}")

    def _open(self, device_index: int) -> None:
        try:
            joy = pygame.joystick.Joystick(device_index)
            iid = joy.get_instance_id()
            if iid in self.devices:
                return  # already open (SDL also reports devices present at start-up)
            if sdl_controller is not None and sdl_controller.is_controller(device_index):
                ctrl = sdl_controller.Controller(device_index)
                self.devices[iid] = ctrl
                self.game_controllers.add(iid)
                name = ctrl.name
            else:
                joy.init()
                self.devices[iid] = joy
                name = joy.get_name()
            self._toast(f"Controller connected: {name}")
        except Exception as exc:
            print(f"[Controller] Could not open device {device_index}: {exc}")

    def _close(self, instance_id: int) -> None:
        dev = self.devices.pop(instance_id, None)
        self.game_controllers.discard(instance_id)
        self.axes.pop(instance_id, None)
        if dev is None:
            return
        self.release()
        self._toast("Controller disconnected")

    def _sync_inactive(self) -> None:
        """Keep cached trigger/aim state aligned when KeyMapper releases or blocks input."""
        if self.fire:
            self.fire = False
        if self.ads:
            self.ads = False
        if self.pad_aiming:
            self.pad_aiming = False

    def release(self) -> None:
        """Lift everything the controller was holding."""
        self.axes.clear()
        if self.fire:
            self.km.set_fire(False)
            self.fire = False
        if self.ads:
            self.km.set_ads(False)
            self.ads = False
        if self.pad_aiming:
            self.km.aim_release()
            self.pad_aiming = False
        self.km.set_stick(0.0, 0.0)
        for btn, target in list(self.km.keymap.get("pad", {}).items()):
            if target in self.km.held_keys:
                self.km.press_binding(target, False)

    # ------------------------------------------------------------------ events
    def handle_event(self, event, active: bool = True) -> bool:
        """Returns True if the event came from a controller."""
        et = event.type
        if et == pygame.JOYDEVICEADDED:
            self._open(event.device_index)
            return True
        if et == pygame.JOYDEVICEREMOVED:
            self._close(event.instance_id)
            return True
        if et in (getattr(pygame, "CONTROLLERDEVICEADDED", -1), getattr(pygame, "CONTROLLERDEVICEREMOVED", -1),
                  getattr(pygame, "CONTROLLERDEVICEREMAPPED", -1)):
            return True  # handled through the JOYDEVICE events above

        is_ctrl_evt = et in (
            getattr(pygame, "CONTROLLERAXISMOTION", -1),
            getattr(pygame, "CONTROLLERBUTTONDOWN", -1),
            getattr(pygame, "CONTROLLERBUTTONUP", -1),
        )
        is_joy_evt = et in (pygame.JOYAXISMOTION, pygame.JOYBUTTONDOWN, pygame.JOYBUTTONUP, pygame.JOYHATMOTION)
        if not (is_ctrl_evt or is_joy_evt):
            return False

        iid = getattr(event, "instance_id", getattr(event, "which", None))
        if is_joy_evt and iid in self.game_controllers:
            return True  # same device already reports through the GameController API
        if not active:
            self._sync_inactive()
            return True
        if self.km.blocked:
            self._sync_inactive()
            return True

        self._wake_keymapper()
        if not self.km.enabled or self.km.edit_mode:
            self._sync_inactive()

        dev_key = 0 if iid is None else iid
        dev_axes = self.axes.setdefault(dev_key, {})

        if et in (getattr(pygame, "CONTROLLERAXISMOTION", -1), pygame.JOYAXISMOTION):
            dev_axes[event.axis] = normalize_axis(event.value)
            if event.axis in (AXIS_LT, AXIS_RT):
                self._update_triggers(dev_axes, from_joystick=is_joy_evt)
            elif event.axis in (AXIS_LX, AXIS_LY):
                self._update_stick(dev_axes)
            return True

        if et == pygame.JOYHATMOTION:
            hx, hy = event.value
            for name, on in (("dpleft", hx < 0), ("dpright", hx > 0), ("dpup", hy > 0), ("dpdown", hy < 0)):
                self.km.pad_button(name, on)
            return True

        down = et in (getattr(pygame, "CONTROLLERBUTTONDOWN", -1), pygame.JOYBUTTONDOWN)
        names = SDL_BUTTONS if is_ctrl_evt else JOY_BUTTONS
        if 0 <= event.button < len(names):
            self.km.pad_button(names[event.button], down)
        return True

    def _wake_keymapper(self) -> None:
        if not self.km.enabled and not self.km.edit_mode and not self.km.blocked:
            self.km.toggle_enabled()
            self._toast(f"Controller mode ON ({self.km.profile_name})")

    def _update_stick(self, dev_axes: Dict[int, float]) -> None:
        if not self.km.enabled or self.km.edit_mode or self.km.blocked:
            return
        x, y = radial_deadzone(dev_axes.get(AXIS_LX, 0.0), dev_axes.get(AXIS_LY, 0.0), STICK_DEADZONE)
        self.km.set_stick(x, y)

    def _update_triggers(self, dev_axes: Dict[int, float], from_joystick: bool) -> None:
        if not self.km.enabled or self.km.edit_mode or self.km.blocked:
            return
        rt = normalize_trigger(dev_axes.get(AXIS_RT, -1.0 if from_joystick else 0.0), from_joystick)
        lt = normalize_trigger(dev_axes.get(AXIS_LT, -1.0 if from_joystick else 0.0), from_joystick)
        fire = rt > (TRIGGER_OFF if self.fire else TRIGGER_ON)
        ads = lt > (TRIGGER_OFF if self.ads else TRIGGER_ON)
        if fire != self.fire:
            self.fire = fire
            self.km.set_fire(fire)
        if ads != self.ads:
            self.ads = ads
            self.km.set_ads(ads)

    # ------------------------------------------------------------------ per frame
    def tick(self, dt: float, now: Optional[float] = None) -> None:
        """Called every frame: the right stick turns the camera continuously while held."""
        if not self.devices or not self.km.enabled or self.km.edit_mode or self.km.blocked:
            self._sync_inactive()
            return
        now = time.monotonic() if now is None else now
        # Pick the first controller with non-zero right-stick deflection so multiple pads don't fight.
        rx, ry = 0.0, 0.0
        for dev_axes in self.axes.values():
            cx, cy = radial_deadzone(dev_axes.get(AXIS_RX, 0.0), dev_axes.get(AXIS_RY, 0.0), AIM_DEADZONE)
            if cx or cy:
                rx, ry = cx, cy
                break
        if rx or ry:
            mag = math.hypot(rx, ry)
            # Response curve: speed grows with tilt^1.6, so small tilts give fine aim.
            gain = mag ** 0.6
            speed = AIM_SPEED * float(self.km.keymap.get("pad_aim_speed", 1.0)) * min(dt, 0.05)
            self.km.aim_move(rx * gain * speed, ry * gain * speed)
            self.pad_aiming = True
            self.last_aim_input = now
        elif self.pad_aiming and now - self.last_aim_input > AIM_IDLE_RELEASE_S and not self.km.aim_lock:
            # Stick back in the centre: lift the look finger so the next flick starts fresh.
            self.km.aim_release()
            self.pad_aiming = False
