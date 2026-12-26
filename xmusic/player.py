"""The player: queue, transitions, prefetch, radio, and the one place that keeps engine, renderer and presence in
step."""
from __future__ import annotations

import json
import logging
import math
import random
import threading
import time
from collections import deque

from .audio.engine import DualTrackAudioEngine
from .audio.track_audio import SR, TrackAudio
from .cache import RamTrackCache
from .render import RenderScheduler
from .settings import Settings
from .track import Track, clean_artists, dedupe_tracks
from .i18n import _

log = logging.getLogger(__name__)

# Connect publishes a window of the queue, not all of it: ~330 B per item means 1000 items are ~330 KB, more than the
# 256 KiB message cap on both ends (the broker then closes the socket). 200 items are ~66 KB.
QUEUE_WINDOW = 200
QUEUE_BEFORE = 50  # how many of the window's items sit before the current track
QUEUE_MAX_BYTES = 200 * 1024  # hard guard, checked before sending
MAX_FAILED_IN_ROW = 3  # after this many failed tracks in a row playback stops instead of skipping on


def _wire_size(obj: dict) -> int:
    """Bytes this object takes on the wire (the client and the broker both use the compact separators)."""
    return len(json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))


class Player:
    def __init__(self, settings: Settings, provider, engine: DualTrackAudioEngine, cache: RamTrackCache,
                 renderer: RenderScheduler, presence) -> None:
        self.settings = settings
        self.provider = provider
        self.engine = engine
        self.cache = cache
        self.renderer = renderer
        self.presence = presence
        self._lock = threading.RLock()
        self.queue: list[Track] = []
        self.index = -1
        self.queue_ver = 0
        self.context: str | None = None
        self._radio_for: str | None = None
        self._radio_gen = 0
        self._prefetch_for: str | None = None
        self._toasts: deque = deque(maxlen=20)
        self.inst_on = bool(settings.instrumental)
        engine.want_inst = self.inst_on
        engine.volume = settings.volume
        renderer.set_enabled(self.inst_on)
        self.connect = None
        # The Windows media flyout (xmusic.smtc), set by the app once the window exists.
        self.smtc = None
        self._last_checkpoint = 0.0
        self._next_insert_at: int | None = None
        self._next_insert_track: str | None = None
        self._last_connect_buffering = False
        self._last_connect_metadata: dict | None = None
        self._remote_display: tuple[Track, float, float] | None = None
        self._queue_offset = 0  # absolute index of the first item of the queue window last published to Connect
        self._failed_in_row = 0  # tracks that ended with an error one after another (see _on_ended)
        self._server_session_checked = False  # the first welcome of this run may continue the account session
        self.repeat = "off"  # off | all | one
        self.shuffle = False
        self._pending_offline_action_ts = 0
        self._volume_lock = threading.Lock()
        self._pending_remote_vol: tuple[float, int, str | None, float] | None = None
        self._pending_remote_send: float | None = None
        self._remote_vol_timer: threading.Timer | None = None
        self._last_remote_vol_sent = 0.0
        self._local_vol_timer: threading.Timer | None = None
        self._focus_off_timer: threading.Timer | None = None
        threading.Thread(target=self._events, name="player-events", daemon=True).start()
        threading.Thread(target=self._checkpoint_loop, name="connect-checkpoint", daemon=True).start()

    def _checkpoint_loop(self) -> None:
        while True:
            time.sleep(0.25)
            try:
                conn = self.connect
                if getattr(getattr(self, "cache", None), "downloads", None):
                    self.cache.downloads.sample(self.engine.current(), self.engine.position() / SR,
                                                self.engine.playing and not self.engine.buffering and not self._is_remote(),
                                                (self._radio_gen, self.index))
                tracker = getattr(self, "choice_tracker", None)
                if tracker is not None:
                    cur_ta = self.engine.current()
                    cur_tr = self.current_track()
                    if cur_ta is not None and cur_tr is not None and cur_ta.track.video_id == cur_tr.video_id:
                        audible = (bool(self.engine.playing) and not bool(getattr(self.engine, "buffering", False))
                                   and float(getattr(self.engine, "volume", 1.0)) > 0.001 and not self._is_remote())
                        try:
                            tracker.on_playback_tick(
                                cur_tr.video_id,
                                self.engine.position() / SR,
                                cur_ta.duration or cur_tr.duration or 0,
                                bool(self.engine.playing),
                                focus_mode=bool(self.inst_on),
                                audible=audible,
                                wall_mono_s=time.monotonic(),
                            )
                        except Exception:  # noqa: BLE001
                            log.debug("choice tracker tick failed", exc_info=True)
                if conn is None or not conn.connected or self._is_remote():
                    continue
                buffering = self.engine.playing and self.engine.buffering
                buffering_changed = conn.buffering_clock and buffering != self._last_connect_buffering
                metadata_changed = conn.playback_metadata and self._playback_metadata() != self._last_connect_metadata
                due = buffering_changed or time.monotonic() - self._last_checkpoint >= 30.0
                if (metadata_changed and conn.is_active_device) or (self.engine.playing and (metadata_changed or due)):
                    self._publish_connect(include_queue=not conn.is_active_device)
            except Exception:  # noqa: BLE001 - one bad iteration (a reconnect race) must not stop position sync forever
                log.exception("connect checkpoint")

    def attach_connect(self, connect) -> None:
        self.connect = connect

    def attach_choice_tracker(self, tracker) -> None:
        self.choice_tracker = tracker

    def _note_choice(self, track: Track | None, *, source: str = "unknown", origin: str = "pc_local",
                     mood_category_id: str | None = None, prompted: bool = False) -> None:
        tracker = getattr(self, "choice_tracker", None)
        if tracker is None:
            return
        try:
            if track is None:
                clear = getattr(tracker, "clear_episode", None)
                if clear is not None:
                    clear()
                return
            tracker.on_play(
                track.video_id,
                duration_ms=int(round((track.duration or 0.0) * 1000.0)),
                source=source,
                origin=origin,
                mood_category_id=mood_category_id,
                prompted=prompted,
                focus_mode=bool(self.inst_on),
            )
        except Exception:  # noqa: BLE001 - personalization must never break playback
            log.debug("choice tracker on_play failed", exc_info=True)

    def _is_remote(self) -> bool:
        return bool(self.connect is not None and self.connect.is_remote_active)

    @staticmethod
    def _track_to_connect(t: Track) -> dict:
        thumb = t.thumbnail if (t.thumbnail and t.thumbnail.startswith("https://")) else None
        return {
            "video_id": t.video_id[:32],
            "title": (t.title or "")[:300],
            "artists": [a[:200] for a in (t.artists or [])[:12]],
            "artist_ids": [a[:64] for a in (t.artist_ids or [])[:12]],
            "album": t.album[:300] if t.album else None,
            "duration_ms": int(round(t.duration * 1000)) if t.duration else None,
            "thumb": thumb[:1000] if thumb else None,
        }

    @staticmethod
    def _track_from_connect(it: dict) -> Track:
        dur_ms = it.get("duration_ms")
        artists, artist_ids = clean_artists(it.get("artists"), it.get("artist_ids"))
        return Track(
            video_id=str(it["video_id"]),
            title=str(it.get("title") or ""),
            artists=artists,
            artist_ids=artist_ids,
            album=it.get("album"),
            duration=float(dur_ms) / 1000.0 if dur_ms else None,
            thumbnail=it.get("thumb"),
        )

    def _connect_queue_payload(self) -> dict:
        """A window of the queue around the current track, never the whole list: the message cap is 256 KiB on both
        ends and 1000 items of ~330 B exceed it, which used to kill the connection. ``offset`` is the absolute index
        of the first item so ``index`` can be published relative to the window (the broker keeps only ``context`` and
        ``items``, so there is no field to carry the offset over the wire)."""
        with self._lock:
            n = len(self.queue)
            if n <= QUEUE_WINDOW:
                start = 0
            else:
                start = min(max(0, self.index - QUEUE_BEFORE), n - QUEUE_WINDOW)
            items = [self._track_to_connect(t) for t in self.queue[start:start + QUEUE_WINDOW]]
            payload = {"context": self.context or "", "items": items, "offset": start}
            # Hard guard for unusually long titles/thumbs: drop from the far tail, then from the far head, but never
            # the current track itself.
            cur = self.index - start if 0 <= self.index < n else 0
            if _wire_size(payload) > QUEUE_MAX_BYTES:
                while len(items) > 1 and _wire_size(payload) > QUEUE_MAX_BYTES:
                    if cur < len(items) - 1:
                        items.pop()
                    elif cur > 0:
                        items.pop(0)
                        cur -= 1
                        start += 1
                    else:
                        break
                payload["offset"] = start
            self._queue_offset = start
            return payload

    def _remote_index(self, i: int) -> int:
        """Other devices see only the published window, so their ``jump``/``remove`` indices are window-relative."""
        with self._lock:
            return int(i) + self._queue_offset

    def _playback_metadata(self) -> dict | None:
        track, audio = self.current_track(), self.engine.current()
        if track is None or audio is None or audio.track.video_id != track.video_id:
            return None
        metadata = {}
        if duration := audio.duration or track.duration:
            metadata["duration_ms"] = round(duration * 1000)
        if audio.stream is not None:
            stream = audio.stream.public()
            metadata["stream"] = {"codec": stream["codec"][:24], "kbps": stream["kbps"] or 0,
                                  "premium": stream["premium"]}
        focus_device = self.renderer.status.get("device")
        if self.inst_on and focus_device:
            metadata["focus"] = {"label": str(focus_device)[:64], "ready": self.engine.inst_active()}
        return metadata or None

    def _publish_connect(self, include_queue: bool = False, sync: bool = False,
                         *, action_ts: int | None = None, force_last_action: bool = False) -> None:
        conn = self.connect
        if conn is None:
            return
        if not conn.connected:
            return
        if self._is_remote() and not force_last_action:
            return
        with self._lock:
            cur = self.current_track()
            idx = self.index if 0 <= self.index < len(self.queue) else -1
            # The other devices hold only the published window: when the current track nears its edge (a long queue
            # played on), slide the window with it, or they would lose the current track.
            if not include_queue and idx >= 0 and len(self.queue) > QUEUE_WINDOW:
                lo = self._queue_offset + 5 if self._queue_offset > 0 else 0
                end = self._queue_offset + QUEUE_WINDOW
                hi = end - 5 if end < len(self.queue) else end
                if not lo <= idx < hi:
                    include_queue = True
            q_payload = self._connect_queue_payload() if include_queue else None
            offset = self._queue_offset
        q_opt = self.settings.audio_quality if self.settings.audio_quality in ("auto", "high", "low") else "auto"
        patch = {
            "track_id": cur.video_id if cur else None,
            # Relative to the published window: that is the queue the other devices hold.
            "index": idx - offset if idx >= 0 else -1,
            "position_ms": max(0, int(self.engine.transport_position() / SR * 1000)),
            "is_playing": bool(self.engine.playing),
            "volume": round(float(self.engine.volume), 4),
            "vocal_off": bool(self.inst_on),
            "quality": q_opt,
            "repeat": getattr(self, "repeat", "off"),
            "shuffle": bool(getattr(self, "shuffle", False)),
        }
        if conn.buffering_clock:
            self._last_connect_buffering = patch["is_playing"] and self.engine.buffering
            patch["is_buffering"] = self._last_connect_buffering
        if conn.playback_metadata:
            self._last_connect_metadata = self._playback_metadata()
            patch["playback_meta"] = self._last_connect_metadata
        self._last_checkpoint = time.monotonic()
        if sync:
            conn.publish_state(patch, q_payload, action_ts=action_ts, force_last_action=force_last_action)
        else:
            conn.publish_state_async(patch, q_payload, action_ts=action_ts, force_last_action=force_last_action)

    # -- helpers --------------------------------------------------------------------------------------------------
    def toast(self, text: str, kind: str = "info") -> None:
        self._toasts.append({"text": text, "kind": kind, "id": time.monotonic_ns()})

    def current_track(self) -> Track | None:
        with self._lock:
            return self.queue[self.index] if 0 <= self.index < len(self.queue) else None

    def _neighbours(self) -> tuple[Track | None, Track | None, Track | None]:
        q, i = self.queue, self.index
        prev = q[i - 1] if i > 0 else None
        cur = q[i] if 0 <= i < len(q) else None
        nxt = q[i + 1] if i + 1 < len(q) else None
        return prev, cur, nxt

    def _sync_roles(self) -> None:
        """Keep prev/cur/next in RAM, wire the engine and the renderer to them."""
        prev, cur, nxt = self._neighbours()
        self.cache.keep({t.video_id for t in (prev, cur, nxt) if t})
        cur_ta = self.cache.get(cur.video_id) if cur else None
        nxt_ta = self.cache.get(nxt.video_id) if nxt else None
        self.engine.set_next(nxt_ta)
        self.renderer.set_tracks(cur_ta, nxt_ta)

    # -- playback -------------------------------------------------------------------------------------------------
    def play_list(self, tracks: list[Track], start: int = 0, context: str | None = None,
                  at_seconds: float = 0.0, play: bool = True, _local: bool = False,
                  selection_meta: dict | None = None, _origin: str = "pc_local") -> None:
        if not tracks:
            return
        if not _local and self._is_remote():
            idx = max(0, min(start, len(tracks) - 1))
            # The same window as for our own queue: 1000 items do not fit the 256 KiB message cap.
            lo = 0 if len(tracks) <= QUEUE_WINDOW else min(max(0, idx - QUEUE_BEFORE), len(tracks) - QUEUE_WINDOW)
            q = {"context": context or "",
                 "items": [self._track_to_connect(t) for t in tracks[lo:lo + QUEUE_WINDOW]]}
            idx -= lo
            self.connect.send_cmd_async("set_queue", {
                "queue": q, "index": idx, "position_ms": max(0, int(at_seconds * 1000)), "play": bool(play),
            })
            return
        with self._lock:
            self.queue = list(tracks)
            self.index = max(0, min(start, len(tracks) - 1))
            self.context = context
            self._radio_for = None
            self._radio_gen += 1
            self.queue_ver += 1
            picked = self.queue[self.index]
        meta = selection_meta if isinstance(selection_meta, dict) else {}
        self._note_choice(
            picked,
            source=str(meta.get("source") or (context or "unknown")),
            origin=_origin,
            mood_category_id=meta.get("moodCategoryId"),
            prompted=bool(meta.get("prompted", False)),
        )
        if (r := getattr(self, "renderer", None)) is not None:
            r.set_local_active(True)
        self._go(self.index, at_seconds, play, include_queue=True)

    def play_track(self, track: Track, selection_meta: dict | None = None) -> None:
        """A single song: play it, then continue with its radio (like YouTube Music)."""
        self.play_list([track], 0, context="radio", selection_meta=selection_meta)

    def _go(self, i: int, at_seconds: float = 0.0, play: bool = True, include_queue: bool = False) -> None:
        if (r := getattr(self, "renderer", None)) is not None:
            r.set_local_active(True)
        with self._lock:
            if not 0 <= i < len(self.queue):
                return
            self.index = i
            self.queue_ver += 1
            track = self.queue[i]
            log.info("play %s «%s»", track.video_id, track.title)
            ta = self.cache.ensure(track)
            self._sync_roles()
            start_frame = int(max(0.0, at_seconds) * SR)
            if ta.complete and ta.decoded > 0:
                start_frame = min(start_frame, max(0, ta.decoded - 1))
            self.engine.load(ta, start_frame, play=play)
            self._prefetch_for = None
        self._after_change(include_queue=include_queue)
        if self.context != "downloads":
            self._refresh_metadata(track)

    def _refresh_metadata(self, track: Track) -> None:
        """Re-fetch one track's metadata in the background after it starts: saved/Connect queues from older builds
        may still carry localized artist names or a YouTube count row in artists."""
        info = getattr(self.provider, "track_info", None)
        if info is None:
            return

        def work() -> None:
            try:
                fresh = info(track.video_id)
            except Exception as e:  # noqa: BLE001 - metadata refresh must never break playback
                log.debug("track info refresh failed for %s: %s", track.video_id, e)
                return
            if not isinstance(fresh, dict) or not fresh.get("videoId"):
                return
            artists, artist_ids = clean_artists(fresh.get("artists"), fresh.get("artistIds"))
            updates = {
                "title": fresh.get("title"),
                "album": fresh.get("album"),
                "album_id": fresh.get("albumId"),
                "thumbnail": fresh.get("thumb"),
                "duration": fresh.get("duration"),
            }
            changed = False
            with self._lock:
                if not any(t is track for t in self.queue):
                    return
                for attr, new in updates.items():
                    if new in (None, "") or getattr(track, attr) == new:
                        continue
                    setattr(track, attr, new)
                    changed = True
                has_fresh_ids = any(artist_ids)
                if artists and track.artists != artists:
                    track.artists = artists
                    track.artist_ids = artist_ids if artist_ids else [""] * len(artists)
                    changed = True
                elif artists and has_fresh_ids and track.artist_ids != artist_ids:
                    track.artist_ids = artist_ids
                    changed = True
                current = self.current_track() is track
            if changed and current:
                log.info("refreshed metadata for %s: %s — %s", track.video_id, track.title, track.artist_line)
                self._presence()
                self._publish_connect(include_queue=True)

        threading.Thread(target=work, name="metadata", daemon=True).start()

    def _after_change(self, include_queue: bool = False) -> None:
        self._schedule_prefetch()
        self._maybe_extend_radio()
        self._presence()
        self._publish_connect(include_queue=include_queue)

    def _schedule_prefetch(self) -> None:
        with self._lock:
            _prev, cur, nxt = self._neighbours()
            if cur is None or nxt is None or self._prefetch_for == nxt.video_id:
                return
            self._prefetch_for = nxt.video_id
            cur_ta = self.cache.get(cur.video_id)

        def work() -> None:
            # Let the current track have the bandwidth first, then fetch the next one.
            deadline = time.monotonic() + 20
            while cur_ta is not None and not cur_ta.complete and time.monotonic() < deadline:
                time.sleep(0.25)
            with self._lock:
                _prev2, cur2, nxt2 = self._neighbours()
                if nxt2 is None or nxt2.video_id != nxt.video_id:
                    return
                self.cache.ensure(nxt2)
                self._sync_roles()

        threading.Thread(target=work, name="prefetch", daemon=True).start()

    def _maybe_extend_radio(self) -> None:
        with self._lock:
            if getattr(self, "context", None) == "downloads":
                return
            cur = self.current_track()
            if cur is None or len(self.queue) - self.index > 3 or self._radio_for == cur.video_id:
                return
            self._radio_for = cur.video_id
            seed = cur.video_id
            gen = self._radio_gen

        def work() -> None:
            try:
                more = self.provider.radio(seed)
            except Exception as e:  # noqa: BLE001
                log.warning("radio: %s", e)
                return
            with self._lock:
                if gen != self._radio_gen:
                    return
                added = dedupe_tracks(more, existing=self.queue)
                if not added:
                    return
                self.queue.extend(added)
                self.queue_ver += 1
            self._schedule_prefetch()
            self._publish_connect(include_queue=True)

        threading.Thread(target=work, name="radio", daemon=True).start()

    def _events(self) -> None:
        while True:
            kind, ta = self.engine.events.get()
            try:
                if kind == "advanced":
                    self._on_advanced(ta)
                elif kind == "ended":
                    self._on_ended(ta)
                elif kind == "switched":
                    self._presence()  # the new track is audible now: its own time and length
                elif kind == "buffer_stall":
                    from .netspeed import NET

                    NET.stall()
            except Exception:  # noqa: BLE001
                log.exception("player event %s", kind)

    def _on_advanced(self, ta: TrackAudio) -> None:
        self._failed_in_row = 0
        with self._lock:
            for j in range(self.index + 1, len(self.queue)):
                if self.queue[j].video_id == ta.track.video_id:
                    self.index = j
                    break
            self.queue_ver += 1
            self._prefetch_for = None
            self._sync_roles()
        self._note_choice(ta.track, source="autoplay", origin="pc_local")
        self._after_change()

    def _on_ended(self, ta: TrackAudio | None) -> None:
        if ta is not None and ta.error:
            self.toast(_("Не удалось воспроизвести «{t}»: {e}", t=ta.track.title, e=ta.error), "error")
            self._failed_in_row += 1
        else:
            self._failed_in_row = 0
        if self._failed_in_row >= MAX_FAILED_IN_ROW:
            # Offline (or YouTube refusing every stream) each track fails within seconds: going on would run through
            # the whole queue. Stop on the failed track instead; the next play starts counting again.
            self._failed_in_row = 0
            log.warning("%d tracks in a row failed: playback stopped", MAX_FAILED_IN_ROW)
            self.toast(_("Несколько треков подряд не загрузились, воспроизведение остановлено. Проверьте интернет"),
                       "error")
            self._presence()
            self._publish_connect()
            return
        with self._lock:
            n = len(self.queue)
            cur_idx = self.index
            rep = getattr(self, "repeat", "off")
            shuf = getattr(self, "shuffle", False)
        if n <= 0:
            self._presence()
            return
        note = getattr(self, "_note_choice", None)
        if rep == "one":
            if note is not None:
                note(self.current_track(), source="autoplay", origin="pc_local")
            self._go(max(0, cur_idx))
            return
        if shuf and n > 1:
            choices = [j for j in range(n) if j != cur_idx]
            nxt = random.choice(choices)
            if note is not None:
                note(self.queue[nxt] if 0 <= nxt < len(self.queue) else None, source="autoplay", origin="pc_local")
            self._go(nxt)
            return
        if cur_idx + 1 < n:
            if note is not None:
                note(self.queue[cur_idx + 1] if 0 <= cur_idx + 1 < len(self.queue) else None, source="autoplay", origin="pc_local")
            self._go(cur_idx + 1)
        elif rep == "all":
            if note is not None:
                note(self.queue[0] if self.queue else None, source="autoplay", origin="pc_local")
            self._go(0)
        else:
            self._presence()

    def _note_offline_action(self) -> None:
        conn = self.connect
        if conn is not None and conn.linked and not conn.connected:
            self._pending_offline_action_ts = int(time.time() * 1000)

    # -- commands -------------------------------------------------------------------------------------------------
    def toggle_play(self, _local: bool = False) -> None:
        if not _local and self._is_remote():
            st, _q = self.connect.snapshot_remote()
            if st.get("is_playing"):
                self.connect.send_cmd_async("pause")
            else:
                # Nothing plays on any device: the button pressed here plays here, not on the one that last played.
                self._transfer_here()
            return
        self._note_offline_action()
        if self.engine.cur is None:
            if self.queue:
                self._go(max(0, self.index), include_queue=True)
            return
        if self.engine.playing:
            self.engine.pause()
        else:
            self.engine.play()
        self._presence()
        self._publish_connect()

    def _transfer_here(self) -> None:
        """Take the account's place on this device and start it; the broker asks the other device to yield first."""
        connect = self.connect
        device_id = connect.device_id if connect is not None else None
        if not device_id:
            return

        def run() -> None:
            try:
                connect.transfer(device_id, play=True)
            except Exception as e:  # noqa: BLE001 - a refused transfer must not break the button
                log.warning("connect: taking playback here failed: %s", e)
                self.toast(_("Не удалось перевести воспроизведение"), "error")

        threading.Thread(target=run, name="connect-transfer", daemon=True).start()

    def next(self, _local: bool = False) -> None:
        if not _local and self._is_remote():
            self.connect.send_cmd_async("next")
            return
        self._note_offline_action()
        with self._lock:
            n = len(self.queue)
            cur_idx = self.index
            rep = getattr(self, "repeat", "off")
            shuf = getattr(self, "shuffle", False)
        if n <= 0:
            return
        if shuf and n > 1:
            target = random.choice([j for j in range(n) if j != cur_idx])
        elif cur_idx + 1 < n:
            target = cur_idx + 1
        elif rep == "all":
            target = 0
        else:
            return
        with self._lock:
            target_track = self.queue[target] if 0 <= target < len(self.queue) else None
        if not _local:
            self._note_choice(target_track, source="queue", origin="pc_local")
        self._go(target)

    def prev(self, _local: bool = False) -> None:
        if not _local and self._is_remote():
            self.connect.send_cmd_async("prev")
            return
        self._note_offline_action()
        if self.engine.position() > 3 * SR or self.index <= 0:
            self.seek(0, _local=True)
            return
        target = self.index - 1
        with self._lock:
            target_track = self.queue[target] if 0 <= target < len(self.queue) else None
        if not _local:
            self._note_choice(target_track, source="queue", origin="pc_local")
        self._go(target)

    def seek(self, seconds: float, _local: bool = False) -> None:
        if not _local and self._is_remote():
            args: dict = {"position_ms": max(0, int(seconds * 1000))}
            rstate, _q = self.connect.snapshot_remote()
            if tid := rstate.get("track_id"):
                args["track_id"] = tid
            self.connect.send_cmd_async("seek", args)
            return
        self._note_offline_action()
        self.engine.seek(int(max(0.0, seconds) * SR))
        self.renderer.poke()
        self._presence()
        self._publish_connect()

    def jump(self, i: int, _local: bool = False) -> None:
        if not _local and self._is_remote():
            _st, rq = self.connect.snapshot_remote()
            self.connect.send_cmd_async("jump", {"index": int(i), "queue_ver": int(rq.get("ver") or 0)})
            return
        self._note_offline_action()
        with self._lock:
            target_track = self.queue[i] if 0 <= i < len(self.queue) else None
        if not _local:
            self._note_choice(target_track, source="queue", origin="pc_local")
        self._go(i)

    def remove(self, i: int, _local: bool = False) -> bool:
        if not _local and self._is_remote():
            _st, rq = self.connect.snapshot_remote()
            self.connect.send_cmd_async("remove", {"index": int(i), "queue_ver": int(rq.get("ver") or 0)})
            return True
        self._note_offline_action()
        with self._lock:
            if not 0 <= i < len(self.queue) or i == self.index:
                return False
            self.queue.pop(i)
            if i < self.index:
                self.index -= 1
            self.queue_ver += 1
            self._prefetch_for = None
            self._sync_roles()
        self._schedule_prefetch()
        self._publish_connect(include_queue=True)
        return True

    def set_repeat(self, mode: str, _local: bool = False) -> None:
        mode = mode if mode in ("off", "all", "one") else "off"
        if not _local and self._is_remote():
            self.connect.send_cmd_async("set_repeat", {"mode": mode})
            return
        self._note_offline_action()
        self.repeat = mode
        self._publish_connect()

    def set_shuffle(self, on: bool, _local: bool = False) -> None:
        if not _local and self._is_remote():
            self.connect.send_cmd_async("set_shuffle", {"on": bool(on)})
            return
        self._note_offline_action()
        self.shuffle = bool(on)
        self._publish_connect()

    def play_next(self, track: Track, _local: bool = False) -> None:
        if not _local and self._is_remote():
            self.connect.send_cmd_async("play_next", {"item": self._track_to_connect(track)})
            self.toast(_("Следующим: {t}", t=track.title))
            return
        with self._lock:
            if not self.queue:
                if _local:
                    self.play_list([track], 0, context="radio", _local=True)
                else:
                    self.play_track(track)
                return
            # «Играть следующим»: the first track goes right after the current one, every next one after those
            # already added this way; the cursor is dropped when the track changes.
            cur = self.queue[self.index].video_id if 0 <= self.index < len(self.queue) else None
            at = self._next_insert_at
            if at is None or self._next_insert_track != cur or not 0 <= at <= len(self.queue):
                at = self.index + 1
            at = max(0, min(at, len(self.queue)))
            self.queue.insert(at, track)
            self._next_insert_at = at + 1
            self._next_insert_track = cur
            self.queue_ver += 1
            self._prefetch_for = None
            self._sync_roles()
        self._schedule_prefetch()
        self._publish_connect(include_queue=True)
        self.toast(_("Следующим: {t}", t=track.title))

    def enqueue(self, track: Track, _local: bool = False) -> None:
        if not _local and self._is_remote():
            self.connect.send_cmd_async("enqueue", {"item": self._track_to_connect(track)})
            self.toast(_("В очереди: {t}", t=track.title))
            return
        with self._lock:
            if not self.queue:
                if _local:
                    self.play_list([track], 0, context="radio", _local=True)
                else:
                    self.play_track(track)
                return
            self.queue.append(track)
            self.queue_ver += 1
        self._schedule_prefetch()
        self._publish_connect(include_queue=True)
        self.toast(_("В очереди: {t}", t=track.title))

    def _finish_focus_off(self) -> None:
        with self._lock:
            self._focus_off_timer = None
            if self.inst_on:
                return
        self.renderer.set_enabled(False)

    def set_instrumental(self, on: bool, _local: bool = False) -> None:
        if not _local and self._is_remote():
            self.connect.send_cmd_async("set_vocal_off", {"on": bool(on)})
            return
        self.inst_on = bool(on)
        self.engine.want_inst = self.inst_on
        with self._lock:
            if self._focus_off_timer is not None:
                self._focus_off_timer.cancel()
                self._focus_off_timer = None
        if self.inst_on:
            self.renderer.set_enabled(True)
        else:
            # Keep the renderer and its instrumental windows alive for one vocal fade (engine.INST_FADE_S):
            # dropping them immediately made the 1 s fade blend the original with silence (audible dip).
            timer = threading.Timer(1.25, self._finish_focus_off)
            timer.daemon = True
            with self._lock:
                self._focus_off_timer = timer
            timer.start()
        self.settings.update({"instrumental": self.inst_on})
        self._presence()
        self._publish_connect()

    def toggle_instrumental(self) -> None:
        if self._is_remote():
            st, _q = self.connect.snapshot_remote()
            self.connect.send_cmd_async("set_vocal_off", {"on": not bool(st.get("vocal_off"))})
            return
        self.set_instrumental(not self.inst_on)

    def requality(self, now: bool = False) -> None:
        """The audio quality changed: the next track is fetched again; with ``now`` the current one too, from the
        same moment (its stream address is cached, so only the audio itself is fetched again)."""
        with self._lock:
            _p, cur, nxt = self._neighbours()
            if nxt is not None:
                self.cache.drop(nxt.video_id)
                self._prefetch_for = None
                self._sync_roles()
            restart = now and cur is not None and self.engine.current() is not None
            if restart:
                at, playing = self.engine.position() / SR, bool(self.engine.playing)
                self.cache.drop(cur.video_id)
        if restart:
            self._go(self.index, at, playing)
        else:
            self._schedule_prefetch()

    def volume_now(self) -> float:
        """The volume the user hears: the active device's while this one is a remote control."""
        if self._is_remote():
            st = self.connect.snapshot_remote()[0]
            rv = st.get("volume")
            pending = getattr(self, "_pending_remote_vol", None)
            if pending is not None:
                target, base_rev, dev, expires = pending
                current_rev = int(st.get("rev") or 0)
                active_now = str(st.get("active_device_id") or "")
                device_changed = bool(dev) and active_now != str(dev)
                # Android rounds STREAM_MUSIC to its own step count (7/10/15 steps: up to ~0.071 on 7 steps).
                confirmed = (active_now == str(dev or "")
                             and current_rev != base_rev and rv is not None
                             and abs(float(rv) - target) <= 0.08)
                expired = time.monotonic() >= expires
                if confirmed or expired or device_changed:
                    lock = getattr(self, "_volume_lock", None)
                    if lock is not None:
                        with lock:
                            if self._pending_remote_vol is pending:
                                self._pending_remote_vol = None
                    if confirmed and rv is not None:
                        return float(rv)
                else:
                    return float(target)
            if rv is not None:
                return float(rv)
        return float(self.engine.volume)

    def _flush_remote_volume(self) -> None:
        with self._volume_lock:
            self._remote_vol_timer = None
            v = self._pending_remote_send
            self._pending_remote_send = None
            if v is None:
                return
            self._last_remote_vol_sent = time.monotonic()
        conn = self.connect
        if conn is not None and self._is_remote():
            args = {"volume": round(v, 4)}
            dev = conn.snapshot_remote()[0].get("active_device_id")
            if dev:
                args["expected_device_id"] = dev
            conn.send_cmd_async("set_volume", args)

    def _flush_local_volume(self) -> None:
        with self._volume_lock:
            self._local_vol_timer = None
        conn = self.connect
        if conn is not None and conn.connected and not self._is_remote():
            try:
                active = bool(conn.is_active_device)
            except Exception:  # noqa: BLE001 - server-side flags must never break a slider
                active = False
            if active:
                self._publish_connect()

    def set_volume(self, v: float, commit: bool = False, _local: bool = False) -> None:
        if isinstance(v, bool):
            return
        try:
            value = float(v)
        except (TypeError, ValueError):
            return
        if not math.isfinite(value):
            return
        value = min(1.0, max(0.0, value))
        if not _local and self._is_remote():
            conn = self.connect
            if conn is None:
                return
            st = conn.snapshot_remote()[0]
            dev = st.get("active_device_id")
            now = time.monotonic()
            with self._volume_lock:
                self._pending_remote_vol = (value, int(st.get("rev") or 0), dev, now + 1.2)
                self._pending_remote_send = value
                if commit:
                    self._pending_remote_send = None
                    if self._remote_vol_timer is not None:
                        self._remote_vol_timer.cancel()
                        self._remote_vol_timer = None
                    self._last_remote_vol_sent = now
                    send_now = value
                else:
                    elapsed = now - self._last_remote_vol_sent
                    if elapsed >= 0.12:
                        self._last_remote_vol_sent = now
                        send_now = self._pending_remote_send
                        self._pending_remote_send = None
                    else:
                        send_now = None
                        if self._remote_vol_timer is None:
                            timer = threading.Timer(0.12 - elapsed, self._flush_remote_volume)
                            timer.daemon = True
                            self._remote_vol_timer = timer
                            timer.start()
            if send_now is not None:
                args = {"volume": round(send_now, 4)}
                if dev:
                    args["expected_device_id"] = dev
                conn.send_cmd_async("set_volume", args)
            return
        self.engine.volume = value
        if commit:
            with self._volume_lock:
                if self._local_vol_timer is not None:
                    self._local_vol_timer.cancel()
                    self._local_vol_timer = None
            self.settings.update({"volume": self.engine.volume})
            conn = self.connect
            if conn is not None and conn.connected and not self._is_remote():
                try:
                    active = bool(conn.is_active_device)
                except Exception:  # noqa: BLE001
                    active = False
                if active:
                    self._publish_connect()
        else:
            with self._volume_lock:
                if self._local_vol_timer is None:
                    timer = threading.Timer(0.12, self._flush_local_volume)
                    timer.daemon = True
                    self._local_vol_timer = timer
                    timer.start()

    # -- Connect callbacks (remote cmd / yield / take) -------------------------------------------------------------
    def handle_connect_cmd(self, action: str, args: dict) -> tuple[bool, str | None]:
        if action == "play":
            if self.engine.cur is None and self.queue:
                self._go(max(0, self.index), play=True)
            else:
                self.engine.play()
                self._presence()
                self._publish_connect()
            return True, None
        if action == "pause":
            self.engine.pause()
            self._presence()
            self._publish_connect()
            return True, None
        if action == "seek":
            track_id = args.get("track_id")
            cur = self.current_track()
            if track_id and (cur is None or cur.video_id != track_id):
                return False, "track_changed"
            self.seek(float(args.get("position_ms") or 0) / 1000.0, _local=True)
            return True, None
        if action == "next":
            self._note_choice(None, source="remote", origin="remote_phone")
            self.next(_local=True)
            return True, None
        if action == "prev":
            self._note_choice(None, source="remote", origin="remote_phone")
            self.prev(_local=True)
            return True, None
        if action == "jump":
            if (qv := args.get("queue_ver")) is not None and self.connect is not None:
                if int(qv) != int(self.connect.snapshot_remote()[1].get("ver") or 0):
                    return False, "stale_queue"
            idx = self._remote_index(int(args.get("index") or 0))
            with self._lock:
                if not 0 <= idx < len(self.queue):
                    return False, "invalid_index"
                target_track = self.queue[idx]
            self._note_choice(target_track, source="remote", origin="remote_phone")
            self.jump(idx, _local=True)
            return True, None
        if action == "remove":
            if (qv := args.get("queue_ver")) is not None and self.connect is not None:
                if int(qv) != int(self.connect.snapshot_remote()[1].get("ver") or 0):
                    return False, "stale_queue"
            idx = self._remote_index(int(args.get("index") or 0))
            return (True, None) if self.remove(idx, _local=True) else (False, "invalid_index")
        if action == "enqueue":
            it = args.get("item")
            if isinstance(it, dict) and it.get("video_id"):
                self.enqueue(self._track_from_connect(it), _local=True)
                return True, None
            return False, "bad item"
        if action == "play_next":
            it = args.get("item")
            if isinstance(it, dict) and it.get("video_id"):
                self.play_next(self._track_from_connect(it), _local=True)
                return True, None
            return False, "bad item"
        if action == "set_volume":
            raw = args.get("volume")
            if isinstance(raw, bool):
                return False, "bad volume"
            try:
                value = float(raw)
            except (TypeError, ValueError):
                return False, "bad volume"
            if not math.isfinite(value):
                return False, "bad volume"
            self.set_volume(value, commit=True, _local=True)
            return True, None
        if action == "set_vocal_off":
            self.set_instrumental(bool(args.get("on")), _local=True)
            return True, None
        if action == "set_quality":
            q = str(args.get("quality") or "auto")
            if q in ("auto", "high", "low"):
                self.settings.update({"audio_quality": q})
                self.requality(now=True)
                self._publish_connect()
                return True, None
            return False, "bad quality"
        if action == "set_repeat":
            mode = str(args.get("mode") or "off")
            if mode not in ("off", "all", "one"):
                return False, "bad repeat"
            self.set_repeat(mode, _local=True)
            return True, None
        if action == "set_shuffle":
            if "on" not in args or not isinstance(args["on"], bool):
                return False, "bad shuffle"
            self.set_shuffle(bool(args["on"]), _local=True)
            return True, None
        if action == "set_queue":
            qb = args.get("queue") or {}
            items = [self._track_from_connect(it) for it in (qb.get("items") or []) if isinstance(it, dict) and it.get("video_id")]
            if not items:
                return False, "empty queue"
            idx = int(args.get("index") or 0)
            pos_s = float(args.get("position_ms") or 0) / 1000.0
            play = bool(args.get("play", True))
            self.play_list(items, idx, qb.get("context"), at_seconds=pos_s, play=play, _local=True, _origin="remote_phone")
            return True, None
        return False, "unsupported action"

    def handle_connect_yield(self) -> dict:
        if (r := getattr(self, "renderer", None)) is not None:
            r.set_local_active(False)
        pos_ms = max(0, int(self.engine.transport_position() / SR * 1000))
        with self._lock:
            cur = self.current_track()
            if cur is None:
                return {}
            idx = self.index if 0 <= self.index < len(self.queue) else -1
            q_payload = self._connect_queue_payload() if self.queue else None
            offset = self._queue_offset
        if self.engine.playing:
            self.engine.pause()
        self._presence()
        out = {"position_ms": pos_ms, "is_playing": False, "track_id": cur.video_id,
               "index": idx - offset if idx >= 0 else -1}
        if q_payload is not None:
            out["queue"] = q_payload
        return out

    def handle_connect_take(self, state: dict, queue: dict, play: bool) -> bool:
        if (r := getattr(self, "renderer", None)) is not None:
            r.set_local_active(True)
        if "vocal_off" in state:
            self.set_instrumental(bool(state["vocal_off"]), _local=True)
        # Ear safety: do not copy the previous device's volume here; this PC keeps its own output level.
        lock = getattr(self, "_volume_lock", None)
        if lock is not None:
            with lock:
                self._pending_remote_vol = None
                self._pending_remote_send = None
                if getattr(self, "_remote_vol_timer", None) is not None:
                    self._remote_vol_timer.cancel()
                    self._remote_vol_timer = None
        if state.get("repeat") in ("off", "all", "one"):
            self.repeat = str(state["repeat"])
        if "shuffle" in state:
            self.shuffle = bool(state["shuffle"])
        items = [item for item in queue.get("items") or [] if isinstance(item, dict) and item.get("video_id")]
        pos_s = max(0.0, float(state.get("position_ms") or 0) / 1000.0)
        idx = _remote_track_index(items, state)
        if idx >= 0:
            self.play_list([self._track_from_connect(item) for item in items], idx, queue.get("context"), at_seconds=pos_s, play=play, _local=True)
            return True
        if state.get("track_id"):
            tr = Track(video_id=str(state["track_id"]), title=str(state.get("title") or state["track_id"]))
            self.play_list([tr], 0, queue.get("context"), at_seconds=pos_s, play=play, _local=True)
            return True
        self._publish_connect()
        return False

    def like(self, video_id: str, on: bool) -> None:
        self.provider.rate(video_id, on)
        with self._lock:
            for t in self.queue:
                if t.video_id == video_id:
                    t.like_status = "LIKE" if on else "INDIFFERENT"
            self.queue_ver += 1

    # -- presence -------------------------------------------------------------------------------------------------
    def _presence(self) -> None:
        track = self.current_track()
        ta = self.engine.current()
        here = ta is not None and track is not None and ta.track.video_id == track.video_id
        if self.smtc is not None:
            shown = track if (ta is not None or self.engine.playing) else None
            self.smtc.show(shown.title if shown else "", shown.artist_line if shown else "",
                           (shown.album or "") if shown else "", self.engine.playing)
        if self.presence is None:
            return
        # Right after «next» the engine may still be fading out the old track: show the new one from 0:00.
        self.presence.show(
            track if (ta is not None or self.engine.playing) else None,
            playing=self.engine.playing,
            position=self.engine.position() / SR if here else 0.0,
            duration=(ta.duration if here else None) or (track.duration if track else None),
            instrumental=self.inst_on,
        )

    def _log_remote_playback(self, rstate: dict) -> None:
        """One line per change of what the other device reports (stream quality, Focus source): the log is the only
        history of it, the broker keeps just the latest state."""
        meta = rstate.get("playback_meta") or {}
        stream, focus = meta.get("stream") or {}, meta.get("focus") or {}
        key = (rstate.get("track_id"), stream.get("codec"), stream.get("kbps"), stream.get("premium"),
               focus.get("label"), focus.get("ready"), bool(rstate.get("vocal_off")))
        if key == getattr(self, "_last_remote_diag", None):
            return
        self._last_remote_diag = key
        log.info("remote %s: %s stream %s %s kbps%s; focus %s",
                 rstate.get("track_id") or "-", "playing" if rstate.get("is_playing") else "paused",
                 stream.get("codec") or "?", stream.get("kbps") or "?", " premium" if stream.get("premium") else "",
                 ("%s%s" % (focus.get("label"), "" if focus.get("ready") else " (not ready)")) if focus
                 else ("on, no source reported" if rstate.get("vocal_off") else "off"))

    def handle_connect_remote_state(self, rstate: dict, rqueue: dict | None) -> None:
        offline_ts = getattr(self, "_pending_offline_action_ts", 0)
        if offline_ts > 0 and self.connect is not None and self.connect.connected:
            self._pending_offline_action_ts = 0
            remote_ts = int(rstate.get("last_action_ts") or 0)
            if offline_ts > remote_ts and self.queue:
                threading.Thread(
                    target=self._publish_connect,
                    kwargs={"include_queue": True, "action_ts": offline_ts, "force_last_action": True},
                    name="connect-offline-win",
                    daemon=True,
                ).start()
                return
        if rqueue is not None and not self._server_session_checked and self.connect is not None:
            # Only the first welcome of a run (a queue arrives with it); reconnects never re-adopt.
            self._server_session_checked = True
            threading.Thread(target=self._adopt_server_session, args=(dict(rstate), dict(rqueue)),
                             name="connect-resume", daemon=True).start()
        remote = False
        with self._lock:
            conn = self.connect
            if conn is None:
                return
            remote = self._is_remote()
            if remote:
                self._log_remote_playback(rstate)
                if self.engine.playing and rstate.get("is_playing"):
                    self.engine.pause()
                    self._presence()
                    dev = conn.remote_device()
                    if dev and dev.get("name"):
                        self.toast(_("Играет на {d}", d=dev["name"]))
        if not remote:
            lock = getattr(self, "_volume_lock", None)
            if lock is not None:
                with lock:
                    self._pending_remote_vol = None
                    self._pending_remote_send = None
                    if getattr(self, "_remote_vol_timer", None) is not None:
                        self._remote_vol_timer.cancel()
                        self._remote_vol_timer = None
        if (r := getattr(self, "renderer", None)) is not None:
            r.set_local_active(not remote)


    def _adopt_server_session(self, state: dict, queue: dict) -> None:
        """Cold start: continue where the account stopped (track, moment, queue), paused. The broker keeps that
        state and froze the position when the device that played went away, so nothing advanced meanwhile.

        Skipped when this run already has a queue (an update resume, a click), and when another online device holds
        the session (this PC is then its remote, which already shows that track).
        """
        try:
            with self._lock:
                if self.queue:
                    return
            if self._is_remote():
                return
            items = [it for it in queue.get("items") or [] if isinstance(it, dict) and it.get("video_id")]
            idx = _remote_track_index(items, state)
            if idx < 0:
                return
            tracks = [self._track_from_connect(it) for it in items]
            pos = max(0, int(state.get("position_ms") or 0)) / 1000.0
            dur = tracks[idx].duration or 0.0
            if dur and pos >= dur - 1.0:
                pos = 0.0  # it had played to the end: start that track over rather than at its last second
            log.info("continuing the account session: %s at %.0f s, %d tracks, paused",
                     tracks[idx].video_id, pos, len(tracks))
            self.play_list(tracks, idx, queue.get("context") or None, at_seconds=pos, play=False, _local=True, _origin="remote_phone")
        except Exception:  # noqa: BLE001 - a session that cannot be continued just starts empty
            log.exception("continue the account session")


    # -- UI state -------------------------------------------------------------------------------------------------
    def _remote_display_track(self, state: dict, queue: dict, local: Track | None, position: float):
        desired = state.get("track_id")
        items = [item for item in queue.get("items") or [] if isinstance(item, dict) and item.get("video_id")]
        index = _remote_track_index(items, state)
        with self._lock:
            saved = self._remote_display
            if index >= 0:
                track = self._track_from_connect(items[index])
            elif saved and saved[0].video_id == desired:
                track = saved[0]
            elif local and local.video_id == desired:
                track = local
            elif saved and saved[0].video_id != desired:
                return saved, index, False
            elif local is not None:
                return (local, self.engine.transport_position() / SR, local.duration or 0.0), index, False
            else:
                return (None, 0.0, 0.0), index, False
            duration = ((state.get("playback_meta") or {}).get("duration_ms") or 0) / 1000
            duration = duration or track.duration or (saved[2] if saved and saved[0].video_id == desired else 0.0)
            self._remote_display = (track, min(duration, position) if duration > 0 else position, duration)
            return self._remote_display, index, True

    def state(self) -> dict:
        eng = self.engine
        ta = eng.current()
        track = self.current_track()
        toasts = []
        while self._toasts:
            toasts.append(self._toasts.popleft())
        conn = self.connect
        conn_st = conn.status() if conn is not None else None
        if self._is_remote():
            rst, rq = conn.snapshot_remote()
            display, idx, matches = self._remote_display_track(rst, rq, track, conn.interpolated_position_ms() / 1000.0)
            remote_track, pos_s, dur = display
            metadata = (rst.get("playback_meta") or {}) if matches else {}
            stream = metadata.get("stream")
            if stream:
                stream = {**stream, "label": f'{stream["codec"]} {stream["kbps"]}' if stream["kbps"] else stream["codec"]}
            focus = metadata.get("focus") if rst.get("vocal_off") else None
            return {
                "track": remote_track.to_dict() if remote_track else None,
                "playing": matches and bool(rst.get("is_playing")),
                "pos": pos_s,
                "dur": dur,
                "load": {"state": "ready", "waiting": True} if rst.get("is_buffering") else None,
                "inst": bool(rst.get("vocal_off")),
                "instHere": bool(focus and focus["ready"]),
                "playbackFocus": focus,
                "instProgress": 0.0,
                "instRanges": [],
                "loaded": dur,
                "volume": float(rst.get("volume") if rst.get("volume") is not None else eng.volume),
                "repeat": str(rst.get("repeat") or "off"),
                "shuffle": bool(rst.get("shuffle")),
                "queueVer": int(rq.get("ver") or 0),
                "index": idx,
                "render": dict(self.renderer.status),
                "ramMB": round(self.cache.memory_bytes() / 1e6),
                "stream": stream,
                "toasts": toasts,
                "connect": conn_st,
            }
        with self._lock:
            self._remote_display = None
        st = {
            "track": track.to_dict() if track else None,
            "playing": bool(eng.playing),
            "pos": eng.position() / SR,
            "outLatency": round(eng.output_latency(), 3),  # the clip follows what is heard (app.js clipSurface)
            "dur": None,
            "load": None,
            "inst": self.inst_on,
            "instHere": eng.inst_active(),
            "playbackFocus": None,
            "instProgress": 0.0,
            "instRanges": [],
            "loaded": 0.0,
            "volume": eng.volume,
            "repeat": getattr(self, "repeat", "off"),
            "shuffle": getattr(self, "shuffle", False),
            "queueVer": self.queue_ver,
            "index": self.index,
            "render": dict(self.renderer.status),
            "ramMB": round(self.cache.memory_bytes() / 1e6),
            "stream": None,
            "toasts": toasts,
            "connect": conn_st,
        }
        if ta is not None and track is not None and ta.track.video_id == track.video_id:
            dur = ta.duration or track.duration or 0
            st["dur"] = dur
            pos = eng.position()
            ahead = ta.ready_ahead(pos)
            st["loaded"] = max(ta.decoded, pos + ahead) / SR
            st["instProgress"] = ta.inst_progress()
            with ta.lock:
                st["instRanges"] = ta.plan.ranges(ta.decoded if ta.complete else int(dur * SR))[:64]
            waiting = (ahead <= 0 and not ta.complete) or bool(getattr(eng, "buffering", False))
            st["load"] = {
                "state": ta.state,
                "waiting": waiting,
                "adLeft": max(0.0, ta.ad_until - time.time()) if ta.state == "ad" else 0.0,
                "error": ta.error,
            }
            if ta.stream is not None:
                st["stream"] = ta.stream.public()
            if self.inst_on and (device := self.renderer.status.get("device")):
                st["playbackFocus"] = {"label": device, "ready": st["instHere"]}
        return st

    def snapshot(self) -> dict | None:
        """What is playing, to continue after a restart (an update)."""
        with self._lock:
            if not self.queue or not 0 <= self.index < len(self.queue):
                return None
            return {"tracks": [t.to_dict() for t in self.queue], "index": self.index, "context": self.context,
                    "pos": self.engine.position() / SR, "playing": bool(self.engine.playing), "at": time.time()}

    def restore(self, snap: dict) -> None:
        tracks = [Track.from_dict(t) for t in snap.get("tracks") or [] if isinstance(t, dict) and t.get("videoId")]
        if not tracks:
            return
        self.play_list(tracks, int(snap.get("index") or 0), snap.get("context"),
                       at_seconds=max(0.0, float(snap.get("pos") or 0) - 1.0), play=bool(snap.get("playing", True)))

    def queue_state(self) -> dict:
        if self._is_remote():
            rst, rq = self.connect.snapshot_remote()
            items = [item for item in rq.get("items") or [] if isinstance(item, dict) and item.get("video_id")]
            return {"ver": int(rq.get("ver") or 0), "index": _remote_track_index(items, rst), "context": rq.get("context"),
                    "tracks": [self._track_from_connect(item).to_dict() for item in items]}
        with self._lock:
            return {"ver": self.queue_ver, "index": self.index, "context": self.context,
                    "tracks": [t.to_dict() for t in self.queue]}


def _remote_track_index(items: list[dict], state: dict) -> int:
    desired = state.get("track_id")
    if not desired:
        return -1
    index = int(state.get("index") or 0)
    if 0 <= index < len(items) and items[index].get("video_id") == desired:
        return index
    return next((i for i, item in enumerate(items) if item.get("video_id") == desired), -1)
