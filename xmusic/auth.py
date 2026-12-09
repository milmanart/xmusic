"""Where the sign-in lives: the YouTube session cookies, DPAPI-encrypted (only this Windows user can read them).

YouTube Music accepts no OAuth token of a third-party app (HTTP 400 for «Desktop app» and «TV» clients alike, checked
2026-11-29), so the only working sign-in is the user's own session made on Google's page (see ``app.open_login``).
"""
from __future__ import annotations

import logging
import urllib.parse
import urllib.request

from .paths import config_dir
from .secure_store import SecretFile

log = logging.getLogger(__name__)

REVOKE_URL = "https://oauth2.googleapis.com/revoke"


class AuthStore:
    def __init__(self) -> None:
        d = config_dir()
        self.session = SecretFile(d / "session.bin")  # youtube.com cookies
        # OAuth files of earlier builds: the token is revoked at Google and the files removed on start
        self.legacy_token = SecretFile(d / "oauth-token.bin")
        self.legacy = [SecretFile(d / "oauth-client.bin")]


def revoke(refresh_token: str) -> bool:
    """Tell Google to kill an old OAuth grant."""
    try:
        data = urllib.parse.urlencode({"token": refresh_token}).encode()
        req = urllib.request.Request(REVOKE_URL, data=data,
                                     headers={"Content-Type": "application/x-www-form-urlencoded"})
        with urllib.request.urlopen(req, timeout=15) as resp:
            return resp.status == 200
    except Exception as e:  # noqa: BLE001 - the local copy is deleted anyway
        log.warning("token revoke failed: %s", e)
        return False
