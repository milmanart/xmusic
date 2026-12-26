"""Download & evaluate Essentia MusiCNN + DEAM v2 ONNX models on PC (research only; NEVER bundled in APK).

Models are stored strictly in %TEMP%/xmusic_audiomood_research/models/ (outside the repo).
Also exports deterministic frontend/DSP reference vectors to docs/audiomood_reference_vectors.json
for Kotlin <-> Python numerical parity tests.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import time
import urllib.request
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from tools.audiomood.dsp_features import extract_dsp48, heuristic_arousal  # noqa: E402
from tools.audiomood.essentia_frontend import (  # noqa: E402
    HOP,
    SAMPLE_RATE,
    aggregate_predictions,
    extract_patches,
    log_mel_spectrogram,
)

BACKBONE_URL = "https://essentia.upf.edu/models/feature-extractors/musicnn/msd-musicnn-1.onnx"
HEAD_URL = "https://essentia.upf.edu/models/classification-heads/deam/deam-msd-musicnn-2.onnx"
MODEL_DIR = Path(os.environ.get("TEMP", "/tmp")) / "xmusic_audiomood_research" / "models"
REPO_ROOT = Path(__file__).resolve().parents[2]


def download_models(dest: Path = MODEL_DIR) -> tuple[Path, Path]:
    dest.mkdir(parents=True, exist_ok=True)
    bb = dest / "msd-musicnn-1.onnx"
    hd = dest / "deam-msd-musicnn-2.onnx"
    for url, path in ((BACKBONE_URL, bb), (HEAD_URL, hd)):
        if not path.is_file() or path.stat().st_size == 0:
            req = urllib.request.Request(url, headers={"User-Agent": "xMusic-research"})
            print(f"Downloading {url} -> {path}")
            with urllib.request.urlopen(req, timeout=60) as resp:
                path.write_bytes(resp.read())
        print(f"  {path.name}: {path.stat().st_size} bytes, sha256={hashlib.sha256(path.read_bytes()).hexdigest()[:16]}")
    return bb, hd


def make_probe_waveforms(sr: int = SAMPLE_RATE, sec: float = 12.0) -> dict[str, np.ndarray]:
    rng = np.random.default_rng(42)
    t = np.arange(int(sr * sec), dtype=np.float32) / sr
    # 1. Quiet ambient drone (calm)
    ambient = (0.04 * np.sin(2 * np.pi * 110 * t) + 0.03 * np.sin(2 * np.pi * 165 * t)).astype(np.float32)
    # 2. Energetic rhythmic pulse (energy)
    beat_env = (np.sin(2 * np.pi * 2.2 * t) > 0.65).astype(np.float32)
    energetic = (0.28 * beat_env * rng.standard_normal(t.size).astype(np.float32) +
                 0.20 * np.sin(2 * np.pi * 880 * t)).astype(np.float32)
    # 3. Silent intro (4 s) + moderate melody
    melody = 0.12 * np.sin(2 * np.pi * (330 + 60 * np.sin(2 * np.pi * 0.5 * t)) * t)
    melody[:sr * 4] = 0.0
    # 4. Dynamic transition (quiet first half -> energetic second half)
    trans = np.concatenate([ambient[:ambient.size // 2], energetic[:energetic.size // 2]])
    # 5. Vocal-band sweep
    sweep = (0.14 * np.sin(2 * np.pi * (250 + 500 * t / sec) * t)).astype(np.float32)
    # 6. Pure silence
    silence = np.zeros_like(t)
    return {
        "ambient_calm": ambient,
        "rhythmic_energy": energetic,
        "silent_intro_melody": melody.astype(np.float32),
        "dynamic_transition": trans.astype(np.float32),
        "vocal_band_sweep": sweep,
        "pure_silence": silence,
    }


def decode_audio_av(path: Path, target_sr: int = SAMPLE_RATE, max_sec: float = 45.0) -> np.ndarray | None:
    try:
        import av
    except ImportError:
        return None
    try:
        with av.open(str(path)) as container:
            resampler = av.AudioResampler(format="flt", layout="mono", rate=target_sr)
            chunks = []
            total = 0
            limit = int(target_sr * max_sec)
            for frame in container.decode(audio=0):
                for out in resampler.resample(frame):
                    arr = out.to_ndarray().reshape(-1).astype(np.float32)
                    chunks.append(arr)
                    total += arr.size
                    if total >= limit:
                        break
                if total >= limit:
                    break
            if not chunks:
                return None
            return np.concatenate(chunks)[:limit]
    except Exception:
        return None


def find_local_audio(limit: int = 20) -> list[Path]:
    exts = {".mp3", ".flac", ".wav", ".m4a", ".ogg", ".opus"}
    out: list[Path] = []
    for root in (Path.home() / "Music", Path.home() / "Downloads"):
        if not root.is_dir():
            continue
        for p in root.rglob("*"):
            if p.suffix.lower() in exts and p.is_file():
                out.append(p)
                if len(out) >= limit:
                    return out
    return out


def write_reference_vectors() -> Path:
    """Writes small deterministic sine/chirp reference vectors for Kotlin <-> Python numerical parity tests."""
    sr = SAMPLE_RATE
    n = sr * 1  # 1 second = 16000 samples
    t = np.arange(n, dtype=np.float64) / sr
    wave = (0.25 * np.sin(2.0 * np.pi * 440.0 * t) + 0.10 * np.sin(2.0 * np.pi * 1000.0 * t)).astype(np.float32)
    mel = log_mel_spectrogram(wave, sr=sr)
    dsp = extract_dsp48(wave, sr=sr)
    fixture = {
        "sample_rate": sr,
        "length": n,
        "mel_shape": list(mel.shape),
        "mel_frame0_first8": [round(float(v), 6) for v in mel[0, :8]],
        "mel_frame10_mid8": [round(float(v), 6) for v in mel[10, 44:52]],
        "mel_mean": round(float(np.mean(mel)), 6),
        "dsp48_first18": [round(float(v), 6) for v in dsp[:18]],
        "heuristic_arousal": round(heuristic_arousal(dsp), 6),
        "hop": HOP,
    }
    out = REPO_ROOT / "docs" / "audiomood_reference_vectors.json"
    out.write_text(json.dumps(fixture, indent=2), encoding="utf-8")
    print(f"Wrote reference vectors -> {out}")
    return out


def evaluate_models(bb_path: Path, hd_path: Path) -> dict:
    import onnxruntime as ort

    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 1
    sess_opts.inter_op_num_threads = 1
    t0 = time.perf_counter()
    bb = ort.InferenceSession(str(bb_path), sess_options=sess_opts, providers=["CPUExecutionProvider"])
    hd = ort.InferenceSession(str(hd_path), sess_options=sess_opts, providers=["CPUExecutionProvider"])
    cold_load_ms = (time.perf_counter() - t0) * 1000.0

    bb_in = bb.get_inputs()[0].name
    bb_out = next((o.name for o in bb.get_outputs() if o.name == "embeddings" or (len(o.shape) == 2 and o.shape[1] == 200)), bb.get_outputs()[0].name)
    hd_in = hd.get_inputs()[0].name
    hd_out = hd.get_outputs()[0].name
    bb_out_shape = next(o.shape for o in bb.get_outputs() if o.name == bb_out)
    print(f"Backbone: {bb_in} {bb.get_inputs()[0].shape} -> {bb_out} {bb_out_shape}")
    print(f"Head:     {hd_in} {hd.get_inputs()[0].shape} -> {hd_out} {hd.get_outputs()[0].shape}")
    print(f"Cold load (1 thread CPU): {cold_load_ms:.1f} ms")

    items: list[tuple[str, str, np.ndarray]] = []
    for name, wav in make_probe_waveforms().items():
        items.append(("synthetic", name, wav))
    for p in find_local_audio(20):
        wav = decode_audio_av(p)
        if wav is not None and wav.size >= SAMPLE_RATE * 5:
            items.append(("local_audio", p.name[:40], wav))

    results = []
    patch_times: list[float] = []
    for source, name, wav in items:
        patches = extract_patches(wav)
        arousals: list[float] = []
        valences: list[float] = []
        intervals_ms: list[tuple[int, int]] = []
        for pt in patches:
            ts = time.perf_counter()
            emb = bb.run([bb_out], {bb_in: pt.mel})[0]
            pred = hd.run([hd_out], {hd_in: emb})[0]
            patch_times.append((time.perf_counter() - ts) * 1000.0)
            # DEAM v2 output: [valence, arousal] in 1..9
            val, aro = float(pred[0, 0]), float(pred[0, 1])
            valences.append(val)
            arousals.append(aro)
            intervals_ms.append((int(pt.start_sample * 1000 / SAMPLE_RATE), int(pt.end_sample * 1000 / SAMPLE_RATE)))
        dur_ms = int(wav.size * 1000 / SAMPLE_RATE)
        agg = aggregate_predictions(intervals_ms, arousals, valences, dur_ms)
        dsp_aro = heuristic_arousal(extract_dsp48(wav))
        row = {"source": source, "name": name, "dur_s": round(dur_ms / 1000.0, 2), "dsp_arousal": round(dsp_aro, 4), **agg}
        results.append(row)
        print(f"  [{source:11s}] {name:24s} wins={agg['window_count']:2d} cov={agg['coverage']:.2f} "
              f"deam_a={agg['arousal_norm']} std={agg['arousal_std']:.3f} dsp_a={dsp_aro:.3f} theme={agg['theme']}")

    summary = {
        "cold_load_ms": round(cold_load_ms, 2),
        "patch_count": len(patch_times),
        "patch_p50_ms": round(float(np.percentile(patch_times, 50)), 2) if patch_times else 0.0,
        "patch_p95_ms": round(float(np.percentile(patch_times, 95)), 2) if patch_times else 0.0,
        "backbone_shape": {"in": bb.get_inputs()[0].shape, "out_name": bb_out, "out": bb_out_shape},
        "head_shape": {"in": hd.get_inputs()[0].shape, "out": hd.get_outputs()[0].shape},
        "results": results,
    }
    print(f"Summary: patches={summary['patch_count']} p50={summary['patch_p50_ms']} ms p95={summary['patch_p95_ms']} ms")
    report_path = MODEL_DIR.parent / "deam_v2_eval_report.json"
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"Saved report -> {report_path}")
    return summary


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--download", action="store_true")
    ap.add_argument("--eval", action="store_true")
    ap.add_argument("--refs", action="store_true")
    args = ap.parse_args()
    if args.refs or (not args.download and not args.eval):
        write_reference_vectors()
    if args.download:
        download_models()
    if args.eval:
        bb = MODEL_DIR / "msd-musicnn-1.onnx"
        hd = MODEL_DIR / "deam-msd-musicnn-2.onnx"
        if not bb.is_file() or not hd.is_file():
            print("Models not found; run with --download first", file=sys.stderr)
            return 1
        evaluate_models(bb, hd)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
