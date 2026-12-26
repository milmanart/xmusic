import time

from pypresence.types import ActivityType, StatusDisplayType

from xmusic.discord_rpc import DiscordPresence, _pick_ipc_path
from xmusic.settings import Settings
from xmusic.track import Track


def presence(show_inst=True):
    s = Settings()
    s.discord_show_instrumental = show_inst
    return DiscordPresence(s)


def track():
    return Track("4D7u5KF7SP8", "Get Lucky", ["Daft Punk", "Pharrell Williams"], album="Random Access Memories",
                 duration=369.0, thumbnail="https://lh3.googleusercontent.com/abc=w120-h120-l90-rj")


def test_listening_payload_like_spotify():
    p = presence()._payload({"track": track(), "playing": True, "position": 60.0, "duration": 369.0,
                             "instrumental": False, "at": time.time()})
    assert p["activity_type"] == ActivityType.LISTENING
    assert p["status_display_type"] == StatusDisplayType.STATE  # member list: «Слушает Daft Punk, Pharrell Williams»
    assert p["details"] == "Get Lucky"
    assert p["state"] == "Daft Punk, Pharrell Williams"
    assert p["large_image"].endswith("=w544-h544-l90-rj")
    assert p["end"] - p["start"] == 369
    assert abs((time.time() - p["start"]) - 60) < 2
    assert p["buttons"][0]["url"] == "https://music.youtube.com/watch?v=4D7u5KF7SP8"


def test_instrumental_and_focus_badge():
    q = presence(show_inst=False)._payload({"track": track(), "playing": True, "position": 0.0, "duration": 369.0,
                                            "instrumental": True, "at": time.time()})
    assert "Фокус" not in q["state"]
    assert q["small_image"].endswith("/1576695864683139305.png")
    r = presence()._payload({"track": track(), "playing": True, "position": 0.0, "duration": 369.0,
                             "instrumental": True, "at": time.time()})
    assert "Фокус" in r["state"]
    assert r["small_image"] == "https://xmusic.milmanart.win/focus.png"
    assert r["small_text"] == "Режим фокуса · xMusic"


def test_pause_clears_and_resume_restores_timestamp():
    p = presence()
    p.show(track(), playing=True, position=45.0, duration=369.0, instrumental=False)
    assert p._want is not None and p._want["playing"] is True

    p.show(track(), playing=False, position=45.0, duration=369.0, instrumental=False)
    assert p._want is None

    p.show(track(), playing=True, position=45.0, duration=369.0, instrumental=False)
    assert p._want is not None and p._want["playing"] is True
    payload = p._payload(p._want)
    assert payload["end"] - payload["start"] == 369
    assert abs((time.time() - payload["start"]) - 45.0) < 2


def test_short_and_long_fields_are_valid_for_discord():
    t = Track("x", "A", ["B" * 300])
    p = presence()._payload({"track": t, "playing": True, "position": 0.0, "duration": None,
                             "instrumental": False, "at": time.time()})
    assert 2 <= len(p["details"]) <= 128
    assert 2 <= len(p["state"]) <= 128


def test_artistless_track_falls_back_to_details_display():
    t = Track("x", "Solo Title", [])
    p = presence()._payload({"track": t, "playing": True, "position": 0.0, "duration": None,
                             "instrumental": False, "at": time.time()})
    assert p["status_display_type"] == StatusDisplayType.DETAILS


def test_retry_timer_never_holds_the_app_open():
    """A non-daemon Timer kept xMusic alive up to 15 s after its window closed, so an update restart gave up."""
    import threading

    p = presence()
    before = {t.ident for t in threading.enumerate()}
    p._retry_in(30.0)
    timers = [t for t in threading.enumerate() if t.ident not in before and isinstance(t, threading.Timer)]
    assert timers and all(t.daemon for t in timers)
    for t in timers:
        t.cancel()


def test_retry_timer_replaces_previous_instead_of_accumulating():
    import threading

    p = presence()
    p._retry_in(30.0)
    first = p._retry_timer
    p._retry_in(30.0)
    second = p._retry_timer
    assert first is not second and not first.is_alive()
    second.cancel()


def test_disconnect_closes_rpc_even_when_clear_raises():
    class DeadRpc:
        closed = False

        def clear(self):
            raise RuntimeError("pipe closed")

        def close(self):
            self.closed = True

    p = presence()
    rpc = DeadRpc()
    p._rpc, p._client_id, p._shown, p._last_payload = rpc, "123", ("a", "b"), {"x": 1}
    p._disconnect()
    assert rpc.closed
    assert p._rpc is None and p._client_id is None and p._shown is None and p._last_payload is None


def test_ipc_path_picks_lowest_without_opening_pipes():
    """Phoenix uses one single-use discord-ipc-0 pipe; discovery must not probe/open candidates."""
    paths = [r"\\.\pipe\discord-ipc-2", r"\\.\pipe\discord-ipc-0", r"\\.\pipe\discord-ipc-10", r"\\.\pipe\other"]
    assert _pick_ipc_path(paths) == r"\\.\pipe\discord-ipc-0"
    assert _pick_ipc_path(paths, 2) == r"\\.\pipe\discord-ipc-2"
    assert _pick_ipc_path([]) is None
    assert _pick_ipc_path(paths, 9) is None


def test_failed_handshake_releases_event_loop():
    import asyncio
    from pypresence import Presence

    p = presence()
    rpc = Presence("123")
    try:
        p._rpc = rpc
        p._disconnect(clear=False)
        assert rpc.loop.is_closed()
    finally:
        rpc.loop.close()
        asyncio.set_event_loop(None)


def test_payload_start_is_stable_for_same_sample():
    import time

    p = presence()
    want = {"track": track(), "playing": True, "position": 60.0, "duration": 369.0,
            "instrumental": False, "at": time.time()}
    first = p._payload(want)
    time.sleep(0.02)
    second = p._payload(want)
    assert first["start"] == second["start"] and first["end"] == second["end"]
    assert first["end"] - first["start"] == 369


def test_clickable_urls_for_track_artist_and_album():
    t = Track(
        "4D7u5KF7SP8",
        "Get Lucky",
        ["Daft Punk", "Pharrell Williams"],
        album="Random Access Memories",
        album_id="MPREb_abc123",
        artist_ids=["UCln9P4Qm3-EAY4aiEPmRwEA", ""],
    )
    p = presence()._payload({"track": t, "playing": True, "position": 0.0, "duration": 369.0,
                             "instrumental": False, "at": time.time()})
    assert p["details_url"] == "https://music.youtube.com/watch?v=4D7u5KF7SP8"
    assert p["state_url"] == "https://music.youtube.com/channel/UCln9P4Qm3-EAY4aiEPmRwEA"
    assert p["large_url"] == "https://music.youtube.com/browse/MPREb_abc123"


def test_clickable_urls_playlist_album_and_fallbacks():
    playlist_album = Track(
        "4D7u5KF7SP8",
        "Track",
        ["Ado"],
        album="Utattemita",
        album_id="OLAK5uy_test123",
    )
    p = presence()._payload({"track": playlist_album, "playing": True, "position": 0.0, "duration": None,
                             "instrumental": False, "at": time.time()})
    assert p["large_url"] == "https://music.youtube.com/playlist?list=OLAK5uy_test123"
    assert p["state_url"] == "https://music.youtube.com/search?q=Ado"
    assert len(p["state_url"]) <= 256

    no_ids = Track("4D7u5KF7SP8", "Track", ["Daft Punk"], album="Discovery")
    p2 = presence()._payload({"track": no_ids, "playing": True, "position": 0.0, "duration": None,
                              "instrumental": False, "at": time.time()})
    assert p2["state_url"].startswith("https://music.youtube.com/search?q=")
    assert p2["large_url"].startswith("https://music.youtube.com/search?q=")
    assert len(p2["state_url"]) <= 256 and len(p2["large_url"]) <= 256

    no_album = Track("4D7u5KF7SP8", "Solo Title", [])
    p3 = presence()._payload({"track": no_album, "playing": True, "position": 0.0, "duration": None,
                              "instrumental": True, "at": time.time()})
    assert p3["state"] == "Фокус"
    assert "state_url" not in p3
    assert p3["large_url"] == no_album.url
