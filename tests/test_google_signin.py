"""Desktop Sign in with Google: browser round trip on 127.0.0.1, state and nonce checks (no real Google)."""
import base64
import json
import threading
import urllib.parse
import urllib.request

import pytest

from xmusic.connect import google_signin as G

CID = "123-test.apps.googleusercontent.com"


def _jwt(claims: dict) -> str:
    enc = lambda d: base64.urlsafe_b64encode(json.dumps(d).encode()).rstrip(b"=").decode()
    return f"{enc({'alg': 'RS256', 'kid': 'k'})}.{enc(claims)}.c2ln"


@pytest.fixture(autouse=True)
def config(tmp_path, monkeypatch):
    cfg = tmp_path / "google_oauth.json"
    cfg.write_text(json.dumps({"web_client_id": CID, "ports": [0]}), encoding="utf-8")
    monkeypatch.setattr(G, "CONFIG", cfg)


def _browser(make_body):
    """A stand-in for the system browser (implicit flow): reads the auth URL, then posts what Google's page would."""
    def open_browser(url):
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(url).query))
        assert q["client_id"] == CID and q["response_type"] == "id_token" and q["scope"] == "openid email profile"
        redirect = q["redirect_uri"]
        assert redirect.startswith("http://127.0.0.1:")

        def go():
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            page = opener.open(redirect).read().decode()
            assert "/done" in page
            body = json.dumps(make_body(q)).encode()
            opener.open(urllib.request.Request(redirect + "done", data=body,
                                               headers={"Content-Type": "application/json"}))
        threading.Thread(target=go, daemon=True).start()
        return True
    return open_browser


def _browser_code(monkeypatch, make_token, seen=None):
    """A stand-in for the system browser (code + PKCE flow) plus a mocked token endpoint."""
    def open_browser(url):
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(url).query))
        assert q["client_id"] == CID and q["response_type"] == "code" and q["scope"] == "openid email profile"
        assert q["code_challenge_method"] == "S256" and q["code_challenge"]
        if seen is not None:
            seen.update(q)
        redirect = q["redirect_uri"]
        assert redirect.startswith("http://127.0.0.1:")

        def go():
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            code = "test-code"
            opener.open(f"{redirect}?code={code}&state={urllib.parse.quote(q['state'])}").read()
        threading.Thread(target=go, daemon=True).start()
        return True

    def fake_exchange(code, verifier, redirect_uri, timeout=15.0):
        import hashlib as _hl
        import base64 as _b64
        expect = _b64.urlsafe_b64encode(_hl.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
        assert code == "test-code" and expect == seen.get("code_challenge")
        return {"id_token": make_token(seen)}

    monkeypatch.setattr(G, "_exchange_code", fake_exchange)
    return open_browser


def test_round_trip_returns_the_token():
    tok = {}

    def body(q):
        tok["t"] = _jwt({"aud": CID, "nonce": q["nonce"], "sub": "1"})
        return {"id_token": tok["t"], "state": q["state"]}

    assert G.sign_in(timeout=10, open_browser=_browser(body)) == tok["t"]


def test_prompt_and_login_hint_are_sent():
    def body(q):
        assert q["prompt"] == "none"
        assert q["login_hint"] == "a@b.c"
        return {"id_token": _jwt({"aud": CID, "nonce": q["nonce"]}), "state": q["state"]}

    assert G.sign_in(timeout=10, open_browser=_browser(body), prompt="none", login_hint="a@b.c",
                     flow="implicit")


def test_answer_with_another_state_is_ignored():
    with pytest.raises(G.SignInError):
        G.sign_in(timeout=2, open_browser=_browser(lambda q: {"id_token": _jwt({"aud": CID, "nonce": q["nonce"]}),
                                                              "state": "forged"}), flow="implicit")


def test_token_minted_for_another_request_is_refused():
    with pytest.raises(G.SignInError, match="not for this request"):
        G.sign_in(timeout=10, open_browser=_browser(lambda q: {"id_token": _jwt({"aud": CID, "nonce": "other"}),
                                                               "state": q["state"]}), flow="implicit")


def test_code_flow_returns_the_token(monkeypatch):
    seen = {}

    def make_token(q):
        return _jwt({"aud": CID, "nonce": q["nonce"], "sub": "1"})

    tok = G.sign_in(timeout=10, open_browser=_browser_code(monkeypatch, make_token, seen), flow="code")
    assert G._claims(tok)["sub"] == "1"
    assert seen["prompt"] == "select_account" and seen["code_challenge"]


def test_code_flow_sends_prompt_and_login_hint(monkeypatch):
    seen = {}
    G.sign_in(timeout=10, open_browser=_browser_code(
        monkeypatch, lambda q: _jwt({"aud": CID, "nonce": q["nonce"]}), seen),
        prompt="none", login_hint="a@b.c", flow="code")
    assert seen["prompt"] == "none" and seen["login_hint"] == "a@b.c"


def test_code_flow_consent_error(monkeypatch):
    def open_browser(url):
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(url).query))
        redirect = q["redirect_uri"]

        def go():
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            opener.open(f"{redirect}?error=interaction_required&state={urllib.parse.quote(q['state'])}").read()
        threading.Thread(target=go, daemon=True).start()
        return True

    with pytest.raises(G.SignInError, match="interaction_required"):
        G.sign_in(timeout=10, open_browser=open_browser, flow="code")


def test_code_flow_wrong_state_times_out():
    def open_browser(url):
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(url).query))
        redirect = q["redirect_uri"]

        def go():
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            opener.open(f"{redirect}?code=test-code&state=forged").read()
        threading.Thread(target=go, daemon=True).start()
        return True

    with pytest.raises(G.SignInError):
        G.sign_in(timeout=2, open_browser=open_browser, flow="code")


def test_code_exchange_failure(monkeypatch):
    def open_browser(url):
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(url).query))
        redirect = q["redirect_uri"]

        def go():
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            opener.open(f"{redirect}?code=test-code&state={urllib.parse.quote(q['state'])}").read()
        threading.Thread(target=go, daemon=True).start()
        return True

    def boom(code, verifier, redirect_uri, timeout=15.0):
        raise G.SignInError("code_exchange_failed: invalid_client")

    monkeypatch.setattr(G, "_exchange_code", boom)
    with pytest.raises(G.SignInError, match="code_exchange_failed"):
        G.sign_in(timeout=10, open_browser=open_browser, flow="code")


def test_not_configured(monkeypatch, tmp_path):
    monkeypatch.setattr(G, "CONFIG", tmp_path / "missing.json")
    with pytest.raises(G.SignInError, match="not_configured"):
        G.sign_in(timeout=1, open_browser=lambda url: True)
