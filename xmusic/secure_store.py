"""Windows DPAPI: secrets are encrypted for the current Windows user only, so a copied file is useless elsewhere."""
from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import json
import os
import threading
import time
from pathlib import Path

_ENTROPY = b"xMusic/sign-in/v1"


class _Blob(ctypes.Structure):
    _fields_ = [("cbData", wt.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]


def _blob(data: bytes) -> tuple[_Blob, ctypes.Array]:
    """The struct *and* the buffer it points into: the struct only holds a raw pointer, so the caller has to keep the
    buffer referenced until the Win32 call returns (otherwise it is freed while crypt32 still reads it)."""
    buf = ctypes.create_string_buffer(data, len(data))
    return _Blob(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char))), buf


def _take(blob: _Blob) -> bytes:
    try:
        return ctypes.string_at(blob.pbData, blob.cbData)
    finally:
        ctypes.windll.kernel32.LocalFree(blob.pbData)


_CRYPTPROTECT_UI_FORBIDDEN = 0x1


def protect(data: bytes) -> bytes:
    src, src_buf = _blob(data)
    entropy, entropy_buf = _blob(_ENTROPY)
    out = _Blob()
    ok = ctypes.windll.crypt32.CryptProtectData(
        ctypes.byref(src), "xMusic", ctypes.byref(entropy), None, None,
        _CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(out),
    )
    if not ok:
        raise OSError(ctypes.GetLastError(), "CryptProtectData failed")
    del src_buf, entropy_buf  # the call is over; only now may the pointed-to buffers go away
    return _take(out)


def unprotect(data: bytes) -> bytes:
    src, src_buf = _blob(data)
    entropy, entropy_buf = _blob(_ENTROPY)
    out = _Blob()
    ok = ctypes.windll.crypt32.CryptUnprotectData(
        ctypes.byref(src), None, ctypes.byref(entropy), None, None,
        _CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(out),
    )
    if not ok:
        raise OSError(ctypes.GetLastError(), "CryptUnprotectData failed")
    del src_buf, entropy_buf
    return _take(out)


class SecretFile:
    """A JSON value stored DPAPI-encrypted on disk."""

    def __init__(self, path: Path) -> None:
        self.path = path
        self._lock = threading.Lock()

    def load(self):
        if not self.path.is_file():
            return None
        for attempt in range(10):
            try:
                return json.loads(unprotect(self.path.read_bytes()).decode("utf-8"))
            except PermissionError:
                # A save() on another thread is replacing the file right now; the content is not lost, just locked.
                if attempt == 9:
                    return None
                time.sleep(0.02)
            except (OSError, ValueError):
                return None
        return None

    def save(self, value) -> None:
        """Atomic write: a temp name unique per writer (a shared fixed .tmp let two threads interleave and leave an
        unreadable file, which silently signs the user out) plus os.replace, so a reader sees the old or the new
        file."""
        blob = protect(json.dumps(value).encode("utf-8"))
        with self._lock:
            tmp = self.path.with_suffix(f".{os.getpid()}.{threading.get_ident()}.tmp")
            try:
                tmp.write_bytes(blob)
                # On Windows the replace fails while another thread is only reading the destination (a reader holds
                # it open without FILE_SHARE_DELETE), so retry briefly instead of losing the write.
                for attempt in range(10):
                    try:
                        os.replace(tmp, self.path)
                        break
                    except PermissionError:
                        if attempt == 9:
                            raise
                        time.sleep(0.02)
            finally:
                tmp.unlink(missing_ok=True)

    def delete(self) -> None:
        self.path.unlink(missing_ok=True)
