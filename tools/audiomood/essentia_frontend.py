"""Exact Essentia MusiCNN audio frontend in pure NumPy (no Essentia/AGPL dependency).

Matches Essentia TensorflowInputMusiCNN:
- mono 16 kHz
- frame size / FFT = 512, hop = 256, periodic/symmetric Hann window
- 96 Slaney mel bands, unit_tri (area) normalization
- log10(1 + 10000 * mel)
- streaming patches: [1, 187, 96] (~3.0 s), hop 93 frames (~1.49 s), batch = 1
- excludes silent / padding windows (< -50 dBFS) and tracks unique covered duration
"""
from __future__ import annotations

import math
from dataclasses import dataclass

import numpy as np

SAMPLE_RATE = 16_000
N_FFT = 512
HOP = 256
N_MELS = 96
PATCH_FRAMES = 187
PATCH_HOP = 93
LOG_COMPRESSION_C = 10_000.0
SILENCE_DBFS = -50.0


def hz_to_mel_slaney(hz: float | np.ndarray) -> float | np.ndarray:
    f_sp = 200.0 / 3.0
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    logstep = math.log(6.4) / 27.0
    arr = np.asarray(hz, dtype=np.float64)
    mel = arr / f_sp
    above = arr >= min_log_hz
    if np.any(above):
        mel = np.where(above, min_log_mel + np.log(np.maximum(arr, 1e-12) / min_log_hz) / logstep, mel)
    return float(mel) if np.ndim(hz) == 0 else mel


def mel_to_hz_slaney(mel: float | np.ndarray) -> float | np.ndarray:
    f_sp = 200.0 / 3.0
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    logstep = math.log(6.4) / 27.0
    arr = np.asarray(mel, dtype=np.float64)
    hz = arr * f_sp
    above = arr >= min_log_mel
    if np.any(above):
        hz = np.where(above, min_log_hz * np.exp(logstep * (arr - min_log_mel)), hz)
    return float(hz) if np.ndim(mel) == 0 else hz


def build_slaney_mel_filterbank(
    sr: int = SAMPLE_RATE,
    n_fft: int = N_FFT,
    n_mels: int = N_MELS,
    fmin: float = 0.0,
    fmax: float | None = None,
) -> np.ndarray:
    """Returns shape (n_mels, n_fft // 2 + 1) float32 Slaney unit_tri filterbank."""
    if fmax is None:
        fmax = sr / 2.0
    n_freqs = n_fft // 2 + 1
    freqs = np.linspace(0.0, sr / 2.0, n_freqs, dtype=np.float64)
    mel_min = hz_to_mel_slaney(fmin)
    mel_max = hz_to_mel_slaney(fmax)
    mel_pts = np.linspace(mel_min, mel_max, n_mels + 2, dtype=np.float64)
    hz_pts = mel_to_hz_slaney(mel_pts)

    fb = np.zeros((n_mels, n_freqs), dtype=np.float64)
    for m in range(n_mels):
        f_left, f_center, f_right = hz_pts[m], hz_pts[m + 1], hz_pts[m + 2]
        if f_center <= f_left or f_right <= f_center:
            continue
        up = (freqs - f_left) / (f_center - f_left)
        down = (f_right - freqs) / (f_right - f_center)
        tri = np.maximum(0.0, np.minimum(up, down))
        # unit_tri (Slaney area normalization)
        norm = 2.0 / (f_right - f_left)
        fb[m] = tri * norm
    return fb.astype(np.float32)


def hann_window(size: int = N_FFT) -> np.ndarray:
    """Hann window matching 0.5 * (1 - cos(2*pi*n / N)) (periodic, identical in Python & Kotlin)."""
    n = np.arange(size, dtype=np.float64)
    return (0.5 * (1.0 - np.cos(2.0 * math.pi * n / size))).astype(np.float32)


def log_mel_spectrogram(
    audio: np.ndarray,
    sr: int = SAMPLE_RATE,
    n_fft: int = N_FFT,
    hop: int = HOP,
    n_mels: int = N_MELS,
) -> np.ndarray:
    """Computes (num_frames, n_mels) float32 mel spectrogram with log10(1 + 10000 * mel)."""
    x = np.asarray(audio, dtype=np.float32).reshape(-1)
    if x.size < n_fft:
        return np.zeros((0, n_mels), dtype=np.float32)
    win = hann_window(n_fft)
    fb = build_slaney_mel_filterbank(sr, n_fft, n_mels)
    num_frames = 1 + (x.size - n_fft) // hop
    frames = np.lib.stride_tricks.sliding_window_view(x, n_fft)[::hop][:num_frames]
    windowed = frames * win
    mag = np.abs(np.fft.rfft(windowed, n=n_fft, axis=-1)).astype(np.float32)
    mel = mag @ fb.T
    return np.log10(1.0 + LOG_COMPRESSION_C * np.maximum(mel, 0.0)).astype(np.float32)


def window_rms_dbfs(window: np.ndarray) -> float:
    rms = float(np.sqrt(np.mean(np.square(window, dtype=np.float64))))
    if rms <= 1e-12:
        return -120.0
    return 20.0 * math.log10(rms)


@dataclass
class Patch:
    start_sample: int
    end_sample: int
    mel: np.ndarray  # shape (1, PATCH_FRAMES, N_MELS)


def extract_patches(
    audio: np.ndarray,
    sr: int = SAMPLE_RATE,
    patch_frames: int = PATCH_FRAMES,
    patch_hop: int = PATCH_HOP,
    silence_dbfs: float = SILENCE_DBFS,
) -> list[Patch]:
    """Frames mono 16 kHz audio into non-silent [1, 187, 96] patches (batch=1)."""
    x = np.asarray(audio, dtype=np.float32).reshape(-1)
    mel = log_mel_spectrogram(x, sr=sr)
    if mel.shape[0] < patch_frames:
        return []
    patches: list[Patch] = []
    for f0 in range(0, mel.shape[0] - patch_frames + 1, patch_hop):
        s0 = f0 * HOP
        s1 = (f0 + patch_frames - 1) * HOP + N_FFT
        seg = x[s0:min(s1, x.size)]
        if window_rms_dbfs(seg) < silence_dbfs:
            continue
        patches.append(Patch(start_sample=s0, end_sample=s1, mel=mel[f0:f0 + patch_frames][None, :, :]))
    return patches


def merge_intervals(intervals: list[tuple[int, int]]) -> list[tuple[int, int]]:
    if not intervals:
        return []
    ordered = sorted((min(a, b), max(a, b)) for a, b in intervals if b > a)
    out = [ordered[0]]
    for a, b in ordered[1:]:
        pa, pb = out[-1]
        if a <= pb:
            out[-1] = (pa, max(pb, b))
        else:
            out.append((a, b))
    return out


def aggregate_predictions(
    intervals_ms: list[tuple[int, int]],
    arousals_1_9: list[float],
    valences_1_9: list[float],
    total_duration_ms: int,
) -> dict:
    """Unweighted mean of window predictions (NOT embeddings), preserving variance & unique coverage."""
    if not arousals_1_9:
        return {
            "arousal_norm": None,
            "valence_norm": None,
            "arousal_std": 0.0,
            "coverage": 0.0,
            "valid_duration_ms": 0,
            "theme": "UNKNOWN",
            "bins5": [0.0] * 5,
            "window_count": 0,
        }
    a_norm = np.clip((np.asarray(arousals_1_9, dtype=np.float64) - 1.0) / 8.0, 0.0, 1.0)
    v_norm = np.clip((np.asarray(valences_1_9, dtype=np.float64) - 1.0) / 8.0, 0.0, 1.0)
    mean_a = float(np.mean(a_norm))
    mean_v = float(np.mean(v_norm))
    std_a = float(np.std(a_norm))

    merged = merge_intervals(intervals_ms)
    unique_ms = sum(b - a for a, b in merged)
    coverage = float(min(1.0, unique_ms / max(1, total_duration_ms)))

    bins = np.zeros(5, dtype=np.float64)
    for val in a_norm:
        idx = min(4, max(0, int(val * 5.0)))
        bins[idx] += 1.0
    bins /= max(1, len(a_norm))

    # Initial uncalibrated 3-class mapping (must be calibrated on held-out real tracks).
    low_mass = float(bins[0] + bins[1])
    high_mass = float(bins[3] + bins[4])
    if coverage < 0.20:
        theme = "UNKNOWN"
    elif std_a > 0.20 and low_mass >= 0.25 and high_mass >= 0.25:
        theme = "MIXED"
    elif mean_a < 0.38:
        theme = "CALM"
    elif mean_a > 0.62:
        theme = "ENERGY"
    else:
        theme = "NEUTRAL"

    return {
        "arousal_norm": round(mean_a, 5),
        "valence_norm": round(mean_v, 5),
        "arousal_std": round(std_a, 5),
        "coverage": round(coverage, 5),
        "valid_duration_ms": int(unique_ms),
        "theme": theme,
        "bins5": [round(float(b), 5) for b in bins],
        "window_count": len(arousals_1_9),
    }


def decimate_48k_to_16k(pcm_stereo_s16: np.ndarray) -> np.ndarray:
    """Mono downmix + 3-tap box/anti-alias FIR decimation 48 kHz stereo int16 -> 16 kHz mono float32."""
    arr = np.asarray(pcm_stereo_s16, dtype=np.float32)
    if arr.ndim == 2 and arr.shape[1] == 2:
        mono = 0.5 * (arr[:, 0] + arr[:, 1]) / 32768.0
    else:
        mono = arr.reshape(-1) / 32768.0
    n = (mono.size // 3) * 3
    if n == 0:
        return np.zeros(0, dtype=np.float32)
    return np.mean(mono[:n].reshape(-1, 3), axis=1, dtype=np.float32)
