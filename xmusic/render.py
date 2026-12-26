"""Real-time vocal removal: works only while the instrumental mode is on, and only on what is about to play.

* Only the current track, only from the playhead forward, and only ``LOOKAHEAD_S`` ahead of it. Switching the mode
  on mid-song removes the vocal from that moment on (the first window is ready in a fraction of a second); nothing
  is computed for the part already played, for the next track or for the rest of the song far ahead.
* Full speed while less than ``URGENT_LEAD_S`` is ready ahead; after that paced (about a third of the GPU).
* With the mode off nothing is computed, and after ``UNLOAD_AFTER_S`` the model leaves video memory.
"""
from __future__ import annotations

import ctypes
import logging
import threading
import time
from typing import Callable

from .audio.track_audio import SR, TrackAudio
from .separation.mdx import download_model, find_model
from .separation.models import DEFAULT_MODEL, MODELS
from .separation.worker import SeparatorProcess
from .settings import Settings

log = logging.getLogger(__name__)

URGENT_LEAD_S = 4.0
LOOKAHEAD_S = 10.0
NEXT_PRERENDER_TRIGGER_S = 20.0
NEXT_PRERENDER_S = 6.0
UNLOAD_AFTER_S = 300.0  # idle model only holds video memory; a press within 5 min is instant
PACING = 2.0  # sleep this many times the run time between paced windows (about 33 % duty)


class RenderScheduler:
    def __init__(self, settings: Settings, playhead: Callable[[], int]) -> None:
        self.settings = settings
        self._playhead = playhead
        self._cond = threading.Condition()
        self._kick = threading.Event()
        self._cur: TrackAudio | None = None
        self._next: TrackAudio | None = None
        self._enabled = False
        self._local_active = True
        self._role_gen = 0
        self._stopping = False
        self._sep: SeparatorProcess | None = None
        self._sep_key: tuple | None = None
        self._sep_lock = threading.Lock()
        self._external_busy = 0
        self._off_since = time.monotonic()
        self._failures = 0
        self._force_cpu = False
        self.status: dict = {"state": "off", "device": None, "precision": None, "gpu": None, "ms": 0.0,
                             "error": None, "download": None}
        self._thread = threading.Thread(target=self._run, name="render", daemon=True)

    # -- control --------------------------------------------------------------------------------------------------
    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        with self._cond:
            self._stopping = True
            self._cond.notify_all()
        self._kick.set()
        self._thread.join(timeout=3.0)
        sep, self._sep = self._sep, None
        if sep is not None:
            sep.close()

    def set_tracks(self, cur: TrackAudio | None, nxt: TrackAudio | None) -> None:
        with self._cond:
            for ta in (cur, nxt):
                if ta is not None and self.wake not in ta.listeners:
                    ta.listeners.append(self.wake)
            old_cur, old_next = self._cur, self._next
            self._cur, self._next = cur, nxt
            self._role_gen += 1
            self._cond.notify_all()
        if old_cur is not None and old_cur is not cur and old_cur is not nxt:
            old_cur.drop_inst()  # the instrumental of a track that stopped playing is never kept
        if old_next is not None and old_next is not cur and old_next is not nxt:
            old_next.drop_inst()
        self._kick.set()

    def set_enabled(self, on: bool) -> None:
        with self._cond:
            if on != self._enabled:
                self._enabled = on
                if not on:
                    self._off_since = time.monotonic()
            cur, nxt = self._cur, self._next
            self._role_gen += 1
            self._cond.notify_all()
        if not on:
            if cur is not None:
                cur.drop_inst()  # vocals back on: nothing of the instrumental stays
            if nxt is not None:
                nxt.drop_inst()
        self._kick.set()

    def set_local_active(self, active: bool) -> None:
        """Disable local rendering when this PC acts only as a remote controller."""
        active = bool(active)
        with self._cond:
            if active != self._local_active:
                self._local_active = active
                self._role_gen += 1
                if not active:
                    self._off_since = time.monotonic()
            self._cond.notify_all()
        self._kick.set()

    def poke(self) -> None:
        """Something urgent changed (seek): stop pacing now."""
        self._kick.set()
        self.wake()

    def wake(self) -> None:
        with self._cond:
            self._cond.notify_all()

    def reconfigure(self) -> None:
        """Settings changed: the next window loads the model again with them."""
        with self._cond:
            self._sep_key = None
            self._force_cpu = False
            self._failures = 0
            self._cond.notify_all()

    @property
    def host_available(self) -> bool:
        return bool(self.settings.connect_gpu_host) and self.status.get("state") != "error"

    @property
    def host_load(self) -> float:
        if self._external_busy > 0 or self.status.get("state") == "rendering":
            return min(1.0, 0.35 + 0.3 * self._external_busy)
        return 0.0

    def separate_external(self, mix, denoise: bool | None = None) -> tuple:
        """Run one MDX window for a remote GPU-offload client on the shared SeparatorProcess."""
        self._external_busy += 1
        try:
            with self._sep_lock:
                self._off_since = time.monotonic()
                sep = self._separator()
                if sep is None:
                    raise RuntimeError(self.status.get("error") or "separator unavailable")
                y = sep.separate(mix, denoise=denoise)
                self._off_since = time.monotonic()
                info = {
                    "model": DEFAULT_MODEL,
                    "device": f"{sep.device_label} {sep.precision}".strip(),
                    "ms": float(sep.last_ms),
                }
                return y, info
        finally:
            self._external_busy = max(0, self._external_busy - 1)

    def warm_separator(self) -> None:
        """Pre-warm the shared separator process under ``_sep_lock`` while WebRTC ICE connects."""
        with self._sep_lock:
            self._off_since = time.monotonic()
            self._separator()

    # -- scheduling -----------------------------------------------------------------------------------------------
    @staticmethod
    def _lead(ta: TrackAudio, pos: int) -> int:
        plan = ta.plan
        j = pos // plan.step
        n = len(plan.ready)
        while j < n and plan.ready[j]:
            j += 1
        return max(0, j * plan.step - pos)

    def _pick(self) -> tuple[TrackAudio, int, bool] | None:
        cur = self._cur
        if cur is None or cur.error:
            return None
        pos = max(0, self._playhead())
        here = pos // cur.plan.step
        ahead = (pos + int(LOOKAHEAD_S * SR)) // cur.plan.step
        cur.drop_inst(here, ahead)  # only what is playing now and up to LOOKAHEAD_S ahead stays in memory
        with cur.lock:
            upto = min(cur.n_segments, ahead + 1)
            k = cur.plan.next_window(pos, upto, cur.decoded, cur.complete, has_range=cur.has_pcm)
            if k is not None:
                return cur, k, self._lead(cur, pos) < URGENT_LEAD_S * SR
            total_frames = cur.decoded if cur.complete else int((cur.track.duration or 0) * SR)
            rem_s = (total_frames - pos) / SR if total_frames > 0 else 999.0

        nxt = self._next
        if nxt is not None and not nxt.error and rem_s <= NEXT_PRERENDER_TRIGGER_S:
            with nxt.lock:
                if nxt.decoded > 0:
                    upto_next = min(nxt.n_segments, (int(NEXT_PRERENDER_S * SR) // nxt.plan.step) + 1)
                    k_next = nxt.plan.next_window(0, upto_next, nxt.decoded, nxt.complete, has_range=nxt.has_pcm)
                    if k_next is not None:
                        return nxt, k_next, False
        return None

    # -- model ----------------------------------------------------------------------------------------------------
    def _drop(self) -> None:
        sep, self._sep, self._sep_key = self._sep, None, None
        if sep is not None:
            threading.Thread(target=sep.close, name="separator-close", daemon=True).start()

    def _separator(self) -> SeparatorProcess | None:
        if self._stopping:
            return None  # stop() already closed the model: never start a new child process during shutdown
        preset = self.settings.preset
        device = "cpu" if self._force_cpu else self.settings.device
        key = (DEFAULT_MODEL, device, preset["denoise"])
        if self._sep is not None and self._sep_key == key:
            return self._sep
        self._drop()
        model = MODELS[DEFAULT_MODEL]
        try:
            path = find_model(model)
            if path is None:
                self.status.update(state="downloading", download=0.0)
                path = download_model(model, lambda p: self.status.update(download=p))
                self.status["download"] = None
            self.status.update(state="loading", error=None)
            self._sep = SeparatorProcess(model, path, device=device, denoise=preset["denoise"])
            self._sep_key = key
            self.status.update(state="ready", device=self._sep.device_label, precision=self._sep.precision,
                               gpu=self._sep.gpu_name, ms=self._sep.last_ms)
            return self._sep
        except Exception as e:  # noqa: BLE001 - shown in the UI, retried later
            log.exception("separator load failed")
            self.status.update(state="error", error=str(e), download=None)
            return None

    def _unload(self) -> None:
        if self._sep is not None:
            log.info("instrumental off for %.0f s: unloading the model", UNLOAD_AFTER_S)
        self._drop()
        self.status.update(state="off")

    # -- loop -----------------------------------------------------------------------------------------------------
    def _run(self) -> None:
        try:
            ctypes.windll.kernel32.SetThreadPriority(ctypes.windll.kernel32.GetCurrentThread(), -1)
        except Exception:  # noqa: BLE001
            pass
        while True:
            with self._cond:
                while True:
                    if self._stopping:
                        return
                    active = self._enabled and self._local_active
                    job = self._pick() if active else None
                    if job is not None:
                        gen = self._role_gen
                        break
                    if not active:
                        if self._sep is not None and self._external_busy == 0 and time.monotonic() - self._off_since > UNLOAD_AFTER_S:
                            self._unload()
                        elif self._sep is None:
                            self.status["state"] = "off"
                        else:
                            self.status["state"] = "idle"
                    else:
                        self.status["state"] = "idle" if self._sep is not None else self.status["state"]
                    self._cond.wait(timeout=1.0)
            ta, k, urgent = job
            try:
                with self._sep_lock:
                    with self._cond:
                        if self._stopping:
                            return
                        if self._role_gen != gen:
                            continue
                    sep = self._separator()
                    if sep is None:
                        self._kick.wait(10.0)
                        self._kick.clear()
                        continue
                    self.status["state"] = "rendering"
                    if urgent and ta is self._cur and ta.plan.overlap > 1:
                        pos = max(0, self._playhead())
                        seg = pos // ta.plan.step
                        trim = MODELS[DEFAULT_MODEL].n_fft // 2
                        a_fast = seg * ta.plan.step - trim
                        if (0 <= seg < ta.n_segments and not ta.plan.is_ready(pos)
                                and (ta.complete or ta.has_pcm(max(0, a_fast), a_fast + ta.plan.chunk))):
                            y_fast = sep.separate(ta.window_input_at(a_fast), denoise=False)
                            # Check the role generation and commit together: a role change between the
                            # check and the commit must never publish a stale prerender.
                            with self._cond:
                                if not self._stopping and self._role_gen == gen:
                                    ta.commit_fast_segment(seg, y_fast[:, trim : trim + ta.plan.step])
                            self.status["ms"] = sep.last_ms
                            self._failures = 0
                            continue
                    y = sep.separate(ta.window_input(k))
                # Check the role generation and commit together: a role change between the
                # check and the commit must never publish a stale prerender.
                with self._cond:
                    if not self._stopping and self._role_gen == gen:
                        ta.commit(k, y)
                self.status["ms"] = sep.last_ms
                self._failures = 0
            except Exception as e:  # noqa: BLE001 - e.g. the GPU was reset; fall back after two failures
                self._failures += 1
                log.exception("render window %d failed", k)
                self._drop()
                if self._failures >= 2 and not self._force_cpu:
                    self._force_cpu = True
                    log.warning("switching vocal removal to the CPU")
                self.status.update(state="error", error=str(e))
                time.sleep(1.0)
                continue
            if not urgent and self.settings.low_load:
                self._kick.clear()
                self._kick.wait(sep.last_ms / 1000.0 * PACING)
