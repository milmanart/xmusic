"""Global hotkeys through Win32 ``RegisterHotKey`` (no keyboard hook, nothing reads your typing)."""
from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import logging
import threading
from typing import Callable

log = logging.getLogger(__name__)

MOD = {"alt": 0x1, "ctrl": 0x2, "control": 0x2, "shift": 0x4, "win": 0x8}
MOD_NOREPEAT = 0x4000
WM_HOTKEY = 0x0312
WM_QUIT = 0x0012
VK_NAMES = {
    "space": 0x20, "enter": 0x0D, "tab": 0x09, "esc": 0x1B, "backspace": 0x08, "insert": 0x2D, "delete": 0x2E,
    "home": 0x24, "end": 0x23, "pageup": 0x21, "pagedown": 0x22, "left": 0x25, "up": 0x26, "right": 0x27,
    "down": 0x28, "pause": 0x13,
    "mediaplaypause": 0xB3, "medianext": 0xB0, "mediaprev": 0xB1, "mediastop": 0xB2,
}


def parse(combo: str) -> tuple[int, int] | None:
    """``"Ctrl+Alt+V"`` → ``(modifiers, vk)``."""
    mods, vk = 0, None
    for part in (p.strip().lower() for p in combo.split("+") if p.strip()):
        if part in MOD:
            mods |= MOD[part]
        elif part in VK_NAMES:
            vk = VK_NAMES[part]
        elif len(part) == 1 and part.isalnum():
            vk = ord(part.upper())
        elif part.startswith("f") and part[1:].isdigit() and 1 <= int(part[1:]) <= 24:
            vk = 0x6F + int(part[1:])
        else:
            return None
    return (mods, vk) if vk is not None else None


class HotkeyManager:
    def __init__(self) -> None:
        self._bindings: dict[str, Callable[[], None]] = {}
        self._thread: threading.Thread | None = None
        self._tid = 0
        self.failed: list[str] = []
        self._ready = threading.Event()

    def apply(self, bindings: dict[str, Callable[[], None]]) -> list[str]:
        """Replace all hotkeys; returns the combos Windows refused (taken by another app)."""
        self.stop()
        self._bindings = dict(bindings)
        self._ready.clear()
        self._thread = threading.Thread(target=self._loop, name="hotkeys", daemon=True)
        self._thread.start()
        self._ready.wait(2.0)
        return self.failed

    def stop(self) -> None:
        if self._thread and self._thread.is_alive() and self._tid:
            ctypes.windll.user32.PostThreadMessageW(self._tid, WM_QUIT, 0, 0)
            self._thread.join(timeout=2.0)
        self._thread = None
        self._tid = 0

    def _loop(self) -> None:
        user32 = ctypes.windll.user32
        self._tid = ctypes.windll.kernel32.GetCurrentThreadId()
        ids: dict[int, Callable[[], None]] = {}
        self.failed = []
        for n, (combo, cb) in enumerate(self._bindings.items(), start=1):
            parsed = parse(combo)
            if parsed is None or not user32.RegisterHotKey(None, n, parsed[0] | MOD_NOREPEAT, parsed[1]):
                self.failed.append(combo)
                continue
            ids[n] = cb
        self._ready.set()
        msg = wt.MSG()
        while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
            if msg.message == WM_HOTKEY and msg.wParam in ids:
                try:
                    ids[msg.wParam]()
                except Exception:  # noqa: BLE001
                    log.exception("hotkey handler")
        for n in ids:
            user32.UnregisterHotKey(None, n)
