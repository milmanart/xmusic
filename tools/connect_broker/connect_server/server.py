"""xMusic Connect broker: accounts, devices, one live playback state, remote commands, handoff and WebRTC
signalling over one WebSocket (docs/ARCHITECTURE.md §6). No audio ever passes through it.

Everything is pushed the moment it changes. Only accounts with a connected device are held in memory.
"""
from __future__ import annotations

import asyncio
import ipaddress
import json
import logging
import math
import os
import re
import secrets
import threading
import time
from http import HTTPStatus
from pathlib import Path

from websockets.asyncio.server import ServerConnection, serve
from websockets.exceptions import ConnectionClosed

from . import auth as A
from .google import GoogleKeys, TokenError, verify_id_token
from .store import Store, _write_text, empty_state, now_ms

log = logging.getLogger("connect")

PROTO = 2
MAX_MSG = 256 * 1024
PREAUTH_MSG = 16 * 1024  # nothing a connection says before sign-in is allowed to be bigger than this
MAX_CONNS_PER_IP = 32
MAX_CONNS_TOTAL = 2000
MAX_PREAUTH_CONNS = 256
MAX_CONFIG_BYTES = 64 * 1024
MAX_CONFIG_SIG_BYTES = 4096
MAX_ANALYTICS_EVENTS = 80
MAX_ANALYTICS_BYTES = 180_000
MAX_PREFS_BYTES = 32_768
MAX_PREFS_CATEGORIES = 32
MAX_PREFS_HOURS = 48
MAX_PREFS_MONTHS = 12
PREFS_KEY_RE = re.compile(r"^[a-z0-9_]{1,32}$")
PREFS_HOUR_RE = re.compile(r"^(wd|we):([0-9]|1[0-9]|2[0-3])$")
PREFS_MONTH_RE = re.compile(r"^(1[0-2]|[1-9])$")
PREFS_DEVICE_KINDS = {"mobile", "desktop"}
AUTH_TIMEOUT_S = 15.0
CHALLENGE_TTL_S = 300.0
MAX_AUTH_CHALLENGES = 1024
YIELD_TIMEOUT_S = 1.5
TAKE_ACK_TIMEOUT_S = 5.0
CMD_TIMEOUT_S = 5.0
PAIR_TTL_S = 300.0
PAIR_CONFIRM_TIMEOUT_S = 30.0
PAIR_MISSES = 5  # a code is deleted after this many wrong attempts on it
PAIR_ATTEMPTS_PER_ACCOUNT = 20  # ... and an account may only consume that many pairing attempts per TTL window
FLUSH_EVERY_S = 2.0
RATE_MSGS, RATE_WINDOW_S = 100, 10.0
FANOUT_MSGS, FANOUT_WINDOW_S = 300, 10.0  # per account, all its devices together
FANOUT_LATE_S = 0.5  # a throttled account still gets the latest state, just not every intermediate one
FRESH_TOKEN_S = 600  # account.delete wants a Google sign-in from the last 10 minutes
RTC_SESSION_TTL_S = 600.0
MAX_RTC_SESSIONS = 32
YT_SYNC_TTL_S = 180.0
MAX_YT_SYNCS = 16
MAX_PENDING_TRANSFERS = 2
LINK_SHOWN_TIMEOUT_S = 8.0
LINK_PROMPT_TTL_S = 90.0
LINK_REQUESTS_ACCOUNT, LINK_REQUESTS_DEVICE, LINK_RATE_WINDOW_S = 3, 2, 60.0
LINK_DECLINE_COOLDOWN_S = 30.0
LINK_SAVE_GRACE_S = 15.0
LINK_SAVE_MAX_S = 20.0
LINK_PEER_WAIT_S = 1.5
LINK_B_END_REASONS = {"declined", "unavailable", "failed"}
LINK_ALL_END_REASONS = LINK_B_END_REASONS | {"cancelled"}

ACTIONS = {"play", "pause", "seek", "next", "prev", "jump", "set_queue", "enqueue", "play_next", "remove",
           "set_volume", "set_vocal_off", "set_quality", "set_shuffle", "set_repeat"}
QUALITIES = {"auto", "high", "low"}
REPEATS = {"off", "all", "one"}
PLATFORMS = {"windows", "android", "ios", "macos", "linux"}


class BadMessage(Exception):
    pass


# -- validation -------------------------------------------------------------------------------------------------------
def _str(v, maxlen: int, *, empty: bool = False, none: bool = False):
    if v is None and none:
        return None
    if not isinstance(v, str) or len(v) > maxlen or (not v and not empty):
        raise BadMessage("bad field")
    return v


def _int(v, lo: int, hi: int) -> int:
    if isinstance(v, bool) or not isinstance(v, int) or not lo <= v <= hi:
        raise BadMessage("bad number")
    return v


def _num(v, lo: float, hi: float) -> float:
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not lo <= v <= hi:
        raise BadMessage("bad number")
    return float(v)


def _bool(v) -> bool:
    if not isinstance(v, bool):
        raise BadMessage("bad flag")
    return v


def same_lan(a: str | None, b: str | None, *, allow_loopback: bool = False) -> bool:
    """One network as the broker sees it: the same public IPv4, or the same IPv6 /64.

    A Focus host is reached only inside the home network (no STUN, only host candidates), so the broker relays an
    offer only between devices that pass this. Unspecified and missing addresses are never matched; loopback is matched
    only when ``allow_loopback`` is True (direct localhost testing without a proxy).
    """
    try:
        x, y = ipaddress.ip_address(a or ""), ipaddress.ip_address(b or "")
    except ValueError:
        return False
    x = (x.ipv4_mapped or x) if x.version == 6 else x
    y = (y.ipv4_mapped or y) if y.version == 6 else y
    if x.is_unspecified or y.is_unspecified:
        return False
    if (x.is_loopback or y.is_loopback) and not allow_loopback:
        return False
    if x.version != y.version:
        return False
    if x.version == 4:
        return x == y
    return ipaddress.ip_network(f"{x}/64", strict=False) == ipaddress.ip_network(f"{y}/64", strict=False)


def _msg_id(v):
    if v is None:
        return None
    if isinstance(v, bool) or not isinstance(v, (int, str)) or (isinstance(v, str) and len(v) > 64):
        raise BadMessage("bad id")
    return v


def _only_fields(msg: dict, allowed: set[str]) -> None:
    extra = set(msg) - allowed
    if extra:
        raise BadMessage("unexpected field")


def device_info(v) -> dict:
    if not isinstance(v, dict):
        raise BadMessage("device required")
    platform = _str(v.get("platform"), 16)
    if platform not in PLATFORMS:
        raise BadMessage("bad platform")
    return {"name": _str(v.get("name"), 64), "platform": platform, "model": _str(v.get("model", ""), 80, empty=True),
            "app_version": _str(v.get("app_version", ""), 32, empty=True)}


def caps(v) -> dict:
    if not isinstance(v, dict):
        raise BadMessage("bad caps")
    out = {}
    for k in ("playback", "gpu_host", "host_available", "npu"):  # p2p_allowed of older clients is dropped: LAN only
        if k in v:
            out[k] = _bool(v[k])
    if "host_load" in v:
        out["host_load"] = _num(v["host_load"], 0.0, 1.0)
    return out


def state_patch(v) -> dict:
    if not isinstance(v, dict):
        raise BadMessage("bad patch")
    out = {}
    for k, val in v.items():
        if k == "track_id":
            out[k] = _str(val, 64, none=True)
        elif k == "index":
            out[k] = _int(val, -1, 100_000)
        elif k == "position_ms":
            out[k] = _int(val, 0, 24 * 3600 * 1000)
        elif k in ("is_playing", "is_buffering", "vocal_off", "shuffle"):
            out[k] = _bool(val)
        elif k == "playback_meta":
            out[k] = playback_metadata(val)
        elif k == "volume":
            out[k] = _num(val, 0.0, 1.0)
        elif k == "quality":
            if val not in QUALITIES:
                raise BadMessage("bad quality")
            out[k] = val
        elif k == "repeat":
            if val not in REPEATS:
                raise BadMessage("bad repeat")
            out[k] = val
        else:
            raise BadMessage(f"unknown state field {k!r}")
    return out


def playback_metadata(v) -> dict | None:
    if v is None:
        return None
    if not isinstance(v, dict):
        raise BadMessage("bad playback metadata")
    out = {}
    if (duration := v.get("duration_ms")) is not None:
        out["duration_ms"] = _int(duration, 1, 24 * 3600 * 1000)
    if (stream := v.get("stream")) is not None:
        if not isinstance(stream, dict):
            raise BadMessage("bad stream metadata")
        out["stream"] = {
            "codec": _str(stream.get("codec"), 24),
            "kbps": _int(stream.get("kbps"), 0, 100_000),
            "premium": _bool(stream.get("premium", False)),
        }
    if (focus := v.get("focus")) is not None:
        if not isinstance(focus, dict):
            raise BadMessage("bad Focus metadata")
        out["focus"] = {"label": _str(focus.get("label"), 64), "ready": _bool(focus.get("ready", False))}
    return out or None


def queue_item(v) -> dict:
    if not isinstance(v, dict):
        raise BadMessage("bad item")
    thumb = _str(v.get("thumb"), 1000, none=True, empty=True)
    if thumb and not thumb.startswith("https://"):
        thumb = None
    names = v.get("artists") or []
    ids = v.get("artist_ids") or []
    if not isinstance(names, list) or not isinstance(ids, list) or len(names) > 12 or len(ids) > 12:
        raise BadMessage("bad artists")
    dur = v.get("duration_ms")
    return {"video_id": _str(v.get("video_id"), 32), "title": _str(v.get("title", ""), 300, empty=True),
            "artists": [_str(a, 200, empty=True) for a in names], "artist_ids": [_str(a, 64, empty=True) for a in ids],
            "album": _str(v.get("album"), 300, none=True, empty=True),
            "duration_ms": None if dur is None else _int(dur, 0, 24 * 3600 * 1000), "thumb": thumb}


def queue_body(v) -> dict:
    if not isinstance(v, dict):
        raise BadMessage("bad queue")
    items = v.get("items")
    if not isinstance(items, list) or len(items) > 1000:
        raise BadMessage("bad queue items")
    return {"context": _str(v.get("context"), 200, none=True, empty=True), "items": [queue_item(i) for i in items]}


# -- runtime ----------------------------------------------------------------------------------------------------------
class Conn:
    __slots__ = ("ws", "ip", "aid", "did", "ready", "preauth", "_hits",
                 "link_optin", "link_can_offer", "link_eligible_since", "link_last_attempt")

    def __init__(self, ws: ServerConnection, ip: str) -> None:
        self.ws, self.ip = ws, ip
        self.aid: str | None = None
        self.did: str | None = None
        self.ready = False
        self.preauth = False
        self._hits: list[float] = []
        # Ephemeral link-prompt v1 state; never persisted in device caps/profile/welcome.
        self.link_optin = False
        self.link_can_offer = False
        self.link_eligible_since = 0.0
        self.link_last_attempt = 0

    def rate_ok(self) -> bool:
        now = time.monotonic()
        self._hits = [t for t in self._hits if now - t < RATE_WINDOW_S]
        self._hits.append(now)
        return len(self._hits) <= RATE_MSGS


class Live:
    """An account with at least one connected device."""

    __slots__ = ("acc", "conns", "xfers", "take_acks", "cmds", "xfer_lock", "xfer_waiting", "fanout", "late",
                 "late_queue", "rtc_sessions", "yt_syncs", "link_prompt")

    def __init__(self, acc: dict) -> None:
        self.acc = acc
        self.conns: dict[str, Conn] = {}
        self.xfers: dict[str, tuple[Conn, asyncio.Future]] = {}
        self.take_acks: dict[str, tuple[Conn, asyncio.Future]] = {}
        self.cmds: dict[tuple, asyncio.TimerHandle] = {}
        self.xfer_lock = asyncio.Lock()
        self.xfer_waiting = 0
        self.fanout: list[float] = []
        self.late: asyncio.TimerHandle | None = None
        self.late_queue = False
        self.rtc_sessions: dict[str, tuple[str, str, float]] = {}  # sid -> (offerer_did, host_did, created_mono)
        self.yt_syncs: dict[str, dict] = {}
        self.link_prompt: dict | None = None


class Broker:
    def __init__(self, data_dir: Path, trust_proxy: bool = False, google_audiences: set[str] | None = None,
                 google_keys: GoogleKeys | None = None) -> None:
        self.store = Store(data_dir)
        self.trust_proxy = trust_proxy
        self.audiences = set(google_audiences or ())
        self.google_keys = google_keys or GoogleKeys()
        self.rl = A.RateLimiter()
        self.live: dict[str, Live] = {}
        self.auth_challenges: dict[str, tuple[str, str | None, str | None, float]] = {}
        self.pair_codes: dict[str, dict] = {}
        self.pair_pending: dict[str, tuple[str, str, asyncio.Future]] = {}
        self.link_decline_until: dict[str, float] = {}
        self.pair_misses: dict[str, int] = {}  # wrong attempts per submitted code, see _pair_miss
        self.conns_per_ip: dict[str, int] = {}
        self.conns_total = 0
        self._preauth_conns = 0
        self.msgs = 0
        self.config_path = Path(data_dir) / "config.json"
        self._config_cache: tuple[tuple[int, int], dict] | None = None
        self._flush_lock = asyncio.Lock()
        self._prefs_lock = threading.Lock()

    # -- plumbing ---------------------------------------------------------------------------------------------------
    def client_ip(self, ws: ServerConnection) -> str:
        peer = ws.remote_address[0] if ws.remote_address else "?"
        if self.trust_proxy and peer in ("127.0.0.1", "::1"):
            real = ws.request.headers.get("X-Real-IP") if ws.request else None
            if real:
                cand = real.strip()[:64]
                try:
                    ip = ipaddress.ip_address(cand)
                    if ip.is_loopback or ip.is_unspecified:
                        return ""
                    return cand
                except ValueError:
                    return ""
            return ""
        return str(peer)

    @staticmethod
    async def send(conn: Conn, obj: dict) -> None:
        try:
            await asyncio.wait_for(conn.ws.send(json.dumps(obj, ensure_ascii=False, separators=(",", ":"))), 5.0)
        except (ConnectionClosed, asyncio.TimeoutError, OSError):
            pass

    async def error(self, conn: Conn, re, code: str, message: str = "", **extra) -> None:
        msg = {"t": "error", "code": code, **extra}
        if re is not None:
            msg["re"] = re
        if message:
            msg["message"] = message
        await self.send(conn, msg)

    async def broadcast(self, live: Live, obj: dict, skip: str | None = None) -> None:
        await asyncio.gather(*(self.send(c, obj) for d, c in list(live.conns.items()) if d != skip))

    def device_list(self, live: Live, for_ip: str | None) -> list[dict]:
        st = live.acc["state"]
        out = []
        for did, dev in live.acc["devices"].items():
            conn = live.conns.get(did)
            online = conn is not None
            out.append({"device_id": did, "name": dev.get("name"), "platform": dev.get("platform"),
                        "model": dev.get("model", ""), "online": online,
                        "is_active": did == st.get("active_device_id"), "caps": dev.get("caps") or {},
                        "same_lan_hint": same_lan(conn.ip, for_ip, allow_loopback=not self.trust_proxy)
                        if conn is not None else False,
                        "last_seen": dev.get("last_seen")})
        return out

    def devices_msg(self, live: Live, for_ip: str | None) -> dict:
        return {"t": "devices", "devices": self.device_list(live, for_ip), "host": self.host_info(live)}

    # -- the account's one Focus host ---------------------------------------------------------------------------------
    @staticmethod
    def host_info(live: Live) -> dict | None:
        did = live.acc.get("host_device_id")
        dev = live.acc["devices"].get(did) if did else None
        if dev is None:
            return None
        return {"device_id": did, "name": dev.get("name"), "platform": dev.get("platform"), "online": did in live.conns}

    def _settle_host(self, live: Live, did: str, takeover: bool) -> str | None:
        """Apply one device's gpu_host claim: one host per account.

        A free role (or the device's own) is simply taken. A device that already belongs to someone else is taken
        over only on an explicit user action (`host_takeover`), and the old host is switched off; otherwise the
        claiming device is switched off (a stale setting must not steal the role on reconnect). Returns the device
        that has to be told to stop hosting (`host.release`), if any.
        """
        acc = live.acc
        dev = acc["devices"][did]
        holder = acc.get("host_device_id")
        if holder not in acc["devices"]:
            holder = None
        if not (dev.get("caps") or {}).get("gpu_host"):
            acc["host_device_id"] = None if holder == did else holder
            return None
        if holder in (None, did):
            acc["host_device_id"] = did
            return None
        if takeover:
            acc["host_device_id"] = did
            old = acc["devices"][holder]
            old["caps"] = {**(old.get("caps") or {}), "gpu_host": False, "host_available": False}
            log.info("account %s: Focus host moved to another device", acc["id"])
            return holder
        dev["caps"] = {**(dev.get("caps") or {}), "gpu_host": False, "host_available": False}
        return did

    async def _flush_store(self) -> bool:
        async with self._flush_lock:
            batch = self.store.prepare_flush()
            if not batch:
                return True
            await asyncio.to_thread(self.store.write_prepared, batch)
            return self.store.last_write_ok

    def _teardown_live(self, aid: str, live: Live) -> None:
        try:
            for _, fut in list(live.xfers.values()):
                if not fut.done():
                    fut.cancel()
            live.xfers.clear()
            for _, fut in list(live.take_acks.values()):
                if not fut.done():
                    fut.cancel()
            live.take_acks.clear()
            for h in list(live.cmds.values()):
                h.cancel()
            live.cmds.clear()
            live.rtc_sessions.clear()
            live.link_prompt = None
            live.yt_syncs.clear()
            for req_id, (p_aid, _, fut) in list(self.pair_pending.items()):
                if p_aid == aid:
                    self.pair_pending.pop(req_id, None)
                    if not fut.done():
                        fut.set_result(False)
            self._cancel_late(live)
        finally:
            if self.live.get(aid) is live:
                del self.live[aid]

    def _prune_rtc_device(self, live: Live, did: str) -> None:
        for sid, (a, b, _) in list(live.rtc_sessions.items()):
            if a == did or b == did:
                del live.rtc_sessions[sid]

    async def _tell_released(self, live: Live, did: str | None) -> None:
        if did:
            self._prune_rtc_device(live, did)
        c = live.conns.get(did) if did else None
        if c is not None:
            await self.send(c, {"t": "host.release", "host": self.host_info(live)})

    def _prune_offline_devices(self, acc: dict, live_conns: dict, platform: str, name: str) -> list[str]:
        """Forget devices that are gone for good; returns the ids so their sockets can be dropped as well."""
        cutoff = now_ms() - 14 * 24 * 3600 * 1000
        gone: list[str] = []
        for did, dev in list(acc.get("devices", {}).items()):
            if did in live_conns:
                continue
            same = dev.get("platform") == platform and dev.get("name") == name
            stale = (dev.get("last_seen") or 0) < cutoff
            if same or stale:
                self.store.remove_device(acc, did)
                gone.append(did)
        return gone

    async def _link_device(self, acc: dict, info: dict) -> tuple[str, str]:
        """Add a device to the account, and drop the live socket of every device the account had to forget."""
        live = self.live.get(acc["id"])
        gone = self._prune_offline_devices(acc, live.conns if live else {}, info["platform"], info["name"])
        did, token = self.store.add_device(acc, info, gone)  # the cap evicts the longest unseen device
        if live is not None and gone:
            await self._close_evicted(live, gone)
        return did, token

    async def _close_evicted(self, live: Live, gone: list[str]) -> None:
        """A forgotten device must stop receiving the account at once, exactly like an explicit revoke."""
        dropped = False
        for did in gone:
            if did in live.conns:
                await self._drop_device(live, did, 4001, "device removed")
                dropped = True
        if not dropped:
            return
        if live.conns:
            await self.push_devices(live)
            await self.broadcast(live, {"t": "state", "state": live.acc["state"]})
        else:
            self._cancel_late(live)
            del self.live[live.acc["id"]]
            self.store.unload(live.acc["id"])

    async def push_devices(self, live: Live) -> None:
        await asyncio.gather(*(self.send(c, self.devices_msg(live, c.ip)) for c in list(live.conns.values())))

    def touch(self, live: Live) -> None:
        self.store.mark(live.acc["id"])

    # -- ephemeral link prompt v1 (same-account QR handoff) ---------------------------------------------------------
    @staticmethod
    def _conn_current(live: Live, conn: Conn | None) -> bool:
        return (conn is not None and conn.did is not None and conn.ready and
                live.conns.get(conn.did) is conn and conn.did in live.acc["devices"])

    def _sweep_link_declines(self, now: float) -> None:
        for did in [d for d, until in self.link_decline_until.items() if until <= now]:
            del self.link_decline_until[did]

    def _choose_link_peer(self, live: Live, a_conn: Conn) -> tuple[Conn | None, str]:
        now = time.monotonic()
        self._sweep_link_declines(now)
        online_others: list[Conn] = []
        eligible: list[Conn] = []
        active_did = live.acc["state"].get("active_device_id")
        for did, c in live.conns.items():
            if c is a_conn or did == a_conn.did or not self._conn_current(live, c):
                continue
            online_others.append(c)
            if not c.link_optin or not c.link_can_offer:
                continue
            if self.link_decline_until.get(did, 0.0) > now:
                continue
            eligible.append(c)
        if not online_others:
            return None, "link_no_peer"
        if not eligible:
            return None, "link_no_compatible_peer"
        eligible.sort(key=lambda c: (0 if c.did == active_did else 1, -c.link_eligible_since, c.did or ""))
        return eligible[0], ""

    def _take_link_prompt(self, live: Live, expected: dict | None = None, reason: str = "failed") -> dict | None:
        """Atomically removes the current prompt reservation; identity-checked so stale cleanup cannot touch newer."""
        prompt = live.link_prompt
        if prompt is None or (expected is not None and prompt is not expected):
            return None
        live.link_prompt = None
        for sid, entry in list(live.yt_syncs.items()):
            if entry.get("link_prompt") is prompt:
                del live.yt_syncs[sid]
        if reason == "declined":
            b_did = prompt.get("b_did")
            if b_did:
                self.link_decline_until[b_did] = time.monotonic() + LINK_DECLINE_COOLDOWN_S
        recipients: list[Conn] = []
        for party in (prompt.get("a"), prompt.get("b")):
            if self._conn_current(live, party) and party not in recipients:
                recipients.append(party)
        return {"live": live, "prompt": prompt, "reason": reason, "recipients": recipients}

    def _take_link_prompt_for_party(self, live: Live, conn: Conn | None = None, did: str | None = None,
                                    reason: str = "offline") -> dict | None:
        prompt = live.link_prompt
        if prompt is None:
            return None
        matches = False
        for party in (prompt.get("a"), prompt.get("b")):
            if conn is not None and party is conn:
                matches = True
            if did is not None and getattr(party, "did", None) == did:
                matches = True
        if not matches:
            return None
        return self._take_link_prompt(live, prompt, reason)

    async def _notify_link_ended(self, taken: dict | None) -> None:
        if not taken:
            return
        live: Live = taken["live"]
        prompt = taken["prompt"]
        payload = {"t": "link.ended", "rid": prompt["rid"], "reason": taken["reason"],
                   "attempt": prompt["attempt"]}
        for party in taken["recipients"]:
            if self._conn_current(live, party):
                await self.send(party, payload)

    def _expire_link_prompts_sync(self) -> list[dict]:
        taken: list[dict] = []
        now = time.monotonic()
        for live in list(self.live.values()):
            prompt = live.link_prompt
            if prompt is None:
                continue
            reason = None
            if not self._conn_current(live, prompt.get("a")) or not self._conn_current(live, prompt.get("b")):
                reason = "offline"
            elif prompt.get("phase") == "queued" and now >= prompt["reserved"] + LINK_SHOWN_TIMEOUT_S:
                reason = "expired"
            elif now >= prompt["deadline"]:
                reason = "expired"
            if reason is not None:
                t = self._take_link_prompt(live, prompt, reason)
                if t is not None:
                    taken.append(t)
        return taken

    async def _expire_link_prompts(self) -> None:
        for taken in self._expire_link_prompts_sync():
            await self._notify_link_ended(taken)

    # -- connection lifecycle ---------------------------------------------------------------------------------------
    def _admit(self, ip: str) -> bool:
        """Count a socket before a single byte is read: an unauthenticated socket still holds queue memory."""
        if (self.conns_total >= MAX_CONNS_TOTAL or self.conns_per_ip.get(ip, 0) >= MAX_CONNS_PER_IP
                or self._preauth_conns >= MAX_PREAUTH_CONNS):
            return False
        self.conns_total += 1
        self._preauth_conns += 1
        self.conns_per_ip[ip] = self.conns_per_ip.get(ip, 0) + 1
        return True

    def _mark_authed(self, conn: Conn) -> None:
        if conn.preauth:
            conn.preauth = False
            self._preauth_conns = max(0, self._preauth_conns - 1)

    def _release(self, ip: str) -> None:
        self.conns_total = max(0, self.conns_total - 1)
        left = self.conns_per_ip.get(ip, 0) - 1
        if left > 0:
            self.conns_per_ip[ip] = left
        else:
            self.conns_per_ip.pop(ip, None)

    async def handler(self, ws: ServerConnection) -> None:
        conn = Conn(ws, self.client_ip(ws))
        if not self._admit(conn.ip):
            await ws.close(1013, "try again later")
            return
        conn.preauth = True
        guard = asyncio.get_running_loop().call_later(AUTH_TIMEOUT_S, self._auth_deadline, conn)
        try:
            header = ws.request.headers.get("Authorization", "") if ws.request else ""
            if header.startswith("Bearer "):
                await self.on_auth_token(conn, None, header[7:].strip())
            async for raw in ws:
                self.msgs += 1
                raw_bytes = len(raw.encode("utf-8")) if isinstance(raw, str) else len(raw)
                if conn.did is None and raw_bytes > PREAUTH_MSG:
                    # before sign-in the only legal messages are tiny; a big one is just queue memory
                    await ws.close(1009, "message too big")
                    break
                if not conn.rate_ok():
                    await ws.close(1008, "too many messages")
                    break
                if not isinstance(raw, str):
                    await ws.close(1003, "text frames only")
                    break
                try:
                    msg = json.loads(raw)
                except (ValueError, RecursionError):  # very deep nesting raises RecursionError, not ValueError
                    await self.error(conn, None, "bad_json")
                    continue
                if not isinstance(msg, dict) or not isinstance(msg.get("t"), str):
                    await self.error(conn, None, "bad_message")
                    continue
                re = msg.get("id") if isinstance(msg.get("id"), (int, str)) else None
                try:
                    await self.dispatch(conn, msg)
                except BadMessage as e:
                    await self.error(conn, re, "bad_message", str(e))
                except Exception:  # noqa: BLE001 - one bad message never kills the broker
                    log.exception("handling %s", msg.get("t"))
                    await self.error(conn, re, "internal")
        except ConnectionClosed:
            pass
        finally:
            guard.cancel()
            self._mark_authed(conn)
            self._release(conn.ip)
            await self.on_disconnect(conn)

    def _auth_deadline(self, conn: Conn) -> None:
        if not conn.ready:
            asyncio.ensure_future(conn.ws.close(4003, "sign in first"))

    async def on_disconnect(self, conn: Conn) -> None:
        if not conn.aid:
            return
        live = self.live.get(conn.aid)
        if live is None:
            self.store.unload(conn.aid)  # signed in but left before hello
            return
        if live.conns.get(conn.did) is not conn:
            return
        del live.conns[conn.did]
        self._prune_rtc_device(live, conn.did)
        link_taken = self._take_link_prompt_for_party(live, conn=conn, reason="offline")
        for xfer, (t_conn, fut) in list(live.take_acks.items()):
            if t_conn is conn and not fut.done():
                fut.set_result((False, "device_offline"))
        for req_id, (p_aid, creator_did, fut) in list(self.pair_pending.items()):
            if p_aid == conn.aid and creator_did == conn.did and not fut.done():
                fut.set_result(False)
        dev = live.acc["devices"].get(conn.did)
        if dev is not None:
            dev["last_seen"] = now_ms()
            self.touch(live)
        released = self._release_offline_player(live)
        await self._notify_link_ended(link_taken)
        if live.conns:
            if released:
                await self._publish(live, False)
            await self.push_devices(live)
        else:
            self._teardown_live(conn.aid, live)
            self.store.unload(conn.aid)

    # -- dispatch ---------------------------------------------------------------------------------------------------
    async def dispatch(self, conn: Conn, msg: dict) -> None:
        t = msg["t"]
        mid = _msg_id(msg.get("id"))
        if t == "ping":
            await self.send(conn, {"t": "pong"})
            return
        if t == "time":
            s1 = now_ms()
            c0 = msg.get("c0")
            await self.send(conn, {"t": "time", "re": mid, "c0": c0 if isinstance(c0, (int, float)) else None,
                                   "s1": s1, "s2": now_ms()})
            return
        if t == "auth.challenge":
            await self.on_auth_challenge(conn, mid, msg)
            return
        if conn.did is None:
            handler = {"auth.google": self.on_google, "auth.pair": self.on_pair,
                       "auth.token": lambda c, i, m: self.on_auth_token(c, i, m.get("token"))}.get(t)
            if handler is None:
                await self.error(conn, mid, "auth_required")
                return
            await handler(conn, mid, msg)
            return
        if t == "hello":
            await self.on_hello(conn, mid, msg)
            return
        if not conn.ready:
            await self.error(conn, mid, "hello_required")
            return
        live = self.live[conn.aid]
        if t == "transfer":
            if live.xfer_waiting >= MAX_PENDING_TRANSFERS:
                await self.error(conn, mid, "transfer_busy")
                return
            live.xfer_waiting += 1
            # Run off the WS reader loop so an active initiator can send `yielded` without self-deadlock.
            asyncio.create_task(self._run_transfer(conn, live, mid, msg))
            return
        handler = {
            "device.update": self.on_device_update, "pair.create": self.on_pair_create,
            "pair.approve": self.on_pair_approve, "device.revoke": self.on_revoke, "account.delete": self.on_delete,
            "state.put": self.on_state_put, "queue.put": self.on_queue_put, "cmd": self.on_cmd,
            "cmd.result": self.on_cmd_result, "yielded": self.on_yielded, "take.ack": self.on_take_ack,
            "history.get": self.on_history, "config.get": self.on_config,
            "rtc.offer": self.on_rtc, "rtc.answer": self.on_rtc, "rtc.ice": self.on_rtc, "rtc.close": self.on_rtc,
            "yt.sync.req": self.on_yt_sync, "yt.sync.res": self.on_yt_sync, "yt.sync.ack": self.on_yt_sync_ack,
            "link.ready": self.on_link_ready, "link.request": self.on_link_request,
            "link.shown": self.on_link_shown, "link.end": self.on_link_end,
            "analytics": self.on_analytics, "analytics.clear": self.on_analytics_clear,
            "prefs.get": self.on_prefs_get, "prefs.put": self.on_prefs_put, "prefs.clear": self.on_prefs_clear,
        }.get(t)
        if handler is None:
            await self.error(conn, mid, "unknown_type", t[:40])
            return
        await handler(conn, live, mid, msg)

    # -- sign-in ----------------------------------------------------------------------------------------------------
    def _limited(self, conn: Conn) -> bool:
        return not self.rl.allow("ip:" + conn.ip, 20, 60.0)

    async def _signed_in(self, conn: Conn, mid, aid: str, did: str, token: str | None) -> None:
        conn.aid, conn.did = aid, did
        self._mark_authed(conn)
        out = {"t": "auth.ok", "re": mid, "account_id": aid, "device_id": did}
        if token:
            out["device_token"] = token
        await self.send(conn, out)

    async def _google_claims(self, token, expected_nonce: str | None = None) -> dict:
        if not self.audiences:
            raise TokenError("Google sign-in is not configured on this broker")
        return await asyncio.to_thread(verify_id_token, token, self.audiences, self.google_keys, None, expected_nonce)

    async def on_auth_challenge(self, conn: Conn, mid, msg: dict) -> None:
        if self._limited(conn):
            await self.error(conn, mid, "rate_limited")
            return
        op = msg.get("op", "sign_in")
        if op not in ("sign_in", "delete"):
            raise BadMessage("bad challenge op")
        if op == "delete" and (conn.aid is None or conn.did is None):
            await self.error(conn, mid, "auth_required")
            return
        now = time.monotonic()
        for k, (_, _, _, exp) in list(self.auth_challenges.items()):
            if exp < now:
                del self.auth_challenges[k]
        while len(self.auth_challenges) >= MAX_AUTH_CHALLENGES:
            oldest = min(self.auth_challenges, key=lambda k: self.auth_challenges[k][3])
            del self.auth_challenges[oldest]
        ch = secrets.token_urlsafe(24)
        self.auth_challenges[ch] = (op, conn.aid if op == "delete" else None, conn.did if op == "delete" else None,
                                    now + CHALLENGE_TTL_S)
        await self.send(conn, {"t": "auth.challenge", "re": mid, "challenge": ch,
                               "expires_ts": now_ms() + int(CHALLENGE_TTL_S * 1000)})

    def _consume_challenge(self, ch: str, op: str, aid: str | None = None, did: str | None = None) -> bool:
        entry = self.auth_challenges.pop(ch, None)
        if entry is None:
            return False
        e_op, e_aid, e_did, exp = entry
        if exp < time.monotonic() or e_op != op:
            return False
        if op == "delete" and (e_aid != aid or e_did != did):
            return False
        return True

    @staticmethod
    def _profile(claims: dict) -> dict:
        pic = claims.get("picture")
        return {"name": str(claims.get("name") or claims.get("email") or "")[:120],
                "email": str(claims.get("email") or "")[:254],
                "picture": pic[:1000] if isinstance(pic, str) and pic.startswith("https://") else None}

    async def on_google(self, conn: Conn, mid, msg: dict) -> None:
        """Sign in with Google: the first sign-in creates the account (name, email, photo from Google)."""
        if self._limited(conn):
            await self.error(conn, mid, "rate_limited")
            return
        info = device_info(msg.get("device"))
        challenge = _str(msg.get("challenge"), 128)
        if not self._consume_challenge(challenge, "sign_in"):
            await self.error(conn, mid, "bad_challenge")
            return
        try:
            claims = await self._google_claims(msg.get("id_token"), expected_nonce=challenge)
        except TokenError as e:
            await self.error(conn, mid, "bad_google_token", str(e))
            return
        sub = claims["sub"]
        profile = self._profile(claims)
        aid = self.store.account_id_by_google(sub)
        acc = self.store.load(aid) if aid else None
        if acc is None:
            acc = self.store.create_account(sub, profile)
            log.info("account %s created by Google sign-in", acc["id"])
        elif acc.get("profile") != profile:
            acc["profile"] = profile
            self.store.mark(acc["id"])
        did, token = await self._link_device(acc, info)
        await self._signed_in(conn, mid, acc["id"], did, token)

    def _pair_miss(self, code: str, ip: str = "") -> None:
        """Charge a wrong guess to the code itself, the source IP, and a global miss cap."""
        if ip:
            self.rl.allow("pair_miss_ip:" + ip, PAIR_MISSES, PAIR_TTL_S)
        self.rl.allow("pair_miss_global", 40, 60.0)
        if not code:
            return
        misses = self.pair_misses.get(code, 0) + 1
        if misses < PAIR_MISSES:
            if len(self.pair_misses) > 10_000:  # a guessing flood must not grow this map without a bound
                self.pair_misses.clear()
            self.pair_misses[code] = misses
            return
        self.pair_misses.pop(code, None)
        if self.pair_codes.pop(code, None) is not None:
            log.info("pair code deleted after %d wrong attempts", PAIR_MISSES)

    def _pair_budget_ok(self, aid: str) -> bool:
        """... and one account may only be paired this often, however many IPs try it."""
        return self.rl.allow("pair_acc:" + aid, PAIR_ATTEMPTS_PER_ACCOUNT, PAIR_TTL_S)

    def _burn_pair_codes(self, aid: str) -> None:
        for code, entry in list(self.pair_codes.items()):
            if entry["aid"] == aid:
                del self.pair_codes[code]

    async def on_pair(self, conn: Conn, mid, msg: dict) -> None:
        if (self._limited(conn)
                or self.rl.blocked("pair_miss_ip:" + conn.ip, PAIR_MISSES, PAIR_TTL_S)
                or self.rl.blocked("pair_miss_global", 40, 60.0)):
            await self.error(conn, mid, "rate_limited")
            return
        raw = msg.get("code")
        code = raw if isinstance(raw, str) and 0 < len(raw) <= 32 else ""
        info = device_info(msg.get("device"))
        hit = self.pair_codes.get(code) if code else None
        if hit is not None and hit["expires"] < time.monotonic():
            self.pair_codes.pop(code, None)  # expired, forget it now instead of at the next housekeeping tick
            hit = None
        if hit is None:
            self._pair_miss(code, conn.ip)
            await self.error(conn, mid, "bad_code")
            return
        aid = hit["aid"]
        if not self._pair_budget_ok(aid):  # the account that owns the code is being hammered: its codes die
            self._burn_pair_codes(aid)
            await self.error(conn, mid, "bad_code")
            return
        del self.pair_codes[code]  # single use
        acc = self.store.load(aid)
        if acc is None:
            self._pair_miss(code, conn.ip)
            await self.error(conn, mid, "bad_code")
            return
        creator_did = hit["creator_did"]
        live = self.live.get(aid)
        creator = live.conns.get(creator_did) if (hit["confirm"] and live is not None) else None
        if creator is not None:
            req_id = hit["req_id"]
            fut = asyncio.get_running_loop().create_future()
            self.pair_pending[req_id] = (aid, creator_did, fut)
            try:
                await self.send(creator, {"t": "pair.confirm", "req_id": req_id, "device": info, "ip": conn.ip})
                approved = await asyncio.wait_for(fut, PAIR_CONFIRM_TIMEOUT_S)
            except asyncio.TimeoutError:
                await self.error(conn, mid, "pair_timeout")
                return
            finally:
                self.pair_pending.pop(req_id, None)
            if not approved:
                await self.error(conn, mid, "pair_declined")
                return
            acc = self.store.load(aid)
            if acc is None:
                await self.error(conn, mid, "bad_code")
                return
        did, token = await self._link_device(acc, info)
        await self._signed_in(conn, mid, acc["id"], did, token)

    async def on_auth_token(self, conn: Conn, mid, token) -> None:
        if not self.rl.allow("tok:" + conn.ip, 30, 60.0):
            await self.error(conn, mid, "rate_limited")
            return
        hit = self.store.device_by_token(A.token_hash(token)) if isinstance(token, str) and token else None
        acc = self.store.load(hit[0]) if hit else None
        if not acc or hit[1] not in acc["devices"]:
            await self.error(conn, mid, "bad_token")
            await conn.ws.close(4001, "bad token")
            return
        await self._signed_in(conn, mid, hit[0], hit[1], None)

    # -- hello & devices --------------------------------------------------------------------------------------------
    async def on_hello(self, conn: Conn, mid, msg: dict) -> None:
        if msg.get("proto") != PROTO:
            await self.error(conn, mid, "proto_unsupported", f"broker speaks proto {PROTO}", proto=PROTO)
            await conn.ws.close(4004, "protocol version")
            return
        acc = self.store.load(conn.aid)
        if acc is None or conn.did not in acc["devices"]:
            await conn.ws.close(4001, "device removed")
            return
        dev = acc["devices"][conn.did]
        dev.update(device_info(msg.get("device")))
        dev["caps"] = caps(msg.get("caps") or {})
        takeover = _bool(msg["host_takeover"]) if "host_takeover" in msg else False
        dev["last_seen"] = now_ms()
        live = self.live.get(conn.aid)
        if live is None:
            live = self.live[conn.aid] = Live(acc)
            self._release_offline_player(live)
        old = live.conns.get(conn.did)
        if old is not None and old is not conn:
            # A replacement socket never inherits the old connection's eligibility or an active link offer.
            old_taken = self._take_link_prompt_for_party(live, conn=old, did=conn.did, reason="offline")
        else:
            old_taken = None
        live.conns[conn.did] = conn
        conn.ready = True
        conn.link_optin = False
        conn.link_can_offer = False
        conn.link_eligible_since = 0.0
        conn.link_last_attempt = 0
        self.touch(live)
        if old_taken is not None:
            await self._notify_link_ended(old_taken)
        if old is not None and old is not conn:
            await old.ws.close(4000, "replaced by a newer connection")
        released = self._settle_host(live, conn.did, takeover)
        cfg = self._config()
        await self.send(conn, {"t": "welcome", "re": mid, "account_id": conn.aid, "device_id": conn.did,
                               "server_ts": now_ms(), "public_ip": conn.ip, "proto": PROTO, "buffering_clock": True, "playback_metadata": True,
                               "link_prompt_v1": True,
                               "config_ver": cfg.get("ver", 0) if cfg else 0, "profile": acc.get("profile") or {},
                               "state": acc["state"],
                               "queue": acc["queue"], "devices": self.device_list(live, conn.ip),
                               "host": self.host_info(live)})
        await asyncio.gather(*(self.send(c, self.devices_msg(live, c.ip))
                               for d, c in list(live.conns.items()) if d != conn.did))
        await self._tell_released(live, released)

    async def on_device_update(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        dev = live.acc["devices"][conn.did]
        released = None
        if "caps" in msg:
            dev["caps"] = {**(dev.get("caps") or {}), **caps(msg["caps"])}
            takeover = _bool(msg["host_takeover"]) if "host_takeover" in msg else False
            released = self._settle_host(live, conn.did, takeover)
        if "name" in msg:
            dev["name"] = _str(msg["name"], 64)
        self.touch(live)
        if mid is not None:
            await self.send(conn, {"t": "ok", "re": mid})
        await self.push_devices(live)
        await self._tell_released(live, released)

    async def on_pair_create(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        aid = live.acc["id"]
        confirm = _bool(msg["require_confirm"]) if "require_confirm" in msg else True
        now = time.monotonic()
        for code, entry in list(self.pair_codes.items()):
            if entry["aid"] == aid or entry["expires"] < now:
                del self.pair_codes[code]
        code = A.new_pair_code()
        while code in self.pair_codes:
            code = A.new_pair_code()
        req_id = A.new_id("pr")
        self.pair_codes[code] = {"aid": aid, "req_id": req_id, "creator_did": conn.did,
                                 "expires": now + PAIR_TTL_S, "confirm": confirm}
        await self.send(conn, {"t": "pair.code", "re": mid, "code": code, "req_id": req_id,
                               "expires_ts": now_ms() + int(PAIR_TTL_S * 1000)})

    async def on_pair_approve(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        req_id = _str(msg.get("req_id"), 64)
        approved = _bool(msg.get("approve"))
        pending = self.pair_pending.get(req_id)
        if pending is None or pending[0] != live.acc["id"] or pending[1] != conn.did:
            await self.error(conn, mid, "unknown_pair")
            return
        if not pending[2].done():
            pending[2].set_result(approved)
        if mid is not None:
            await self.send(conn, {"t": "ok", "re": mid})

    async def _ok(self, conn: Conn, mid) -> None:
        out: dict[str, Any] = {"t": "ok"}
        if mid is not None:
            out["re"] = mid
        await self.send(conn, out)

    async def on_link_ready(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        _only_fields(msg, {"t", "id", "can_offer"})
        can_offer = _bool(msg.get("can_offer"))
        if not self._conn_current(live, conn):
            await self.error(conn, mid, "link_stale")
            return
        await self._expire_link_prompts()
        if not self._conn_current(live, conn):
            await self.error(conn, mid, "link_stale")
            return
        now = time.monotonic()
        was_offer = conn.link_can_offer
        conn.link_optin = True
        if can_offer:
            if not was_offer or conn.link_eligible_since == 0.0:
                conn.link_eligible_since = now
        else:
            conn.link_eligible_since = 0.0
        conn.link_can_offer = can_offer
        taken = None
        if (not can_offer and live.link_prompt is not None and live.link_prompt.get("b") is conn
                and live.link_prompt.get("phase") == "queued"):
            taken = self._take_link_prompt(live, live.link_prompt, "unavailable")
        await self._ok(conn, mid)
        await self._notify_link_ended(taken)

    async def on_link_request(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        _only_fields(msg, {"t", "id", "attempt"})
        attempt = _int(msg.get("attempt"), 1, 2147483647)
        if not self._conn_current(live, conn) or not conn.link_optin:
            await self.error(conn, mid, "link_stale")
            return
        await self._expire_link_prompts()
        if not self._conn_current(live, conn) or not conn.link_optin:
            await self.error(conn, mid, "link_stale")
            return
        prompt = live.link_prompt
        if prompt is not None and prompt["a"] is conn and prompt["attempt"] == attempt and prompt["aid"] == live.acc["id"]:
            await self.send(conn, {"t": "link.queued", "re": mid, "attempt": attempt, "rid": prompt["rid"],
                                   "to": prompt["b_did"], "expires_ts": prompt["expires_ts"]})
            return
        if attempt <= conn.link_last_attempt:
            await self.error(conn, mid, "link_stale")
            return
        if prompt is not None:
            await self.error(conn, mid, "link_busy")
            return
        # Give an already-online peer a short bounded window to finish its asynchronous link.ready(can_offer=true)
        # registration. A failed miss must not consume the successful-reservation rate limit.
        b, err = self._choose_link_peer(live, conn)
        if b is None and err != "link_no_peer":
            deadline = time.monotonic() + LINK_PEER_WAIT_S
            while b is None and err != "link_no_peer" and time.monotonic() < deadline:
                if not self._conn_current(live, conn) or not conn.link_optin:
                    await self.error(conn, mid, "link_stale")
                    return
                if live.link_prompt is not None:
                    break
                await asyncio.sleep(0.05)
                await self._expire_link_prompts()
                b, err = self._choose_link_peer(live, conn)
        if not self._conn_current(live, conn) or not conn.link_optin:
            await self.error(conn, mid, "link_stale")
            return
        prompt = live.link_prompt
        if prompt is not None:
            if prompt["a"] is conn and prompt["attempt"] == attempt and prompt["aid"] == live.acc["id"]:
                await self.send(conn, {"t": "link.queued", "re": mid, "attempt": attempt, "rid": prompt["rid"],
                                       "to": prompt["b_did"], "expires_ts": prompt["expires_ts"]})
            else:
                await self.error(conn, mid, "link_busy")
            return
        if attempt <= conn.link_last_attempt:
            await self.error(conn, mid, "link_stale")
            return
        if b is None:
            await self.error(conn, mid, err)
            return
        # Charge the request limits only when a peer is actually selected and a prompt will be reserved.
        if not (self.rl.allow("link_acc:" + live.acc["id"], LINK_REQUESTS_ACCOUNT, LINK_RATE_WINDOW_S)
                and self.rl.allow("link_dev:" + conn.did, LINK_REQUESTS_DEVICE, LINK_RATE_WINDOW_S)):
            await self.error(conn, mid, "rate_limited")
            return
        now = time.monotonic()
        rid = A.new_id("lp")
        expires_ts = now_ms() + int(LINK_PROMPT_TTL_S * 1000)
        prompt = {"rid": rid, "aid": live.acc["id"], "a": conn, "b": b, "a_did": conn.did, "b_did": b.did,
                  "attempt": attempt, "phase": "queued", "reserved": now, "deadline": now + LINK_PROMPT_TTL_S,
                  "expires_ts": expires_ts, "ref": None, "in_flight": None}
        live.link_prompt = prompt
        conn.link_last_attempt = attempt
        await self.send(conn, {"t": "link.queued", "re": mid, "attempt": attempt, "rid": rid,
                               "to": b.did, "expires_ts": expires_ts})
        # Recheck the exact reservation and both current peers before pushing B. No requeue/retry.
        if (live.link_prompt is prompt and self._conn_current(live, conn) and self._conn_current(live, b)
                and b.link_can_offer and time.monotonic() < prompt["deadline"]):
            dev = live.acc["devices"].get(conn.did) or {}
            await self.send(b, {"t": "link.prompt", "rid": rid, "from": conn.did,
                                "name": str(dev.get("name") or "")[:64],
                                "platform": str(dev.get("platform") or "")[:16],
                                "expires_ts": expires_ts})
        else:
            taken = self._take_link_prompt(live, prompt, "unavailable")
            await self._notify_link_ended(taken)

    async def on_link_shown(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        _only_fields(msg, {"t", "id", "rid", "ref"})
        rid = _str(msg.get("rid"), 64)
        ref = _str(msg.get("ref"), 16)
        if not re.fullmatch(r"[0-9]{6}", ref):
            raise BadMessage("bad ref")
        await self._expire_link_prompts()
        prompt = live.link_prompt
        if prompt is None or prompt["b"] is not conn or prompt["rid"] != rid or not self._conn_current(live, conn):
            await self.error(conn, mid, "link_stale")
            return
        now = time.monotonic()
        if not conn.link_can_offer:
            taken = self._take_link_prompt(live, prompt, "unavailable")
            await self.error(conn, mid, "link_unavailable")
            await self._notify_link_ended(taken)
            return
        if prompt["phase"] == "shown":
            if prompt["ref"] == ref:
                await self._ok(conn, mid)
            else:
                await self.error(conn, mid, "link_stale")
            return
        if prompt["phase"] != "queued" or now > prompt["reserved"] + LINK_SHOWN_TIMEOUT_S or now > prompt["deadline"]:
            taken = self._take_link_prompt(live, prompt, "expired")
            await self.error(conn, mid, "link_stale")
            await self._notify_link_ended(taken)
            return
        prompt["phase"] = "shown"
        prompt["ref"] = ref
        await self._ok(conn, mid)
        a = prompt["a"]
        if live.link_prompt is prompt and self._conn_current(live, a):
            await self.send(a, {"t": "link.shown", "rid": rid, "attempt": prompt["attempt"],
                                "from": conn.did, "ref": ref, "expires_ts": prompt["expires_ts"]})
        else:
            taken = self._take_link_prompt(live, prompt, "offline" if not self._conn_current(live, a) else "unavailable")
            await self._notify_link_ended(taken)

    async def on_link_end(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        _only_fields(msg, {"t", "id", "rid", "attempt", "reason"})
        reason = _str(msg.get("reason"), 20)
        if reason not in LINK_ALL_END_REASONS:
            raise BadMessage("bad reason")
        await self._expire_link_prompts()
        prompt = live.link_prompt
        if prompt is None:
            await self._ok(conn, mid)
            return
        if time.monotonic() >= prompt["deadline"]:
            taken = self._take_link_prompt(live, prompt, "expired")
            await self._notify_link_ended(taken)
            await self._ok(conn, mid)
            return
        if prompt["a"] is conn:
            if reason != "cancelled" or "attempt" not in msg:
                await self.error(conn, mid, "bad_message")
                return
            attempt = _int(msg.get("attempt"), 1, 2147483647)
            if attempt != prompt["attempt"] or not self._conn_current(live, conn):
                await self.error(conn, mid, "link_stale")
                return
            if "rid" in msg and _str(msg.get("rid"), 64) != prompt["rid"]:
                await self.error(conn, mid, "link_stale")
                return
            taken = self._take_link_prompt(live, prompt, "cancelled")
            await self._ok(conn, mid)
            await self._notify_link_ended(taken)
            return
        if prompt["b"] is conn:
            if "attempt" in msg or "rid" not in msg or reason not in LINK_B_END_REASONS:
                await self.error(conn, mid, "bad_message")
                return
            if _str(msg.get("rid"), 64) != prompt["rid"] or not self._conn_current(live, conn):
                await self.error(conn, mid, "link_stale")
                return
            if prompt.get("in_flight") is not None:
                # Once the requester has started pulling the sealed data, declining is no longer allowed; the
                # transfer ends only by ACK/completion, session expiry or disconnect.
                await self.error(conn, mid, "link_busy")
                return
            taken = self._take_link_prompt(live, prompt, reason)
            await self._ok(conn, mid)
            await self._notify_link_ended(taken)
            return
        await self.error(conn, mid, "link_stale")

    async def _drop_device(self, live: Live, did: str, code: int, reason: str) -> None:
        self.store.remove_device(live.acc, did)
        c = live.conns.pop(did, None)
        link_taken = self._take_link_prompt_for_party(live, conn=c, did=did, reason="offline")
        await self._notify_link_ended(link_taken)
        if c is not None:
            await c.ws.close(code, reason)

    async def on_revoke(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        did = _str(msg.get("device_id"), 64)
        if did not in live.acc["devices"]:
            await self.error(conn, mid, "unknown_device")
            return
        st = live.acc["state"]
        was_active = st.get("active_device_id") == did
        freeze_pos = self._position_now(st) if was_active else None
        self.store.remove_device(live.acc, did)
        link_taken = self._take_link_prompt_for_party(live, did=did, reason="offline")
        if was_active:
            st["position_ms"] = freeze_pos
            st["is_playing"] = False
            st["active_device_id"] = None
            st["server_ts"] = now_ms()
            st["rev"] = int(st.get("rev") or 0) + 1
        self._prune_rtc_device(live, did)
        self.touch(live)
        await self._notify_link_ended(link_taken)
        flushed = await self._flush_store()
        if not flushed:
            await self.error(conn, mid, "storage_error")
            return
        await self.send(conn, {"t": "ok", "re": mid})
        await asyncio.to_thread(self._delete_analytics_device, live.acc["id"], did)
        await asyncio.to_thread(self._remove_prefs_device, live.acc["id"], did)
        c = live.conns.pop(did, None)
        if c is not None:
            await c.ws.close(4001, "device removed")
        if live.conns:
            await self.push_devices(live)
            await self.broadcast(live, {"t": "state", "state": live.acc["state"]})
        else:
            self._teardown_live(live.acc["id"], live)
            self.store.unload(live.acc["id"])

    async def on_delete(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        """Deleting the account needs a fresh Google sign-in of the same account (not just a device token)."""
        if msg.get("confirm") is not True:
            raise BadMessage("confirm required")
        challenge = _str(msg.get("challenge"), 128)
        aid = live.acc["id"]
        if not self._consume_challenge(challenge, "delete", aid=aid, did=conn.did):
            await self.error(conn, mid, "bad_challenge")
            return
        try:
            claims = await self._google_claims(msg.get("id_token"), expected_nonce=challenge)
        except TokenError as e:
            await self.error(conn, mid, "bad_google_token", str(e))
            return
        fresh = time.time() - float(claims.get("iat") or 0) <= FRESH_TOKEN_S
        if claims["sub"] != live.acc.get("google_sub") or not fresh:
            await self.error(conn, mid, "reauth_required")
            return
        if self.live.get(aid) is not live or live.conns.get(conn.did) is not conn:
            await self.error(conn, mid, "not_signed_in")
            return
        conns = list(live.conns.values())
        try:
            self._teardown_live(aid, live)
            for code, entry in list(self.pair_codes.items()):
                if entry["aid"] == aid:
                    del self.pair_codes[code]
            try:
                self.store.delete_account(live.acc)
                flushed = await self._flush_store()
            except OSError as e:
                log.error("account %s delete failed: %s", aid, e)
                flushed = False
            if flushed:
                await asyncio.to_thread(self._delete_analytics_account, aid)
                await asyncio.to_thread(self._delete_prefs_account, aid)
                log.info("account %s deleted", aid)
                await self.send(conn, {"t": "ok", "re": mid})
            else:
                await self.error(conn, mid, "storage_error")
        finally:
            for c in conns:
                try:
                    await c.ws.close(4002, "account deleted")
                except Exception:  # noqa: BLE001
                    pass

    # -- state ------------------------------------------------------------------------------------------------------
    def _position_now(self, st: dict) -> int:
        pos = int(st.get("position_ms") or 0)
        if st.get("is_playing") and not st.get("is_buffering"):
            pos += max(0, now_ms() - int(st.get("server_ts") or now_ms()))
        return pos

    def _title_of(self, acc: dict, vid: str | None) -> str:
        for it in acc["queue"].get("items") or []:
            if it.get("video_id") == vid:
                return it.get("title") or ""
        return ""

    def _apply(self, live: Live, patch: dict, queue: dict | None, active: str | None = None,
               action_ts: int | None = None) -> None:
        acc = live.acc
        st = acc["state"]
        old_track, old_pos, old_dev = st.get("track_id"), self._position_now(st), st.get("active_device_id")
        old_title = self._title_of(acc, old_track) if old_track else ""
        if queue is not None:
            acc["queue"] = {"ver": int(acc["queue"].get("ver") or 0) + 1, **queue}
            st["queue_ver"] = acc["queue"]["ver"]
        if active is not None:
            st["active_device_id"] = active
        if "position_ms" not in patch:
            st["position_ms"] = old_pos
        if "is_playing" in patch or (active is not None and active != old_dev):
            st["is_buffering"] = False
        if patch.get("track_id", old_track) != old_track or patch.get("active_device_id", active or old_dev) != old_dev:
            st.pop("playback_meta", None)
        st.update(patch)
        now = now_ms()
        st["server_ts"] = now
        eff_ts = min(max(0, action_ts), now + 5000) if action_ts is not None else now
        st["last_action_ts"] = max(int(st.get("last_action_ts") or 0), eff_ts, now)
        st["rev"] = int(st.get("rev") or 0) + 1
        if "track_id" in patch and patch["track_id"] != old_track and old_track:
            self.store.append_history(acc, {"track_id": old_track, "title": old_title,
                                            "device_id": old_dev, "started_ts": acc.get("track_started_ts"),
                                            "stopped_ts": now_ms(), "position_ms": old_pos})
        if "track_id" in patch and patch["track_id"] != old_track:
            acc["track_started_ts"] = now_ms()
        self.touch(live)

    def _fanout_ok(self, live: Live) -> bool:
        """All devices of one account share one broadcast budget: past it the senders are coalesced, not served."""
        now = time.monotonic()
        live.fanout = [t for t in live.fanout if now - t < FANOUT_WINDOW_S]
        if len(live.fanout) >= FANOUT_MSGS:
            return False
        live.fanout.append(now)
        return True

    async def _publish(self, live: Live, queue_changed: bool) -> None:
        if not self._fanout_ok(live):
            # Keep only the latest: the sender already has its ack, receivers just need the current snapshot.
            live.late_queue = live.late_queue or queue_changed
            if live.late is None:
                live.late = asyncio.get_running_loop().call_later(
                    FANOUT_LATE_S, lambda: asyncio.ensure_future(self._late_publish(live)))
            return
        if queue_changed:
            await self.broadcast(live, {"t": "queue", "queue": live.acc["queue"]})
        await self.broadcast(live, {"t": "state", "state": live.acc["state"]})

    async def _late_publish(self, live: Live) -> None:
        """One trailing broadcast for an account that went over its budget."""
        live.late = None
        queue_changed, live.late_queue = live.late_queue, False
        if self.live.get(live.acc["id"]) is not live:
            return
        if queue_changed:
            await self.broadcast(live, {"t": "queue", "queue": live.acc["queue"]})
        await self.broadcast(live, {"t": "state", "state": live.acc["state"]})

    @staticmethod
    def _cancel_late(live: Live) -> None:
        if live.late is not None:
            live.late.cancel()
            live.late = None

    def _release_offline_player(self, live: Live) -> bool:
        state = live.acc["state"]
        active = state.get("active_device_id")
        if not active or active in live.conns:
            return False
        self._apply(live, {
            "active_device_id": None,
            "position_ms": self._position_now(state),
            "is_playing": False,
        }, None)
        return True

    def _may_write(self, live: Live, did: str, claiming_play: bool = False) -> bool:
        st = live.acc["state"]
        active = st.get("active_device_id")
        if active == did or active not in live.conns:
            return True
        return not st.get("is_playing") and claiming_play

    async def on_state_put(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        st = live.acc["state"]
        patch = state_patch(msg.get("patch") or {})
        action_ts = _int(msg["action_ts"], 0, 10**15) if msg.get("action_ts") is not None else None
        force_last = _bool(msg["force_last_action"]) if "force_last_action" in msg else False
        if not self._may_write(live, conn.did, claiming_play=patch.get("is_playing") is True):
            if not (force_last and action_ts is not None and action_ts > int(st.get("last_action_ts") or 0)):
                await self.error(conn, mid, "not_active", state=st)
                return
        if msg.get("base_rev") != st.get("rev"):
            if not (force_last and action_ts is not None and action_ts > int(st.get("last_action_ts") or 0)):
                await self.error(conn, mid, "stale_rev", state=st)
                return
        queue = queue_body(msg["queue"]) if msg.get("queue") is not None else None
        became_active = st.get("active_device_id") != conn.did
        self._apply(live, patch, queue, active=conn.did, action_ts=action_ts)
        if mid is not None:
            await self.send(conn, {"t": "ok", "re": mid, "rev": st["rev"]})
        await self._publish(live, queue is not None)
        if became_active:
            await self.push_devices(live)

    async def on_queue_put(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        if not self._may_write(live, conn.did):
            await self.error(conn, mid, "not_active", state=live.acc["state"])
            return
        if msg.get("base_ver") != live.acc["queue"].get("ver"):
            await self.error(conn, mid, "stale_queue", queue=live.acc["queue"])
            return
        self._apply(live, {}, queue_body(msg.get("queue")), active=conn.did)
        if mid is not None:
            await self.send(conn, {"t": "ok", "re": mid, "ver": live.acc["queue"]["ver"]})
        await self._publish(live, True)

    async def on_history(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        limit = _int(msg.get("limit", 50), 1, 200)
        items = list(reversed(live.acc.get("history") or []))[:limit]
        await self.send(conn, {"t": "history", "re": mid, "items": items})

    def _config(self) -> dict | None:
        sig_path = self.config_path.with_suffix(".json.sig")
        try:
            cst = self.config_path.stat()
            sst = sig_path.stat()
        except FileNotFoundError:
            self._config_cache = None
            return None
        except OSError:
            return self._config_cache[1] if self._config_cache else None
        key = (cst.st_mtime_ns, sst.st_mtime_ns)
        if self._config_cache and self._config_cache[0] == key:
            return self._config_cache[1]
        if cst.st_size > MAX_CONFIG_BYTES or sst.st_size > MAX_CONFIG_SIG_BYTES:
            return self._config_cache[1] if self._config_cache else None
        try:
            body = self.config_path.read_text(encoding="utf-8")
            sig = sig_path.read_text(encoding="utf-8").strip()
            parsed = json.loads(body)
            if not isinstance(parsed, dict) or isinstance(parsed.get("ver"), bool) or not isinstance(parsed.get("ver"), int):
                return self._config_cache[1] if self._config_cache else None
            if "expires_ts" in parsed:
                exp = parsed.get("expires_ts")
                if isinstance(exp, bool) or not isinstance(exp, int) or exp <= 0:
                    return self._config_cache[1] if self._config_cache else None
            cfg = {"ver": int(parsed.get("ver") or 0), "body": body, "sig": sig}
            self._config_cache = (key, cfg)
            return cfg
        except (OSError, ValueError):
            return self._config_cache[1] if self._config_cache else None

    async def on_config(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        cfg = self._config()
        await self.send(conn, {"t": "config", "re": mid, **(cfg or {"ver": 0})})

    # -- remote commands --------------------------------------------------------------------------------------------
    def _analytics_path(self, conn: Conn) -> Path:
        if not conn.aid or not conn.did or any(ch not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-" for ch in conn.aid + conn.did):
            raise BadMessage("bad analytics identity")
        return self.store.root / "analytics" / f"{conn.aid}_{conn.did}.jsonl"

    @staticmethod
    def _append_analytics(path: Path, body: str) -> bool:
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            with open(path, "a", encoding="utf-8") as f:
                f.write(body)
                f.flush()
                os.fsync(f.fileno())
            return True
        except OSError:
            log.exception("save analytics")
            return False

    def _delete_analytics_device(self, aid: str, did: str) -> None:
        try:
            (self.store.root / "analytics" / f"{aid}_{did}.jsonl").unlink(missing_ok=True)
        except OSError:
            log.exception("remove analytics for %s_%s", aid, did)

    def _delete_analytics_account(self, aid: str) -> None:
        try:
            for path in (self.store.root / "analytics").glob(f"{aid}_*.jsonl"):
                path.unlink(missing_ok=True)
        except OSError:
            log.exception("remove analytics for %s", aid)

    async def on_analytics(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        """Store a client's local analytics event batch as NDJSON under data/analytics (per account+device)."""
        events = msg.get("events")
        if not isinstance(events, list) or not events or len(events) > MAX_ANALYTICS_EVENTS:
            raise BadMessage("bad analytics batch")
        lines: list[str] = []
        total = 0
        for event in events:
            if not isinstance(event, dict):
                raise BadMessage("bad analytics event")
            event_id = event.get("eventId")
            event_type = event.get("type")
            if not isinstance(event_id, str) or not event_id or len(event_id) > 80:
                raise BadMessage("bad event id")
            if not isinstance(event_type, str) or not event_type or len(event_type) > 80:
                raise BadMessage("bad event type")
            line = json.dumps(event, ensure_ascii=False, separators=(",", ":"))
            total += len(line.encode("utf-8")) + 1
            if total > MAX_ANALYTICS_BYTES:
                raise BadMessage("analytics batch too big")
            lines.append(line)
        path = self._analytics_path(conn)
        body = "\n".join(lines) + "\n"
        if not await asyncio.to_thread(self._append_analytics, path, body):
            await self.error(conn, mid, "analytics_io")
            return
        await self.send(conn, {"t": "analytics.ack", "re": mid, "count": len(lines)})

    async def on_analytics_clear(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        """Owner erase: remove this device's uploaded analytics file."""
        path = self._analytics_path(conn)

        def remove() -> None:
            try:
                path.unlink(missing_ok=True)
            except OSError:
                log.exception("clear analytics")

        await asyncio.to_thread(remove)
        await self.send(conn, {"t": "analytics.cleared", "re": mid})

    # -- account preference buckets (CRDT per-device LWW, no server decay) -----------------------------------------
    def _prefs_path(self, aid: str) -> Path:
        if not aid or any(ch not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-" for ch in aid):
            raise BadMessage("bad prefs identity")
        return self.store.root / "prefs" / f"{aid}.json"

    def _load_prefs_locked(self, aid: str) -> dict:
        path = self._prefs_path(aid)
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return {"schema_version": 1, "erase_epoch": 0, "devices": {}}
        except (OSError, ValueError):
            log.warning("corrupt prefs file for %s, resetting", aid)
            return {"schema_version": 1, "erase_epoch": 0, "devices": {}}
        if not isinstance(raw, dict):
            return {"schema_version": 1, "erase_epoch": 0, "devices": {}}
        devices = raw.get("devices")
        epoch = raw.get("erase_epoch")
        return {
            "schema_version": 1,
            "erase_epoch": epoch if isinstance(epoch, int) and not isinstance(epoch, bool) and epoch >= 0 else 0,
            "devices": devices if isinstance(devices, dict) else {},
        }

    def _save_prefs_locked(self, aid: str, doc: dict) -> None:
        path = self._prefs_path(aid)
        path.parent.mkdir(parents=True, exist_ok=True)
        _write_text(path, json.dumps(doc, ensure_ascii=False, separators=(",", ":"), allow_nan=False))

    def _remove_prefs_device(self, aid: str, did: str) -> None:
        try:
            with self._prefs_lock:
                path = self._prefs_path(aid)
                if not path.is_file():
                    return
                doc = self._load_prefs_locked(aid)
                if did in doc["devices"]:
                    del doc["devices"][did]
                    self._save_prefs_locked(aid, doc)
        except (OSError, BadMessage):
            log.exception("remove prefs for %s_%s", aid, did)

    def _delete_prefs_account(self, aid: str) -> None:
        try:
            with self._prefs_lock:
                self._prefs_path(aid).unlink(missing_ok=True)
        except (OSError, BadMessage):
            log.exception("remove prefs for %s", aid)

    @staticmethod
    def _validate_weight_map(raw, max_keys: int = MAX_PREFS_CATEGORIES) -> dict[str, float]:
        if raw is None:
            return {}
        if not isinstance(raw, dict) or len(raw) > max_keys:
            raise BadMessage("bad prefs map")
        out: dict[str, float] = {}
        for k, v in raw.items():
            if not isinstance(k, str) or not PREFS_KEY_RE.match(k):
                raise BadMessage("bad prefs key")
            if isinstance(v, bool) or not isinstance(v, (int, float)):
                raise BadMessage("bad prefs weight")
            fv = float(v)
            if not math.isfinite(fv) or fv < 0.0 or fv > 1e7:
                raise BadMessage("bad prefs weight")
            if fv > 0.0:
                out[k] = round(fv, 6)
        return out

    @classmethod
    def _validate_nested_map(cls, raw, key_re: re.Pattern, max_outer: int) -> dict[str, dict[str, float]]:
        if raw is None:
            return {}
        if not isinstance(raw, dict) or len(raw) > max_outer:
            raise BadMessage("bad prefs nested map")
        out: dict[str, dict[str, float]] = {}
        for ok, sub in raw.items():
            if not isinstance(ok, str) or not key_re.match(ok):
                raise BadMessage("bad prefs bucket key")
            cleaned = cls._validate_weight_map(sub)
            if cleaned:
                out[ok] = cleaned
        return out

    @classmethod
    def _validate_prefs_bucket(cls, raw) -> dict:
        if not isinstance(raw, dict):
            raise BadMessage("bad prefs bucket")
        if raw.get("schema_version") != 1:
            raise BadMessage("bad prefs schema")
        seq = _int(raw.get("seq"), 0, 10**12)
        erase_epoch = _int(raw.get("erase_epoch"), 0, 10**9)
        kind = raw.get("device_kind")
        if kind not in PREFS_DEVICE_KINDS:
            raise BadMessage("bad device kind")
        ref_utc_ms = _int(raw.get("ref_utc_ms"), 1, 10**14)
        bucket = {
            "schema_version": 1,
            "seq": seq,
            "erase_epoch": erase_epoch,
            "device_kind": kind,
            "ref_utc_ms": ref_utc_ms,
            "global": cls._validate_weight_map(raw.get("global")),
            "hours": cls._validate_nested_map(raw.get("hours"), PREFS_HOUR_RE, MAX_PREFS_HOURS),
            "months": cls._validate_nested_map(raw.get("months"), PREFS_MONTH_RE, MAX_PREFS_MONTHS),
            "impressions": cls._validate_weight_map(raw.get("impressions")),
        }
        try:
            encoded = json.dumps(bucket, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
        except (TypeError, ValueError) as exc:
            raise BadMessage("bad prefs encoding") from exc
        if len(encoded) > MAX_PREFS_BYTES:
            raise BadMessage("prefs bucket too big")
        return bucket

    async def on_prefs_get(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        aid = conn.aid
        doc = await asyncio.to_thread(self._read_prefs, aid)
        await self.send(conn, {
            "t": "prefs.state", "re": mid, "schema_version": 1,
            "erase_epoch": doc["erase_epoch"], "devices": doc["devices"],
        })

    def _read_prefs(self, aid: str) -> dict:
        with self._prefs_lock:
            return self._load_prefs_locked(aid)

    def _put_prefs(self, aid: str, did: str, bucket: dict) -> tuple[bool, dict]:
        with self._prefs_lock:
            doc = self._load_prefs_locked(aid)
            if bucket["erase_epoch"] < doc["erase_epoch"]:
                return False, doc
            prev = doc["devices"].get(did)
            if isinstance(prev, dict):
                prev_epoch = int(prev.get("erase_epoch") or 0)
                prev_seq = int(prev.get("seq") or 0)
                if bucket["erase_epoch"] == prev_epoch and bucket["seq"] <= prev_seq:
                    return False, doc
            doc["devices"][did] = bucket
            self._save_prefs_locked(aid, doc)
            return True, doc

    def _clear_prefs(self, aid: str, requested_epoch: int) -> dict:
        with self._prefs_lock:
            doc = self._load_prefs_locked(aid)
            new_epoch = max(doc["erase_epoch"] + 1, requested_epoch)
            doc = {"schema_version": 1, "erase_epoch": new_epoch, "devices": {}}
            self._save_prefs_locked(aid, doc)
            return doc

    async def on_prefs_put(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        bucket = self._validate_prefs_bucket(msg.get("bucket"))
        updated, doc = await asyncio.to_thread(self._put_prefs, conn.aid, conn.did, bucket)
        if bucket["erase_epoch"] < doc["erase_epoch"]:
            await self.send(conn, {
                "t": "prefs.state", "re": mid, "schema_version": 1,
                "erase_epoch": doc["erase_epoch"], "devices": doc["devices"],
            })
            return
        stored = doc["devices"].get(conn.did) or bucket
        await self.send(conn, {
            "t": "prefs.ack", "re": mid, "erase_epoch": doc["erase_epoch"], "seq": stored["seq"],
        })
        if updated:
            payload = {
                "t": "prefs.state", "schema_version": 1,
                "erase_epoch": doc["erase_epoch"], "devices": doc["devices"],
            }
            for other_did, other in list(live.conns.items()):
                if other_did != conn.did and other.ready:
                    await self.send(other, payload)

    async def on_prefs_clear(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        req_epoch = msg.get("erase_epoch")
        epoch_int = 0 if req_epoch is None else _int(req_epoch, 0, 10**9)
        doc = await asyncio.to_thread(self._clear_prefs, conn.aid, epoch_int)
        await self.send(conn, {"t": "prefs.cleared", "re": mid, "erase_epoch": doc["erase_epoch"]})
        payload = {
            "t": "prefs.state", "schema_version": 1,
            "erase_epoch": doc["erase_epoch"], "devices": {},
        }
        for other_did, other in list(live.conns.items()):
            if other_did != conn.did and other.ready:
                await self.send(other, payload)

    async def on_cmd(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        action = msg.get("action")
        if action not in ACTIONS:
            raise BadMessage("unknown action")
        if mid is None:
            raise BadMessage("cmd needs an id")
        args = msg.get("args") or {}
        if not isinstance(args, dict) or len(json.dumps(args, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) > 200_000:
            raise BadMessage("bad args")
        active = live.acc["state"].get("active_device_id")
        if action == "set_volume":
            expected = args.get("expected_device_id")
            if expected is not None:
                if not isinstance(expected, str) or len(expected) > 64:
                    raise BadMessage("bad expected_device_id")
                if expected != active:
                    await self.error(conn, mid, "wrong_active_device")
                    return
        if not active:
            await self.error(conn, mid, "no_active_device")
            return
        target = live.conns.get(active)
        if target is None:
            await self.error(conn, mid, "active_offline")
            return
        key = (active, conn.did, mid)
        old = live.cmds.pop(key, None)
        if old:
            old.cancel()
        live.cmds[key] = asyncio.get_running_loop().call_later(
            CMD_TIMEOUT_S, lambda: asyncio.ensure_future(self._cmd_timeout(live, key)))
        await self.send(target, {"t": "cmd", "id": mid, "from": conn.did, "action": action, "args": args})

    async def _cmd_timeout(self, live: Live, key: tuple) -> None:
        if live.cmds.pop(key, None) is None:
            return
        author = live.conns.get(key[1])
        if author is not None:
            await self.error(author, key[2], "timeout")

    async def on_cmd_result(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        re = _msg_id(msg.get("re"))
        to = _str(msg.get("to"), 64)
        ok_val = msg.get("ok")
        if not isinstance(ok_val, bool):
            raise BadMessage("bad ok")
        h = live.cmds.pop((conn.did, to, re), None)
        if h is None:
            return  # timed out already, or not ours
        h.cancel()
        author = live.conns.get(to)
        if author is not None:
            out = {"t": "cmd.result", "re": re, "ok": ok_val}
            if msg.get("error"):
                out["error"] = _str(str(msg["error"]), 200)
            await self.send(author, out)

    # -- handoff ----------------------------------------------------------------------------------------------------
    async def on_transfer(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        to = _str(msg.get("to"), 64)
        play = _bool(msg.get("play", True))
        async with live.xfer_lock:
            target = live.conns.get(to)
            dev = live.acc["devices"].get(to)
            if dev is None or target is None:
                await self.error(conn, mid, "device_offline")
                return
            if (dev.get("caps") or {}).get("playback") is False:
                await self.error(conn, mid, "not_playback_capable")
                return
            st = live.acc["state"]
            old = st.get("active_device_id")
            old_conn = live.conns.get(old) if old and old != to else None
            xfer = A.new_id("x")
            queue_ver = live.acc["queue"].get("ver")
            if old_conn is not None:
                fut = asyncio.get_running_loop().create_future()
                live.xfers[xfer] = (old_conn, fut)
                await self.send(old_conn, {"t": "yield", "xfer": xfer, "to": to})
                try:
                    await asyncio.wait_for(fut, YIELD_TIMEOUT_S)
                except (asyncio.TimeoutError, asyncio.CancelledError):
                    log.info("transfer: %s did not yield in time", old)
                finally:
                    live.xfers.pop(xfer, None)
            if self.live.get(live.acc["id"]) is not live or live.conns.get(to) is not target:
                await self.error(conn, mid, "device_offline")
                return
            # freeze the position at this moment; the target confirms actual start via take.ack
            self._apply(live, {"position_ms": self._position_now(st), "is_playing": False}, None, active=to)
            await self._publish(live, live.acc["queue"].get("ver") != queue_ver)
            await self.push_devices(live)
            ack_fut = asyncio.get_running_loop().create_future()
            live.take_acks[xfer] = (target, ack_fut)
            try:
                await self.send(target, {"t": "take", "xfer": xfer, "state": st, "queue": live.acc["queue"], "play": play})
                ok_started, err_msg = await asyncio.wait_for(ack_fut, TAKE_ACK_TIMEOUT_S)
            except (asyncio.TimeoutError, asyncio.CancelledError):
                await self.error(conn, mid, "take_timeout")
                return
            finally:
                live.take_acks.pop(xfer, None)
            if not ok_started:
                await self.error(conn, mid, "take_failed", err_msg or "take failed")
                return
            await self.send(conn, {"t": "transfer.done", "re": mid, "to": to, "started": True})

    async def on_take_ack(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        xfer = msg.get("xfer")
        ok = _bool(msg.get("ok", True))
        err = _str(msg.get("error"), 200, none=True, empty=True)
        pending = live.take_acks.get(xfer) if isinstance(xfer, str) else None
        if pending is None or pending[0] is not conn or pending[1].done():
            return
        pending[1].set_result((ok, err))

    async def _run_transfer(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        try:
            await self.on_transfer(conn, live, mid, msg)
        except BadMessage as e:
            await self.error(conn, mid, "bad_message", str(e))
        except Exception:  # noqa: BLE001 - one bad message never kills the broker
            log.exception("handling transfer")
            await self.error(conn, mid, "internal")
        finally:
            live.xfer_waiting = max(0, live.xfer_waiting - 1)

    async def on_yielded(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        xfer = msg.get("xfer")
        pending = live.xfers.get(xfer) if isinstance(xfer, str) else None
        if pending is None or pending[0] is not conn or pending[1].done():
            return
        y_patch: dict[str, Any] = {}
        if msg.get("position_ms") is not None:
            y_patch["position_ms"] = _int(msg["position_ms"], 0, 24 * 3600 * 1000)
            y_patch["is_playing"] = False
        if "track_id" in msg:
            tid = msg.get("track_id")
            y_patch["track_id"] = None if tid is None else _str(tid, 64)
        if msg.get("index") is not None:
            y_patch["index"] = _int(msg["index"], -1, 10000)
        y_queue = queue_body(msg["queue"]) if isinstance(msg.get("queue"), dict) else None
        if y_patch or y_queue is not None:
            self._apply(live, y_patch, y_queue)
        pending[1].set_result(True)

    # -- WebRTC signalling ------------------------------------------------------------------------------------------
    async def on_rtc(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        t = msg["t"]
        to = _str(msg.get("to"), 64)
        target = live.conns.get(to)
        sid_raw = msg.get("sid") if isinstance(msg.get("sid"), str) else None
        if target is None or to == conn.did:
            await self.error(conn, mid, "device_offline", sid=sid_raw)
            return
        sid = _str(msg.get("sid"), 64)
        now = time.monotonic()
        for k, (_, _, ts) in list(live.rtc_sessions.items()):
            if now - ts > RTC_SESSION_TTL_S:
                del live.rtc_sessions[k]
        if t == "rtc.offer":
            # Focus is served only by the account's one host, and only inside the home network.
            if to != live.acc.get("host_device_id"):
                await self.error(conn, mid, "not_host", sid=sid)
                return
            if not same_lan(conn.ip, target.ip, allow_loopback=not self.trust_proxy):
                await self.error(conn, mid, "not_same_lan", sid=sid)
                return
            if sid not in live.rtc_sessions:
                while len(live.rtc_sessions) >= MAX_RTC_SESSIONS:
                    oldest = min(live.rtc_sessions, key=lambda k: live.rtc_sessions[k][2])
                    del live.rtc_sessions[oldest]
            live.rtc_sessions[sid] = (conn.did, to, now)
        elif t == "rtc.answer":
            sess = live.rtc_sessions.get(sid)
            if sess is None or sess[0] != to or sess[1] != conn.did or conn.did != live.acc.get("host_device_id"):
                await self.error(conn, mid, "bad_session", sid=sid)
                return
        else:
            sess = live.rtc_sessions.get(sid)
            if sess is None or {conn.did, to} != {sess[0], sess[1]}:
                await self.error(conn, mid, "bad_session", sid=sid)
                return
            if t == "rtc.close":
                live.rtc_sessions.pop(sid, None)
        out = {"t": t, "from": conn.did, "sid": sid}
        if t in ("rtc.offer", "rtc.answer"):
            out["sdp"] = _str(msg.get("sdp"), 64_000)
        elif t == "rtc.ice":
            out["candidate"] = _str(msg.get("candidate", ""), 2_000, empty=True)
            if msg.get("sdp_mid") is not None:
                out["sdp_mid"] = _str(msg.get("sdp_mid"), 64, empty=True)
            if msg.get("sdp_mline_index") is not None:
                out["sdp_mline_index"] = _int(msg.get("sdp_mline_index"), 0, 64)
        else:
            out["reason"] = _str(msg.get("reason", ""), 200, empty=True)
        await self.send(target, out)

    async def on_yt_sync(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        """Relay E2E-encrypted YouTube session handoff strictly between online devices of one account."""
        to = _str(msg.get("to"), 64)
        target = live.conns.get(to)
        if target is None or to == conn.did:
            await self.error(conn, mid, "device_offline")
            return
        sid = _str(msg.get("sid"), 64)
        await self._expire_link_prompts()
        now = time.monotonic()
        for k, entry in list(live.yt_syncs.items()):
            if now - entry["ts"] > YT_SYNC_TTL_S and entry.get("link_prompt") is None:
                del live.yt_syncs[k]
        if msg["t"] == "yt.sync.req":
            if mid is None:
                raise BadMessage("yt.sync.req needs an id")
            challenge = _str(msg.get("challenge"), 128)
            raw_link_id = msg.get("link_id")
            link_id = _str(raw_link_id, 64) if raw_link_id is not None else None
            if link_id is not None:
                prompt = live.link_prompt
                now = time.monotonic()
                if prompt is None or prompt.get("phase") != "shown" or prompt.get("rid") != link_id:
                    await self.error(conn, mid, "link_stale")
                    return
                if now >= prompt["deadline"]:
                    taken = self._take_link_prompt(live, prompt, "expired")
                    await self.error(conn, mid, "link_stale")
                    await self._notify_link_ended(taken)
                    return
                if not self._conn_current(live, conn) or prompt.get("a") is not conn:
                    await self.error(conn, mid, "link_stale")
                    return
                if (not self._conn_current(live, target) or prompt.get("b") is not target or to != prompt.get("b_did")):
                    # `can_offer` only gates accepting new prompts; an already-shown offer stays pullable while
                    # B is still connected (e.g. Android copy-link -> switch to a messenger app -> paste on PC).
                    taken = self._take_link_prompt(live, prompt, "offline")
                    await self.error(conn, mid, "device_offline")
                    await self._notify_link_ended(taken)
                    return
                if prompt.get("in_flight") is not None:
                    await self.error(conn, mid, "link_busy")
                    return
                if sid in live.yt_syncs:
                    await self.error(conn, mid, "bad_session")
                    return
                if len(live.yt_syncs) >= MAX_YT_SYNCS:
                    manual = [k for k, e in live.yt_syncs.items() if e.get("link_prompt") is None]
                    if not manual:
                        await self.error(conn, mid, "link_busy")
                        return
                    oldest = min(manual, key=lambda k: live.yt_syncs[k]["ts"])
                    del live.yt_syncs[oldest]
                # One bounded save grace so a late scan/paste can finish the ACK after local network save.
                prompt["deadline"] = max(prompt["deadline"],
                                         min(prompt["deadline"] + LINK_SAVE_GRACE_S, now + LINK_SAVE_MAX_S))
                entry = {"from": conn.did, "to": to, "req_id": mid, "challenge": challenge, "ts": now,
                         "link_prompt": prompt, "link_rid": link_id}
                live.yt_syncs[sid] = entry
                prompt["in_flight"] = {"sid": sid, "req_id": mid, "challenge": challenge}
                await self.send(target, {"t": "yt.sync.req", "id": mid, "from": conn.did, "sid": sid,
                                         "challenge": challenge, "link_id": link_id})
                return
            # Manual legacy flow: never overwrite a tagged automatic relay SID.
            if sid in live.yt_syncs and live.yt_syncs[sid].get("link_prompt") is not None:
                await self.error(conn, mid, "bad_session")
                return
            if sid not in live.yt_syncs and len(live.yt_syncs) >= MAX_YT_SYNCS:
                oldest = min(live.yt_syncs, key=lambda k: live.yt_syncs[k]["ts"])
                del live.yt_syncs[oldest]
            live.yt_syncs[sid] = {"from": conn.did, "to": to, "req_id": mid, "challenge": challenge, "ts": now}
            await self.send(target, {"t": "yt.sync.req", "id": mid, "from": conn.did, "sid": sid,
                                     "challenge": challenge})
            return
        re_id = _msg_id(msg.get("re"))
        entry = live.yt_syncs.get(sid)
        if entry is None or entry["to"] != conn.did or entry["from"] != to or entry["req_id"] != re_id:
            await self.error(conn, mid, "bad_session")
            return
        prompt = entry.get("link_prompt")
        out: dict[str, Any] = {"t": "yt.sync.res", "re": re_id, "from": conn.did, "sid": sid}
        if prompt is not None:
            inflight = prompt.get("in_flight")
            valid = (live.link_prompt is prompt and prompt.get("phase") == "shown"
                     and self._conn_current(live, conn) and prompt.get("b") is conn
                     and self._conn_current(live, target) and prompt.get("a") is target and to == prompt.get("a_did")
                     and inflight is not None and inflight.get("sid") == sid and inflight.get("req_id") == re_id
                     and time.monotonic() < prompt["deadline"])
            if not valid:
                if live.yt_syncs.get(sid) is entry:
                    live.yt_syncs.pop(sid, None)
                if prompt.get("in_flight") is not None and prompt["in_flight"].get("sid") == sid:
                    prompt["in_flight"] = None
                if live.link_prompt is not prompt or time.monotonic() >= prompt["deadline"]:
                    taken = self._take_link_prompt(
                        live, prompt, "expired" if time.monotonic() >= prompt["deadline"] else "failed")
                    await self._notify_link_ended(taken)
                await self.error(conn, mid, "bad_session")
                return
            if msg.get("error"):
                live.yt_syncs.pop(sid, None)
                prompt["in_flight"] = None
                out["error"] = _str(str(msg["error"]), 64)
                target_a = prompt["a"]
                taken = self._take_link_prompt(live, prompt, "failed")
                if self._conn_current(live, target_a):
                    await self.send(target_a, out)
                await self._notify_link_ended(taken)
                return
            out["nonce"] = _str(msg.get("nonce"), 64)
            out["ct"] = _str(msg.get("ct"), 64_000)
            await self.send(prompt["a"], out)
            return
        # Manual legacy response: unchanged sealed shape.
        if msg.get("error"):
            live.yt_syncs.pop(sid, None)
            out["error"] = _str(str(msg["error"]), 64)
        else:
            out["nonce"] = _str(msg.get("nonce"), 64)
            out["ct"] = _str(msg.get("ct"), 64_000)
        await self.send(target, out)

    async def on_yt_sync_ack(self, conn: Conn, live: Live, mid, msg: dict) -> None:
        to = _str(msg.get("to"), 64)
        target = live.conns.get(to)
        sid = _str(msg.get("sid"), 64)
        ok = _bool(msg.get("ok"))
        await self._expire_link_prompts()
        entry = live.yt_syncs.get(sid)
        if entry is None or entry["from"] != conn.did or entry["to"] != to:
            await self.error(conn, mid, "bad_session")
            return
        prompt = entry.get("link_prompt")
        if prompt is not None:
            inflight = prompt.get("in_flight")
            valid = (live.link_prompt is prompt and prompt.get("phase") == "shown"
                     and self._conn_current(live, conn) and prompt.get("a") is conn
                     and target is not None and self._conn_current(live, target) and prompt.get("b") is target
                     and to == prompt.get("b_did") and inflight is not None
                     and inflight.get("sid") == sid and inflight.get("req_id") == entry.get("req_id")
                     and time.monotonic() < prompt["deadline"])
            if not valid:
                await self.error(conn, mid, "bad_session")
                return
            live.yt_syncs.pop(sid, None)
            prompt["in_flight"] = None
            ack_out: dict[str, Any] = {"t": "yt.sync.ack", "from": conn.did, "sid": sid, "ok": ok}
            if msg.get("error"):
                ack_out["error"] = _str(str(msg["error"]), 120)
            # Remove the reservation atomically before notifications; ACK reaches B before terminal link.ended.
            taken = self._take_link_prompt(live, prompt, "completed" if ok else "failed")
            if self._conn_current(live, target):
                await self.send(target, ack_out)
            await self._notify_link_ended(taken)
            return
        live.yt_syncs.pop(sid, None)
        if target is None or to == conn.did:
            await self.error(conn, mid, "device_offline")
            return
        out: dict[str, Any] = {"t": "yt.sync.ack", "from": conn.did, "sid": sid, "ok": ok}
        if msg.get("error"):
            out["error"] = _str(str(msg["error"]), 120)
        await self.send(target, out)

    # -- housekeeping -----------------------------------------------------------------------------------------------
    async def housekeeping(self) -> None:
        tick = 0
        while True:
            await asyncio.sleep(FLUSH_EVERY_S)
            tick += 1
            try:
                await self._flush_store()
            except Exception:  # noqa: BLE001
                log.exception("flush")
            try:
                await self._expire_link_prompts()
            except Exception:  # noqa: BLE001
                log.exception("link expiry")
            if tick % 30 == 0:  # every minute
                now = time.monotonic()
                for code in [c for c, entry in self.pair_codes.items() if entry["expires"] < now]:
                    del self.pair_codes[code]
                for ch in [k for k, (_, _, _, exp) in self.auth_challenges.items() if exp < now]:
                    del self.auth_challenges[ch]
                self.rl.sweep()
                conns = sum(len(l.conns) for l in self.live.values())
                log.info("stats: %d connections, %d accounts live, %d loaded, %.1f msg/s, rss %s MB",
                         conns, len(self.live), self.store.loaded, self.msgs / 60.0, _rss_mb())
                self.msgs = 0


def _rss_mb() -> str:
    try:
        with open("/proc/self/status", encoding="ascii") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    return f"{int(line.split()[1]) / 1024:.1f}"
    except OSError:
        pass
    return "?"


def process_request(connection: ServerConnection, request):
    if request.path == "/healthz":
        return connection.respond(HTTPStatus.OK, "ok\n")
    if request.path != "/v1/ws":
        return connection.respond(HTTPStatus.NOT_FOUND, "not found\n")
    return None


async def run(host: str, port: int, data_dir: Path, trust_proxy: bool, ready: asyncio.Future | None = None,
              stop: asyncio.Event | None = None, google_audiences: set[str] | None = None,
              google_keys: GoogleKeys | None = None) -> None:
    broker = Broker(data_dir, trust_proxy, google_audiences, google_keys)
    stop = stop or asyncio.Event()
    async with serve(broker.handler, host, port, process_request=process_request, max_size=MAX_MSG,
                     max_queue=16, compression=None, ping_interval=30, ping_timeout=30, close_timeout=3) as server:
        hk = asyncio.create_task(broker.housekeeping())
        if ready is not None and not ready.done():
            ready.set_result((broker, server))
        log.info("xMusic Connect broker on %s:%d, data in %s, Google clients: %d", host, port, data_dir,
                 len(broker.audiences))
        try:
            await stop.wait()
        finally:
            hk.cancel()
            try:
                await hk
            except asyncio.CancelledError:
                pass
            await broker._flush_store()
            log.info("stopped, state saved")
