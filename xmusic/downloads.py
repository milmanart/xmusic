"""Device-local downloads from an explicitly connected personal file library."""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import threading
import time
from pathlib import Path

from .track import Track

MONTH = 30 * 86400
SMART_ADD_PLAYS = 4
SMART_KEEP_PLAYS = 1
MAX_FILE = 128 * 1024**2
SMART_BYTES = 500 * 1024**2
MIN_MAX_BYTES = 100 * 1024**2
MAX_MAX_BYTES = 10 * 1024**3
EXTENSIONS = {".webm", ".opus", ".ogg", ".mp3", ".flac", ".m4a", ".wav", ".aac"}


class ListenMeter:
    def __init__(self):
        self.key = None
        self.last = self.elapsed = 0.0
        self.counted = False

    def tick(self, key, position, duration, audible, now):
        if self.key != key:
            self.key, self.elapsed, self.counted = key, 0.0, False
        elif audible and self.last and not self.counted:
            delta = position - self.position
            if 0 < delta <= now - self.last + .25 and now - self.last < 2:
                self.elapsed += min(delta, now - self.last)
            if self.elapsed >= min(30, duration / 2 if duration and duration > 0 else 30):
                self.counted = True
                return True
        self.position, self.last = position, now if audible else 0
        return False


def library_index(folder):
    index = {}
    if not folder:
        return index
    root = Path(folder)
    for base, dirs, names in os.walk(root):
        dirs[:] = [d for d in dirs if not d.startswith(".") and not (Path(base) / d).is_symlink()
                   and not getattr(Path(base) / d, "is_junction", lambda: False)()]
        for name in names:
            path = Path(base) / name
            if path.suffix.lower() not in EXTENSIONS or path.is_symlink():
                continue
            key = path.stem.strip().lower()
            index[key] = None if key in index else path
    return index


class Downloads:
    def __init__(self, root: Path):
        self.root = root
        root.mkdir(parents=True, exist_ok=True)
        self.lock = threading.RLock()
        self.worker = threading.Lock()
        self.meter = ListenMeter()
        self.manifest = root / "library.json"
        try:
            self.data = json.loads(self.manifest.read_text("utf8"))
        except (OSError, ValueError):
            self.data = dict(folder="", smart=False, saved={}, history={}, lists={})
        self.saved = self.data["saved"]
        self.history = self.data["history"]
        for vid in list(self.saved):
            if not self.path(vid):
                del self.saved[vid]
        if self.data.get("smart"):
            self.prune_expired_smart()

    def prune_expired_smart(self) -> int:
        """Remove non-manual smart downloads with zero plays in the last 30 days."""
        removed = 0
        with self.lock:
            cutoff = time.time() - MONTH
            for vid, row in list(self.history.items()):
                row["plays"] = [t for t in row.get("plays", []) if t > cutoff]
                if not row["plays"]:
                    del self.history[vid]
            for vid, entry in list(self.saved.items()):
                if entry.get("manual"):
                    continue
                recent = len((self.history.get(vid) or {}).get("plays") or [])
                if recent < SMART_KEEP_PLAYS:
                    self._remove(vid)
                    removed += 1
            if removed:
                self._commit()
        return removed

    def _commit(self):
        tmp = self.manifest.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.data, ensure_ascii=False), encoding="utf8")
        tmp.replace(self.manifest)

    def _file(self, vid):
        return self.root / (hashlib.sha256(vid.encode()).hexdigest() + ".audio")

    def path(self, vid):
        with self.lock:
            entry = self.saved.get(vid)
            if entry:
                path = self._file(vid)
                if path.is_file() and path.stat().st_size == entry["size"]:
                    return path
        return None

    def max_bytes(self):
        """Storage budget for automatic (smart) downloads; manual saves are never evicted."""
        with self.lock:
            return int(self.data.get("max_bytes") or SMART_BYTES)

    def snapshot(self):
        with self.lock:
            return dict(folder=Path(self.data["folder"]).name, smart=self.data["smart"],
                        maxBytes=self.max_bytes(),
                        saved=[dict(v) for v in self.saved.values() if self.path(v["track"]["videoId"])],
                        lists=[dict(v) for v in self.data["lists"].values()])

    def configure(self, folder=None, smart=None, max_bytes=None):
        with self.lock:
            if folder is not None:
                self.data["folder"] = str(folder)
            if smart is not None:
                self.data["smart"] = bool(smart)
            if max_bytes is not None:
                self.data["max_bytes"] = max(MIN_MAX_BYTES, min(MAX_MAX_BYTES, int(max_bytes)))
            self._commit()
        if self.data["smart"]:
            threading.Thread(target=self.refresh, daemon=True).start()

    def sample(self, audio, position, audible, key):
        if not audio or not self.data["smart"]:
            self.meter.key = None
            return
        track = audio.track
        if self.meter.tick((key, track.video_id), position, track.duration, audible, time.monotonic()):
            threading.Thread(target=self.record, args=(track,), daemon=True).start()

    def record(self, track):
        now = int(time.time())
        with self.lock:
            if not self.data["smart"]:
                return
            for vid, row in list(self.history.items()):
                row["plays"] = [t for t in row["plays"] if t > now - MONTH]
                if not row["plays"]:
                    del self.history[vid]
            row = self.history.setdefault(track.video_id, dict(track=track.to_dict(), plays=[]))
            row["plays"].append(now)
            self._commit()
            has_expired_smart = any(
                not entry.get("manual") and len((self.history.get(vid) or {}).get("plays") or []) < SMART_KEEP_PLAYS
                for vid, entry in self.saved.items()
            )
            if len(row["plays"]) < SMART_ADD_PLAYS and not has_expired_smart:
                return
        self.refresh()

    def refresh(self):
        with self.worker:
            with self.lock:
                if not self.data["smart"]:
                    return
                cutoff = time.time() - MONTH
                ranked = []
                for vid, h in self.history.items():
                    plays = [t for t in h["plays"] if t > cutoff]
                    entry = self.saved.get(vid)
                    if entry and entry.get("manual"):
                        continue
                    needed = SMART_KEEP_PLAYS if entry is not None else SMART_ADD_PLAYS
                    if len(plays) >= needed:
                        ranked.append((len(plays), plays[-1], vid, h["track"]))
                folder = self.data["folder"]
            index = library_index(folder)
            budget = max(1, int(self.data.get("max_bytes") or SMART_BYTES))
            max_tracks = max(25, min(1000, budget // (20 * 1024**2)))
            keep = set()
            for _, _, vid, track in sorted(ranked, reverse=True):
                if len(keep) >= max_tracks:
                    break
                if not self.data["smart"]:
                    return
                size = self._save(track, index, False, budget)
                if size:
                    keep.add(vid)
                    budget -= size
            with self.lock:
                if not self.data["smart"]:
                    return
                for vid, entry in list(self.saved.items()):
                    if not entry["manual"] and vid not in keep:
                        self._remove(vid)
                self._commit()

    def save(self, tracks, list_id="", title=""):
        rows = {t.video_id: t.to_dict() for t in tracks if t.video_id}
        with self.worker:
            index = library_index(self.data["folder"])
            ids = [vid for vid, row in rows.items() if self._save(row, index, True, MAX_FILE)]
            with self.lock:
                if list_id and ids:
                    self.data["lists"][list_id] = dict(title=title, ids=ids)
                self._commit()
        return dict(total=len(rows), saved=len(ids))

    def _save(self, row, index, manual, budget):
        vid = row["videoId"]
        with self.lock:
            if self.path(vid):
                entry = self.saved[vid]
                entry["manual"] |= manual
                return entry["size"] if entry["size"] <= budget else 0
        source = index.get(vid.lower())
        if not source and row["artist"]:
            source = index.get(f'{row["artist"]} - {row["title"]}'.strip().lower())
        if not source:
            return 0
        dest = self._file(vid)
        tmp = dest.with_suffix(".part")
        try:
            size = source.stat().st_size
            if not 0 < size <= min(MAX_FILE, budget) or shutil.disk_usage(self.root).free < size + 32 * 1024**2:
                return 0
            with source.open("rb") as src, tmp.open("wb") as out:
                shutil.copyfileobj(src, out, 256 * 1024)
            if tmp.stat().st_size != size or (not manual and not self.data["smart"]):
                return 0
            with self.lock:
                tmp.replace(dest)
                self.saved[vid] = dict(track=row, manual=manual, size=size)
            return size
        except OSError:
            return 0
        finally:
            tmp.unlink(missing_ok=True)

    def _remove(self, vid):
        self._file(vid).unlink(missing_ok=True)
        self.saved.pop(vid, None)
        for key, group in list(self.data["lists"].items()):
            group["ids"] = [v for v in group["ids"] if v != vid]
            if not group["ids"]:
                del self.data["lists"][key]

    def remove(self, vid):
        with self.worker, self.lock:
            self._remove(vid)
            self.history.pop(vid, None)
            self._commit()
