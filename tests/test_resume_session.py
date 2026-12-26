"""Continue where the account stopped (track, moment, queue) from the broker, paused; nothing runs idle.

The broker keeps the account's state and queue and freezes the position when the playing device goes away
(docs/ARCHITECTURE.md §6.4, §6.7). On a cold start the PC takes them over without playing; reconnects never
re-adopt; another online device that holds the session wins; a paused player sends nothing to the broker.
"""
import threading
import time
from types import SimpleNamespace

import pytest

from xmusic import player as P
from xmusic.track import Track


def _item(i: int, dur_ms: int = 200_000) -> dict:
    return {"video_id": f"vid{i:05d}", "title": f"Song {i}", "artists": ["A"], "artist_ids": ["UCx"], "album": None,
            "duration_ms": dur_ms, "thumb": "https://lh3.googleusercontent.com/" + "x" * 120 + f"{i}=w60-h60"}


def _fake(queue=None, remote=False):
    calls = []
    p = SimpleNamespace(queue=list(queue or []), _lock=threading.RLock(), _is_remote=lambda: remote,
                        _track_from_connect=P.Player._track_from_connect)
    p.play_list = lambda *a, **k: calls.append((a, k))
    return p, calls


def test_cold_start_continues_the_track_and_moment_paused_without_rewinding():
    p, calls = _fake()
    state = {"track_id": "vid00003", "index": 3, "position_ms": 73_120, "is_playing": False}
    P.Player._adopt_server_session(p, state, {"context": "playlist:PLx", "items": [_item(i) for i in range(10)]})
    (args, kw), = calls
    tracks, idx, ctx = args
    assert [t.video_id for t in tracks][3] == "vid00003" and idx == 3 and ctx == "playlist:PLx"
    assert kw["at_seconds"] == pytest.approx(73.12)  # exact: a repeated start must not drift back a second each time
    assert kw["play"] is False and kw["_local"] is True


def test_connect_item_drops_likes_row():
    t = P.Player._track_from_connect({**_item(1), "artists": ["shi-sen", 'Отметок "Нравится": 5 тыс.'],
                                      "artist_ids": ["UCs", ""]})
    assert t.artists == ["shi-sen"] and t.artist_ids == ["UCs"]


def test_metadata_refresh_repairs_legacy_localized_track():
    track = Track("v1", "Shinka", ["Адо"], artist_ids=["UC5D"], duration=206.0, thumbnail="old")
    calls = []

    class Provider:
        def track_info(self, vid):
            return {"videoId": vid, "title": "シンカ - Shinka", "artists": ["Ado"], "artistIds": ["UC5D"],
                    "album": None, "albumId": None, "duration": None, "thumb": None}

    p = SimpleNamespace(provider=Provider(), queue=[track], _lock=threading.RLock(), current_track=lambda: track,
                        _presence=lambda: calls.append("presence"),
                        _publish_connect=lambda **kw: calls.append(("connect", kw.get("include_queue"))))
    P.Player._refresh_metadata(p, track)
    deadline = time.time() + 2
    while not calls and time.time() < deadline:
        time.sleep(0.01)
    assert track.artists == ["Ado"] and track.artist_ids == ["UC5D"]
    assert track.title == "シンカ - Shinka" and track.duration == 206.0 and track.thumbnail == "old"
    assert calls == ["presence", ("connect", True)]


def test_index_mismatch_falls_back_to_the_track_id():
    p, calls = _fake()
    P.Player._adopt_server_session(p, {"track_id": "vid00007", "index": 2, "position_ms": 1000},
                                   {"items": [_item(i) for i in range(10)]})
    assert calls[0][0][1] == 7


@pytest.mark.parametrize("case", ["local_queue", "remote_holds_it", "no_track", "track_not_in_queue"])
def test_nothing_is_adopted_when_it_should_not_be(case):
    p, calls = _fake(queue=[Track("own", "own")] if case == "local_queue" else None, remote=case == "remote_holds_it")
    state = {"track_id": None if case == "no_track" else ("zzz" if case == "track_not_in_queue" else "vid00001"),
             "position_ms": 5000}
    P.Player._adopt_server_session(p, state, {"items": [_item(i) for i in range(3)]})
    assert calls == []


def test_a_track_that_had_played_to_its_end_starts_over():
    p, calls = _fake()
    P.Player._adopt_server_session(p, {"track_id": "vid00000", "position_ms": 199_600},
                                   {"items": [_item(0, dur_ms=200_000)]})
    assert calls[0][1]["at_seconds"] == 0.0


def test_only_the_first_welcome_of_a_run_is_adopted(monkeypatch):
    started = []
    monkeypatch.setattr(P.threading, "Thread", lambda target, args, name, daemon: SimpleNamespace(
        start=lambda: started.append(args)))
    conn = SimpleNamespace(remote_device=lambda: None)
    p = SimpleNamespace(_server_session_checked=False, connect=conn, _lock=threading.RLock(), _adopt_server_session=None,
                        _is_remote=lambda: False, _log_remote_playback=lambda s: None, engine=None)
    state, queue = {"track_id": "vid00001"}, {"items": [_item(1)]}
    P.Player.handle_connect_remote_state(p, state, queue)
    P.Player.handle_connect_remote_state(p, state, queue)  # a reconnect: same welcome again
    P.Player.handle_connect_remote_state(p, state, None)  # a plain state push
    assert len(started) == 1


class _Stop(BaseException):
    pass


def test_a_paused_player_sends_nothing_to_the_broker(monkeypatch):
    """«Не шло вхолостую»: no checkpoints while nothing plays (only a real metadata change of the active device)."""
    published = []
    ticks = {"n": 0}

    def sleep(_s):
        ticks["n"] += 1
        if ticks["n"] > 200:  # 50 s of checkpoint ticks
            raise _Stop

    monkeypatch.setattr(P.time, "sleep", sleep)
    conn = SimpleNamespace(connected=True, buffering_clock=True, playback_metadata=True, is_active_device=True)
    meta = {"stream": {"codec": "opus"}}
    p = SimpleNamespace(connect=conn, _is_remote=lambda: False, engine=SimpleNamespace(playing=False, buffering=False),
                        _last_connect_buffering=False, _playback_metadata=lambda: meta,
                        _last_connect_metadata=meta, _last_checkpoint=0.0,
                        _publish_connect=lambda include_queue=False: published.append(include_queue))
    with pytest.raises(_Stop):
        P.Player._checkpoint_loop(p)
    assert published == []


def _window_player(n: int, index: int):
    p = object.__new__(P.Player)
    p._lock = threading.RLock()
    p.queue = [Track(f"vid{i:05d}", f"Song {i}", duration=200.0,
                     thumbnail="https://lh3.googleusercontent.com/" + "x" * 120 + f"{i}=w60-h60") for i in range(n)]
    p.index = index
    p.context = "playlist:PLx"
    p._queue_offset = 0
    return p


def test_a_thousand_track_queue_fits_the_message_cap_with_the_current_track_at_the_published_index():
    p = _window_player(1000, 640)
    payload = P.Player._connect_queue_payload(p)
    assert P._wire_size(payload) < 200 * 1024
    assert payload["items"][640 - p._queue_offset]["video_id"] == "vid00640"


def test_set_queue_to_another_device_is_windowed_too():
    sent = []
    p = _window_player(0, 0)
    p.connect = SimpleNamespace(send_cmd_async=lambda t, a: sent.append(a))
    p._is_remote = lambda: True
    tracks = [Track(f"vid{i:05d}", f"Song {i}", duration=200.0,
                    thumbnail="https://lh3.googleusercontent.com/" + "x" * 120) for i in range(1000)]
    P.Player.play_list(p, tracks, 700)
    (args,) = sent
    assert len(args["queue"]["items"]) <= P.QUEUE_WINDOW
    assert args["queue"]["items"][args["index"]]["video_id"] == "vid00700"
    assert P._wire_size({"t": "cmd", "args": args}) < 200 * 1024


def test_close_and_reopen_continues_from_the_broker_and_the_position_does_not_run_on(tmp_path):
    """End to end with a real broker: play, close the app, wait, open it again -> same track, same moment, paused."""
    from xmusic.connect.client import ConnectClient
    from xmusic.settings import Settings

    try:
        from tests.test_connect_client import _start_broker, _stop_broker, _wait_until
        from tests.test_connect_server import make_id_token
    except ImportError:
        from test_connect_client import _start_broker, _stop_broker, _wait_until
        from test_connect_server import make_id_token

    url, stop_holder, bt = _start_broker(tmp_path)
    s = Settings(connect_url=url, connect_device_name="Desktop")
    items = [_item(i) for i in range(10)]
    try:
        first = ConnectClient(s, device_name="Desktop", secret_path=tmp_path / "pc.bin")
        ch = first.request_auth_challenge("sign_in")
        assert first.login_google_token(make_id_token(nonce=ch), ch)["ok"]
        assert _wait_until(lambda: first.connected)
        first.publish_state({"track_id": "vid00004", "index": 4, "position_ms": 73_000, "is_playing": True},
                            queue={"context": "playlist:PLx", "items": items})
        assert _wait_until(lambda: first.snapshot_remote()[0].get("track_id") == "vid00004")
        time.sleep(0.5)  # half a second of playing
        first.stop()  # the app is closed while the song plays
        time.sleep(2.0)  # nothing may advance while no device plays

        welcomes = []
        second = ConnectClient(s, device_name="Desktop", secret_path=tmp_path / "pc.bin",
                               on_remote_state=lambda st, q: welcomes.append((st, q)) if q is not None else None)
        second.start()
        try:
            assert _wait_until(lambda: welcomes, timeout=10.0)
            state, queue = welcomes[0]
            assert state["is_playing"] is False
            assert 73_000 <= state["position_ms"] <= 73_000 + 1_500  # frozen at the close, not 2 s further
            assert [it["video_id"] for it in queue["items"]] == [it["video_id"] for it in items]

            p, calls = _fake()
            P.Player._adopt_server_session(p, state, queue)
            (args, kw), = calls
            assert args[1] == 4 and kw["play"] is False
            assert kw["at_seconds"] == pytest.approx(state["position_ms"] / 1000)
        finally:
            second.stop()
    finally:
        _stop_broker(stop_holder, bt)
