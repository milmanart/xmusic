"""xMusic launcher (stable entry point at the install root; a release that ships launcher.pyw refreshes it).

Starts the version named in current.json. A freshly installed version is «pending» until its window comes up
(xmusic.updater.confirm_started); if it fails to get there twice, the launcher goes back to the previous version.
"""
import json
import os
import runpy
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CUR = ROOT / "current.json"
# Double-clicking the shortcut twice is still one attempt, so a start this soon after the previous one is not counted.
ATTEMPT_GAP_S = 120


def _vkey(v: str) -> tuple:
    return tuple(int(p) if p.isdigit() else 0 for p in str(v).split("."))


def _is_safe_version(ver: object) -> bool:
    return (isinstance(ver, str) and bool(ver) and "/" not in ver and "\\" not in ver and ".." not in ver
            and Path(ver).name == ver)


def _read() -> dict | None:
    """A power cut can leave current.json empty or half-written; that is not fatal, see pick()."""
    try:
        cur = json.loads(CUR.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return cur if isinstance(cur, dict) and _is_safe_version(cur.get("version")) else None


def _write(cur: dict) -> None:
    """Never truncate the file the next launch reads: write a unique temp file and swap it in."""
    tmp = CUR.with_name(f".{CUR.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        tmp.write_text(json.dumps(cur), encoding="utf-8")
        os.replace(tmp, CUR)
    except OSError:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def _newest_version() -> str | None:
    """Fallback for a missing or broken current.json: the newest complete version folder on disk."""
    versions = ROOT / "versions"
    try:
        found = [d for d in versions.iterdir()
                 if d.is_dir() and not d.name.startswith(".") and (d / "xmusic" / "__init__.py").is_file()]
    except OSError:
        return None
    return max(found, key=lambda d: _vkey(d.name)).name if found else None


def pick() -> str:
    cur = _read()
    if cur is None or not (ROOT / "versions" / str(cur.get("version")) / "xmusic" / "__init__.py").is_file():
        newest = _newest_version()
        if newest is None:
            raise RuntimeError(f"xMusic is not installed: no usable version in {ROOT / 'versions'}")
        cur = {"version": newest, "previous": None, "pending": False, "tries": 0}
        _write(cur)
        return newest
    if cur.get("pending"):
        now = time.time()
        try:
            last = float(cur.get("started_at") or 0)
        except (TypeError, ValueError):
            last = 0.0
        try:
            previous_tries = int(cur.get("tries", 0))
        except (TypeError, ValueError):
            previous_tries = 0
        prev = cur.get("previous")
        # Only a start long after the previous attempt is a new failure; a quick relaunch is the same attempt.
        if now - last > ATTEMPT_GAP_S:
            tries = previous_tries + 1
            if (tries > 2 and _is_safe_version(prev)
                    and (ROOT / "versions" / str(prev) / "xmusic" / "__init__.py").is_file()):
                cur = {"version": prev, "previous": None, "pending": False, "tries": 0, "started_at": now,
                       "rolledBackFrom": cur.get("version")}
            else:
                cur["tries"], cur["started_at"] = tries, now
            _write(cur)
    return cur["version"]


def main() -> None:
    import multiprocessing

    version = pick()
    sys.path.insert(0, str(ROOT / "versions" / version))
    multiprocessing.freeze_support()
    runpy.run_module("xmusic", run_name="__main__", alter_sys=True)


if __name__ == "__main__":
    main()
