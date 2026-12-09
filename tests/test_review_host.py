"""Review 2026-12 (§27, 28, 31, 35, 39): host resource limits, candidate filtering, window URL guard, uninstall."""
from __future__ import annotations

import asyncio
import json
import threading
from types import SimpleNamespace

import numpy as np
import pytest

import xmusic.connect.host as hostmod
from xmusic.app import App, _is_local_ui_url
from xmusic.connect.host import (
    OFFER_LIMIT,
    PcmRuns,
    _HostPeer,
    _is_host_candidate,
    GpuHost,
    OffloadJob,
)
from xmusic.integration import UNINSTALL_CMD
from xmusic.paths import ui_dir


def _sep(mix: np.ndarray):
    return (0.5 * mix).astype(np.float32), {"model": "mock", "device": "CPU Mock"}


# -- §27: duration cap and PCM trimming -----------------------------------------------------------------------------

def test_job_open_with_absurd_duration_is_rejected():
    msg = {"job": 1, "epoch": 1, "track_id": "x", "sr": 48000, "duration_samples": 10**15,
           "from": 0, "until": 48000}
    with pytest.raises(ValueError, match="duration_samples"):
        OffloadJob(msg, _sep, None)


def test_job_open_over_three_hours_is_reported_as_bad_job():
    class _Chan:
        readyState = "open"

        def __init__(self):
            self.sent: list[dict] = []

        def send(self, data):
            self.sent.append(json.loads(data))

    peer = object.__new__(_HostPeer)
    peer.host = SimpleNamespace(separator_fn=_sep, overlap=lambda: 2)
    peer.jobs = {}
    peer._early = {}
    peer._early_since = {}
    peer._early_bytes = 0
    peer._closed = False
    peer._send_lock = asyncio.Lock()
    peer.xc = _Chan()

    async def _run():
        peer._on_xc_message(json.dumps({
            "t": "job.open", "job": 7, "epoch": 1, "track_id": "x", "sr": 48000,
            "duration_samples": 4 * 3600 * 48000, "from": 0, "until": 48000,
        }))
        await asyncio.sleep(0)  # let the job.error task run
        await asyncio.sleep(0)

    asyncio.run(_run())
    assert peer.jobs == {}
    assert any(m.get("t") == "job.error" and m.get("code") == "bad_job" for m in peer.xc.sent)


def test_pcm_runs_trim_keeps_only_the_window():
    pcm = PcmRuns()
    pcm.write(0, np.ones((100_000, 2), np.float32))
    pcm.write(100_000, np.full((50_000, 2), 2.0, np.float32))
    pcm.trim(40_000, 120_000)

    assert not pcm.has(0, 40_000)
    assert pcm.has(40_000, 120_000)
    assert not pcm.has(120_000, 150_000)
    assert pcm.max_end() == 120_000
    assert pcm.nbytes == (120_000 - 40_000) * 2 * 4
    edge = pcm.read(39_990, 40_010)
    np.testing.assert_array_equal(edge[:10], np.zeros((10, 2), np.float32))
    np.testing.assert_array_equal(edge[10:], np.ones((10, 2), np.float32))


def test_pcm_runs_trim_drops_runs_outside_the_window():
    pcm = PcmRuns()
    pcm.write(0, np.ones((10_000, 2), np.float32))
    pcm.write(200_000, np.full((10_000, 2), 2.0, np.float32))
    pcm.trim(150_000, 250_000)
    assert not pcm.has(0, 10_000)
    assert pcm.has(200_000, 210_000)
    assert pcm.read(0, 10_000).max() == 0.0


# -- §28: offer flood and half-built peers --------------------------------------------------------------------------

def test_offer_flood_per_device_is_dropped(monkeypatch):
    clock = [100.0]
    monkeypatch.setattr(hostmod.time, "monotonic", lambda: clock[0])
    host = object.__new__(GpuHost)
    host._offers = {}
    host._offer_lock = threading.Lock()
    host.settings = SimpleNamespace(connect_gpu_host=True)
    host.start = lambda: None
    host._loop = None
    host._on_signal = lambda msg: None

    for _ in range(OFFER_LIMIT):
        host.handle_signal({"t": "rtc.offer", "from": "d_one", "sid": "s", "sdp": "v=0"})
    assert not host._allow_offer("d_one")
    assert host._allow_offer("d_two")  # one noisy device must not block the others
    clock[0] += hostmod.OFFER_WINDOW_S + 1.0
    assert host._allow_offer("d_one")


def test_malformed_offer_leaves_no_peer():
    host = object.__new__(GpuHost)
    host._peers = {}
    host.renderer = None
    host.connect = None
    host._local_v4 = []

    async def _run():
        await host._on_signal({"t": "rtc.offer", "from": "d_bad", "sid": "s_bad", "sdp": "v=0\r\n"})

    asyncio.run(_run())
    assert host._peers == {}


# -- §31: host candidates only from our own subnets -----------------------------------------------------------------

def test_candidate_filter_accepts_only_private_addresses_in_our_subnet():
    local = ["192.168.1.5"]
    assert _is_host_candidate("candidate:1 1 udp 2122 192.168.1.77 5000 typ host", local)
    assert not _is_host_candidate("candidate:1 1 udp 2122 10.0.0.1 5000 typ host", local)
    assert not _is_host_candidate("candidate:1 1 udp 2122 8.8.8.8 5000 typ host", local)
    assert not _is_host_candidate("candidate:1 1 udp 1686 192.168.1.77 5000 typ srflx", local)
    assert _is_host_candidate("candidate:1 1 udp 2122 fe80::1 5000 typ host", local)
    assert _is_host_candidate("candidate:1 1 udp 2122 fd00::1 5000 typ host", local)
    # mDNS names resolve on the LAN only: still accepted, as before.
    assert _is_host_candidate("candidate:1 1 udp 2122 abcd.local 5000 typ host", local)
    assert _is_host_candidate("", local)  # end-of-candidates


# -- §35: window URL guard and drag-and-drop ---------------------------------------------------------------

class _FakeWindow:
    def __init__(self, url: str) -> None:
        self.url = url
        self.loaded: list[str] = []
        self.native = None

    def get_current_url(self):
        return self.url

    def load_url(self, url: str) -> None:
        self.loaded.append(url)
        self.url = url


def test_url_guard_reloads_a_foreign_page():
    app = object.__new__(App)
    app.window = _FakeWindow("https://evil.example/page.html")
    assert app._guard_window_url() is False
    assert app.window.loaded == [str(ui_dir() / "index.html")]


def test_url_guard_accepts_the_packaged_page():
    local = (ui_dir() / "index.html").resolve()
    assert _is_local_ui_url(str(local))
    assert _is_local_ui_url(local.as_uri())
    assert _is_local_ui_url("http://127.0.0.1:8765/index.html")
    assert not _is_local_ui_url("https://evil.example/index.html")

    app = object.__new__(App)
    app.window = _FakeWindow(local.as_uri())
    assert app._guard_window_url() is True
    assert app.window.loaded == []


def test_loaded_disables_external_drop():
    app = object.__new__(App)
    app.window = _FakeWindow((ui_dir() / "index.html").resolve().as_uri())
    inside = {"ui": False}

    class _Ctrl:
        """Touching WebView2 off its UI thread deadlocked the app: the fake only allows it inside Invoke."""
        _drop = True

        @property
        def AllowExternalDrop(self):
            assert inside["ui"], "read off the UI thread"
            return self._drop

        @AllowExternalDrop.setter
        def AllowExternalDrop(self, v):
            assert inside["ui"], "written off the UI thread"
            self._drop = v

    ctrl = _Ctrl()

    def invoke(delegate):
        inside["ui"] = True
        try:
            delegate()
        finally:
            inside["ui"] = False

    app.window.native = SimpleNamespace(webview=ctrl, Invoke=invoke)
    app._disable_external_drop()
    assert ctrl._drop is False


# -- §39: uninstall deletes the Connect pairing and the WebView profile ---------------------------------------------

def test_uninstall_removes_connect_pairing_and_webview_profile():
    assert "del \"%APPDATA%\\xMusic\\connect.bin\" >nul 2>&1" in UNINSTALL_CMD
    assert "rmdir /s /q \"%LOCALAPPDATA%\\xMusic\\webview\" >nul 2>&1" in UNINSTALL_CMD
