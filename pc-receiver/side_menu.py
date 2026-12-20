# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 TAN GLOBUS AI
"""
Interactive collapsible side menu for GlobusMirror PC Receiver.
Lets users change Quality, Resolution (up to 2160p), FPS (Auto/30/60/90/120),
Aspect Ratio (Auto/16:9/4:3), KeyMapper, and Window options while mirroring.
"""

from dataclasses import dataclass
from typing import Callable, List, Optional, Tuple

import pygame


@dataclass
class MenuAction:
    rect: pygame.Rect
    callback: Callable[[], None]


class SideMenu:
    WIDTH = 248

    def __init__(self) -> None:
        self.open: bool = False
        self._actions: List[MenuAction] = []
        self._toggle_rect: pygame.Rect = pygame.Rect(0, 0, 0, 0)

    def handle_click(self, pos: Tuple[int, int]) -> bool:
        if self._toggle_rect.collidepoint(pos):
            self.open = not self.open
            return True
        if not self.open:
            return False
        for item in self._actions:
            if item.rect.collidepoint(pos):
                item.callback()
                return True
        # Consume clicks inside the open panel background so they don't tap the phone
        sw = pygame.display.get_surface().get_width() if pygame.display.get_surface() else 1280
        if pos[0] >= sw - self.WIDTH:
            return True
        return False

    def draw(
        self,
        screen: pygame.Surface,
        font_title: pygame.font.Font,
        font_btn: pygame.font.Font,
        *,
        borderless: bool,
        quality_idx: int,
        res_idx: int,
        fps_val: int,
        aspect_mode: str,
        keymap_on: bool,
        aim_lock: bool,
        edit_mode: bool,
        auto_crop: bool,
        show_stats: bool,
        show_hints: bool = True,
        audio_on: bool = True,
        profile_label: str = "Profile [F10]",
        on_select_quality: Callable[[int], None],
        on_select_res: Callable[[int], None],
        on_select_fps: Callable[[int], None],
        on_select_aspect: Callable[[str], None],
        on_toggle_keymap: Callable[[], None],
        on_toggle_aim: Callable[[], None],
        on_toggle_edit: Callable[[], None],
        on_toggle_hints: Optional[Callable[[], None]] = None,
        on_next_profile: Optional[Callable[[], None]] = None,
        on_toggle_borderless: Callable[[], None],
        on_rotate: Callable[[], None],
        on_toggle_crop: Callable[[], None],
        on_toggle_stats: Callable[[], None],
        on_toggle_audio: Optional[Callable[[], None]] = None,
    ) -> None:
        self._actions.clear()
        sw, sh = screen.get_size()

        # Hide floating toggle button in borderless OBS capture mode when menu is closed
        if not self.open and borderless:
            self._toggle_rect = pygame.Rect(0, 0, 0, 0)
            return

        btn_label = "Close" if self.open else "Menu [O]"
        bw, bh = 84, 28
        bx = (sw - self.WIDTH - bw - 8) if self.open else (sw - bw - 12)
        self._toggle_rect = pygame.Rect(max(8, bx), 10, bw, bh)
        pygame.draw.rect(screen, (32, 36, 48), self._toggle_rect, border_radius=6)
        pygame.draw.rect(screen, (90, 140, 220), self._toggle_rect, 1, border_radius=6)
        t_surf = font_btn.render(btn_label, True, (235, 240, 250))
        screen.blit(t_surf, t_surf.get_rect(center=self._toggle_rect.center))

        if not self.open:
            return

        panel_x = sw - self.WIDTH
        panel = pygame.Surface((self.WIDTH, sh), pygame.SRCALPHA)
        panel.fill((18, 21, 28, 232))
        screen.blit(panel, (panel_x, 0))
        pygame.draw.line(screen, (55, 62, 78), (panel_x, 0), (panel_x, sh), 1)

        y = 14
        x0 = panel_x + 12
        inner_w = self.WIDTH - 24

        def add_header(text: str) -> None:
            nonlocal y
            surf = font_title.render(text, True, (150, 175, 210))
            screen.blit(surf, (x0, y))
            y += 20

        def add_row(buttons: List[Tuple[str, bool, Callable[[], None]]]) -> None:
            nonlocal y
            n = len(buttons)
            gap = 6
            w = (inner_w - gap * (n - 1)) // n
            h = 26
            for i, (label, active, cb) in enumerate(buttons):
                r = pygame.Rect(x0 + i * (w + gap), y, w, h)
                bg = (45, 115, 220) if active else (38, 43, 56)
                border = (110, 175, 255) if active else (68, 76, 94)
                pygame.draw.rect(screen, bg, r, border_radius=5)
                pygame.draw.rect(screen, border, r, 1, border_radius=5)
                txt = font_btn.render(label, True, (245, 248, 255))
                screen.blit(txt, txt.get_rect(center=r.center))
                self._actions.append(MenuAction(r, cb))
            y += h + 10

        add_header("Quality Type")
        add_row([
            ("Perf", quality_idx == 0, lambda: on_select_quality(0)),
            ("HD", quality_idx == 1, lambda: on_select_quality(1)),
            ("FHD+", quality_idx == 2, lambda: on_select_quality(2)),
        ])

        add_header("Resolution")
        add_row([
            ("720p", res_idx == 0, lambda: on_select_res(0)),
            ("1080p", res_idx == 1, lambda: on_select_res(1)),
            ("1440p", res_idx == 2, lambda: on_select_res(2)),
            ("2160p", res_idx == 3, lambda: on_select_res(3)),
        ])

        add_header("FPS")
        add_row([
            ("Auto", fps_val == 0, lambda: on_select_fps(0)),
            ("30", fps_val == 30, lambda: on_select_fps(30)),
            ("60", fps_val == 60, lambda: on_select_fps(60)),
            ("90", fps_val == 90, lambda: on_select_fps(90)),
            ("120", fps_val == 120, lambda: on_select_fps(120)),
        ])

        add_header("Aspect Ratio")
        add_row([
            ("Auto", aspect_mode == "auto", lambda: on_select_aspect("auto")),
            ("16:9", aspect_mode == "16:9", lambda: on_select_aspect("16:9")),
            ("4:3", aspect_mode == "4:3", lambda: on_select_aspect("4:3")),
        ])

        add_header("Controls (Keys & Pad)")
        add_row([
            ("KeyMap" if not keymap_on else "KeyMap ON", keymap_on, on_toggle_keymap),
            ("Aim [F8]", aim_lock, on_toggle_aim),
        ])
        if on_next_profile is not None:
            add_row([
                ("Edit [F9]", edit_mode, on_toggle_edit),
                (profile_label, False, on_next_profile),
            ])
        else:
            add_row([
                ("Edit Keys [F9]", edit_mode, on_toggle_edit),
            ])

        add_header("Window & OBS")
        add_row([
            ("Borderless", borderless, on_toggle_borderless),
            ("Rotate 90", False, on_rotate),
        ])
        add_row([
            ("Auto-Crop", auto_crop, on_toggle_crop),
            ("Stats HUD", show_stats, on_toggle_stats),
        ])
        if on_toggle_audio is not None:
            btns = [("Audio ON" if audio_on else "Audio OFF", audio_on, on_toggle_audio)]
            if on_toggle_hints is not None:
                btns.append(("Key Hints", show_hints, on_toggle_hints))
            add_row(btns)
