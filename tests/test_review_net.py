"""Regression tests for the December 2026 review items 1, 2, 3, 6, 38 and 40.

See docs/REVIEW-2026-12-security-stability.md for the item numbers. Everything here is a fake: a python child
instead of deno, a local WebSocket instead of the broker, a plain object instead of the audio engine. No test touches
a real service.
"""
from __future__ import annotations

import asyncio
import ctypes
import json
import subprocess
import sys
import threading
import time
from pathlib import Path
from types import SimpleNamespace

import pytest
from websockets.asyncio.server import serve

from xmusic import player as player_mod
from xmusic import secure_store
from xmusic.connect.client import ConnectClient
from xmusic.player import Player
from xmusic.providers import resolver as R
from xmusic.secure_store import SecretFile, protect, unprotect
from xmusic.settings import Settings
from xmusic.track import Track

# The requirement as written in the brief, not the constant it is implemented with.
QUEUE_WINDOW = 200
QUEUE_MAX_BYTES = 200 * 1024


def _wire_size(obj: dict) -> int:
    return len(json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))


# -- helpers ----------------------------------------------------------------------------------------------------------
def _wait_until(pred, timeout=10.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return True
        time.sleep(0.02)
    return bool(pred())


def _track(i: int) -> Track:
    """A realistic queue item: the review measured ~330 B each with real YouTube Music fields."""
    return Track(
        video_id=f"dQw4w9WgXc{i:02d}",
        title=f"Song number {i}: a fairly long but realistic track title",
        artists=["Some Artist Name", "A Featured Artist"],
        artist_ids=["UC" + "s" * 22, "UC" + "f" * 22],
        album="A Realistic Album Title For Testing",
        duration=213.0,
        thumbnail="https://lh3.googleusercontent.com/abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJK-"
                  "mnopqrstuvwxyz0123456789ABCDEFGHIJK=w544-h544-l90-rj",
    )


def _big_queue(n: int = 1000) -> list[Track]:
    return [_track(i) for i in range(n)]


class _FakeConn:
    """Stands in for ConnectClient: records what the player would publish."""

    connected = True
    buffering_clock = False
    playback_metadata = False
    is_active_device = True
    is_remote_active = False

    def __init__(self) -> None:
        self.published: list[tuple[dict, dict | None]] = []

    def publish_state_async(self, patch, queue=None, **_kwargs):
        self.published.append((patch, queue))

    def publish_state(self, patch, queue=None, **_kwargs):
        self.published.append((patch, queue))


def _player_with_queue(tracks: list[Track], index: int) -> tuple[Player, _FakeConn]:
    player = Player.__new__(Player)
    player._lock = threading.RLock()
    player.queue = list(tracks)
    player.index = index
    player.context = "playlist"
    player.inst_on = False
    player._last_checkpoint = 0.0
    player._last_connect_buffering = False
    player._last_connect_metadata = None
    player._queue_offset = 0
    player.settings = SimpleNamespace(audio_quality="auto")
    player.engine = SimpleNamespace(transport_position=lambda: 0, playing=False, volume=0.8, buffering=False)
    player.connect = _FakeConn()
    return player, player.connect


# -- item 1: a silent solver must not block the caller forever --------------------------------------------------------
SILENT_SOLVER = "import sys, time\nsys.stdin.readline()\ntime.sleep(5)\n"


def test_solver_rpc_has_a_deadline_and_restarts(tmp_path, monkeypatch):
    spawned: list[dict] = []
    real_popen = subprocess.Popen

    def fake_popen(cmd, **kw):
        spawned.append(dict(kw))
        # The deno command line is irrelevant here: run a child that reads a line and then goes silent.
        return real_popen([sys.executable, "-c", SILENT_SOLVER], **{**kw, "creationflags": 0})

    monkeypatch.setattr(R.subprocess, "Popen", fake_popen)
    monkeypatch.setattr(R.WarmJsSolver, "_script_paths",
                        lambda self: ("deno", tmp_path / "lib.js", tmp_path / "core.js"))
    monkeypatch.setattr(R, "SOLVER_TIMEOUT_S", 1.0)

    solver = R.WarmJsSolver()
    try:
        started = time.monotonic()
        with pytest.raises(TimeoutError):
            solver._rpc({"id": 1, "player_key": "k", "requests": []})
        assert time.monotonic() - started < 3.0, "the RPC waited for the solver instead of its deadline"
        assert solver._proc is None, "a timed-out solver must be dropped"
        assert spawned[0]["stderr"] == subprocess.DEVNULL, "an undrained stderr pipe can block the child forever"

        # The next call must not talk to the wedged child: it starts a fresh process.
        with pytest.raises(TimeoutError):
            solver.solve("k", lambda: "player js", [{"type": "n", "challenges": ["c"]}])
        assert len(spawned) == 2
    finally:
        solver.close()


# -- item 38: audio URLs get the same host/scheme check as video ones ------------------------------------------------
def test_audio_formats_must_be_https_googlevideo():
    good = "https://rr1---sn-abc123.googlevideo.com/videoplayback?itag=251"
    data = {
        "playabilityStatus": {"status": "OK"},
        "videoDetails": {"videoId": "v1", "lengthSeconds": "180"},
        "streamingData": {"adaptiveFormats": [
            {"itag": 251, "mimeType": 'audio/webm; codecs="opus"', "bitrate": 130000, "url": good},
            {"itag": 140, "mimeType": 'audio/mp4; codecs="mp4a.40.2"', "bitrate": 129000,
             "url": "https://evil.example.com/audio140"},
            {"itag": 141, "mimeType": 'audio/mp4; codecs="mp4a.40.2"', "bitrate": 256000,
             "url": "http://rr2---sn-abc123.googlevideo.com/videoplayback?itag=141"},
        ]},
    }
    res = R.StreamResolver()
    info = res._decode_formats("visionos", data, "UA", None)
    assert [f["format_id"] for f in info["formats"]] == ["251"]
    assert info["formats"][0]["url"] == good

    # Nothing left after the check: the caller falls back to yt-dlp instead of playing a foreign URL.
    data["streamingData"]["adaptiveFormats"] = data["streamingData"]["adaptiveFormats"][1:]
    with pytest.raises(RuntimeError):
        res._decode_formats("visionos", data, "UA", None)


# -- item 2: a broker that drops the session right after connecting must be backed off from --------------------------
def _start_dropping_broker():
    """A local WebSocket broker that answers the first message with an error and closes the session.

    That is what the real broker does on a rejected hello or an oversized message. A silent close would take the
    client's 12 s RPC timeout to notice, which would hide the reconnect delays under test."""
    stamps: list[float] = []
    ready = threading.Event()
    holder: dict = {}

    def runner() -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)

        async def handler(ws):
            stamps.append(time.monotonic())
            try:
                msg = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
                await ws.send(json.dumps({"t": "error", "re": msg.get("id"), "code": "bad_hello",
                                          "message": "rejected"}))
            except Exception:  # noqa: BLE001
                pass
            try:
                await ws.close(1011, "closing after auth")
            except Exception:  # noqa: BLE001
                pass

        async def main() -> None:
            stop = asyncio.Event()
            holder["loop"] = loop
            holder["stop"] = stop
            server = await serve(handler, "127.0.0.1", 0, max_size=256 * 1024, ping_interval=None)
            holder["server"] = server
            holder["port"] = server.sockets[0].getsockname()[1]
            ready.set()
            await stop.wait()
            server.close()
            await server.wait_closed()

        loop.run_until_complete(main())
        loop.close()

    thread = threading.Thread(target=runner, name="dropping-broker", daemon=True)
    thread.start()
    assert ready.wait(timeout=5.0), "fake broker failed to start"
    return holder["port"], stamps, holder, thread


def _stop_dropping_broker(holder: dict, thread: threading.Thread) -> None:
    loop, stop = holder.get("loop"), holder.get("stop")
    if loop is not None and stop is not None and not loop.is_closed():
        loop.call_soon_threadsafe(stop.set)
    thread.join(timeout=5.0)


def test_reconnect_delays_grow_when_the_broker_drops_after_connect(tmp_path, monkeypatch):
    monkeypatch.setattr("xmusic.connect.client.RECONNECT_DELAYS", (0.2, 0.4, 0.8, 1.6, 3.2))
    port, stamps, holder, thread = _start_dropping_broker()
    secret = tmp_path / "connect.bin"
    SecretFile(secret).save({"device_token": "tok", "device_id": "d1", "account_id": "a1"})
    client = ConnectClient(Settings(connect_url=f"ws://127.0.0.1:{port}/v1/ws", connect_device_name="Test"),
                           device_name="Test", secret_path=secret)
    try:
        client.start()
        assert _wait_until(lambda: len(stamps) >= 4, timeout=15.0), f"only {len(stamps)} connection attempts"
    finally:
        client.stop()
        _stop_dropping_broker(holder, thread)

    gaps = [b - a for a, b in zip(stamps, stamps[1:])]
    assert len(gaps) >= 3
    assert gaps[0] < gaps[1] < gaps[2], gaps  # 0.2, 0.4, 0.8 plus jitter
    assert gaps[2] > gaps[0] * 2, gaps


# -- item 3: the published queue window fits the message cap and keeps the current index ------------------------------
def test_queue_window_fits_the_message_cap_and_keeps_the_current_index():
    player, conn = _player_with_queue(_big_queue(1000), index=620)
    player._publish_connect(include_queue=True)
    patch, queue = conn.published[0]
    assert queue is not None

    assert len(queue["items"]) <= QUEUE_WINDOW
    assert _wire_size(queue) < QUEUE_MAX_BYTES, f"{_wire_size(queue)} bytes"
    message = {"t": "state.put", "base_rev": 0, "patch": patch, "queue": queue}
    assert _wire_size(message) < 256 * 1024, "the broker would close the socket"
    assert _wire_size(queue) < 256 * 1024

    # The other devices hold the window, so the index they get must point at the current track inside it.
    assert 0 <= patch["index"] < len(queue["items"])
    assert queue["items"][patch["index"]]["video_id"] == player.queue[player.index].video_id
    assert patch["index"] + queue["offset"] == 620
    assert queue["offset"] == 620 - 50


def test_queue_window_shrinks_and_keeps_the_current_track(monkeypatch):
    player, conn = _player_with_queue(_big_queue(1000), index=999)
    monkeypatch.setattr(player_mod, "QUEUE_MAX_BYTES", 4000)
    player._publish_connect(include_queue=True)
    patch, queue = conn.published[0]
    assert len(queue["items"]) < QUEUE_WINDOW
    assert _wire_size(queue) <= 4000
    assert queue["items"][patch["index"]]["video_id"] == player.queue[player.index].video_id
    assert patch["index"] + queue["offset"] == 999


# -- item 6: one bad checkpoint iteration must not stop the sync thread ---------------------------------------------
def test_checkpoint_loop_survives_an_exception(caplog):
    calls: list[int] = []

    class ExplodingConn:
        @property
        def connected(self):
            calls.append(1)
            if len(calls) == 1:
                raise RuntimeError("race while reconnecting")  # the real-world failure
            raise SystemExit  # only the test wants out of the infinite loop

    player = Player.__new__(Player)
    player.connect = ExplodingConn()
    with caplog.at_level("ERROR", logger="xmusic.player"), pytest.raises(SystemExit):
        player._checkpoint_loop()
    assert len(calls) == 2, "the loop died on the first exception"
    assert "connect checkpoint" in caplog.text


# -- item 40: secrets are written atomically and DPAPI round-trips ---------------------------------------------------
def test_blob_returns_its_buffer_so_the_caller_can_keep_it_alive():
    """The struct only carries a raw pointer: if the buffer is not handed back, the memory is freed while crypt32
    reads it (the old helper dropped it inside ``_blob``)."""
    payload = b"device-token-" + b"a" * 512
    blob, buf = secure_store._blob(payload)
    assert ctypes.sizeof(buf) == len(payload)
    junk = [bytearray(len(payload)) for _ in range(64)]  # the allocator would reuse the block if ``buf`` were gone
    assert len(junk) == 64
    assert ctypes.string_at(blob.pbData, blob.cbData) == payload


def test_protect_unprotect_round_trip():
    for payload in (b"x", b"device-token-" + b"a" * 200, b'{"device_token": "t", "profile": {"name": "\xd0\xbf"}}'):
        sealed = protect(payload)
        assert sealed != payload
        assert unprotect(sealed) == payload


def test_concurrent_secret_saves_never_leave_an_unreadable_file(tmp_path):
    path = tmp_path / "connect.bin"
    secret = SecretFile(path)
    secret.save({"device_token": "seed"})
    tokens = {f"tok{i}" for i in range(8)}
    errors: list[BaseException] = []

    def writer(i: int) -> None:
        try:
            for n in range(15):
                secret.save({"device_token": f"tok{i}", "index": n, "profile": {"name": "x" * 50}})
        except BaseException as e:  # noqa: BLE001 - any failure here fails the test
            errors.append(e)

    threads = [threading.Thread(target=writer, args=(i,), name=f"save-{i}", daemon=True) for i in range(8)]
    for t in threads:
        t.start()
    unreadable = []
    deadline = time.monotonic() + 5.0
    while any(t.is_alive() for t in threads) and time.monotonic() < deadline:
        if path.is_file():
            value = secret.load()  # a reader must always see a complete file
            if not (isinstance(value, dict) and value.get("device_token") in tokens):
                unreadable.append(value)
        time.sleep(0.002)
    for t in threads:
        t.join(timeout=10.0)
    assert not any(t.is_alive() for t in threads)
    assert errors == []
    assert unreadable == []
    final = secret.load()
    assert isinstance(final, dict) and final["device_token"] in tokens


def test_credential_save_oserror_is_logged_not_raised(tmp_path, caplog):
    class BrokenSecret:
        def save(self, value):
            raise OSError(13, "read-only profile")

    client = ConnectClient(Settings(), device_name="Test", secret_path=tmp_path / "connect.bin")
    client._secret = BrokenSecret()
    with caplog.at_level("WARNING", logger="xmusic.connect.client"):
        client.note_google_sub("google-sub-1")
        assert client.google_sub == "google-sub-1"  # the in-memory value survives a failed write
        client._save_creds({"device_token": "t", "account_id": "a", "google_sub": "google-sub-1"})
    assert client.google_sub == "google-sub-1"
    assert caplog.text.count("could not save Connect credentials") == 2


def test_playback_stops_after_three_failed_tracks_in_a_row_instead_of_skipping_the_queue():
    """Offline every track fails within seconds; skipping on each error ran through the whole queue."""
    from types import SimpleNamespace

    from xmusic import player as P

    calls = {"go": [], "toast": [], "publish": 0}
    p = SimpleNamespace(_failed_in_row=0, index=0, queue=[object()] * 10, _lock=threading.RLock(),
                        toast=lambda msg, kind="info": calls["toast"].append(kind),
                        _go=lambda i: calls["go"].append(i), _presence=lambda: None)
    p._publish_connect = lambda: calls.__setitem__("publish", calls["publish"] + 1)
    bad = SimpleNamespace(error="network", track=SimpleNamespace(title="t"))
    for i in range(3):
        p.index = i
        P.Player._on_ended(p, bad)
    assert calls["go"] == [1, 2]  # two skips, then it stops on the third failure
    assert calls["publish"] == 1 and p._failed_in_row == 0

    p.index = 5  # a track that plays through resets the count
    P.Player._on_ended(p, bad)
    P.Player._on_ended(p, None)
    assert p._failed_in_row == 0
