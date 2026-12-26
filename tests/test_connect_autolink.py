"""The Connect account auto-link after the YouTube Google login (no network)."""
import threading

import pytest

from xmusic.app import App
from xmusic.connect import google_signin


class FakeConnect:
    def __init__(self):
        self.linked = False
        self.tokens = []
        self.google_sub = None
        self.signed_out = 0

    def request_auth_challenge(self, op: str = "sign_in"):
        return {"challenge": f"ch-{op}"}

    def login_google_token(self, token, challenge=None):
        self.tokens.append(token)
        self.linked = True

    def note_google_sub(self, sub):
        self.google_sub = sub

    def sign_out(self):
        self.signed_out += 1
        self.linked = False
        self.tokens = []

    def status(self):
        return {"profile": {}}


class FakeProvider:
    def __init__(self):
        self.cookies = "init"

    def account_info(self):
        return {}

    def set_cookies(self, cookies):
        self.cookies = cookies


class FakeSession:
    def __init__(self):
        self.deleted = 0

    def delete(self):
        self.deleted += 1


class FakeAuth:
    def __init__(self):
        self.session = FakeSession()


class FakePlayer:
    def __init__(self):
        self.toasts = []

    def toast(self, text, kind="info"):
        self.toasts.append((text, kind))


class FakeWindow:
    def __init__(self, current_url="https://music.youtube.com/"):
        self.urls = []
        self.current_url = current_url

    def load_url(self, url):
        self.urls.append(url)

    def get_current_url(self):
        return self.current_url


@pytest.fixture
def app(monkeypatch):
    a = object.__new__(App)  # no audio, no webview: only the auto-link / sign-out methods are under test
    a.connect = FakeConnect()
    a.player = FakePlayer()
    a.provider = FakeProvider()
    a.auth = FakeAuth()
    a._connect_linking = False
    a._google_login = {}
    monkeypatch.setattr(google_signin, "client_id", lambda: "cid.apps.googleusercontent.com")
    monkeypatch.setattr(google_signin, "_claims", lambda tok: {"sub": "sub-1", "aud": "cid.apps.googleusercontent.com"})
    return a


def test_silent_link_uses_the_login_window(app, monkeypatch):
    prompts = []

    def sign_in(**kw):
        prompts.append((kw["prompt"], kw.get("flow")))
        assert kw["open_browser"]("https://accounts.google.com/o/oauth2/v2/auth?x=1") is True
        return "id-token"

    monkeypatch.setattr(google_signin, "sign_in", sign_in)
    window = FakeWindow()
    assert app._connect_auto_link(window, threading.Event()) == (True, "")
    assert prompts == [("none", "implicit")]
    assert app.connect.tokens == ["id-token"]
    assert app.connect.google_sub == "sub-1"
    assert window.urls and window.urls[0].startswith("https://accounts.google.com/")


def test_consent_once_after_interaction_required(app, monkeypatch):
    prompts = []

    def sign_in(**kw):
        prompts.append((kw["prompt"], kw.get("flow")))
        if kw["prompt"] == "none":
            raise google_signin.SignInError("interaction_required")
        return "id-token"

    monkeypatch.setattr(google_signin, "sign_in", sign_in)
    assert app._connect_auto_link(FakeWindow(), threading.Event()) == (True, "")
    assert prompts == [("none", "implicit"), ("consent", "implicit")]
    assert app.connect.tokens == ["id-token"]


def test_embedded_view_refusal_is_reported_for_the_browser_fallback(app, monkeypatch):
    def sign_in(**kw):
        raise google_signin.SignInError("disallowed_useragent")

    monkeypatch.setattr(google_signin, "sign_in", sign_in)
    assert app._connect_auto_link(FakeWindow(), threading.Event()) == (False, "disallowed_useragent")
    assert app.connect.tokens == []


def test_already_linked_same_identity_runs_no_new_login(app, monkeypatch):
    app.connect.linked = True
    app.connect.google_sub = "sub-1"
    calls = []

    def sign_in(**kw):
        calls.append(kw["prompt"])
        return "id-token"

    monkeypatch.setattr(google_signin, "sign_in", sign_in)
    assert app._connect_auto_link(FakeWindow(), threading.Event()) == (True, "")
    assert calls == ["none"]
    assert app.connect.tokens == [] and app.connect.signed_out == 0


def test_google_account_change_relinks(app, monkeypatch):
    app.connect.linked = True
    app.connect.google_sub = "old-sub"
    monkeypatch.setattr(google_signin, "_claims", lambda tok: {"sub": "new-sub"})
    monkeypatch.setattr(google_signin, "sign_in", lambda **kw: "new-token")
    assert app._connect_auto_link(FakeWindow(), threading.Event()) == (True, "")
    assert app.connect.signed_out == 0
    assert app.connect.tokens == ["new-token"]
    assert app.connect.google_sub == "new-sub"


def test_legacy_link_without_stored_sub_is_adopted(app, monkeypatch):
    app.connect.linked = True
    app.connect.google_sub = None
    monkeypatch.setattr(google_signin, "sign_in", lambda **kw: "id-token")
    assert app._connect_auto_link(FakeWindow(), threading.Event()) == (True, "")
    assert app.connect.tokens == [] and app.connect.google_sub == "sub-1"


def test_disallowed_useragent_url_aborts_immediately(app, monkeypatch):
    def sign_in(**kw):
        assert kw["cancel"].wait(2.0), "watcher did not abort on disallowed_useragent URL"
        raise google_signin.SignInError("cancelled")

    monkeypatch.setattr(google_signin, "sign_in", sign_in)
    win = FakeWindow("https://accounts.google.com/signin/rejected?error=disallowed_useragent")
    assert app._connect_auto_link(win, threading.Event()) == (False, "disallowed_useragent")
    assert app.connect.tokens == []


def test_sign_out_also_signs_out_connect(app):
    app.connect.linked = True
    app.sign_out()
    assert app.auth.session.deleted == 1
    assert app.provider.cookies is None
    assert app.connect.signed_out == 1
    assert app.player.toasts and app.player.toasts[-1][0] == "Вы вышли"
