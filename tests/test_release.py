"""The server side of `tools/release.py`: one version per platform, file first, manifest last."""
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))
import release  # noqa: E402

SH = shutil.which("sh")


def _run(tmp_path, monkeypatch, platform, keep, alias=None):
    monkeypatch.setattr(release, "REMOTE", tmp_path.as_posix())
    script = release.publish_script(platform, keep, alias)
    subprocess.run([SH, "-s"], input=script.encode("utf-8"), check=True, capture_output=True)
    return sorted(p.name for p in (tmp_path / platform).iterdir())


@pytest.mark.skipif(SH is None, reason="needs a POSIX sh")
def test_windows_release_keeps_one_zip_and_the_installer(tmp_path, monkeypatch):
    d = tmp_path / "windows"
    d.mkdir()
    for old in ("xMusic-0.3.10.zip", "latest.json", "latest.json.sig", "xMusic-Setup-0.3.10.exe"):
        (d / old).write_text("old")
    for part in (".xMusic-0.3.11.zip.part", ".latest.json.part", ".latest.json.sig.part"):
        (d / part).write_text("new")
    names = _run(tmp_path, monkeypatch, "windows", ["xMusic-0.3.11.zip", "latest.json", "latest.json.sig"])
    assert names == ["latest.json", "latest.json.sig", "xMusic-0.3.10.zip", "xMusic-0.3.11.zip",
                     "xMusic-Setup-0.3.10.exe"]
    assert (d / "latest.json").read_text() == "new"


@pytest.mark.skipif(SH is None, reason="needs a POSIX sh")
def test_installer_release_replaces_the_old_one_and_points_the_download_at_it(tmp_path, monkeypatch):
    d = tmp_path / "windows"
    d.mkdir()
    (d / "xMusic-0.3.11.zip").write_text("zip")
    (d / "xMusic-Setup-0.3.5.exe").write_text("old")
    (d / ".xMusic-Setup-0.3.11.exe.part").write_text("new")
    names = _run(tmp_path, monkeypatch, "windows", ["xMusic-Setup-0.3.11.exe"],
                 alias=("xMusic-Setup.exe", "xMusic-Setup-0.3.11.exe"))
    assert names == ["xMusic-0.3.11.zip", "xMusic-Setup-0.3.11.exe", "xMusic-Setup-0.3.5.exe", "xMusic-Setup.exe"]
    assert (d / "xMusic-Setup.exe").read_text() == "new"


@pytest.mark.skipif(SH is None, reason="needs a POSIX sh")
def test_android_release_keeps_one_apk(tmp_path, monkeypatch):
    d = tmp_path / "android"
    d.mkdir()
    (d / "xMusic-0.1.0.apk").write_text("old")
    for part in (".xMusic-0.1.1.apk.part", ".latest.json.part", ".latest.json.sig.part"):
        (d / part).write_text("new")
    names = _run(tmp_path, monkeypatch, "android", ["xMusic-0.1.1.apk", "latest.json", "latest.json.sig"],
                 alias=("xMusic.apk", "xMusic-0.1.1.apk"))
    assert names == ["latest.json", "latest.json.sig", "xMusic-0.1.0.apk", "xMusic-0.1.1.apk", "xMusic.apk"]


def test_versions_are_safe_for_file_names_and_shell():
    assert release.checked_version("0.3.11") == "0.3.11"
    for bad in ("0.3.11; rm -rf /", "../0.3", "1", "0.3.11-beta", ""):
        with pytest.raises(SystemExit):
            release.checked_version(bad)


def test_manifest_signature_verifies_with_the_app_code():
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    from cryptography.hazmat.primitives import serialization

    from xmusic.updater import verify_manifest

    key = Ed25519PrivateKey.generate()
    pub = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()
    raw, sig = release.signed_manifest(key, {"version": "0.1.1", "versionCode": 2, "notes": "тест"})
    assert verify_manifest(raw, sig, pub)["versionCode"] == 2


BADGING_RELEASE = """package: name='win.milmanart.xmusic' versionCode='3' versionName='0.1.2' platformBuildVersionName='17'
minSdkVersion:'26'
targetSdkVersion:'36'
application-label:'xMusic'
"""
BADGING_QA = BADGING_RELEASE + "application-debuggable\n"
SIGNED_RELEASE = "V2 Signer: certificate SHA-256 digest: " + release.RELEASE_CERT_SHA256 + "\n"
SIGNED_DEBUG = "V2 Signer: certificate SHA-256 digest: " + "38" * 32 + "\n"


def test_apk_facts_come_from_the_apk_itself():
    info = release.parse_badging(BADGING_RELEASE)
    assert info == {"package": "win.milmanart.xmusic", "versionCode": 3, "versionName": "0.1.2", "minSdk": 26,
                    "debuggable": False}
    assert release.parse_badging(BADGING_QA)["debuggable"] is True
    assert release.parse_signers(SIGNED_RELEASE + SIGNED_RELEASE) == [release.RELEASE_CERT_SHA256]


def test_only_a_release_build_signed_with_the_release_key_goes_out():
    ok = release.parse_badging(BADGING_RELEASE)
    signers = release.parse_signers(SIGNED_RELEASE)
    assert release.apk_problems(ok, signers, True, "release") == []
    assert release.apk_problems(ok, signers, True, None) == []  # no output-metadata.json: the APK checks still hold
    qa = release.parse_badging(BADGING_QA)
    assert len(release.apk_problems(qa, signers, True, "qa")) == 2  # debuggable and not the release variant
    assert release.apk_problems(ok, release.parse_signers(SIGNED_DEBUG), True, "release")  # debug key
    assert release.apk_problems(ok, signers + ["00" * 32], True, "release")  # an extra signer
    assert release.apk_problems(ok, signers, False, "release")  # signature does not verify
    other = dict(ok, package="com.example.fake")
    assert release.apk_problems(other, signers, True, "release")
