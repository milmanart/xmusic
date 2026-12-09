"""JSON storage of the broker: ``index.json`` plus one file per account (docs/ARCHITECTURE.md §2.5).

Only accounts with a connected device stay in memory. Writes are deferred (``flush`` every few seconds by the
server) and atomic: a temporary file in the same folder, fsync, then rename over the old one.
"""
from __future__ import annotations

import json
import logging
import os
import threading
import time
from pathlib import Path

log = logging.getLogger(__name__)

MAX_DEVICES = 20
HISTORY_MAX = 200


def now_ms() -> int:
    return int(time.time() * 1000)


def empty_state() -> dict:
    return {"rev": 0, "active_device_id": None, "track_id": None, "queue_ver": 0, "index": -1, "position_ms": 0,
            "server_ts": now_ms(), "is_playing": False, "volume": 1.0, "vocal_off": False, "quality": "auto",
            "shuffle": False, "repeat": "off"}


def _write_text(path: Path, text: str) -> None:
    tmp = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


class Store:
    def __init__(self, root: Path) -> None:
        self.root = Path(root)
        self.adir = self.root / "accounts"
        self.adir.mkdir(parents=True, exist_ok=True)
        try:
            self.index = json.loads((self.root / "index.json").read_text(encoding="utf-8"))
        except FileNotFoundError:
            self.index = {"v": 2, "google": {}, "tokens": {}}
        self.index.setdefault("google", {})
        self.index.setdefault("tokens", {})
        self._accounts: dict[str, dict] = {}
        self._dirty: set[str] = set()
        self._index_dirty = False
        self._io_lock = threading.Lock()

    # -- lookups ----------------------------------------------------------------------------------------------------
    def account_id_by_google(self, sub: str) -> str | None:
        return self.index["google"].get(sub)

    def device_by_token(self, th: str) -> tuple[str, str] | None:
        hit = self.index["tokens"].get(th)
        return (hit[0], hit[1]) if hit else None

    def load(self, aid: str) -> dict | None:
        acc = self._accounts.get(aid)
        if acc is not None:
            return acc
        try:
            acc = json.loads((self.adir / f"{aid}.json").read_text(encoding="utf-8"))
        except FileNotFoundError:
            return None
        self._accounts[aid] = acc
        return acc

    @property
    def loaded(self) -> int:
        return len(self._accounts)

    # -- changes ----------------------------------------------------------------------------------------------------
    def create_account(self, sub: str, profile: dict) -> dict:
        from .auth import new_id

        aid = new_id("a")
        acc = {"v": 2, "id": aid, "google_sub": sub, "profile": profile, "created": now_ms(), "devices": {},
               "state": empty_state(), "queue": {"ver": 0, "context": None, "items": []}, "history": []}
        self._accounts[aid] = acc
        self.index["google"][sub] = aid
        self.mark(aid)
        self._index_dirty = True
        return acc

    def add_device(self, acc: dict, info: dict) -> tuple[str, str]:
        from .auth import new_id, new_token, token_hash

        devices = acc["devices"]
        while len(devices) >= MAX_DEVICES:  # forget the longest unseen one
            oldest = min(devices, key=lambda d: devices[d].get("last_seen") or 0)
            self.remove_device(acc, oldest)
        did, token = new_id("d"), new_token()
        th = token_hash(token)
        devices[did] = {**info, "token": th, "created": now_ms(), "last_seen": now_ms(), "caps": {}}
        self.index["tokens"][th] = [acc["id"], did]
        self._index_dirty = True
        self.mark(acc["id"])
        return did, token

    def remove_device(self, acc: dict, did: str) -> None:
        dev = acc["devices"].pop(did, None)
        if dev is not None:
            self.index["tokens"].pop(dev.get("token"), None)
            self._index_dirty = True
            if acc["state"].get("active_device_id") == did:
                acc["state"]["active_device_id"] = None
                acc["state"]["is_playing"] = False
            if acc.get("host_device_id") == did:
                acc["host_device_id"] = None
            self.mark(acc["id"])

    def delete_account(self, acc: dict) -> None:
        for did in list(acc["devices"]):
            self.remove_device(acc, did)
        self.index["google"].pop(acc.get("google_sub"), None)
        self._index_dirty = True
        aid = acc["id"]
        self._accounts.pop(aid, None)
        self._dirty.discard(aid)
        try:
            (self.adir / f"{aid}.json").unlink()
        except FileNotFoundError:
            pass

    def mark(self, aid: str) -> None:
        self._dirty.add(aid)

    def append_history(self, acc: dict, entry: dict) -> None:
        hist = acc.setdefault("history", [])
        hist.append(entry)
        if len(hist) > HISTORY_MAX:
            del hist[: len(hist) - HISTORY_MAX]
        self.mark(acc["id"])

    # -- disk -------------------------------------------------------------------------------------------------------
    def prepare_flush(self) -> list[tuple[str | None, Path, str]]:
        """Serialize dirty objects on the owner thread so disk writes + fsync can run off the event loop."""
        batch: list[tuple[str | None, Path, str]] = []
        for aid in list(self._dirty):
            acc = self._accounts.get(aid)
            self._dirty.discard(aid)
            if acc is None:
                continue
            batch.append((aid, self.adir / f"{aid}.json", json.dumps(acc, ensure_ascii=False, separators=(",", ":"))))
        if self._index_dirty:
            self._index_dirty = False
            batch.append((None, self.root / "index.json", json.dumps(self.index, ensure_ascii=False, separators=(",", ":"))))
        return batch

    def write_prepared(self, batch: list[tuple[str | None, Path, str]]) -> int:
        if not batch:
            return 0
        n = 0
        with self._io_lock:
            for aid, path, payload in batch:
                try:
                    _write_text(path, payload)
                    n += 1
                except OSError as e:
                    if aid is None:
                        log.error("save index: %s", e)
                        self._index_dirty = True
                    else:
                        log.error("save %s: %s", aid, e)
                        if aid in self._accounts:
                            self._dirty.add(aid)
        return n

    def flush(self) -> int:
        """Write what changed; returns the number of files written."""
        return self.write_prepared(self.prepare_flush())

    def unload(self, aid: str) -> None:
        """The account has no connected device any more: save it and free its memory."""
        if aid in self._dirty or self._index_dirty:
            self.flush()
        self._accounts.pop(aid, None)
