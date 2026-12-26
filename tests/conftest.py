"""Every test runs with its own %APPDATA%.

A `Settings.update()` saves the whole object to `config_dir()/settings.json`; without this, a test that builds a
`Settings(connect_url=<local test broker>)` rewrites the owner's real config and the PC stops finding the account's
devices (it happened: the port in `%APPDATA%\\xMusic\\settings.json` changed on every run).
"""
import pytest


@pytest.fixture(autouse=True)
def _isolated_appdata(tmp_path, monkeypatch):
    monkeypatch.setenv("APPDATA", str(tmp_path / "appdata"))
