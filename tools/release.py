"""Publish signed updates to the cloud feed on the Oracle server (https://xmusic.milmanart.win/updates/<platform>/).

    python tools/release.py [windows] [--notes "что нового"] [--notes-en "what's new"]        the app (zip) for installed Windows clients
    python tools/release.py installer                               dist/xMusic-Setup-<v>.exe for first installs
    python tools/release.py android --apk <release.apk> [--notes … --notes-en …]  the Android app (release build, release key)

* bumps nothing: set ``xmusic/__init__.py`` __version__ (or the Android versionCode) first, never reuse a version;
* nothing goes out on red tests (``pytest -q`` in the repo root) and the key must be the one in
  ``xmusic/update_config.json``: a missing key is an error, never a new channel;
* ``windows`` writes ``xmusic/update_config.json`` (cloud feed + public key) so every build trusts only this key;
* manifests are ``latest.json`` + ``latest.json.sig`` (hex Ed25519 over the exact bytes, key
  ``<home>/signing/update-ed25519.pem``); clients trust nothing before the signature, SHA-256 and size check out;
* the server keeps one version per platform: the new file goes up first, then the manifest, then older files go.
  The Windows zip is also staged in ``<home>/updates`` (the feed of builds before 0.3.11).
* download links for first installs: /download/windows → updates/windows/xMusic-Setup.exe,
  /download/android → updates/android/xMusic.apk (aliases of the newest files).
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import shlex
import subprocess
import sys
import tempfile
import shutil
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from urllib.parse import urlparse

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

SRC = Path(__file__).resolve().parent.parent
HOME = Path.home() / "xMusic"
FEED = HOME / "updates"  # local staging (and the feed builds up to 0.3.10 still read)
KEY = HOME / "signing" / "update-ed25519.pem"
CONFIG = SRC / "xmusic" / "update_config.json"  # the public key every build trusts is written here
MOBILE = SRC / "mobile"
CLOUD = "https://xmusic.milmanart.win/updates"
SSH_HOST = os.environ.get("XMUSIC_SSH_HOST", "xserver")
REMOTE = "/opt/apps/xmusic-connect/site/updates"
ALIASES = {"windows": "xMusic-Setup.exe", "android": "xMusic.apk"}
VERSION_RE = re.compile(r"^\d+(\.\d+){1,3}$")


def load_key() -> Ed25519PrivateKey:
    """The one key the installed clients trust. A missing or other key must stop the release instead of signing with
    a fresh one: installed clients would reject that update and the channel would fork with no way back."""
    if not KEY.is_file():
        raise SystemExit(f"no signing key at {KEY}: restore it from the offline backup (a new key would fork the "
                         "update channel, installed clients trust only the published one)")
    key = serialization.load_pem_private_key(KEY.read_bytes(), password=None)
    if not isinstance(key, Ed25519PrivateKey):
        raise SystemExit(f"{KEY} is not an Ed25519 private key")
    if not CONFIG.is_file():
        raise SystemExit(f"no {CONFIG}: it holds the public key clients check, so it must exist before a release")
    pub = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()
    expected = str(json.loads(CONFIG.read_text(encoding="utf-8")).get("publicKey", "")).lower()
    if pub != expected:
        raise SystemExit(f"{KEY} is not the key in {CONFIG}: refusing to publish an update the installed clients "
                         "would reject (the file must hold the raw 32-byte Ed25519 public key in hex)")
    return key


def run_tests(repo: Path | None = None) -> tuple[int, str]:
    """Run the suite the way a person would, in the repo root: a release never goes out on red tests."""
    r = subprocess.run([sys.executable, "-m", "pytest", "-q"], cwd=str(repo or SRC), capture_output=True, text=True,
                       encoding="utf-8", errors="replace")
    return r.returncode, ((r.stdout or "") + (r.stderr or "")).strip()


def tests_gate(repo: Path | None = None) -> bool:
    """Print the tail of the suite and say whether publishing may go on."""
    print("running the test suite before publishing ...")
    code, out = run_tests(repo)
    for line in out.splitlines()[-15:]:
        print(line)
    if code != 0:
        print("refusing to publish: the test suite is red", file=sys.stderr)
        return False
    return True


def mobile_commit_time(mobile: Path | None = None) -> float:
    """The commit time of the last change in mobile/: an APK built before it is missing that change."""
    d = mobile or MOBILE
    r = subprocess.run(["git", "-C", str(d), "log", "-1", "--format=%ct"], capture_output=True, text=True)
    stamp = (r.stdout or "").strip()
    if r.returncode != 0 or not stamp.isdigit():
        raise SystemExit(f"cannot read the last commit in {d}: {(r.stderr or '').strip()[:200]}")
    return float(stamp)


def stale_apk_problems(apk: Path, mobile: Path | None = None) -> list[str]:
    """Why this APK must not go out because mobile/ changed after it was built (empty when it is current)."""
    if apk.stat().st_mtime <= mobile_commit_time(mobile):
        return [f"{apk.name} is older than the last commit in mobile/: build the release APK again"]
    return []


def version() -> str:
    text = (SRC / "xmusic" / "__init__.py").read_text(encoding="utf-8")
    return re.search(r'__version__\s*=\s*"([^"]+)"', text).group(1)


def checked_version(v: str) -> str:
    """Versions end up in file names and in the server's shell: digits and dots only."""
    if not VERSION_RE.fullmatch(v):
        raise SystemExit(f"bad version {v!r}: digits and dots only, e.g. 0.3.11")
    return v


def signed_manifest(key: Ed25519PrivateKey, fields: dict) -> tuple[bytes, str]:
    raw = json.dumps(fields, ensure_ascii=False, indent=2).encode("utf-8")
    return raw, key.sign(raw).hex()


def signed_setup_manifest(key: Ed25519PrivateKey, fields: dict) -> tuple[bytes, str]:
    """Domain-separated Ed25519 signature (`xmusic-setup-v1\\n`) for installer setup metadata."""
    raw = json.dumps(fields, ensure_ascii=False, indent=2).encode("utf-8")
    return raw, key.sign(b"xmusic-setup-v1\n" + raw).hex()


def _snapshot_artifact(src: Path) -> tuple[tempfile.TemporaryDirectory, Path]:
    """Copy an artifact into an immutable per-run ``.release-*`` directory before inspecting or uploading."""
    stage = tempfile.TemporaryDirectory(prefix=".release-", dir=str(src.parent))
    snap = Path(stage.name) / src.name
    shutil.copy2(src, snap)
    return stage, snap


def _installer_manifest(exe: Path) -> dict | None:
    import struct

    sys.path.insert(0, str(Path(__file__).resolve().parent / "installer"))
    from build_installer import pe_unsigned_end

    data = exe.read_bytes()
    for end in (pe_unsigned_end(data), len(data)):
        if end < 24 or data[end - 8 : end] != b"XMSETUP1":
            continue
        man_len, zip_len = struct.unpack_from("<qq", data, end - 24)
        if man_len <= 0 or man_len > 1024 * 1024 or zip_len <= 0 or man_len + zip_len + 24 >= end:
            continue
        man_off = end - 24 - man_len
        return json.loads(data[man_off : man_off + man_len].decode("utf-8"))
    return None


def publish_script(platform: str, keep: list[str], alias: tuple[str, str] | None, keep_previous: int = 1) -> str:
    """Shell run on the server after uploads: publish atomically and retain ``keep_previous`` old versions."""
    d = f"{REMOTE}/{platform}"
    q = shlex.quote
    lines = ["set -eu", f"cd {q(d)}"]
    for name in keep:
        if name not in ("latest.json", "latest.json.sig", "setup.json", "setup.json.sig"):
            lines.append(f"mv -f {q('.' + name + '.part')} {q(name)}")
    for mf in ("latest.json", "setup.json"):
        if mf in keep:
            lines.append(f"mv -f {q('.' + mf + '.sig.part')} {q(mf + '.sig')}")
            lines.append(f"mv -f {q('.' + mf + '.part')} {q(mf)}")
    if alias:
        lines.append(f"ln -sfn {q(alias[1])} {q(alias[0])}")
    kinds = {Path(n).suffix for n in keep if n.startswith("xMusic-")}
    for suffix in sorted(kinds):
        current = [n for n in keep if n.endswith(suffix) and n.startswith("xMusic-")]
        alias_name = alias[0] if alias and alias[0].endswith(suffix) else ""
        keep_args = " ".join(q(n) for n in current + ([alias_name] if alias_name else []))
        lines.append(
            f'_kept_old=0; for f in $(ls -1t xMusic-*{suffix} 2>/dev/null || true); do [ -e "$f" ] || continue; '
            f'case " {keep_args} " in *" $f "*) continue;; esac; '
            f'_kept_old=$((_kept_old + 1)); '
            f'if [ "$_kept_old" -gt {int(max(0, keep_previous))} ]; then rm -f -- "$f"; echo "removed $f"; fi; done'
        )
    lines.append("rm -f .*.part")
    return "\n".join(lines) + "\n"


def upload(platform: str, files: dict[str, bytes | Path], alias: tuple[str, str] | None = None) -> None:
    """Upload ``files`` (name → bytes or local path) to updates/<platform> on the server and publish them."""
    with tempfile.TemporaryDirectory() as tmp:
        local = []
        for name, data in files.items():
            if isinstance(data, Path):
                src = data
            else:
                src = Path(tmp) / name
                src.write_bytes(data)
            local.append((src, f".{name}.part"))
        subprocess.run(["ssh", SSH_HOST, f"mkdir -p {shlex.quote(REMOTE + '/' + platform)}"], check=True)
        for src, part in local:
            print(f"uploading {src.name} ({src.stat().st_size / 1e6:.1f} MB)")
            subprocess.run(["scp", "-q", str(src), f"{SSH_HOST}:{REMOTE}/{platform}/{part}"], check=True)
        script = publish_script(platform, list(files), alias)
        # bytes, not text: on Windows a text pipe turns LF into CRLF and the server's sh chokes on it
        r = subprocess.run(["ssh", SSH_HOST, "sh -s"], input=script.encode("utf-8"), capture_output=True)
        if r.returncode != 0:
            raise SystemExit(f"publish on the server failed: {r.stderr.decode(errors='replace').strip()}")
        if r.stdout.strip():
            print(r.stdout.decode(errors="replace").strip())
    print(f"live: {CLOUD}/{platform}/")


def release_windows(args, key: Ed25519PrivateKey) -> int:
    pub = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()
    feed_cfg = args.feed_url.strip() or f"{CLOUD}/windows"
    CONFIG.write_text(json.dumps({"feed": feed_cfg, "publicKey": pub}, indent=2), encoding="utf-8")
    v = checked_version(version())
    FEED.mkdir(parents=True, exist_ok=True)
    name = f"xMusic-{v}.zip"
    if (FEED / name).exists():
        print(f"{name} is already published: bump __version__ first", file=sys.stderr)
        return 1
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        for p in sorted((SRC / "xmusic").rglob("*")):
            if p.is_dir() or "__pycache__" in p.parts or p.suffix in (".pyc", ".tmp"):
                continue
            z.write(p, p.relative_to(SRC).as_posix())
        z.write(SRC / "requirements.txt", "requirements.txt")
        # the pins an installed client installs its next dependencies from, and the launcher it starts through
        z.write(SRC / "requirements.lock", "requirements.lock")
        z.write(SRC / "tools" / "launcher.pyw", "launcher.pyw")
        # Include the standalone uninstaller so existing OTA installs migrate before using PhoeCord filtering.
        sys.path.insert(0, str(SRC / "tools" / "installer"))
        from build_installer import build_standalone_uninstaller

        with tempfile.TemporaryDirectory(prefix="xmusic-unin-") as unin_dir:
            unin_exe = build_standalone_uninstaller(Path(unin_dir) / "Uninstall xMusic.exe")
            z.write(unin_exe, "Uninstall xMusic.exe")
    data = buf.getvalue()
    manifest, sig = signed_manifest(key, {"version": v, "file": name, "size": len(data),
                                          "sha256": hashlib.sha256(data).hexdigest(), "notes": args.notes,
                                          "notes_en": args.notes_en})
    (FEED / name).write_bytes(data)
    (FEED / "latest.json").write_bytes(manifest)
    (FEED / "latest.json.sig").write_text(sig, encoding="utf-8")
    for old in sorted(FEED.glob("xMusic-*.zip"), key=lambda p: p.stat().st_mtime)[:-2]:  # keep the newest two
        old.unlink()
    print(f"staged {name} ({len(data) / 1e6:.1f} MB) in {FEED}")
    if not args.local_only:
        # the installer stays next to the zip (one of each kind); `release.py installer` replaces it
        upload("windows", {name: data, "latest.json": manifest, "latest.json.sig": sig.encode()})
    return 0


def newest_installer() -> Path | None:
    found = sorted((SRC / "dist").glob("xMusic-Setup-*.exe"), key=lambda p: p.stat().st_mtime)
    return found[-1] if found else None


def release_installer(args, key: Ed25519PrivateKey) -> int:
    exe = Path(args.exe) if args.exe else newest_installer()
    if exe is None or not exe.is_file():
        print("no dist/xMusic-Setup-<v>.exe: run tools/installer/build_installer.py first", file=sys.stderr)
        return 1
    m = re.fullmatch(r"xMusic-Setup-(.+)\.exe", exe.name)
    if not m:
        print(f"unexpected installer name {exe.name}", file=sys.stderr)
        return 1
    ver = checked_version(m.group(1))
    stage, snap = _snapshot_artifact(exe)
    try:
        manifest_inner = _installer_manifest(snap)
        if not manifest_inner or manifest_inner.get("version") != ver:
            inner_v = manifest_inner.get("version") if manifest_inner else None
            print(f"refusing to publish {exe.name}: embedded XMSETUP1 manifest version {inner_v!r} != {ver!r}",
                  file=sys.stderr)
            return 1
        data = snap.read_bytes()
        setup_meta, setup_sig = signed_setup_manifest(
            key,
            {"version": ver, "file": exe.name, "size": len(data),
             "sha256": hashlib.sha256(data).hexdigest()},
        )
        upload(
            "windows",
            {exe.name: snap, "setup.json": setup_meta, "setup.json.sig": setup_sig.encode("ascii")},
            alias=(ALIASES["windows"], exe.name),
        )
        print("download: https://xmusic.milmanart.win/download/windows")
        return 0
    finally:
        stage.cleanup()


PACKAGE = "win.milmanart.xmusic"
# SHA-256 of the release key's certificate (public; the key is ~/xMusic/signing/android-release.jks). Updates install
# only over the same signature, so a build signed with anything else must never reach the feed.
RELEASE_CERT_SHA256 = "803ed5af8d5442ace1084252e6a8725198a3a3cd6afada559786ddafa1971ff8"


def build_tools() -> Path:
    """The newest Android SDK build-tools folder (aapt2, apksigner)."""
    roots = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
             str(Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk")]
    for root in filter(None, roots):
        bt = Path(root) / "build-tools"
        if bt.is_dir():
            versions = sorted((d for d in bt.iterdir() if (d / "aapt2.exe").is_file() or (d / "aapt2").is_file()),
                              key=lambda d: tuple(int(x) if x.isdigit() else 0 for x in d.name.split(".")))
            if versions:
                return versions[-1]
    raise SystemExit("Android SDK build-tools not found (set ANDROID_HOME): an APK is never published unchecked")


def parse_badging(text: str) -> dict:
    """``aapt2 dump badging``: package, versions, minSdk and whether the app is debuggable."""
    m = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", text, re.M)
    if not m:
        raise SystemExit("aapt2 gave no package line: not an APK?")
    sdk = re.search(r"^(?:minSdkVersion|sdkVersion):'(\d+)'", text, re.M)
    return {"package": m.group(1), "versionCode": int(m.group(2)), "versionName": m.group(3),
            "minSdk": int(sdk.group(1)) if sdk else 1,
            "debuggable": re.search(r"^application-debuggable\s*$", text, re.M) is not None}


def parse_signers(text: str) -> list[str]:
    """``apksigner verify --print-certs``: the SHA-256 of every signer's certificate."""
    return sorted(set(re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", text)))


def apk_problems(info: dict, signers: list[str], verified: bool, variant: str | None) -> list[str]:
    """Why this APK must not go out (empty when it may)."""
    out = []
    if info["package"] != PACKAGE:
        out.append(f"package is {info['package']}, not {PACKAGE}")
    if info["debuggable"]:
        out.append("the APK is debuggable (a debug/qa build)")
    if variant is not None and variant != "release":
        out.append(f"build variant is {variant!r}, not 'release'")
    if not verified:
        out.append("apksigner could not verify the signature")
    if signers != [RELEASE_CERT_SHA256]:
        out.append("not signed with the xMusic release key only")
    return out


def inspect_apk(apk: Path) -> tuple[dict, list[str], bool, str | None]:
    bt = build_tools()
    aapt2 = bt / ("aapt2.exe" if (bt / "aapt2.exe").is_file() else "aapt2")
    badging = subprocess.run([str(aapt2), "dump", "badging", str(apk)], capture_output=True, text=True,
                             encoding="utf-8", errors="replace")
    if badging.returncode != 0:
        raise SystemExit(f"aapt2 failed: {badging.stderr.strip()[:300]}")
    apksigner = bt / ("apksigner.bat" if (bt / "apksigner.bat").is_file() else "apksigner")
    signed = subprocess.run([str(apksigner), "verify", "--print-certs", str(apk)], capture_output=True, text=True,
                            encoding="utf-8", errors="replace")
    variant = None
    meta_path = apk.parent / "output-metadata.json"
    if meta_path.is_file():
        variant = json.loads(meta_path.read_text(encoding="utf-8")).get("variantName")
    return parse_badging(badging.stdout), parse_signers(signed.stdout), signed.returncode == 0, variant


def focus_pack_problems(archive: zipfile.ZipFile) -> list[str]:
    """The NPU payload is not in the APK (since 0.1.37): its assets/focus-pack.json must list the quantized model,
    and every file it lists must already be on the server (mobile/tools/publish_focus_pack.py) with that size."""
    from urllib.parse import urlparse

    name = "assets/focus-pack.json"
    if name not in archive.namelist():
        return [f"missing {name}; build with -Pxmusic.release.qnnAssetsDir"]
    try:
        pack = json.loads(archive.read(name))
        files = pack["files"]
        base = pack["base"]
    except (ValueError, KeyError, TypeError) as e:
        return [f"bad {name} ({e})"]
    parsed_base = urlparse(str(base or ""))
    if parsed_base.scheme != "https" or (parsed_base.hostname or "").lower() != "xmusic.milmanart.win":
        return [f"{name} uses untrusted base URL: {base!r}"]
    problems = []
    if not any(f.get("kind") == "model" for f in files):
        problems.append(f"{name} lists no Focus model; build with -Pxmusic.release.qnnAssetsDir")
    for f in files:
        url = f"{base}{f.get('sha256')}.gz"
        # Cloudflare refuses urllib's default User-Agent.
        req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "xMusic-release"})
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                size = int(resp.headers.get("Content-Length", "-1"))
        except (urllib.error.URLError, OSError, ValueError) as e:
            problems.append(f"Focus pack file {f.get('name')} not reachable ({e}); run mobile/tools/publish_focus_pack.py")
            continue
        if size != f.get("gzSize"):
            problems.append(f"Focus pack file {f.get('name')} has {size} bytes on the server, expected {f.get('gzSize')}")
    return problems


def release_android(args, key: Ed25519PrivateKey) -> int:
    apk = Path(args.apk)
    if not apk.is_file():
        print(f"no such APK: {apk}", file=sys.stderr)
        return 1
    stale = stale_apk_problems(apk)
    if stale:
        print(f"refusing to publish {apk.name}:", file=sys.stderr)
        for problem in stale:
            print(f"  - {problem}", file=sys.stderr)
        return 1
    stage, snap = _snapshot_artifact(apk)
    try:
        info, signers, verified, variant = inspect_apk(snap)
        problems = apk_problems(info, signers, verified, variant)
        if problems:
            print(f"refusing to publish {apk.name}:", file=sys.stderr)
            for problem in problems:
                print(f"  - {problem}", file=sys.stderr)
            return 1
        with zipfile.ZipFile(snap) as archive:
            problems += focus_pack_problems(archive)
        if problems:
            print(f"refusing to publish {apk.name}:", file=sys.stderr)
            for problem in problems:
                print(f"  - {problem}", file=sys.stderr)
            return 1
        name_v, code, min_sdk = checked_version(info["versionName"]), info["versionCode"], info["minSdk"]
        data = snap.read_bytes()
        file = f"xMusic-{name_v}.apk"
        manifest, sig = signed_manifest(key, {"version": name_v, "versionCode": code, "file": file, "size": len(data),
                                              "sha256": hashlib.sha256(data).hexdigest(), "notes": args.notes,
                                              "notes_en": args.notes_en, "minSdk": min_sdk})
        upload("android", {file: snap, "latest.json": manifest, "latest.json.sig": sig.encode()},
               alias=(ALIASES["android"], file))
        print(f"android {name_v} (versionCode {code}) published; download: https://xmusic.milmanart.win/download/android")
        return 0
    finally:
        stage.cleanup()


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("target", nargs="?", default="windows", choices=("windows", "installer", "android"))
    ap.add_argument("--notes", default="")
    ap.add_argument("--notes-en", default="", help="the same «what's new» in English (an English UI shows only this)")
    ap.add_argument("--feed-url", default="", help="windows: feed written into update_config.json (default: cloud)")
    ap.add_argument("--local-only", action="store_true", help="windows: stage locally, do not upload")
    ap.add_argument("--exe", default="", help="installer: the setup exe (default: newest in dist/)")
    ap.add_argument("--apk", default="", help="android: the signed release APK")
    args = ap.parse_args(argv)
    if args.target == "android" and not args.apk:
        ap.error("android needs --apk")
    if args.local_only and args.target != "windows":
        ap.error("--local-only is only valid for windows")
    if not tests_gate():
        return 1
    key = load_key()
    if args.target == "installer":
        return release_installer(args, key)
    if args.target == "android":
        return release_android(args, key)
    return release_windows(args, key)


if __name__ == "__main__":
    sys.exit(main())
