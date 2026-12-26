"""Review 0.3, 44 and 18 for the release pipeline: the signing key is never regenerated, nothing is published on red
tests (or with an APK older than mobile/), and the installer is built only from the pinned dependencies."""
import json
import os
import re
import sys
import types
import zipfile
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
sys.path.insert(0, str(ROOT / "tools" / "installer"))
import build_installer  # noqa: E402
import release  # noqa: E402

BRIDGE = ROOT / "tools" / "installer" / "csharp" / "Bridge.cs"


def write_key(path: Path) -> Ed25519PrivateKey:
    key = Ed25519PrivateKey.generate()
    path.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                       serialization.NoEncryption()))
    return key


def public_hex(key: Ed25519PrivateKey) -> str:
    return key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()


def wire_key(tmp_path, monkeypatch, pub: str | None = None) -> Ed25519PrivateKey:
    """A key of our own and the update_config.json that publishes it, so the real ~/xMusic/signing is never touched."""
    key = write_key(tmp_path / "update-ed25519.pem")
    cfg = tmp_path / "update_config.json"
    cfg.write_text(json.dumps({"feed": "https://example.invalid/windows", "publicKey": pub or public_hex(key)}),
                   encoding="utf-8")
    monkeypatch.setattr(release, "KEY", tmp_path / "update-ed25519.pem")
    monkeypatch.setattr(release, "CONFIG", cfg)
    return key


def fake_repo(tmp_path, monkeypatch, pub: str) -> Path:
    """The pieces release_windows reads: xmusic/, requirements.txt, requirements.lock, tools/launcher.pyw."""
    src = tmp_path / "repo"
    (src / "xmusic").mkdir(parents=True)
    (src / "tools").mkdir()
    (src / "xmusic" / "__init__.py").write_text('__version__ = "0.3.11"\n', encoding="utf-8")
    (src / "xmusic" / "app.py").write_text("", encoding="utf-8")
    (src / "xmusic" / "update_config.json").write_text(json.dumps({"feed": "old", "publicKey": pub}), encoding="utf-8")
    (src / "requirements.txt").write_text("numpy>=2.0\n", encoding="utf-8")
    (src / "requirements.lock").write_text("numpy==2.5.5 \\\n    --hash=sha256:" + "a" * 64 + "\n", encoding="utf-8")
    (src / "tools" / "launcher.pyw").write_text("# launcher\n", encoding="utf-8")
    monkeypatch.setattr(release, "SRC", src)
    monkeypatch.setattr(release, "CONFIG", src / "xmusic" / "update_config.json")
    monkeypatch.setattr(release, "FEED", tmp_path / "feed")
    return src


class Run:
    """Stands in for subprocess.run: pytest, git and the ssh/scp uploads of a release all go through it."""

    def __init__(self, tests: int = 0, git_time: str = "1000000000", tail: str = "140 passed in 41.00s"):
        self.tests, self.git_time, self.tail = tests, git_time, tail
        self.calls: list[tuple[list[str], dict]] = []

    def __call__(self, cmd, **kwargs):
        cmd = [str(c) for c in cmd]
        self.calls.append((cmd, kwargs))
        if "pytest" in cmd:
            return types.SimpleNamespace(returncode=self.tests, stdout=self.tail, stderr="")
        if cmd[:1] == ["git"]:
            return types.SimpleNamespace(returncode=0, stdout=self.git_time + "\n", stderr="")
        return types.SimpleNamespace(returncode=0, stdout="", stderr="")

    def commands(self) -> list[list[str]]:
        return [cmd for cmd, _ in self.calls]


# ---- 0.3: the signing key is never regenerated and must be the published one -----------------------------------


def test_a_missing_signing_key_stops_the_release_instead_of_starting_a_new_channel(tmp_path, monkeypatch):
    monkeypatch.setattr(release, "KEY", tmp_path / "signing" / "update-ed25519.pem")
    with pytest.raises(SystemExit) as err:
        release.load_key()
    assert "update-ed25519.pem" in str(err.value)
    assert not (tmp_path / "signing").exists()  # nothing was generated: installed clients would reject that key


def test_a_key_that_is_not_the_published_one_is_refused_without_printing_keys(tmp_path, monkeypatch, capsys):
    key = wire_key(tmp_path, monkeypatch, pub="00" * 32)  # update_config.json names another key
    with pytest.raises(SystemExit) as err:
        release.load_key()
    printed = capsys.readouterr()
    assert "update_config.json" in str(err.value)
    text = str(err.value) + printed.out + printed.err
    assert public_hex(key) not in text and "PRIVATE KEY" not in text and "-----BEGIN" not in text


def test_the_published_key_loads_and_prints_nothing(tmp_path, monkeypatch, capsys):
    key = wire_key(tmp_path, monkeypatch)
    assert isinstance(release.load_key(), Ed25519PrivateKey)
    printed = capsys.readouterr()
    assert printed.out == "" and printed.err == ""
    assert public_hex(key) == json.loads((tmp_path / "update_config.json").read_text(encoding="utf-8"))["publicKey"]


def test_a_missing_update_config_stops_the_release(tmp_path, monkeypatch):
    wire_key(tmp_path, monkeypatch)
    (tmp_path / "update_config.json").unlink()
    with pytest.raises(SystemExit) as err:
        release.load_key()
    assert "update_config.json" in str(err.value)


# ---- 44: no upload on red tests, and the APK must be newer than mobile/ ----------------------------------------


def test_red_tests_stop_every_target_before_upload(tmp_path, monkeypatch, capsys):
    run = Run(tests=1, tail="1 failed, 139 passed in 41.00s")
    monkeypatch.setattr(release.subprocess, "run", run)
    monkeypatch.setattr(release, "upload", lambda *a, **k: pytest.fail("nothing may be uploaded on red tests"))
    exe = tmp_path / "xMusic-Setup-0.3.11.exe"
    exe.write_bytes(b"MZ")

    assert release.main(["installer", "--exe", str(exe)]) == 1
    assert [sys.executable, "-m", "pytest", "-q"] in run.commands()
    assert "1 failed, 139 passed" in capsys.readouterr().out  # the tail is shown, so the reason is visible
    assert not any(cmd[:1] in (["scp"], ["ssh"]) for cmd in run.commands())
    assert release.main(["windows"]) == 1
    assert not (tmp_path / "feed").exists()  # nothing was even staged


def test_the_suite_runs_in_the_repo_root_and_green_tests_let_the_installer_out(tmp_path, monkeypatch):
    import struct

    key = wire_key(tmp_path, monkeypatch)
    run = Run(tests=0, tail="140 passed in 41.00s")
    monkeypatch.setattr(release.subprocess, "run", run)
    seen = {}

    def cap_upload(platform, files, alias=None):
        seen.update(platform=platform, names=set(files), snaps={k: v for k, v in files.items()}, alias=alias)

    monkeypatch.setattr(release, "upload", cap_upload)
    exe = tmp_path / "xMusic-Setup-0.3.11.exe"
    payload = b"PK\x05\x06" + b"\x00" * 18
    man = json.dumps({"version": "0.3.11", "sha256": "0" * 64, "unpacked_mb": 10}).encode("utf-8")
    exe.write_bytes(b"MZstub" + payload + man + struct.pack("<qq", len(man), len(payload)) + b"XMSETUP1")

    assert release.main(["installer", "--exe", str(exe)]) == 0
    assert seen["platform"] == "windows"
    assert {"xMusic-Setup-0.3.11.exe", "setup.json", "setup.json.sig"} <= seen["names"]
    assert ".release-" in str(seen["snaps"][exe.name].parent)
    meta = seen["snaps"]["setup.json"]
    sig_hex = seen["snaps"]["setup.json.sig"].decode("ascii")
    key.public_key().verify(bytes.fromhex(sig_hex), b"xmusic-setup-v1\n" + meta)
    suite, kwargs = [(cmd, kw) for cmd, kw in run.calls if "pytest" in cmd][0]
    assert kwargs["cwd"] == str(release.SRC)


def test_an_apk_older_than_the_last_mobile_commit_is_refused(tmp_path, monkeypatch, capsys):
    wire_key(tmp_path, monkeypatch)
    run = Run(tests=0, git_time="2000000000")
    monkeypatch.setattr(release.subprocess, "run", run)
    monkeypatch.setattr(release, "upload", lambda *a, **k: pytest.fail("a stale APK must not be uploaded"))
    monkeypatch.setattr(release, "inspect_apk", lambda apk: pytest.fail("a stale APK is refused before it is read"))
    apk = tmp_path / "xMusic-0.1.2.apk"
    apk.write_bytes(b"apk")
    os.utime(apk, (1_000_000_000, 1_000_000_000))

    assert release.main(["android", "--apk", str(apk)]) == 1
    git = [cmd for cmd in run.commands() if cmd[:1] == ["git"]][0]
    assert git[1:2] == ["-C"] and git[2].replace("\\", "/").endswith("/mobile")
    assert "log" in git and "--format=%ct" in git
    assert "older than the last commit in mobile/" in capsys.readouterr().err


def test_a_fresh_apk_goes_out(tmp_path, monkeypatch):
    wire_key(tmp_path, monkeypatch)
    run = Run(tests=0, git_time="2000000000")
    monkeypatch.setattr(release.subprocess, "run", run)
    apk = tmp_path / "xMusic-0.1.2.apk"
    with zipfile.ZipFile(apk, "w") as z:
        z.writestr("AndroidManifest.xml", "manifest")
    os.utime(apk, (2_000_000_001, 2_000_000_001))  # built after the last mobile/ commit
    info = {"package": release.PACKAGE, "versionCode": 3, "versionName": "0.1.2", "minSdk": 26, "debuggable": False}
    signers = [release.RELEASE_CERT_SHA256]
    monkeypatch.setattr(release, "inspect_apk", lambda path: (dict(info), signers, True, "release"))
    monkeypatch.setattr(release, "focus_pack_problems", lambda archive: [])
    seen = {}

    def record_upload(platform, files, alias=None):
        seen.update(files=files, platform=platform)

    monkeypatch.setattr(release, "upload", record_upload)

    assert release.main(["android", "--apk", str(apk), "--notes", "тест"]) == 0
    assert seen["platform"] == "android"
    assert seen["files"]["xMusic-0.1.2.apk"].name == apk.name and ".release-" in str(seen["files"]["xMusic-0.1.2.apk"].parent)
    assert "latest.json" in seen["files"] and "latest.json.sig" in seen["files"]


def test_a_mobile_commit_time_that_cannot_be_read_stops_the_release(tmp_path, monkeypatch):
    monkeypatch.setattr(release.subprocess, "run",
                        lambda *a, **k: types.SimpleNamespace(returncode=128, stdout="", stderr="not a git repo"))
    apk = tmp_path / "xMusic-0.1.2.apk"
    apk.write_bytes(b"apk")
    with pytest.raises(SystemExit) as err:
        release.stale_apk_problems(apk)
    assert "not a git repo" in str(err.value)


def test_windows_zip_carries_the_lock_file_and_the_launcher(tmp_path, monkeypatch):
    key = wire_key(tmp_path, monkeypatch)
    src = fake_repo(tmp_path, monkeypatch, pub=public_hex(key))
    args = types.SimpleNamespace(notes="", notes_en="", feed_url="", local_only=True)

    assert release.release_windows(args, key) == 0
    with zipfile.ZipFile(tmp_path / "feed" / "xMusic-0.3.11.zip") as z:
        assert {"requirements.txt", "requirements.lock", "launcher.pyw", "xmusic/app.py"} <= set(z.namelist())
        assert z.read("launcher.pyw") == (src / "tools" / "launcher.pyw").read_bytes()
    assert json.loads((src / "xmusic" / "update_config.json").read_text(encoding="utf-8"))["publicKey"] == \
        public_hex(key)


# ---- 18: requirements.lock and the installer that must match it ------------------------------------------------


def test_lock_pins_are_exact_versions_and_skip_the_hash_lines():
    text = ("# header\n"
            "numpy==2.5.5 \\\n    --hash=sha256:" + "a" * 64 + "\n"
            "av==19.0.2 \\\n    --hash=sha256:" + "b" * 64 + "\n")
    assert build_installer.lock_pins(text) == {"numpy": "2.5.5", "av": "19.0.2"}


def test_lock_differences_name_every_pin_the_venv_does_not_have():
    pins = {"numpy": "2.5.5", "av": "19.0.2", "onnxruntime-directml": "1.24.4"}
    installed = {"numpy": "2.5.5", "av": "18.0.0", "onnxruntime-directml": "1.24.4"}
    diffs = build_installer.lock_differences(pins, installed)
    assert diffs == ["av is 18.0.0, requirements.lock pins 19.0.2"]
    assert build_installer.lock_differences(pins, {"numpy": "2.5.5"}) == [
        "av is not installed, requirements.lock pins 19.0.2",
        "onnxruntime-directml is not installed, requirements.lock pins 1.24.4",
    ]


def test_every_pin_in_the_shipped_lock_has_a_sha256_and_the_venv_matches_it():
    text = build_installer.LOCK.read_text(encoding="utf-8")
    lines = [line.strip() for line in text.replace("\\\n", " ").splitlines()
             if line.strip() and not line.strip().startswith("#")]
    assert lines, "requirements.lock is empty"
    for line in lines:  # one exact pin per logical line, with the hash of the file pip installs
        assert re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*==[^\s=]+ +--hash=sha256:[0-9a-f]{64}", line), line
    pins = build_installer.lock_pins(text)
    installed = build_installer.installed_versions()
    if not installed:
        pytest.skip("no .venv to compare with")
    assert build_installer.lock_differences(pins, installed) == []


def test_building_the_installer_aborts_when_the_venv_differs_from_the_lock(monkeypatch, capsys):
    monkeypatch.setattr(build_installer, "installed_versions", lambda site=None: {"numpy": "2.0.0"})
    monkeypatch.setattr(build_installer, "stage_portable",
                        lambda ver: pytest.fail("nothing is staged when .venv does not match requirements.lock"))
    assert build_installer.main() == 1
    err = capsys.readouterr().err
    assert "requirements.lock" in err and "numpy is 2.0.0" in err


def test_the_staged_app_carries_the_lock_next_to_requirements():
    """The updater installs from <version>/requirements.lock, so the portable payload must contain it."""
    text = (ROOT / "tools" / "installer" / "build_installer.py").read_text(encoding="utf-8")
    stage = text[text.index("def stage_portable"):text.index("def smoke_test_portable")]
    assert 'shutil.copy2(ROOT / "requirements.txt", app_dir / "requirements.txt")' in stage
    assert 'shutil.copy2(LOCK, app_dir / "requirements.lock")' in stage


# ---- 14: the installer never deletes a working install before the new one is complete --------------------------


def test_the_installer_unpacks_before_it_removes_the_running_version():
    """The C# host needs Windows, WebView2 and real clicks, so the order of the steps is checked in the source:
    versions/ and runtime/ are only moved to a per-operation backup after the whole payload sits in
    <root>.xmusic-new-<id>, and current.json is published last."""
    src = BRIDGE.read_text(encoding="utf-8")
    run_install = src[src.index("private void RunInstall"):src.index("/// <summary>Unpack the payload")]
    assert ".xmusic-new-" in run_install and "Unpack(fresh, job)" in run_install
    assert run_install.index("Unpack(fresh, job)") < run_install.index("SwapIn(fresh, root, opId)")
    assert not re.search(r'Directory\.Delete\(Path\.Combine\(root, name\), true\)', run_install)
    assert "Unpack(fresh, job);" in run_install.split("catch")[0]  # a failed unpack only drops .xmusic-new-<id>

    swap = src[src.index("private static void SwapIn"):src.index("private static void CopyRest")]
    assert ".xmusic-bak-" in swap
    assert "movedDirs" in swap and "copiedFiles" in swap
    assert "Directory.Move(to, Path.Combine(backup, name))" in swap
    assert "Directory.Move(from, to)" in swap
    assert "TryDelete(backup)" in swap
    copy_rest = src[src.index("private static void CopyRest"):src.index("/// <summary>Best effort")]
    assert '"current.json"' in copy_rest
    assert "bad path in package" in src  # the path-containment check stays
