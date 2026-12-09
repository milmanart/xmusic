"""Regression tests for the December 2026 update-safety fixes (review items 15-17, 19-20).

Every test builds a throw-away install under ``tmp_path``: ``launcher.pyw``, ``current.json``,
``runtime/Lib/site-packages`` and ``versions/<v>/xmusic``. No network, no real pip, no GUI.
"""
import hashlib
import importlib.machinery
import importlib.util
import io
import json
import sys
import time
import zipfile
from pathlib import Path
from types import SimpleNamespace

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from xmusic import updater

LAUNCHER = Path(__file__).resolve().parent.parent / "tools" / "launcher.pyw"


# -- fixtures ---------------------------------------------------------------------------------------------------------
def make_feed(tmp_path, version="9.0.0", files=None, fname="x.zip"):
    """A local signed feed. ``files`` overrides the default (empty) requirements.txt and adds anything else."""
    key = Ed25519PrivateKey.generate()
    pub = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()
    entries = {"xmusic/__init__.py": f'__version__ = "{version}"\n', "requirements.txt": ""}
    entries.update(files or {})
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        for name, content in entries.items():
            z.writestr(name, content)
    data = buf.getvalue()
    feed = tmp_path / "feed"
    feed.mkdir(exist_ok=True)
    (feed / fname).write_bytes(data)
    man = json.dumps({"version": version, "file": fname, "size": len(data),
                      "sha256": hashlib.sha256(data).hexdigest()}).encode()
    (feed / "latest.json").write_bytes(man)
    (feed / "latest.json.sig").write_text(key.sign(man).hex())
    return feed, pub


def make_root(tmp_path, versions=("0.1.0",), current=None, launcher="OLD LAUNCHER\n"):
    root = tmp_path / "home"
    for v in versions:
        (root / "versions" / v / "xmusic").mkdir(parents=True)
        (root / "versions" / v / "xmusic" / "__init__.py").write_text(f'__version__ = "{v}"\n', encoding="utf-8")
    (root / "launcher.pyw").write_text(launcher, encoding="utf-8")
    if current is not None:
        (root / "current.json").write_text(json.dumps(current), encoding="utf-8")
    return root


def wire_updates(root, feed, pub, monkeypatch):
    monkeypatch.setattr(updater, "install_root", lambda: root)
    monkeypatch.setattr(updater.Updater, "_config",
                        staticmethod(lambda: {"feed": str(feed), "publicKey": pub}))
    monkeypatch.setattr(updater.subprocess, "Popen", lambda *a, **k: None)  # never restart for real
    monkeypatch.setattr(updater.time, "sleep", lambda s: None)


def load_launcher():
    """Import tools/launcher.pyw without starting the app (its run part is under ``if __name__ == '__main__'``)."""
    loader = importlib.machinery.SourceFileLoader("launcher_under_test", str(LAUNCHER))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


def launcher_for(root, monkeypatch):
    mod = load_launcher()
    monkeypatch.setattr(mod, "ROOT", root)
    monkeypatch.setattr(mod, "CUR", root / "current.json")
    return mod


def read_current(root):
    return json.loads((root / "current.json").read_text(encoding="utf-8"))


# -- 15: current.json is written atomically and the launcher survives a corrupt one -------------------------------
def test_corrupt_current_json_falls_back_to_newest_version(tmp_path, monkeypatch):
    root = make_root(tmp_path, versions=("1.0.0", "2.0.0"))
    # A newer folder that is not a version (dot-dir) and a version folder without the package must be ignored.
    (root / "versions" / ".9.9.9.tmp" / "xmusic").mkdir(parents=True)
    (root / "versions" / ".9.9.9.tmp" / "xmusic" / "__init__.py").write_text("", encoding="utf-8")
    (root / "versions" / "3.0.0").mkdir()
    (root / "current.json").write_text('{"version": "2.0.0"', encoding="utf-8")  # cut in half by a power loss

    mod = launcher_for(root, monkeypatch)
    assert mod.pick() == "2.0.0"

    cur = read_current(root)  # rewritten, so the next launch does not need the fallback
    assert cur["version"] == "2.0.0" and cur["pending"] is False
    assert not list(root.glob(".current.json.*.tmp"))


def test_missing_current_json_falls_back_to_newest_version(tmp_path, monkeypatch):
    root = make_root(tmp_path, versions=("0.9.0", "1.0.0", "0.10.0"))  # no current.json at all

    mod = launcher_for(root, monkeypatch)
    assert mod.pick() == "1.0.0"  # compared numerically, 1.0.0 > 0.10.0 > 0.9.0


def test_install_writes_current_json_atomically(tmp_path, monkeypatch):
    feed, pub = make_feed(tmp_path, version="9.1.0")
    root = make_root(tmp_path, current={"version": "0.1.0", "pending": False})
    wire_updates(root, feed, pub, monkeypatch)
    replaced = []
    real_replace = updater.os.replace

    def record_replace(src, dst):
        replaced.append((Path(src), Path(dst)))
        real_replace(src, dst)

    monkeypatch.setattr(updater.os, "replace", record_replace)

    u = updater.Updater()
    assert u.check()["state"] == "available"
    u._install(dict(u.latest), lambda: None)

    assert u.error == ""
    assert read_current(root) == {"version": "9.1.0", "previous": "0.1.0", "pending": True, "tries": 0}
    swaps = [src for src, dst in replaced if dst == root / "current.json"]
    assert swaps and swaps[0].name.endswith(".tmp")  # swapped in, never truncated in place
    assert not swaps[0].exists()
    assert not list(root.glob(".current.json.*.tmp"))


def test_install_survives_a_corrupt_current_json(tmp_path, monkeypatch):
    feed, pub = make_feed(tmp_path, version="9.1.0")
    root = make_root(tmp_path)
    (root / "current.json").write_text("{broken", encoding="utf-8")
    wire_updates(root, feed, pub, monkeypatch)
    monkeypatch.setattr(updater, "__version__", "0.1.0")  # the version that is running and being replaced

    u = updater.Updater()
    u.check()
    u._install(dict(u.latest), lambda: None)

    assert u.error == ""
    assert read_current(root)["version"] == "9.1.0"
    assert read_current(root)["previous"] == "0.1.0"  # a rollback stays possible


# -- 16: only real failed starts count, and the running version is never deleted -------------------------------------
def test_quick_double_launch_counts_one_try_then_rolls_back_after_three_real_starts(tmp_path, monkeypatch):
    root = make_root(tmp_path, versions=("1.0.0", "2.0.0"))
    (root / "current.json").write_text(json.dumps(
        {"version": "2.0.0", "previous": "1.0.0", "pending": True, "tries": 0}), encoding="utf-8")
    mod = launcher_for(root, monkeypatch)

    assert mod.pick() == "2.0.0"
    cur = read_current(root)
    assert cur["tries"] == 1 and cur["started_at"] > 0

    assert mod.pick() == "2.0.0"  # double-click a second later: the same attempt
    assert read_current(root)["tries"] == 1

    for expected_tries, expected_version in ((2, "2.0.0"), (3, "1.0.0")):
        cur = read_current(root)
        cur["started_at"] = time.time() - 200  # the previous start really failed long ago
        (root / "current.json").write_text(json.dumps(cur), encoding="utf-8")
        assert mod.pick() == expected_version
        assert read_current(root)["tries"] in (expected_tries, 0)

    cur = read_current(root)
    assert cur["version"] == "1.0.0" and cur["pending"] is False
    assert cur["rolledBackFrom"] == "2.0.0"


def test_version_deps_come_first_on_sys_path(tmp_path):
    """xmusic/__main__.py must put <versions>/<v>/deps at sys.path[0], before .app is imported."""
    version = tmp_path / "root" / "versions" / "9.0.0"
    (version / "xmusic").mkdir(parents=True)
    (version / "deps").mkdir()
    src = Path(updater.__file__).resolve().parent / "__main__.py"
    ns = {"__name__": "xmusic.__main__", "__file__": str(version / "xmusic" / "__main__.py")}
    before = list(sys.path)
    try:
        exec(compile(src.read_text(encoding="utf-8"), ns["__file__"], "exec"), ns)
        assert sys.path[0] == str(version / "deps")
    finally:
        sys.path[:] = before


def test_confirm_started_keeps_the_running_version(tmp_path, monkeypatch):
    root = make_root(tmp_path, versions=("0.1.0", "0.5.0", "0.2.0"))
    # The launcher already rolled back to 0.1.0 while 0.5.0 is the version actually running: its folder must stay.
    (root / "current.json").write_text(json.dumps(
        {"version": "0.1.0", "previous": "0.5.0", "pending": False, "tries": 3}), encoding="utf-8")
    (root / "versions" / ".0.9.0.tmp" / "xmusic").mkdir(parents=True)
    monkeypatch.setattr(updater, "install_root", lambda: root)
    monkeypatch.setattr(updater, "__version__", "0.5.0")

    updater.confirm_started()

    assert (root / "versions" / "0.5.0" / "xmusic" / "__init__.py").is_file()
    assert (root / "versions" / "0.1.0").is_dir()
    assert not (root / "versions" / "0.2.0").exists()
    assert not (root / "versions" / ".0.9.0.tmp").exists()


def test_confirm_started_marks_the_new_version_and_cleans_tmp(tmp_path, monkeypatch):
    root = make_root(tmp_path, versions=("0.1.0", "0.5.0"))
    (root / "current.json").write_text(json.dumps(
        {"version": "0.5.0", "previous": "0.1.0", "pending": True, "tries": 2, "started_at": time.time()}),
        encoding="utf-8")
    (root / "versions" / ".0.6.0.tmp").mkdir()
    monkeypatch.setattr(updater, "install_root", lambda: root)
    monkeypatch.setattr(updater, "__version__", "0.5.0")

    updater.confirm_started()

    cur = read_current(root)
    assert cur["pending"] is False and cur["tries"] == 0
    assert not (root / "versions" / ".0.6.0.tmp").exists()
    assert not list(root.glob(".current.json.*.tmp"))


# -- 17: dependencies are pinned, versioned and installed only after the change -------------------------------------
LOCK = ("numpy==2.1.0 \\\n    --hash=sha256:" + "a" * 64 + "\n"
        "av==13.0.0 \\\n    --hash=sha256:" + "b" * 64 + "\n")


def fake_pip(monkeypatch, calls):
    """Record every pip call and the temporary -r file it was pointed at (the file is deleted afterwards)."""

    def run(argv, **_kwargs):
        req = Path(argv[argv.index("-r") + 1])
        calls.append((argv, req.read_text(encoding="utf-8")))
        return SimpleNamespace(returncode=0, stderr="")

    monkeypatch.setattr(updater.subprocess, "run", run)


def add_installed_dist(root, name, version):
    dist = root / "runtime" / "Lib" / "site-packages" / f"{name}-{version}.dist-info"
    dist.mkdir(parents=True)
    (dist / "METADATA").write_text(f"Metadata-Version: 2.1\nName: {name}\nVersion: {version}\n", encoding="utf-8")


def test_pip_targets_the_version_deps_and_only_changed_pins(tmp_path, monkeypatch):
    feed, pub = make_feed(tmp_path, version="9.1.0", files={"requirements.lock": LOCK})
    root = make_root(tmp_path)
    add_installed_dist(root, "numpy", "2.1.0")  # the base runtime already has this exact pin
    wire_updates(root, feed, pub, monkeypatch)
    calls = []
    fake_pip(monkeypatch, calls)

    u = updater.Updater()
    u.check()
    u._install(dict(u.latest), lambda: None)

    assert u.error == ""
    assert len(calls) == 1
    argv, text = calls[0]
    assert argv[0] == str(updater._python_exe(root))  # the base runtime's interpreter, not the running one
    assert argv[argv.index("--target") + 1] == str(root / "versions" / ".9.1.0.tmp" / "deps")
    assert {"--no-deps", "--require-hashes", "--only-binary=:all:"} <= set(argv)
    assert "numpy==2.1.0" not in text and "av==13.0.0" in text and "--hash=sha256:" + "b" * 64 in text
    assert not Path(argv[argv.index("-r") + 1]).exists()  # nothing stray left behind
    assert (root / "versions" / "9.1.0" / "xmusic" / "__init__.py").is_file()


def test_pip_is_skipped_when_every_pin_matches_the_runtime(tmp_path, monkeypatch):
    lock = "numpy==2.1.0 \\\n    --hash=sha256:" + "a" * 64 + "\n"
    feed, pub = make_feed(tmp_path, version="9.1.0", files={"requirements.lock": lock})
    root = make_root(tmp_path)
    add_installed_dist(root, "numpy", "2.1.0")
    wire_updates(root, feed, pub, monkeypatch)
    calls = []
    fake_pip(monkeypatch, calls)

    u = updater.Updater()
    u.check()
    u._install(dict(u.latest), lambda: None)

    assert u.error == "" and calls == []
    assert (root / "versions" / "9.1.0" / "xmusic" / "__init__.py").is_file()


def test_sdist_only_pin_is_retried_without_only_binary(tmp_path, monkeypatch):
    """proxy_tools has no wheel on PyPI; the hash still protects it, so the second pip call drops --only-binary."""
    lock = "proxy_tools==0.1.0 \\\n    --hash=sha256:" + "c" * 64 + "\n"
    feed, pub = make_feed(tmp_path, version="9.1.0", files={"requirements.lock": lock})
    root = make_root(tmp_path)
    wire_updates(root, feed, pub, monkeypatch)
    calls = []

    def run(argv, **_kwargs):
        calls.append(argv)
        if len(calls) == 1:
            return SimpleNamespace(returncode=1, stderr="ERROR: no matching distribution (no wheel)")
        return SimpleNamespace(returncode=0, stderr="")

    monkeypatch.setattr(updater.subprocess, "run", run)

    u = updater.Updater()
    u.check()
    u._install(dict(u.latest), lambda: None)

    assert u.error == ""
    assert len(calls) == 2 and "--only-binary=:all:" in calls[0]
    assert "--require-hashes" in calls[1] and "--only-binary=:all:" not in calls[1]


def test_legacy_feed_without_lock_still_installs_into_the_runtime(tmp_path, monkeypatch):
    feed, pub = make_feed(tmp_path, version="9.2.0", files={"requirements.txt": "requests>=2\n"})
    root = make_root(tmp_path)
    wire_updates(root, feed, pub, monkeypatch)
    calls = []
    fake_pip(monkeypatch, calls)

    u = updater.Updater()
    u.check()
    u._install(dict(u.latest), lambda: None)

    assert u.error == ""
    assert len(calls) == 1
    argv = calls[0][0]
    assert "--target" not in argv
    assert str(root / "versions" / ".9.2.0.tmp" / "requirements.txt") in argv


# -- 19/20: shared verification, zip-slip and cleanup ---------------------------------------------------------------
def test_verify_and_extract_rejects_a_damaged_archive(tmp_path):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("xmusic/__init__.py", "")
    data = buf.getvalue()
    dest = tmp_path / "versions" / ".9.0.0.tmp"
    dest.mkdir(parents=True)
    man = {"size": len(data) + 1, "sha256": hashlib.sha256(data).hexdigest()}

    with pytest.raises(RuntimeError, match="повреждён"):
        updater.verify_and_extract(data, man, dest)
    assert not any(dest.iterdir())


def test_zip_slip_with_a_sibling_prefix_is_rejected(tmp_path):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("../.9.0.0.tmpx/evil.txt", "boom")
        z.writestr("xmusic/__init__.py", "")
    data = buf.getvalue()
    dest = tmp_path / "versions" / ".9.0.0.tmp"
    dest.mkdir(parents=True)
    man = {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()}

    # The old str.startswith() guard accepted this: "/versions/.9.0.0.tmpx" starts with "/versions/.9.0.0.tmp".
    with pytest.raises(RuntimeError, match="недопустимый путь"):
        updater.verify_and_extract(data, man, dest)
    assert not (tmp_path / "versions" / ".9.0.0.tmpx").exists()


def test_failed_install_removes_the_tmp_folder(tmp_path, monkeypatch):
    feed, pub = make_feed(tmp_path, version="9.0.0", files={"../.9.0.0.tmpx/evil.txt": "boom"})
    root = make_root(tmp_path)
    wire_updates(root, feed, pub, monkeypatch)

    u = updater.Updater()
    u.check()
    u._install(dict(u.latest), lambda: None)

    assert "недопустимый путь" in u.error
    assert not (root / "versions" / ".9.0.0.tmp").exists()
    assert not (root / "versions" / ".9.0.0.tmpx").exists()
    assert not (root / "versions" / "9.0.0").exists()


# -- launcher shipping and atomic replacement -----------------------------------------------------------------------
def test_install_replaces_the_launcher_atomically(tmp_path, monkeypatch):
    feed, pub = make_feed(tmp_path, version="9.3.0", files={"launcher.pyw": "NEW LAUNCHER\n"})
    root = make_root(tmp_path)
    wire_updates(root, feed, pub, monkeypatch)
    replaced = []
    real_replace = updater.os.replace

    def record_replace(src, dst):
        replaced.append((Path(src), Path(dst)))
        real_replace(src, dst)

    monkeypatch.setattr(updater.os, "replace", record_replace)

    u = updater.Updater()
    u.check()
    u._install(dict(u.latest), lambda: None)

    assert u.error == ""
    assert (root / "launcher.pyw").read_text(encoding="utf-8") == "NEW LAUNCHER\n"
    launcher_swaps = [c for c in replaced if c[1] == root / "launcher.pyw"]
    assert launcher_swaps and launcher_swaps[0][0].name.endswith(".tmp")
    assert not launcher_swaps[0][0].exists()
    assert not list(root.glob(".launcher.pyw.*.tmp"))


def test_confirm_started_ships_the_running_launcher(tmp_path, monkeypatch):
    root = make_root(tmp_path, versions=("0.5.0",))
    (root / "versions" / "0.5.0" / "launcher.pyw").write_text("NEW LAUNCHER\n", encoding="utf-8")
    (root / "current.json").write_text(json.dumps(
        {"version": "0.5.0", "previous": None, "pending": True, "tries": 1}), encoding="utf-8")
    monkeypatch.setattr(updater, "install_root", lambda: root)
    monkeypatch.setattr(updater, "__version__", "0.5.0")

    updater.confirm_started()

    assert (root / "launcher.pyw").read_text(encoding="utf-8") == "NEW LAUNCHER\n"
    assert read_current(root)["pending"] is False
    assert not list(root.glob(".launcher.pyw.*.tmp"))

    # Same content next time: no pointless rewrite of the stable launcher.
    swaps = []
    monkeypatch.setattr(updater, "_replace_file_atomic", lambda src, dst: swaps.append(dst))
    updater.confirm_started()
    assert swaps == []
