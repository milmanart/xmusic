"""Broker hardening from the December 2026 review: connection caps, pair codes, device eviction, corrupt store.

Items 21-26 and the per-account fan-out budget (docs/REVIEW-2026-12-security-stability.md). The fixtures and the
``Env`` helper come from ``test_connect_server``: every test runs a real broker on a local port.
"""
import asyncio
import json
import threading
import time

from connect_server import auth as A
from connect_server import server as S
from connect_server import store as store_mod
from connect_server.store import Store
from test_connect_server import PHONE, PC, run


async def _ping(c) -> None:
    """The broker answers a ping without a request id, so it cannot go through ``Client.req``."""
    await c.send(t="ping")
    await c.expect("pong")


async def _wait_closed(ws, timeout: float = 3.0):
    """The close code of a socket the broker closed, or None if it stayed open."""
    loop = asyncio.get_running_loop()
    end = loop.time() + timeout
    while ws.close_code is None and loop.time() < end:
        await asyncio.sleep(0.02)
    return ws.close_code


# -- 21: connection limits --------------------------------------------------------------------------------------------
def test_connections_are_limited_per_ip(tmp_path, monkeypatch):
    monkeypatch.setattr(S, "MAX_CONNS_PER_IP", 2)

    async def body(env):
        keep = [await env.client() for _ in range(2)]
        for c in keep:
            await _ping(c)
        extra = await env.client()
        assert await _wait_closed(extra.ws) == 1013
        assert env.broker.conns_total == 2

        await keep[0].close()  # a slot comes back the moment a socket is gone
        await asyncio.sleep(0.3)
        again = await env.client()
        await _ping(again)

    run(tmp_path, body)


def test_connections_are_limited_in_total(tmp_path, monkeypatch):
    monkeypatch.setattr(S, "MAX_CONNS_TOTAL", 2)

    async def body(env):
        keep = [await env.client() for _ in range(2)]
        extra = await env.client()
        assert await _wait_closed(extra.ws) == 1013
        for c in keep:
            await _ping(c)

    run(tmp_path, body)


def test_big_message_before_sign_in_is_rejected_but_allowed_after(tmp_path):
    async def body(env):
        early = await env.client()
        await early.send(t="auth.pair", code="12345678", device=PC, pad="x" * (S.PREAUTH_MSG + 1024))
        assert await _wait_closed(early.ws) == 1009

        pc = await env.sign_in_google()
        await pc.hello(PC)
        items = [{"video_id": f"v{i}", "title": "Long title " * 6} for i in range(300)]
        assert len(json.dumps(items)) > S.PREAUTH_MSG  # a signed-in device may send much more than 16 KiB
        r = await pc.req("state.put", base_rev=0, patch={"is_playing": True}, queue={"items": items})
        assert r["t"] == "ok"

    run(tmp_path, body)


# -- 22: a flush must not resurrect a deleted account -----------------------------------------------------------------
def test_delete_wins_over_an_in_flight_flush(tmp_path, monkeypatch):
    st = Store(tmp_path)
    acc = st.create_account("sub-1", {"name": "A"})
    batch = st.prepare_flush()  # the account payload is now in the writer's hands
    started, release = threading.Event(), threading.Event()
    real_write = store_mod._write_text

    def slow_write(path, text):
        started.set()
        release.wait(5.0)
        real_write(path, text)

    monkeypatch.setattr(store_mod, "_write_text", slow_write)
    writer = threading.Thread(target=st.write_prepared, args=(batch,))
    writer.start()
    try:
        assert started.wait(5.0)
        deleter = threading.Thread(target=st.delete_account, args=(acc,))
        deleter.start()
        time.sleep(0.1)
        assert deleter.is_alive()  # the delete waits for the write that is already running
        release.set()
        writer.join(5.0)
        deleter.join(5.0)
    finally:
        release.set()

    assert not (tmp_path / "accounts" / f"{acc['id']}.json").exists()


def test_a_batch_prepared_before_a_delete_is_not_written(tmp_path):
    st = Store(tmp_path)
    acc = st.create_account("sub-1", {"name": "A"})
    batch = st.prepare_flush()
    st.delete_account(acc)
    st.write_prepared(batch)  # the stale payload must be skipped, not written back
    assert not (tmp_path / "accounts" / f"{acc['id']}.json").exists()


# -- 23: pair codes ---------------------------------------------------------------------------------------------------
def test_pair_code_guesses_are_charged_to_the_code(tmp_path):
    async def body(env):
        assert len(A.new_pair_code()) == 6 and A.new_pair_code().isdigit()
        pc = await env.sign_in_google()
        await pc.hello(PC)
        code = (await pc.req("pair.create"))["code"]
        assert code.isdigit() and len(code) == 6  # the phone takes six; guessing is stopped per code (item 23)

        guesser = await env.client()
        for _ in range(S.PAIR_MISSES - 1):
            assert (await guesser.req("auth.pair", code="00000000", device=PHONE))["code"] == "bad_code"
        assert env.broker.pair_misses["00000000"] == S.PAIR_MISSES - 1
        assert (await guesser.req("auth.pair", code="00000000", device=PHONE))["code"] == "bad_code"
        assert "00000000" not in env.broker.pair_misses  # the code is gone instead of being retried forever
        assert code in env.broker.pair_codes  # a live code is untouched by guesses at another one

    run(tmp_path, body)


def test_pair_attempts_per_account_are_limited(tmp_path, monkeypatch):
    monkeypatch.setattr(S, "PAIR_ATTEMPTS_PER_ACCOUNT", 2)

    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        for n in (1, 2):
            code = (await pc.req("pair.create"))["code"]
            c = await env.client()
            pair_task = asyncio.create_task(c.req("auth.pair", code=code, device={**PHONE, "name": f"Phone {n}"}))
            confirm = await pc.expect("pair.confirm")
            await pc.req("pair.approve", req_id=confirm["req_id"], approve=True)
            ok = await pair_task
            assert ok["t"] == "auth.ok", ok
        code = (await pc.req("pair.create"))["code"]
        c = await env.client()
        assert (await c.req("auth.pair", code=code, device={**PHONE, "name": "Phone 3"}))["code"] == "bad_code"
        assert code not in env.broker.pair_codes  # the account's code dies with the budget

    run(tmp_path, body)


# -- 24: an evicted device loses its socket ---------------------------------------------------------------------------
def test_device_cap_evicts_a_live_connection(tmp_path, monkeypatch):
    monkeypatch.setattr(store_mod, "MAX_DEVICES", 2)

    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device={**PHONE, "name": "Phone 1"})
        await phone.hello({**PHONE, "name": "Phone 1"})
        third = await env.sign_in_google(device={**PHONE, "name": "Phone 2"})  # the account is full: PC goes
        await third.hello({**PHONE, "name": "Phone 2"})

        assert await _wait_closed(pc.ws) == 4001
        loop = asyncio.get_running_loop()
        end = loop.time() + 3
        while True:  # skip the push that still predates the new device
            devs = (await phone.expect("devices"))["devices"]
            if "Phone 2" in {d["name"] for d in devs}:
                break
            assert loop.time() < end
        assert pc.device_id not in {d["device_id"] for d in devs}
        assert {d["name"] for d in devs} == {"Phone 1", "Phone 2"}

    run(tmp_path, body)


# -- 25: corrupt store files -----------------------------------------------------------------------------------------
def test_corrupt_index_is_moved_aside_and_rebuilt(tmp_path):
    accounts = tmp_path / "accounts"
    accounts.mkdir()
    acc = {"v": 2, "id": "a_1", "google_sub": "sub-1",
           "devices": {"d_1": {"token": "th-1", "name": "PC", "platform": "windows"}},
           "state": {}, "queue": {"ver": 0, "items": []}, "history": []}
    (accounts / "a_1.json").write_text(json.dumps(acc), encoding="utf-8")
    (tmp_path / "index.json").write_text("{ this is not json", encoding="utf-8")

    st = Store(tmp_path)  # used to abort start-up and put the container into a restart loop

    assert st.account_id_by_google("sub-1") == "a_1"
    assert st.device_by_token("th-1") == ("a_1", "d_1")
    assert not (tmp_path / "index.json").exists()
    assert len(list(tmp_path.glob("index.json.corrupt-*"))) == 1


def test_corrupt_account_is_moved_aside_and_read_as_missing(tmp_path):
    accounts = tmp_path / "accounts"
    accounts.mkdir()
    (accounts / "a_1.json").write_text('{"v": 2, "id": "a_1", ', encoding="utf-8")
    st = Store(tmp_path)

    assert st.load("a_1") is None  # the account reads as missing instead of failing forever
    assert not (accounts / "a_1.json").exists()
    assert len(list(accounts.glob("a_1.json.corrupt-*"))) == 1
    assert st.load("a_1") is None


def test_write_text_still_saves_and_fsyncs_the_folder(tmp_path):
    path = tmp_path / "accounts" / "a_1.json"
    path.parent.mkdir()
    store_mod._write_text(path, '{"ok": true}')  # the folder fsync is a no-op on Windows, real on POSIX
    assert path.read_text(encoding="utf-8") == '{"ok": true}'


# -- 26: deep JSON nesting ---------------------------------------------------------------------------------------------
def test_deeply_nested_json_gets_bad_json_instead_of_a_crash(tmp_path):
    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        await pc.ws.send("[" * 20_000 + "]" * 20_000)
        assert (await pc.expect("error"))["code"] == "bad_json"
        await _ping(pc)  # the connection itself survives

    run(tmp_path, body)


# -- low: per-account fan-out budget -----------------------------------------------------------------------------------
def test_over_budget_fanout_keeps_only_the_latest_state(tmp_path, monkeypatch):
    monkeypatch.setattr(S, "FANOUT_MSGS", 2)
    monkeypatch.setattr(S, "FANOUT_LATE_S", 0.5)

    async def body(env):
        pc = await env.sign_in_google()
        await pc.hello(PC)
        phone = await env.sign_in_google(device=PHONE)
        await phone.hello(PHONE)

        for rev in range(6):
            r = await pc.req("state.put", base_rev=rev, patch={"track_id": f"v{rev}", "is_playing": True})
            assert r["t"] == "ok"
        await asyncio.sleep(0.9)  # one trailing broadcast, not six

        states = [m["state"] for m in phone.box if m.get("t") == "state"]
        assert 0 < len(states) <= 3
        assert states[-1]["track_id"] == "v5" and states[-1]["rev"] == 6

    run(tmp_path, body)
