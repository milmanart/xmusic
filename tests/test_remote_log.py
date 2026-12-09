"""The PC log keeps the other device's stream quality and Focus source (the broker stores only the latest state)."""
import logging
from types import SimpleNamespace

from xmusic.player import Player


def _state(kbps=130, premium=False, label="NPU", vocal=True, playing=True):
    return {"track_id": "abc", "is_playing": playing, "vocal_off": vocal,
            "playback_meta": {"stream": {"codec": "opus", "kbps": kbps, "premium": premium},
                              "focus": {"label": label, "ready": True}}}


def test_logs_only_changes_of_stream_and_focus_source(caplog):
    p = SimpleNamespace()
    caplog.set_level(logging.INFO, logger="xmusic.player")
    Player._log_remote_playback(p, _state())
    Player._log_remote_playback(p, _state())  # same: silent
    Player._log_remote_playback(p, _state(kbps=265, premium=True))
    Player._log_remote_playback(p, _state(kbps=265, premium=True, label="PC (RTX 3060)"))
    Player._log_remote_playback(p, {"track_id": "abc", "is_playing": True, "vocal_off": True})  # no source reported
    lines = [r.getMessage() for r in caplog.records]
    assert len(lines) == 4
    assert "opus 130 kbps" in lines[0] and "focus NPU" in lines[0] and "premium" not in lines[0]
    assert "opus 265 kbps premium" in lines[1]
    assert "PC (RTX 3060)" in lines[2]
    assert "on, no source reported" in lines[3]
