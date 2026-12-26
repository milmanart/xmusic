import hashlib
import io
import json
import zipfile

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from xmusic import updater


def test_versions_compare_numerically():
    assert updater.vkey("0.10.0") > updater.vkey("0.9.9")
    assert updater.vkey("1.0") > updater.vkey("0.99.99")


def make_feed(tmp_path, version="9.0.0", tamper=False, key=None, fname="x.zip"):
    key = key or Ed25519PrivateKey.generate()
    pub = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("xmusic/__init__.py", f'__version__ = "{version}"\n')
        z.writestr("requirements.txt", "")
    data = buf.getvalue()
    feed = tmp_path / "feed"
    feed.mkdir(exist_ok=True)
    (feed / fname).write_bytes(data + (b"!" if tamper else b""))
    man = json.dumps({"version": version, "file": fname, "size": len(data),
                      "sha256": hashlib.sha256(data).hexdigest()}).encode()
    (feed / "latest.json").write_bytes(man)
    (feed / "latest.json.sig").write_text(key.sign(man).hex())
    return feed, pub


def test_manifest_signature_is_enforced(tmp_path):
    feed, pub = make_feed(tmp_path)
    raw = (feed / "latest.json").read_bytes()
    assert updater.verify_manifest(raw, (feed / "latest.json.sig").read_text(), pub)["version"] == "9.0.0"
    with pytest.raises(Exception):
        updater.verify_manifest(raw.replace(b"9.0.0", b"9.0.1"), (feed / "latest.json.sig").read_text(), pub)
    other = Ed25519PrivateKey.generate().public_key().public_bytes(serialization.Encoding.Raw,
                                                                   serialization.PublicFormat.Raw).hex()
    with pytest.raises(Exception):
        updater.verify_manifest(raw, (feed / "latest.json.sig").read_text(), other)


def installed(tmp_path, feed, pub, monkeypatch):
    root = tmp_path / "home"
    (root / "versions" / "0.1.0").mkdir(parents=True)
    (root / "launcher.pyw").write_text("")
    (root / "current.json").write_text(json.dumps({"version": "0.1.0", "pending": False}))
    monkeypatch.setattr(updater, "install_root", lambda: root)
    monkeypatch.setattr(updater.Updater, "_config", staticmethod(lambda: {"feed": str(feed), "publicKey": pub}))
    monkeypatch.setattr(updater.subprocess, "Popen", lambda *a, **k: None)  # no real restart
    monkeypatch.setattr(updater.time, "sleep", lambda s: None)
    return root


def test_update_installs_and_marks_pending(tmp_path, monkeypatch):
    feed, pub = make_feed(tmp_path)
    root = installed(tmp_path, feed, pub, monkeypatch)
    u = updater.Updater()
    assert u.check()["state"] == "available"
    quit_called = []
    u._install(dict(u.latest), lambda: quit_called.append(1))
    assert (root / "versions" / "9.0.0" / "xmusic" / "__init__.py").is_file()
    cur = json.loads((root / "current.json").read_text())
    assert cur == {"version": "9.0.0", "previous": "0.1.0", "pending": True, "tries": 0}
    assert quit_called


def test_tampered_archive_is_refused(tmp_path, monkeypatch):
    feed, pub = make_feed(tmp_path, tamper=True)
    root = installed(tmp_path, feed, pub, monkeypatch)
    u = updater.Updater()
    u.check()
    u._install(dict(u.latest), lambda: None)
    assert ("повреждён" in u.error or "damaged" in u.error)
    assert json.loads((root / "current.json").read_text())["version"] == "0.1.0"


def test_install_refreshes_stale_manifest_when_server_pruned_old_zip(tmp_path, monkeypatch):
    key = Ed25519PrivateKey.generate()
    feed, pub = make_feed(tmp_path, version="9.0.0", key=key, fname="x-9.0.0.zip")
    root = installed(tmp_path, feed, pub, monkeypatch)
    u = updater.Updater()
    assert u.check()["version"] == "9.0.0"

    make_feed(tmp_path, version="9.1.0", key=key, fname="x-9.1.0.zip")
    (feed / "x-9.0.0.zip").unlink()

    quit_called = []
    u._install(dict(u.latest), lambda: quit_called.append(1))
    assert u.error == ""
    assert (root / "versions" / "9.1.0" / "xmusic" / "__init__.py").is_file()
    assert json.loads((root / "current.json").read_text())["version"] == "9.1.0"
    assert quit_called


def test_dev_checkout_never_updates():
    assert updater.Updater().state == "dev"


def test_runtime_layout_and_integration_preserve_uninstaller(tmp_path, monkeypatch):
    from xmusic import integration

    root = tmp_path / "D_xMusic"
    (root / "runtime").mkdir(parents=True)
    gui = root / "runtime" / "xMusic.exe"
    py = root / "runtime" / "python.exe"
    gui.write_bytes(b"")
    py.write_bytes(b"")
    uninst = root / "Uninstall xMusic.exe"
    uninst.write_bytes(b"")
    (root / "launcher.pyw").write_text("", encoding="utf-8")
    (root / "versions" / "0.3.0" / "xmusic").mkdir(parents=True)

    assert updater._python_exe(root) == py
    assert updater._pythonw_exe(root) == gui
    assert integration.runtime_gui_exe(root) == gui

    monkeypatch.setenv("APPDATA", str(tmp_path / "roaming"))
    monkeypatch.setattr(integration, "install_root", lambda: root)
    shortcuts = []
    monkeypatch.setattr(integration, "_shortcut", lambda *a: shortcuts.append(a))

    reg_written = {}

    class FakeKey:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    monkeypatch.setattr(integration.winreg, "CreateKey", lambda *a: FakeKey())
    monkeypatch.setattr(integration.winreg, "SetValueEx", lambda _k, name, _r, _t, val: reg_written.__setitem__(name, val))

    integration.ensure_registered()

    assert not (root / "uninstall.cmd").exists()
    assert reg_written["UninstallString"] == f'"{uninst}" --uninstall'
    assert reg_written["QuietUninstallString"] == f'"{uninst}" --uninstall --quiet'
    assert reg_written["InstallLocation"] == str(root)
    assert len(shortcuts) == 1 and shortcuts[0][1] == gui


def test_whats_new_follows_the_interface_language(monkeypatch):
    from xmusic import i18n
    from xmusic.updater import Updater

    u = Updater()
    u.latest = {"version": "9.9.9", "notes": "Выбор языка", "notes_en": "Language choice"}
    monkeypatch.setattr(i18n, "LANG", "ru")
    assert u.public()["notes"] == "Выбор языка"
    monkeypatch.setattr(i18n, "LANG", "en")
    assert u.public()["notes"] == "Language choice"
    u.latest = {"version": "9.9.9", "notes": "Только по-русски"}  # an English UI never shows the Russian text
    assert u.public()["notes"] == ""
