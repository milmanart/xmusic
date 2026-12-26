"""Tests for xMusic-managed PhoeCord xmusic_only_presence lifecycle and cleanup."""
from __future__ import annotations

import json
import shutil
import sys
import tomllib
from pathlib import Path

import pytest

from xmusic import discord_rpc, phoecord, updater
from xmusic.settings import Settings


def _make_env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    local_app = tmp_path / "local"
    appdata = tmp_path / "roaming"
    local_app.mkdir()
    appdata.mkdir()
    exe = local_app / "PhoeCord" / "phoecord.exe"
    exe.parent.mkdir(parents=True)
    exe.write_bytes(b"fake-phoecord-exe")
    phc_data = appdata / "phoecord"
    phc_data.mkdir(parents=True)
    cfg = phc_data / "config.toml"
    cfg.write_text(
        'listen = "127.0.0.1:18463"\n'
        'plugins_off = ["other_plugin"]\n\n'
        "[plugins.no_track]\n"
        "enabled = true\n",
        encoding="utf-8",
    )
    (phc_data / "ca.pem").write_text("DO-NOT-TOUCH-CA", encoding="utf-8")

    monkeypatch.setenv("LOCALAPPDATA", str(local_app))
    monkeypatch.setenv("APPDATA", str(appdata))
    monkeypatch.setenv("PHOECORD_EXE", str(exe))
    monkeypatch.setenv("PHOECORD_DATA", str(phc_data))
    monkeypatch.setenv("PHOECORD_CONFIG", str(cfg))
    return local_app, appdata, exe, phc_data, cfg


def _fake_cli_recorder(phc_data: Path, cfg: Path, calls: list[list[str]]):
    def fake_run(exe: Path, args: list[str], *, timeout: float):
        calls.append(list(args))

        class Proc:
            returncode = 0
            stdout = ""
            stderr = ""

        if args[:1] == ["install"]:
            src = Path(args[1])
            dst = phc_data / "plugins" / phoecord.PLUGIN_ID
            if dst.exists():
                shutil.rmtree(dst)
            shutil.copytree(src, dst)
            return Proc()

        if args[:2] == ["plugins", "import"]:
            incoming = tomllib.loads(Path(args[2]).read_text(encoding="utf-8"))
            inc_tbl = incoming["plugins"][phoecord.PLUGIN_ID]
            cur = tomllib.loads(cfg.read_text(encoding="utf-8-sig")) if cfg.is_file() else {}
            plugins = cur.setdefault("plugins", {})
            tbl = plugins.setdefault(phoecord.PLUGIN_ID, {})
            tbl.update(inc_tbl)
            off = [x for x in cur.get("plugins_off", []) if x != phoecord.PLUGIN_ID]
            # Write clean TOML preserving unrelated sections.
            lines = [f'listen = "{cur.get("listen", "127.0.0.1:18463")}"']
            if off:
                off_s = ", ".join(f'"{x}"' for x in off)
                lines.append(f"plugins_off = [{off_s}]")
            lines.append("")
            for name, body in plugins.items():
                lines.append(f"[plugins.{name}]")
                for k, v in body.items():
                    if isinstance(v, bool):
                        lines.append(f"{k} = {'true' if v else 'false'}")
                    elif isinstance(v, list):
                        arr = ", ".join(f'"{x}"' for x in v)
                        lines.append(f"{k} = [{arr}]")
                    else:
                        lines.append(f'{k} = "{v}"')
                lines.append("")
            cfg.write_text("\n".join(lines), encoding="utf-8")
            return Proc()

        if args[:2] == ["remove", phoecord.PLUGIN_ID]:
            dst = phc_data / "plugins" / phoecord.PLUGIN_ID
            if dst.exists():
                shutil.rmtree(dst)
            # Deliberately simulate upstream skipping config cleanup on remove sometimes;
            # uninstall_cleanup must still verify and strip config.toml!
            return Proc()

        raise AssertionError(f"unexpected CLI call: {args}")

    return fake_run


def test_bundled_package_integrity_and_effective_client_id():
    hashes = phoecord.bundled_hashes()
    assert hashes["plugin.wasm"] == "ea87f22011c2357bd1785c4a22b63b037a8245dd2d97a62a709a9cabb989e0c5"
    assert (phoecord.PACKAGE_DIR / "plugin.wasm").stat().st_size == 70683
    assert phoecord.bundled_version() == "0.1.0"

    s = Settings()
    assert discord_rpc.effective_client_id(s) == discord_rpc.BUNDLED_APP_ID
    s.discord_client_id = "  123456789012345678  "
    assert discord_rpc.effective_client_id(s) == "123456789012345678"
    s.discord_client_id = "not-a-number"
    assert discord_rpc.effective_client_id(s) == ""
    s.discord_client_id = "0"
    assert discord_rpc.effective_client_id(s) == ""
    s.discord_client_id = str(1 << 64)
    assert discord_rpc.effective_client_id(s) == ""


def test_install_idempotent_sync_custom_id_and_disable(tmp_path, monkeypatch):
    _local_app, _appdata, _exe, phc_data, cfg = _make_env(tmp_path, monkeypatch)
    calls: list[list[str]] = []
    monkeypatch.setattr(phoecord, "_run_cli", _fake_cli_recorder(phc_data, cfg, calls))
    monkeypatch.setattr(phoecord, "_running_discord_kinds", lambda: set())

    s = Settings(discord_only_xmusic=True, discord_keep_custom_status=False)
    mgr = phoecord.PhoeCordPresenceManager(s)
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "configured"
    assert calls[0][0] == "install"
    assert calls[1][:2] == ["plugins", "import"]
    assert all(c[0] not in ("enable", "disable", "uninstall", "setup", "stop") for c in calls)

    parsed = tomllib.loads(cfg.read_text(encoding="utf-8"))
    tbl = parsed["plugins"][phoecord.PLUGIN_ID]
    assert tbl["enabled"] is True
    assert tbl["keep_custom_status"] is False
    assert tbl["allowed_app_ids"] == [discord_rpc.BUNDLED_APP_ID]

    # Idempotent no-op sync invokes zero subprocesses.
    count_before = len(calls)
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert len(calls) == count_before
    assert mgr.snapshot()["status"] == "configured"

    # Changing discord_client_id updates allowed_app_ids without reinstalling.
    s.discord_client_id = "987654321012345"
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert len(calls) == count_before + 1
    assert calls[-1][:2] == ["plugins", "import"]
    tbl = tomllib.loads(cfg.read_text(encoding="utf-8"))["plugins"][phoecord.PLUGIN_ID]
    assert tbl["allowed_app_ids"] == ["987654321012345"]

    # Toggling off disables via import and retains ownership receipt for uninstall.
    s.discord_only_xmusic = False
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "off"
    tbl = tomllib.loads(cfg.read_text(encoding="utf-8"))["plugins"][phoecord.PLUGIN_ID]
    assert tbl["enabled"] is False
    receipt = json.loads(phoecord.resolve_paths().receipt_path.read_text(encoding="utf-8"))
    assert receipt["state"] == "disabled"


def test_fresh_install_while_discord_running_requests_restart(tmp_path, monkeypatch):
    _local_app, _appdata, _exe, phc_data, cfg = _make_env(tmp_path, monkeypatch)
    calls: list[list[str]] = []
    monkeypatch.setattr(phoecord, "_run_cli", _fake_cli_recorder(phc_data, cfg, calls))
    monkeypatch.setattr(phoecord, "_running_discord_kinds", lambda: {"phoenix"})

    s = Settings(discord_only_xmusic=True)
    mgr = phoecord.PhoeCordPresenceManager(s)
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "restart_required"


def test_adopts_exact_manual_install_and_refuses_modified_plugin(tmp_path, monkeypatch):
    _local_app, _appdata, _exe, phc_data, cfg = _make_env(tmp_path, monkeypatch)
    dst = phc_data / "plugins" / phoecord.PLUGIN_ID
    shutil.copytree(phoecord.PACKAGE_DIR, dst)
    cfg.write_text(
        cfg.read_text(encoding="utf-8")
        + f"\n[plugins.{phoecord.PLUGIN_ID}]\nenabled = true\nkeep_custom_status = false\n"
        + f'allowed_app_ids = ["{discord_rpc.BUNDLED_APP_ID}"]\ndebug_log = false\n',
        encoding="utf-8",
    )
    calls: list[list[str]] = []
    monkeypatch.setattr(phoecord, "_run_cli", _fake_cli_recorder(phc_data, cfg, calls))
    monkeypatch.setattr(Settings, "save", lambda self: None)

    s = Settings(discord_only_xmusic=False, discord_keep_custom_status=True)
    mgr = phoecord.PhoeCordPresenceManager(s)
    mgr.reconcile_startup()
    assert mgr.wait_idle()
    assert s.discord_only_xmusic is True
    assert s.discord_keep_custom_status is False
    assert mgr.snapshot()["status"] == "configured"
    assert calls == []
    receipt = json.loads(phoecord.resolve_paths().receipt_path.read_text(encoding="utf-8"))
    assert receipt["origin"] == "adopted"

    # Now test conflict when an unrecognized copy exists without receipt.
    phoecord.resolve_paths().receipt_path.unlink()
    (dst / "plugin.wasm").write_bytes(b"tampered")
    s2 = Settings(discord_only_xmusic=True)
    mgr2 = phoecord.PhoeCordPresenceManager(s2)
    mgr2.sync(explicit=True)
    assert mgr2.wait_idle()
    assert mgr2.snapshot()["status"] == "conflict"
    assert (dst / "plugin.wasm").read_bytes() == b"tampered"


def test_missing_phoecord_exe_reports_missing(tmp_path, monkeypatch):
    _local_app, _appdata, exe, _phc_data, _cfg = _make_env(tmp_path, monkeypatch)
    exe.unlink()
    s = Settings(discord_only_xmusic=True)
    mgr = phoecord.PhoeCordPresenceManager(s)
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "missing"


def test_strip_plugin_from_toml_surgical_and_preserves_other_data():
    raw = (
        '# header comment\n'
        'listen = "127.0.0.1:18463"\n'
        'plugins_off = [\n'
        '    "alpha",\n'
        '    "xmusic_only_presence", # note\n'
        '    "beta",\n'
        ']\n\n'
        '[plugins.no_track]\n'
        'enabled = true\n\n'
        '[plugins.xmusic_only_presence]\n'
        'enabled = true\n'
        'allowed_app_ids = ["1576693200893120772"]\n'
        'keep_custom_status = false\n'
        'debug_log = false\n\n'
        '[plugins.xmusic_only_presence.extra]\n'
        'foo = "bar"\n\n'
        '[plugins.other]\n'
        'enabled = false\n'
    )
    cleaned = phoecord.strip_plugin_from_toml(raw)
    parsed = tomllib.loads(cleaned)
    assert parsed["plugins_off"] == ["alpha", "beta"]
    assert parsed["plugins"] == {"no_track": {"enabled": True}, "other": {"enabled": False}}
    assert "# header comment" in cleaned
    assert "xmusic_only_presence" not in cleaned


def test_uninstall_cleanup_cleans_dir_config_and_is_idempotent(tmp_path, monkeypatch):
    _local_app, _appdata, _exe, phc_data, cfg = _make_env(tmp_path, monkeypatch)
    calls: list[list[str]] = []
    monkeypatch.setattr(phoecord, "_run_cli", _fake_cli_recorder(phc_data, cfg, calls))

    s = Settings(discord_only_xmusic=True)
    mgr = phoecord.PhoeCordPresenceManager(s)
    mgr.sync(explicit=True)
    assert mgr.wait_idle()

    # Add plugin to plugins_off too so cleanup must strip both table and array entry.
    cfg.write_text(
        cfg.read_text(encoding="utf-8").replace(
            'plugins_off = ["other_plugin"]',
            'plugins_off = ["other_plugin", "xmusic_only_presence"]',
        ),
        encoding="utf-8",
    )

    ok, reason = phoecord.uninstall_cleanup()
    assert (ok, reason) == (True, "removed")
    assert not (phc_data / "plugins" / phoecord.PLUGIN_ID).exists()
    assert not phoecord.resolve_paths().receipt_path.exists()
    assert (phc_data / "ca.pem").read_text(encoding="utf-8") == "DO-NOT-TOUCH-CA"
    parsed = tomllib.loads(cfg.read_text(encoding="utf-8"))
    assert phoecord.PLUGIN_ID not in parsed.get("plugins", {})
    assert parsed["plugins"]["no_track"]["enabled"] is True
    assert parsed["plugins_off"] == ["other_plugin"]

    # Repeated uninstall is a clean no-op.
    ok2, reason2 = phoecord.uninstall_cleanup()
    assert (ok2, reason2) == (True, "nothing_to_clean")


def test_confirm_started_promotes_uninstaller(tmp_path, monkeypatch):
    root = tmp_path / "install"
    ver_dir = root / "versions" / updater.__version__
    ver_dir.mkdir(parents=True)
    (root / "current.json").write_text(
        json.dumps({"version": updater.__version__, "previous": None, "pending": True, "tries": 1}),
        encoding="utf-8",
    )
    old_unin = root / "Uninstall xMusic.exe"
    old_unin.write_bytes(b"old-uninstaller")
    new_unin = ver_dir / "Uninstall xMusic.exe"
    new_unin.write_bytes(b"new-uninstaller-XMUNIN01")

    monkeypatch.setattr(updater, "install_root", lambda: root)
    updater.confirm_started()
    assert old_unin.read_bytes() == b"new-uninstaller-XMUNIN01"


def test_utf8_bom_config_toml_supported_for_sync_and_cleanup(tmp_path, monkeypatch):
    _local_app, _appdata, _exe, phc_data, cfg = _make_env(tmp_path, monkeypatch)
    base_toml = (
        'listen = "127.0.0.1:18463"\n'
        'plugins_off = ["other_plugin"]\n\n'
        "[plugins.no_track]\n"
        "enabled = true\n"
    )
    cfg.write_bytes(b"\xef\xbb\xbf" + base_toml.encode("utf-8"))
    calls: list[list[str]] = []
    monkeypatch.setattr(phoecord, "_run_cli", _fake_cli_recorder(phc_data, cfg, calls))
    monkeypatch.setattr(phoecord, "_running_discord_kinds", lambda: set())

    s = Settings(discord_only_xmusic=True)
    mgr = phoecord.PhoeCordPresenceManager(s)
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "configured"

    # Direct strip_plugin_from_toml call with leading UTF-8 BOM.
    bom_cleaned = phoecord.strip_plugin_from_toml(
        "\ufeff[plugins.xmusic_only_presence]\nenabled = true\n\n[plugins.no_track]\nenabled = true\n"
    )
    assert not bom_cleaned.startswith("\ufeff")
    parsed_direct = tomllib.loads(bom_cleaned)
    assert phoecord.PLUGIN_ID not in parsed_direct.get("plugins", {})
    assert parsed_direct["plugins"]["no_track"]["enabled"] is True

    # Uninstall cleanup on BOM-prefixed config.toml.
    cfg.write_bytes(
        b"\xef\xbb\xbf"
        + (
            base_toml
            + f"\n[plugins.{phoecord.PLUGIN_ID}]\n"
            + "enabled = true\n"
            + f'allowed_app_ids = ["{discord_rpc.BUNDLED_APP_ID}"]\n'
            + "keep_custom_status = true\n"
        ).encode("utf-8")
    )
    ok, reason = phoecord.uninstall_cleanup()
    assert (ok, reason) == (True, "removed")
    raw_after = cfg.read_bytes()
    assert not raw_after.startswith(b"\xef\xbb\xbf")
    parsed = tomllib.loads(raw_after.decode("utf-8"))
    assert phoecord.PLUGIN_ID not in parsed.get("plugins", {})
    assert parsed["plugins"]["no_track"]["enabled"] is True


def test_reenabling_while_discord_running_requests_restart(tmp_path, monkeypatch):
    _local_app, _appdata, _exe, phc_data, cfg = _make_env(tmp_path, monkeypatch)
    calls: list[list[str]] = []
    running = {"kinds": set()}
    monkeypatch.setattr(phoecord, "_run_cli", _fake_cli_recorder(phc_data, cfg, calls))
    monkeypatch.setattr(phoecord, "_running_discord_kinds", lambda: set(running["kinds"]))

    s = Settings(discord_only_xmusic=True)
    mgr = phoecord.PhoeCordPresenceManager(s)
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "configured"

    # Disable while Discord is not running.
    s.discord_only_xmusic = False
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "off"

    # Start Discord Phoenix and re-enable: must report restart_required.
    running["kinds"] = {"phoenix"}
    s.discord_only_xmusic = True
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "restart_required"

    # Changing keep_custom_status while Phoenix is running also requests restart.
    s.discord_keep_custom_status = False
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "restart_required"

    # Classic Electron Discord running without Phoenix reports classic_discord.
    running["kinds"] = {"classic"}
    mgr.sync(explicit=True)
    assert mgr.wait_idle()
    assert mgr.snapshot()["status"] == "classic_discord"


def test_missing_enabled_key_is_not_treated_as_enabled():
    cfg = {
        "plugins": {
            phoecord.PLUGIN_ID: {
                "allowed_app_ids": [discord_rpc.BUNDLED_APP_ID],
                "keep_custom_status": True,
            }
        }
    }
    enabled, keep_custom, ids, in_off = phoecord._extract_plugin_state(cfg)
    assert enabled is False
    assert keep_custom is True
    assert ids == [discord_rpc.BUNDLED_APP_ID]
    assert in_off is False
