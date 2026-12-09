"""Regression tests for the Dec 2026 review, audio part.

4) ``TrackAudio`` buffers are capped at 90 min, appending past the cap must not grow them.
5) A stalled download is not the end of the track (silence) nor an error (skip): the read waits and goes on.
7) Two threads opening the output device must leave exactly one stream, and close() must win the race.
8) Closing the separator must not race a running window, and the render loop must not spawn a process after stop().
"""
import io
import sys
import threading
import time
from pathlib import Path

import numpy as np
import pytest

import av

from xmusic import render
from xmusic.audio import track_audio
from xmusic.audio.bytestore import ByteStore, ByteStoreFile, StallError
from xmusic.audio.decoder import StreamDecoder, StreamInfo
from xmusic.audio.engine import DualTrackAudioEngine
from xmusic.audio.track_audio import MAX_TRACK_FRAMES, MAX_TRACK_SECONDS, SR, RenderPlan, TrackAudio
from xmusic.separation import worker
from xmusic.settings import Settings
from xmusic.track import Track

from test_engine import make_track


def _synth_encoded(fmt: str, codec: str, sr_in: int, seconds: float = 4.0) -> bytes:
    """A real (tiny) encoded audio file in RAM, so PyAV goes through the same path as a download."""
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


# -- 4: the original buffer is capped --------------------------------------------------------------------------------
def test_a_ten_hour_track_is_capped_at_ninety_minutes():
    """The whole track used to be mapped up front: a 10 h upload asked for ~6 GB in one array."""
    assert MAX_TRACK_SECONDS == 90 * 60
    ta = TrackAudio(Track("long", "long", duration=10 * 3600), RenderPlan(1024 * 255, 5120, 2))
    assert len(ta.orig) <= MAX_TRACK_FRAMES
    assert ta.orig.nbytes <= 2 * MAX_TRACK_FRAMES * 2  # int16 stereo
    assert ta.orig.shape == (MAX_TRACK_FRAMES, 2)


def test_appending_past_the_cap_does_not_grow_and_ends_the_track(monkeypatch):
    monkeypatch.setattr(track_audio, "MAX_TRACK_FRAMES", 10 * SR)  # 10 s instead of 90 min: same code path
    ta = TrackAudio(Track("cap", "cap", duration=3 * 3600), RenderPlan(1024 * 255, 5120, 2))
    assert len(ta.orig) == 10 * SR  # the initial buffer is clamped too

    ta.append(np.ones((6 * SR, 2), dtype=np.int16))
    ta._grow(40 * SR)  # a direct grow is clamped as well
    assert len(ta.orig) == 10 * SR

    ta.append(np.ones((10 * SR, 2), dtype=np.int16))
    assert ta.decoded == 10 * SR
    assert len(ta.orig) == 10 * SR
    assert ta.complete and ta.state == "ready" and ta.error is None  # the first 10 s play, the rest is dropped
    assert ta.duration == pytest.approx(10.0)

    ta.append(np.ones((5 * SR, 2), dtype=np.int16))  # the decoder keeps feeding: still no growth
    assert ta.decoded == 10 * SR and len(ta.orig) == 10 * SR


def test_seek_writes_past_the_cap_are_dropped(monkeypatch):
    monkeypatch.setattr(track_audio, "MAX_TRACK_FRAMES", 10 * SR)
    ta = TrackAudio(Track("cap", "cap", duration=3 * 3600), RenderPlan(1024 * 255, 5120, 2))
    ta.write_pcm(9 * SR, np.ones((5 * SR, 2), dtype=np.int16))
    assert ta.decoded == 10 * SR and len(ta.orig) == 10 * SR
    ta.write_pcm(20 * SR, np.ones((SR, 2), dtype=np.int16))
    assert ta.decoded == 10 * SR and len(ta.orig) == 10 * SR


# -- 5: a deadline is not end of file ----------------------------------------------------------------------------------
def test_wait_read_still_returns_empty_on_a_deadline_unless_asked_to_raise():
    store = ByteStore(1000)
    store.write(0, b"x" * 10)
    assert store.wait_read(10, 100, timeout=0.05) == b""  # unchanged contract for callers that poll
    with pytest.raises(StallError):
        store.wait_read(10, 100, timeout=0.05, raise_on_stall=True)


def test_byte_store_file_waits_out_a_stall_and_goes_on_when_data_comes():
    """A network pause is neither the end of the track nor an error: the read waits and continues."""
    store = ByteStore(1000)
    store.write(0, b"x" * 10)  # the download stalled: nothing more, not complete
    bio = ByteStoreFile(store, stall_timeout=0.05)
    assert bio.read(100) == b"x" * 10
    threading.Timer(0.3, lambda: store.write(10, b"y" * 20)).start()  # the network is back
    started = time.monotonic()
    assert bio.read(100) == b"y" * 20
    assert time.monotonic() - started >= 0.25


def test_a_stalled_read_ends_when_the_decoder_is_stopped():
    store = ByteStore(1000)
    store.write(0, b"x" * 10)
    bio = ByteStoreFile(store, stall_timeout=0.05)
    bio.read(100)
    threading.Timer(0.2, store.close).start()  # the user switched tracks: StreamDecoder.stop() closes the store
    started = time.monotonic()
    assert bio.read(100) == b""
    assert time.monotonic() - started < 2.0


@pytest.mark.parametrize("how", ["complete", "eof"])
def test_byte_store_file_keeps_reporting_end_of_file(how):
    store = ByteStore(10)
    store.write(0, b"0123456789")
    if how == "complete":
        pass  # content_length is known and fully loaded
    else:
        store.mark_eof(10)
    bio = ByteStoreFile(store, stall_timeout=0.05)
    assert bio.read(100) == b"0123456789"
    assert bio.read(100) == b""  # a real EOF is still an EOF, no exception


def test_decoder_resumes_after_a_stall_and_plays_the_whole_track(monkeypatch):
    """The 20 s stall used to end the demuxer (rest played as silence); failing instead skipped to the next track."""
    raw = _synth_encoded("webm", "libopus", 48000, seconds=6.0)
    store = ByteStore(len(raw))
    half = len(raw) // 2
    store.write(0, raw[:half])  # half of the file, no EOF: exactly what a sleeping network looks like
    real_wait_read = ByteStore.wait_read
    # The decoder asks for the default 20 s deadline: shorten it here so the test does not wait for it.
    monkeypatch.setattr(ByteStore, "wait_read",
                        lambda s, off, size, timeout=20.0, **kw: real_wait_read(s, off, size, timeout=0.1, **kw))
    threading.Timer(0.5, lambda: store.write(half, raw[half:])).start()  # the network comes back

    ta = TrackAudio(Track("stall", "stall", duration=6.0), RenderPlan(1024 * 255, 5120, 2))
    dec = StreamDecoder(ta, StreamInfo(url="mem://stall", duration=6.0, size=len(raw)), store=store, ffmpeg=None)
    dec._run()

    assert ta.error is None
    assert ta.complete
    assert ta.decoded >= int(5.5 * SR)  # the whole track, not the half that had arrived before the stall


def test_decoder_still_finishes_a_complete_store():
    raw = _synth_encoded("webm", "libopus", 48000, seconds=3.5)
    store = ByteStore(len(raw))
    store.write(0, raw)
    store.mark_eof(len(raw))

    ta = TrackAudio(Track("whole", "whole", duration=3.5), RenderPlan(1024 * 255, 5120, 2))
    dec = StreamDecoder(ta, StreamInfo(url="mem://whole", duration=3.5, size=len(raw)), store=store)
    dec._run()

    assert ta.error is None and ta.complete and ta.state == "ready"
    assert abs(ta.decoded / SR - 3.5) < 0.25


# -- 7: one output stream, and close() wins the race ------------------------------------------------------------------
class _FakeStream:
    def __init__(self, create_delay: float = 0.0) -> None:
        self.create_delay = create_delay
        self.device = "fake"
        self.latency = 0.01
        self.started = False
        self.closed = False

    def start(self) -> None:
        self.started = True

    def close(self, ignore_errors: bool = False) -> None:
        self.closed = True

    @property
    def open(self) -> bool:
        return self.started and not self.closed


class _FakeSoundDevice:
    """Stands in for the ``sounddevice`` module: every OutputStream is recorded, opening takes a few ms."""

    def __init__(self, create_delay: float = 0.05) -> None:
        self.create_delay = create_delay
        self.created: list[_FakeStream] = []
        self._lock = threading.Lock()

    def OutputStream(self, **kwargs):  # noqa: N802 - mirrors the real API
        stream = _FakeStream(self.create_delay)
        time.sleep(self.create_delay)  # a real device open is not instant: that is where the race lives
        with self._lock:
            self.created.append(stream)
        return stream

    def query_hostapis(self):
        return []  # no WASAPI: the engine takes the default device


def _fake_sounddevice(monkeypatch, create_delay: float = 0.05) -> _FakeSoundDevice:
    fake = _FakeSoundDevice(create_delay)
    monkeypatch.setitem(sys.modules, "sounddevice", fake)
    return fake


def test_two_threads_opening_the_device_leave_exactly_one_stream(monkeypatch):
    fake = _fake_sounddevice(monkeypatch)
    eng = DualTrackAudioEngine()
    barrier = threading.Barrier(2)

    def opener():
        barrier.wait()
        eng._open()

    threads = [threading.Thread(target=opener) for _ in range(2)]
    for t in threads:
        t.start()
    for t in threads:
        t.join(10)
        assert not t.is_alive()

    live = [s for s in fake.created if s.open]
    assert len(fake.created) >= 1
    assert len(live) == 1, f"{len(live)} output streams left open"
    assert all(s.closed for s in fake.created if s is not live[0])


def test_open_after_close_does_not_bring_the_device_back(monkeypatch):
    fake = _fake_sounddevice(monkeypatch)
    eng = DualTrackAudioEngine()
    eng.close()
    eng._open()
    assert fake.created == []


def test_close_during_open_leaves_no_live_stream(monkeypatch):
    """close() (quit, update restart) landing while _open() creates the stream must not leave it open."""
    fake = _fake_sounddevice(monkeypatch, create_delay=0.15)
    eng = DualTrackAudioEngine()

    def closer():
        time.sleep(0.03)  # _open() is inside the constructor by now
        eng.close()

    t = threading.Thread(target=closer)
    t.start()
    eng._open()
    t.join(10)
    assert not t.is_alive()
    assert [s for s in fake.created if s.open] == []


# -- 8: closing the separator ------------------------------------------------------------------------------------------
class _FakePipe:
    def __init__(self) -> None:
        self.sent: list = []
        self.polling = threading.Event()
        self.release = threading.Event()

    def send(self, msg) -> None:
        self.sent.append(msg)

    def poll(self, timeout: float) -> bool:
        self.polling.set()
        return self.release.wait(timeout)

    def recv(self):
        if self.release.is_set():
            raise EOFError("the child is gone")  # a killed child closes its end of the pipe
        return ("done", 1.0)


class _FakeProc:
    def __init__(self, pipe: _FakePipe) -> None:
        self.pipe = pipe
        self.pid = 4242
        self.alive = True
        self.terminated = 0
        self.killed = 0

    def join(self, timeout: float | None = None) -> None:
        return None

    def is_alive(self) -> bool:
        return self.alive

    def terminate(self) -> None:
        self.terminated += 1
        self._die()

    def kill(self) -> None:
        self.killed += 1
        self._die()

    def _die(self) -> None:
        self.alive = False
        self.pipe.release.set()  # a dead child breaks its poll()/recv() at once


def _fake_separator(pipe: _FakePipe, proc: _FakeProc) -> worker.SeparatorProcess:
    sep = worker.SeparatorProcess.__new__(worker.SeparatorProcess)
    sep._lock = threading.Lock()
    sep._closing = False
    sep._conn = pipe
    sep._proc = proc
    sep.last_ms = 0.0
    sep._x = np.zeros((2, 4), dtype=np.float32)
    sep._y = np.zeros((2, 4), dtype=np.float32)
    return sep


def test_close_while_a_window_runs_kills_the_child(monkeypatch):
    monkeypatch.setattr(worker, "CLOSE_LOCK_WAIT_S", 0.2, raising=False)
    monkeypatch.setattr(worker, "JOIN_WAIT_S", 0.1, raising=False)
    pipe = _FakePipe()
    proc = _FakeProc(pipe)
    sep = _fake_separator(pipe, proc)
    outcome: list = []

    def run():
        try:
            outcome.append(sep.separate(np.zeros((2, 4), dtype=np.float32)))
        except Exception as e:  # noqa: BLE001 - the killed child's error is the expected result
            outcome.append(e)

    t = threading.Thread(target=run, daemon=True)
    t.start()
    assert pipe.polling.wait(2.0), "the window never started"
    started = time.monotonic()
    sep.close()
    elapsed = time.monotonic() - started
    t.join(5)

    assert not t.is_alive()
    assert elapsed < 5.0, "close() must be bounded, not the 120 s model timeout"
    assert proc.terminated + proc.killed >= 1  # the busy child was killed
    assert "quit" not in pipe.sent  # nothing was pushed into the middle of the window
    assert isinstance(outcome[0], (EOFError, RuntimeError))
    assert sep._closing


def test_close_sends_quit_when_no_window_is_running():
    pipe = _FakePipe()
    proc = _FakeProc(pipe)
    sep = _fake_separator(pipe, proc)
    sep.close()
    assert pipe.sent == ["quit"]
    assert not proc.alive
    with pytest.raises(RuntimeError):
        sep.separate(np.zeros((2, 4), dtype=np.float32))  # never touches a pipe of a closed process


def test_scheduler_never_creates_a_separator_once_stopping(monkeypatch):
    created: list = []
    monkeypatch.setattr(render, "SeparatorProcess", lambda *a, **k: created.append(1))
    monkeypatch.setattr(render, "find_model", lambda model: Path("fake-model.onnx"))
    sched = render.RenderScheduler(Settings(), lambda: 0)
    sched._stopping = True
    assert sched._separator() is None
    assert created == []


def test_stop_closes_a_busy_render_loop_without_starting_another_separator(monkeypatch):
    created: list = []

    class _BusySeparator:
        device_label = "cpu"
        precision = "fp32"
        gpu_name = None
        last_ms = 100.0

        def __init__(self) -> None:
            self.gate = threading.Event()

        def separate(self, mix, denoise=None):
            self.gate.wait(30.0)  # a window that hangs (GPU reset, model stuck)
            raise RuntimeError("separator is gone")

        def close(self) -> None:
            self.gate.set()

    def make_separator(*a, **k):
        sep = _BusySeparator()
        created.append(sep)
        return sep

    monkeypatch.setattr(render, "SeparatorProcess", make_separator)
    monkeypatch.setattr(render, "find_model", lambda model: Path("fake-model.onnx"))
    cur = make_track(30.0, ready=False, vid="busy")
    sched = render.RenderScheduler(Settings(), lambda: 0)
    sched.set_tracks(cur, None)
    sched._enabled = True
    sched.start()
    try:
        deadline = time.monotonic() + 10.0
        while not created and time.monotonic() < deadline:
            time.sleep(0.01)
        assert created, "the render loop never picked a window"

        started = time.monotonic()
        sched.stop()
        elapsed = time.monotonic() - started

        assert elapsed < 12.0, "stop() must not wait for the hung window"
        assert created[0].gate.is_set(), "the busy separator was never closed"
        sched._thread.join(5.0)
        assert not sched._thread.is_alive()
        assert len(created) == 1, "a new separator process appeared after stop()"
    finally:
        sched.stop()
