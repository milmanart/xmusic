"""Vocal removal is real time: only the current track, only from the playhead, at most LOOKAHEAD_S ahead."""
from xmusic import render
from xmusic.audio.track_audio import SR
from xmusic.settings import Settings

from test_engine import make_track


def windows_picked(pos_s, track_s=200.0, nxt=True):
    cur = make_track(track_s, ready=False, vid="cur")
    other = make_track(60.0, ready=False, vid="next") if nxt else None
    pos = int(pos_s * SR)
    sched = render.RenderScheduler(Settings(), lambda: pos)
    sched.set_tracks(cur, other)
    sched._enabled = True
    picked = []
    while (job := sched._pick()) is not None:
        ta, k, _ = job
        assert ta is cur, "the next track must not be rendered ahead"
        ta.commit(k, ta.window_input(k))  # identity "model"
        picked.append(k)
    return cur, picked, pos


def test_renders_only_from_the_playhead_up_to_the_lookahead():
    cur, picked, pos = windows_picked(100.0)
    step = cur.plan.step
    first_seg = pos // step
    last_seg = (pos + int(render.LOOKAHEAD_S * SR)) // step
    assert min(picked) >= first_seg  # nothing behind the playhead
    assert all(cur.plan.ready[first_seg : last_seg + 1])
    assert not any(cur.plan.ready[:first_seg])  # the part already played is not computed
    assert not any(cur.plan.ready[last_seg + 1 :])  # nor the far future
    ahead = (last_seg + 1) * step - pos
    assert ahead / SR <= render.LOOKAHEAD_S + cur.plan.step / SR


def test_nothing_when_the_mode_is_off():
    cur = make_track(30.0, ready=False)
    sched = render.RenderScheduler(Settings(), lambda: 0)
    sched.set_tracks(cur, None)
    # _run only calls _pick while enabled; the gate itself:
    assert not sched._enabled


def test_switching_tracks_drops_the_old_instrumental():
    a, b = make_track(30.0, ready=False, vid="a"), make_track(30.0, ready=False, vid="b")
    sched = render.RenderScheduler(Settings(), lambda: 0)
    sched.set_tracks(a, b)
    sched._enabled = True
    k = sched._pick()[1]
    a.commit(k, a.window_input(k))
    sched.set_tracks(b, None)  # the next track starts playing (this raised before: notify outside the lock)
    assert not a.inst and sched._cur is b
