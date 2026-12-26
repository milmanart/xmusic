"""Regression tests for Wave 1 + Wave 2 security & reliability fixes."""
import asyncio
import json
import threading
import time
import urllib.request
from types import SimpleNamespace

import numpy as np

from connect_server import server as S
from connect_server.store import Store
from test_connect_server import PC, PHONE, TEST_AUD_PC, make_id_token, run
from xmusic.audio.bytestore import ByteStore, PAGE_BYTES, RangeFetcher
from xmusic.audio.track_audio import RenderPlan, SR, TrackAudio
from xmusic.connect.host import (
    Frame,
    GpuHost,
    KIND_SRC_DATA,
    KIND_SRC_INIT,
    MAX_JOB_SOURCE_BYTES,
    OffloadJob,
)
from xmusic.integration import UNINSTALL_CMD
from xmusic.netspeed import NET
from xmusic.render import RenderScheduler
from xmusic.track import Track


# -- Broker Wave 1 + Wave 2 regressions -------------------------------------------------------------------------------
def test_disconnect_during_pending_transfer_cleans_up_without_crash(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE)
        await phone.hello(PHONE)
        await pc.req("state.put", base_rev=0, patch={"track_id": "t1", "is_playing": True})
        await phone.expect("state")

        xfer_task = asyncio.create_task(pc.req("transfer", to=phone.device_id, play=True))
        await pc.expect("yield")
        await pc.close()
        await phone.close()
        await asyncio.sleep(0.15)
        assert not env.broker.live
        assert env.broker.store.loaded == 0
        if not xfer_task.done():
            xfer_task.cancel()
            try:
                await xfer_task
            except (asyncio.CancelledError, Exception):
                pass

    run(tmp_path, body)


def test_account_delete_flushes_index_before_ok(tmp_path):
    async def body(env):
        pc = await env.sign_in_google(sub="del-sub-1")
        await pc.hello(PC)
        assert await env.broker._flush_store() is True
        aid = pc.account_id
        assert (tmp_path / "accounts" / f"{aid}.json").is_file()
        tok_hashes = list(env.broker.store.index["tokens"].keys())
        assert len(tok_hashes) == 1
        ch = (await pc.req("auth.challenge", op="delete"))["challenge"]
        fresh = make_id_token(sub="del-sub-1", aud=TEST_AUD_PC, iat=time.time(), nonce=ch)
        r = await pc.req("account.delete", id_token=fresh, challenge=ch, confirm=True)
        assert r["t"] == "ok"

        reloaded = Store(tmp_path)
        assert reloaded.account_id_by_google("del-sub-1") is None
        assert reloaded.device_by_token(tok_hashes[0]) is None
        assert list((tmp_path / "accounts").glob("*.json")) == []

    run(tmp_path, body)


def test_account_delete_reports_storage_error_when_flush_fails(tmp_path, monkeypatch):
    from connect_server import store as store_mod

    async def body(env):
        pc = await env.sign_in_google(sub="del-sub-fail")
        await pc.hello(PC)
        real_write = store_mod._write_text

        def fail_index(path, text):
            if path.name == "index.json":
                raise OSError("disk full")
            real_write(path, text)

        monkeypatch.setattr(store_mod, "_write_text", fail_index)
        ch = (await pc.req("auth.challenge", op="delete"))["challenge"]
        fresh = make_id_token(sub="del-sub-fail", aud=TEST_AUD_PC, iat=time.time(), nonce=ch)
        r = await pc.req("account.delete", id_token=fresh, challenge=ch, confirm=True)
        assert r["t"] == "error" and r["code"] == "storage_error"

    run(tmp_path, body)


def test_stale_index_snapshot_cannot_overwrite_newer_index_gen(tmp_path):
    st = Store(tmp_path)
    st.create_account("sub-1", {"name": "A"})
    stale_batch = st.prepare_flush()
    acc2 = st.create_account("sub-2", {"name": "B"})
    fresh_batch = st.prepare_flush()

    st.write_prepared(fresh_batch)
    st.write_prepared(stale_batch)
    reloaded = Store(tmp_path)
    assert reloaded.account_id_by_google("sub-2") == acc2["id"]


def test_history_keeps_old_title_when_queue_replaced(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        await pc.req("state.put", base_rev=0,
                     patch={"track_id": "t1", "is_playing": True},
                     queue={"context": "p1", "items": [{"video_id": "t1", "title": "First Song"}]})
        await pc.req("state.put", base_rev=1,
                     patch={"track_id": "t2", "is_playing": True},
                     queue={"context": "p2", "items": [{"video_id": "t2", "title": "Second Song"}]})
        h = await pc.req("history.get", limit=10)
        assert len(h["items"]) == 1
        assert h["items"][0]["track_id"] == "t1"
        assert h["items"][0]["title"] == "First Song"

    run(tmp_path, body)


def test_pair_miss_rate_limits_same_ip_after_threshold(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        live_code = (await pc.req("pair.create"))["code"]

        guesser = await env.client()
        for i in range(S.PAIR_MISSES):
            resp = await guesser.req("auth.pair", code=f"dead{i:02d}", device=PHONE)
            assert resp["code"] == "bad_code"
        blocked = await guesser.req("auth.pair", code=live_code, device=PHONE)
        assert blocked["code"] == "rate_limited"

    run(tmp_path, body)


def test_transfer_rejects_third_concurrent_request_with_transfer_busy(tmp_path, monkeypatch):
    monkeypatch.setattr(S, "YIELD_TIMEOUT_S", 2.0)

    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE)
        await phone.hello(PHONE)
        await pc.req("state.put", base_rev=0, patch={"track_id": "t1", "is_playing": True})
        await phone.expect("state")

        t1 = asyncio.create_task(pc.req("transfer", to=phone.device_id, play=True))
        await pc.expect("yield")
        t2 = asyncio.create_task(pc.req("transfer", to=phone.device_id, play=True))
        await asyncio.sleep(0.05)
        r3 = await pc.req("transfer", to=phone.device_id, play=True)
        assert r3["t"] == "error" and r3["code"] == "transfer_busy"

        for t in (t1, t2):
            if not t.done():
                t.cancel()
                try:
                    await t
                except (asyncio.CancelledError, Exception):
                    pass

    run(tmp_path, body)


def test_rtc_signalling_requires_matching_offer_session_and_participants(tmp_path):
    async def body(env):
        pc = await env.sign_in_google(device={**PC, "name": "PC"})
        await pc.hello({**PC, "name": "PC"}, gpu_host=True)
        phone = await env.sign_in_google(device=PHONE)
        await phone.hello(PHONE)
        tablet = await env.sign_in_google(device={**PHONE, "name": "Tablet"})
        await tablet.hello({**PHONE, "name": "Tablet"})

        # Answer / ICE without an offer session must be rejected.
        bad_ans = await pc.req("rtc.answer", to=phone.device_id, sid="s_missing", sdp="v=0")
        assert bad_ans["code"] == "bad_session"
        bad_ice = await tablet.req("rtc.ice", to=pc.device_id, sid="s_missing", candidate="candidate:1 1 udp 1 192.168.1.5 5000 typ host")
        assert bad_ice["code"] == "bad_session"

        # Valid offer registers (phone, pc) for s_1; tablet cannot inject ICE into s_1.
        await phone.send(t="rtc.offer", to=pc.device_id, sid="s_1", sdp="v=0 offer")
        await pc.expect("rtc.offer")
        spoof_ice = await tablet.req("rtc.ice", to=pc.device_id, sid="s_1", candidate="candidate:1 1 udp 1 192.168.1.9 5000 typ host")
        assert spoof_ice["code"] == "bad_session"
        await pc.send(t="rtc.answer", to=phone.device_id, sid="s_1", sdp="v=0 ans")
        assert (await phone.expect("rtc.answer"))["sid"] == "s_1"

    run(tmp_path, body)


def test_proto2_pair_decline_take_fail_last_action_tombstone_and_signed_config(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        code = (await pc.req("pair.create"))["code"]

        guest = await env.client()
        pair_task = asyncio.create_task(guest.req("auth.pair", code=code, device=PHONE))
        confirm = await pc.expect("pair.confirm")
        r_deny = await pc.req("pair.approve", req_id=confirm["req_id"], approve=False)
        assert r_deny["t"] == "ok"
        res = await pair_task
        assert res["t"] == "error" and res["code"] == "pair_declined"

        phone = await env.sign_in_google(device=PHONE)
        await phone.hello(PHONE)
        await pc.req("state.put", base_rev=0, patch={"track_id": "t1", "is_playing": True})
        st0 = await phone.expect("state")
        await pc.expect("state")
        t_pc = st0["state"]["last_action_ts"]

        # Stale offline action_ts cannot override active PC even with force_last_action=True.
        r_old = await phone.req("state.put", base_rev=1, patch={"track_id": "t_old"}, action_ts=t_pc - 1000,
                                force_last_action=True)
        assert r_old["t"] == "error" and r_old["code"] == "not_active"
        assert r_old["state"]["track_id"] == "t1"
        assert r_old["state"]["last_action_ts"] == t_pc

        r_force = await phone.req("state.put", base_rev=1, patch={"track_id": "t_forced"},
                                  action_ts=t_pc + 2000, force_last_action=True)
        assert r_force["rev"] == 2
        st_after_force = await pc.expect("state")
        assert st_after_force["state"]["track_id"] == "t_forced"
        assert st_after_force["state"]["last_action_ts"] >= t_pc + 2000

        # Transfer aborts with take_failed when destination sends take.ack ok=False.
        # Now phone is active, so transfer from phone -> pc and have pc send take.ack ok=False.
        xfer = asyncio.create_task(phone.req("transfer", to=pc.device_id, play=True))
        y = await phone.expect("yield")
        await phone.send(t="yielded", xfer=y["xfer"], position_ms=1234)
        take = await pc.expect("take")
        await pc.send(t="take.ack", xfer=take["xfer"], ok=False, error="decode_error")
        xres = await xfer
        assert xres["t"] == "error" and xres["code"] == "take_failed"

    run(tmp_path, body)

    # Signed config.get verification and deleted.json tombstone replay.
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    from cryptography.hazmat.primitives import serialization
    from xmusic.connect import client as cc_mod

    priv = Ed25519PrivateKey.generate()
    pub_hex = priv.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()
    payload = {"ver": 7, "expires_ts": int((time.time() + 3600) * 1000), "rogue_key": "ignored"}
    body_bytes = json.dumps(payload, separators=(",", ":"), sort_keys=True).encode("utf-8")
    sig_hex = priv.sign(b"xmusic-config-v1\n" + body_bytes).hex()
    parsed = cc_mod.verify_signed_config(body_bytes.decode("utf-8"), sig_hex, pub_hex=pub_hex)
    assert parsed == {"ver": 7, "params": {}}
    assert cc_mod.verify_signed_config(body_bytes.decode("utf-8"), "00" * 64, pub_hex=pub_hex) is None
    assert cc_mod.verify_signed_config(body_bytes.decode("utf-8"), sig_hex, pub_hex=pub_hex, now_s=time.time() + 7200) is None

    st = Store(tmp_path / "tomb")
    acc = st.create_account("sub-tomb", {"name": "PC"})
    st.add_device(acc, {"name": "PC"})
    aid = acc["id"]
    tok_hash = list(st.index["tokens"].keys())[0]
    st.write_prepared(st.prepare_flush())
    assert (tmp_path / "tomb" / "accounts" / f"{aid}.json").is_file()
    # Mark deleted and simulate crash before account file unlink completes.
    st.delete_account(acc)
    (tmp_path / "tomb" / "accounts" / f"{aid}.json").write_text(json.dumps(acc), encoding="utf-8")
    st.index["tokens"][tok_hash] = aid
    (tmp_path / "tomb" / "index.json").write_text(json.dumps(st.index), encoding="utf-8")
    replayed = Store(tmp_path / "tomb")
    assert replayed.account_id_by_google("sub-tomb") is None
    assert not (tmp_path / "tomb" / "accounts" / f"{aid}.json").exists()


def test_store_rebuilds_missing_index_from_existing_accounts(tmp_path):
    accounts = tmp_path / "accounts"
    accounts.mkdir()
    acc = {"v": 2, "id": "a_9", "google_sub": "sub-9",
           "devices": {"d_9": {"token": "th-9", "name": "PC", "platform": "windows"}},
           "state": {}, "queue": {"ver": 0, "items": []}, "history": []}
    (accounts / "a_9.json").write_text(json.dumps(acc), encoding="utf-8")

    st = Store(tmp_path)
    assert st.account_id_by_google("sub-9") == "a_9"
    assert st.device_by_token("th-9") == ("a_9", "d_9")
    assert st._index_dirty is True


# -- Windows desktop Wave 1 + Wave 2 regressions ----------------------------------------------------------------------
def test_render_keeps_next_prerender_and_discards_stale_role_gen(monkeypatch):
    settings = SimpleNamespace(
        preset={"overlap": 1, "denoise": False},
        device="cpu",
        low_load=False,
        connect_gpu_host=True,
    )
    sched = RenderScheduler(settings, lambda: 25 * SR)
    sched.set_enabled(True)

    plan_cur = RenderPlan(chunk=261120, n_fft=6144, overlap=1)
    cur = TrackAudio(Track("cur", "Cur", duration=30.0), plan_cur, est_seconds=30.0)
    cur.decoded = 30 * SR
    cur.complete = True
    cur.plan.ensure(cur.n_segments)
    for k in range(cur.n_segments):
        cur.plan.ready[k] = True

    plan_nxt = RenderPlan(chunk=261120, n_fft=6144, overlap=1)
    nxt = TrackAudio(Track("nxt", "Next", duration=30.0), plan_nxt, est_seconds=30.0)
    nxt.decoded = 10 * SR
    nxt.complete = True
    nxt._pcm_ranges = [[0, nxt.decoded]]
    nxt.plan.ensure(nxt.n_segments)

    class FakeSep:
        device_label = "Fake"
        precision = "FP32"
        gpu_name = "FakeGPU"
        last_ms = 5.0

        def separate(self, x, denoise=None):
            return np.zeros((2, x.shape[1]), dtype=np.float32)

        def close(self):
            pass

    monkeypatch.setattr(sched, "_separator", lambda: FakeSep())
    sched.set_tracks(cur, nxt)
    sched.start()
    try:
        deadline = time.monotonic() + 3.0
        while not nxt.plan.ready[0] and time.monotonic() < deadline:
            time.sleep(0.02)
        assert bool(nxt.plan.ready[0]) is True
        assert 0 in nxt.inst

        # Becoming a remote disables _pick() while keeping separate_external working.
        sched.set_local_active(False)
        nxt.plan.ready[1] = False
        time.sleep(0.15)
        y, info = sched.separate_external(np.zeros((2, plan_cur.chunk), dtype=np.float32))
        assert y.shape[1] == plan_cur.chunk
        assert info["device"] == "Fake FP32"
        assert bool(nxt.plan.ready[1]) is False
    finally:
        sched.stop()


def test_range_fetcher_records_speed_on_normal_206_completion(monkeypatch):
    payload = b"a" * 100

    class FakeResp:
        status = 206
        headers = {"Content-Range": "bytes 0-99/100"}

        def __init__(self):
            self._pos = 0

        def read(self, n):
            if self._pos >= len(payload):
                return b""
            chunk = payload[self._pos : self._pos + n]
            self._pos += len(chunk)
            return chunk

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    recorded = []
    monkeypatch.setattr(urllib.request, "urlopen", lambda req, timeout=20: FakeResp())
    monkeypatch.setattr(NET, "record", lambda b, s: recorded.append((b, s)))

    store = ByteStore()
    fetcher = RangeFetcher(store, "https://example.com/audio.webm", {})
    fetcher.start()
    try:
        deadline = time.monotonic() + 3.0
        while not store.complete and time.monotonic() < deadline:
            time.sleep(0.01)
        assert store.complete
        time.sleep(0.05)
        assert len(recorded) == 1
        assert recorded[0][0] == 100
    finally:
        fetcher.stop()


def test_host_job_enforces_sparse_page_quotas_and_rejects_future_epoch():
    async def run_check():
        class FakePeer:
            def __init__(self):
                self.jobs = {}
                self.peer_id = "d_phone"
                self.sid = "s_1"
                self._closed = False
                self._early = {}
                self._early_bytes = 0
                self._early_since = {}
                self.sent = []

            async def send_ctrl(self, obj):
                self.sent.append(obj)

        peer = FakePeer()
        job = OffloadJob(
            {"job": 1, "epoch": 1, "sr": 48000, "duration_samples": 48000 * 10, "from": 0, "until": 48000 * 5},
            lambda x: (x, {}),
            peer,
        )
        # Future epoch and negative offset rejected.
        job.feed_frame(Frame(KIND_SRC_DATA, 0, 1, 2, 100, 0, b"abc"))
        job.feed_frame(Frame(KIND_SRC_DATA, 0, 1, 1, -1, 0, b"abc"))
        assert job.store.bytes_loaded == 0

        # Sparse 1-byte writes spaced PAGE_BYTES apart cannot allocate more than MAX_JOB_SOURCE_BYTES in pages.
        max_pages = MAX_JOB_SOURCE_BYTES // PAGE_BYTES
        for idx in range(max_pages + 50):
            job.feed_frame(Frame(KIND_SRC_DATA, 0, 1, 1, idx * PAGE_BYTES + 1, idx, b"x"))
        assert job.store.allocated_bytes <= MAX_JOB_SOURCE_BYTES

        # Non-sequential init frame within 32 KiB limit does not exceed MAX_INIT_BYTES.
        job.feed_frame(Frame(KIND_SRC_INIT, 0, 1, 1, 1, 0, b"z" * 1024))
        assert job.store.allocated_bytes <= MAX_JOB_SOURCE_BYTES
        job.close()

    asyncio.run(run_check())


def test_gpu_host_rejects_ice_and_close_from_other_peer():
    class FakeConnect:
        def send_rtc(self, *a, **kw):
            pass

    class FakePc:
        def __init__(self):
            self.candidates = []

        async def addIceCandidate(self, cand):
            self.candidates.append(cand)

        async def close(self):
            pass

    class FakePeerObj:
        def __init__(self):
            self.peer_id = "d_legit"
            self.pc = FakePc()
            self.closed = False

        async def close(self):
            self.closed = True

    async def body():
        gh = GpuHost(SimpleNamespace(preset={"overlap": 2}), None, FakeConnect(), separator_fn=lambda x: (x, {}))
        p = FakePeerObj()
        gh._peers["s_1"] = p
        await gh._on_signal({"t": "rtc.ice", "from": "d_other", "sid": "s_1",
                             "candidate": "candidate:1 1 udp 1 192.168.1.5 5000 typ host"})
        assert p.pc.candidates == []
        await gh._on_signal({"t": "rtc.close", "from": "d_other", "sid": "s_1"})
        assert "s_1" in gh._peers and not p.closed
        await gh._on_signal({"t": "rtc.close", "from": "d_legit", "sid": "s_1"})
        assert "s_1" not in gh._peers and p.closed

    asyncio.run(body())


def test_uninstall_cmd_only_removes_owned_entries():
    assert 'rmdir /s /q "%~dp0"' not in UNINSTALL_CMD
    assert 'rmdir /q "%~dp0"' in UNINSTALL_CMD


# -- Wave 3 regressions ---------------------------------------------------------------------------------------------
def test_google_rejects_bool_or_missing_iat_and_enforces_jwks_cooldown():
    import pytest
    from connect_server.google import GoogleKeys, TokenError, verify_id_token

    now = time.time()
    # Bool exp/iat or missing iat rejected.
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import padding
    from test_connect_server import _JWKS, _KID, _PRIV_KEY, _b64u

    def make_custom_jwt(claims: dict) -> str:
        hdr = {"alg": "RS256", "kid": _KID, "typ": "JWT"}
        si = f"{_b64u(json.dumps(hdr).encode())}.{_b64u(json.dumps(claims).encode())}"
        sig = _PRIV_KEY.sign(si.encode("ascii"), padding.PKCS1v15(), hashes.SHA256())
        return f"{si}.{_b64u(sig)}"

    keys = GoogleKeys(fetch=lambda: (_JWKS, 3600.0))
    for bad_claims in (
        {"iss": "https://accounts.google.com", "aud": TEST_AUD_PC, "sub": "s", "exp": True, "iat": now},
        {"iss": "https://accounts.google.com", "aud": TEST_AUD_PC, "sub": "s", "exp": now + 60, "iat": False},
        {"iss": "https://accounts.google.com", "aud": TEST_AUD_PC, "sub": "s", "exp": now + 60},
    ):
        with pytest.raises(TokenError):
            verify_id_token(make_custom_jwt(bad_claims), {TEST_AUD_PC}, keys, now=now)

    calls = 0

    def failing_fetch():
        nonlocal calls
        calls += 1
        raise OSError("network down")

    flaky_keys = GoogleKeys(fetch=failing_fetch)
    with pytest.raises(TokenError):
        flaky_keys.get(_KID)
    with pytest.raises(TokenError):
        flaky_keys.get(_KID)
    assert calls == 1  # second call hits cooldown


def test_store_quarantines_bad_nested_schema_but_not_oserror(tmp_path, monkeypatch):
    from pathlib import Path

    st = Store(tmp_path)
    acc = st.create_account("sub-schema", {"name": "A"})
    st.flush()
    acc_file = tmp_path / "accounts" / f"{acc['id']}.json"

    # Transient OSError during load must not move the file to quarantine.
    real_read_text = Path.read_text

    def fail_once(self, *a, **kw):
        if self == acc_file:
            raise OSError("busy")
        return real_read_text(self, *a, **kw)

    st._accounts.pop(acc["id"], None)
    monkeypatch.setattr(Path, "read_text", fail_once)
    assert st.load(acc["id"]) is None
    assert acc_file.is_file()
    assert not list((tmp_path / "accounts").glob("*.corrupt-*"))

    monkeypatch.setattr(Path, "read_text", real_read_text)
    acc_file.write_text(json.dumps({"id": acc["id"], "devices": ["bad"]}), encoding="utf-8")
    assert st.load(acc["id"]) is None
    assert list((tmp_path / "accounts").glob("*.corrupt-*"))


def test_broker_preauth_utf8_revoke_freezes_active_cmd_bool_and_config_limit(tmp_path):
    from websockets.asyncio.client import connect as ws_connect

    async def body(env):
        # Multibyte UTF-8 exceeding PREAUTH_MSG bytes even if len(str) < PREAUTH_MSG
        async with ws_connect(env.url, proxy=None) as raw_ws:
            await raw_ws.send("я" * 9000)
            await asyncio.sleep(0.1)
            try:
                await asyncio.wait_for(raw_ws.recv(), timeout=1.0)
            except Exception:
                pass
            assert raw_ws.state.name in ("CLOSED", "CLOSING")

        pc = await env.sign_in_google(sub="rev-sub")
        await pc.hello(PC)
        phone = await env.sign_in_google(sub="rev-sub", device=PHONE)
        await phone.hello(PHONE)
        await pc.req("state.put", base_rev=0, patch={"track_id": "t1", "is_playing": True, "position_ms": 1000})
        await phone.expect("state")

        # config limit
        cfg_file = tmp_path / "config.json"
        sig_file = tmp_path / "config.json.sig"
        cfg_file.write_text("x" * (S.MAX_CONFIG_BYTES + 10), encoding="utf-8")
        sig_file.write_text("deadbeef", encoding="utf-8")
        assert env.broker._config() is None

        # non-bool ok in cmd.result rejected (pc is active device, so phone sends cmd to pc)
        await phone.send(t="cmd", id=777, action="play", args={})
        got_cmd = await pc.expect("cmd")
        await pc.send(t="cmd.result", re=got_cmd["id"], to=phone.device_id, ok="not-a-bool")
        bad = await pc.expect("error")
        assert bad["code"] == "bad_message"

        # revoking active device freezes playback before sending ok
        r = await phone.req("device.revoke", device_id=pc.device_id)
        assert r["t"] == "ok"
        st_push = await phone.expect("state")
        assert st_push["state"]["active_device_id"] is None
        assert st_push["state"]["is_playing"] is False

    run(tmp_path, body)


def test_app_local_ui_exact_path():
    from xmusic.app import _is_local_ui_url

    assert _is_local_ui_url("http://127.0.0.1:8000/index.html")
    assert not _is_local_ui_url("http://127.0.0.1:8000/evil/index.html")


def test_updater_manifest_validation_symlink_duplicates_and_read_limit(tmp_path):
    import hashlib
    import io
    import zipfile
    import pytest
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    from xmusic import updater

    key = Ed25519PrivateKey.generate()
    pub = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()

    for bad_man in (
        {"version": "../evil", "file": "x.zip", "size": 10, "sha256": "a" * 64},
        {"version": "1.0.0", "file": "../x.zip", "size": 10, "sha256": "a" * 64},
        {"version": "1.0.0", "file": "x.txt", "size": 10, "sha256": "a" * 64},
        {"version": "1.0.0", "file": "x.zip", "size": True, "sha256": "a" * 64},
    ):
        raw = json.dumps(bad_man).encode()
        with pytest.raises(ValueError):
            updater.validate_manifest(updater.verify_manifest(raw, key.sign(raw).hex(), pub))

    # Zip symlink & case-insensitive duplicate rejected
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        zi = zipfile.ZipInfo("xmusic/link")
        zi.external_attr = 0o120777 << 16
        z.writestr(zi, "target")
    data = buf.getvalue()
    with pytest.raises(RuntimeError):
        updater.verify_and_extract(data, {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()}, tmp_path / "d1")

    buf2 = io.BytesIO()
    with zipfile.ZipFile(buf2, "w") as z:
        z.writestr("xmusic/Foo.py", "1")
        z.writestr("xmusic/foo.py", "2")
    data2 = buf2.getvalue()
    with pytest.raises(RuntimeError):
        updater.verify_and_extract(data2, {"size": len(data2), "sha256": hashlib.sha256(data2).hexdigest()}, tmp_path / "d2")

    (tmp_path / "big.bin").write_bytes(b"0" * 100)
    with pytest.raises(RuntimeError):
        updater._read(str(tmp_path), "big.bin", max_bytes=50)


def test_release_invalid_apk_does_not_hit_network(tmp_path, monkeypatch):
    import os
    import zipfile
    import pytest
    from test_review_release import Run, wire_key
    import release

    wire_key(tmp_path, monkeypatch)
    monkeypatch.setattr(release.subprocess, "run", Run(tests=0, git_time="100"))
    apk = tmp_path / "xMusic-0.1.2.apk"
    with zipfile.ZipFile(apk, "w") as z:
        z.writestr("AndroidManifest.xml", "m")
    os.utime(apk, (2_000_000_000, 2_000_000_000))
    info = {"package": release.PACKAGE, "versionCode": 3, "versionName": "0.1.2", "minSdk": 26, "debuggable": False}
    monkeypatch.setattr(release, "inspect_apk", lambda p: (dict(info), ["00" * 32], False, "release"))
    monkeypatch.setattr(release, "focus_pack_problems", lambda a: pytest.fail("must not inspect/download pack on untrusted APK"))
    assert release.main(["android", "--apk", str(apk)]) == 1


def test_launcher_rejects_traversal_version(tmp_path, monkeypatch):
    import importlib.util
    from pathlib import Path

    spec = importlib.util.spec_from_file_location("launcher_mod", Path("tools/launcher.pyw").resolve())
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)

    monkeypatch.setattr(mod, "ROOT", tmp_path)
    monkeypatch.setattr(mod, "CUR", tmp_path / "current.json")
    (tmp_path / "versions" / "1.2.3" / "xmusic").mkdir(parents=True)
    (tmp_path / "versions" / "1.2.3" / "xmusic" / "__init__.py").write_text("", encoding="utf-8")
    (tmp_path / "current.json").write_text(json.dumps({"version": "../evil"}), encoding="utf-8")
    assert mod.pick() == "1.2.3"
    assert json.loads((tmp_path / "current.json").read_text())["version"] == "1.2.3"


def test_eq_latency_and_off_callback_mixer_ring():
    from xmusic.audio.engine import DualTrackAudioEngine
    from xmusic.audio.eq import Equalizer

    eq = Equalizer(SR, taps=4096)
    assert eq.latency_seconds() == 0.0
    eq.set_gains([6, 0, 0, 0, 0, 0, 0, 0, 0, 0])
    eq.process(np.ones((512, 2), dtype=np.float32) * 0.1)
    assert abs(eq.latency_seconds() - (4095 / (2.0 * SR))) < 1e-9

    eng = DualTrackAudioEngine()
    eng.eq.set_gains([3, 0, 0, 0, 0, 0, 0, 0, 0, 0])
    ta = TrackAudio(Track("mix", "mix", duration=5.0), RenderPlan(1024 * 255, 5120, 2))
    ta.append(np.full((SR * 2, 2), 1000, dtype=np.int16))
    ta.finish()
    eng.load(ta)

    # Produce 1 block into ring manually via _fill + eq.process (what _mix_loop runs off-callback)
    block = np.zeros((512, 2), dtype=np.float32)
    with eng._lock:
        eng._fill(block, 512)
    filtered = eng.eq.process(block)
    eng._ring.write(filtered)

    eng._stream = SimpleNamespace(latency=0.05)
    assert eng.output_latency() > 0.05 + (4095 / (2.0 * SR))

    # _callback must succeed even while _lock is held by another caller (completely lock-free!).
    out = np.empty((1024, 2), dtype=np.float32)
    status = SimpleNamespace(output_underflow=False)
    with eng._lock:
        eng._callback(out, 1024, None, status)
    assert np.allclose(out[:512], filtered)
    assert np.all(out[512:] == 0.0)


def test_range_fetcher_http_403_refresh_and_active_time(monkeypatch):
    import io
    import urllib.error
    import urllib.request
    from xmusic.audio.decoder import StreamInfo

    recorded = []
    monkeypatch.setattr(NET, "record", lambda b, s: recorded.append((b, s)))

    class _FakeResp(io.BytesIO):
        def __init__(self, body: bytes, status: int = 200, cr: str = "") -> None:
            super().__init__(body)
            self.status = status
            self.headers = {"Content-Length": str(len(body)), **({"Content-Range": cr} if cr else {})}

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    calls = []

    def fake_urlopen(req, timeout=20):
        calls.append(req.full_url)
        if "expired" in req.full_url:
            raise urllib.error.HTTPError(req.full_url, 403, "Forbidden", {}, None)
        return _FakeResp(b"abcd", status=200)

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)

    store1 = ByteStore(4)
    rf1 = RangeFetcher(
        store1,
        "https://example.test/expired",
        refresh_url=lambda: StreamInfo(url="https://example.test/fresh", format_id="251", size=4),
        format_id="251",
    )
    rf1._run()
    assert store1.error is None
    assert store1.read(0, 4) == b"abcd"
    assert calls == ["https://example.test/expired", "https://example.test/fresh"]
    assert recorded and recorded[0][0] == 4

    # Format change notifies store cleanly instead of stitching mismatched bytes.
    store2 = ByteStore(4)
    rf2 = RangeFetcher(
        store2,
        "https://example.test/expired",
        refresh_url=lambda: StreamInfo(url="https://example.test/other", format_id="140", size=4),
        format_id="251",
    )
    rf2._run()
    assert store2.error == "stream_changed"
    assert store2.stream_changed_to is not None and store2.stream_changed_to.format_id == "140"


def test_track_audio_memory_bytes_includes_bytestore_and_pages():
    ta = TrackAudio(Track("mem", "mem", duration=10.0), RenderPlan(1024 * 255, 5120, 2))
    store = ByteStore(PAGE_BYTES)
    store.write(0, b"z" * 1024)
    ta._byte_store_ref = store
    ta.append(np.ones((1000, 2), dtype=np.int16))
    assert ta.memory_bytes() >= ta.orig_bytes() + PAGE_BYTES


def test_same_song_key_merges_audio_and_video_uploads_but_not_live_versions():
    audio = Track("a1", "MAGIC", ["Ado"])
    video = Track("v1", "MAGIC (Official Video)", ["Ado", "Someone"])
    clip = Track("v2", "  magic [MV] ", ["ADO"])
    live = Track("l1", "MAGIC (Live)", ["Ado"])
    other = Track("o1", "MAGIC", ["Other Artist"])
    assert audio.same_song_key == video.same_song_key == clip.same_song_key
    assert live.same_song_key != audio.same_song_key
    assert other.same_song_key != audio.same_song_key


def test_radio_does_not_queue_the_clip_of_a_song_that_is_already_queued():
    import threading

    from xmusic import player as P

    queue = [Track("seed", "Seed", ["A"]), Track("a1", "MAGIC", ["Ado"])]
    more = [Track("v1", "MAGIC (Official Video)", ["Ado"]), Track("n1", "New", ["B"]),
            Track("n2", "New", ["B"]), Track("a1", "MAGIC", ["Ado"])]
    p = SimpleNamespace(queue=queue, index=0, queue_ver=0, _lock=threading.RLock(), _radio_for=None, _radio_gen=0,
                        provider=SimpleNamespace(radio=lambda seed: more), settings=None,
                        current_track=lambda: queue[0], _schedule_prefetch=lambda: None,
                        _publish_connect=lambda include_queue=False: None)

    class Inline:
        def __init__(self, target, **kw):
            self.target = target

        def start(self):
            self.target()

    real = P.threading.Thread
    P.threading.Thread = Inline
    try:
        P.Player._maybe_extend_radio(p)
    finally:
        P.threading.Thread = real
    assert [t.video_id for t in queue] == ["seed", "a1", "n1"]


def test_counterpart_dedupe_across_tracks_radio_and_mixes():
    from xmusic import player as P
    from xmusic.providers.ytmusic import YTMusicProvider
    from xmusic.track import dedupe_tracks

    audio_track = Track.from_ytm({
        "videoId": "hana_aud",
        "title": "花になって - Be a flower",
        "artists": [{"name": "Ryokuoushoku Shakai", "id": "UC_official"}],
        "counterpart": {
            "videoId": "hana_mv",
            "title": "花になって - Be a flower",
            "artists": [{"name": "Ryokuousyoku Shakai", "id": "UC_channel"}],
        },
    })
    assert audio_track is not None
    assert audio_track.counterpart_id == "hana_mv"
    # Wire dict and Track equality stay unaffected by transient counterpart tracking.
    assert "counterpartId" not in audio_track.to_dict()
    assert "counterpart_id" not in audio_track.to_dict()
    assert audio_track == Track("hana_aud", "花になって - Be a flower", ["Ryokuoushoku Shakai"],
                             artist_ids=["UC_official"])

    mv_track = Track("hana_mv", "花になって - Be a flower", ["Ryokuousyoku Shakai"])
    assert [t.video_id for t in dedupe_tracks([audio_track, mv_track])] == ["hana_aud"]
    assert [t.video_id for t in dedupe_tracks([mv_track, audio_track])] == ["hana_mv"]
    assert dedupe_tracks([audio_track], exclude_ids=("hana_mv",)) == []

    # YTMusicProvider.radio and RD* mixes deduplicate counterparts and seeds.
    watch_payload = {
        "tracks": [
            {"videoId": "seed_mv", "title": "Seed", "artists": [{"name": "Artist", "id": "UC1"}]},
            {
                "videoId": "hana_aud",
                "title": "花になって - Be a flower",
                "artists": [{"name": "Ryokuoushoku Shakai", "id": "UC_official"}],
                "counterpart": {"videoId": "hana_mv", "title": "花になって - Be a flower",
                                "artists": [{"name": "Ryokuousyoku Shakai", "id": None}]},
            },
            {"videoId": "hana_mv", "title": "花になって - Be a flower",
             "artists": [{"name": "Ryokuousyoku Shakai", "id": "UC_channel"}]},
            {"videoId": "propose", "title": "プロポーズ", "artists": [{"name": "9Lana", "id": "UC2"}]},
        ]
    }
    prov = YTMusicProvider.__new__(YTMusicProvider)
    prov.api = SimpleNamespace(get_watch_playlist=lambda **kw: watch_payload)
    assert [t.video_id for t in prov.radio("seed_mv")] == ["hana_aud", "propose"]
    assert [t["videoId"] for t in prov.playlist("RD_mix")["tracks"]] == ["seed_mv", "hana_aud", "propose"]

    # Radio extension against existing queue skips counterpart even with different artist romanization.
    import threading
    queue = [audio_track]
    p = SimpleNamespace(
        queue=queue, index=0, queue_ver=0, _lock=threading.RLock(), _radio_for=None, _radio_gen=0,
        provider=SimpleNamespace(radio=lambda seed: [mv_track, Track("next_1", "Next", ["Singer"])]),
        settings=None, current_track=lambda: queue[0],
        _schedule_prefetch=lambda: None, _publish_connect=lambda include_queue=False: None,
    )

    class Inline:
        def __init__(self, target, **kw):
            self.target = target

        def start(self):
            self.target()

    real = P.threading.Thread
    P.threading.Thread = Inline
    try:
        P.Player._maybe_extend_radio(p)
    finally:
        P.threading.Thread = real
    assert [t.video_id for t in queue] == ["hana_aud", "next_1"]


def test_nginx_conf_matches_cloudflare_ips_generator():
    from connect_server import gen_nginx

    assert gen_nginx.main(["--check"]) == 0


def test_build_installer_pe_cert_trailer_and_python_sha256(tmp_path, monkeypatch):
    import struct
    from test_review_release import build_installer

    # Synthetic PE32+ image with XMSETUP1 trailer followed by an Authenticode DataDirectory[4] cert table.
    pe_off = 0x80
    opt_off = pe_off + 24
    dir_base = opt_off + 112
    header_len = dir_base + 16 * 8
    payload = b"PK\x05\x06" + b"\x00" * 18
    man = json.dumps({"version": "0.9.9", "sha256": "0" * 64, "unpacked_mb": 1}).encode("utf-8")
    trailer = struct.pack("<qq", len(man), len(payload)) + b"XMSETUP1"
    body = bytearray(header_len) + payload + man + trailer
    cert_off = len(body)
    cert_blob = b"\x00" * 64
    full = bytearray(body) + cert_blob

    struct.pack_into("<2s", full, 0, b"MZ")
    struct.pack_into("<I", full, 60, pe_off)
    struct.pack_into("<4s", full, pe_off, b"PE\x00\x00")
    struct.pack_into("<H", full, pe_off + 20, 240)
    struct.pack_into("<H", full, opt_off, 0x20B)
    struct.pack_into("<I", full, dir_base - 4, 16)
    struct.pack_into("<II", full, dir_base + 4 * 8, cert_off, len(cert_blob))

    exe = tmp_path / "signed.exe"
    exe.write_bytes(bytes(full))
    assert build_installer.pe_unsigned_end(full) == cert_off
    assert build_installer.verify_installer_trailer(exe)["version"] == "0.9.9"

    embed = tmp_path / "python-embed.zip"
    embed.write_bytes(b"embed-zip-bytes")
    import hashlib
    good_sha = hashlib.sha256(b"embed-zip-bytes").hexdigest()
    build_installer.verify_embed_sha256(embed, good_sha)
    import pytest
    with pytest.raises(RuntimeError):
        build_installer.verify_embed_sha256(embed, "0" * 64)


def test_release_publish_script_retains_previous_and_integration_migrates_legacy(tmp_path, monkeypatch):
    import release
    from xmusic import integration

    script = release.publish_script("windows", ["xMusic-0.3.12.zip", "latest.json", "latest.json.sig"], None, keep_previous=1)
    assert "_kept_old" in script and "1" in script

    fake_reg = {"UninstallString": 'cmd.exe /c rmdir /s /q "%~dp0"'}

    class _FakeKey:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    monkeypatch.setattr(integration.winreg, "OpenKey", lambda *a, **k: _FakeKey())
    monkeypatch.setattr(integration.winreg, "QueryValueEx", lambda k, name: (fake_reg[name], 1))
    monkeypatch.setattr(integration.winreg, "SetValueEx", lambda k, name, _r, _t, val: fake_reg.__setitem__(name, val))

    assert integration.migrate_legacy_uninstaller(tmp_path) is True
    assert "rmdir /s" not in fake_reg["UninstallString"].lower()
    assert (tmp_path / "uninstall.cmd").is_file()
    assert integration.migrate_legacy_uninstaller(tmp_path) is False


def test_host_ice_policy_rejects_cgnat_loopback_and_enforces_subnets():
    from xmusic.connect.host import _is_host_candidate, _lan_only_sdp

    local = ["192.168.1.5", "fd12:3456:789a::5"]
    assert _is_host_candidate("candidate:1 1 udp 1 192.168.1.77 5000 typ host", local)
    assert _is_host_candidate("candidate:2 1 udp 1 fd12:3456:789a::99 5000 typ host", local)
    assert _is_host_candidate("candidate:3 1 udp 1 fe80::1%eth0 5000 typ host", local)
    assert _is_host_candidate("candidate:4 1 udp 1 peer.local 5000 typ host", local)

    assert not _is_host_candidate("candidate:5 1 udp 1 100.64.0.1 5000 typ host", local)
    assert not _is_host_candidate("candidate:6 1 udp 1 127.0.0.1 5000 typ host", local)
    assert not _is_host_candidate("candidate:7 1 udp 1 ::1 5000 typ host", local)
    assert not _is_host_candidate("candidate:8 1 udp 1 0.0.0.0 5000 typ host", local)
    assert not _is_host_candidate("candidate:9 1 udp 1 8.8.8.8 5000 typ host", local)
    assert not _is_host_candidate("candidate:10 1 udp 1 10.0.0.5 5000 typ host", local)
    assert not _is_host_candidate("candidate:11 1 udp 1 fd99::1 5000 typ host", local)

    sdp = (
        "v=0\r\n"
        "a=candidate:1 1 udp 1 192.168.1.77 5000 typ host\r\n"
        "a=candidate:2 1 udp 1 100.64.0.1 5000 typ host\r\n"
        "a=candidate:3 1 udp 1 10.0.0.2 5000 typ host\r\n"
    )
    assert _lan_only_sdp(sdp, local) == "v=0\r\na=candidate:1 1 udp 1 192.168.1.77 5000 typ host\r\n"
