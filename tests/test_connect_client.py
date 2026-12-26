"""Integration tests for xmusic.connect.ConnectClient against the real Connect Broker."""
from __future__ import annotations

import asyncio
import threading
import time
import urllib.request

import pytest

from connect_server import server as S
from connect_server.google import GoogleKeys
from xmusic.connect.client import ConnectClient, ConnectError
from xmusic.settings import Settings

try:
    from tests.test_connect_server import TEST_AUD_PC, _JWKS, make_id_token
except ImportError:
    from test_connect_server import TEST_AUD_PC, _JWKS, make_id_token


def _start_broker(tmp_path):
    """Run real Connect Broker in a background daemon thread on an ephemeral port."""
    ready_q: dict = {}
    ready_evt = threading.Event()
    stop_holder: dict = {}

    def _runner():
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)

        async def _main():
            ready = loop.create_future()
            stop = asyncio.Event()
            stop_holder["loop"] = loop
            stop_holder["stop"] = stop

            def _watch_ready(fut):
                try:
                    _broker, srv = fut.result()
                    port = srv.sockets[0].getsockname()[1]
                    ready_q["url"] = f"ws://127.0.0.1:{port}/v1/ws"
                finally:
                    ready_evt.set()

            ready.add_done_callback(_watch_ready)
            keys = GoogleKeys(fetch=lambda: (_JWKS, 3600.0))
            await S.run("127.0.0.1", 0, tmp_path / "broker_data", trust_proxy=False,
                        ready=ready, stop=stop, google_audiences={TEST_AUD_PC}, google_keys=keys)

        loop.run_until_complete(_main())
        loop.close()

    t = threading.Thread(target=_runner, name="test-broker", daemon=True)
    t.start()
    assert ready_evt.wait(timeout=5.0), "broker failed to start"
    return ready_q["url"], stop_holder, t


def _stop_broker(stop_holder, thread):
    loop = stop_holder.get("loop")
    stop = stop_holder.get("stop")
    if loop and stop and not loop.is_closed():
        loop.call_soon_threadsafe(stop.set)
    thread.join(timeout=3.0)


def _wait_until(pred, timeout=5.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return True
        time.sleep(0.03)
    return bool(pred())


def test_two_clients_sync_commands_handoff_and_revoke(tmp_path):
    url, stop_holder, bt = _start_broker(tmp_path)
    s_a = Settings(connect_url=url, connect_device_name="Desktop-A", connect_gpu_host=True)
    s_b = Settings(connect_url=url, connect_device_name="Desktop-B")

    cmds_a: list[tuple[str, dict]] = []
    yielded_a: list[bool] = []
    taken_b: list[tuple[dict, dict, bool]] = []

    def on_cmd_a(action, args):
        cmds_a.append((action, args))
        return True, None

    def on_yield_a():
        yielded_a.append(True)
        return {"position_ms": 42120, "is_playing": False}

    def on_take_b(st, q, play):
        taken_b.append((st, q, play))

    a = ConnectClient(s_a, on_cmd=on_cmd_a, on_yield=on_yield_a, device_name="Desktop-A",
                      secret_path=tmp_path / "a.bin")
    b = ConnectClient(s_b, on_take=on_take_b, device_name="Desktop-B",
                      secret_path=tmp_path / "b.bin")
    try:
        ch_a = a.request_auth_challenge("sign_in")
        res_a = a.login_google_token(make_id_token(nonce=ch_a), ch_a)
        assert res_a["ok"]
        assert _wait_until(lambda: a.connected)

        a.set_pair_confirm_handler(lambda req: a.respond_pair_confirm(req["req_id"], True))
        pair = a.create_pair_code()
        assert 6 <= len(pair["code"]) <= 8  # the broker moved from 6 to 8 digits (review item 23)

        res_b = b.pair_with_code(pair["code"])
        assert res_b["ok"]
        assert _wait_until(lambda: b.connected and len(b.devices_snapshot()) == 2)

        # Same LAN hint & clock sync populated
        devs_b = b.devices_snapshot()
        dev_a = next(d for d in devs_b if d["device_id"] == a.device_id)
        assert dev_a["online"] is True
        assert dev_a["same_lan_hint"] is True
        assert dev_a["caps"]["gpu_host"] is True

        # A publishes active state & queue -> B enters remote-control mirror mode
        a.publish_state(
            {"track_id": "dQw4w9WgXcQ", "index": 0, "position_ms": 12000, "is_playing": True, "vocal_off": True},
            queue={"context": "search", "items": [
                {"video_id": "dQw4w9WgXcQ", "title": "Never Gonna Give You Up", "artists": ["Rick Astley"],
                 "artist_ids": ["UC1"], "duration_ms": 213000},
            ]},
        )
        assert _wait_until(lambda: b.is_remote_active and b.status()["remoteDevice"]["name"] == "Desktop-A")
        st_b, q_b = b.snapshot_remote()
        assert st_b["track_id"] == "dQw4w9WgXcQ"
        assert q_b["items"][0]["title"] == "Never Gonna Give You Up"

        # Buffering keeps playback ownership but freezes the remote clock.
        assert a.buffering_clock and b.buffering_clock
        a.publish_state({"is_playing": True, "is_buffering": True, "position_ms": 16000})
        assert _wait_until(lambda: b.snapshot_remote()[0].get("is_buffering"))
        assert b.is_remote_active and b.interpolated_position_ms() == 16000
        a.publish_state({"volume": 0.6})
        assert _wait_until(lambda: b.snapshot_remote()[0].get("volume") == 0.6)
        assert b.interpolated_position_ms() == 16000
        a.publish_state({"is_playing": True, "is_buffering": False, "position_ms": 16000})
        assert _wait_until(lambda: b.interpolated_position_ms() > 16000)

        # B sends remote command -> A receives it and replies ok
        cmd_res = b.send_cmd("seek", {"position_ms": 42000})
        assert cmd_res["ok"] is True
        assert cmds_a == [("seek", {"position_ms": 42000})]

        # B initiates transfer -> A yields with exact pos, B takes over with < 150 ms drift
        xfer_res = b.transfer(b.device_id, play=True)
        assert xfer_res["to"] == b.device_id
        assert _wait_until(lambda: bool(yielded_a) and bool(taken_b))
        take_st, take_q, take_play = taken_b[0]
        assert take_play is True
        assert abs(take_st["position_ms"] - 42120) < 150
        assert take_q["items"][0]["video_id"] == "dQw4w9WgXcQ"
        assert _wait_until(lambda: b.is_active_device and not a.is_active_device)

        # A revokes B -> B clears credentials and disconnects cleanly
        a.revoke_device(b.device_id)
        assert _wait_until(lambda: not b.linked and not b.connected)
        with pytest.raises(ConnectError):
            b.send_cmd("play")
    finally:
        b.stop()
        a.stop()
        _stop_broker(stop_holder, bt)


def test_focus_host_role_moves_and_the_old_host_switches_off(tmp_path):
    """One Focus host per account: switching it on on B takes the role from A, and A is told to stop."""
    from types import SimpleNamespace

    from xmusic.app import App

    url, stop_holder, bt = _start_broker(tmp_path)
    s_a = Settings(connect_url=url, connect_device_name="Desktop-A", connect_gpu_host=True)
    s_b = Settings(connect_url=url, connect_device_name="Desktop-B")
    released: list = []
    closed: list = []
    toasts: list = []
    a = ConnectClient(s_a, device_name="Desktop-A", secret_path=tmp_path / "a.bin")
    fake_app = SimpleNamespace(settings=s_a, gpu_host=SimpleNamespace(close=lambda: closed.append(True)),
                               player=SimpleNamespace(toast=lambda *t: toasts.append(t)))
    a.set_host_release_handler(lambda host: (released.append(host), App._on_host_release(fake_app, host)))
    b = ConnectClient(s_b, device_name="Desktop-B", secret_path=tmp_path / "b.bin")
    try:
        ch_a = a.request_auth_challenge("sign_in")
        assert a.login_google_token(make_id_token(nonce=ch_a), ch_a)["ok"]
        assert _wait_until(lambda: a.connected and (a.status()["host"] or {}).get("device_id") == a.device_id)
        assert "p2p_allowed" not in a.current_caps()
        a.set_pair_confirm_handler(lambda req: a.respond_pair_confirm(req["req_id"], True))
        assert b.pair_with_code(a.create_pair_code()["code"])["ok"]
        assert _wait_until(lambda: b.connected and (b.status()["host"] or {}).get("device_id") == a.device_id)

        s_b.update({"connect_gpu_host": True})
        b.update_caps(host_takeover=True)
        assert _wait_until(lambda: bool(released))
        assert released[0]["device_id"] == b.device_id and released[0]["name"] == "Desktop-B"
        assert s_a.connect_gpu_host is False and closed == [True]
        assert toasts and "Desktop-B" in toasts[0][0]
        assert _wait_until(lambda: (a.status()["host"] or {}).get("device_id") == b.device_id)
        dev_a = next(d for d in b.devices_snapshot() if d["device_id"] == a.device_id)
        assert _wait_until(lambda: next(d for d in b.devices_snapshot()
                                        if d["device_id"] == a.device_id)["caps"]["gpu_host"] is False)
        assert dev_a["online"] is True
    finally:
        b.stop()
        a.stop()
        _stop_broker(stop_holder, bt)


def test_delete_account_needs_a_fresh_google_sign_in(tmp_path):
    url, stop_holder, bt = _start_broker(tmp_path)
    a = ConnectClient(Settings(connect_url=url, connect_device_name="Desktop-A"), device_name="Desktop-A",
                      secret_path=tmp_path / "a.bin")
    try:
        ch_a = a.request_auth_challenge("sign_in")
        assert a.login_google_token(make_id_token(nonce=ch_a), ch_a)["ok"]
        assert _wait_until(lambda: a.connected)
        ch_del1 = a.request_auth_challenge("delete")
        with pytest.raises(ConnectError):  # an old sign-in is not enough to delete the account
            a.delete_account(make_id_token(iat=time.time() - 3600, nonce=ch_del1), ch_del1)
        ch_del2 = a.request_auth_challenge("delete")
        assert a.delete_account(make_id_token(nonce=ch_del2), ch_del2)["t"] == "ok"
        assert not (tmp_path / "a.bin").exists() or a.device_id is None
        assert _wait_until(lambda: not a.connected)
        accounts = list((tmp_path / "broker_data" / "accounts").glob("*.json"))
        assert accounts == [], accounts
    finally:
        a.stop()
        _stop_broker(stop_holder, bt)


def test_desktop_retains_track_until_remote_queue_arrives():
    from threading import RLock

    from xmusic.player import Player

    player = Player.__new__(Player)
    player._lock = RLock()
    player._remote_display = None
    state = {"track_id": "right", "index": 0}
    old_queue = {"items": [{"video_id": "other", "title": "Other"},
                           {"video_id": "right", "title": "Correct", "duration_ms": 180_000}]}
    (track, position, duration), index, matches = player._remote_display_track(state, old_queue, None, 45)
    assert (track.title, position, duration, index, matches) == ("Correct", 45, 180, 1, True)

    state["track_id"] = "next"
    (track, position, duration), index, matches = player._remote_display_track(state, old_queue, None, 2)
    assert (track.title, position, duration, index, matches) == ("Correct", 45, 180, -1, False)

    updated = {"items": [{"video_id": "next", "title": "Next", "duration_ms": None}]}
    state["playback_meta"] = {"duration_ms": 250_000}
    (track, position, duration), index, matches = player._remote_display_track(state, updated, None, 2)
    assert (track.title, position, duration, index, matches) == ("Next", 2, 250, 0, True)
