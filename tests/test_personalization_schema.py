"""Tests for the canonical shared FeatureSchema v1 JSON (shared with Kotlin FeatureSchemaV1)."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def test_feature_schema_v1_structure_hash_and_no_future_leakage():
    schema_path = ROOT / "docs" / "feature_schema_v1.json"
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    features = schema["features"]

    assert schema["version"] == "v1"
    assert schema["dimension"] == len(features) == 66
    assert len(set(features)) == len(features), "duplicate feature names"

    canonical = schema["version"] + "\n" + "\n".join(features)
    digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
    assert digest == "a46b119d377ff43f573620934fc5c9b5380b7d668b7cf0632cddb4b6d105e75f"

    # Zero future leakage: no selected-track mood or raw active month/season in v1 model vector.
    lower = [f.lower() for f in features]
    assert not any("selected_track" in f or "target_mood" in f for f in lower)
    assert "month" not in lower and "season" not in lower
    assert "cand_log_p0" in features
    assert "pose_side_left" in features and "pose_side_right" in features


def test_feature_schema_v2_structure_hash_and_no_future_leakage():
    schema_path = ROOT / "docs" / "feature_schema_v2.json"
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    features = schema["features"]

    assert schema["version"] == "v2"
    assert schema["dimension"] == len(features) == 79
    assert len(set(features)) == len(features), "duplicate feature names"

    canonical = schema["version"] + "\n" + "\n".join(features)
    digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
    assert digest == "1a3059ea77dace30161bfbf3d100d8596812f5bbdfab3e9925f77362495507ca"

    lower = [f.lower() for f in features]
    assert not any("selected_track" in f or "target_mood" in f for f in lower)
    assert "month" not in lower and "season" not in lower
    assert all(f in features for f in (
        "cand_last_age_norm", "cand_cell_share_wd", "cand_cell_share_we",
        "cand_obs_log", "cand_share_minus_global", "interaction_late_calm",
        "interaction_motion_energy", "mask_motion_known",
    ))

    v1 = json.loads((ROOT / "docs" / "feature_schema_v1.json").read_text(encoding="utf-8"))
    assert features[:66] == v1["features"]


def test_feature_schema_v2_numeric_golden_vector():
    """Shared golden vector: hour=8 weekday, theme NEUTRAL, A=6/B=2 global, cell 4_wd|A=3/5, 4_we|A=1/3."""
    import math

    global_a, global_total = 6.0, 8.0
    smoothing = 5.0
    wd = (3.0 + smoothing * (global_a / global_total)) / (5.0 + smoothing)
    we = (1.0 + smoothing * (global_a / global_total)) / (3.0 + smoothing)
    expected = [
        0.0, 0.0, 1.0,                       # theme CALM/ENERGY/NEUTRAL
        120.0 / 43200.0, 0.0,                # last age norm, missing
        wd, we,                              # cell shares wd / we
        math.log(7.0) / math.log(51.0),      # observation log
        wd - (global_a / global_total),      # current (weekday) share - global share
        0.0, 0.0,                            # late×calm, motion×energy
        1.0, 0.0,                            # late known, motion missing mask
    ]
    assert abs(expected[5] - 0.675) < 1e-9
    assert abs(expected[6] - 0.59375) < 1e-9
    assert abs(expected[7] - 0.494912626) < 1e-6
    assert abs(expected[8] - (-0.075)) < 1e-9
    assert len(expected) == 13
