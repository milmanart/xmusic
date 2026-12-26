"""Tests for unified 10-mood personalization (MoodPriorV2) and Windows Desktop store/tracker."""
from __future__ import annotations

import json
import math
from pathlib import Path

from xmusic.personalization import (
    MOOD_KEYS,
    DesktopChoiceTracker,
    DesktopPersonalizationStore,
    canonical_mood_key,
    merge_account_buckets,
    rank_home_filters,
    score_mood_prior_v2,
)

VECTORS_PATH = Path(__file__).resolve().parent.parent / "docs" / "mood_prior_v2_vectors.json"


def test_golden_vectors_exact_parity():
    data = json.loads(VECTORS_PATH.read_text(encoding="utf-8"))
    assert tuple(data["moodKeys"]) == MOOD_KEYS
    for vec in data["vectors"]:
        actual = score_mood_prior_v2(
            local_hour=vec["localHour"],
            day_of_week=vec["dayOfWeek"],
            is_weekend=vec["isWeekend"],
            month=vec["month"],
            device_kind=vec["deviceKind"],
            focus_mode=vec["focusMode"],
            c_global=vec["cGlobal"],
            c_hours=vec["cHours"],
            c_months=vec["cMonths"],
            c_impressions=vec["cImpressions"],
        )
        assert math.isclose(sum(actual.values()), 1.0, abs_tol=1e-9), vec["name"]
        for k in MOOD_KEYS:
            assert math.isclose(actual[k], vec["expected"][k], abs_tol=1e-9), f"{vec['name']}:{k}"


def test_canonical_mood_key_cross_language():
    assert canonical_mood_key("Relax") == "relax"
    assert canonical_mood_key("Отдых") == "relax"
    assert canonical_mood_key("Концентрация") == "focus"
    assert canonical_mood_key("Focus") == "focus"
    assert canonical_mood_key("Хорошее настроение") == "feel_good"
    assert canonical_mood_key("Podcasts") == "podcasts"
    assert canonical_mood_key("Подкасты") == "podcasts"
    assert canonical_mood_key("Unknown Mystery Mood") is None


def test_real_plays_change_ranking_without_treating_impressions_as_clicks():
    # Cold night favors sleep & relax.
    cold = score_mood_prior_v2(
        local_hour=23, day_of_week=2, is_weekend=False, month=12, device_kind="desktop",
    )
    assert cold["relax"] > cold["focus"]

    # Global and time-slot choices favor Focus and Sad. Unattributed impressions have no effect.
    suppressed = score_mood_prior_v2(
        local_hour=23, day_of_week=2, is_weekend=False, month=12, device_kind="desktop",
        c_global={"focus": 10.0, "sad": 5.0},
        c_hours={"wd:23": {"focus": 6.0, "sad": 3.0}},
        c_impressions={"relax": 20.0, "focus": 12.0, "sad": 7.0},
    )
    assert suppressed["relax"] < suppressed["focus"]
    assert suppressed["relax"] < suppressed["sad"]
    assert suppressed == score_mood_prior_v2(
        local_hour=23, day_of_week=2, is_weekend=False, month=12, device_kind="desktop",
        c_global={"focus": 10.0, "sad": 5.0},
        c_hours={"wd:23": {"focus": 6.0, "sad": 3.0}},
    )

    # After user picks Relax manually, Relax immediately climbs back up (no permanent ban).
    recovered = score_mood_prior_v2(
        local_hour=23, day_of_week=2, is_weekend=False, month=12, device_kind="desktop",
        c_global={"focus": 10.0, "sad": 5.0, "relax": 4.0},
        c_hours={"wd:23": {"focus": 6.0, "sad": 3.0, "relax": 4.0}},
        c_impressions={"relax": 21.0, "focus": 12.0, "sad": 7.0},
    )
    assert recovered["relax"] > suppressed["relax"]


def test_undated_monthly_buckets_do_not_imply_seasonality():
    # Single active month: seasonality disabled (matches no-month baseline).
    base = score_mood_prior_v2(
        local_hour=15, day_of_week=3, is_weekend=False, month=12, device_kind="desktop",
        c_global={"sad": 10.0, "energize": 10.0},
    )
    one_month = score_mood_prior_v2(
        local_hour=15, day_of_week=3, is_weekend=False, month=12, device_kind="desktop",
        c_global={"sad": 10.0, "energize": 10.0},
        c_months={"12": {"sad": 10.0}},
    )
    for k in MOOD_KEYS:
        assert math.isclose(base[k], one_month[k], abs_tol=1e-9)

    # Old buckets do not preserve which years a month was observed in.
    dec = score_mood_prior_v2(
        local_hour=15, day_of_week=3, is_weekend=False, month=12, device_kind="desktop",
        c_global={"sad": 8.0, "energize": 8.0},
        c_months={"1": {"sad": 12.0}, "7": {"energize": 12.0}},
    )
    jul = score_mood_prior_v2(
        local_hour=15, day_of_week=3, is_weekend=False, month=7, device_kind="desktop",
        c_global={"sad": 8.0, "energize": 8.0},
        c_months={"1": {"sad": 12.0}, "7": {"energize": 12.0}},
    )
    assert dec == jul


def test_rank_home_filters_pins_podcasts_last():
    raw = [
        {"title": "Podcasts", "params": "p_pod"},
        {"title": "Relax", "params": "p_rel"},
        {"title": "Focus", "params": "p_foc"},
        {"title": "Workout", "params": "p_wrk"},
    ]
    probs = {k: 0.05 for k in MOOD_KEYS}
    probs["focus"] = 0.50
    probs["workout"] = 0.08
    probs["relax"] = 0.02
    ranked = rank_home_filters(raw, probs)
    assert ranked[0]["canonicalKey"] == "focus"
    assert ranked[0]["gradient"] > ranked[2]["gradient"]
    assert ranked[-1]["canonicalKey"] == "podcasts"
    assert ranked[-1]["isPodcast"] is True
    assert ranked[-1]["gradient"] == 0.0


def test_rank_home_filters_scores_the_whole_row_without_promoting_unknowns():
    titles = ["Podcasts", "Workout", "New category", "Energize", "Focus", "Sleep", "Relax", "Feel Good", "Party"]
    raw = [{"title": title, "params": str(idx)} for idx, title in enumerate(titles)]
    probs = {"focus": 0.30, "energize": 0.18, "feel_good": 0.16, "relax": 0.12,
             "workout": 0.06, "party": 0.01, "sleep": 0.002}

    ranked = rank_home_filters(raw, probs)
    assert [row["title"] for row in ranked] == [
        "Focus", "Relax", "Energize", "Feel Good", "Workout", "Party", "Sleep", "New category", "Podcasts",
    ]
    assert [row["params"] for row in ranked] == ["4", "6", "3", "7", "1", "8", "5", "2", "0"]
    for field in ("relevance", "gradient"):
        values = [row[field] for row in ranked]
        assert values == sorted(values, reverse=True)
    assert ranked[1]["probability"] < ranked[2]["probability"]
    assert ranked[-2]["probability"] == 0.0

    with_strong_habit = rank_home_filters(raw, {**probs, "workout": 0.26})
    assert [row["title"] for row in with_strong_habit[:3]] == ["Focus", "Workout", "Relax"]

    tied = rank_home_filters(raw, {"relax": 0.4, "energize": 0.4, "sleep": 0.1, "workout": 0.1})
    assert [row["title"] for row in tied[:4]] == ["Energize", "Relax", "Workout", "Sleep"]


def test_desktop_store_tracker_dedup_qualification_and_tombstone(tmp_path):
    now_ms = [1_766_700_000_000]
    pushed: list[int] = []
    store = DesktopPersonalizationStore(tmp_path / "pers.db", device_id_fn=lambda: "pc-1")
    tracker = DesktopChoiceTracker(
        store,
        on_bucket_changed=lambda: pushed.append(store.seq()),
        now_ms_fn=lambda: now_ms[0],
    )

    try:
        # Remote phone playback must NEVER be recorded into PC bucket.
        tracker.on_play("v_remote", duration_ms=180_000, source="remote", origin="remote_phone", mood_category_id="Focus")
        for s in (0, 4, 8, 12, 16, 20, 24, 28, 32):
            assert tracker.on_playback_tick("v_remote", float(s), 180.0, True) is False
        assert store.seq() == 0

        # Autoplay must NEVER be recorded.
        tracker.on_play("v_auto", duration_ms=180_000, source="autoplay", origin="pc_local", mood_category_id="Focus")
        for s in (0, 4, 8, 12, 16, 20, 24, 28, 32):
            assert tracker.on_playback_tick("v_auto", float(s), 180.0, True) is False
        assert store.seq() == 0

        # Seek jump (>5s) and muted/non-realtime ticks must NOT qualify prematurely.
        tracker.on_play("v_seek", duration_ms=180_000, source="home_chip", origin="pc_local", mood_category_id="Focus", prompted=True)
        assert tracker.on_playback_tick("v_seek", 0.0, 180.0, True, audible=True, wall_mono_s=0.0) is False
        assert tracker.on_playback_tick("v_seek", 60.0, 180.0, True, audible=True, wall_mono_s=4.0) is False
        assert tracker.on_playback_tick("v_seek", 64.0, 180.0, True, audible=False, wall_mono_s=8.0) is False
        assert store.seq() == 0

        # Real 30s audible playback qualifies once with weight 0.5 (prompted).
        for s in range(64, 100, 4):
            tracker.on_playback_tick("v_seek", float(s), 180.0, True, audible=True, wall_mono_s=float(s))
        assert store.seq() == 1
        local_bucket = store.build_local_bucket(now_ms[0])
        assert math.isclose(local_bucket["global"]["focus"], 0.5, abs_tol=1e-6)
        assert pushed == [1]

        # Visible chip impressions deduplicate per (session_id, canonicalKey) with uniform weight 1.0.
        added = tracker.record_visible_impressions("sess1", [
            {"canonicalKey": "focus", "rank": 0},
            {"canonicalKey": "relax", "rank": 2},
            {"canonicalKey": "relax", "rank": 2},
            {"canonicalKey": "podcasts", "rank": 9},
        ])
        assert added == 2
        local_bucket = store.build_local_bucket(now_ms[0])
        assert math.isclose(local_bucket["impressions"]["focus"], 1.0, abs_tol=1e-6)
        assert math.isclose(local_bucket["impressions"]["relax"], 1.0, abs_tol=1e-6)
        assert "podcasts" not in local_bucket["impressions"]

        # Cross-device merge applies 0.6 slot weight to other devices and keeps impression weight 1.0 aligned with global.
        remote_state = {
            "erase_epoch": 0,
            "state_rev": 3,
            "devices": {
                "phone-1": {
                    "schema_version": 1,
                    "seq": 5,
                    "erase_epoch": 0,
                    "device_kind": "mobile",
                    "ref_utc_ms": now_ms[0],
                    "global": {"workout": 2.0},
                    "hours": {"wd:14": {"workout": 2.0}},
                    "months": {"12": {"workout": 2.0}},
                    "impressions": {"workout": 4.0},
                },
            },
        }
        assert store.apply_remote_state(remote_state) is False
        assert store.state_rev() == 3
        # Stale state_rev within same erase_epoch is ignored.
        assert store.apply_remote_state({"erase_epoch": 0, "state_rev": 2, "devices": {}}) is False
        merged = store.merged_account_buckets(now_ms[0])
        cg, ch, _cm, ci = merge_account_buckets(merged, "pc-1", now_ms[0])
        assert math.isclose(cg["workout"], 2.0, abs_tol=1e-6)
        assert math.isclose(ch["wd:14"]["workout"], 1.2, abs_tol=1e-6)
        assert math.isclose(ci["workout"], 4.0, abs_tol=1e-6)

        # Remote erase_epoch tombstone wipes local history and rejects older epoch state.
        assert store.apply_remote_state({"erase_epoch": 2, "state_rev": 4, "devices": {}}) is True
        assert store.erase_epoch() == 2
        assert store.build_local_bucket(now_ms[0])["global"] == {}
        assert store.apply_remote_state(remote_state) is False
        assert store.erase_epoch() == 2

        # Offline erase sets pending_clear_epoch and rejects older server states until confirmed.
        new_epoch = store.erase_all()
        assert new_epoch == 3
        assert store.pending_clear_epoch() == 3
        assert store.apply_remote_state({"erase_epoch": 2, "state_rev": 9, "devices": {"phone-1": {"global": {"sad": 5.0}}}}) is False
        store.confirm_clear(3, 5)
        assert store.pending_clear_epoch() == 0
        assert store.state_rev() == 5

        # Account switching isolates local events so account A never leaks into account B.
        assert store.set_account_id("acc-A") is False
        assert store.append_event(category_id="relax", action="play", weight=1.0) is True
        assert store.set_account_id("acc-B") is True
        assert store.build_local_bucket(now_ms[0])["global"] == {}
        assert store.seq() == 0
    finally:
        store.close()
