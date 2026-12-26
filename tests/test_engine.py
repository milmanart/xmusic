import numpy as np
import pytest

from xmusic.audio.engine import DualTrackAudioEngine, MASTER_FADE_S
from xmusic.audio.track_audio import SR, RenderPlan, TrackAudio
from xmusic.track import Track

CHUNK = 1024 * 255
N_FFT = 5120


def make_track(seconds=20.0, overlap=2, value_orig=1000, value_inst=-1000, vid="a", ready=True):
    ta = TrackAudio(Track(vid, vid, duration=seconds), RenderPlan(CHUNK, N_FFT, overlap))
    n = int(seconds * SR)
    # Ramp signal so skipped/repeated frames are detectable: orig[i] = i mod 30000
    ramp = (np.arange(n) % 30000).astype(np.int16)
    ta.append(np.stack([ramp, ramp], axis=1))
    ta.finish()
    for seg in range(ta.n_segments):
        ta.inst[seg] = np.full((ta.plan.step, 2), value_inst, dtype=np.int16)
    if ready:
        ta.plan.ready[:] = True
        ta.plan.ready_count = len(ta.plan.ready)
    ta._ramp = ramp
    return ta


def run(engine, frames, block=512):
    out = np.zeros((frames, 2), dtype=np.float32)
    for s in range(0, frames, block):
        e = min(frames, s + block)
        engine._fill(out[s:e], e - s)
    return out


def engine_with(ta, volume=1.0):
    eng = DualTrackAudioEngine()
    eng.volume = volume
    eng.load(ta)
    return eng


def test_plays_original_sample_exact():
    ta = make_track()
    eng = engine_with(ta)
    out = run(eng, 8000)
    expected = ta._ramp[:8000].astype(np.float32) / 32768
    fade = int(MASTER_FADE_S * SR) + 1
    assert np.allclose(out[fade:, 0], expected[fade:], atol=1e-6)
    assert eng.pos == 8000


def test_instrumental_crossfade_is_one_second_and_keeps_position():
    ta = make_track()
    eng = engine_with(ta)
    run(eng, 4410)
    eng.want_inst = True
    start = eng.pos
    n = SR + 512
    out = run(eng, n)
    o = ta._ramp[start : start + n].astype(np.float32) / 32768
    i = np.float32(-1000 / 32768)
    g = (out[:, 0] - o) / (i - o)
    ramp_len = SR
    assert np.all(np.diff(g[: ramp_len - 2]) > 0)  # monotonic fade
    assert abs(g[ramp_len + 5] - 1.0) < 1e-4  # fully instrumental after one second
    assert eng.pos == start + n  # no restart, no shift


def test_falls_back_to_original_where_not_rendered_then_fades_in():
    ta = make_track(ready=False)
    eng = engine_with(ta)
    eng.want_inst = True
    out = run(eng, 4000)
    # No destructive pre-filter: clean original audio stays untouched while MDX-Net renders
    expected = ta._ramp[eng.pos - 4000 : eng.pos].astype(np.float32) / 32768
    assert np.allclose(out[1000:, 0], expected[1000:], atol=1e-6)
    ta.plan.ready[:] = True
    out = run(eng, SR + 512)  # the vocal fades over a second
    assert abs(out[-1, 0] - (-1000 / 32768)) < 1e-5


def test_pause_resume_neither_skips_nor_repeats():
    ta = make_track()
    eng = engine_with(ta)
    run(eng, 5000)
    eng.pause()
    run(eng, 3000)  # fade-out, then silence
    paused_at = eng.pos
    assert 5000 < paused_at < 5000 + int(MASTER_FADE_S * SR) + 2
    run(eng, 2000)
    assert eng.pos == paused_at  # frozen while paused
    eng.play()
    out = run(eng, 2000)
    after = int(MASTER_FADE_S * SR) + 1
    expected = ta._ramp[paused_at + after : paused_at + 2000].astype(np.float32) / 32768
    assert np.allclose(out[after:, 0], expected, atol=1e-6)


def test_gapless_advance_to_next_track():
    a = make_track(seconds=1.0, vid="a")
    b = make_track(seconds=2.0, vid="b")
    eng = engine_with(a)
    eng.set_next(b)
    out = run(eng, int(1.5 * SR))
    boundary = a.decoded
    # the first frames of b follow the last frame of a directly
    assert np.allclose(out[boundary : boundary + 100, 0], b._ramp[:100].astype(np.float32) / 32768, atol=1e-6)
    assert eng.cur is b
    assert eng.events.get_nowait() == ("advanced", b)


def test_manual_switch_while_playing_fades_and_switches():
    a = make_track(vid="a")
    b = make_track(vid="b")
    eng = engine_with(a)
    run(eng, 4000)
    eng.load(b)
    run(eng, 2048)
    assert eng.cur is b
    assert eng.events.get_nowait() == ("switched", b)
    out = run(eng, 2000)
    start = eng.pos - 2000
    assert np.allclose(out[:, 0], b._ramp[start : start + 2000].astype(np.float32) / 32768, atol=1e-6)


def test_seek_fades_and_lands_exactly():
    ta = make_track()
    eng = engine_with(ta)
    run(eng, 3000)
    eng.seek(SR * 5)
    assert eng.transport_position() == SR * 5
    run(eng, int(MASTER_FADE_S * SR * 2) + 200)
    assert eng.pos > SR * 5
    out = run(eng, 2000)
    start = eng.pos - 2000
    assert np.allclose(out[:, 0], ta._ramp[start : start + 2000].astype(np.float32) / 32768, atol=1e-6)


def test_seek_updates_the_new_track_during_switch():
    old = make_track(vid="old")
    new = make_track(vid="new")
    eng = engine_with(old)
    run(eng, 3000)
    eng.load(new)
    assert eng.transport_position() == 0
    eng.seek(SR * 5)
    assert eng.transport_position() == SR * 5
    run(eng, 1024)
    assert eng.current() is new
    assert eng.position() > SR * 5


@pytest.mark.parametrize("already_waiting", [False, True])
def test_seek_leaves_a_cursor_with_no_audio_to_fade(monkeypatch, already_waiting):
    ta = make_track()
    eng = engine_with(ta)
    run(eng, 3000)
    old = eng.position()
    ready_ahead = ta.ready_ahead
    monkeypatch.setattr(ta, "ready_ahead", lambda cursor: 0 if cursor == old else ready_ahead(cursor))
    if already_waiting:
        ta.complete = False
        run(eng, 1024)
        assert eng.buffering
    eng.seek(SR * 5)
    assert eng.transport_position() == SR * 5
    run(eng, 1024)
    assert eng.position() > SR * 5


def test_render_plan_overlap2_is_exact_identity():
    """A separator that returns its input must reproduce the original exactly through the window grid."""
    for overlap in (1, 2, 4):
        ta = make_track(seconds=30.0, overlap=overlap, ready=False)
        orig = ta.orig[: ta.decoded].astype(np.float32) / 32768
        # render every window in a scrambled order, as a seek would
        ks = list(range(ta.n_segments + ta.plan.overlap - 1))
        rng = np.random.default_rng(overlap)
        for k in rng.permutation(ks):
            ta.commit(int(k), ta.window_input(int(k)))
        assert ta.fully_rendered()
        with ta.lock:
            inst = ta.inst_block(0, ta.decoded).astype(np.float32) / 32768
        assert np.max(np.abs(inst - orig)) <= 2 / 32768, overlap


def test_played_instrumental_is_dropped_and_can_be_redone():
    ta = make_track(seconds=30.0, overlap=2, ready=False)
    for k in range(ta.n_segments + 1):
        ta.commit(k, ta.window_input(k))
    assert ta.fully_rendered()
    total = len(ta.inst)
    gone = ta.drop_inst(3, 5)  # keep segments 3..5 only
    assert set(ta.inst) == {3, 4, 5} and gone == total - 3
    assert not ta.plan.ready[0] and ta.plan.ready[4]
    # seeking back: segment 0 is computed again from scratch, exactly
    k = ta.plan.next_window(0, 1, ta.decoded, ta.complete)
    while k is not None:
        ta.commit(k, ta.window_input(k))
        k = ta.plan.next_window(0, 1, ta.decoded, ta.complete)
    with ta.lock:
        got = ta.inst_block(0, ta.plan.step).astype(np.float32)
    assert np.max(np.abs(got - ta.orig[: ta.plan.step].astype(np.float32))) <= 2
    assert ta.drop_inst() > 0 and not ta.inst and ta.plan.ready_count == 0


def test_watchdog_never_reopens_a_closed_output(monkeypatch):
    """Closing while the watchdog sleeps (quit, update restart) must not bring the device back."""
    from xmusic.audio import engine as E

    eng = DualTrackAudioEngine()
    opened = []
    monkeypatch.setattr(eng, "_open", lambda: opened.append(1))
    eng._stream = object()  # an output that has not called back for long: looks lost
    eng._last_cb = 0.0
    monkeypatch.setattr(E.time, "sleep", lambda s: setattr(eng, "_closed", True))  # close() lands mid-sleep
    eng._watch()
    assert opened == []


def test_output_latency_is_what_a_video_lags_the_engine_position_by():
    """Clips follow what is heard (pos − output latency); no stream or a broken one means no correction."""
    from types import SimpleNamespace

    from xmusic.audio.engine import DualTrackAudioEngine as AudioEngine

    eng = AudioEngine.__new__(AudioEngine)
    eng._stream = None
    assert eng.output_latency() == 0.0
    eng._stream = SimpleNamespace(latency=0.122)
    assert eng.output_latency() == 0.122

    class Broken:
        @property
        def latency(self):
            raise RuntimeError("stream closed")

    eng._stream = Broken()
    assert eng.output_latency() == 0.0
