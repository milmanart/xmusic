"""Sign in with Google for xMusic Connect.

The default is ``flow="implicit"`` (``response_type=id_token`` on ``127.0.0.1``) because the shipped public Web
OAuth client has no client secret and Google's token endpoint rejects code exchange without one. Only the public
client id ships with the app. The broker verifies the token's signature and audience; here we check ``state`` (the
answer is for this request) and ``nonce`` (the token was minted for it), then hand the token to the broker once.
``flow="code"`` keeps Authorization Code + PKCE (RFC 8252) supported when explicitly requested.
"""
from __future__ import annotations

import base64
import hashlib
import http.server
import json
import logging
import secrets
import threading
import time
import urllib.parse
import urllib.request
import webbrowser
from pathlib import Path

log = logging.getLogger(__name__)

CONFIG = Path(__file__).with_name("google_oauth.json")  # {"web_client_id": "...", "ports": [53682, ...]}
AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"
DEFAULT_PORTS = (53682, 53683, 53684)

_PAGE = """<!doctype html><html><head><meta charset="utf-8"><title>xMusic</title>
<meta name="viewport" content="width=device-width, initial-scale=1"></head>
<body style="margin:0;height:100vh;display:grid;place-items:center;background:#0b0b0b;color:#ededed;
font:500 18px/1.4 'Segoe UI',system-ui,sans-serif"><div id="m">xMusic…</div><script>
const p = new URLSearchParams(location.hash.slice(1));
history.replaceState(null, "", "/");
fetch("/done", {method: "POST", headers: {"Content-Type": "application/json"},
  body: JSON.stringify({id_token: p.get("id_token"), state: p.get("state"), error: p.get("error")})})
  .then(r => r.json()).then(r => { document.getElementById("m").textContent = r.text; })
  .catch(() => { document.getElementById("m").textContent = "xMusic: ошибка / error"; });
</script></body></html>"""


class SignInError(Exception):
    pass


def client_id() -> str | None:
    try:
        cid = json.loads(CONFIG.read_text(encoding="utf-8")).get("web_client_id")
    except (OSError, ValueError):
        return None
    return cid if isinstance(cid, str) and cid.endswith(".apps.googleusercontent.com") else None


def preferred_flow() -> tuple[str, str | None]:
    """Use Authorization Code + PKCE when a desktop client id is configured, otherwise public Web implicit flow."""
    try:
        data = json.loads(CONFIG.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        data = {}
    dcid = data.get("desktop_client_id") if isinstance(data, dict) else None
    if isinstance(dcid, str) and dcid.endswith(".apps.googleusercontent.com"):
        return "code", dcid
    return "implicit", client_id()


def _ports() -> list[int]:
    try:
        ports = json.loads(CONFIG.read_text(encoding="utf-8")).get("ports")
        return [int(p) for p in ports] or list(DEFAULT_PORTS)
    except (OSError, ValueError, TypeError):
        return list(DEFAULT_PORTS)


def _claims(token: str) -> dict:
    try:
        payload = token.split(".")[1]
        return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
    except (IndexError, ValueError) as e:
        raise SignInError("bad token") from e


def _code_verifier() -> str:
    return secrets.token_urlsafe(64)[:128]


def _code_challenge(verifier: str) -> str:
    digest = hashlib.sha256(verifier.encode("ascii")).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")


def _exchange_code(code: str, verifier: str, redirect_uri: str, cid: str, timeout: float = 15.0) -> dict:
    """Exchange an authorization code for tokens (RFC 8252, public client with PKCE, no secret)."""
    body = urllib.parse.urlencode({
        "grant_type": "authorization_code",
        "code": code,
        "client_id": cid or "",
        "redirect_uri": redirect_uri,
        "code_verifier": verifier,
    }).encode("ascii")
    req = urllib.request.Request(
        TOKEN_URL, data=body, method="POST",
        headers={"Content-Type": "application/x-www-form-urlencoded",
                 "User-Agent": "xMusic/Connect"},
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            data = json.loads(r.read().decode("utf-8"))
    except Exception as e:  # noqa: BLE001 - network, TLS or HTTP error
        raise SignInError(f"code_exchange_failed: {e}") from e
    if not isinstance(data, dict) or data.get("error") or not data.get("id_token"):
        raise SignInError(str(data.get("error_description") or data.get("error") or "code_exchange_failed")
                          if isinstance(data, dict) else "code_exchange_failed")
    return data


_OK_HTML = """<!doctype html><html><head><meta charset="utf-8"><title>xMusic</title></head>
<body style="margin:0;height:100vh;display:grid;place-items:center;background:#0b0b0b;color:#ededed;
font:500 18px/1.4 'Segoe UI',system-ui,sans-serif"><div>{}</div></body></html>"""


def sign_in(lang: str = "ru", timeout: float = 300.0, cancel: threading.Event | None = None,
            open_browser=webbrowser.open, prompt: str = "select_account",
            login_hint: str | None = None, flow: str | None = None, nonce: str | None = None) -> str:
    """Run the browser sign-in; returns the Google ID token. Raises ``SignInError``.

    When ``flow`` is None, ``preferred_flow()`` selects ``"code"`` (+ PKCE) if ``desktop_client_id`` is configured,
    or ``"implicit"`` with ``web_client_id`` otherwise. When ``nonce`` is given (broker auth challenge), it is pinned
    into the OIDC request and verified on the returned ID token.
    """
    pref_flow, pref_cid = preferred_flow()
    if flow is None:
        flow = pref_flow
    if flow not in ("code", "implicit"):
        raise SignInError("bad flow")
    cid = pref_cid if flow == pref_flow else client_id()
    if not cid:
        raise SignInError("not_configured")
    state = secrets.token_urlsafe(24)
    nonce = str(nonce).strip() if nonce else secrets.token_urlsafe(24)
    verifier = _code_verifier() if flow == "code" else ""
    challenge = _code_challenge(verifier) if flow == "code" else ""
    result: dict = {}
    done = threading.Event()
    ok_text = "Готово — вернитесь в xMusic." if lang == "ru" else "Done — you can go back to xMusic."
    bad_text = "Не получилось — вернитесь в xMusic и попробуйте снова." if lang == "ru" else \
        "That did not work — go back to xMusic and try again."

    class Handler(http.server.BaseHTTPRequestHandler):
        def _send(self, code: int, body: bytes, ctype: str) -> None:
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Referrer-Policy", "no-referrer")
            self.end_headers()
            self.wfile.write(body)

        def _finish(self, ok: bool, text: str) -> None:
            if not done.is_set():
                done.set()
            self._send(200, _OK_HTML.format(text).encode("utf-8"), "text/html; charset=utf-8")

        def do_GET(self) -> None:  # noqa: N802
            parts = urllib.parse.urlsplit(self.path)
            if parts.path != "/":
                self._send(404, b"not found", "text/plain")
                return
            qs = dict(urllib.parse.parse_qsl(parts.query))
            if flow == "code" and ("code" in qs or "error" in qs):
                if qs.get("state") != state:
                    self._finish(False, bad_text)
                    return
                result.update(qs)
                self._finish(bool(qs.get("code")), ok_text if qs.get("code") else bad_text)
                return
            if flow == "code":
                self._send(404, b"not found", "text/plain")
                return
            self._send(200, _PAGE.encode("utf-8"), "text/html; charset=utf-8")

        def do_POST(self) -> None:  # noqa: N802
            if flow != "implicit" or self.path != "/done" or done.is_set():
                self._send(404, b"{}", "application/json")
                return
            n = min(int(self.headers.get("Content-Length") or 0), 32_768)
            try:
                data = json.loads(self.rfile.read(n) or b"{}")
            except ValueError:
                data = {}
            good = isinstance(data, dict) and data.get("state") == state
            if good:
                result.update(data)
                done.set()
            reply = {"text": ok_text if good and data.get("id_token") else bad_text}
            self._send(200, json.dumps(reply, ensure_ascii=False).encode("utf-8"), "application/json")

        def log_message(self, *args) -> None:  # noqa: D401
            pass

    server = None
    for port in _ports():
        try:
            server = http.server.ThreadingHTTPServer(("127.0.0.1", port), Handler)
            break
        except OSError:
            continue
    if server is None:
        raise SignInError("no_port")
    port = server.server_address[1]
    redirect_uri = f"http://127.0.0.1:{port}/"
    thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.2}, daemon=True)
    thread.start()
    try:
        if flow == "code":
            params = {
                "client_id": cid, "redirect_uri": redirect_uri, "response_type": "code",
                "scope": "openid email profile", "nonce": nonce, "state": state,
                "code_challenge": challenge, "code_challenge_method": "S256",
            }
        else:
            params = {
                "client_id": cid, "redirect_uri": redirect_uri, "response_type": "id_token",
                "scope": "openid email profile", "nonce": nonce, "state": state,
            }
        if prompt:
            params["prompt"] = prompt
        if login_hint:
            params["login_hint"] = login_hint
        query = urllib.parse.urlencode(params)
        if not open_browser(f"{AUTH_URL}?{query}"):
            raise SignInError("no_browser")
        deadline = time.monotonic() + timeout
        while not done.wait(0.25):
            if (cancel is not None and cancel.is_set()) or time.monotonic() > deadline:
                raise SignInError("cancelled")
    finally:
        server.shutdown()
        server.server_close()
    if flow == "code":
        if result.get("error") or not result.get("code"):
            raise SignInError(str(result.get("error") or "no_code"))
        data = _exchange_code(str(result["code"]), verifier, redirect_uri, cid)
        token = str(data["id_token"])
        claims = _claims(token)
        if claims.get("nonce") != nonce or claims.get("aud") != cid:
            raise SignInError("token not for this request")
        return token
    if result.get("error") or not result.get("id_token"):
        raise SignInError(str(result.get("error") or "no_token"))
    token = str(result["id_token"])
    claims = _claims(token)
    if claims.get("nonce") != nonce or claims.get("aud") != cid:
        raise SignInError("token not for this request")
    return token
