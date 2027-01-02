import asyncio
import time
import pytest
from connect_server import server as S
from test_connect_server import Env, PC, PHONE, TEST_AUD_PC, TEST_AUD_MOBILE, run

def device(name, platform="android"):
    return {"name": name, "platform": platform, "model": "Test", "app_version": "0.6.3"}

async def setup_two(env, names=("PC-A", "Phone-B")):
    a = await env.sign_in_google(sub="google-sub-1", device=device(names[0], "windows"), aud=TEST_AUD_PC)
    b = await env.sign_in_google(sub="google-sub-1", device=device(names[1]), aud=TEST_AUD_MOBILE)
    wa = await a.hello(device(names[0], "windows"))
    wb = await b.hello(device(names[1]))
    assert wa["link_prompt_v1"] is True and wb["link_prompt_v1"] is True
    return a, b

async def register(c, can_offer):
    r = await c.req("link.ready", can_offer=can_offer)
    assert r["t"] == "ok", r

async def request_link(a, attempt):
    r = await a.req("link.request", attempt=attempt)
    return r

def test_link_prompt_happy_path_and_manual_sync_unchanged(tmp_path):
    async def body(env):
        a, b = await setup_two(env)
        await register(a, False)
        await register(b, True)
        q = await request_link(a, 1)
        assert q["t"] == "link.queued" and q["attempt"] == 1 and q["to"] == b.device_id
        assert q["rid"].startswith("lp_") and q["expires_ts"] > 0
        rid = q["rid"]
        prompt = await b.expect("link.prompt", rid=rid)
        assert prompt["from"] == a.device_id and prompt["name"] == "PC-A" and prompt["platform"] == "windows"
        assert prompt["expires_ts"] == q["expires_ts"]
        # No pair.create was triggered/invalidated by the automatic prompt.
        assert env.broker.pair_codes == {}
        assert (await b.req("link.shown", rid=rid, ref="012345"))["t"] == "ok"
        shown = await a.expect("link.shown", rid=rid)
        assert shown["attempt"] == 1 and shown["from"] == b.device_id and shown["ref"] == "012345"
        # Duplicate shown is harmless and does not emit another push.
        assert (await b.req("link.shown", rid=rid, ref="012345"))["t"] == "ok"
        assert all(m.get("t") != "link.shown" for m in a.box)
        # Duplicate request same attempt returns queued without a second prompt.
        q2 = await a.req("link.request", attempt=1)
        assert q2["t"] == "link.queued" and q2["rid"] == rid
        assert all(m.get("t") != "link.prompt" for m in b.box)
        # Tagged relay: req carries link_id, res and ack are correlated; positive ACK completes the prompt.
        req_id = 501
        await a.send(t="yt.sync.req", id=req_id, to=b.device_id, sid="sid_auto_1", challenge="ch_1", link_id=rid)
        relayed = await b.expect("yt.sync.req", id=req_id)
        assert relayed["link_id"] == rid and relayed["sid"] == "sid_auto_1" and relayed["from"] == a.device_id
        await b.send(t="yt.sync.res", to=a.device_id, re=req_id, sid="sid_auto_1", nonce="bm9uY2U", ct="Y3Q")
        res = await a.expect("yt.sync.res", re=req_id)
        assert res["from"] == b.device_id and res["sid"] == "sid_auto_1" and res["nonce"] == "bm9uY2U" and res["ct"] == "Y3Q"
        await a.send(t="yt.sync.ack", to=b.device_id, sid="sid_auto_1", ok=True)
        ack = await b.expect("yt.sync.ack", sid="sid_auto_1")
        assert ack["ok"] is True and ack["from"] == a.device_id
        ended_b = await b.expect("link.ended", rid=rid)
        ended_a = await a.expect("link.ended", rid=rid)
        assert ended_b["reason"] == "completed" and ended_a["reason"] == "completed" and ended_a["attempt"] == 1
        assert env.broker.live[a.account_id].link_prompt is None
        assert env.broker.live[a.account_id].yt_syncs == {}

        # Manual legacy yt.sync (no link_id) still works between the same linked devices.
        mid = 777
        await a.send(t="yt.sync.req", id=mid, to=b.device_id, sid="sid_manual", challenge="ch_m")
        mreq = await b.expect("yt.sync.req", id=mid)
        assert "link_id" not in mreq
        await b.send(t="yt.sync.res", to=a.device_id, re=mid, sid="sid_manual", nonce="bm9uY2Uy", ct="Y3Qy")
        mres = await a.expect("yt.sync.res", re=mid)
        assert mres["ct"] == "Y3Qy" and "link_id" not in mres
        await a.send(t="yt.sync.ack", to=b.device_id, sid="sid_manual", ok=True)
        mack = await b.expect("yt.sync.ack", sid="sid_manual")
        assert mack["ok"] is True
    run(tmp_path, body)

def test_link_selection_errors_duplicate_and_rate_limit(tmp_path):
    async def body(env):
        a = await env.sign_in_google(sub="google-sub-1", device=device("PC-A", "windows"), aud=TEST_AUD_PC)
        b = await env.sign_in_google(sub="google-sub-1", device=device("Phone-B"), aud=TEST_AUD_MOBILE)
        c = await env.sign_in_google(sub="google-sub-1", device=device("Tablet-C"), aud=TEST_AUD_MOBILE)
        d = await env.sign_in_google(sub="google-sub-1", device=device("Old-D"), aud=TEST_AUD_MOBILE)
        other = await env.sign_in_google(sub="google-sub-2", device=device("Other"), aud=TEST_AUD_MOBILE)
        for x in (a, b, c, d, other):
            await x.hello(device("x"))
        await register(a, False)
        # No opt-in peer: only online peers that never registered are incompatible.
        assert (await request_link(a, 1))["code"] == "link_no_compatible_peer"
        await register(b, True)
        await register(c, True)
        await register(d, False)  # online but cannot offer YouTube
        await register(other, True)  # different account, must never be selected
        live = env.broker.live[a.account_id]
        live.acc["state"]["active_device_id"] = b.device_id
        env.broker.rl._hits.clear()
        q = await request_link(a, 2)
        assert q["t"] == "link.queued" and q["to"] == b.device_id
        rid = q["rid"]
        assert (await request_link(a, 3))["code"] == "link_busy"
        assert (await request_link(a, 1))["code"] == "link_stale"
        # Wrong sender cannot shown/decline another prompt.
        assert (await c.req("link.shown", rid=rid, ref="111111"))["code"] == "link_stale"
        assert (await c.req("link.end", rid=rid, reason="declined"))["code"] == "link_stale"
        # Cancel from A even without rid; both parties get ended(cancelled); late shown is stale.
        cancel = await a.req("link.end", attempt=2, reason="cancelled")
        assert cancel["t"] == "ok"
        ended_a = await a.expect("link.ended", rid=rid)
        ended_b = await b.expect("link.ended", rid=rid)
        assert ended_a["reason"] == "cancelled" and ended_b["reason"] == "cancelled"
        assert (await b.req("link.shown", rid=rid, ref="111111"))["code"] == "link_stale"
        # Idempotent cancel after completion.
        assert (await a.req("link.end", attempt=2, reason="cancelled"))["t"] == "ok"
        # New request chooses active device C even when B is re-registered later.
        live.acc["state"]["active_device_id"] = c.device_id
        env.broker.rl._hits.clear()
        await asyncio.sleep(0.01)
        # Re-register transitions to true to refresh timestamps deterministically.
        await register(b, False); await register(b, True)
        await asyncio.sleep(0.01)
        await register(c, False); await register(c, True)
        q2 = await request_link(a, 4)
        assert q2["to"] == c.device_id, q2
        rid2 = q2["rid"]
        await a.req("link.end", attempt=4, reason="cancelled")
        assert (await a.expect("link.ended", rid=rid2))["reason"] == "cancelled"
        await c.expect("link.ended", rid=rid2)
        # Declined B cooldown: create a fresh prompt selecting B then decline it.
        await register(b, False); await register(b, True)
        live.acc["state"]["active_device_id"] = None
        env.broker.rl._hits.clear()
        q3 = await request_link(a, 5)
        assert q3["to"] == b.device_id
        await b.req("link.end", rid=q3["rid"], reason="declined")
        assert (await a.expect("link.ended", rid=q3["rid"]))["reason"] == "declined"
        # C still eligible, B on cooldown: choose C (B skipped).
        env.broker.rl._hits.clear()
        q4 = await request_link(a, 6)
        assert q4.get("t") == "link.queued" and q4.get("to") == c.device_id, q4
        await a.req("link.end", attempt=6, reason="cancelled")
        await a.expect("link.ended", rid=q4["rid"]); await c.expect("link.ended", rid=q4["rid"])
        # Only B online/eligible but on cooldown => no compatible peer.
        await c.close()
        env.broker.rl._hits.clear()
        q5 = await request_link(a, 7)
        assert q5["code"] == "link_no_compatible_peer", q5
        # Declining B cooldown expires after 30s.
        env.broker.link_decline_until[b.device_id] = time.monotonic() - 1.0
        env.broker.rl._hits.clear()
        q6 = await request_link(a, 8)
        assert q6["t"] == "link.queued" and q6["to"] == b.device_id
        await b.req("link.end", rid=q6["rid"], reason="declined")
        await a.expect("link.ended", rid=q6["rid"]); await b.expect("link.ended", rid=q6["rid"])
    run(tmp_path, body)

def test_link_rate_limits_and_no_peer(tmp_path):
    async def body(env):
        a, b = await setup_two(env)
        await register(a, False); await register(b, True)
        # Only A connected after B leaves => link_no_peer.
        await b.close()
        r = await request_link(a, 1)
        assert r["code"] == "link_no_peer"
        b = await env.sign_in_google(sub="google-sub-1", device=device("Phone-B2"), aud=TEST_AUD_MOBILE)
        await b.hello(device("Phone-B2")); await register(b, True)
        env.broker.rl._hits.clear()
        # Requester device limit: 2 fresh requests/minute.
        q1 = await request_link(a, 2); assert q1["t"] == "link.queued"
        await b.expect("link.prompt", rid=q1["rid"])
        await a.req("link.end", attempt=2, reason="cancelled")
        await a.expect("link.ended", rid=q1["rid"]); await b.expect("link.ended", rid=q1["rid"])
        q2 = await request_link(a, 3); assert q2["t"] == "link.queued"
        await b.expect("link.prompt", rid=q2["rid"])
        await a.req("link.end", attempt=3, reason="cancelled")
        await a.expect("link.ended", rid=q2["rid"]); await b.expect("link.ended", rid=q2["rid"])
        q3 = await request_link(a, 4)
        assert q3["code"] == "rate_limited", q3
        # Account limit 3/min tested with a second requester device; device A still capped, so reset keys.
        a2 = await env.sign_in_google(sub="google-sub-1", device=device("PC-A2", "windows"), aud=TEST_AUD_PC)
        await a2.hello(device("PC-A2", "windows")); await register(a2, False)
        env.broker.rl._hits.clear()
        q4 = await request_link(a, 5); assert q4["t"] == "link.queued"
        await b.expect("link.prompt", rid=q4["rid"])
        await a.req("link.end", attempt=5, reason="cancelled")
        await a.expect("link.ended", rid=q4["rid"]); await b.expect("link.ended", rid=q4["rid"])
        q5 = await request_link(a2, 1); assert q5["t"] == "link.queued"
        await b.expect("link.prompt", rid=q5["rid"])
        await a2.req("link.end", attempt=1, reason="cancelled")
        await a2.expect("link.ended", rid=q5["rid"]); await b.expect("link.ended", rid=q5["rid"])
        q6 = await request_link(a, 6); assert q6["t"] == "link.queued"
        await b.expect("link.prompt", rid=q6["rid"])
        await a.req("link.end", attempt=6, reason="cancelled")
        await a.expect("link.ended", rid=q6["rid"]); await b.expect("link.ended", rid=q6["rid"])
        q7 = await request_link(a2, 2)
        assert q7["code"] == "rate_limited", q7
    run(tmp_path, body)

def test_link_prompt_guards_shown_timeout_and_wrong_ref(tmp_path, monkeypatch):
    async def body(env):
        # Auth/hello guards.
        pre = await env.client()
        assert (await pre.req("link.ready", can_offer=False))["code"] == "auth_required"
        c = await env.sign_in_google(sub="google-sub-1", device=device("Guarded", "windows"), aud=TEST_AUD_PC)
        assert (await c.req("link.request", attempt=1))["code"] == "hello_required"
        # Not registered as a link-participant yet.
        await c.hello(device("Guarded", "windows"))
        assert (await c.req("link.request", attempt=1))["code"] == "link_stale"
        assert (await c.req("link.ready", can_offer="yes"))["code"] == "bad_message"
        assert (await c.req("link.ready", can_offer=False, account_id="evil"))["code"] == "bad_message"
        await register(c, False)
        # No peer.
        assert (await c.req("link.request", attempt=1))["code"] == "link_no_peer"

        monkeypatch.setattr(S, "LINK_SHOWN_TIMEOUT_S", 0.05)
        monkeypatch.setattr(S, "LINK_PROMPT_TTL_S", 0.25)
        a = await env.sign_in_google(sub="google-sub-1", device=device("PC-A", "windows"), aud=TEST_AUD_PC)
        b = await env.sign_in_google(sub="google-sub-1", device=device("Phone-B"), aud=TEST_AUD_MOBILE)
        await a.hello(device("PC-A", "windows")); await b.hello(device("Phone-B"))
        await register(a, False); await register(b, True)
        q = await request_link(a, 1)
        rid = q["rid"]
        assert (await b.expect("link.prompt", rid=rid))["from"] == a.device_id
        # B does not show within 8s (shortened): A and B get expired, late shown is stale.
        await asyncio.sleep(0.08)
        await env.broker._expire_link_prompts()
        ended_a = await a.expect("link.ended", rid=rid)
        ended_b = await b.expect("link.ended", rid=rid)
        assert ended_a["reason"] == "expired" and ended_b["reason"] == "expired"
        assert (await b.req("link.shown", rid=rid, ref="123456"))["code"] == "link_stale"
        assert env.broker.live[a.account_id].link_prompt is None

        # Wrong ref format rejected; wrong duplicate ref stale; identical duplicate harmless.
        env.broker.rl._hits.clear()
        q2 = await request_link(a, 2); rid2 = q2["rid"]
        await b.expect("link.prompt", rid=rid2)
        assert (await b.req("link.shown", rid=rid2, ref="12345"))["code"] == "bad_message"
        assert (await b.req("link.shown", rid=rid2, ref="12a456"))["code"] == "bad_message"
        assert (await b.req("link.shown", rid=rid2, ref="000001"))["t"] == "ok"
        shown = await a.expect("link.shown", rid=rid2)
        assert shown["attempt"] == 2 and shown["ref"] == "000001"
        assert (await b.req("link.shown", rid=rid2, ref="000002"))["code"] == "link_stale"
        assert all(m.get("t") != "link.shown" for m in a.box)
        # Hard TTL expires after shown even without a pull.
        await asyncio.sleep(0.30)
        await env.broker._expire_link_prompts()
        assert (await a.expect("link.ended", rid=rid2))["reason"] == "expired"
        assert (await b.expect("link.ended", rid=rid2))["reason"] == "expired"
        assert env.broker.live[a.account_id].link_prompt is None
        # Cancel while shown -> B receives cancelled; no orphan request.
        env.broker.rl._hits.clear()
        monkeypatch.setattr(S, "LINK_SHOWN_TIMEOUT_S", 8.0)
        monkeypatch.setattr(S, "LINK_PROMPT_TTL_S", 90.0)
        q3 = await request_link(a, 3); rid3 = q3["rid"]
        await b.expect("link.prompt", rid=rid3)
        await b.req("link.shown", rid=rid3, ref="123456")
        await a.expect("link.shown", rid=rid3)
        assert (await a.req("link.end", attempt=3, reason="cancelled"))["t"] == "ok"
        assert (await a.expect("link.ended", rid=rid3))["reason"] == "cancelled"
        assert (await b.expect("link.ended", rid=rid3))["reason"] == "cancelled"
        # Wrong end role/reason rejected without clearing the prompt.
        env.broker.rl._hits.clear()
        q4 = await request_link(a, 4); rid4 = q4["rid"]
        await b.expect("link.prompt", rid=rid4)
        assert (await a.req("link.end", attempt=5, reason="cancelled"))["code"] == "link_stale"
        assert (await a.req("link.end", attempt=4, reason="declined"))["code"] == "bad_message"
        assert (await b.req("link.end", rid=rid4, reason="cancelled"))["code"] == "bad_message"
        assert (await a.req("link.end", attempt=4, reason="cancelled"))["t"] == "ok"
        await a.expect("link.ended", rid=rid4); await b.expect("link.ended", rid=rid4)
    run(tmp_path, body)

def test_link_tagged_relay_security_negative_ack_and_lifecycle(tmp_path):
    async def body(env):
        a, b = await setup_two(env)
        c = await env.sign_in_google(sub="google-sub-1", device=device("Tablet-C"), aud=TEST_AUD_MOBILE)
        await c.hello(device("Tablet-C"))
        await register(a, False); await register(b, True); await register(c, True)
        # Keep an unrelated legacy pair code: prompt requests must never burn it.
        pair = await b.req("pair.create")
        assert pair["t"] == "pair.code"
        pair_code = pair["code"]
        env.broker.live[a.account_id].acc["state"]["active_device_id"] = b.device_id
        q = await request_link(a, 1); rid = q["rid"]
        await b.expect("link.prompt", rid=rid)
        await b.req("link.shown", rid=rid, ref="123456")
        await a.expect("link.shown", rid=rid)
        assert pair_code in env.broker.pair_codes
        # Tagged req forwarded with link_id; conflicting tagged/untagged SIDs rejected.
        await a.send(t="yt.sync.req", id=901, to=b.device_id, sid="tag1", challenge="ch1", link_id=rid)
        rel = await b.expect("yt.sync.req", id=901)
        assert rel["link_id"] == rid
        assert (await a.req("yt.sync.req", to=b.device_id, sid="tag2", challenge="ch2", link_id=rid))["code"] == "link_busy"
        assert (await a.req("yt.sync.req", to=b.device_id, sid="tag1", challenge="ch3"))["code"] == "bad_session"
        # Wrong sender / wrong sid / wrong re response rejected; prompt remains live.
        await c.send(t="yt.sync.res", to=a.device_id, re=901, sid="tag1", nonce="n", ct="c")
        assert (await c.req("yt.sync.res", to=a.device_id, re=901, sid="tag1", nonce="n", ct="c"))["code"] == "bad_session"
        await b.send(t="yt.sync.res", to=a.device_id, re=999, sid="tag1", nonce="n", ct="c")
        # B's stale res has mid None; broker replies error -> B receives correlated? no id so error no re; just wait for error push.
        await b.expect("error", code="bad_session")
        # B error response ends prompt safely after forwarding error to A.
        await b.send(t="yt.sync.res", to=a.device_id, re=901, sid="tag1", error="not_signed_in")
        res = await a.expect("yt.sync.res", re=901)
        assert res["error"] == "not_signed_in"
        assert (await a.expect("link.ended", rid=rid))["reason"] == "failed"
        assert (await b.expect("link.ended", rid=rid))["reason"] == "failed"
        assert env.broker.live[a.account_id].link_prompt is None
        assert env.broker.live[a.account_id].yt_syncs == {}
        # Late ACK after failure is rejected.
        assert (await a.req("yt.sync.ack", to=b.device_id, sid="tag1", ok=True))["code"] == "bad_session"

        # Negative ACK: B receives ACK false before link.ended failed; prompt and relay are retired.
        env.broker.rl._hits.clear()
        q2 = await request_link(a, 2); rid2 = q2["rid"]
        await b.expect("link.prompt", rid=rid2); await b.req("link.shown", rid=rid2, ref="234567")
        await a.expect("link.shown", rid=rid2)
        await a.send(t="yt.sync.req", id=902, to=b.device_id, sid="tag2", challenge="ch2", link_id=rid2)
        await b.expect("yt.sync.req", id=902)
        await b.send(t="yt.sync.res", to=a.device_id, re=902, sid="tag2", nonce="n2", ct="c2")
        await a.expect("yt.sync.res", re=902)
        await a.send(t="yt.sync.ack", to=b.device_id, sid="tag2", ok=False, error="save_failed")
        ack = await b.expect("yt.sync.ack", sid="tag2")
        assert ack["ok"] is False and ack["error"] == "save_failed"
        assert (await b.expect("link.ended", rid=rid2))["reason"] == "failed"
        assert (await a.expect("link.ended", rid=rid2))["reason"] == "failed"
        assert env.broker.live[a.account_id].link_prompt is None
        assert env.broker.live[a.account_id].yt_syncs == {}
        # Positive ACK: ack reaches B before ended(completed); no orphans; late ACK rejected.
        env.broker.rl._hits.clear()
        q3 = await request_link(a, 3); rid3 = q3["rid"]
        await b.expect("link.prompt", rid=rid3); await b.req("link.shown", rid=rid3, ref="345678")
        await a.expect("link.shown", rid=rid3)
        await a.send(t="yt.sync.req", id=903, to=b.device_id, sid="tag3", challenge="ch3", link_id=rid3)
        await b.expect("yt.sync.req", id=903)
        await b.send(t="yt.sync.res", to=a.device_id, re=903, sid="tag3", nonce="n3", ct="c3")
        await a.expect("yt.sync.res", re=903)
        await a.send(t="yt.sync.ack", to=b.device_id, sid="tag3", ok=True)
        assert (await b.expect("yt.sync.ack", sid="tag3"))["ok"] is True
        assert (await b.expect("link.ended", rid=rid3))["reason"] == "completed"
        assert (await a.expect("link.ended", rid=rid3))["reason"] == "completed"
        assert env.broker.live[a.account_id].link_prompt is None
        assert env.broker.live[a.account_id].yt_syncs == {}
        assert (await a.req("yt.sync.ack", to=b.device_id, sid="tag3", ok=True))["code"] == "bad_session"

        # B disconnect -> A gets link.ended offline; new connection with same DID inherits nothing.
        env.broker.rl._hits.clear()
        q4 = await request_link(a, 4); rid4 = q4["rid"]
        await b.expect("link.prompt", rid=rid4); await b.req("link.shown", rid=rid4, ref="456789")
        await a.expect("link.shown", rid=rid4)
        await b.send(t="yt.sync.req", to=a.device_id)  # ignored unknown/not relevant
        await b.close()
        assert (await a.expect("link.ended", rid=rid4))["reason"] == "offline"
        assert env.broker.live[a.account_id].link_prompt is None
        b2 = await env.client(token=b.token)
        wb2 = await b2.hello(device("Phone-B"))
        assert wb2["device_id"] == b.device_id
        # Replacement connection did not inherit opt-in/eligible state: A gets no compatible peer.
        env.broker.rl._hits.clear()
        # C still eligible; toggle C off to isolate B2.
        await register(c, False)
        q5 = await request_link(a, 5)
        assert q5["code"] == "link_no_compatible_peer", q5
        assert (await b2.req("link.shown", rid=rid4, ref="456789"))["code"] == "link_stale"
        # New registration on B2 works; revoking B2 retires the prompt with offline for A.
        await register(b2, True)
        env.broker.live[a.account_id].acc["state"]["active_device_id"] = b.device_id
        env.broker.rl._hits.clear()
        q6 = await request_link(a, 6); rid6 = q6["rid"]
        await b2.expect("link.prompt", rid=rid6)
        await b2.req("link.shown", rid=rid6, ref="567890")
        await a.expect("link.shown", rid=rid6)
        await a.req("device.revoke", device_id=b.device_id)
        assert (await a.expect("link.ended", rid=rid6))["reason"] == "offline"
        assert env.broker.live[a.account_id].link_prompt is None
        assert a.device_id in env.broker.live[a.account_id].acc["devices"]
    run(tmp_path, body)

def test_link_request_waits_for_peer_eligibility_and_misses_do_not_burn_limits(tmp_path, monkeypatch):
    async def body(env):
        monkeypatch.setattr(S, "LINK_PEER_WAIT_S", 0.05)
        a, b = await setup_two(env)
        await register(a, False)
        # B is online but has not registered can_offer yet: misses must not spend request quota.
        env.broker.rl._hits.clear()
        assert (await request_link(a, 1))["code"] == "link_no_compatible_peer"
        assert (await request_link(a, 2))["code"] == "link_no_compatible_peer"
        assert not any(k.startswith(("link_acc:", "link_dev:")) for k in env.broker.rl._hits)
        await register(b, True)
        q = await request_link(a, 3)
        assert q["t"] == "link.queued" and q["to"] == b.device_id
        await b.expect("link.prompt", rid=q["rid"])
        await a.req("link.end", attempt=3, reason="cancelled")
        await a.expect("link.ended", rid=q["rid"]); await b.expect("link.ended", rid=q["rid"])

        # B registers shortly after the request starts: the same attempt waits and succeeds.
        monkeypatch.setattr(S, "LINK_PEER_WAIT_S", 0.6)
        await register(b, False)
        env.broker.rl._hits.clear()
        pending = asyncio.create_task(request_link(a, 4))
        await asyncio.sleep(0.1)
        await register(b, True)
        q2 = await pending
        assert q2["t"] == "link.queued" and q2["to"] == b.device_id, q2
        await b.expect("link.prompt", rid=q2["rid"])
        await a.req("link.end", attempt=4, reason="cancelled")
        await a.expect("link.ended", rid=q2["rid"]); await b.expect("link.ended", rid=q2["rid"])
    run(tmp_path, body)


def test_shown_prompt_stays_pullable_when_b_backgrounds_and_decline_blocked_in_flight(tmp_path, monkeypatch):
    async def body(env):
        monkeypatch.setattr(S, "LINK_PEER_WAIT_S", 0.05)
        a, b = await setup_two(env)
        await register(a, False); await register(b, True)
        q = await request_link(a, 1); rid = q["rid"]
        await b.expect("link.prompt", rid=rid)
        await b.req("link.shown", rid=rid, ref="345678")
        await a.expect("link.shown", rid=rid)
        # Android B copies the link and switches apps -> can_offer=false, but the already-shown offer remains live.
        await register(b, False)
        await a.send(t="yt.sync.req", id=701, to=b.device_id, sid="sid_bg", challenge="ch_bg", link_id=rid)
        relayed = await b.expect("yt.sync.req", id=701)
        assert relayed["link_id"] == rid
        # Decline is unavailable once the pull started.
        assert (await b.req("link.end", rid=rid, reason="declined"))["code"] == "link_busy"
        await b.send(t="yt.sync.res", to=a.device_id, re=701, sid="sid_bg", nonce="bm9uY2U", ct="Y3Q")
        res = await a.expect("yt.sync.res", re=701)
        assert res["sid"] == "sid_bg" and res["nonce"] == "bm9uY2U"
        await a.send(t="yt.sync.ack", to=b.device_id, sid="sid_bg", ok=True)
        ack = await b.expect("yt.sync.ack", sid="sid_bg")
        assert ack["ok"] is True
        assert (await a.expect("link.ended", rid=rid))["reason"] == "completed"
        assert (await b.expect("link.ended", rid=rid))["reason"] == "completed"
    run(tmp_path, body)
