"""Windows DPAPI: secrets are encrypted for the current Windows user only, so a copied file is useless elsewhere."""
from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import json
from pathlib import Path

_ENTROPY = b"xMusic/sign-in/v1"


class _Blob(ctypes.Structure):
    _fields_ = [("cbData", wt.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]


def _blob(data: bytes) -> _Blob:
    buf = ctypes.create_string_buffer(data, len(data))
    return _Blob(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))


def _take(blob: _Blob) -> bytes:
    try:
        return ctypes.string_at(blob.pbData, blob.cbData)
    finally:
        ctypes.windll.kernel32.LocalFree(blob.pbData)


_CRYPTPROTECT_UI_FORBIDDEN = 0x1


def protect(data: bytes) -> bytes:
    out = _Blob()
    ok = ctypes.windll.crypt32.CryptProtectData(
        ctypes.byref(_blob(data)), "xMusic", ctypes.byref(_blob(_ENTROPY)), None, None,
        _CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(out),
    )
    if not ok:
        raise OSError(ctypes.GetLastError(), "CryptProtectData failed")
    return _take(out)


def unprotect(data: bytes) -> bytes:
    out = _Blob()
    ok = ctypes.windll.crypt32.CryptUnprotectData(
        ctypes.byref(_blob(data)), None, ctypes.byref(_blob(_ENTROPY)), None, None,
        _CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(out),
    )
    if not ok:
        raise OSError(ctypes.GetLastError(), "CryptUnprotectData failed")
    return _take(out)


class SecretFile:
    """A JSON value stored DPAPI-encrypted on disk."""

    def __init__(self, path: Path) -> None:
        self.path = path

    def load(self):
        if not self.path.is_file():
            return None
        try:
            return json.loads(unprotect(self.path.read_bytes()).decode("utf-8"))
        except (OSError, ValueError):
            return None

    def save(self, value) -> None:
        tmp = self.path.with_suffix(".tmp")
        tmp.write_bytes(protect(json.dumps(value).encode("utf-8")))
        tmp.replace(self.path)

    def delete(self) -> None:
        self.path.unlink(missing_ok=True)
