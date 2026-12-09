"""STFT / iSTFT matching ``torch.stft`` / ``torch.istft`` with ``center=True``, reflect padding and a periodic
Hann window: the exact layout UVR's MDX-Net models were trained with.

Model tensor layout: ``[batch, 4, dim_f, dim_t]`` with channels ordered ``L.re, L.im, R.re, R.im``; frequency bins
above ``dim_f`` are cut off on the way in and zero-filled on the way out.
"""
from __future__ import annotations

import numpy as np


class MdxStft:
    def __init__(self, n_fft: int, hop: int, dim_f: int) -> None:
        if dim_f > n_fft // 2 + 1:
            raise ValueError(f"dim_f {dim_f} exceeds the {n_fft // 2 + 1} bins of n_fft {n_fft}")
        self.n_fft = n_fft
        self.hop = hop
        self.dim_f = dim_f
        self.n_bins = n_fft // 2 + 1
        # torch.hann_window(n, periodic=True)
        self.window = np.hanning(n_fft + 1)[:-1].astype(np.float32)
        self._envelopes: dict[int, np.ndarray] = {}

    def frames_for(self, length: int) -> int:
        return 1 + length // self.hop

    def forward(self, x: np.ndarray) -> np.ndarray:
        """``x``: float32 ``[2, length]`` → float32 ``[1, 4, dim_f, frames]``."""
        pad = self.n_fft // 2
        padded = np.pad(x, ((0, 0), (pad, pad)), mode="reflect")
        frames = np.lib.stride_tricks.sliding_window_view(padded, self.n_fft, axis=-1)[:, :: self.hop]
        spec = np.fft.rfft(frames * self.window, axis=-1)[:, :, : self.dim_f]  # [2, T, F]
        out = np.empty((1, 4, self.dim_f, spec.shape[1]), dtype=np.float32)
        out[0, 0] = spec[0].real.T
        out[0, 1] = spec[0].imag.T
        out[0, 2] = spec[1].real.T
        out[0, 3] = spec[1].imag.T
        return out

    def inverse(self, spec: np.ndarray, length: int) -> np.ndarray:
        """``spec``: ``[1, 4, F, T]`` → float32 ``[2, length]``."""
        _, _, f, t = spec.shape
        full = np.zeros((2, t, self.n_bins), dtype=np.complex64)
        full[0, :, :f] = (spec[0, 0] + 1j * spec[0, 1]).T
        full[1, :, :f] = (spec[0, 2] + 1j * spec[0, 3]).T
        frames = np.fft.irfft(full, n=self.n_fft, axis=-1).astype(np.float32)
        frames *= self.window
        total = self.n_fft + self.hop * (t - 1)
        y = np.zeros((2, total), dtype=np.float32)
        for i in range(t):
            s = i * self.hop
            y[:, s : s + self.n_fft] += frames[:, i]
        y /= self._envelope(t)
        pad = self.n_fft // 2
        return y[:, pad : pad + length]

    def _envelope(self, t: int) -> np.ndarray:
        env = self._envelopes.get(t)
        if env is None:
            total = self.n_fft + self.hop * (t - 1)
            env = np.zeros(total, dtype=np.float32)
            sq = self.window * self.window
            for i in range(t):
                s = i * self.hop
                env[s : s + self.n_fft] += sq
            env[env < 1e-11] = 1.0
            self._envelopes[t] = env
        return env
