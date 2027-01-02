"""Sign in with Google: verify a Google ID token (RS256 JWT) against Google's published keys.

Pure Python (RSA verification is one modular exponentiation), so the broker needs no crypto library. The expected
PKCS#1 v1.5 block is rebuilt in full and compared byte for byte; nothing is parsed out of the decrypted signature.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import math
import re
import threading
import time
import urllib.request

JWKS_URL = "https://www.googleapis.com/oauth2/v3/certs"
ISSUERS = {"accounts.google.com", "https://accounts.google.com"}
_SHA256_DIGEST_INFO = bytes.fromhex("3031300d060960864801650304020105000420")
LEEWAY_S = 60


class TokenError(Exception):
    pass


def b64url(s: str) -> bytes:
    if not isinstance(s, str) or not re.fullmatch(r"[A-Za-z0-9_-]*", s):
        raise TokenError("bad base64")
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def rsa_sha256_verify(n: int, e: int, message: bytes, signature: bytes) -> bool:
    k = (n.bit_length() + 7) // 8
    if len(signature) != k or k < 256:  # Google uses 2048-bit keys; refuse anything weaker
        return False
    s = int.from_bytes(signature, "big")
    if s >= n:
        return False
    em = pow(s, e, n).to_bytes(k, "big")
    t = _SHA256_DIGEST_INFO + hashlib.sha256(message).digest()
    expected = b"\x00\x01" + b"\xff" * (k - len(t) - 3) + b"\x00" + t
    return hmac.compare_digest(em, expected)


_MAX_JWKS_BYTES = 256 * 1024
_JWKS_ERR_COOLDOWN_S = 15.0


def _finite_num(v) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


class GoogleKeys:
    """Google's signing keys, cached for as long as Google says (Cache-Control max-age)."""

    def __init__(self, fetch=None) -> None:
        self._fetch = fetch or self._http
        self._keys: dict[str, tuple[int, int]] = {}
        self._until = 0.0
        self._last_try = 0.0
        self._last_fail = 0.0
        self._lock = threading.Lock()

    @staticmethod
    def _http() -> tuple[dict, float]:
        req = urllib.request.Request(JWKS_URL, headers={"User-Agent": "xMusic-Connect/1"})
        with urllib.request.urlopen(req, timeout=10) as r:
            raw = r.read(_MAX_JWKS_BYTES + 1)
            if len(raw) > _MAX_JWKS_BYTES:
                raise TokenError("JWKS response too large")
            data = json.loads(raw)
            m = re.search(r"max-age=(\d+)", r.headers.get("Cache-Control", ""))
        return data, float(m.group(1)) if m else 3600.0

    def get(self, kid: str) -> tuple[int, int]:
        with self._lock:
            now = time.monotonic()
            stale = now >= self._until
            if stale and kid not in self._keys and now - self._last_fail < _JWKS_ERR_COOLDOWN_S:
                raise TokenError("jwks unavailable")
            if (stale or kid not in self._keys) and (stale or now - self._last_try > 60) and now - self._last_fail >= _JWKS_ERR_COOLDOWN_S:
                self._last_try = now
                try:
                    data, max_age = self._fetch()
                except Exception as exc:
                    self._last_fail = now
                    raise TokenError("jwks unavailable") from exc
                keys = {}
                for k in data.get("keys", []):
                    if k.get("kty") == "RSA" and k.get("kid"):
                        keys[k["kid"]] = (int.from_bytes(b64url(k["n"]), "big"), int.from_bytes(b64url(k["e"]), "big"))
                if keys:
                    self._keys, self._until = keys, now + max(60.0, min(max_age, 86400.0))
            key = self._keys.get(kid)
        if key is None:
            raise TokenError("unknown signing key")
        return key


def verify_id_token(
    token: str,
    audiences: set[str],
    keys: GoogleKeys,
    now: float | None = None,
    expected_nonce: str | None = None,
) -> dict:
    """The token's claims if it is a valid Google ID token for one of ``audiences``; ``TokenError`` otherwise."""
    if not isinstance(token, str) or len(token) > 8192 or token.count(".") != 2:
        raise TokenError("not a JWT")
    h64, p64, s64 = token.split(".")
    try:
        header = json.loads(b64url(h64))
        claims = json.loads(b64url(p64))
    except (ValueError, TokenError) as e:
        raise TokenError("bad JWT") from e
    if not isinstance(header, dict) or header.get("alg") != "RS256" or not isinstance(header.get("kid"), str):
        raise TokenError("unsupported algorithm")
    n, e = keys.get(header["kid"])
    if not rsa_sha256_verify(n, e, f"{h64}.{p64}".encode("ascii"), b64url(s64)):
        raise TokenError("bad signature")
    now = time.time() if now is None else now
    if not isinstance(claims, dict) or claims.get("iss") not in ISSUERS:
        raise TokenError("wrong issuer")
    aud = claims.get("aud")
    if not (aud in audiences if isinstance(aud, str) else False):
        raise TokenError("wrong audience")
    if not _finite_num(claims.get("exp")) or claims["exp"] < now - LEEWAY_S:
        raise TokenError("expired")
    if not _finite_num(claims.get("iat")) or claims["iat"] > now + 300:
        raise TokenError("bad iat")
    if not isinstance(claims.get("sub"), str) or not claims["sub"]:
        raise TokenError("no subject")
    if expected_nonce is not None:
        tok_nonce = claims.get("nonce")
        if not isinstance(tok_nonce, str) or not hmac.compare_digest(tok_nonce, expected_nonce):
            raise TokenError("bad nonce")
    if claims.get("email") and claims.get("email_verified") is not True:
        raise TokenError("email not verified")
    return claims
