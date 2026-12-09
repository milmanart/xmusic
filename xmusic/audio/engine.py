"""DualTrackAudioEngine: plays the original and the instrumental from RAM in lockstep.

The instrumental mode is a gain ``g`` between the two buffers (``out = orig * (1 - g) + inst * g``), so switching
never restarts or shifts anything: ``g`` ramps over 20 ms, sample by sample. Linear gain is right here because the
instrumental is part of the mix (correlated signals), so the level stays constant through the fade.

Where the instrumental is not rendered yet, the target gain is 0 and the engine stays on the original; as soon as
the segment under the playhead is ready it fades in by itself.
"""
from __future__ import annotations

import logging
import queue
import threading
import time
from collections import deque

import numpy as np

from .track_audio import SR, TrackAudio

log = logging.getLogger(__name__)

_I16 = np.float32(1.0 / 32768.0)
INST_FADE_S = 0.020
MASTER_FADE_S = 0.008
BUFFER_FADE_S = 0.030
START_BUFFER_S = 1.5
UNDERRUN_LOW_S = 0.5
UNDERRUN_RESUME_S = 3.0
INST_ENGAGE_S = 1.0
INST_DROP_S = 0.3
INST_REENGAGE_S = 2.0


class DualTrackAudioEngine:
    def __init__(self, device: str | None = None) -> None:
        self._lock = threading.Lock()
        self.events: "queue.Queue[tuple[str, TrackAudio | None]]" = queue.Queue()
        self.cur: TrackAudio | None = None
        self.nxt: TrackAudio | None = None
        self.pos = 0
        self.playing = False
        self.want_inst = False
        self.volume = 0.8
        self._g = 0.0
        self._g_step = 1.0 / (INST_FADE_S * SR)
        self._master = 0.0
        self._master_target = 0.0
        self._m_step = 1.0 / (MASTER_FADE_S * SR)
        self._pending: tuple | None = None  # ("seek", frame) | ("switch", TrackAudio, frame)
        self.buffering = False
        self._primed = False
        self._buf_paused = False
        self._buf_stalls = 0
        self._inst_engaged = False
        self._inst_dropped = False
        self.underflows = 0
        self.underflow_log: "deque[tuple[float, int]]" = deque(maxlen=50)  # (wall time, callback gap ms)
        self._last_cb = 0.0
        self._device = device or None
        self._stream = None
        self._closed = False
        # Serialises close-old/create/start of the output: set_device() and the watchdog both call _open() and must
        # never leave a second (invisible, still running) stream behind.
        self._open_lock = threading.Lock()
        self._watchdog = threading.Thread(target=self._watch, name="audio-watchdog", daemon=True)
        from .eq import Equalizer

        self.eq = Equalizer(SR)

    # -- stream ---------------------------------------------------------------------------------------------------
    def start(self) -> None:
        self._open()
        self._watchdog.start()

    def _open(self) -> None:
        with self._open_lock:
            if self._closed:
                return  # close() won the race (quit, update restart): the device must stay closed
            import sounddevice as sd

            if self._stream is not None:
                try:
                    self._stream.close(ignore_errors=True)
                except Exception:  # noqa: BLE001
                    pass
                self._stream = None
            kwargs = dict(samplerate=SR, channels=2, dtype="float32", callback=self._callback, latency=0.12)
            device = self._device
            if device is None:
                # Prefer shared-mode WASAPI (the Windows mixer resamples 44.1 kHz itself); fall back to the default.
                try:
                    api = next(i for i, h in enumerate(sd.query_hostapis()) if "WASAPI" in h["name"])
                    device = sd.query_hostapis(api)["default_output_device"]
                    kwargs["extra_settings"] = sd.WasapiSettings(autoconvert=True)
                except Exception:  # noqa: BLE001
                    device = None
            try:
                self._stream = sd.OutputStream(device=device, **kwargs)
            except Exception as e:  # noqa: BLE001 - any host API trouble: use the plain default device
                log.warning("WASAPI output failed (%s), using the default device", e)
                kwargs.pop("extra_settings", None)
                self._stream = sd.OutputStream(**kwargs)
            self._stream.start()
            self._last_cb = time.monotonic()
            log.info("audio out: %s", self._stream.device)

    def set_device(self, name: str | None) -> None:
        self._device = name or None
        self._open()

    def close(self) -> None:
        # The same lock as _open(), so a stream that is being created right now is closed instead of staying open.
        with self._open_lock:
            self._closed = True
            if self._stream is not None:
                self._stream.close(ignore_errors=True)

    def _watch(self) -> None:
        """Reopen the stream if the device vanished (headphones unplugged, driver reset)."""
        while not self._closed:
            time.sleep(2.0)
            if not self._closed and self._stream is not None and time.monotonic() - self._last_cb > 3.0:
                log.warning("audio callback stalled: reopening the output")
                try:
                    self._open()
                except Exception as e:  # noqa: BLE001
                    log.warning("reopen failed: %s", e)

    # -- control (any thread) -------------------------------------------------------------------------------------
    def _reset_track_state(self, ta: TrackAudio | None, start_frame: int) -> None:
        self._primed = False
        self._buf_paused = False
        self._buf_stalls = 0
        self._inst_dropped = False
        self._m_step = 1.0 / (MASTER_FADE_S * SR)
        if ta is not None and self.want_inst:
            avail = ta.inst_ahead(start_frame)
            rem = max(0, ta.decoded - start_frame)
            self._inst_engaged = avail >= int(INST_ENGAGE_S * SR) or (ta.complete and rem > 0 and avail >= rem)
        else:
            self._inst_engaged = False
        self._g = 1.0 if self._inst_engaged else 0.0

    def load(self, ta: TrackAudio, start_frame: int = 0, play: bool = True) -> None:
        """Switch to ``ta`` with a short fade, or straight away when nothing is playing."""
        with self._lock:
            self.playing = play
            if self.cur is None or self._master <= 0.0:
                self.cur, self.pos = ta, start_frame
                self._pending = None
                self._reset_track_state(ta, start_frame)
                self._master_target = 1.0 if play else 0.0
            else:
                # fade the old track out first; _apply_pending fades the new one in
                self._pending = ("switch", ta, start_frame)
                self._m_step = 1.0 / (MASTER_FADE_S * SR)
                self._master_target = 0.0

    def set_next(self, ta: TrackAudio | None) -> None:
        with self._lock:
            self.nxt = ta

    def play(self) -> None:
        with self._lock:
            if self.cur is not None:
                self.playing = True
                self._m_step = 1.0 / (MASTER_FADE_S * SR)
                self._master_target = 1.0

    def pause(self) -> None:
        with self._lock:
            self.playing = False
            self._m_step = 1.0 / (MASTER_FADE_S * SR)
            self._master_target = 0.0

    def seek(self, frame: int) -> None:
        with self._lock:
            switching = self._pending is not None and self._pending[0] == "switch"
            track = self._pending[1] if switching else self.cur
            if track is None:
                return
            max_frame = max(track.decoded - 1, int((track.track.duration or 0) * SR) - 1, 0)
            frame = max(0, min(int(frame), max_frame))
            if track.on_seek is not None and not track.has_pcm(frame, frame + 1):
                track.on_seek(frame)
            if switching:
                self._pending = ("switch", track, frame)
            elif self._master <= 0.0:
                self._pending = None
                self.pos = frame
                self._reset_track_state(track, frame)
                self._master_target = 1.0 if self.playing else 0.0
            else:
                self._pending = ("seek", frame)
                self._m_step = 1.0 / (MASTER_FADE_S * SR)
                self._master_target = 0.0

    def stop(self) -> None:
        with self._lock:
            self.cur = None
            self.nxt = None
            self.pos = 0
            self.playing = False
            self._primed = False
            self._buf_paused = False
            self._inst_engaged = False
            self._inst_dropped = False
            self._g = 0.0
            self._master = self._master_target = 0.0

    def position(self) -> int:
        return self.pos

    def output_latency(self) -> float:
        """Seconds between a frame leaving the engine (`pos`) and the speakers: what a video must lag `pos` by."""
        try:
            return max(0.0, float(self._stream.latency)) if self._stream is not None else 0.0
        except Exception:  # noqa: BLE001
            return 0.0

    def transport_position(self) -> int:
        with self._lock:
            if self._pending is not None:
                return self._pending[-1]
            return self.pos

    def current(self) -> TrackAudio | None:
        return self.cur

    def inst_active(self) -> bool:
        return self._g > 0.5

    # -- audio thread ---------------------------------------------------------------------------------------------
    def _callback(self, out, frames, _time, status) -> None:  # noqa: ANN001
        now = time.monotonic()
        gap = now - self._last_cb
        self._last_cb = now
        if status.output_underflow:
            self.underflows += 1
            self.underflow_log.append((time.time(), round(gap * 1000)))
        try:
            with self._lock:
                self._fill(out, frames)
            out[:] = self.eq.process(out)
        except Exception:  # noqa: BLE001 - never let the audio thread die
            log.exception("audio callback")
            out.fill(0)

    def _fill(self, out: np.ndarray, frames: int) -> None:
        filled = 0
        while filled < frames:
            cur = self.cur
            # Paused (or faded out with nothing pending): silence, position frozen.
            if cur is None or (self._master <= 0.0 and self._master_target <= 0.0 and self._pending is None and not self._buf_paused):
                out[filled:] = 0
                self._master = 0.0
                return
            if self._pending is not None and self._master <= 0.0:
                self._apply_pending()
                continue
            if self._pending is None and not self.playing and self._master <= 0.0:
                out[filled:] = 0
                self._master = 0.0
                return

            avail = cur.ready_ahead(self.pos)
            if not cur.complete and self._pending is None:
                if not self._primed:
                    if avail < int(START_BUFFER_S * SR):
                        self.buffering = True
                        self._master = 0.0
                        out[filled:] = 0
                        return
                    self._primed = True
                    self.buffering = False
                if self._buf_paused:
                    if avail >= int(UNDERRUN_RESUME_S * SR):
                        self._buf_paused = False
                        self.buffering = False
                        self._m_step = 1.0 / (MASTER_FADE_S * SR)
                        self._master_target = 1.0 if self.playing else 0.0
                    elif self._master <= 0.0 or avail <= 0:
                        self.buffering = True
                        self._master = 0.0
                        out[filled:] = 0
                        return
                elif self.playing and avail < int(UNDERRUN_LOW_S * SR):
                    self._buf_paused = True
                    self.buffering = True
                    self._buf_stalls += 1
                    if self._buf_stalls >= 2:
                        self.events.put(("buffer_stall", cur))
                    self._m_step = 1.0 / (BUFFER_FADE_S * SR)
                    self._master_target = 0.0
                    if avail <= 0:
                        self._master = 0.0
                        out[filled:] = 0
                        return
            else:
                if self._buf_paused:
                    self._buf_paused = False
                    self._m_step = 1.0 / (MASTER_FADE_S * SR)
                    self._master_target = 1.0 if self.playing else 0.0
                if cur.complete and self.pos < cur.decoded:
                    self._primed = True

            if avail <= 0:
                if self._pending is not None:
                    # No old samples remain to fade out. Apply the seek or switch now.
                    self._master = 0.0
                    self._apply_pending()
                    continue
                if cur.complete:
                    if not self._advance():
                        out[filled:] = 0
                        return
                    continue
                self.buffering = True
                out[filled:] = 0
                return
            if not self._buf_paused:
                self.buffering = False
            n = min(frames - filled, avail)
            if self._pending is not None or self._master_target <= 0.0:
                # Fading out (pause, buffer-pause, seek, switch): play exactly the fade, so no audio is skipped or repeated.
                n = min(n, max(1, int(np.ceil(self._master / self._m_step))))
            self._render(cur, out[filled : filled + n], n)
            filled += n

    def _apply_pending(self) -> None:
        kind = self._pending[0]
        if kind == "seek":
            self.pos = self._pending[1]
            self._primed = False
            self._buf_paused = False
            self._inst_dropped = False
        else:
            _, ta, frame = self._pending
            self.cur, self.pos = ta, frame
            self._reset_track_state(ta, frame)
            self.events.put(("switched", ta))
        self._pending = None
        cur = self.cur
        self._m_step = 1.0 / (MASTER_FADE_S * SR)
        if kind == "seek" and cur is not None:
            avail = cur.inst_ahead(self.pos)
            rem = max(0, cur.decoded - self.pos)
            self._inst_engaged = self.want_inst and (avail >= int(INST_ENGAGE_S * SR) or (cur.complete and rem > 0 and avail >= rem))
            self._g = 1.0 if self._inst_engaged else 0.0
        self._master_target = 1.0 if self.playing else 0.0

    def _advance(self) -> bool:
        """End of the current track: continue into the next one without a gap if it has audio."""
        ended = self.cur
        nxt = self.nxt
        if nxt is not None and nxt.decoded > 0 and not nxt.error:
            self.cur, self.nxt, self.pos = nxt, None, 0
            self._primed = nxt.complete or nxt.ready_ahead(0) >= int(START_BUFFER_S * SR)
            self._buf_paused = False
            self._buf_stalls = 0
            self._inst_dropped = False
            if self.want_inst:
                avail = nxt.inst_ahead(0)
                rem = nxt.decoded
                self._inst_engaged = avail >= int(INST_ENGAGE_S * SR) or (nxt.complete and rem > 0 and avail >= rem)
            else:
                self._inst_engaged = False
            if not self._inst_engaged:
                self._g = 0.0
            self.events.put(("advanced", nxt))
            return True
        self.playing = False
        self._master = self._master_target = 0.0
        self.events.put(("ended", ended))
        return False

    def _render(self, cur: TrackAudio, dst: np.ndarray, n: int) -> None:
        pos = self.pos
        plan = cur.plan
        step = plan.step
        # Instrumental hysteresis (§4.4): engage >= 1.0 s (or >= 2.0 s after a drop), drop < 0.3 s.
        if not self.want_inst:
            self._inst_engaged = False
            self._inst_dropped = False
        else:
            inst_avail = cur.inst_ahead(pos)
            rem = max(0, cur.decoded - pos)
            at_end = cur.complete and rem > 0 and inst_avail >= rem
            if self._inst_engaged:
                if not at_end and inst_avail < int(INST_DROP_S * SR):
                    self._inst_engaged = False
                    self._inst_dropped = True
            else:
                need = int((INST_REENGAGE_S if self._inst_dropped else INST_ENGAGE_S) * SR)
                if at_end or inst_avail >= need:
                    self._inst_engaged = True
                    self._inst_dropped = False

        with cur.lock:
            orig = cur.orig[pos : pos + n].astype(np.float32)
            # Pieces split at segment boundaries, each with its own target gain.
            pieces = []
            i = 0
            while i < n:
                seg_end = ((pos + i) // step + 1) * step
                m = min(n - i, seg_end - (pos + i))
                target = 1.0 if (self._inst_engaged and plan.is_ready(pos + i)) else 0.0
                pieces.append((i, m, target))
                i += m
            need_inst = self._g > 0.0 or any(t > 0.0 for _, _, t in pieces)
            inst = cur.inst_block(pos, n).astype(np.float32) if need_inst else None
        orig *= _I16
        if inst is None:
            mixed = orig
        else:
            inst *= _I16
            gains = np.empty(n, dtype=np.float32)
            g = self._g
            for start, m, target in pieces:
                if g == target:
                    gains[start : start + m] = g
                    continue
                direction = 1.0 if target > g else -1.0
                ramp = g + direction * self._g_step * np.arange(1, m + 1, dtype=np.float32)
                ramp = np.minimum(ramp, target) if direction > 0 else np.maximum(ramp, target)
                gains[start : start + m] = ramp
                g = float(ramp[-1])
            self._g = g
            gains = gains[:, None]
            mixed = orig * (1.0 - gains) + inst * gains
        # master fade (pause, seek, switch) and volume
        if self._master != self._master_target:
            direction = 1.0 if self._master_target > self._master else -1.0
            ramp = self._master + direction * self._m_step * np.arange(1, n + 1, dtype=np.float32)
            ramp = np.clip(ramp, 0.0, 1.0)
            ramp = np.minimum(ramp, self._master_target) if direction > 0 else np.maximum(ramp, self._master_target)
            self._master = float(ramp[-1])
            mixed = mixed * ramp[:, None]
        elif self._master != 1.0:
            mixed = mixed * self._master
        vol = self.volume * self.volume  # perceptual curve
        dst[:] = mixed * vol
        self.pos = pos + n
