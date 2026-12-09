"""Where xMusic keeps its few files. Audio never touches the disk: only settings, the encrypted sign-in, the model
and a small log live here."""
from __future__ import annotations

import os
import shutil
from pathlib import Path

APP_NAME = "xMusic"
PROJECT_ROOT = Path(__file__).resolve().parent.parent


def config_dir() -> Path:
    base = os.environ.get("APPDATA") or str(Path.home() / "AppData" / "Roaming")
    p = Path(base) / APP_NAME
    p.mkdir(parents=True, exist_ok=True)
    return p


def data_dir() -> Path:
    base = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
    p = Path(base) / APP_NAME
    p.mkdir(parents=True, exist_ok=True)
    return p


def install_root() -> Path | None:
    """``<root>`` of an installed copy (``<root>/versions/<v>/xmusic``), ``None`` for a dev checkout."""
    if PROJECT_ROOT.parent.name == "versions" and (PROJECT_ROOT.parent.parent / "launcher.pyw").is_file():
        return PROJECT_ROOT.parent.parent
    return None


def model_dirs() -> list[Path]:
    """Search order: a dev checkout's ``models``, then the per-user data folder; an installed copy checks its
    own ``<root>/models`` first (any drive) and falls back to the per-user data folder."""
    root = install_root()
    if root is not None:
        return [root / "models", data_dir() / "models"]
    return [PROJECT_ROOT / "models", data_dir() / "models"]


def ui_dir() -> Path:
    return Path(__file__).resolve().parent / "ui"


def ensure_winget_on_path() -> None:
    """Include WinGet's Links folder in PATH so newly installed ffmpeg/deno work without relogging."""
    base = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
    links = Path(base) / "Microsoft" / "WinGet" / "Links"
    if links.is_dir():
        parts = os.environ.get("PATH", "").split(os.pathsep)
        norm = {os.path.normcase(p) for p in parts if p}
        if os.path.normcase(str(links)) not in norm:
            os.environ["PATH"] = f"{links}{os.pathsep}{os.environ.get('PATH', '')}"


def find_ffmpeg() -> str | None:
    return find_tool("ffmpeg")


def find_deno() -> str | None:
    return find_tool("deno")


def find_tool(name: str) -> str | None:
    """Locate an external CLI binary (``ffmpeg`` or ``deno``) in PATH or standard local locations."""
    ensure_winget_on_path()
    found = shutil.which(name)
    if found:
        return found
    exe = f"{name}.exe"
    candidates = [PROJECT_ROOT / "tools" / exe, data_dir() / exe]
    root = install_root()
    if root is not None:
        candidates.insert(0, root / "tools" / exe)
    base = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
    candidates.append(Path(base) / "Microsoft" / "WinGet" / "Links" / exe)
    for candidate in candidates:
        if candidate.is_file():
            return str(candidate)
    return None
