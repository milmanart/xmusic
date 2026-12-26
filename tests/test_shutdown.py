"""Closing xMusic: every part is closed even when one fails, sound first."""
from types import SimpleNamespace

from xmusic.app import App


def test_shutdown_closes_everything_even_if_a_part_fails():
    calls = []

    def part(name, fail=False):
        def step():
            calls.append(name)
            if fail:
                raise RuntimeError("stuck")
        return step

    fake = SimpleNamespace(
        engine=SimpleNamespace(close=part("audio")), hotkeys=SimpleNamespace(stop=part("hotkeys")),
        gpu_host=SimpleNamespace(close=part("gpu", fail=True)), connect=SimpleNamespace(stop=part("connect")),
        presence=SimpleNamespace(close=part("discord")), renderer=SimpleNamespace(stop=part("separator")),
        cache=SimpleNamespace(clear=part("cache")), provider=SimpleNamespace(close=part("youtube")),
        _close_smtc=part("smtc"), _close_personalization=part("personalization"),
    )
    App.shutdown(fake)
    assert calls == ["audio", "hotkeys", "gpu", "connect", "discord", "smtc", "separator", "personalization", "cache", "youtube"]
