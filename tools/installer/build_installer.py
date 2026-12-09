"""Build the portable xMusic payload and the single-file ``dist/xMusic-Setup-<v>.exe`` (C# host + appended payload)."""
from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
BUILD = ROOT / "build"
STAGE = BUILD / "stage"
DIST = ROOT / "dist"
VENV_SITE = ROOT / ".venv" / "Lib" / "site-packages"
LOCK = ROOT / "requirements.lock"
EMBED_ZIP = BUILD / "python-embed.zip"
ICON = ROOT / "xmusic" / "ui" / "xmusic.ico"
SETUP_UI = Path(__file__).resolve().parent / "setup_ui.html"

EXCLUDE_PKG_PREFIXES = (
    "pytest", "_pytest", "pyinstaller", "PyInstaller", "altgraph", "pefile", "pluggy",
    "iniconfig", "packaging-", "pywin32_ctypes", "__pycache__", "PIL", "pillow",
)
EXCLUDE_EXACT = {"pip-", "setuptools"}  # keep pip itself so updates with new requirements work!



def read_version() -> str:
    txt = (ROOT / "xmusic" / "__init__.py").read_text(encoding="utf-8-sig")
    return re.search(r'__version__\s*=\s*"([^"]+)"', txt).group(1)


def _pkg_key(name: str) -> str:
    """PEP 503 normalisation: ``onnxruntime-directml`` and ``onnxruntime_directml`` are the same package."""
    return re.sub(r"[-_.]+", "-", name).strip().lower()


def lock_pins(text: str) -> dict[str, str]:
    """``name==version`` from requirements.lock; the ``--hash`` continuation lines belong to the line above them."""
    pins: dict[str, str] = {}
    for line in text.replace("\\\n", " ").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        m = re.match(r"([A-Za-z0-9][A-Za-z0-9._-]*)==([^\s;,]+)", line)
        if m:
            pins[_pkg_key(m.group(1))] = m.group(2)
    return pins


def installed_versions(site: Path | None = None) -> dict[str, str]:
    """Versions in the .venv: its site-packages are copied into the portable runtime as they are."""
    from importlib import metadata

    site = site or VENV_SITE
    found: dict[str, str] = {}
    if not site.is_dir():
        return found
    for dist in metadata.distributions(path=[str(site)]):
        name = dist.metadata["Name"] if dist.metadata else None
        if name:
            found[_pkg_key(name)] = str(dist.version)
    return found


def lock_differences(pins: dict[str, str], installed: dict[str, str]) -> list[str]:
    """The pins .venv does not have exactly: the payload would otherwise ship code nobody tested."""
    out = []
    for name, want in sorted(pins.items()):
        have = installed.get(name)
        if have is None:
            out.append(f"{name} is not installed, requirements.lock pins {want}")
        elif have != want:
            out.append(f"{name} is {have}, requirements.lock pins {want}")
    return out


def verify_embed_signature(runtime_dir: Path) -> None:
    ps = (
        f"$s = Get-AuthenticodeSignature '{runtime_dir / 'python.exe'}';"
        f"if ($s.Status -ne 'Valid' -or $s.SignerCertificate.Subject -notlike '*Python Software Foundation*') "
        f"{{ Write-Error ('Bad signature: ' + $s.Status + ' / ' + $s.SignerCertificate.Subject); exit 1 }};"
        f"Write-Output ('PSF signature valid: ' + $s.SignerCertificate.Subject)"
    )
    r = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True, check=False)
    print(r.stdout.strip())
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip() or "Authenticode signature check failed")


def copy_site_packages(dst_site: Path) -> None:
    dst_site.mkdir(parents=True, exist_ok=True)
    for item in VENV_SITE.iterdir():
        name = item.name
        low = name.lower()
        if any(low.startswith(p.lower()) for p in EXCLUDE_PKG_PREFIXES):
            continue
        if name.endswith(".pyc"):
            continue
        dst = dst_site / name
        if item.is_dir():
            shutil.copytree(item, dst, ignore=shutil.ignore_patterns("__pycache__", "*.pyc", "*.pyo", "tests", "test"))
        else:
            shutil.copy2(item, dst)


def stage_portable(ver: str) -> int:
    if not EMBED_ZIP.is_file():
        raise FileNotFoundError(f"Missing {EMBED_ZIP}")
    if STAGE.exists():
        shutil.rmtree(STAGE)
    runtime = STAGE / "runtime"
    runtime.mkdir(parents=True)
    with zipfile.ZipFile(EMBED_ZIP) as z:
        z.extractall(runtime)

    verify_embed_signature(runtime)

    pth = runtime / "python312._pth"
    pth.write_text("python312.zip\n.\nLib\\site-packages\nimport site\n", encoding="utf-8")

    shutil.copy2(runtime / "pythonw.exe", runtime / "xMusic.exe")
    copy_site_packages(runtime / "Lib" / "site-packages")

    app_dir = STAGE / "versions" / ver
    shutil.copytree(ROOT / "xmusic", app_dir / "xmusic",
                    ignore=shutil.ignore_patterns("__pycache__", "*.pyc", "*.tmp"))
    shutil.copy2(ROOT / "requirements.txt", app_dir / "requirements.txt")
    # the updater installs only the pins that changed, from this file, with --require-hashes
    shutil.copy2(LOCK, app_dir / "requirements.lock")
    shutil.copy2(ROOT / "tools" / "launcher.pyw", STAGE / "launcher.pyw")
    shutil.copy2(ICON, STAGE / "xmusic.ico")
    (STAGE / "current.json").write_text(
        json.dumps({"version": ver, "previous": None, "pending": False, "tries": 0}),
        encoding="utf-8",
    )

    models_dst = STAGE / "models"
    models_dst.mkdir(parents=True)
    for pat in ("UVR-MDX-NET-Inst_HQ_4.onnx", "UVR-MDX-NET-Inst_HQ_4.fp16.onnx", "*.json"):
        for src in (ROOT / "models").glob(pat):
            shutil.copy2(src, models_dst / src.name)

    total_bytes = sum(f.stat().st_size for f in STAGE.rglob("*") if f.is_file())
    return max(1, (total_bytes + 999_999) // 1_000_000)


def smoke_test_portable(ver: str) -> None:
    py = STAGE / "runtime" / "python.exe"
    env = dict(os.environ)
    env["PYTHONPATH"] = ""
    code = (
        "import sys, pathlib, multiprocessing as mp; "
        f"root = pathlib.Path(r'{STAGE}'); "
        f"sys.path.insert(0, str(root / 'versions' / '{ver}')); "
        "import xmusic, av, websockets, aiortc, webview, sounddevice, onnxruntime, yt_dlp, ytmusicapi, cryptography, truststore, pypresence, pip; "
        "from xmusic.paths import install_root, model_dirs; "
        "from xmusic.separation.mdx import find_model; "
        "from xmusic.separation.models import MODELS; "
        "assert install_root() == root, install_root(); "
        "m = find_model(MODELS['inst_hq_4']); "
        "assert m is not None and m.parent == root / 'models', m; "
        "print('SMOKE_OK', xmusic.__version__, m)"
    )
    r = subprocess.run([str(py), "-c", code], cwd=str(STAGE), env=env, capture_output=True, text=True, check=False)
    print(r.stdout.strip())
    if r.returncode != 0:
        raise RuntimeError(f"Portable runtime smoke test failed:\n{r.stderr}")

    # Test multiprocessing spawn with launcher.pyw style sys.path
    spawn_code = (
        "import sys, pathlib, multiprocessing as mp; "
        f"sys.path.insert(0, str(pathlib.Path(r'{STAGE}') / 'versions' / '{ver}')); "
        "from xmusic.separation.worker import _child; "
        "ctx = mp.get_context('spawn'); "
        "print('SPAWN_IMPORT_OK', _child.__name__)"
    )
    r2 = subprocess.run([str(py), "-c", spawn_code], cwd=str(STAGE), env=env, capture_output=True, text=True, check=False)
    print(r2.stdout.strip())
    if r2.returncode != 0:
        raise RuntimeError(f"Spawn test failed:\n{r2.stderr}")


def pack_payload(ver: str, unpacked_mb: int) -> None:
    payload = BUILD / "payload.zip"
    if payload.exists():
        payload.unlink()
    with zipfile.ZipFile(payload, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for p in sorted(STAGE.rglob("*")):
            if p.is_file():
                z.write(p, p.relative_to(STAGE).as_posix())
    sha = hashlib.sha256(payload.read_bytes()).hexdigest()
    manifest = {"version": ver, "sha256": sha, "unpacked_mb": unpacked_mb}
    (BUILD / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    print(f"payload.zip: {payload.stat().st_size / 1e6:.1f} MB, unpacked ~{unpacked_mb} MB")


CSPROJ = Path(__file__).resolve().parent / "csharp" / "XMusicSetup.csproj"
MAGIC = b"XMSETUP1"


def build_host() -> Path:
    """The setup/uninstall program: a small .NET Framework 4.8 WebView2 host for setup_ui.html (no PyInstaller:
    nothing is unpacked to %TEMP% at start, and the window opens ~2 s after Windows lets the process run)."""
    r = subprocess.run(["dotnet", "build", str(CSPROJ), "-c", "Release", "-nologo", "-v", "q"], cwd=str(ROOT), check=False)
    if r.returncode != 0:
        raise RuntimeError("dotnet build failed")
    exe = CSPROJ.parent / "bin" / "Release" / "net48" / "xMusicSetup.exe"
    print(f"host: {exe} ({exe.stat().st_size / 1e6:.1f} MB)")
    return exe


def append_payload(host: Path, out: Path) -> None:
    """[host exe][payload.zip][manifest.json][int64 manifest len][int64 payload len][XMSETUP1] — read in place."""
    import struct

    payload = (BUILD / "payload.zip").read_bytes()
    manifest = (BUILD / "manifest.json").read_bytes()
    with open(out, "wb") as f:
        f.write(host.read_bytes())
        f.write(payload)
        f.write(manifest)
        f.write(struct.pack("<qq", len(manifest), len(payload)))
        f.write(MAGIC)
    print(f"Built {out} ({out.stat().st_size / 1e6:.1f} MB)")


def main() -> int:
    # the payload is copied out of .venv: other versions there than the tested pins make an untested installer
    diffs = lock_differences(lock_pins(LOCK.read_text(encoding="utf-8")), installed_versions())
    if diffs:
        print("the .venv does not match requirements.lock:", file=sys.stderr)
        for diff in diffs:
            print("  -", diff, file=sys.stderr)
        print("install the pins (.venv/Scripts/python.exe -m pip install -r requirements.lock "
              "--require-hashes) before building the installer", file=sys.stderr)
        return 1
    ver = read_version()
    unpacked_mb = stage_portable(ver)
    smoke_test_portable(ver)
    pack_payload(ver, unpacked_mb)
    host = build_host()
    DIST.mkdir(parents=True, exist_ok=True)
    for old in DIST.glob("xMusic-Setup-*.exe"):
        old.unlink()
    out = DIST / f"xMusic-Setup-{ver}.exe"
    append_payload(host, out)
    print("DONE:", out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
