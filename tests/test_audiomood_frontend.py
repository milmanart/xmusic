"""Tests for Essentia MusiCNN frontend, DSP-48 baseline, streaming aggregation, and reference vectors."""
from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np

from tools.audiomood.dsp_features import FEATURE_DIM, extract_dsp48, heuristic_arousal
from tools.audiomood.essentia_frontend import (
    N_MELS,
    PATCH_FRAMES,
    SAMPLE_RATE,
    aggregate_predictions,
    build_slaney_mel_filterbank,
    extract_patches,
    log_mel_spectrogram,
    merge_intervals,
)

ROOT = Path(__file__).resolve().parents[1]


def test_slaney_mel96_unit_tri_and_log_compression():
    fb = build_slaney_mel_filterbank(sr=SAMPLE_RATE, n_fft=512, n_mels=N_MELS)
    assert fb.shape == (96, 257)
    assert np.all(np.isfinite(fb))
    assert np.all(fb >= 0.0)
    # Every active band should have positive energy weight.
    assert np.all(np.sum(fb, axis=1) > 0.0)

    t = np.arange(SAMPLE_RATE * 1, dtype=np.float32) / SAMPLE_RATE
    wave = 0.2 * np.sin(2.0 * math.pi * 440.0 * t)
    mel = log_mel_spectrogram(wave, sr=SAMPLE_RATE)
    assert mel.shape[1] == 96
    assert np.all(np.isfinite(mel))
    assert np.all(mel >= 0.0)


def test_streaming_patches_skip_silence_and_unique_coverage():
    sr = SAMPLE_RATE
    t = np.arange(sr * 10, dtype=np.float32) / sr
    # 5 s silence followed by 5 s tone.
    wave = 0.2 * np.sin(2.0 * math.pi * 440.0 * t)
    wave[: sr * 5] = 0.0
    patches = extract_patches(wave, sr=sr)
    assert len(patches) >= 1
    for pt in patches:
        assert pt.mel.shape == (1, PATCH_FRAMES, N_MELS)
        assert pt.start_sample >= sr * 2  # silent leading patches skipped

    # Overlapping and duplicated intervals must NOT inflate coverage past unique duration.
    assert merge_intervals([(0, 3000), (1500, 4500), (0, 3000)]) == [(0, 4500)]
    agg = aggregate_predictions(
        intervals_ms=[(0, 3000), (1500, 4500), (0, 3000)],
        arousals_1_9=[2.0, 2.0, 2.0],
        valences_1_9=[5.0, 5.0, 5.0],
        total_duration_ms=10_000,
    )
    assert agg["valid_duration_ms"] == 4500
    assert abs(agg["coverage"] - 0.45) < 1e-4
    assert agg["theme"] == "CALM"

    mixed = aggregate_predictions(
        intervals_ms=[(0, 3000), (3000, 6000)],
        arousals_1_9=[1.5, 8.5],
        valences_1_9=[5.0, 5.0],
        total_duration_ms=6000,
    )
    assert mixed["theme"] == "MIXED"

    low_cov = aggregate_predictions(
        intervals_ms=[(0, 1000)],
        arousals_1_9=[8.0],
        valences_1_9=[5.0],
        total_duration_ms=30_000,
    )
    assert low_cov["theme"] == "UNKNOWN"


def test_dsp48_ordering_and_reference_vectors():
    sr = SAMPLE_RATE
    rng = np.random.default_rng(7)
    t = np.arange(sr * 4, dtype=np.float32) / sr
    quiet = 0.03 * np.sin(2.0 * math.pi * 120.0 * t)
    loud = 0.30 * (np.sin(2.0 * math.pi * 2.5 * t) > 0.5).astype(np.float32) * rng.standard_normal(t.size).astype(np.float32)

    fq = extract_dsp48(quiet, sr=sr)
    fl = extract_dsp48(loud, sr=sr)
    assert fq.shape == (FEATURE_DIM,) and fl.shape == (FEATURE_DIM,)
    assert np.all(np.isfinite(fq)) and np.all(np.isfinite(fl))
    assert heuristic_arousal(fq) < heuristic_arousal(fl)

    ref_path = ROOT / "docs" / "audiomood_reference_vectors.json"
    ref = json.loads(ref_path.read_text(encoding="utf-8"))
    assert ref["mel_shape"][1] == 96
    assert len(ref["dsp48_first18"]) == 18
