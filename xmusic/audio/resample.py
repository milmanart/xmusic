"""Exact, stateless 48 kHz <-> 44.1 kHz resampling of any sample range (polyphase Kaiser-windowed sinc).

Output sample ``m`` depends only on input samples around ``m * down / up``, never on how the signal was cut into
pieces, so a range computed on its own is identical to the same range of the whole track: no seams at chunk
boundaries and no drifting offsets. That is what keeps the GPU host's instrumental aligned to the client's original
sample for sample. Output ``m`` sits exactly at input time ``m * down / up`` (zero group delay).
"""
from __future__ import annotations

from functools import lru_cache
from math import gcd
from typing import Callable

import numpy as np

HALF = 32  # filter half-length in input samples
BETA = 8.6  # Kaiser window: about 80 dB stopband


def ratio(src_sr: int, dst_sr: int) -> tuple[int, int]:
    """``(up, down)`` with ``dst = src * up / down`` in lowest terms."""
    g = gcd(src_sr, dst_sr)
    return dst_sr // g, src_sr // g


@lru_cache(maxsize=8)
def _table(up: int, down: int) -> tuple[np.ndarray, np.ndarray]:
    """Per-phase taps ``[up, 2*HALF]`` and the tap offsets relative to ``floor(m * down / up)``."""
    cutoff = 0.97 * min(1.0, up / down)  # relative to the input Nyquist; anti-alias when going down
    taps = np.arange(-HALF + 1, HALF + 1)
    phase = np.arange(up) / up
    x = taps[None, :] - phase[:, None]  # input index minus the exact input time of the output sample
    win = np.i0(BETA * np.sqrt(np.clip(1.0 - (x / HALF) ** 2, 0.0, 1.0))) / np.i0(BETA)
    h = cutoff * np.sinc(cutoff * x) * win
    h /= h.sum(axis=1, keepdims=True)  # unity gain at DC for every phase
    return h.astype(np.float32), taps


def input_span(m0: int, m1: int, up: int, down: int) -> tuple[int, int]:
    """The input range ``[a, b)`` that outputs ``[m0, m1)`` read."""
    if m1 <= m0:
        return 0, 0
    return (m0 * down) // up - HALF + 1, ((m1 - 1) * down) // up + HALF + 1


def output_span(a: int, b: int, up: int, down: int) -> tuple[int, int]:
    """The widest output range ``[m0, m1)`` computable from input ``[a, b)`` alone."""
    m0 = -((-(a + HALF - 1) * up) // down)  # ceil((a + HALF - 1) * up / down)
    m1 = ((b - HALF) * up - 1) // down + 1  # the last m with floor(m * down / up) <= b - HALF - 1
    return m0, max(m0, m1)


def resample_range(read: Callable[[int, int], np.ndarray], m0: int, m1: int, up: int, down: int) -> np.ndarray:
    """Outputs ``[m0, m1)`` as float32 ``(n, channels)``; ``read(a, b)`` returns input ``[a, b)`` as
    ``(b - a, channels)`` with zeros where there is no signal (before 0, after the end)."""
    n = max(0, m1 - m0)
    if up == down:
        return np.asarray(read(m0, m1), dtype=np.float32)
    h, taps = _table(up, down)
    a, b = input_span(m0, m1, up, down)
    x = np.asarray(read(a, b), dtype=np.float32)
    if x.ndim == 1:
        x = x[:, None]
    out = np.empty((n, x.shape[1]), dtype=np.float32)
    if n == 0:
        return out
    # Outputs m and m + up use the same filter phase and read inputs exactly ``down`` apart, so every residue class
    # of m (mod up) is one matrix-vector product over a strided view of the input: no gathered copies (this was
    # ~300 ms per 6 s model window with fancy indexing, and it sat right in front of the first instrumental).
    xc = np.ascontiguousarray(x.T)  # (channels, samples)
    item = xc.strides[1]
    ntaps = len(taps)
    for r in range(min(up, n)):
        k = (n - 1 - r) // up + 1  # outputs m0 + r, m0 + r + up, ...
        num = (m0 + r) * down
        first = num // up - a + int(taps[0])  # input index of the first tap of the first of them
        hp = h[num % up]
        for c in range(xc.shape[0]):
            view = np.lib.stride_tricks.as_strided(xc[c, first:], shape=(k, ntaps), strides=(down * item, item),
                                                   writeable=False)
            out[r::up, c] = view @ hp
    return out
