"""In-app updates, like XCoder: a signed feed, a button when a new version waits, rollback if it fails to start.

Installed layout (``INSTALL_ROOT``, e.g. ``C:\\Users\\<you>\\AppData\\Local\\Programs\\xMusic`` or ``D:\\xMusic``)::

    launcher.pyw            stable entry point: picks the version from current.json, rolls back a failed one
    current.json            {"version", "previous", "pending", "tries"}
    runtime\\                portable Python with dependencies (or legacy ``venv\\``)
    versions\\<v>\\xmusic\\    the app itself, one folder per version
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
import shutil
import subprocess
import sys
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


def _read(src: str, name: str, timeout: float = 15, expected_size: int | None = None,
          on_progress: Callable[[int], None] | None = None) -> bytes:
    if src.startswith(("https://", "http://")):
        url = src.rstrip("/") + "/" + name
        req = urllib.request.Request(url, headers={"User-Agent": f"xMusic/{__version__} (windows)"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            total = expected_size or int(r.headers.get("Content-Length") or 0)
            if not on_progress or total <= 0:
                return r.read()
            buf = io.BytesIO()
            last_pct = -1
            while True:
                chunk = r.read(65536)
                if not chunk:
                    break
                buf.write(chunk)
                pct = min(100, int(buf.tell() * 100 / total))
                if pct != last_pct:
                    last_pct = pct
                    on_progress(pct)
            return buf.getvalue()
    return (Path(src) / name).read_bytes()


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
            try:
                raw = _read(self.cfg["feed"], "latest.json", timeout=15)
                sig = _read(self.cfg["feed"], "latest.json.sig", timeout=15).decode()
                man = verify_manifest(raw, sig, self.cfg["publicKey"])
                if vkey(man["version"]) > vkey(__version__):
                    self.latest, self.state, self.error = man, "available", ""
                    log.info("update available: %s → %s", __version__, man["version"])
                else:
                    self.latest, self.state, self.error = None, "idle", ""
            except FileNotFoundError:
                self.state, self.error = "idle", ""
            except urllib.error.URLError as e:
                log.warning("update check offline/unreachable: %s", e)
                self.state, self.error = "error", _("не удалось проверить обновления")
            except Exception as e:  # noqa: BLE001 - a bad feed must never break the app
                log.warning("update check failed: %s", e)
                self.state, self.error = "error", _("не удалось проверить обновления")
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
        if self.state != "available" or not self.latest:
            return
        self.state, self.progress = "installing", _("Скачиваю…")
        self._changed()
        threading.Thread(target=self._install, args=(dict(self.latest), quit_app), name="update-install",
                         daemon=True).start()

    def _install(self, man: dict, quit_app) -> None:
        root = self.root
        ver = man["version"]
        try:
            try:
                raw = _read(self.cfg["feed"], "latest.json", timeout=15)
                sig = _read(self.cfg["feed"], "latest.json.sig", timeout=15).decode()
                fresh = verify_manifest(raw, sig, self.cfg["publicKey"])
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
                         expected_size=int(man["size"]), on_progress=on_dl)
            if len(data) != int(man["size"]) or hashlib.sha256(data).hexdigest() != man["sha256"]:
                raise RuntimeError(_("архив обновления повреждён (размер или SHA-256 не совпали)"))
            self.progress = _("Распаковываю…")
            self._changed()
            versions = root / "versions"
            tmp = versions / f".{ver}.tmp"
            shutil.rmtree(tmp, ignore_errors=True)
            tmp.mkdir(parents=True)

            with zipfile.ZipFile(io.BytesIO(data)) as z:
                for n in z.namelist():
                    p = (tmp / n).resolve()
                    if not str(p).startswith(str(tmp.resolve())):
                        raise RuntimeError(_("недопустимый путь в архиве"))
                z.extractall(tmp)
            if not (tmp / "xmusic" / "__init__.py").is_file():
                raise RuntimeError(_("в архиве нет приложения"))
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
            final = versions / ver
            shutil.rmtree(final, ignore_errors=True)
            tmp.rename(final)
            version_icon = final / "xmusic" / "ui" / "xmusic.ico"
            if version_icon.is_file():
                _replace_installed_icon(root, version_icon)
            cur = json.loads((root / "current.json").read_text(encoding="utf-8"))
            (root / "current.json").write_text(json.dumps(
                {"version": ver, "previous": cur.get("version"), "pending": True, "tries": 0}), encoding="utf-8")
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
            path.write_text(json.dumps(cur), encoding="utf-8")
            log.info("version %s confirmed", __version__)
        keep = {cur.get("version"), cur.get("previous")}
        for d in (root / "versions").iterdir():
            if d.is_dir() and d.name not in keep and not d.name.startswith("."):
                shutil.rmtree(d, ignore_errors=True)
    except (OSError, ValueError) as e:
        log.warning("confirm version: %s", e)


if __name__ == "__main__":  # pragma: no cover
    print(json.dumps(Updater().check(), ensure_ascii=False))
    sys.exit(0)
