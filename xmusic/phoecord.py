"""xMusic-managed lifecycle for the PhoeCord ``xmusic_only_presence`` WASM plugin (Windows / Discord Phoenix).

Design invariants:
- Zero background polling loops, zero permanent threads, zero timers.
- Uses only PhoeCord's supported package commands:
  ``install <dir> --yes``, ``plugins import <single-plugin.toml> --yes``, and ``remove xmusic_only_presence``.
  Never invokes ``enable``/``disable`` (built-ins only in PhoeCord 1.5.11) or ``uninstall``/``setup``/``stop``/``trust``.
- Tracks explicit ownership in ``%LOCALAPPDATA%\\xMusic\\phoecord-presence.json`` and refuses to overwrite or delete
  unrecognized/modified plugin directories or reparse points.
- Never touches PhoeCord itself, its CA certificate, or unrelated plugins.
"""
from __future__ import annotations

import contextlib
import hashlib
import json
import logging
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import tomllib
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Iterator

from .discord_rpc import effective_client_id
from .paths import data_dir as xmusic_data_dir

log = logging.getLogger(__name__)

PLUGIN_ID = "xmusic_only_presence"
RECEIPT_SCHEMA = 1
MUTEX_NAME = r"Local\xMusic.PhoeCordPresence"
PACKAGE_DIR = Path(__file__).resolve().parent / "resources" / "phoecord" / PLUGIN_ID
PACKAGE_FILES = (
    "plugin.toml",
    "plugin.wasm",
    "LICENSE",
    "README.md",
    "i18n/en.ftl",
    "i18n/ru.ftl",
)
STATUSES = (
    "off",
    "missing",
    "unsupported",
    "applying",
    "configured",
    "classic_discord",
    "restart_required",
    "conflict",
    "busy",
    "error",
)

_NO_WINDOW = 0x08000000 if sys.platform == "win32" else 0
_FILE_ATTRIBUTE_REPARSE_POINT = 0x400
_SHARING_MARKERS = ("os error 32", "winerror 32", "being used by another process")
_HEADER_RE = re.compile(r"^\s*\[([^\]]+)\]\s*(?:#.*)?$")
_PLUGINS_OFF_RE = re.compile(r"^(\s*plugins_off\s*=\s*)(.*)$")
_LOCAL_LOCK = threading.Lock()


@dataclass(frozen=True)
class PhoeCordPaths:
    exe: Path
    data_dir: Path
    config_path: Path
    plugins_dir: Path
    plugin_dir: Path
    receipt_path: Path


def resolve_paths() -> PhoeCordPaths:
    local_app = Path(os.environ.get("LOCALAPPDATA") or (Path.home() / "AppData" / "Local"))
    appdata = Path(os.environ.get("APPDATA") or (Path.home() / "AppData" / "Roaming"))
    exe_env = (os.environ.get("PHOECORD_EXE") or "").strip()
    data_env = (os.environ.get("PHOECORD_DATA") or "").strip()
    cfg_env = (os.environ.get("PHOECORD_CONFIG") or "").strip()

    exe = Path(exe_env) if exe_env else (local_app / "PhoeCord" / "phoecord.exe")
    data_dir = Path(data_env) if data_env else (appdata / "phoecord")
    config_path = Path(cfg_env) if cfg_env else (data_dir / "config.toml")
    plugins_dir = data_dir / "plugins"
    plugin_dir = plugins_dir / PLUGIN_ID
    receipt_path = xmusic_data_dir() / "phoecord-presence.json"
    return PhoeCordPaths(
        exe=exe,
        data_dir=data_dir,
        config_path=config_path,
        plugins_dir=plugins_dir,
        plugin_dir=plugin_dir,
        receipt_path=receipt_path,
    )


def _has_reparse_point(path: Path) -> bool:
    """Return True if ``path`` itself (or any existing symlink/junction component) is a reparse point."""
    try:
        cur = path
        checked = 0
        while checked < 32:
            if cur.exists() or cur.is_symlink():
                st = os.lstat(cur)
                if cur.is_symlink():
                    return True
                attrs = getattr(st, "st_file_attributes", 0)
                if attrs & _FILE_ATTRIBUTE_REPARSE_POINT:
                    return True
            parent = cur.parent
            if parent == cur:
                break
            cur = parent
            checked += 1
        return False
    except OSError:
        return True


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def bundled_hashes(pkg_dir: Path | None = None) -> dict[str, str]:
    root = pkg_dir or PACKAGE_DIR
    hashes: dict[str, str] = {}
    for rel in PACKAGE_FILES:
        p = root / rel
        if not p.is_file():
            raise FileNotFoundError(f"missing bundled plugin file: {rel}")
        hashes[rel] = _sha256_file(p)
    return hashes


def bundled_version(pkg_dir: Path | None = None) -> str:
    manifest = (pkg_dir or PACKAGE_DIR) / "plugin.toml"
    data = tomllib.loads(manifest.read_text(encoding="utf-8"))
    return str(data.get("version") or "0.0.0")


def _installed_matches(plugin_dir: Path, expected: dict[str, str], *, core_only: bool = False) -> bool:
    if not plugin_dir.is_dir():
        return False
    keys = ("plugin.toml", "plugin.wasm") if core_only else tuple(expected.keys())
    for rel in keys:
        p = plugin_dir / rel
        if not p.is_file():
            return False
        try:
            if _sha256_file(p) != expected[rel]:
                return False
        except OSError:
            return False
    return True


def _write_json_atomic(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    raw = json.dumps(data, ensure_ascii=False, indent=2).encode("utf-8")
    fd, tmp_name = tempfile.mkstemp(prefix=".phc-", suffix=".tmp", dir=str(path.parent))
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(raw)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_name, path)
    except Exception:
        with contextlib.suppress(OSError):
            os.unlink(tmp_name)
        raise


def _write_text_atomic(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    raw = text.encode("utf-8")
    fd, tmp_name = tempfile.mkstemp(prefix=".phc-", suffix=".tmp", dir=str(path.parent))
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(raw)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_name, path)
    except Exception:
        with contextlib.suppress(OSError):
            os.unlink(tmp_name)
        raise


def _read_receipt(path: Path) -> dict | None:
    if not path.is_file():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return data if isinstance(data, dict) and data.get("plugin_id") == PLUGIN_ID else None


def _read_toml(path: Path) -> tuple[dict | None, str]:
    if not path.is_file():
        return {}, ""
    try:
        text = path.read_text(encoding="utf-8-sig")
    except OSError as exc:
        log.warning("phoecord: cannot read %s: %s", path, exc)
        return None, ""
    try:
        return tomllib.loads(text), text
    except tomllib.TOMLDecodeError as exc:
        log.warning("phoecord: malformed %s: %s", path, exc)
        return None, text


def _extract_plugin_state(cfg: dict) -> tuple[bool, bool, list[str], bool]:
    """Return ``(enabled, keep_custom_status, allowed_app_ids, in_plugins_off)``."""
    raw_off = cfg.get("plugins_off")
    off_list = [str(x) for x in raw_off] if isinstance(raw_off, list) else []
    in_off = PLUGIN_ID in off_list
    plugins = cfg.get("plugins")
    table = plugins.get(PLUGIN_ID) if isinstance(plugins, dict) else None
    if not isinstance(table, dict):
        return False, True, [], in_off
    # Match PhoeCord 1.6.1 config.rs: missing `enabled` means NOT explicitly enabled for non-default plugins.
    enabled = (table.get("enabled") is True) and not in_off
    keep_custom = bool(table.get("keep_custom_status", True))
    raw_ids = table.get("allowed_app_ids")
    ids = [str(x) for x in raw_ids] if isinstance(raw_ids, list) else []
    return enabled, keep_custom, ids, in_off


def _split_inline_comment(value: str) -> tuple[str, str]:
    in_single = False
    in_double = False
    escaped = False
    for idx, ch in enumerate(value):
        if escaped:
            escaped = False
            continue
        if in_double and ch == "\\":
            escaped = True
            continue
        if ch == '"' and not in_single:
            in_double = not in_double
        elif ch == "'" and not in_double:
            in_single = not in_single
        elif ch == "#" and not in_single and not in_double:
            return value[:idx], value[idx:]
    return value, ""


def _filter_plugins_off_array(array_text: str, plugin_id: str) -> str:
    """Remove ``plugin_id`` from a TOML string array literal while keeping all other items."""
    inner = array_text[1:-1]
    items: list[str] = []
    cur: list[str] = []
    in_single = False
    in_double = False
    escaped = False
    for ch in inner:
        if escaped:
            cur.append(ch)
            escaped = False
            continue
        if in_double and ch == "\\":
            cur.append(ch)
            escaped = True
            continue
        if ch == '"' and not in_single:
            in_double = not in_double
            cur.append(ch)
            continue
        if ch == "'" and not in_double:
            in_single = not in_single
            cur.append(ch)
            continue
        if ch == "," and not in_single and not in_double:
            items.append("".join(cur))
            cur = []
            continue
        cur.append(ch)
    if "".join(cur).strip():
        items.append("".join(cur))

    kept: list[str] = []
    for raw_item in items:
        token = raw_item.strip()
        if not token:
            continue
        # Strip inline line comments before comparing quoted string value.
        val_lines = []
        for ln in token.splitlines():
            code, _cmt = _split_inline_comment(ln)
            if code.strip():
                val_lines.append(code.strip())
        val = " ".join(val_lines)
        if val in (f'"{plugin_id}"', f"'{plugin_id}'"):
            continue
        kept.append(val)
    if not kept:
        return "[]"
    multiline = "\n" in inner
    if multiline:
        body = ",\n".join(f"    {item}" for item in kept)
        return "[\n" + body + ",\n]"
    return "[" + ", ".join(kept) + "]"


def strip_plugin_from_toml(text: str, plugin_id: str = PLUGIN_ID) -> str:
    """Surgically remove ``[plugins.<plugin_id>]`` (and subtables) plus its ``plugins_off`` entry.

    Preserves unrelated tables, settings, and comments. Validates output with ``tomllib`` when input is valid TOML.
    """
    text = text.lstrip("\ufeff")
    orig_valid = False
    try:
        tomllib.loads(text)
        orig_valid = True
    except tomllib.TOMLDecodeError:
        orig_valid = False

    eol = "\r\n" if "\r\n" in text else "\n"
    trailing_nl = text.endswith("\n") or text.endswith("\r")
    lines = text.splitlines()
    out: list[str] = []
    in_root = True
    skip_section = False
    target_exact = f"plugins.{plugin_id}"
    target_prefix = f"plugins.{plugin_id}."
    i = 0
    while i < len(lines):
        line = lines[i]
        m_hdr = _HEADER_RE.match(line)
        if m_hdr:
            section = m_hdr.group(1).strip()
            normalized = ".".join(part.strip().strip('"').strip("'") for part in section.split("."))
            in_root = False
            skip_section = normalized == target_exact or normalized.startswith(target_prefix)
            if skip_section:
                i += 1
                continue
            out.append(line)
            i += 1
            continue
        if skip_section:
            i += 1
            continue
        if in_root:
            m_off = _PLUGINS_OFF_RE.match(line)
            if m_off:
                prefix, rest = m_off.group(1), m_off.group(2)
                code, comment = _split_inline_comment(rest)
                stripped = code.lstrip()
                if stripped.startswith("["):
                    buf = [code]
                    j = i
                    while "]" not in _split_inline_comment(buf[-1])[0] and j + 1 < len(lines):
                        j += 1
                        nxt_code, nxt_comment = _split_inline_comment(lines[j])
                        buf.append(nxt_code)
                        comment = nxt_comment
                    combined = "\n".join(buf).strip()
                    end_idx = combined.rfind("]")
                    if end_idx > 0:
                        arr = combined[: end_idx + 1]
                        suffix = combined[end_idx + 1 :]
                        new_arr = _filter_plugins_off_array(arr, plugin_id)
                        cmt = f" {comment}" if comment and not comment.startswith(" ") else comment
                        out.extend((prefix + new_arr + suffix + cmt).splitlines())
                        i = j + 1
                        continue
        out.append(line)
        i += 1

    # Collapse >2 consecutive blank lines introduced by dropping a section.
    cleaned: list[str] = []
    blanks = 0
    for line in out:
        if not line.strip():
            blanks += 1
            if blanks > 2:
                continue
        else:
            blanks = 0
        cleaned.append(line)
    result = eol.join(cleaned)
    if trailing_nl and (result or text):
        result += eol

    if orig_valid:
        parsed = tomllib.loads(result)
        plugins = parsed.get("plugins")
        if isinstance(plugins, dict) and plugin_id in plugins:
            raise ValueError(f"failed to remove plugins.{plugin_id} from config.toml")
        off = parsed.get("plugins_off")
        if isinstance(off, list) and plugin_id in off:
            raise ValueError(f"failed to remove {plugin_id} from plugins_off")
    return result


@contextlib.contextmanager
def _named_mutex(name: str = MUTEX_NAME, timeout_ms: int = 5000) -> Iterator[bool]:
    """Cross-process serialization between xMusic and Uninstall xMusic.exe on Windows."""
    if not _LOCAL_LOCK.acquire(timeout=timeout_ms / 1000.0):
        yield False
        return
    if sys.platform != "win32":
        try:
            yield True
        finally:
            _LOCAL_LOCK.release()
        return

    import ctypes

    k32 = ctypes.WinDLL("kernel32", use_last_error=True)
    k32.CreateMutexW.argtypes = [ctypes.c_void_p, ctypes.c_bool, ctypes.c_wchar_p]
    k32.CreateMutexW.restype = ctypes.c_void_p
    k32.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
    k32.WaitForSingleObject.restype = ctypes.c_uint32
    k32.ReleaseMutex.argtypes = [ctypes.c_void_p]
    k32.ReleaseMutex.restype = ctypes.c_bool
    k32.CloseHandle.argtypes = [ctypes.c_void_p]
    k32.CloseHandle.restype = ctypes.c_bool

    handle = k32.CreateMutexW(None, False, name)
    if not handle:
        _LOCAL_LOCK.release()
        yield False
        return
    acquired = False
    try:
        res = k32.WaitForSingleObject(handle, int(timeout_ms))
        acquired = res in (0x00000000, 0x00000080)  # WAIT_OBJECT_0 | WAIT_ABANDONED
        yield acquired
    finally:
        if acquired:
            k32.ReleaseMutex(handle)
        k32.CloseHandle(handle)
        _LOCAL_LOCK.release()


def _is_sharing_violation(stderr: str, stdout: str) -> bool:
    blob = (stderr + "\n" + stdout).lower()
    return any(marker in blob for marker in _SHARING_MARKERS)


def _run_cli(exe: Path, args: list[str], *, timeout: float) -> subprocess.CompletedProcess[str]:
    delays = (0.25, 0.5)
    for attempt in range(len(delays) + 1):
        proc = subprocess.run(
            [str(exe), *args],
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            creationflags=_NO_WINDOW,
            timeout=timeout,
            check=False,
        )
        if proc.returncode == 0 or attempt == len(delays) or not _is_sharing_violation(proc.stderr, proc.stdout):
            return proc
        time.sleep(delays[attempt])
    raise AssertionError("unreachable")


def _import_plugin_settings(exe: Path, *, enabled: bool, allowed_id: str, keep_custom: bool) -> subprocess.CompletedProcess[str]:
    content = (
        "phoecord_plugins = 1\n\n"
        f"[plugins.{PLUGIN_ID}]\n"
        f"enabled = {'true' if enabled else 'false'}\n"
        f'allowed_app_ids = ["{allowed_id}"]\n'
        f"keep_custom_status = {'true' if keep_custom else 'false'}\n"
    )
    fd, tmp_name = tempfile.mkstemp(prefix="xmusic-phc-", suffix=".toml")
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(content)
        return _run_cli(exe, ["plugins", "import", tmp_name, "--yes"], timeout=5.0)
    finally:
        with contextlib.suppress(OSError):
            os.unlink(tmp_name)


def _running_discord_kinds() -> set[str]:
    """Return subset of ``{'classic', 'phoenix', 'other'}`` for live ``Discord.exe`` processes."""
    if sys.platform != "win32":
        return set()
    kinds: set[str] = set()
    try:
        import ctypes
        from ctypes import wintypes

        TH32CS_SNAPPROCESS = 0x00000002
        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000

        class PROCESSENTRY32W(ctypes.Structure):
            _fields_ = [
                ("dwSize", wintypes.DWORD),
                ("cntUsage", wintypes.DWORD),
                ("th32ProcessID", wintypes.DWORD),
                ("th32DefaultHeapID", ctypes.c_size_t),
                ("th32ModuleID", wintypes.DWORD),
                ("cntThreads", wintypes.DWORD),
                ("th32ParentProcessID", wintypes.DWORD),
                ("pcPriClassBase", ctypes.c_long),
                ("dwFlags", wintypes.DWORD),
                ("szExeFile", wintypes.WCHAR * 260),
            ]

        k32 = ctypes.windll.kernel32
        snap = k32.CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0)
        if snap and snap != ctypes.c_void_p(-1).value:
            try:
                pe = PROCESSENTRY32W()
                pe.dwSize = ctypes.sizeof(pe)
                if k32.Process32FirstW(snap, ctypes.byref(pe)):
                    while True:
                        if pe.szExeFile.lower() == "discord.exe":
                            h = k32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pe.th32ProcessID)
                            if h:
                                try:
                                    buf = ctypes.create_unicode_buffer(1024)
                                    size = wintypes.DWORD(len(buf))
                                    if k32.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(size)):
                                        low = buf.value.lower()
                                        if "phoenix-" in low:
                                            kinds.add("phoenix")
                                        elif "\\discord\\app-" in low or "/discord/app-" in low:
                                            kinds.add("classic")
                                        else:
                                            kinds.add("other")
                                    else:
                                        kinds.add("other")
                                finally:
                                    k32.CloseHandle(h)
                            else:
                                kinds.add("other")
                        if not k32.Process32NextW(snap, ctypes.byref(pe)):
                            break
                return kinds
            finally:
                k32.CloseHandle(snap)
    except Exception:  # noqa: BLE001
        pass
    try:
        r = subprocess.run(
            ["tasklist", "/FI", "IMAGENAME eq Discord.exe", "/NH"],
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            creationflags=_NO_WINDOW,
            timeout=3.0,
            check=False,
        )
        if "discord.exe" in (r.stdout or "").lower():
            kinds.add("other")
    except (OSError, subprocess.SubprocessError):
        pass
    return kinds


def _discord_process_running() -> bool:
    return bool(_running_discord_kinds())


def _remove_dir_with_retries(path: Path) -> bool:
    for delay in (0.0, 0.25, 0.5):
        if delay:
            time.sleep(delay)
        if not path.exists():
            return True
        try:
            shutil.rmtree(path)
            return True
        except OSError:
            continue
    return not path.exists()


class PhoeCordPresenceManager:
    """Coalesced, zero-polling lifecycle controller for ``xmusic_only_presence``."""

    def __init__(self, settings, *, paths_fn: Callable[[], PhoeCordPaths] = resolve_paths) -> None:
        self.settings = settings
        self._paths_fn = paths_fn
        self._lock = threading.Lock()
        self._status = {"status": "off", "detail": ""}
        self._pending: tuple[bool, bool] | None = None  # (is_startup, explicit)
        self._worker_active = False

    def snapshot(self) -> dict[str, str]:
        """Fast cached status for ``Api.state()`` — never touches disk or launches processes."""
        with self._lock:
            return dict(self._status)

    def _set_status(self, status: str, detail: str = "") -> None:
        if status not in STATUSES:
            status = "error"
        with self._lock:
            self._status = {"status": status, "detail": detail[:240]}

    def reconcile_startup(self) -> None:
        """Schedule startup adoption/reconciliation on a short-lived daemon thread."""
        self._schedule(startup=True, explicit=False)

    def sync(self, *, explicit: bool = True) -> None:
        """Schedule a coalesced reconciliation after settings change."""
        self._schedule(startup=False, explicit=explicit)

    def retry(self) -> None:
        """Explicit user retry from the Settings status line."""
        self._schedule(startup=False, explicit=True)

    def wait_idle(self, timeout: float = 5.0) -> bool:
        """Test helper: wait for the current short-lived worker (if any) to exit."""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            with self._lock:
                if not self._worker_active:
                    return True
            time.sleep(0.02)
        return False

    def _schedule(self, *, startup: bool, explicit: bool) -> None:
        with self._lock:
            prev = self._pending
            if prev is None:
                self._pending = (startup, explicit)
            else:
                self._pending = (prev[0] or startup, prev[1] or explicit)
            if self._worker_active:
                return
            self._worker_active = True
        t = threading.Thread(target=self._drain, name="phoecord-presence", daemon=True)
        t.start()

    def _drain(self) -> None:
        while True:
            with self._lock:
                req = self._pending
                if req is None:
                    self._worker_active = False
                    return
                self._pending = None
            startup, explicit = req
            try:
                self._reconcile_once(startup=startup, explicit=explicit)
            except Exception as exc:  # noqa: BLE001 - surface cleanly in Settings
                log.warning("phoecord reconcile failed: %s", exc)
                self._set_status("error", str(exc))

    def _write_receipt(
        self,
        paths: PhoeCordPaths,
        *,
        version: str,
        hashes: dict[str, str],
        origin: str,
        state: str,
    ) -> None:
        _write_json_atomic(
            paths.receipt_path,
            {
                "schema": RECEIPT_SCHEMA,
                "plugin_id": PLUGIN_ID,
                "data_dir": str(paths.data_dir),
                "config_path": str(paths.config_path),
                "version": version,
                "hashes": hashes,
                "origin": origin,
                "state": state,
                "updated_at": int(time.time()),
            },
        )

    def _reconcile_once(self, *, startup: bool, explicit: bool) -> None:
        paths = self._paths_fn()
        expected_hashes = bundled_hashes()
        version = bundled_version()
        receipt = _read_receipt(paths.receipt_path)

        for target in (paths.data_dir, paths.plugins_dir, paths.plugin_dir, paths.config_path):
            if _has_reparse_point(target):
                self._set_status("unsupported", "reparse_point")
                return

        # One-time adoption of the owner's exact matching manual installation.
        if startup and receipt is None and not self.settings.discord_only_xmusic:
            if _installed_matches(paths.plugin_dir, expected_hashes, core_only=True):
                cfg, _ = _read_toml(paths.config_path)
                if cfg is None:
                    self._set_status("error", "malformed config.toml")
                    return
                cur_enabled, cur_keep, _cur_ids, _in_off = _extract_plugin_state(cfg)
                self._write_receipt(
                    paths,
                    version=version,
                    hashes=expected_hashes,
                    origin="adopted",
                    state="installed" if cur_enabled else "disabled",
                )
                receipt = _read_receipt(paths.receipt_path)
                self.settings.update(
                    {
                        "discord_only_xmusic": cur_enabled,
                        "discord_keep_custom_status": cur_keep,
                    }
                )
                self._set_status("configured" if cur_enabled else "off")
                if not cur_enabled:
                    return
            else:
                self._set_status("off")
                return

        enabled = bool(self.settings.discord_only_xmusic)
        keep_custom = bool(self.settings.discord_keep_custom_status)
        if not enabled and receipt is None:
            self._set_status("off")
            return

        if not paths.exe.is_file():
            self._set_status("missing" if enabled else "off")
            return

        allowed_id = effective_client_id(self.settings)
        if enabled and not allowed_id:
            self._set_status("error", "invalid discord client id")
            return

        cfg, _ = _read_toml(paths.config_path)
        if cfg is None:
            self._set_status("error", "malformed config.toml")
            return
        cur_enabled, cur_keep, cur_ids, in_off = _extract_plugin_state(cfg)
        installed_ok = _installed_matches(paths.plugin_dir, expected_hashes)

        # Respect deliberate global disable in PhoeCord during background startup reconciliation.
        if not explicit and enabled and in_off:
            self._set_status("off")
            return

        # Fast no-op path: zero subprocesses when package + config + receipt already match.
        desired_ids = [allowed_id] if allowed_id else cur_ids
        if not enabled:
            if not paths.plugin_dir.exists() or not cur_enabled:
                if receipt and receipt.get("state") != "disabled":
                    self._write_receipt(
                        paths,
                        version=version,
                        hashes=expected_hashes,
                        origin=str(receipt.get("origin") or "managed"),
                        state="disabled",
                    )
                self._set_status("off")
                return
        elif installed_ok and cur_enabled and cur_keep == keep_custom and cur_ids == desired_ids:
            if receipt and receipt.get("state") == "installed" and receipt.get("hashes") == expected_hashes:
                kinds = _running_discord_kinds()
                if "classic" in kinds and "phoenix" not in kinds:
                    self._set_status("classic_discord")
                else:
                    self._set_status("configured")
                return

        # Refuse to overwrite an unrecognized/modified plugin directory that we do not own.
        if enabled and paths.plugin_dir.exists() and receipt is None and not _installed_matches(
            paths.plugin_dir, expected_hashes, core_only=True
        ):
            self._set_status("conflict", "unrecognized plugin files")
            return

        with _named_mutex() as got_mutex:
            if not got_mutex:
                self._set_status("busy")
                return

            self._set_status("applying")
            origin = str((receipt or {}).get("origin") or "managed")
            was_absent = not paths.plugin_dir.is_dir()

            if enabled and not installed_ok:
                self._write_receipt(paths, version=version, hashes=expected_hashes, origin=origin, state="pending")
                proc = _run_cli(paths.exe, ["install", str(PACKAGE_DIR), "--yes"], timeout=15.0)
                if proc.returncode != 0:
                    msg = (proc.stderr or proc.stdout).strip().splitlines()
                    self._set_status("error", msg[-1] if msg else f"install exit {proc.returncode}")
                    return

            if paths.plugin_dir.is_dir():
                sync_id = allowed_id or (cur_ids[0] if cur_ids else "")
                if enabled or sync_id:
                    proc = _import_plugin_settings(
                        paths.exe,
                        enabled=enabled,
                        allowed_id=sync_id,
                        keep_custom=keep_custom,
                    )
                    if proc.returncode != 0:
                        msg = (proc.stderr or proc.stdout).strip().splitlines()
                        self._set_status("error", msg[-1] if msg else f"import exit {proc.returncode}")
                        return

            after_cfg, _ = _read_toml(paths.config_path)
            if after_cfg is None:
                self._set_status("error", "config verification failed")
                return
            a_enabled, a_keep, a_ids, _a_off = _extract_plugin_state(after_cfg)
            if enabled and (not a_enabled or a_keep != keep_custom or a_ids != [allowed_id]):
                self._set_status("error", "config did not match after import")
                return
            if not enabled and a_enabled:
                self._set_status("error", "failed to disable plugin")
                return

            changed = (was_absent or not cur_enabled or not installed_ok
                       or cur_keep != keep_custom or cur_ids != desired_ids)
            self._write_receipt(
                paths,
                version=version,
                hashes=expected_hashes,
                origin=origin,
                state="installed" if enabled else "disabled",
            )
            if not enabled:
                self._set_status("off")
            else:
                kinds = _running_discord_kinds()
                if "classic" in kinds and "phoenix" not in kinds:
                    self._set_status("classic_discord")
                elif changed and ("phoenix" in kinds or bool(kinds)):
                    self._set_status("restart_required")
                else:
                    self._set_status("configured")


def uninstall_cleanup(
    *,
    paths_fn: Callable[[], PhoeCordPaths] = resolve_paths,
    force_if_matching_hash: bool = False,
) -> tuple[bool, str]:
    """Remove xMusic's owned ``xmusic_only_presence`` package and config table without touching PhoeCord itself."""
    paths = paths_fn()
    receipt = _read_receipt(paths.receipt_path)
    if receipt is None:
        if not force_if_matching_hash:
            return True, "nothing_to_clean"
        try:
            expected = bundled_hashes()
        except OSError:
            return True, "nothing_to_clean"
        if not _installed_matches(paths.plugin_dir, expected, core_only=True):
            return True, "nothing_to_clean"

    for target in (paths.data_dir, paths.plugins_dir, paths.plugin_dir, paths.config_path):
        if _has_reparse_point(target):
            return False, "reparse_point"

    with _named_mutex() as got_mutex:
        if not got_mutex:
            return False, "busy"

        if paths.exe.is_file() and paths.plugin_dir.exists():
            try:
                _run_cli(paths.exe, ["remove", PLUGIN_ID], timeout=10.0)
            except (OSError, subprocess.SubprocessError) as exc:
                log.warning("phoecord remove CLI failed: %s", exc)

        if paths.plugin_dir.exists():
            # Verify ownership before fallback directory deletion.
            owned_by_receipt = receipt is not None
            matches_bundle = False
            with contextlib.suppress(OSError):
                matches_bundle = _installed_matches(paths.plugin_dir, bundled_hashes(), core_only=True)
            if not (owned_by_receipt or matches_bundle):
                return False, "unverified_ownership"
            if not _remove_dir_with_retries(paths.plugin_dir):
                return False, "plugin_dir_locked"

        if paths.config_path.is_file():
            cfg, raw_text = _read_toml(paths.config_path)
            if cfg is None:
                return False, "config_malformed"
            plugins = cfg.get("plugins")
            off = cfg.get("plugins_off")
            has_table = isinstance(plugins, dict) and PLUGIN_ID in plugins
            has_off = isinstance(off, list) and PLUGIN_ID in off
            if has_table or has_off:
                cleaned = strip_plugin_from_toml(raw_text, PLUGIN_ID)
                _write_text_atomic(paths.config_path, cleaned)

        with contextlib.suppress(OSError):
            if paths.receipt_path.is_file():
                paths.receipt_path.unlink()
        return True, "removed"


if __name__ == "__main__":
    if "--uninstall-cleanup" in sys.argv[1:]:
        ok, reason = uninstall_cleanup()
        if not ok:
            print(reason, file=sys.stderr)
        sys.exit(0 if ok else 1)
    sys.exit(2)
