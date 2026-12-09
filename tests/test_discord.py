import time

from pypresence.types import ActivityType, StatusDisplayType

from xmusic.discord_rpc import DiscordPresence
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
