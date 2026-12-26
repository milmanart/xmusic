"""Unified 10-mood personalization engine (MoodPriorV2) and local SQLite store for xMusic Desktop.

Design invariants (shared 1:1 with Android ``MoodPriorV2.kt``, parity validated via ``docs/mood_prior_v2_vectors.json``):
- Predicts all 10 YouTube Music mood categories directly as string-keyed maps (never positional ``[10]`` arrays).
- ``podcasts`` is excluded from scoring and always pinned last by the UI.
- Append-only SQLite event journal is the source of truth; per-device buckets are derived strictly from local events
  (never merged remote state) and carry ``ref_utc_ms``, monotonic ``seq``, and ``erase_epoch``.
- Connect broker stores buckets without decay; clients apply exponential decay at read time.
- Cross-device merge weights apply only at read time (own: global/slot/month/imp = 1.0; other: 1.0/0.6/1.0/0.5).
- Zero background loops; tick updates happen passively from player state reads with bounded deltas.
"""
from __future__ import annotations

import json
import logging
import math
import sqlite3
import threading
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

from .paths import data_dir

log = logging.getLogger(__name__)

SCHEMA_VERSION = 1
MOOD_KEYS: tuple[str, ...] = (
    "relax",
    "energize",
    "sad",
    "sleep",
    "romance",
    "party",
    "commute",
    "feel_good",
    "workout",
    "focus",
)
MOOD_KEY_SET = frozenset(MOOD_KEYS)

HALF_LIFE_GLOBAL_DAYS = 90.0
HALF_LIFE_HOUR_DAYS = 49.0
HALF_LIFE_MONTH_DAYS = 540.0
HALF_LIFE_IMPRESSION_DAYS = 90.0
MAX_BUCKET_AGE_DAYS = 540.0
MS_PER_DAY = 86_400_000.0

_MOOD_PATTERNS: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("podcasts", ("podcast", "подкаст")),
    ("sleep", ("sleep", "сон", "тихо")),
    ("relax", ("relax", "отдых", "спокой", "calm", "chill", "релакс")),
    ("focus", ("focus", "концентр", "фокус", "учёб", "учеб")),
    ("workout", ("workout", "трениров", "спорт")),
    ("party", ("party", "вечерин")),
    ("feel_good", ("feel good", "хорошее настроение", "позитив")),
    ("energize", ("energ", "энерг", "бодр")),
    ("commute", ("commute", "дорог", "поездк")),
    ("romance", ("romanc", "романт")),
    ("sad", ("sad", "груст")),
)


def canonical_mood_key(title: str | None) -> str | None:
    if not title:
        return None
    s = str(title).strip().lower()
    if not s:
        return None
    if s in MOOD_KEY_SET or s == "podcasts":
        return s
    for key, tokens in _MOOD_PATTERNS:
        if any(tok in s for tok in tokens):
            return key
    return None


def is_podcast_title(title: str | None) -> bool:
    return canonical_mood_key(title) == "podcasts"


def slot_of_hour(hour: int) -> str:
    h = int(hour) % 24
    if h >= 22 or h < 6:
        return "night"
    if h <= 11:
        return "morning"
    if h <= 17:
        return "day"
    return "evening"


def slot_hours(slot: str) -> tuple[int, ...]:
    if slot == "night":
        return (22, 23, 0, 1, 2, 3, 4, 5)
    if slot == "morning":
        return (6, 7, 8, 9, 10, 11)
    if slot == "day":
        return (12, 13, 14, 15, 16, 17)
    return (18, 19, 20, 21)


def _decay(age_ms: float, half_life_days: float) -> float:
    if age_ms <= 0.0:
        return 1.0
    days = age_ms / MS_PER_DAY
    return math.pow(2.0, -days / half_life_days)


def local_calendar_of(utc_ms: int, tz_offset_min: int) -> tuple[int, int, bool, int]:
    """Return ``(local_hour 0..23, day_of_week 1=Mon..7=Sun, is_weekend, month 1..12)``."""
    local_ms = int(utc_ms) + int(tz_offset_min) * 60_000
    days = local_ms // 86_400_000
    ms_of_day = local_ms - days * 86_400_000
    hour = int(ms_of_day // 3_600_000)
    dow = int((days + 3) % 7) + 1
    z = days + 719_468
    era = (z if z >= 0 else z - 146_096) // 146_097
    doe = z - era * 146_097
    yoe = (doe - doe // 1460 + doe // 36524 - doe // 146_096) // 365
    doy = doe - (365 * yoe + yoe // 4 - yoe // 100)
    mp = (5 * doy + 2) // 153
    month = int(mp + (3 if mp < 10 else -9))
    return hour, dow, dow >= 6, month


def current_tz_offset_min(now_utc_ms: int | None = None) -> int:
    ts = (time.time() if now_utc_ms is None else now_utc_ms / 1000.0)
    dt = datetime.fromtimestamp(ts, tz=timezone.utc).astimezone()
    off = dt.utcoffset()
    return int(round(off.total_seconds() / 60.0)) if off is not None else 0


def qualification_threshold_ms(duration_ms: int) -> int:
    if 10_000 <= duration_ms <= 59_999:
        return duration_ms // 2
    if 1 <= duration_ms <= 9_999:
        return min(5_000, duration_ms)
    return 30_000


def _clamp(val: float, lo: float, hi: float) -> float:
    return lo if val < lo else (hi if val > hi else val)


def _normalize(weights: dict[str, float]) -> dict[str, float]:
    total = 0.0
    for k in MOOD_KEYS:
        total += weights[k]
    if total <= 0.0 or not math.isfinite(total):
        uni = 1.0 / len(MOOD_KEYS)
        return {k: uni for k in MOOD_KEYS}
    return {k: weights[k] / total for k in MOOD_KEYS}


def rule_priors(
    local_hour: int,
    day_of_week: int,
    is_weekend: bool,
    device_kind: str = "desktop",
    focus_mode: bool = False,
) -> dict[str, float]:
    h = int(local_hour) % 24
    dow = int(day_of_week)
    is_mobile = device_kind == "mobile"
    w = {k: 1.0 for k in MOOD_KEYS}

    if h >= 22 or h < 6:
        w["sleep"] += 2.2
        w["relax"] += 1.6
        w["sad"] += 0.6
        w["romance"] += 0.5
        w["workout"] -= 0.5
        w["commute"] -= 0.5
    elif 6 <= h <= 11:
        w["energize"] += 1.5
        w["feel_good"] += 1.0
        w["sleep"] -= 0.7
        w["party"] -= 0.5
        if not is_weekend:
            w["focus"] += 0.9 if is_mobile else 1.2
            if is_mobile:
                w["commute"] += 1.1
    elif 12 <= h <= 17:
        w["feel_good"] += 0.8
        w["energize"] += 0.8
        w["sleep"] -= 0.7
        if not is_weekend:
            w["focus"] += 1.4 if is_mobile else 1.8
            w["workout"] += 0.5
        else:
            w["feel_good"] += 0.7
            w["relax"] += 0.5
    else:
        w["relax"] += 1.2
        w["feel_good"] += 0.7
        w["romance"] += 0.6
        w["sad"] += 0.4
        if dow in (5, 6):
            w["party"] += 1.8
            w["energize"] += 0.7
        if not is_weekend and 17 <= h <= 19 and is_mobile:
            w["commute"] += 1.1

    if focus_mode:
        w["focus"] += 1.4
        w["relax"] += 0.4

    clamped = {k: max(0.1, w[k]) for k in MOOD_KEYS}
    return _normalize(clamped)


def merge_account_buckets(
    buckets: dict[str, dict],
    own_device_id: str | None,
    now_utc_ms: int,
) -> tuple[dict[str, float], dict[str, dict[str, float]], dict[str, dict[str, float]], dict[str, float]]:
    """Apply decay and cross-device weights at read time without mutating stored per-device buckets."""
    c_global = {k: 0.0 for k in MOOD_KEYS}
    c_hours: dict[str, dict[str, float]] = {}
    c_months: dict[str, dict[str, float]] = {}
    c_impressions = {k: 0.0 for k in MOOD_KEYS}

    for did, bucket in buckets.items():
        if not isinstance(bucket, dict):
            continue
        ref_ms = int(bucket.get("ref_utc_ms") or 0)
        if ref_ms <= 0:
            continue
        age_ms = max(0.0, float(now_utc_ms - ref_ms))
        if age_ms > MAX_BUCKET_AGE_DAYS * MS_PER_DAY:
            continue
        is_own = bool(own_device_id and did == own_device_id)
        slot_mul = 1.0 if is_own else 0.6
        imp_mul = 1.0

        d_global = _decay(age_ms, HALF_LIFE_GLOBAL_DAYS)
        d_hour = _decay(age_ms, HALF_LIFE_HOUR_DAYS)
        d_month = _decay(age_ms, HALF_LIFE_MONTH_DAYS)
        d_imp = _decay(age_ms, HALF_LIFE_IMPRESSION_DAYS)

        for k, v in (bucket.get("global") or {}).items():
            if k in MOOD_KEY_SET and isinstance(v, (int, float)) and math.isfinite(v) and v > 0.0:
                c_global[k] += float(v) * d_global

        for hkey, sub in (bucket.get("hours") or {}).items():
            if not isinstance(sub, dict):
                continue
            dst = c_hours.setdefault(str(hkey), {})
            for k, v in sub.items():
                if k in MOOD_KEY_SET and isinstance(v, (int, float)) and math.isfinite(v) and v > 0.0:
                    dst[k] = dst.get(k, 0.0) + float(v) * d_hour * slot_mul

        for mkey, sub in (bucket.get("months") or {}).items():
            if not isinstance(sub, dict):
                continue
            dst = c_months.setdefault(str(mkey), {})
            for k, v in sub.items():
                if k in MOOD_KEY_SET and isinstance(v, (int, float)) and math.isfinite(v) and v > 0.0:
                    dst[k] = dst.get(k, 0.0) + float(v) * d_month

        for k, v in (bucket.get("impressions") or {}).items():
            if k in MOOD_KEY_SET and isinstance(v, (int, float)) and math.isfinite(v) and v > 0.0:
                c_impressions[k] += float(v) * d_imp * imp_mul

    return c_global, c_hours, c_months, c_impressions


def score_mood_prior_v2(
    *,
    local_hour: int,
    day_of_week: int,
    is_weekend: bool,
    month: int,
    device_kind: str = "desktop",
    focus_mode: bool = False,
    c_global: dict[str, float] | None = None,
    c_hours: dict[str, dict[str, float]] | None = None,
    c_months: dict[str, dict[str, float]] | None = None,
    c_impressions: dict[str, float] | None = None,
) -> dict[str, float]:
    """Exact 10-mood MoodPriorV2 distribution (must match Kotlin ``MoodPriorV2.scoreBase`` within ``1e-9``)."""
    cg = c_global or {}
    ch = c_hours or {}
    cm = c_months or {}
    ci = c_impressions or {}

    p_rules = rule_priors(local_hour, day_of_week, is_weekend, device_kind, focus_mode)

    n_global = 0.0
    for k in MOOD_KEYS:
        n_global += max(0.0, float(cg.get(k, 0.0)))
    p_global = {
        k: (max(0.0, float(cg.get(k, 0.0))) + 10.0 * p_rules[k]) / (n_global + 10.0)
        for k in MOOD_KEYS
    }

    day_prefix = "we" if is_weekend else "wd"
    slot = slot_of_hour(local_hour)
    c_slot = {k: 0.0 for k in MOOD_KEYS}
    for hr in slot_hours(slot):
        sub = ch.get(f"{day_prefix}:{hr}")
        if sub:
            for k in MOOD_KEYS:
                c_slot[k] += max(0.0, float(sub.get(k, 0.0)))
    n_slot = 0.0
    for k in MOOD_KEYS:
        n_slot += c_slot[k]
    p_slot = {
        k: (c_slot[k] + 8.0 * p_global[k]) / (n_slot + 8.0)
        for k in MOOD_KEYS
    }

    m = max(1, min(12, int(month)))
    m_prev = 12 if m == 1 else m - 1
    m_next = 1 if m == 12 else m + 1
    active_months = 0
    for mi in range(1, 13):
        sub = cm.get(str(mi))
        if sub:
            mt = 0.0
            for k in MOOD_KEYS:
                mt += max(0.0, float(sub.get(k, 0.0)))
            if mt >= 1.0:
                active_months += 1

    if active_months >= 2:
        cur_m = cm.get(str(m)) or {}
        prv_m = cm.get(str(m_prev)) or {}
        nxt_m = cm.get(str(m_next)) or {}
        c_ms = {
            k: (
                max(0.0, float(cur_m.get(k, 0.0)))
                + 0.35 * max(0.0, float(prv_m.get(k, 0.0)))
                + 0.35 * max(0.0, float(nxt_m.get(k, 0.0)))
            )
            for k in MOOD_KEYS
        }
        n_ms = 0.0
        for k in MOOD_KEYS:
            n_ms += c_ms[k]
        p_month = {
            k: (c_ms[k] + 12.0 * p_global[k]) / (n_ms + 12.0)
            for k in MOOD_KEYS
        }
    else:
        p_month = dict(p_global)

    raw_hier = {
        k: math.exp(
            0.60 * math.log(max(p_slot[k], 1e-6))
            + 0.25 * math.log(max(p_month[k], 1e-6))
            + 0.15 * math.log(max(p_global[k], 1e-6))
        )
        for k in MOOD_KEYS
    }
    p_hier = _normalize(raw_hier)

    raw_base = {}
    for k in MOOD_KEYS:
        clicks = max(0.0, float(cg.get(k, 0.0)))
        imps = max(0.0, float(ci.get(k, 0.0)))
        ignored = max(0.0, imps - clicks)
        ctr = (clicks + 1.0) / (clicks + ignored + 10.0)
        m_ctr = _clamp(ctr / 0.10, 0.35, 1.5)
        raw_base[k] = max(p_hier[k] * m_ctr, 1e-4)

    return _normalize(raw_base)


def rank_home_filters(filters: list[dict], probs: dict[str, float] | None) -> list[dict]:
    """Order Home mood filter chips by MoodPriorV2 probabilities, pinning Podcasts last."""
    if not filters:
        return []
    regular: list[tuple[int, dict, str | None]] = []
    podcasts: list[dict] = []
    for idx, f in enumerate(filters):
        if not isinstance(f, dict):
            continue
        title = str(f.get("title") or "")
        params = str(f.get("params") or "")
        key = canonical_mood_key(title)
        if key == "podcasts":
            podcasts.append({
                "title": title,
                "params": params,
                "canonicalKey": "podcasts",
                "probability": 0.0,
                "gradient": 0.0,
                "isPodcast": True,
            })
        else:
            regular.append((idx, {"title": title, "params": params}, key))
    if not regular:
        return podcasts
    if not probs:
        uni = 1.0 / len(regular)
        return [
            {
                "title": item["title"],
                "params": item["params"],
                "canonicalKey": key,
                "probability": uni,
                "gradient": 0.0,
                "isPodcast": False,
            }
            for _idx, item, key in regular
        ] + podcasts

    scored: list[tuple[int, dict, str | None, float]] = []
    for idx, item, key in regular:
        p = float(probs.get(key, 0.05)) if key else 0.05
        scored.append((idx, item, key, max(1e-4, p)))
    total = sum(x[3] for x in scored) or 1.0
    normalized = sorted(
        [(idx, item, key, s / total) for idx, item, key, s in scored],
        key=lambda x: (-x[3], x[0]),
    )
    max_p = normalized[0][3]
    min_p = normalized[-1][3]
    diff = max_p - min_p
    spread = _clamp(diff / max(max_p, 1e-6), 0.35, 1.0) if diff > 1e-6 else 0.0

    out: list[dict] = []
    for _idx, item, key, prob in normalized:
        if len(normalized) <= 1 or diff <= 1e-6:
            grad = 0.0
        else:
            rel = _clamp((prob - min_p) / diff, 0.0, 1.0)
            grad = _clamp(rel * spread, 0.0, 1.0)
        out.append({
            "title": item["title"],
            "params": item["params"],
            "canonicalKey": key,
            "probability": round(prob, 6),
            "gradient": round(grad, 4),
            "isPodcast": False,
        })
    return out + podcasts


class DesktopPersonalizationStore:
    """Append-only SQLite store for Windows Desktop mood events and Connect CRDT account buckets."""

    def __init__(self, db_path: Path | None = None, *, device_id_fn: Callable[[], str | None] | None = None) -> None:
        self.db_path = Path(db_path) if db_path is not None else (data_dir() / "personalization.db")
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._device_id_fn = device_id_fn
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
        self._conn.execute("PRAGMA journal_mode=WAL;")
        self._conn.execute("PRAGMA synchronous=NORMAL;")
        self._init_schema()
        self._enabled = self._get_meta("history_enabled", "1") != "0"

    def _init_schema(self) -> None:
        with self._lock:
            self._conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS mood_events (
                    event_id TEXT PRIMARY KEY,
                    ts_utc_ms INTEGER NOT NULL,
                    tz_offset_min INTEGER NOT NULL,
                    did TEXT NOT NULL,
                    category_id TEXT NOT NULL,
                    action TEXT NOT NULL,
                    position INTEGER NOT NULL DEFAULT -1,
                    weight REAL NOT NULL DEFAULT 1.0,
                    context_json TEXT NOT NULL DEFAULT '{}'
                );
                CREATE INDEX IF NOT EXISTS idx_mood_events_ts ON mood_events(ts_utc_ms);
                CREATE TABLE IF NOT EXISTS meta (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                """
            )
            self._conn.commit()

    def close(self) -> None:
        with self._lock:
            try:
                self._conn.close()
            except sqlite3.Error:
                pass

    def _get_meta(self, key: str, default: str = "") -> str:
        row = self._conn.execute("SELECT value FROM meta WHERE key = ?", (key,)).fetchone()
        return str(row[0]) if row else default

    def _set_meta(self, key: str, value: str) -> None:
        self._conn.execute(
            "INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            (key, str(value)),
        )

    def history_enabled(self) -> bool:
        with self._lock:
            return self._enabled

    def set_history_enabled(self, enabled: bool) -> None:
        with self._lock:
            self._enabled = bool(enabled)
            self._set_meta("history_enabled", "1" if self._enabled else "0")
            self._conn.commit()

    def seq(self) -> int:
        with self._lock:
            return int(self._get_meta("prefs_seq", "0") or 0)

    def erase_epoch(self) -> int:
        with self._lock:
            return int(self._get_meta("prefs_erase_epoch", "0") or 0)

    def state_rev(self) -> int:
        with self._lock:
            return int(self._get_meta("prefs_state_rev", "0") or 0)

    def pending_clear_epoch(self) -> int:
        with self._lock:
            return int(self._get_meta("prefs_pending_clear_epoch", "0") or 0)

    def confirm_clear(self, server_epoch: int, server_rev: int = 0) -> None:
        with self._lock:
            pending = int(self._get_meta("prefs_pending_clear_epoch", "0") or 0)
            local_epoch = int(self._get_meta("prefs_erase_epoch", "0") or 0)
            s_epoch = int(server_epoch or 0)
            if s_epoch >= pending and pending > 0:
                self._set_meta("prefs_pending_clear_epoch", "0")
            if s_epoch > local_epoch:
                self._set_meta("prefs_erase_epoch", str(s_epoch))
            if server_rev > 0 and s_epoch >= local_epoch:
                self._set_meta("prefs_state_rev", str(int(server_rev)))
            self._conn.commit()

    def set_account_id(self, account_id: str | None) -> bool:
        """Isolate mood history and remote buckets across Connect accounts."""
        aid = str(account_id or "").strip()
        with self._lock:
            prev = self._get_meta("prefs_account_id", "")
            if prev == aid:
                return False
            switched_account = bool(prev and aid and prev != aid)
            if prev and aid != prev:
                self._set_meta("prefs_remote_devices", "{}")
                self._set_meta("prefs_state_rev", "0")
                self._set_meta("prefs_erase_epoch", "0")
                self._set_meta("prefs_pending_clear_epoch", "0")
            if switched_account:
                self._conn.execute("DELETE FROM mood_events")
                self._set_meta("prefs_seq", "0")
            self._set_meta("prefs_account_id", aid)
            self._conn.commit()
            return switched_account

    def _local_device_id(self) -> str:
        if self._device_id_fn is not None:
            did = self._device_id_fn()
            if did:
                return str(did)
        return "local-desktop"

    def append_event(
        self,
        *,
        category_id: str,
        action: str,
        weight: float,
        position: int = -1,
        ts_utc_ms: int | None = None,
        tz_offset_min: int | None = None,
        event_id: str | None = None,
        context: dict | None = None,
    ) -> bool:
        cat = canonical_mood_key(category_id)
        if not cat or cat == "podcasts":
            return False
        if action not in ("play", "impression"):
            return False
        w = float(weight)
        if not math.isfinite(w) or w <= 0.0:
            return False
        with self._lock:
            if not self._enabled:
                return False
            eid = event_id or f"ev_{uuid.uuid4().hex}"
            now_ms = int(time.time() * 1000) if ts_utc_ms is None else int(ts_utc_ms)
            tz_min = current_tz_offset_min(now_ms) if tz_offset_min is None else int(tz_offset_min)
            did = self._local_device_id()
            ctx_raw = json.dumps(context or {}, ensure_ascii=False, separators=(",", ":"))
            cur = self._conn.execute(
                """
                INSERT OR IGNORE INTO mood_events
                    (event_id, ts_utc_ms, tz_offset_min, did, category_id, action, position, weight, context_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (eid, now_ms, tz_min, did, cat, action, int(position), w, ctx_raw),
            )
            if cur.rowcount == 0:
                return False
            next_seq = int(self._get_meta("prefs_seq", "0") or 0) + 1
            self._set_meta("prefs_seq", str(next_seq))
            self._conn.commit()
            return True

    def build_local_bucket(self, now_utc_ms: int | None = None) -> dict:
        """Build this device's own unmerged CRDT bucket from append-only local events (decayed to ``now_utc_ms``)."""
        now_ms = int(time.time() * 1000) if now_utc_ms is None else int(now_utc_ms)
        g_map: dict[str, float] = {}
        h_map: dict[str, dict[str, float]] = {}
        m_map: dict[str, dict[str, float]] = {}
        i_map: dict[str, float] = {}

        with self._lock:
            seq = int(self._get_meta("prefs_seq", "0") or 0)
            epoch = int(self._get_meta("prefs_erase_epoch", "0") or 0)
            rows = self._conn.execute(
                "SELECT ts_utc_ms, tz_offset_min, category_id, action, weight FROM mood_events"
            ).fetchall()

        cutoff = now_ms - MAX_BUCKET_AGE_DAYS * MS_PER_DAY
        for ts_ms, tz_min, cat, action, weight in rows:
            if cat not in MOOD_KEY_SET or ts_ms < cutoff:
                continue
            age = max(0.0, float(now_ms - ts_ms))
            w = float(weight)
            if w <= 0.0 or not math.isfinite(w):
                continue
            if action == "play":
                gw = w * _decay(age, HALF_LIFE_GLOBAL_DAYS)
                hw = w * _decay(age, HALF_LIFE_HOUR_DAYS)
                mw = w * _decay(age, HALF_LIFE_MONTH_DAYS)
                g_map[cat] = g_map.get(cat, 0.0) + gw
                hour, _dow, is_we, month = local_calendar_of(int(ts_ms), int(tz_min))
                hkey = f"{'we' if is_we else 'wd'}:{hour}"
                h_sub = h_map.setdefault(hkey, {})
                h_sub[cat] = h_sub.get(cat, 0.0) + hw
                mkey = str(month)
                m_sub = m_map.setdefault(mkey, {})
                m_sub[cat] = m_sub.get(cat, 0.0) + mw
            elif action == "impression":
                iw = w * _decay(age, HALF_LIFE_IMPRESSION_DAYS)
                i_map[cat] = i_map.get(cat, 0.0) + iw

        return {
            "schema_version": SCHEMA_VERSION,
            "seq": seq,
            "erase_epoch": epoch,
            "device_kind": "desktop",
            "ref_utc_ms": max(1, now_ms),
            "global": {k: round(v, 6) for k, v in g_map.items() if v > 0.0},
            "hours": {hk: {k: round(v, 6) for k, v in sub.items() if v > 0.0} for hk, sub in h_map.items() if sub},
            "months": {mk: {k: round(v, 6) for k, v in sub.items() if v > 0.0} for mk, sub in m_map.items() if sub},
            "impressions": {k: round(v, 6) for k, v in i_map.items() if v > 0.0},
        }

    def apply_remote_state(self, state: dict) -> bool:
        """Apply broker ``prefs.state``; returns True if local history was wiped by a newer ``erase_epoch``."""
        if not isinstance(state, dict):
            return False
        remote_epoch = int(state.get("erase_epoch") or 0)
        remote_rev = int(state.get("state_rev") or 0)
        devices = state.get("devices")
        clean_devices = devices if isinstance(devices, dict) else {}
        wiped = False
        with self._lock:
            pending_clear = int(self._get_meta("prefs_pending_clear_epoch", "0") or 0)
            if pending_clear > 0 and remote_epoch < pending_clear:
                return False
            local_epoch = int(self._get_meta("prefs_erase_epoch", "0") or 0)
            local_rev = int(self._get_meta("prefs_state_rev", "0") or 0)
            if remote_epoch < local_epoch:
                return False
            if remote_epoch == local_epoch and remote_rev > 0 and remote_rev < local_rev:
                return False
            if remote_epoch > local_epoch:
                self._conn.execute("DELETE FROM mood_events")
                self._set_meta("prefs_seq", "0")
                self._set_meta("prefs_erase_epoch", str(remote_epoch))
                if remote_epoch >= pending_clear:
                    self._set_meta("prefs_pending_clear_epoch", "0")
                wiped = True
            self._set_meta("prefs_remote_devices", json.dumps(clean_devices, ensure_ascii=False, separators=(",", ":")))
            if remote_rev > 0:
                self._set_meta("prefs_state_rev", str(remote_rev))
            elif wiped:
                self._set_meta("prefs_state_rev", "0")
            self._conn.commit()
        return wiped

    def merged_account_buckets(self, now_utc_ms: int | None = None) -> dict[str, dict]:
        now_ms = int(time.time() * 1000) if now_utc_ms is None else int(now_utc_ms)
        own_did = self._local_device_id()
        with self._lock:
            raw_remote = self._get_meta("prefs_remote_devices", "{}")
            local_epoch = int(self._get_meta("prefs_erase_epoch", "0") or 0)
        try:
            remote = json.loads(raw_remote)
            if not isinstance(remote, dict):
                remote = {}
        except ValueError:
            remote = {}
        merged: dict[str, dict] = {}
        for did, bucket in remote.items():
            if did == own_did or not isinstance(bucket, dict):
                continue
            if int(bucket.get("erase_epoch") or 0) < local_epoch:
                continue
            merged[str(did)] = bucket
        local_bucket = self.build_local_bucket(now_ms)
        if local_bucket["global"] or local_bucket["impressions"]:
            merged[own_did] = local_bucket
        return merged

    def erase_all(self) -> int:
        """Erase all local mood events and cached remote state, returning the bumped ``erase_epoch``."""
        with self._lock:
            new_epoch = int(self._get_meta("prefs_erase_epoch", "0") or 0) + 1
            self._conn.execute("DELETE FROM mood_events")
            self._set_meta("prefs_seq", "0")
            self._set_meta("prefs_erase_epoch", str(new_epoch))
            self._set_meta("prefs_pending_clear_epoch", str(new_epoch))
            self._set_meta("prefs_state_rev", "0")
            self._set_meta("prefs_remote_devices", "{}")
            self._conn.commit()
            return new_epoch

    def score_now(
        self,
        *,
        focus_mode: bool = False,
        now_utc_ms: int | None = None,
        tz_offset_min: int | None = None,
    ) -> dict[str, float]:
        now_ms = int(time.time() * 1000) if now_utc_ms is None else int(now_utc_ms)
        tz_min = current_tz_offset_min(now_ms) if tz_offset_min is None else int(tz_offset_min)
        hour, dow, is_we, month = local_calendar_of(now_ms, tz_min)
        buckets = self.merged_account_buckets(now_ms)
        cg, ch, cm, ci = merge_account_buckets(buckets, self._local_device_id(), now_ms)
        return score_mood_prior_v2(
            local_hour=hour,
            day_of_week=dow,
            is_weekend=is_we,
            month=month,
            device_kind="desktop",
            focus_mode=bool(focus_mode),
            c_global=cg,
            c_hours=ch,
            c_months=cm,
            c_impressions=ci,
        )


class DesktopChoiceTracker:
    """Tracks local PC choice episodes and logs qualified mood choices (autoplay & remote phone excluded)."""

    def __init__(
        self,
        store: DesktopPersonalizationStore,
        *,
        on_bucket_changed: Callable[[], None] | None = None,
        now_ms_fn: Callable[[], int] | None = None,
    ) -> None:
        self.store = store
        self._on_bucket_changed = on_bucket_changed
        self._now_ms = now_ms_fn or (lambda: int(time.time() * 1000))
        self._lock = threading.Lock()
        self._episode: dict | None = None
        self._seen_impressions: set[tuple[str, str]] = set()

    def reset_for_erase(self) -> None:
        with self._lock:
            self._episode = None
            self._seen_impressions.clear()

    def clear_episode(self) -> None:
        """Close the active local episode (e.g. when playback is taken over remotely)."""
        with self._lock:
            self._episode = None

    def on_play(
        self,
        video_id: str,
        *,
        duration_ms: int = 0,
        source: str = "unknown",
        origin: str = "pc_local",
        mood_category_id: str | None = None,
        prompted: bool = False,
        focus_mode: bool = False,
    ) -> None:
        cat = canonical_mood_key(mood_category_id)
        if cat == "podcasts":
            cat = None
        with self._lock:
            self._episode = {
                "choice_id": f"pc_{uuid.uuid4().hex}",
                "video_id": str(video_id),
                "duration_ms": max(0, int(duration_ms or 0)),
                "source": str(source or "unknown"),
                "origin": str(origin or "pc_local"),
                "category_id": cat,
                "prompted": bool(prompted),
                "focus_mode": bool(focus_mode),
                "accumulated_ms": 0,
                "last_pos_ms": None,
                "last_mono_ms": None,
                "qualified": False,
                "started_utc_ms": self._now_ms(),
            }

    def on_playback_tick(
        self,
        video_id: str,
        position_s: float,
        duration_s: float | None,
        is_playing: bool,
        *,
        focus_mode: bool = False,
        audible: bool | None = None,
        wall_mono_s: float | None = None,
    ) -> bool:
        is_audible = bool(is_playing) if audible is None else bool(audible and is_playing)
        mono_ms = int(round((time.monotonic() if wall_mono_s is None else float(wall_mono_s)) * 1000.0))
        notify = False
        with self._lock:
            ep = self._episode
            if ep is None or ep["video_id"] != video_id or ep["qualified"]:
                return False
            if not is_audible:
                ep["last_pos_ms"] = None
                ep["last_mono_ms"] = None
                return False
            if ep["origin"] != "pc_local" or ep["source"] == "autoplay":
                return False
            if not ep["category_id"]:
                return False
            pos_ms = max(0, int(round(float(position_s) * 1000.0)))
            if duration_s and duration_s > 0:
                ep["duration_ms"] = int(round(float(duration_s) * 1000.0))
            last = ep["last_pos_ms"]
            last_mono = ep["last_mono_ms"]
            ep["last_pos_ms"] = pos_ms
            ep["last_mono_ms"] = mono_ms
            if last is None or last_mono is None:
                return False
            delta = pos_ms - last
            wall_delta = mono_ms - last_mono
            # Reject seeks, pauses, stalls, and negative jumps; accept only continuous real-time progression.
            if 0 < wall_delta <= 5_000 and 0 < delta <= min(5_000, wall_delta + 400):
                ep["accumulated_ms"] += min(delta, wall_delta)
            threshold = qualification_threshold_ms(ep["duration_ms"])
            if ep["accumulated_ms"] >= threshold:
                ep["qualified"] = True
                weight = 0.5 if (ep["prompted"] or ep["source"] == "home_chip") else 1.0
                wrote = self.store.append_event(
                    event_id=f"play_{ep['choice_id']}",
                    ts_utc_ms=ep["started_utc_ms"],
                    category_id=ep["category_id"],
                    action="play",
                    weight=weight,
                    context={"source": ep["source"], "focus": bool(focus_mode or ep["focus_mode"])},
                )
                notify = wrote
        if notify and self._on_bucket_changed:
            self._on_bucket_changed()
        return notify

    def record_visible_impressions(self, session_id: str, items: list[dict]) -> int:
        if not session_id or not items:
            return 0
        sid = str(session_id)[:80]
        added = 0
        now_ms = self._now_ms()
        for entry in items:
            if not isinstance(entry, dict):
                continue
            key = canonical_mood_key(entry.get("canonicalKey") or entry.get("title"))
            if not key or key == "podcasts":
                continue
            try:
                rank = max(0, int(entry.get("rank", 0)))
            except (TypeError, ValueError):
                rank = 0
            with self._lock:
                pair = (sid, key)
                if pair in self._seen_impressions:
                    continue
                if len(self._seen_impressions) > 2000:
                    self._seen_impressions.clear()
                self._seen_impressions.add(pair)
            # Uniform weight across visible chips so equal ignoring cancels out under normalization.
            wrote = self.store.append_event(
                event_id=f"imp_{sid}_{key}",
                ts_utc_ms=now_ms,
                category_id=key,
                action="impression",
                position=rank,
                weight=1.0,
                context={"session": sid},
            )
            if wrote:
                added += 1
        if added > 0 and self._on_bucket_changed:
            self._on_bucket_changed()
        return added
