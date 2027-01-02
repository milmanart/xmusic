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
    ts = now_ms()
    return {"rev": 0, "active_device_id": None, "track_id": None, "queue_ver": 0, "index": -1, "position_ms": 0,
            "server_ts": ts, "last_action_ts": ts, "is_playing": False, "volume": 1.0, "vocal_off": False,
            "quality": "auto", "shuffle": False, "repeat": "off"}


def _write_text(path: Path, text: str) -> None:
    tmp = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)
    _fsync_dir(path.parent)


def _fsync_dir(folder: Path) -> None:
    """Make the rename itself durable: without it a power cut can lose the new file on some filesystems.

    Best effort only: Windows cannot open a directory for fsync, so it is skipped there.
    """
    if os.name != "posix":
        return
    try:
        fd = os.open(folder, os.O_RDONLY)
    except OSError:
        return
    try:
        os.fsync(fd)
    except OSError:
        pass
    finally:
        os.close(fd)


def _quarantine(path: Path, err: Exception) -> None:
    """Keep a corrupt JSON file for later inspection instead of crash-looping the service on it."""
    bad = path.with_name(f"{path.name}.corrupt-{int(time.time())}")
    try:
        os.replace(path, bad)
    except OSError:
        log.error("corrupt %s (%s) and could not be moved aside", path, err)
        return
    log.error("corrupt %s (%s): kept as %s", path, err, bad)


class Store:
    def __init__(self, root: Path) -> None:
        self.root = Path(root)
        self.adir = self.root / "accounts"
        self.adir.mkdir(parents=True, exist_ok=True)
        self._accounts: dict[str, dict] = {}
        self._dirty: set[str] = set()
        self._in_flight: set[str] = set()
        self._index_dirty = False
        self._index_gen = 0
        self.last_write_ok = True
        self._io_lock = threading.Lock()
        self._gen: dict[str, int] = {}  # bumped on delete: an in-flight flush must not bring the file back
        self._deleted_path = self.root / "deleted.json"
        self._deleted_aids: set[str] = self._load_deleted()
        self.index, broken = self._load_index()
        if broken or (not (self.root / "index.json").exists() and any(self.adir.glob("*.json"))):
            self._rebuild_index()
            self._mark_index_dirty()
        if self._deleted_aids:
            self._replay_deleted()

    def _load_deleted(self) -> set[str]:
        try:
            raw = json.loads(self._deleted_path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return set()
        except (OSError, ValueError):
            return set()
        if not isinstance(raw, list):
            return set()
        return {a for a in raw if isinstance(a, str) and a}

    def _save_deleted_locked(self) -> None:
        if not self._deleted_aids:
            try:
                self._deleted_path.unlink()
                _fsync_dir(self.root)
            except FileNotFoundError:
                pass
            return
        _write_text(self._deleted_path, json.dumps(sorted(self._deleted_aids), separators=(",", ":")))

    def _replay_deleted(self) -> None:
        """Finish any account deletion interrupted before its file or index change reached disk."""
        with self._io_lock:
            changed = False
            for aid in list(self._deleted_aids):
                self._gen[aid] = self._gen.get(aid, 0) + 1
                try:
                    (self.adir / f"{aid}.json").unlink()
                    _fsync_dir(self.adir)
                except FileNotFoundError:
                    pass
                for sub, mapped in list(self.index["google"].items()):
                    if mapped == aid:
                        self.index["google"].pop(sub, None)
                        changed = True
                for th, hit in list(self.index["tokens"].items()):
                    if isinstance(hit, list) and hit and hit[0] == aid:
                        self.index["tokens"].pop(th, None)
                        changed = True
            if changed:
                self._mark_index_dirty()
        if self._index_dirty:
            self.flush()

    def _mark_index_dirty(self) -> None:
        self._index_dirty = True
        self._index_gen += 1

    @staticmethod
    def _valid_index_schema(index: dict) -> bool:
        if not isinstance(index, dict):
            return False
        google = index.get("google")
        tokens = index.get("tokens")
        if google is not None and (not isinstance(google, dict) or not all(
                isinstance(k, str) and isinstance(v, str) for k, v in google.items())):
            return False
        if tokens is not None and (not isinstance(tokens, dict) or not all(
                isinstance(k, str) and isinstance(v, list) and len(v) == 2
                and isinstance(v[0], str) and isinstance(v[1], str) for k, v in tokens.items())):
            return False
        return True

    @staticmethod
    def _valid_account_schema(acc: dict) -> bool:
        if not isinstance(acc, dict):
            return False
        devs = acc.get("devices")
        if devs is not None and (not isinstance(devs, dict) or not all(
                isinstance(k, str) and isinstance(v, dict) for k, v in devs.items())):
            return False
        for key in ("state", "queue"):
            if key in acc and not isinstance(acc[key], dict):
                return False
        return True

    def _load_index(self) -> tuple[dict, bool]:
        """Returns the index and whether it has to be rebuilt from the account files."""
        empty = {"v": 2, "google": {}, "tokens": {}}
        path = self.root / "index.json"
        try:
            index = json.loads(path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return empty, False
        except OSError as e:
            log.error("read index: %s", e)
            return empty, True
        except ValueError as e:  # a corrupt index used to abort start-up and put the container in a restart loop
            _quarantine(path, e)
            return empty, True
        if not self._valid_index_schema(index):
            _quarantine(path, ValueError("invalid index schema"))
            return empty, True
        index.setdefault("google", {})
        index.setdefault("tokens", {})
        return index, False

    def _rebuild_index(self) -> None:
        """Recompute the mappings from accounts/*.json: the account files on disk are the source of truth."""
        google: dict[str, str] = {}
        tokens: dict[str, list] = {}
        files = 0
        for path in sorted(self.adir.glob("*.json")):
            try:
                acc = json.loads(path.read_text(encoding="utf-8"))
            except OSError as e:
                log.error("read account %s during rebuild: %s", path.name, e)
                continue
            except ValueError as e:
                _quarantine(path, e)
                continue
            if not self._valid_account_schema(acc):
                _quarantine(path, ValueError("invalid account schema"))
                continue
            files += 1
            aid = acc.get("id") or path.stem
            if acc.get("google_sub"):
                google[acc["google_sub"]] = aid
            for did, dev in (acc.get("devices") or {}).items():
                if dev.get("token"):
                    tokens[dev["token"]] = [aid, did]
        self.index = {"v": 2, "google": google, "tokens": tokens}
        log.warning("index rebuilt from %d account files: %d google ids, %d tokens", files, len(google), len(tokens))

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
        path = self.adir / f"{aid}.json"
        try:
            acc = json.loads(path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return None
        except OSError as e:
            log.error("read account %s: %s", aid, e)
            return None
        except ValueError as e:  # a broken account file must not make this account fail forever
            _quarantine(path, e)
            return None
        if not self._valid_account_schema(acc):
            _quarantine(path, ValueError("invalid account schema"))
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
        self._mark_index_dirty()
        return acc

    def add_device(self, acc: dict, info: dict, evicted: list[str] | None = None) -> tuple[str, str]:
        """Add a device; ``evicted`` collects the ids of forgotten devices (their sockets have to be dropped)."""
        from .auth import new_id, new_token, token_hash

        devices = acc["devices"]
        while len(devices) >= MAX_DEVICES:  # forget the longest unseen one
            oldest = min(devices, key=lambda d: devices[d].get("last_seen") or 0)
            self.remove_device(acc, oldest)
            if evicted is not None:
                evicted.append(oldest)
        did, token = new_id("d"), new_token()
        th = token_hash(token)
        devices[did] = {**info, "token": th, "created": now_ms(), "last_seen": now_ms(), "caps": {}}
        self.index["tokens"][th] = [acc["id"], did]
        self._mark_index_dirty()
        self.mark(acc["id"])
        return did, token

    def remove_device(self, acc: dict, did: str) -> None:
        dev = acc["devices"].pop(did, None)
        if dev is not None:
            self.index["tokens"].pop(dev.get("token"), None)
            self._mark_index_dirty()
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
        self._mark_index_dirty()
        aid = acc["id"]
        # Under the io lock the delete records a durable tombstone first, then waits for any running flush or wins
        # and invalidates its batch: an interrupted delete can never resurrect on restart or flush.
        with self._io_lock:
            self._gen[aid] = self._gen.get(aid, 0) + 1
            self._index_gen += 1
            self._accounts.pop(aid, None)
            self._dirty.discard(aid)
            self._deleted_aids.add(aid)
            self._save_deleted_locked()
            try:
                (self.adir / f"{aid}.json").unlink()
                _fsync_dir(self.adir)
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
    def prepare_flush(self) -> list[tuple[str | None, Path, str, int]]:
        """Serialize dirty objects on the owner thread so disk writes + fsync can run off the event loop.

        Every account entry carries the generation it was prepared at, so the writer can tell that the account was
        deleted while the batch was in flight.
        """
        batch: list[tuple[str | None, Path, str, int]] = []
        for aid in list(self._dirty):
            acc = self._accounts.get(aid)
            self._dirty.discard(aid)
            if acc is None:
                continue
            self._in_flight.add(aid)
            batch.append((aid, self.adir / f"{aid}.json", json.dumps(acc, ensure_ascii=False, separators=(",", ":")),
                          self._gen.get(aid, 0)))
        if self._index_dirty:
            self._index_dirty = False
            body = json.dumps(self.index, ensure_ascii=False, separators=(",", ":"))
            batch.append((None, self.root / "index.json", body, self._index_gen))
        return batch

    def write_prepared(self, batch: list[tuple[str | None, Path, str, int]]) -> int:
        if not batch:
            self.last_write_ok = True
            return 0
        n = 0
        errors = 0
        with self._io_lock:
            try:
                for aid, path, payload, gen in batch:
                    if aid is None:
                        if self._index_gen != gen:
                            log.info("not saving stale index snapshot (%d != %d)", gen, self._index_gen)
                            continue
                    elif self._gen.get(aid, 0) != gen:
                        log.info("not saving %s: the account was deleted while the flush was in flight", aid)
                        continue
                    try:
                        _write_text(path, payload)
                        n += 1
                    except OSError as e:
                        errors += 1
                        if aid is None:
                            log.error("save index: %s", e)
                            self._index_dirty = True
                        else:
                            log.error("save %s: %s", aid, e)
                            if aid in self._accounts:
                                self._dirty.add(aid)
            finally:
                for aid, _, _, _ in batch:
                    if aid is not None:
                        self._in_flight.discard(aid)
                if errors == 0 and self._deleted_aids and not self._index_dirty:
                    if all(not (self.adir / f"{aid}.json").exists() for aid in self._deleted_aids):
                        self._deleted_aids.clear()
                        try:
                            self._save_deleted_locked()
                        except OSError as e:
                            errors += 1
                            log.error("clear deleted journal: %s", e)
                self.last_write_ok = (errors == 0)
        return n

    def flush(self) -> int:
        """Write what changed; returns the number of files written."""
        return self.write_prepared(self.prepare_flush())

    def unload(self, aid: str) -> None:
        """The account has no connected device any more: save it and free its memory."""
        if aid in self._dirty or self._index_dirty:
            self.flush()
        with self._io_lock:
            if aid not in self._dirty and aid not in self._in_flight:
                self._accounts.pop(aid, None)
