from xmusic.downloads import Downloads, ListenMeter
from xmusic.track import Track


def test_audible_time_excludes_pauses_seeks_and_duplicates():
    meter = ListenMeter()
    assert not meter.tick(1, 0, 8, True, 1)
    assert not meter.tick(1, 100, 8, True, 2)
    assert not meter.tick(1, 101, 8, False, 3)
    assert not meter.tick(1, 101, 8, True, 9)
    assert [meter.tick(1, 101+i, 8, True, 9+i) for i in range(1, 6)] == [False]*3 + [True, False]
    assert not meter.tick(2, 0, 8, True, 15)


def test_playlist_offline_persistence_and_partial_results(tmp_path):
    d = Downloads(tmp_path / "store")
    d.configure(folder=tmp_path)
    src = tmp_path / "Band - Title.mp3"
    src.write_bytes(b"fixture")
    tracks = [Track("../../a", "Title", ["Band"]), Track("missing", "no")]
    assert d.save(tracks * 2, "p", "List") == {"saved": 1, "total": 2}
    src.unlink()
    d = Downloads(d.root)
    assert d.path("../../a").parent == d.root
    assert d.path("../../a").read_bytes() == b"fixture"
    assert d.snapshot()["lists"] == [{"title":"List", "ids":["../../a"]}]
    d.remove("../../a")
    assert not d.snapshot()["lists"] and not d.snapshot()["saved"]


def test_smart_threshold_ranking_pin_and_removal(tmp_path, monkeypatch):
    d = Downloads(tmp_path / "store")
    d.configure(folder=tmp_path)
    d.data["smart"] = True
    monkeypatch.setattr("xmusic.downloads.SMART_BYTES", 4)
    a, b = Track("a", "A"), Track("b", "B")
    for t in (a, b):
        (tmp_path / (t.video_id + ".webm")).write_bytes(b"test")
        for _ in range(3):
            d.record(t)
            assert not d.path(t.video_id)
    d.record(a)
    assert d.path("a")
    d.record(b)
    d.record(b)
    assert d.path("b") and not d.path("a")
    d.save([b])
    d.refresh()
    assert d.path("a") and d.path("b")
    d.remove("a")
    d.refresh()
    assert not d.path("a") and d.path("b")


def test_offline_cache_never_resolves_or_uses_network(tmp_path, monkeypatch):
    from xmusic.cache import RamTrackCache
    import threading

    d = Downloads(tmp_path / "store")
    d.configure(folder=tmp_path)
    song = Track("local", "Local")
    (tmp_path / "local.webm").write_bytes(b"fixture")
    d.save([song])
    cache = RamTrackCache(lambda *_: None, "", lambda: 1)
    cache.downloads = d
    done = threading.Event()
    received = []

    def fake_start(decoder):
        received.append((decoder._store.read(0, 7), decoder.refresh_url, decoder.stream.codec))
        done.set()

    monkeypatch.setattr("xmusic.cache.StreamDecoder.start", fake_start)
    cache.ensure(song)
    assert done.wait(3)
    assert received == [(b"fixture", None, "Offline")]
    cache.clear()


def test_duplicates_ambiguous_names_and_disabled_history(tmp_path):
    d = Downloads(tmp_path / "store")
    d.configure(folder=tmp_path)
    song = Track("abc", "Title", ["Band"])
    d.record(song)
    assert not d.history
    for folder in ("a", "b"):
        (tmp_path / folder).mkdir()
        (tmp_path / folder / "Band - Title.webm").write_bytes(b"fixture")
    assert d.save([song])["saved"] == 0
    (tmp_path / "abc.webm").write_bytes(b"correct")
    assert d.save([song])["saved"] == 1
    assert d.path("abc").read_bytes() == b"correct"


def test_storage_limit_snapshot_clamp_and_smart_budget(tmp_path):
    d = Downloads(tmp_path / "store")
    d.configure(folder=tmp_path, max_bytes=2 * 1024**3)
    assert d.snapshot()["maxBytes"] == 2 * 1024**3
    d.configure(max_bytes=1)
    assert d.snapshot()["maxBytes"] == 100 * 1024**2
    d.configure(max_bytes=99 * 1024**3)
    assert d.snapshot()["maxBytes"] == 10 * 1024**3

    # A tiny persisted budget keeps only the newest smart track; manual copies are never evicted.
    d.data["smart"] = True
    d.data["max_bytes"] = 4
    a, b = Track("a", "A"), Track("b", "B")
    for t in (a, b):
        (tmp_path / (t.video_id + ".mp3")).write_bytes(b"test")
    for _ in range(4):
        d.record(a)
    assert d.path("a")
    for _ in range(5):
        d.record(b)
    assert d.path("b") and not d.path("a")
    d.save([a])
    d.refresh()
    assert d.path("a") and d.path("b")


def test_expired_history_evicts_only_automatic_copies(tmp_path, monkeypatch):
    d = Downloads(tmp_path / "store")
    d.configure(folder=tmp_path)
    d.data["smart"] = True
    instant = [100]
    monkeypatch.setattr("xmusic.downloads.time.time", lambda: instant[0])
    a, b, c = Track("a", "a"), Track("b", "b"), Track("c", "c")
    for t in (a, b, c):
        (tmp_path / (t.video_id + ".mp3")).write_bytes(b"test")
        for _ in range(4):
            d.record(t)
    d.save([b])
    # Hysteresis: track c gets 1 play inside the new 30-day window and must stay saved.
    instant[0] += 25 * 86400
    d.record(c)
    instant[0] += 6 * 86400
    d.refresh()
    assert not d.path("a") and d.path("b") and d.path("c")

    # Startup cleanup: restarting after c also ages past 30 days evicts c automatically.
    instant[0] += 26 * 86400
    restarted = Downloads(d.root)
    assert not restarted.path("c") and restarted.path("b")
