"""Device tokens, ids and rate limits of the broker (docs/ARCHITECTURE.md §6.1). Accounts are Google accounts:
see ``google.py``; the broker never sees a password."""
from __future__ import annotations

import hashlib
import secrets
import time
from collections import deque

def new_token() -> str:
    return secrets.token_urlsafe(32)  # 256 bits


def token_hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def new_id(prefix: str) -> str:
    return f"{prefix}_{secrets.token_hex(8)}"


def new_pair_code() -> str:
    """Six digits: the phone's pairing field takes exactly six. Guessing is stopped by the broker instead: a code
    is burned after a few wrong attempts and attempts are also limited per account (review item 23)."""
    return f"{secrets.randbelow(10 ** 6):06d}"


class RateLimiter:
    """Sliding-window counters: ``allow(key, limit, window_s)``."""

    def __init__(self) -> None:
        self._hits: dict[str, deque] = {}

    def allow(self, key: str, limit: int, window: float) -> bool:
        now = time.monotonic()
        q = self._hits.get(key)
        if q is None:
            q = self._hits[key] = deque()
        while q and now - q[0] > window:
            q.popleft()
        if len(q) >= limit:
            return False
        q.append(now)
        return True

    def blocked(self, key: str, limit: int, window: float) -> bool:
        q = self._hits.get(key)
        if not q:
            return False
        now = time.monotonic()
        while q and now - q[0] > window:
            q.popleft()
        return len(q) >= limit

    def sweep(self, older_than: float = 3600.0) -> None:
        now = time.monotonic()
        for key in [k for k, q in self._hits.items() if not q or now - q[-1] > older_than]:
            del self._hits[key]
