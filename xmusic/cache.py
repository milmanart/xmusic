"""RamTrackCache: at most three tracks in memory (previous, current, next), each fully in RAM."""
from __future__ import annotations

import logging
import threading
from typing import Callable

from .audio.decoder import StreamDecoder, StreamInfo
from .audio.bytestore import ByteStore
from .audio.track_audio import RenderPlan, TrackAudio
from .separation.models import DEFAULT_MODEL, MODELS
from .track import Track

log = logging.getLogger(__name__)


class RamTrackCache:
    MAX_TRACKS = 3

    def __init__(self, resolve: Callable, ffmpeg: str, overlap: Callable[[], int]) -> None:
        self._resolve = resolve
        self.downloads = None
        self._ffmpeg = ffmpeg
        self._overlap = overlap
        self._lock = threading.Lock()
        self._items: dict[str, TrackAudio] = {}
        self._decoders: dict[str, StreamDecoder] = {}

    def get(self, video_id: str | None) -> TrackAudio | None:
        if not video_id:
            return None
        with self._lock:
            return self._items.get(video_id)

    def ensure(self, track: Track) -> TrackAudio:
        with self._lock:
            ta = self._items.get(track.video_id)
            if ta is not None and not ta.error:
                return ta
            model = MODELS[DEFAULT_MODEL]
            ta = TrackAudio(track, RenderPlan(model.chunk, model.n_fft, self._overlap()))
            self._items[track.video_id] = ta
        threading.Thread(target=self._load, args=(ta,), name=f"load-{track.video_id}", daemon=True).start()
        return ta

    def _call_resolve(self, video_id: str, *, force: bool = False):
        if force:
            try:
                return self._resolve(video_id, force=True)
            except TypeError:
                pass
        return self._resolve(video_id)

    def _load(self, ta: TrackAudio) -> None:
        try:
            store = None
            path = self.downloads.path(ta.track.video_id) if self.downloads else None
            if path:
                data = path.read_bytes()
                store = ByteStore(len(data))
                store.write(0, data)
                store.mark_eof()
                stream = StreamInfo(path.as_uri(), duration=ta.track.duration, size=len(data), codec="Offline")
            else:
                stream = self._call_resolve(ta.track.video_id)
        except Exception as e:  # noqa: BLE001 - shown to the user, the player skips on
            log.warning("resolve %s failed: %s", ta.track.video_id, e)
            ta.fail(_short(e))
            return
        ta.stream = stream
        if stream.duration and not ta.track.duration:
            ta.track.duration = float(stream.duration)

        def refresh_url():
            try:
                return self._call_resolve(ta.track.video_id, force=True)
            except Exception as exc:  # noqa: BLE001
                log.warning("refresh resolve %s failed: %s", ta.track.video_id, exc)
                return None

        with self._lock:
            if self._items.get(ta.track.video_id) is not ta:
                return  # evicted while resolving
            dec = StreamDecoder(ta, stream, self._ffmpeg, store=store, refresh_url=None if store else refresh_url)
            self._decoders[ta.track.video_id] = dec
        dec.start()

    def keep(self, video_ids: set[str]) -> None:
        """Drop every track not in ``video_ids`` (stops its download, frees its RAM)."""
        with self._lock:
            for vid in [v for v in self._items if v not in video_ids]:
                self._items.pop(vid, None)
                dec = self._decoders.pop(vid, None)
                if dec:
                    dec.stop()
            while len(self._items) > self.MAX_TRACKS:  # should not happen; keep the newest
                oldest = min(self._items, key=lambda v: self._items[v].created)
                self._items.pop(oldest)
                dec = self._decoders.pop(oldest, None)
                if dec:
                    dec.stop()

    def drop(self, video_id: str) -> None:
        """Forget one track (e.g. the prefetched next one after the audio quality changed)."""
        with self._lock:
            self._items.pop(video_id, None)
            dec = self._decoders.pop(video_id, None)
        if dec:
            dec.stop()

    def memory_bytes(self) -> int:
        with self._lock:
            return sum(ta.memory_bytes() for ta in self._items.values())

    def clear(self) -> None:
        self.keep(set())


def _short(e: Exception) -> str:
    text = str(e).strip().splitlines()[0] if str(e).strip() else type(e).__name__
    text = text.replace("ERROR: ", "")
    return text[:200]
