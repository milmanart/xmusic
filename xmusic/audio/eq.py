"""10-band graphic equalizer: one linear-phase FIR (no phase smear), applied by FFT overlap-save in the audio callback.

The filter is built from the band gains on a log-frequency grid, so neighbouring bands blend smoothly. A flat
setting costs nothing (bypass). Changing the curve crossfades old → new filter over one block, so there are no
clicks. A preamp of −(largest boost) keeps boosts from clipping.
"""
from __future__ import annotations

import threading

import numpy as np

BANDS = (31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
LABELS = ("31", "62", "125", "250", "500", "1к", "2к", "4к", "8к", "16к")
MAX_DB = 12.0
PRESETS: dict[str, tuple[str, tuple[float, ...]]] = {
    "flat": ("Выкл", (0,) * 10),
    "clarity": ("Чёткость", (0, 0, 0, -1, -1, 0, 1.5, 3, 4, 4.5)),
    "bass": ("Басы", (6, 5, 3.5, 1.5, 0, 0, 0, 0, 0, 0)),
    "loud": ("Громко", (5, 4, 2, 0, -1, -1, 0, 2, 4, 5)),
    "vocal": ("Вокал", (-2, -2, -1, 0, 2, 3, 3, 2, 0, -1)),
    "acoustic": ("Акустика", (3, 3, 2, 1, 1, 1, 2, 3, 3, 2)),
    "electronic": ("Электроника", (5, 4, 1, 0, -2, 1, 0, 1, 4, 5)),
}


def parse_gains(text) -> tuple[float, ...]:
    """«0,3,-2,…» → 10 gains clamped to ±MAX_DB; anything malformed counts as 0."""
    parts = str(text or "").split(",") if not isinstance(text, (list, tuple)) else list(text)
    out = []
    for i in range(len(BANDS)):
        try:
            v = float(parts[i])
        except (IndexError, ValueError, TypeError):
            v = 0.0
        out.append(round(max(-MAX_DB, min(MAX_DB, v)), 1))
    return tuple(out)


def design(gains_db, sr: int, taps: int) -> np.ndarray:
    """Linear-phase FIR (length ``taps``) whose magnitude follows the band gains (dB) and the preamp."""
    g = np.clip(np.asarray(gains_db, dtype=np.float64), -MAX_DB, MAX_DB)
    preamp = -max(0.0, float(g.max()))
    freqs = np.fft.rfftfreq(taps, 1.0 / sr)
    logf = np.log10(np.maximum(freqs, 1.0))
    db = np.interp(logf, np.log10(BANDS), g) + preamp  # flat beyond the outer bands
    mag = 10 ** (db / 20)
    h = np.fft.irfft(mag, taps)
    h = np.roll(h, taps // 2) * np.hanning(taps)  # centre it: linear phase, constant delay of taps/2
    return h.astype(np.float32)


class Equalizer:
    def __init__(self, sr: int, taps: int = 4096) -> None:
        self.sr = sr
        self.taps = taps
        self._lock = threading.Lock()
        self._h: np.ndarray | None = None  # None = bypass
        self._next: np.ndarray | None | str = "same"
        self._engaged = False
        self._tail = np.zeros((taps - 1, 2), dtype=np.float32)
        self._work = np.zeros((taps - 1 + 4096, 2), dtype=np.float32)
        self._fades: dict[int, np.ndarray] = {}
        self._spec: dict[tuple[int, int], np.ndarray] = {}

    def latency_seconds(self) -> float:
        """FIR group delay in seconds when EQ (or delay-aligned transition) is engaged."""
        with self._lock:
            return ((self.taps - 1) / (2.0 * self.sr)) if self._engaged else 0.0

    def reset(self) -> None:
        """Clear filter tail on stream flush / track discontinuity."""
        with self._lock:
            self._tail.fill(0.0)
            self._work.fill(0.0)
            if self._h is None:
                self._engaged = False

    def _fade(self, n: int) -> np.ndarray:
        f = self._fades.get(n)
        if f is None:
            if len(self._fades) > 8:
                self._fades.clear()
            f = self._fades[n] = np.linspace(0.0, 1.0, n, dtype=np.float32)[:, None]
        return f

    def set_gains(self, gains_db) -> None:
        flat = not any(abs(float(x)) > 0.05 for x in gains_db)
        h = None if flat else design(gains_db, self.sr, self.taps)
        with self._lock:
            self._next = h

    def _filter(self, h: np.ndarray, buf: np.ndarray, n: int) -> np.ndarray:
        nfft = 1 << int(np.ceil(np.log2(len(buf))))
        key = (id(h), nfft)
        spec = self._spec.get(key)
        if spec is None:
            if len(self._spec) > 8:
                self._spec.clear()
            spec = self._spec[key] = np.fft.rfft(h, nfft)[:, None]
        y = np.fft.irfft(np.fft.rfft(buf, nfft, axis=0) * spec, nfft, axis=0)
        return y[self.taps - 1 : self.taps - 1 + n].astype(np.float32)

    def _delayed(self, buf: np.ndarray, n: int) -> np.ndarray:
        """What a flat filter outputs: the input delayed by taps/2, so bypass ↔ EQ crossfades line up."""
        d = self.taps // 2
        return buf[self.taps - 1 - d : self.taps - 1 - d + n].copy()

    def process(self, x: np.ndarray) -> np.ndarray:
        """``x``: float32 [n, 2]. Returns the filtered block (same shape).

        Once engaged, a flat curve is a plain delay of taps/2 (no FFT), so switching presets never jumps in time.
        It drops back to true bypass only during silence (pause), where the jump cannot be heard.
        """
        with self._lock:
            nxt, self._next = self._next, "same"
            tail_len = self.taps - 1
            n = len(x)
            total = tail_len + n
            if len(self._work) < total:
                self._work = np.zeros((total, 2), dtype=np.float32)
            buf = self._work[:total]
            buf[:tail_len] = self._tail
            buf[tail_len:] = x
            self._tail[:] = buf[-tail_len:]
            changed = not isinstance(nxt, str)
            if not self._engaged:
                if not changed or nxt is None:
                    return x
                self._engaged = True  # first curve: crossfade from the raw signal
                self._h = nxt
                new = self._filter(nxt, buf, n)
                fade = self._fade(n)
                return x * (1.0 - fade) + new * fade
            h_old = self._h
            old = self._filter(h_old, buf, n) if h_old is not None else self._delayed(buf, n)
            if changed:
                new = self._filter(nxt, buf, n) if nxt is not None else self._delayed(buf, n)
                self._h = nxt
                fade = self._fade(n)
                return old * (1.0 - fade) + new * fade
            if h_old is None and not self._tail.any():
                self._engaged = False  # flat and silent: back to zero-cost bypass
            return old
