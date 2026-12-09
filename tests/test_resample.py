"""The stateless resampler: accurate, and any range equals the same range of the whole signal."""
import numpy as np

from xmusic.audio.resample import input_span, output_span, ratio, resample_range


def _sine(sr, n, f):
    t = np.arange(n) / sr
    return np.stack([np.sin(2 * np.pi * f * t), 0.5 * np.cos(2 * np.pi * f * 1.5 * t)], axis=1).astype(np.float32)


def _reader(x):
    def read(a, b):
        out = np.zeros((b - a, x.shape[1]), dtype=np.float32)
        lo, hi = max(a, 0), min(b, len(x))
        if hi > lo:
            out[lo - a : hi - a] = x[lo:hi]
        return out
    return read


def test_48k_to_44k_and_back_is_accurate():
    up, down = ratio(48000, 44100)
    assert (up, down) == (147, 160)
    x = _sine(48000, 48000, 1000.0)
    y = resample_range(_reader(x), 0, 44100, up, down)
    ref = _sine(44100, 44100, 1000.0)
    mid = slice(2000, 42000)  # away from the zero padding at the ends
    assert np.max(np.abs(y[mid] - ref[mid])) < 2e-3
    up2, down2 = ratio(44100, 48000)
    z = resample_range(_reader(y), 0, 48000, up2, down2)
    assert np.max(np.abs(z[3000:45000] - x[3000:45000])) < 3e-3


def test_any_range_equals_the_whole():
    up, down = ratio(48000, 44100)
    rng = np.random.default_rng(1)
    x = rng.standard_normal((30000, 2)).astype(np.float32)
    whole = resample_range(_reader(x), 0, 27000, up, down)
    for m0, m1 in ((0, 100), (1234, 5678), (13000, 27000), (26999, 27000)):
        part = resample_range(_reader(x), m0, m1, up, down)
        assert np.allclose(part, whole[m0:m1], atol=1e-6)


def test_spans_are_consistent():
    up, down = ratio(44100, 48000)
    a, b = input_span(1000, 2000, up, down)
    m0, m1 = output_span(a, b, up, down)
    assert m0 <= 1000 and m1 >= 2000
