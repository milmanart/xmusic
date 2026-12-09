"""Tests for Phase D2 desktop audio engine: ByteStore, PyAVDecoder, buffer rules, hysteresis and next pre-render."""
import io
import threading
import time

import av
import numpy as np

from xmusic import render
from xmusic.audio.bytestore import ByteStore, ByteStoreFile
from xmusic.audio.decoder import StreamDecoder, StreamInfo
from xmusic.audio.engine import DualTrackAudioEngine
from xmusic.audio.track_audio import SR, RenderPlan, TrackAudio
from xmusic.settings import Settings
from xmusic.track import Track

from test_engine import make_track, run as run_engine


def _synth_encoded(fmt: str, codec: str, sr_in: int, seconds: float = 4.0) -> bytes:
    buf = io.BytesIO()
    with av.open(buf, mode="w", format=fmt) as out:
        st = out.add_stream(codec, rate=sr_in, layout="stereo")
        t = np.linspace(0, seconds, int(sr_in * seconds), endpoint=False)
        sig = (np.sin(2 * np.pi * 440 * t) * 12000).astype(np.int16)
        pcm = np.stack([sig, sig], axis=1)
        pos = 0
        step = st.codec_context.frame_size or 960
        while pos + step <= len(pcm):
            fr = av.AudioFrame.from_ndarray(pcm[pos : pos + step].reshape(1, -1), format="s16", layout="stereo")
            fr.sample_rate = sr_in
            fr.pts = pos
            for pkt in st.encode(fr):
                out.mux(pkt)
            pos += step
        for pkt in st.encode(None):
            out.mux(pkt)
    return buf.getvalue()


def test_bytestore_sparse_write_priority_and_seek():
    data = bytes(range(256)) * 4000  # ~1 MB
    store = ByteStore(len(data))
    store.write(512 * 1024, data[512 * 1024 : 768 * 1024])
    assert store.has(512 * 1024, 768 * 1024)
    assert not store.has(0, 1024)
    assert store.first_gap(0, len(data)) == (0, 512 * 1024)

    bio = ByteStoreFile(store)
    assert bio.seek(0, 2) == len(data)
    bio.seek(100)

    def feed_later():
        time.sleep(0.05)
        store.write(100, data[100:4196])

    th = threading.Thread(target=feed_later, daemon=True)
    th.start()
    got = bio.read(1024)
    assert got == data[100:1124]
    th.join(timeout=2)


def test_pyav_decoder_webm_and_mp4_in_ram():
    for fmt, codec, sr_in in (("webm", "libopus", 48000), ("ipod", "aac", 44100)):
        raw = _synth_encoded(fmt, codec, sr_in, seconds=3.5)
        store = ByteStore(len(raw))
        store.write(0, raw)
        store.mark_eof(len(raw))

        ta = TrackAudio(Track(fmt, fmt, duration=3.5), RenderPlan(1024 * 255, 5120, 2))
        dec = StreamDecoder(ta, StreamInfo(url="mem://test", duration=3.5, size=len(raw)), store=store)
        dec._run()
        assert ta.complete and not ta.error
        assert abs(ta.decoded / SR - 3.5) < 0.25
        assert np.max(np.abs(ta.orig[: ta.decoded])) > 1000
        assert ta.ready_ahead(0) == ta.decoded


def test_pyav_decoder_handles_seek_before_backfill():
    raw = _synth_encoded("webm", "libopus", 48000, seconds=4.0)
    store = ByteStore(len(raw))
    store.write(0, raw)
    store.mark_eof(len(raw))

    ta = TrackAudio(Track("seek", "seek", duration=4.0), RenderPlan(1024 * 255, 5120, 2))
    dec = StreamDecoder(ta, StreamInfo(url="mem://test", duration=4.0, size=len(raw)), store=store)
    dec.seek(int(2.5 * SR))
    dec._run()
    assert ta.complete and not ta.error
    assert ta.decoded > int(3.0 * SR)
    # Entire track including beginning got filled cleanly
    assert np.max(np.abs(ta.orig[int(2.6 * SR) : int(2.9 * SR)])) > 1000


def test_engine_start_buffer_and_smooth_underrun_pause():
    ta = TrackAudio(Track("buf", "buf", duration=20.0), RenderPlan(1024 * 255, 5120, 2))
    ramp = (np.arange(int(10 * SR)) % 30000).astype(np.int16) + 100
    pcm = np.stack([ramp, ramp], axis=1)

    eng = DualTrackAudioEngine()
    eng.volume = 1.0
    eng.load(ta)

    # 0.5 s (< 1.5 s): must stay silently buffering at pos 0
    ta.append(pcm[: int(0.5 * SR)])
    out0 = run_engine(eng, 2048)
    assert eng.buffering and eng.pos == 0 and np.all(out0 == 0)

    # Top up to 2.2 s (>= 1.5 s): playback starts
    ta.append(pcm[int(0.5 * SR) : int(2.2 * SR)])
    out1 = run_engine(eng, int(1.6 * SR))
    assert not eng.buffering and eng.pos == int(1.6 * SR)
    assert np.max(np.abs(out1[-512:])) > 0

    # Ahead is now 0.6 s; play 0.2 s -> ahead drops to 0.4 s (< 0.5 s): must enter smooth buffer pause
    out2 = run_engine(eng, int(0.4 * SR))
    assert eng.buffering and eng._buf_paused
    # Fade-out reached 0 and froze before hitting decoded end
    assert eng.pos < int(2.2 * SR)

    # Feed +1.5 s (now ~1.7 s ahead, still < 3.0 s resume threshold): stays paused
    ta.append(pcm[int(2.2 * SR) : int(3.7 * SR)])
    paused_pos = eng.pos
    out3 = run_engine(eng, 2048)
    assert eng.pos == paused_pos and np.all(out3 == 0)

    # Feed up to 6.0 s (>= 3.0 s ahead): resumes cleanly from exact paused position
    ta.append(pcm[int(3.7 * SR) : int(6.0 * SR)])
    out4 = run_engine(eng, 2048)
    assert not eng.buffering and not eng._buf_paused and eng.pos == paused_pos + 2048
    expected = pcm[paused_pos + 1000 : paused_pos + 2048].astype(np.float32) / 32768
    assert np.allclose(out4[1000:], expected, atol=1e-6)


def test_engine_instrumental_hysteresis():
    ta = make_track(seconds=20.0, overlap=2, ready=False)
    ta.complete = False  # simulate mid-stream track
    step = ta.plan.step
    assert step / SR > 1.2
    eng = DualTrackAudioEngine()
    eng.volume = 1.0
    eng.want_inst = True
    eng.load(ta)

    # Mark segment 0 ready (~2.9 s > 1.0 s): instrumental engages
    ta.plan.ready[0] = True
    run_engine(eng, step - int(0.4 * SR))
    assert eng._inst_engaged and eng._g > 0.99

    # Cross below 0.3 s remaining instrumental -> smooth drop back to original
    run_engine(eng, int(0.2 * SR))
    assert not eng._inst_engaged and eng._inst_dropped

    # Jump into segment 1 at offset leaving only 1.2 s ready (< 2.0 s re-engage threshold): stays on original!
    ta.plan.ready[1] = True
    offset_1_2s = step + (step - int(1.2 * SR))
    eng.pos = offset_1_2s
    eng._inst_engaged = False
    eng._inst_dropped = True
    eng._g = 0.0
    run_engine(eng, 1024)
    assert not eng._inst_engaged  # 1.2 s < 2.0 s re-engage threshold

    # Move where >= 2.0 s is ready -> re-engages!
    eng.pos = step
    run_engine(eng, 1024)
    assert eng._inst_engaged and eng._g > 0.99


def test_render_scheduler_prerenders_next_within_20s():
    cur = make_track(seconds=30.0, ready=True, vid="cur")
    nxt = make_track(seconds=20.0, ready=False, vid="nxt")
    pos = int(15.0 * SR)  # 15 s left <= 20 s trigger
    sched = render.RenderScheduler(Settings(), lambda: pos)
    sched.set_tracks(cur, nxt)
    sched._enabled = True

    job = sched._pick()
    assert job is not None and job[0] is nxt and job[2] is False
    while (job := sched._pick()) is not None:
        ta, k, _ = job
        assert ta is nxt
        ta.commit(k, ta.window_input(k))
    assert nxt.inst_ahead(0) >= int(render.NEXT_PRERENDER_S * SR)
