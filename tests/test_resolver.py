"""Tests for direct InnerTube StreamResolver, client health, SAPISIDHASH and WarmJsSolver (docs/ARCHITECTURE.md §3)."""
import time

from xmusic.providers.resolver import ClientHealth, StreamResolver, WarmJsSolver, sapisidhash


def test_sapisidhash_format():
    cookies = [{"name": "__Secure-3PAPISID", "value": "secret-papisid"}]
    val = sapisidhash(cookies, origin="https://music.youtube.com", now=1700000000)
    assert val is not None and val.startswith("SAPISIDHASH 1700000000_")
    assert len(val.split("_")[1]) == 40
    assert sapisidhash([], now=1700000000) is None


def test_client_health_demotes_on_three_failures_and_recovers():
    h = ClientHealth(threshold=3, cooldown_s=1800)
    t = 100.0
    h.record_fail("visionos", now=t)
    h.record_fail("visionos", now=t + 1)
    assert h.healthy("visionos", now=t + 2)
    h.record_fail("visionos", now=t + 2)
    assert not h.healthy("visionos", now=t + 10)
    assert h.healthy("visionos", now=t + 1805)


def test_path_b_falls_back_from_visionos_to_ios_producer():
    calls = []

    def fake_post(url, body, headers):
        client = body["context"]["client"]["clientName"]
        calls.append((url, client))
        if "visitor_id" in url:
            return {"responseContext": {"visitorData": "VISITOR123"}}, None
        if client == "VISIONOS":
            raise RuntimeError("not a bot")
        return {
            "playabilityStatus": {"status": "OK"},
            "videoDetails": {"videoId": "vid1", "lengthSeconds": "180"},
            "streamingData": {
                "adaptiveFormats": [
                    {"itag": 140, "mimeType": 'audio/mp4; codecs="mp4a.40.2"', "bitrate": 129000,
                     "audioSampleRate": "44100", "contentLength": "2900000", "url": "https://rr1---sn-abc.googlevideo.com/videoplayback?itag=140"},
                ],
            },
        }, None

    res = StreamResolver(http_post=fake_post)
    info = res.extract("vid1")
    assert info["client"] == "ios_producer"
    assert info["formats"][0]["format_id"] == "140"
    assert info["formats"][0]["url"] == "https://rr1---sn-abc.googlevideo.com/videoplayback?itag=140"
    assert any(c == "VISIONOS" for _, c in calls) and any(c == "IOS_PRODUCER" for _, c in calls)


def test_path_b_skips_demoted_client():
    seen = []

    def fake_post(url, body, headers):
        client = body["context"]["client"]["clientName"]
        if "visitor_id" in url:
            return {"responseContext": {"visitorData": "V1"}}, None
        seen.append(client)
        if client == "VISIONOS":
            raise RuntimeError("blocked")
        return {
            "playabilityStatus": {"status": "OK"},
            "videoDetails": {"videoId": "vid2", "lengthSeconds": "60"},
            "streamingData": {
                "adaptiveFormats": [
                    {"itag": 140, "mimeType": 'audio/mp4; codecs="mp4a.40.2"', "bitrate": 128000,
                     "url": "https://rr1---sn-abc.googlevideo.com/videoplayback?itag=140"},
                ],
            },
        }, None

    res = StreamResolver(http_post=fake_post)
    for _ in range(3):
        res.extract("vid2")
    assert seen.count("VISIONOS") == 3
    seen.clear()
    res.extract("vid2")
    assert seen == ["IOS_PRODUCER"]


def test_ad_wait_sets_available_at():
    seen_headers = {}

    def fake_post(url, body, headers):
        if "visitor_id" in url:
            return {"responseContext": {"visitorData": "V2"}}, None
        seen_headers.update(headers)
        return {
            "playabilityStatus": {"status": "OK"},
            "videoDetails": {"videoId": "vid_ad", "lengthSeconds": "100"},
            "adPlacements": [{
                "adPlacementRenderer": {
                    "config": {"adTimeOffset": {"offsetStartMilliseconds": 0}},
                    "renderer": {"linearAdSequenceRenderer": {"linearAds": [{"instreamVideoAdRenderer": {"skipOffsetMilliseconds": 5000}}]}},
                }
            }],
            "streamingData": {
                "adaptiveFormats": [
                    {"itag": 251, "mimeType": 'audio/webm; codecs="opus"', "bitrate": 145000,
                     "audioSampleRate": "48000", "contentLength": "123456", "url": "https://rr1---sn-abc.googlevideo.com/videoplayback?itag=251"},
                ],
            },
        }, None

    t0 = time.time()
    res = StreamResolver(http_post=fake_post)
    info = res.extract("vid_ad")
    assert info["available_at"] >= t0 + 4.5
    assert seen_headers.get("X-Goog-Visitor-Id") == "V2"


def test_path_a_uses_cookies_and_solves_cipher_and_n():
    class FakeSolver:
        def solve(self, player_key, get_player_js, requests):
            assert "abcd1234" in player_key
            resps = []
            for r in requests:
                if r["type"] == "n":
                    resps.append({"type": "result", "data": {c: f"solved_{c}" for c in r["challenges"]}})
                else:
                    resps.append({"type": "result", "data": {c: f"sig_{c}" for c in r["challenges"]}})
            return resps

    posts = []

    def fake_get(url, headers):
        if "iframe_api" in url:
            return rb"var scriptUrl = 'https:\/\/www.youtube.com\/s\/player\/abcd1234\/www-widgetapi.vflset\/www-widgetapi.js';"
        return b"var _yt = {signatureTimestamp: 20123};"

    def fake_post(url, body, headers):
        posts.append((url, body, headers))
        return {
            "playabilityStatus": {"status": "OK"},
            "videoDetails": {"videoId": "prem1", "lengthSeconds": "200"},
            "streamingData": {
                "adaptiveFormats": [
                    {
                        "itag": 774,
                        "mimeType": 'audio/webm; codecs="opus"',
                        "bitrate": 263000,
                        "audioSampleRate": "48000",
                        "contentLength": "6500000",
                        "signatureCipher": "sp=sig&s=RAW_SIG&url=https%3A%2F%2Frr1---sn-abc.googlevideo.com%2Fvideoplayback%3Fn%3DRAW_N%26itag%3D774",
                    },
                ],
            },
        }, None

    res = StreamResolver(solver=FakeSolver(), http_get=fake_get, http_post=fake_post)
    cookies = [{"name": "__Secure-3PAPISID", "value": "papisid-val"}]
    info = res.extract("prem1", cookies=cookies, want_premium=True)
    assert info["client"] == "web_music"
    url = info["formats"][0]["url"]
    assert "sig=sig_RAW_SIG" in url and "n=solved_RAW_N" in url
    assert posts[0][2]["Authorization"].startswith("SAPISIDHASH ")


def test_warm_js_solver_real_deno_lifecycle():
    solver = WarmJsSolver()
    try:
        resp = solver._rpc({"id": 1, "player_key": "", "player": "invalid js", "requests": []})
        assert resp.get("id") == 1
    finally:
        solver.close()


def test_original_captions_exclude_automatic_and_other_languages():
    from xmusic.providers.resolver import _original_caption_tracks

    curated = {"languageCode": "ja"}
    renderer = {"captionTracks": [
        {"languageCode": "es"}, {"languageCode": "ja", "kind": "asr"},
        {"languageCode": "ja", "vssId": "a.ja"}, curated,
    ]}
    response = {"captions": {"playerCaptionsTracklistRenderer": renderer}}
    assert _original_caption_tracks(response) == [curated]
    renderer["captionTracks"].remove(curated)
    assert _original_caption_tracks(response) == []


def test_licensed_lyrics_take_precedence_over_video_captions():
    from threading import Lock
    from types import SimpleNamespace

    from xmusic.providers.ytmusic import YTMusicProvider

    provider = YTMusicProvider.__new__(YTMusicProvider)
    provider._lyrics_lock = Lock()
    provider._lyrics_api = SimpleNamespace(get_lyrics=lambda _, timestamps: {
        "lyrics": [SimpleNamespace(text="First line", start_time=100, end_time=250)],
        "source": "LyricFind",
        "hasTimestamps": timestamps,
    })

    def unexpected_captions(*_):
        raise AssertionError("The lyrics source already supplied a result")

    provider.track_captions = unexpected_captions
    assert provider.track_subtitles("eWSrYT9zC-s", "", "MPLY123") == {
        "kind": "lyrics",
        "source": "LyricFind",
        "text": "First line",
        "cues": [{"startMs": 100, "endMs": 250, "text": "First line"}],
    }


def test_maximum_checks_later_profiles_even_after_cooldown(monkeypatch):
    res = StreamResolver()
    seen = []

    def player(name, *_):
        seen.append(name)
        itag = 774 if name == "tv" else 251
        data = {"streamingData": {"adaptiveFormats": [
            {"itag": itag, "mimeType": 'audio/webm; codecs="opus"', "url": "https://rr1---sn-abc.googlevideo.com/videoplayback?itag=251"},
        ]}}
        return data, "test", None

    monkeypatch.setattr(res, "_call_player", player)
    for _ in range(3):
        res.health.record_fail("tv")
    cookies = [{"name": "__Secure-3PAPISID", "value": "test"}]
    assert res.extract("track", cookies=cookies)["formats"][0]["format_id"] == "251"
    assert res.extract("track", cookies=cookies, prefer_maximum=True)["formats"][0]["format_id"] == "774"
    assert seen == ["web_music", "web_music", "tv"]
