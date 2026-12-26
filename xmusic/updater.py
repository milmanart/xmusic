"""In-app updates, like XCoder: a signed feed, a button when a new version waits, rollback if it fails to start.

Installed layout (``INSTALL_ROOT``, e.g. ``C:\\Users\\<you>\\AppData\\Local\\Programs\\xMusic`` or ``D:\\xMusic``)::

    launcher.pyw            stable entry point: picks the version from current.json, rolls back a failed one
    current.json            {"version", "previous", "pending", "tries", "started_at"}
    runtime\\                portable Python with dependencies (or legacy ``venv\\``)
    versions\\<v>\\xmusic\\    the app itself, one folder per version
    versions\\<v>\\deps\\     packages pinned by this version's requirements.lock (put first on sys.path)
    models\\                 the vocal-removal model (shared by all versions)

Feed (``update_config.json`` → ``feed``): ``latest.json`` + ``latest.json.sig`` (Ed25519 over the exact bytes) and
``xMusic-<v>.zip``. Nothing is trusted before the signature and the archive's SHA-256 and size check out.
A dev checkout (not under ``versions``) never updates itself.
"""
from __future__ import annotations

import hashlib
import io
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
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from typing import Callable

from . import __version__
from .i18n import _
from .paths import config_dir, install_root

log = logging.getLogger(__name__)

PKG_DIR = Path(__file__).resolve().parent
CONFIG = PKG_DIR / "update_config.json"
CHECK_EVERY_S = 4 * 3600
FOCUS_MIN_GAP_S = 600
_NO_WINDOW = 0x08000000
_DETACHED = 0x00000008


def vkey(v: str) -> tuple:
    out = []
    for part in str(v).split("."):
        out.append(int(part) if part.isdigit() else 0)
    return tuple(out)


def _python_exe(root: Path) -> Path:
    for p in (root / "runtime" / "python.exe", root / "venv" / "Scripts" / "python.exe"):
        if p.is_file():
            return p
    return Path(sys.executable)


def _pythonw_exe(root: Path) -> Path:
    for p in (root / "runtime" / "xMusic.exe", root / "runtime" / "pythonw.exe",
              root / "venv" / "Scripts" / "pythonw.exe"):
        if p.is_file():
            return p
    return Path(sys.executable)


def _replace_installed_icon(root: Path, version_icon: Path) -> None:
    """Refresh the stable icon used by Windows shortcuts after installing a version."""
    target = root / "xmusic.ico"
    temporary = root / ".xmusic.ico.new"
    shutil.copy2(version_icon, temporary)
    os.replace(temporary, target)
    if os.name == "nt":
        try:
            import ctypes

            # The Start Menu and Desktop links point at root/xmusic.ico. Tell Explorer
            # to discard cached icons after that stable file has been replaced.
            ctypes.windll.shell32.SHChangeNotify(0x08000000, 0, None, None)
        except Exception:  # noqa: BLE001 - icon cache refresh must not block an update
            log.debug("could not notify Explorer about the refreshed xMusic icon", exc_info=True)
    try:
        temporary.unlink(missing_ok=True)
    except OSError:
        pass


MAX_MANIFEST_BYTES = 256 * 1024
MAX_SIG_BYTES = 4096
MAX_ARCHIVE_BYTES = 350 * 1024 * 1024
MAX_UNPACKED_BYTES = 1024 * 1024 * 1024
_CANONICAL_VER_RE = re.compile(r"^\d+(?:\.\d+){1,3}$")
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")


def _read(src: str, name: str, timeout: float = 15, expected_size: int | None = None,
          max_bytes: int | None = None, on_progress: Callable[[int], None] | None = None) -> bytes:
    if src.startswith(("https://", "http://")):
        url = src.rstrip("/") + "/" + name
        req = urllib.request.Request(url, headers={"User-Agent": f"xMusic/{__version__} (windows)"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            total = expected_size or int(r.headers.get("Content-Length") or 0)
            buf = io.BytesIO()
            last_pct = -1
            while True:
                chunk = r.read(65536)
                if not chunk:
                    break
                new_len = buf.tell() + len(chunk)
                if max_bytes is not None and new_len > max_bytes:
                    raise RuntimeError(_("ответ обновления превышает допустимый размер"))
                if expected_size is not None and new_len > expected_size:
                    raise RuntimeError(_("архив обновления повреждён (размер или SHA-256 не совпали)"))
                buf.write(chunk)
                if on_progress and total > 0:
                    pct = min(100, int(buf.tell() * 100 / total))
                    if pct != last_pct:
                        last_pct = pct
                        on_progress(pct)
            return buf.getvalue()
    p = Path(src) / name
    sz = p.stat().st_size
    if max_bytes is not None and sz > max_bytes:
        raise RuntimeError(_("файл обновления превышает допустимый размер"))
    if expected_size is not None and sz > expected_size:
        raise RuntimeError(_("архив обновления повреждён (размер или SHA-256 не совпали)"))
    return p.read_bytes()


def _write_json_atomic(path: Path, data: dict) -> None:
    """Write JSON so a power cut leaves either the old file or the whole new one, never half of it."""
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        tmp.write_text(json.dumps(data), encoding="utf-8")
        os.replace(tmp, path)
    except OSError:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def _replace_file_atomic(src: Path, target: Path) -> None:
    """Refresh a stable file (the launcher) through a temp copy, so a crash cannot leave it truncated."""
    tmp = target.with_name(f".{target.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        shutil.copy2(src, tmp)
        os.replace(tmp, target)
    except OSError:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def _read_current(root: Path) -> dict:
    """current.json is a hint for the next launch: a corrupt one must not block an update."""
    try:
        cur = json.loads((root / "current.json").read_text(encoding="utf-8"))
        return cur if isinstance(cur, dict) else {}
    except (OSError, ValueError):
        return {}


def verify_and_extract(data: bytes, man: dict, dest: Path) -> None:
    """Check size/SHA-256 and unpack into ``dest``, refusing any member that would land outside it.

    Shared with ``tools/install_app.py`` so a one-off install gets exactly the same checks as in-app updates.
    """
    if len(data) != int(man["size"]) or hashlib.sha256(data).hexdigest() != man["sha256"]:
        raise RuntimeError(_("архив обновления повреждён (размер или SHA-256 не совпали)"))
    dest = dest.resolve()
    seen_targets: set[str] = set()
    total_unpacked = 0
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for info in z.infolist():
            mode = (info.external_attr >> 16) & 0o170000
            if mode == 0o120000:
                raise RuntimeError(_("недопустимая ссылка в архиве"))
            if info.file_size < 0:
                raise RuntimeError(_("недопустимый размер файла в архиве"))
            total_unpacked += info.file_size
            if total_unpacked > MAX_UNPACKED_BYTES:
                raise RuntimeError(_("архив обновления слишком велик после распаковки"))
            target = (dest / info.filename).resolve()
            # is_relative_to also rejects a sibling that merely shares our name prefix (".1.0.tmpX").
            if not target.is_relative_to(dest):
                raise RuntimeError(_("недопустимый путь в архиве"))
            if not info.is_dir():
                key = str(target).lower()
                if key in seen_targets:
                    raise RuntimeError(_("дублирующийся путь в архиве"))
                seen_targets.add(key)
        z.extractall(dest)


_PIN_RE = re.compile(r"^([A-Za-z0-9][A-Za-z0-9._-]*)\s*(?:\[[^\]]*\])?\s*==\s*([^\s;#]+)")
_VERSION_SEP_RE = re.compile(r"[-_.]+")


def _dist_key(name: str) -> str:
    """PEP 503 normalisation, so ``onnxruntime-directml`` matches ``onnxruntime_directml``."""
    return _VERSION_SEP_RE.sub("-", name).lower()


def _lock_lines(text: str) -> list[str]:
    """One logical line per requirement: pip-compile continues a long hash list with a trailing backslash."""
    out: list[str] = []
    buf = ""
    for raw in text.splitlines():
        line = raw.strip()
        if line.endswith("\\"):
            buf += line[:-1].rstrip() + " "
            continue
        buf += line
        if buf:
            out.append(buf.strip())
        buf = ""
    if buf:
        out.append(buf.strip())
    return out


def _base_site_packages(root: Path) -> Path:
    """Where the shared interpreter keeps its packages: portable runtime first, legacy venv second."""
    runtime = root / "runtime" / "Lib" / "site-packages"
    if runtime.is_dir():
        return runtime
    return root / "venv" / "Lib" / "site-packages"


def _installed_versions(site_packages: Path) -> dict[str, str]:
    """Versions present in the *base* runtime (never the running interpreter's own sys.path)."""
    from importlib import metadata

    found: dict[str, str] = {}
    try:
        for dist in metadata.distributions(path=[str(site_packages)]):
            name = dist.metadata["Name"] if dist.metadata else None
            if name:
                found[_dist_key(name)] = str(dist.version)
    except Exception:  # noqa: BLE001 - without readable metadata every pin must be treated as changed
        log.debug("could not read installed versions from %s", site_packages, exc_info=True)
    return found


def _changed_pins(lock_text: str, installed: dict[str, str]) -> list[str]:
    """Keep only pins whose version differs, or that the base runtime does not have at all."""
    changed: list[str] = []
    for line in _lock_lines(lock_text):
        if not line or line.startswith(("#", "-")):
            continue
        match = _PIN_RE.match(line)
        if not match:
            # Not a plain name==version pin: keep it rather than silently leaving it out of the install.
            changed.append(line)
        elif installed.get(_dist_key(match.group(1))) != match.group(2):
            changed.append(line)
    return changed


def validate_manifest(man: dict) -> dict:
    if not isinstance(man, dict):
        raise ValueError("manifest must be an object")
    ver = man.get("version")
    if not isinstance(ver, str) or not _CANONICAL_VER_RE.fullmatch(ver):
        raise ValueError("invalid manifest version")
    fname = man.get("file")
    if (not isinstance(fname, str) or not fname or "/" in fname or "\\" in fname or ".." in fname
            or Path(fname).name != fname or not fname.lower().endswith(".zip")):
        raise ValueError("invalid manifest file")
    size = man.get("size")
    if isinstance(size, bool) or not isinstance(size, int) or size <= 0 or size > MAX_ARCHIVE_BYTES:
        raise ValueError("invalid manifest size")
    sha = man.get("sha256")
    if not isinstance(sha, str) or not _SHA256_RE.fullmatch(sha):
        raise ValueError("invalid manifest sha256")
    return man


def verify_manifest(raw: bytes, sig_hex: str, public_key_hex: str) -> dict:
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey

    Ed25519PublicKey.from_public_bytes(bytes.fromhex(public_key_hex)).verify(bytes.fromhex(sig_hex.strip()), raw)
    return json.loads(raw)


class Updater:
    def __init__(self, on_change=None) -> None:
        self.root = install_root()
        self.cfg = self._config()
        self.state = "idle"  # idle | checking | available | installing | restarting | error | dev
        self.latest: dict | None = None
        self.error = ""
        self.progress = ""
        self._last_check = 0.0
        self._lock = threading.Lock()
        self._claim = threading.Lock()  # the one place a check result and an install claim meet
        self._on_change = on_change
        if self.root is None or not self.cfg:
            self.state = "dev"

    @staticmethod
    def _config() -> dict | None:
        try:
            cfg = json.loads(CONFIG.read_text(encoding="utf-8"))
            if not (cfg.get("feed") and cfg.get("publicKey")):
                return None
            # Allow switching feed URL (e.g. local -> cloud HTTPS) while keeping publicKey pinned here.
            override = (os.environ.get("XMUSIC_UPDATE_FEED") or "").strip()
            if not override:
                feed_file = config_dir() / "update_feed.txt"
                if feed_file.is_file():
                    override = feed_file.read_text(encoding="utf-8").strip()
            if override:
                cfg["feed"] = override
            return cfg
        except (OSError, ValueError):
            return None

    def public(self) -> dict:
        return {"state": self.state, "current": __version__, "version": (self.latest or {}).get("version"),
                "notes": self.notes(), "error": self.error, "progress": self.progress}

    def notes(self) -> str:
        """«What's new» in the interface language; an English UI shows none rather than the Russian text."""
        from .i18n import LANG

        latest = self.latest or {}
        return str(latest.get("notes_en" if LANG == "en" else "notes") or "")

    # -- checking -------------------------------------------------------------------------------------------------
    def start(self) -> None:
        if self.state == "dev":
            return
        threading.Thread(target=self._loop, name="updates", daemon=True).start()

    def _loop(self) -> None:
        while True:
            self.check()
            time.sleep(CHECK_EVERY_S)

    def on_focus(self) -> None:
        if self.state in ("idle", "available", "error") and time.monotonic() - self._last_check > FOCUS_MIN_GAP_S:
            threading.Thread(target=self.check, daemon=True).start()

    def check(self) -> dict:
        if self.state in ("dev", "installing", "restarting"):
            return self.public()
        with self._lock:
            self._last_check = time.monotonic()
            latest, state, error = self.latest, self.state, self.error
            try:
                raw = _read(self.cfg["feed"], "latest.json", timeout=15, max_bytes=MAX_MANIFEST_BYTES)
                sig = _read(self.cfg["feed"], "latest.json.sig", timeout=15, max_bytes=MAX_SIG_BYTES).decode()
                man = validate_manifest(verify_manifest(raw, sig, self.cfg["publicKey"]))
                if vkey(man["version"]) > vkey(__version__):
                    latest, state, error = man, "available", ""
                    log.info("update available: %s → %s", __version__, man["version"])
                else:
                    latest, state, error = None, "idle", ""
            except FileNotFoundError:
                state, error = "idle", ""
            except urllib.error.URLError as e:
                log.warning("update check offline/unreachable: %s", e)
                state, error = "error", _("не удалось проверить обновления")
            except Exception as e:  # noqa: BLE001 - a bad feed must never break the app
                log.warning("update check failed: %s", e)
                state, error = "error", _("не удалось проверить обновления")
            with self._claim:
                # An install claimed the updater while the feed was being read: its state wins, a stale check must
                # not flip «installing» back to «available» and let a second install start.
                if self.state not in ("installing", "restarting"):
                    self.latest, self.state, self.error = latest, state, error
        self._changed()
        return self.public()

    def _changed(self) -> None:
        if self._on_change:
            try:
                self._on_change(self.public())
            except Exception:  # noqa: BLE001
                pass

    # -- installing -----------------------------------------------------------------------------------------------
    def install(self, quit_app) -> None:
        """Verify, unpack next to the current version, install new dependencies, then restart through the launcher."""
        with self._claim:
            if self.state != "available" or not self.latest:
                return
            man = dict(self.latest)
            self.state, self.progress = "installing", _("Скачиваю…")
        self._changed()
        threading.Thread(target=self._install, args=(man, quit_app), name="update-install",
                         daemon=True).start()

    def _install(self, man: dict, quit_app) -> None:
        root = self.root
        ver = man["version"]
        try:
            try:
                raw = _read(self.cfg["feed"], "latest.json", timeout=15, max_bytes=MAX_MANIFEST_BYTES)
                sig = _read(self.cfg["feed"], "latest.json.sig", timeout=15, max_bytes=MAX_SIG_BYTES).decode()
                fresh = validate_manifest(verify_manifest(raw, sig, self.cfg["publicKey"]))
                if vkey(fresh["version"]) > vkey(__version__):
                    man = fresh
                    ver = man["version"]
                    self.latest = man
                    self._changed()
            except Exception as e:  # noqa: BLE001 - fall back to the already verified manifest
                log.debug("pre-install manifest refresh skipped: %s", e)

            def on_dl(pct: int) -> None:
                self.progress = _("Скачиваю… {p} %", p=pct)
                self._changed()

            data = _read(self.cfg["feed"], man["file"], timeout=120,
                         expected_size=int(man["size"]), max_bytes=MAX_ARCHIVE_BYTES, on_progress=on_dl)
            if len(data) != int(man["size"]) or hashlib.sha256(data).hexdigest() != man["sha256"]:
                raise RuntimeError(_("архив обновления повреждён (размер или SHA-256 не совпали)"))
            self.progress = _("Распаковываю…")
            self._changed()
            versions = root / "versions"
            tmp = versions / f".{ver}.tmp"
            try:
                shutil.rmtree(tmp, ignore_errors=True)
                tmp.mkdir(parents=True)
                verify_and_extract(data, man, tmp)
                if not (tmp / "xmusic" / "__init__.py").is_file():
                    raise RuntimeError(_("в архиве нет приложения"))
                self._install_dependencies(root, tmp)
            except Exception:
                # A half-unpacked tree must never linger: it could be mistaken for an installed version.
                shutil.rmtree(tmp, ignore_errors=True)
                raise
            final = versions / ver
            shutil.rmtree(final, ignore_errors=True)
            tmp.rename(final)
            version_icon = final / "xmusic" / "ui" / "xmusic.ico"
            if version_icon.is_file():
                _replace_installed_icon(root, version_icon)
            version_launcher = final / "launcher.pyw"
            if version_launcher.is_file():
                # The fixed launcher must reach installs that only updated the app package.
                _replace_file_atomic(version_launcher, root / "launcher.pyw")
            _promote_uninstaller(root, final / "Uninstall xMusic.exe")
            cur = _read_current(root)
            _write_json_atomic(root / "current.json", {"version": ver, "previous": cur.get("version") or __version__,
                                                       "pending": True, "tries": 0})
            log.info("update %s installed, restarting", ver)
            self.state, self.progress = "restarting", _("Перезапускаю…")
            self._changed()
            pyw = _pythonw_exe(root)
            subprocess.Popen([str(pyw), str(root / "launcher.pyw"), "--after-update"], cwd=str(root),
                             creationflags=_DETACHED | _NO_WINDOW, close_fds=True)
            time.sleep(0.3)
            quit_app()
        except Exception as e:  # noqa: BLE001
            log.exception("update failed")
            self.state, self.error, self.progress = "available", _("Обновление не установилось: {e}", e=e), ""
            self._changed()

    def _install_dependencies(self, root: Path, tmp: Path) -> None:
        """Prepare the new version's packages while it is still only a ``.tmp`` folder.

        With a pinned ``requirements.lock`` the base runtime is left untouched: only pins that differ from it are
        installed into this version's own ``deps`` folder. So a rollback keeps running with the old packages, and
        native wheels (numpy, av, onnxruntime) are never overwritten under the running process. A legacy feed
        without the lock keeps the old behaviour: compare requirements.txt and install into the shared runtime.
        """
        lock = tmp / "requirements.lock"
        if lock.is_file():
            installed = _installed_versions(_base_site_packages(root))
            # Start from the running version's own packages (a local copy) so an update downloads only pins that
            # really changed, not again everything an older runtime lacks.
            running_deps = PKG_DIR.parent / "deps"
            if running_deps.is_dir():
                shutil.copytree(running_deps, tmp / "deps", dirs_exist_ok=True)
                installed.update(_installed_versions(tmp / "deps"))
            changed = _changed_pins(lock.read_text(encoding="utf-8"), installed)
            if not changed:
                return
            self.progress = _("Ставлю зависимости…")
            self._changed()
            fd, req_name = tempfile.mkstemp(suffix=".lock", prefix="xmusic-deps-")
            try:
                with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as fh:
                    fh.write("\n".join(changed) + "\n")
                # --upgrade: with --target pip otherwise refuses to replace a package already copied in above.
                cmd = [str(_python_exe(root)), "-m", "pip", "install", "--no-deps", "--require-hashes",
                       "--only-binary=:all:", "--upgrade", "--target", str(tmp / "deps"), "-r", req_name]
                r = subprocess.run(cmd, capture_output=True, text=True, creationflags=_NO_WINDOW, timeout=1800)
                if r.returncode != 0:
                    # A pin that exists only as an sdist (proxy_tools) can never satisfy --only-binary; the hash
                    # still protects it, so retry without that flag instead of failing the whole update.
                    r = subprocess.run([c for c in cmd if c != "--only-binary=:all:"], capture_output=True,
                                       text=True, creationflags=_NO_WINDOW, timeout=1800)
            finally:
                try:
                    os.unlink(req_name)
                except OSError:
                    pass
            if r.returncode != 0:
                raise RuntimeError("pip: " + (r.stderr.strip().splitlines() or [_("ошибка")])[-1][:200])
            return
        new_req = (tmp / "requirements.txt").read_text(encoding="utf-8") if (tmp / "requirements.txt").is_file() else ""
        cur_req_path = PKG_DIR.parent / "requirements.txt"
        cur_req = cur_req_path.read_text(encoding="utf-8") if cur_req_path.is_file() else ""
        if new_req and new_req != cur_req:
            self.progress = _("Ставлю зависимости…")
            self._changed()
            py = _python_exe(root)
            r = subprocess.run([str(py), "-m", "pip", "install", "-q", "-r", str(tmp / "requirements.txt")],
                               capture_output=True, text=True, creationflags=_NO_WINDOW, timeout=1800)
            if r.returncode != 0:
                raise RuntimeError("pip: " + (r.stderr.strip().splitlines() or [_("ошибка")])[-1][:200])


def _promote_uninstaller(root: Path, src: Path) -> bool:
    """Atomically upgrade ``<root>/Uninstall xMusic.exe`` shipped in an OTA archive without breaking startup."""
    if not src.is_file():
        return False
    target = root / "Uninstall xMusic.exe"
    try:
        same = target.is_file() and target.read_bytes() == src.read_bytes()
        if same:
            return False
        _replace_file_atomic(src, target)
        log.info("uninstaller migrated to %s", __version__)
        return True
    except OSError as exc:
        log.warning("could not migrate uninstaller: %s", exc)
        return False


def confirm_started() -> None:
    """Called once the new version's window is up: it is good, keep it (and drop versions older than previous)."""
    root = install_root()
    if root is None:
        return
    path = root / "current.json"
    try:
        cur = json.loads(path.read_text(encoding="utf-8"))
        if cur.get("pending") and cur.get("version") == __version__:
            cur["pending"], cur["tries"] = False, 0
            _write_json_atomic(path, cur)
            log.info("version %s confirmed", __version__)
        # A rollback may leave current.json pointing at the previous version while this one already runs; deleting
        # the folder of the process we are in would break it, so the running version always stays.
        keep = {cur.get("version"), cur.get("previous"), __version__}
        versions = root / "versions"
        for d in versions.iterdir():
            if not d.is_dir():
                continue
            if d.name.startswith("."):
                # Leftovers of an interrupted install are never a version; drop them now that we are stable.
                if d.name.endswith(".tmp"):
                    shutil.rmtree(d, ignore_errors=True)
                continue
            if d.name not in keep:
                shutil.rmtree(d, ignore_errors=True)
        running_launcher = versions / __version__ / "launcher.pyw"
        target_launcher = root / "launcher.pyw"
        if running_launcher.is_file():
            try:
                same = target_launcher.is_file() and target_launcher.read_bytes() == running_launcher.read_bytes()
            except OSError:
                same = False
            if not same:
                _replace_file_atomic(running_launcher, target_launcher)
        _promote_uninstaller(root, versions / __version__ / "Uninstall xMusic.exe")
    except (OSError, ValueError) as e:
        log.warning("confirm version: %s", e)


if __name__ == "__main__":  # pragma: no cover
    print(json.dumps(Updater().check(), ensure_ascii=False))
    sys.exit(0)
