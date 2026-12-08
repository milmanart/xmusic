"""Publish the Focus pack built by `./gradlew :androidApp:focusPack` and verify the published URLs.

The pack (androidApp/build/focusPack) holds <sha256>.gz files for the Snapdragon-NPU payload the APK no longer
carries, plus focus-pack.json describing them. Uploads go to updates/focus on the update server: scp into a
hidden .part name, then mv into place, so a half-uploaded file is never visible. Nothing remote is ever deleted;
a file already there with the right size is skipped. Finally every manifest URL is checked with an HTTPS HEAD.
"""
from __future__ import annotations

import argparse
import json
import os
import re
from pathlib import Path
import shlex
import subprocess
import sys
import urllib.error
import urllib.request

PACK_DIR = Path(__file__).resolve().parent.parent / "androidApp" / "build" / "focusPack"
MANIFEST_NAME = "focus-pack.json"
REMOTE_DIR = "/opt/apps/xmusic-connect/site/updates/focus"
DEFAULT_HOST = "xserver"
TIMEOUT = 30


def ssh(host: str, command: str) -> subprocess.CompletedProcess:
    return subprocess.run(["ssh", host, command], capture_output=True, text=True)


def remote_size(host: str, path: str) -> int | None:
    """Size of a remote file, or None when it is absent (or stat failed for any other reason)."""
    result = ssh(host, f"stat -c %s {shlex.quote(path)}")
    if result.returncode != 0:
        return None
    try:
        return int(result.stdout.strip())
    except ValueError:
        return None


def push(host: str, path: Path, name: str) -> None:
    """scp to .<name>.part, then rename: the final name only ever appears complete."""
    final = f"{REMOTE_DIR}/{name}"
    part = f"{REMOTE_DIR}/.{name}.part"
    result = subprocess.run(["scp", "-q", str(path), f"{host}:{shlex.quote(part)}"], capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"scp failed for {name}: {result.stderr.strip()}")
    result = ssh(host, f"mv -f {shlex.quote(part)} {shlex.quote(final)}")
    if result.returncode != 0:
        raise RuntimeError(f"mv failed for {name}: {result.stderr.strip()}")


def head(url: str) -> tuple[int | None, str]:
    """Content-Length from an HTTPS HEAD, or None plus the reason it could not be read."""
    # Cloudflare in front of the server refuses urllib's default User-Agent (403); the app sends its own too.
    request = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "xMusic-publish"})
    try:
        with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
            length = response.headers.get("Content-Length")
            status = f"HTTP {response.status}"
    except urllib.error.HTTPError as error:
        return None, f"HTTP {error.code}"
    except (urllib.error.URLError, OSError, ValueError) as error:
        return None, f"{type(error).__name__}: {error}"
    if length is None:
        return None, f"no Content-Length ({status})"
    try:
        return int(length), status
    except ValueError:
        return None, f"bad Content-Length {length!r}"


def verify(base: str, files: list[dict]) -> int:
    """HEAD every manifest entry; return the number of mismatches."""
    print(f"\n{'file':28} {'gzSize':>12} {'remote':>12}  status")
    failures = 0
    for entry in sorted(files, key=lambda item: str(item.get("name", ""))):
        name = str(entry.get("name", "?"))
        sha = str(entry.get("sha256", ""))
        expected = entry.get("gzSize")
        if not sha or not isinstance(expected, int):
            print(f"{name:28} {'-':>12} {'-':>12}  BAD MANIFEST ENTRY")
            failures += 1
            continue
        url = f"{base}{sha}.gz"
        actual, note = head(url)
        if actual == expected:
            print(f"{name:28} {expected:>12} {actual:>12}  ok ({note})")
        else:
            print(f"{name:28} {expected:>12} {str(actual):>12}  MISMATCH ({note}) {url}")
            failures += 1
    return failures


def main() -> int:
    parser = argparse.ArgumentParser(description="Upload the Focus pack and check every published URL.")
    parser.add_argument("--dry-run", action="store_true", help="print the plan and touch nothing")
    args = parser.parse_args()

    host = os.environ.get("XMUSIC_SSH_HOST") or DEFAULT_HOST
    if not re.fullmatch(r"[A-Za-z0-9_.@-]+", host) or host.startswith("-"):
        print(f"bad XMUSIC_SSH_HOST {host!r}", file=sys.stderr)
        return 1

    manifest_path = PACK_DIR / MANIFEST_NAME
    if not manifest_path.is_file():
        print(f"missing {manifest_path}: run ./gradlew :androidApp:focusPack first", file=sys.stderr)
        return 1
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    base = str(manifest.get("base", ""))
    if not base.startswith("https://"):
        print(f"manifest base is not https: {base!r}", file=sys.stderr)
        return 1
    files = manifest.get("files") or []
    if not files:
        print(f"{manifest_path} lists no files", file=sys.stderr)
        return 1

    packed = sorted(PACK_DIR.glob("*.gz"))
    if not packed:
        print(f"no *.gz in {PACK_DIR}", file=sys.stderr)
        return 1

    print(f"host {host}, remote {REMOTE_DIR}")
    print(f"pack {PACK_DIR}: {len(packed)} files, {sum(p.stat().st_size for p in packed) / (1024 * 1024):.1f} MB")

    if args.dry_run:
        print(f"\nwould run: ssh {host} mkdir -p {REMOTE_DIR}")
        for path in packed:
            size = path.stat().st_size
            print(f"would sync {path.name} ({size} bytes) unless {REMOTE_DIR}/{path.name} already has that size")
        print(f"\nwould HEAD {len(files)} manifest URLs under {base}")
        for entry in sorted(files, key=lambda item: str(item.get("name", ""))):
            print(f"  {entry.get('name')}: {base}{entry.get('sha256')}.gz -> {entry.get('gzSize')}")
        return 0

    result = ssh(host, f"mkdir -p {shlex.quote(REMOTE_DIR)}")
    if result.returncode != 0:
        print(f"mkdir failed on {host}: {result.stderr.strip()}", file=sys.stderr)
        return 1

    uploaded = 0
    skipped = 0
    try:
        for path in packed:
            size = path.stat().st_size
            if remote_size(host, f"{REMOTE_DIR}/{path.name}") == size:
                print(f"skip   {path.name} (already {size} bytes)")
                skipped += 1
                continue
            print(f"upload {path.name} ({size} bytes)")
            push(host, path, path.name)
            uploaded += 1
    except RuntimeError as error:
        print(error, file=sys.stderr)
        return 1

    print(f"\n{uploaded} uploaded, {skipped} already present")
    failures = verify(base, files)
    if failures:
        print(f"\n{failures} of {len(files)} URLs do not match the manifest", file=sys.stderr)
        return 1
    print(f"\nall {len(files)} URLs match the manifest")
    return 0


if __name__ == "__main__":
    sys.exit(main())
