"""Put text on the Windows clipboard (the «Копировать» menu): plain Win32, no extra dependency."""
from __future__ import annotations

import ctypes
import time
from ctypes import wintypes

CF_UNICODETEXT = 13
GMEM_MOVEABLE = 0x0002

_k32 = ctypes.WinDLL("kernel32", use_last_error=True)
_u32 = ctypes.WinDLL("user32", use_last_error=True)
_k32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
_k32.GlobalAlloc.restype = wintypes.HGLOBAL
_k32.GlobalLock.argtypes = [wintypes.HGLOBAL]
_k32.GlobalLock.restype = ctypes.c_void_p
_k32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
_k32.GlobalFree.argtypes = [wintypes.HGLOBAL]
_u32.OpenClipboard.argtypes = [wintypes.HWND]
_u32.SetClipboardData.argtypes = [wintypes.UINT, wintypes.HANDLE]
_u32.SetClipboardData.restype = wintypes.HANDLE


def copy_text(text: str) -> bool:
    data = (str(text) + "\0").encode("utf-16-le")
    for _ in range(10):  # another program may hold the clipboard for a moment
        if _u32.OpenClipboard(None):
            break
        time.sleep(0.02)
    else:
        return False
    try:
        _u32.EmptyClipboard()
        mem = _k32.GlobalAlloc(GMEM_MOVEABLE, len(data))
        if not mem:
            return False
        ptr = _k32.GlobalLock(mem)
        if not ptr:
            _k32.GlobalFree(mem)
            return False
        ctypes.memmove(ptr, data, len(data))
        _k32.GlobalUnlock(mem)
        if not _u32.SetClipboardData(CF_UNICODETEXT, mem):
            _k32.GlobalFree(mem)  # the system did not take it
            return False
        return True
    finally:
        _u32.CloseClipboard()
