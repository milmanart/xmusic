import winreg

from xmusic import app
from xmusic.settings import Settings


def test_system_dark_reads_windows_apps_use_light_theme(monkeypatch):
    state = {"val": 0}

    class FakeKey:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    monkeypatch.setattr(winreg, "OpenKey", lambda *_a: FakeKey())
    monkeypatch.setattr(winreg, "QueryValueEx", lambda _k, name: (state["val"], 4) if name == "AppsUseLightTheme" else (1, 4))

    assert app.system_dark(max_age=0) is True
    state["val"] = 1
    assert app.system_dark(max_age=0) is False


def test_app_dark_respects_system_light_and_dark(monkeypatch):
    fake = app.App.__new__(app.App)
    fake.settings = Settings(theme="system")

    monkeypatch.setattr(app, "system_dark", lambda: True)
    assert fake._dark() is True
    monkeypatch.setattr(app, "system_dark", lambda: False)
    assert fake._dark() is False

    fake.settings.theme = "dark"
    assert fake._dark() is True
    fake.settings.theme = "light"
    assert fake._dark() is False
