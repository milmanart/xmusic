"""RAM-only audio of one track: the original (int16 stereo, 44.1 kHz), the instrumental for just the part being
listened to, and the render grid.

Nothing here touches the disk. The original of a 4-minute track is about 42 MB; the instrumental holds only the
segments around the playhead (~0.5 MB each) and drops what has been played.
"""
from __future__ import annotations

import logging
import math
import threading
import time
from typing import Callable

import numpy as np

from .bytestore import has_interval, merge_interval, run_end_at
from ..track import Track

log = logging.getLogger(__name__)

SR = 44100
_I16 = 1.0 / 32768.0
# The original lives in RAM for the whole listen, so a 10 h podcast/video would ask for ~6 GB (three tracks in the
# cache). Tracks longer than this are cut here: the first MAX_TRACK_SECONDS play, the rest is never buffered.
MAX_TRACK_SECONDS = 90 * 60
MAX_TRACK_FRAMES = MAX_TRACK_SECONDS * SR


class RenderPlan:
    """A fixed window grid over the whole track, so any part can be rendered first (seek, mid-track switch-on) and
    the result is identical to rendering the file front to back.

    * ``overlap >= 2``: periodic-Hann windows every ``chunk / overlap`` samples. They sum to ``overlap / 2`` at every
      sample, so segments are exact and seamless; a segment is final once all ``overlap`` windows over it ran.
    * ``overlap == 1``: windows overlap by the model's STFT edges only (``n_fft / 2`` on each side), which are thrown
      away; every window finalises one segment.
    """

    def __init__(self, chunk: int, n_fft: int, overlap: int) -> None:
        self.chunk = chunk
        self.overlap = max(1, int(overlap))
        if self.overlap == 1:
            self.trim = n_fft // 2
            self.step = chunk - 2 * self.trim
            self.lead = self.trim
            self.window = None
            self.norm = 1.0
        else:
            if chunk % self.overlap:
                raise ValueError("chunk must divide by overlap")
            self.trim = 0
            self.step = chunk // self.overlap
            self.lead = (self.overlap - 1) * self.step
            self.window = np.hanning(chunk + 1)[:-1].astype(np.float32)
            self.norm = self.overlap / 2.0
        self._acc: dict[int, np.ndarray] = {}
        self._contrib: dict[int, set[int]] = {}  # segment -> windows already folded into it
        self.ready = np.zeros(0, dtype=bool)
        self.ready_count = 0

    # -- geometry -------------------------------------------------------------------------------------------------
    def window_start(self, k: int) -> int:
        return k * self.step - self.lead

    def window_end(self, k: int) -> int:
        return self.window_start(k) + self.chunk

    def windows_of(self, seg: int) -> range:
        return range(seg, seg + self.overlap) if self.overlap > 1 else range(seg, seg + 1)

    def segments_for(self, frames: int) -> int:
        return max(1, math.ceil(frames / self.step))

    def ensure(self, n_segments: int) -> None:
        if len(self.ready) < n_segments:
            grown = np.zeros(n_segments, dtype=bool)
            grown[: len(self.ready)] = self.ready
            self.ready = grown

    def is_ready(self, frame: int) -> bool:
        j = frame // self.step
        return 0 <= j < len(self.ready) and bool(self.ready[j])

    # -- scheduling -----------------------------------------------------------------------------------------------
    def next_window(self, from_frame: int, upto_seg: int, decoded: int, complete: bool,
                    has_range: Callable[[int, int], bool] | None = None) -> int | None:
        """The first unrun window that the first unready segment in ``[from_frame, upto_seg)`` needs, provided its
        input is decoded. ``None`` when that part is ready or still waiting for audio."""
        j = max(0, from_frame // self.step)
        while j < upto_seg:
            if j < len(self.ready) and self.ready[j]:
                j += 1
                continue
            have = self._contrib.get(j, ())
            for k in self.windows_of(j):
                if k in have:
                    continue
                if has_range is not None:
                    if has_range(self.window_start(k), self.window_end(k)):
                        return k
                elif complete or self.window_end(k) <= decoded:
                    return k
                return None
            j += 1
        return None

    def drop(self, segments) -> None:
        """Forget segments (played, or the mode was switched off); they are computed again if needed."""
        for j in segments:
            if 0 <= j < len(self.ready) and self.ready[j]:
                self.ready[j] = False
                self.ready_count -= 1
            self._acc.pop(j, None)
            self._contrib.pop(j, None)

    # -- results --------------------------------------------------------------------------------------------------
    def add(self, k: int, y: np.ndarray, n_segments: int, write: Callable[[int, np.ndarray], None]) -> None:
        """Fold window ``k``'s output ``y`` (float32 ``[2, chunk]``) into its segments; ``write(seg, data)`` gets
        every segment that becomes final."""
        self.ensure(n_segments)
        if self.overlap == 1:
            if 0 <= k < n_segments and not self.ready[k]:
                self._finish(k, y[:, self.trim : self.trim + self.step], write)
            return
        y = y * self.window
        base = k - self.overlap + 1
        for i in range(self.overlap):
            j = base + i
            if j < 0 or j >= n_segments or self.ready[j]:
                continue
            have = self._contrib.setdefault(j, set())
            if k in have:
                continue
            have.add(k)
            part = y[:, i * self.step : (i + 1) * self.step]
            acc = self._acc.get(j)
            if acc is None:
                self._acc[j] = part.copy()
            else:
                acc += part
            if len(have) >= self.overlap:
                data = self._acc.pop(j) / self.norm
                self._contrib.pop(j, None)
                self._finish(j, data, write)

    def _finish(self, j: int, data: np.ndarray, write) -> None:
        write(j, data)
        self.ready[j] = True
        self.ready_count += 1

    def ranges(self, total_frames: int) -> list[tuple[float, float]]:
        """Ready parts as merged ``(start_s, end_s)`` pairs for the seek bar."""
        out: list[tuple[float, float]] = []
        start = None
        for j, r in enumerate(self.ready):
            if r and start is None:
                start = j
            elif not r and start is not None:
                out.append((start * self.step / SR, min(j * self.step, total_frames) / SR))
                start = None
        if start is not None:
            out.append((start * self.step / SR, min(len(self.ready) * self.step, total_frames) / SR))
        return out


class TrackAudio:
    def __init__(self, track: Track, plan: RenderPlan, est_seconds: float | None = None) -> None:
        self.track = track
        self.plan = plan
        self.lock = threading.RLock()
        seconds = est_seconds or track.duration or 240.0
        cap = min(int((max(seconds, 20.0) + 3.0) * SR), MAX_TRACK_FRAMES)
        self.orig = np.zeros((cap, 2), dtype=np.int16)
        self._capped = False  # the decoder ran past MAX_TRACK_SECONDS: the rest of the track is dropped
        self.inst: dict[int, np.ndarray] = {}  # segment -> int16 [step, 2], only around the playhead
        self.decoded = 0
        self._pcm_ranges: list[list[int]] = []
        self.on_seek: Callable[[int], None] | None = None
        self.complete = False
        self.error: str | None = None
        self.state = "resolving"  # resolving | ad | loading | ready | error
        self.ad_until = 0.0
        self.stream = None  # StreamInfo once resolved (codec, bitrate, itag)
        self.bytes_total = 0
        self.bytes_loaded = 0
        self.created = time.monotonic()
        self.listeners: list[Callable[[], None]] = []

    # -- decode side ----------------------------------------------------------------------------------------------
    def _grow(self, need: int) -> None:
        cap = len(self.orig)
        if need <= cap:
            return
        # Never grow past the cap: the caller stops feeding the track when it is reached (see ``_stop_at_cap``).
        new_cap = min(max(need, cap + 30 * SR), MAX_TRACK_FRAMES)
        if new_cap <= cap:
            return
        new = np.zeros((new_cap, 2), dtype=np.int16)
        new[:cap] = self.orig
        self.orig = new

    def _room(self, start: int) -> int:
        """Frames that still fit into the capped buffer from ``start`` (0 once MAX_TRACK_SECONDS is reached)."""
        return max(0, MAX_TRACK_FRAMES - int(start))

    def _stop_at_cap(self) -> None:
        """Called with ``self.lock`` held: the track is longer than the cap, so it ends where the buffer ends."""
        if not self._capped:
            self._capped = True
            log.warning("track %s is longer than %d min: playing the first %d min only",
                        self.track.video_id, MAX_TRACK_SECONDS // 60, MAX_TRACK_SECONDS // 60)
        self.complete = True
        self.state = "ready"
        self.plan.ensure(self.plan.segments_for(self.decoded))

    def append(self, pcm: np.ndarray) -> None:
        if not len(pcm):
            return
        capped = False
        with self.lock:
            start = self.decoded
            room = self._room(start)
            if len(pcm) > room:
                pcm = pcm[:room]
                capped = True
            if len(pcm):
                end = start + len(pcm)
                self._grow(end)
                self.orig[start : end] = pcm
                self.decoded = end
                merge_interval(self._pcm_ranges, start, end)
            if capped:
                self._stop_at_cap()
        self._notify()

    def write_pcm(self, start: int, pcm: np.ndarray) -> None:
        """Write decoded PCM at an arbitrary frame offset (for seek-first decoding)."""
        if not len(pcm) or start < 0:
            return
        with self.lock:
            room = self._room(start)
            if room <= 0:
                return  # a seek before the cap only: past it nothing is buffered
            if len(pcm) > room:
                pcm = pcm[:room]
            end = start + len(pcm)
            self._grow(end)
            self.orig[start : end] = pcm
            if end > self.decoded:
                self.decoded = end
            merge_interval(self._pcm_ranges, start, end)
        self._notify()

    def ready_ahead(self, pos: int) -> int:
        """Contiguous decoded frames available from ``pos``."""
        with self.lock:
            p = max(0, int(pos))
            if self._pcm_ranges:
                return max(0, run_end_at(self._pcm_ranges, p) - p)
            return max(0, self.decoded - p)

    def has_pcm(self, start: int, end: int) -> bool:
        """True if all samples in ``[max(0, start), end)`` (up to track end if complete) are decoded."""
        with self.lock:
            a = max(0, int(start))
            b = min(int(end), self.decoded) if self.complete else int(end)
            if a >= b:
                return self.complete
            if self._pcm_ranges:
                return has_interval(self._pcm_ranges, a, b)
            return b <= self.decoded

    def inst_ahead(self, pos: int) -> int:
        """Contiguous rendered instrumental frames available from ``pos``."""
        with self.lock:
            p = max(0, int(pos))
            step = self.plan.step
            ready = self.plan.ready
            j = p // step
            n = len(ready)
            while j < n and ready[j]:
                j += 1
            avail = max(0, j * step - p)
            if self.complete:
                avail = min(avail, max(0, self.decoded - p))
            return avail

    def finish(self) -> None:
        with self.lock:
            self.complete = True
            self.state = "ready"
            self.plan.ensure(self.plan.segments_for(self.decoded))
        self._notify()

    def fail(self, message: str) -> None:
        with self.lock:
            self.error = message
            self.state = "error"
            self.complete = True
        self._notify()

    def _notify(self) -> None:
        for cb in list(self.listeners):
            try:
                cb()
            except Exception:  # noqa: BLE001 - a listener must never break decoding
                pass

    # -- render side ----------------------------------------------------------------------------------------------
    @property
    def n_segments(self) -> int:
        frames = self.decoded if self.complete else max(self.decoded, int((self.track.duration or 0) * SR))
        return self.plan.segments_for(max(frames, 1))

    def window_input_at(self, start: int) -> np.ndarray:
        """One model chunk ``[start, start + chunk)`` as float32 ``[2, chunk]``; outside the track is silence."""
        length = self.plan.chunk
        out = np.zeros((2, length), dtype=np.float32)
        with self.lock:
            a = max(start, 0)
            b = min(start + length, self.decoded)
            if b > a:
                out[:, a - start : b - start] = self.orig[a:b].T
        out *= _I16
        return out

    def window_input(self, k: int) -> np.ndarray:
        """Window ``k`` of the original as float32 ``[2, chunk]``; outside the track is silence."""
        return self.window_input_at(self.plan.window_start(k))

    def commit(self, k: int, y: np.ndarray) -> None:
        with self.lock:
            n_seg = self.n_segments
            self.plan.add(k, y, n_seg, self._write_inst)

    def commit_fast_segment(self, seg: int, data: np.ndarray) -> None:
        """Publish one single-pass fast-start segment ``seg`` (float32 ``[2, step]``) if not already ready."""
        with self.lock:
            n_seg = self.n_segments
            self.plan.ensure(n_seg)
            if 0 <= seg < len(self.plan.ready) and not self.plan.ready[seg]:
                self._write_inst(seg, data)
                self.plan.ready[seg] = True
                self.plan.ready_count += 1

    def _write_inst(self, seg: int, data: np.ndarray) -> None:
        # called with self.lock held
        start = seg * self.plan.step
        limit = self.decoded if self.complete else start + data.shape[1]
        n = min(data.shape[1], limit - start)
        if n <= 0:
            return
        self.inst[seg] = np.clip(np.rint(data[:, :n].T * 32768.0), -32768, 32767).astype(np.int16)

    def inst_block(self, pos: int, n: int) -> np.ndarray:
        """The instrumental for frames ``[pos, pos+n)`` as int16 ``[n, 2]``; silence where nothing is rendered.
        Call with ``self.lock`` held."""
        out = np.zeros((n, 2), dtype=np.int16)
        step = self.plan.step
        i = 0
        while i < n:
            seg, off = divmod(pos + i, step)
            m = min(n - i, step - off)
            data = self.inst.get(seg)
            if data is not None:
                got = data[off : off + m]
                out[i : i + len(got)] = got
            i += m
        return out

    def drop_inst(self, keep_from: int | None = None, keep_to: int | None = None) -> int:
        """Free the instrumental outside segments ``[keep_from, keep_to]`` (all of it when both are ``None``):
        what has been played, or what lies far ahead after a seek back. Returns how many segments went."""
        with self.lock:
            plan = self.plan
            known = set(self.inst) | set(plan._acc) | set(plan._contrib) | {
                j for j in range(len(plan.ready)) if plan.ready[j]}
            if keep_from is None and keep_to is None:
                segs = known
            else:
                lo = keep_from if keep_from is not None else -1
                hi = keep_to if keep_to is not None else 1 << 30
                segs = {j for j in known if j < lo or j > hi}
            for j in segs:
                self.inst.pop(j, None)
            plan.drop(segs)
            return len(segs)

    def inst_progress(self) -> float:
        n = self.n_segments
        return min(1.0, self.plan.ready_count / n) if n else 0.0

    def fully_rendered(self) -> bool:
        return self.complete and self.plan.ready_count >= self.n_segments

    @property
    def duration(self) -> float:
        if self.complete:
            return self.decoded / SR
        return self.track.duration or self.decoded / SR

    def memory_bytes(self) -> int:
        return self.orig.nbytes + sum(a.nbytes for a in list(self.inst.values()))
