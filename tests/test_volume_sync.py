"""Shared active-playback volume: local engine, remote commands, throttling and anti-snap-back."""
import math
import threading
import time
from types import SimpleNamespace

from xmusic.player import Player


class FakeConnect:
    def __init__(self, remote=False):
        self.connected = True
        self.is_active_device = True
        self.is_remote_active = remote
        self.sent = []
        self.state = {"volume": 0.5, "rev": 1, "active_device_id": "pc" if remote else "me"}

    def snapshot_remote(self):
        return dict(self.state), {}

    def send_cmd_async(self, action, args=None):
        self.sent.append((action, dict(args or {})))


def make_player(remote=False):
    p = Player.__new__(Player)
    p.connect = FakeConnect(remote)
    p.engine = SimpleNamespace(volume=0.8)
    p.settings = SimpleNamespace(updated=[], update=lambda d: p.settings.updated.append(dict(d)))
    p._volume_lock = threading.Lock()
    p._pending_remote_vol = None
    p._pending_remote_send = None
    p._remote_vol_timer = None
    p._last_remote_vol_sent = 0.0
    p._local_vol_timer = None
    p.published = []
    p._publish_connect = lambda **kw: p.published.append(kw or {"auto": True})
    return p


def test_local_volume_updates_engine_settings_and_publishes_only_when_active():
    p = make_player()
    p.connect.is_active_device = False
    Player.set_volume(p, 0.6, commit=True)
    assert p.engine.volume == 0.6
    assert p.settings.updated == [{"volume": 0.6}]
    assert p.published == []  # never steal the active role while idle / another device is active

    p.connect.is_active_device = True
    Player.set_volume(p, 0.7, commit=True)
    assert p.engine.volume == 0.7
    assert p.published == [{"auto": True}]

    # Live drag publishes throttled without writing settings until release.
    before = list(p.settings.updated)
    Player.set_volume(p, 0.4, commit=False)
    assert p.engine.volume == 0.4
    assert p.settings.updated == before
    if p._local_vol_timer is not None:
        p._local_vol_timer.cancel()


def test_invalid_volume_values_are_ignored():
    p = make_player()
    for bad in (True, float("nan"), float("inf"), "oops", None, {"v": 1}):
        Player.set_volume(p, bad, commit=True)
    assert p.engine.volume == 0.8 and p.settings.updated == []


def test_remote_volume_sends_coalesced_commands_and_blocks_slider_snapback():
    p = make_player(remote=True)
    p.engine.volume = 0.8  # local value must not be overwritten by remote control
    Player.set_volume(p, 0.65, commit=False)  # first event goes immediately, further ones are coalesced
    assert p.connect.sent == [("set_volume", {"volume": 0.65, "expected_device_id": "pc"})]
    assert Player.volume_now(p) == 0.65
    assert p.engine.volume == 0.8

    Player.set_volume(p, 0.55, commit=False)  # within 120 ms: held by the timer, not sent yet
    assert len(p.connect.sent) == 1
    assert Player.volume_now(p) == 0.55

    Player.set_volume(p, 0.6, commit=True)  # release sends the final value and cancels the timer
    assert p.connect.sent[-1] == ("set_volume", {"volume": 0.6, "expected_device_id": "pc"})
    assert p._pending_remote_send is None
    assert p._remote_vol_timer is None
    assert Player.volume_now(p) == 0.6

    # The old server state must not snap the slider back while the command is in flight...
    p.connect.state = {"volume": 0.5, "rev": 1, "active_device_id": "pc"}
    assert Player.volume_now(p) == 0.6
    # ...and once the broker broadcasts the matching new revision, the pending target is cleared.
    p.connect.state = {"volume": 0.6, "rev": 2, "active_device_id": "pc"}
    assert Player.volume_now(p) == 0.6
    assert p._pending_remote_vol is None


def test_remote_pending_volume_accepts_android_step_quantization_and_device_change():
    p = make_player(remote=True)
    Player.set_volume(p, 0.68, commit=True)  # 7-step Android stream may report ~0.667 instead of 0.68
    p.connect.state = {"volume": 0.6667, "rev": 2, "active_device_id": "pc"}
    assert math.isclose(Player.volume_now(p), 0.6667, rel_tol=1e-4)
    assert p._pending_remote_vol is None
    # A handoff (active device changed) drops the stale pending target at once, without waiting 1.2 s.
    p.connect.state = {"volume": 0.5, "rev": 2, "active_device_id": "pc"}
    Player.set_volume(p, 0.9, commit=False)
    p.connect.state = {"volume": 0.4, "rev": 3, "active_device_id": "tablet"}
    assert Player.volume_now(p) == 0.4
    assert p._pending_remote_vol is None
    if p._remote_vol_timer is not None:
        p._remote_vol_timer.cancel()


def test_remote_pending_volume_expires_to_real_state():
    p = make_player(remote=True)
    p._last_remote_vol_sent = 0.0
    Player.set_volume(p, 0.3, commit=True)
    p._pending_remote_vol = (0.3, 1, "pc", time.monotonic() - 0.01)
    assert Player.volume_now(p) == 0.5  # command never confirmed; fall back to broker state, not a stuck slider


def test_local_take_does_not_copy_the_other_devices_volume():
    p = make_player(remote=True)
    p.engine.volume = 0.42
    p.renderer = SimpleNamespace(set_local_active=lambda on: None)
    p.repeat = "off"
    p.shuffle = False
    p._lock = threading.RLock()
    p.queue = []
    ok = Player.handle_connect_take(p, {"volume": 1.0, "repeat": "all"}, {"items": []}, play=True)
    assert ok is False  # no track to take; still exercised the volume/handoff path
    assert math.isclose(p.engine.volume, 0.42)
    assert p.settings.updated == []
    assert p.repeat == "all"
    assert p._pending_remote_vol is None
