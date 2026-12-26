"""Deterministic 48-feature DSP extractor + heuristic arousal baseline (matches Kotlin DspFeatureExtractor)."""
from __future__ import annotations

import math

import numpy as np

from .essentia_frontend import HOP, N_FFT, SAMPLE_RATE, build_slaney_mel_filterbank, hann_window

FEATURE_DIM = 48
N_MFCC = 13


def _dct_matrix(n_mfcc: int, n_mels: int) -> np.ndarray:
    k = np.arange(n_mfcc, dtype=np.float64)[:, None]
    n = np.arange(n_mels, dtype=np.float64)[None, :]
    mat = np.cos(math.pi / n_mels * (n + 0.5) * k)
    mat[0] *= math.sqrt(1.0 / n_mels)
    mat[1:] *= math.sqrt(2.0 / n_mels)
    return mat.astype(np.float32)


def extract_dsp48(audio: np.ndarray, sr: int = SAMPLE_RATE) -> np.ndarray:
    """Returns 48 deterministic float32 features:
    0..4   RMS mean, std, p10, p90, dynamic_range(p90-p10)
    5..6   ZCR mean, std
    7..8   Spectral centroid (norm 0..1) mean, std
    9..10  Spectral rolloff 85% (norm 0..1) mean, std
    11..12 Spectral flatness mean, std
    13..14 Spectral flux mean, std
    15..17 Band energy ratios: bass (<150 Hz), mid (150..4k Hz), treble (>4k Hz)
    18..19 Onset strength mean, std
    20..21 Rough tempo (BPM/200), tempo clarity (autocorr peak)
    22..34 MFCC 0..12 mean
    35..47 MFCC 0..12 std
    """
    x = np.asarray(audio, dtype=np.float32).reshape(-1)
    if x.size < N_FFT:
        return np.zeros(FEATURE_DIM, dtype=np.float32)

    win = hann_window(N_FFT)
    n_frames = 1 + (x.size - N_FFT) // HOP
    frames = np.lib.stride_tricks.sliding_window_view(x, N_FFT)[::HOP][:n_frames]

    rms = np.sqrt(np.mean(np.square(frames, dtype=np.float64), axis=1))
    zcr = np.mean(np.abs(np.diff(np.signbit(frames).astype(np.float32), axis=1)), axis=1)

    mag = np.abs(np.fft.rfft(frames * win, n=N_FFT, axis=1)).astype(np.float64)
    power = mag * mag
    freqs = np.linspace(0.0, sr / 2.0, mag.shape[1], dtype=np.float64)
    nyq = sr / 2.0

    mag_sum = np.maximum(np.sum(mag, axis=1), 1e-12)
    centroid = np.sum(mag * freqs[None, :], axis=1) / (mag_sum * nyq)

    cumsum = np.cumsum(power, axis=1)
    total_pow = np.maximum(cumsum[:, -1], 1e-12)
    roll_idx = np.argmax(cumsum >= (0.85 * total_pow)[:, None], axis=1)
    rolloff = roll_idx / max(1, mag.shape[1] - 1)

    geo = np.exp(np.mean(np.log(np.maximum(mag, 1e-12)), axis=1))
    arith = np.maximum(np.mean(mag, axis=1), 1e-12)
    flatness = np.clip(geo / arith, 0.0, 1.0)

    if n_frames > 1:
        diff_mag = np.diff(mag, axis=0)
        flux = np.sqrt(np.mean(np.square(np.maximum(diff_mag, 0.0)), axis=1))
        onset = np.sum(np.maximum(diff_mag, 0.0), axis=1) / mag.shape[1]
    else:
        flux = np.zeros(1, dtype=np.float64)
        onset = np.zeros(1, dtype=np.float64)

    bass_mask = freqs < 150.0
    mid_mask = (freqs >= 150.0) & (freqs <= 4000.0)
    treble_mask = freqs > 4000.0
    e_sum = max(float(np.sum(power)), 1e-12)
    bass_r = float(np.sum(power[:, bass_mask])) / e_sum
    mid_r = float(np.sum(power[:, mid_mask])) / e_sum
    treble_r = float(np.sum(power[:, treble_mask])) / e_sum

    # Rough tempo from onset envelope autocorrelation (60..190 BPM).
    fps = sr / HOP
    min_lag = max(1, int(round(fps * 60.0 / 190.0)))
    max_lag = min(max(min_lag + 1, onset.size // 2), int(round(fps * 60.0 / 60.0)))
    tempo_norm = 0.0
    clarity = 0.0
    if onset.size > min_lag + 2 and max_lag > min_lag:
        oc = onset - np.mean(onset)
        denom = float(np.sum(oc * oc))
        if denom > 1e-12:
            best_c = -1.0
            best_lag = min_lag
            for lag in range(min_lag, max_lag + 1):
                c = float(np.sum(oc[:-lag] * oc[lag:])) / denom
                if c > best_c:
                    best_c = c
                    best_lag = lag
            bpm = 60.0 * fps / max(1, best_lag)
            tempo_norm = max(0.0, min(1.0, bpm / 200.0))
            clarity = max(0.0, min(1.0, best_c))

    fb40 = build_slaney_mel_filterbank(sr=sr, n_fft=N_FFT, n_mels=40)
    log_mel40 = np.log(np.maximum(mag.astype(np.float32) @ fb40.T, 1e-6))
    mfcc = log_mel40 @ _dct_matrix(N_MFCC, 40).T

    out = np.zeros(FEATURE_DIM, dtype=np.float32)
    p10, p90 = float(np.percentile(rms, 10)), float(np.percentile(rms, 90))
    out[0] = float(np.mean(rms))
    out[1] = float(np.std(rms))
    out[2] = p10
    out[3] = p90
    out[4] = p90 - p10
    out[5] = float(np.mean(zcr))
    out[6] = float(np.std(zcr))
    out[7] = float(np.mean(centroid))
    out[8] = float(np.std(centroid))
    out[9] = float(np.mean(rolloff))
    out[10] = float(np.std(rolloff))
    out[11] = float(np.mean(flatness))
    out[12] = float(np.std(flatness))
    out[13] = float(np.mean(flux))
    out[14] = float(np.std(flux))
    out[15] = bass_r
    out[16] = mid_r
    out[17] = treble_r
    out[18] = float(np.mean(onset))
    out[19] = float(np.std(onset))
    out[20] = tempo_norm
    out[21] = clarity
    out[22:35] = np.mean(mfcc, axis=0)
    out[35:48] = np.std(mfcc, axis=0)
    out = np.nan_to_num(out, nan=0.0, posinf=0.0, neginf=0.0)
    return out


def heuristic_arousal(features: np.ndarray) -> float:
    """Zero-parameter acoustic energy heuristic in [0, 1] from DSP-48."""
    f = np.asarray(features, dtype=np.float64)
    if f.size < FEATURE_DIM:
        return 0.5
    rms_score = min(1.0, max(0.0, f[0] / 0.25))
    cent_score = min(1.0, max(0.0, f[7] / 0.45))
    onset_score = min(1.0, max(0.0, f[18] / 0.15))
    tempo_score = min(1.0, max(0.0, f[20])) * (0.4 + 0.6 * f[21])
    raw = 0.40 * rms_score + 0.25 * cent_score + 0.25 * onset_score + 0.10 * tempo_score
    return float(min(1.0, max(0.0, raw)))
