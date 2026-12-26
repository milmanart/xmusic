from xmusic.app import is_google_host
from xmusic.audio.decoder import StreamInfo
from xmusic.netspeed import NetSpeed
from xmusic.providers import ytmusic
from xmusic.providers.ytmusic import FORMATS, format_for, premium_offered
from xmusic.settings import Settings


def test_quality_formats():
    assert format_for("high").split("/")[:2] == ["774", "141"]  # the 256 kbps formats first, when YouTube offers them
    assert format_for("low").startswith("250")


def test_auto_follows_the_connection(monkeypatch):
    net = NetSpeed()
    monkeypatch.setattr(ytmusic, "NET", net)
    assert format_for("auto") == FORMATS["high"]  # nothing measured yet: aim high
    net.record(3_000_000, 2.0)  # 12 Mbit/s
    assert format_for("auto") == FORMATS["high"]
    net.stall()
    assert format_for("auto") == FORMATS["normal"]  # a stall makes it careful for a while
    slow = NetSpeed()
    slow.record(40_000 * 5, 5.0)  # 320 kbit/s
    monkeypatch.setattr(ytmusic, "NET", slow)
    assert format_for("auto") == FORMATS["low"]


def test_tiny_downloads_do_not_count():
    net = NetSpeed()
    net.record(10_000, 0.01)
    assert net.bps is None


def test_stream_label():
    assert StreamInfo(url="x", codec="opus", bitrate=255.7).label == "Opus 256"
    assert StreamInfo(url="x", codec="mp4a.40.2", bitrate=129.5).label == "AAC 130"


def test_audio_quality_setting_is_validated(tmp_path, monkeypatch):
    monkeypatch.setenv("APPDATA", str(tmp_path))
    s = Settings()
    s.audio_quality = "normal"  # value of older builds
    s.update({"volume": 0.5})
    assert s.audio_quality == "auto"


def test_premium_detected_from_offered_formats():
    free = [{"format_id": i} for i in ("139", "249", "250", "140", "251")]
    assert not premium_offered(free)
    assert premium_offered(free + [{"format_id": "774"}])
    assert not premium_offered(None)


def test_sign_in_window_stays_on_google():
    for ok in ("accounts.google.com", "myaccount.google.com", "consent.google.pl", "accounts.google.co.uk",
               "music.youtube.com", "www.youtube.com", "consent.youtube.com"):
        assert is_google_host(ok), ok
    for bad in ("google.com.evil.example", "accounts-google.com", "youtube.com.phish.ru", "evil.com",
                "googleusercontent.com.attacker.net", "notyoutube.com"):
        assert not is_google_host(bad), bad


def test_stream_details_for_the_quality_popup():
    best = StreamInfo(url="", codec="opus", bitrate=263.4, format_id="774")
    s = StreamInfo(url="x", codec="opus", bitrate=67.2, format_id="250", sample_rate=48000, tier="low", best=best)
    p = s.public()
    assert p["label"] == "Opus 67" and p["codec"] == "Opus" and p["kbps"] == 67 and p["hz"] == 48000
    assert p["mbHour"] == 30 and p["tier"] == "low" and not p["premium"]
    assert p["best"] == {"label": "Opus 263", "premium": True, "same": False}


def test_tracks_keep_artist_ids():
    from xmusic.track import Track

    t = Track.from_ytm({"videoId": "v1", "title": "Value", "artists": [{"name": "Ado", "id": "UC5D"}, {"name": "X"}]})
    assert t.artists == ["Ado", "X"] and t.artist_ids == ["UC5D", ""]
    # Russian YouTube subtitle in a watch playlist: ytmusicapi turns the likes row into a second artist.
    ru = Track.from_ytm({"videoId": "v1", "title": "Fly Me To The Moon - Claire", "artists": [
        {"name": "pixel Y (Y Pixel)", "id": "UCpix"}, {"name": 'Отметок "Нравится": 58 тыс.', "id": None}]})
    assert ru.artists == ["pixel Y (Y Pixel)"] and ru.artist_ids == ["UCpix"]
    # A queue saved earlier (resume.json / Connect) can still hold the count row in plain artist names.
    old = Track.from_dict({"videoId": "v2", "title": "Shinka", "artists": ["Адо", 'Отметок "Нравится": 77 тыс.'],
                           "artistIds": ["UC5D", ""]})
    assert old.artists == ["Адо"] and old.artist_ids == ["UC5D"]
    legacy = Track.from_dict({"videoId": "v3", "title": "Cover", "artists": ["shi-sen", 'Отметок "Нравится": 5 тыс.']})
    assert legacy.artists == ["shi-sen"] and legacy.artist_ids == []
    d = t.to_dict()
    assert d["artistIds"] == ["UC5D", ""] and Track.from_dict(d).artist_ids == ["UC5D", ""]
    assert Track.from_dict({"videoId": "v2", "artists": ["Old"]}).artist_ids == []  # queued by an older build


def test_a_cover_does_not_turn_premium_off(monkeypatch):
    """Covers and plain uploads (UGC) have no 256 kbps formats even for Premium: only the probe song may say «no»."""
    from xmusic.providers.ytmusic import PROBE_VIDEO, YTMusicProvider

    monkeypatch.setattr(ytmusic, "NET", NetSpeed())
    free = [{"format_id": "251", "url": "u", "acodec": "opus", "abr": 134.3}]
    prem = free + [{"format_id": "774", "url": "u", "acodec": "opus", "abr": 256.0}]
    infos = {"ugc": {"formats": free}, "atv": {"formats": prem}, PROBE_VIDEO: {"formats": prem}}
    prov = YTMusicProvider()
    monkeypatch.setattr(prov, "_info", lambda vid, **_: infos[vid])
    assert prov.probe_premium() is None and prov.premium is None  # signed out: nothing to ask
    prov._cookies = [{"name": "__Secure-3PAPISID", "value": "x"}]
    prov.resolve("ugc", "auto")
    assert prov.premium is None  # one cover says nothing about the account
    prov.resolve("atv", "auto")
    assert prov.premium is True
    prov.resolve("ugc", "auto")
    assert prov.premium is True  # stays: Premium does not vanish with the next cover
    assert prov.probe_premium() is True
    infos[PROBE_VIDEO] = {"formats": free}
    assert prov.probe_premium() is False and prov.premium is False  # only the probe song can say «no»
