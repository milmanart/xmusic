"""The «Горячие клавиши» settings tab: one combo per action, every action bound, volume keys follow what plays."""
from types import SimpleNamespace

from xmusic.app import VOLUME_STEP, App
from xmusic.settings import HOTKEY_FIELDS, Settings


def test_bad_combos_are_dropped_and_a_combo_moves_to_the_action_just_set(tmp_path, monkeypatch):
    monkeypatch.setenv("APPDATA", str(tmp_path))
    s = Settings()
    assert s.hotkey_instrumental == "Ctrl+Alt+V" and s.hotkey_play_pause == ""
    s.update({"hotkey_play_pause": "Ctrl+Alt+P", "hotkey_next": "Ctrl+Alt+Right", "hotkey_prev": "Nonsense+Q"})
    assert (s.hotkey_play_pause, s.hotkey_next, s.hotkey_prev) == ("Ctrl+Alt+P", "Ctrl+Alt+Right", "")
    s.update({"hotkey_volume_up": "ctrl+alt+p"})  # same combo, other case: play/pause gives it up
    assert s.hotkey_volume_up == "ctrl+alt+p" and s.hotkey_play_pause == ""
    s.update({"hotkey_instrumental": ""})  # clearing works
    assert s.hotkey_instrumental == ""
    loaded = Settings.load()
    assert {n: getattr(loaded, n) for n in HOTKEY_FIELDS} == {n: getattr(s, n) for n in HOTKEY_FIELDS}


def test_every_action_is_bound_and_media_keys_stay_separate():
    calls = []
    player = SimpleNamespace(
        toggle_play=lambda: calls.append("play"), next=lambda: calls.append("next"), prev=lambda: calls.append("prev"),
        toggle_instrumental=lambda: calls.append("focus"), volume_now=lambda: 0.5,
        set_volume=lambda v, commit=False: calls.append(("vol", round(v, 2), commit)),
        toast=lambda *a: calls.append(("toast",) + a))
    bound = {}
    hotkeys = SimpleNamespace(apply=lambda b: bound.update(b) or ["Ctrl+Alt+N"])
    settings = SimpleNamespace(hotkey_play_pause="Ctrl+Alt+P", hotkey_next="Ctrl+Alt+N", hotkey_prev="Ctrl+Alt+B",
                               hotkey_instrumental="Ctrl+Alt+V", hotkey_volume_up="Ctrl+Alt+Up",
                               hotkey_volume_down="Ctrl+Alt+Down", media_keys=True)
    fake = SimpleNamespace(player=player, hotkeys=hotkeys, settings=settings, _last_media=("", 0.0))
    fake._step_volume = lambda d: App._step_volume(fake, d)
    fake._media_action = lambda name: App._media_action(fake, name)
    App._apply_hotkeys(fake)
    toast = calls.pop(0)  # a combo Windows refused is reported once, when the keys are registered
    assert toast[0] == "toast" and "Ctrl+Alt+N" in toast[1]
    for combo in ("Ctrl+Alt+P", "Ctrl+Alt+N", "Ctrl+Alt+B", "Ctrl+Alt+V", "Ctrl+Alt+Up", "Ctrl+Alt+Down"):
        bound[combo]()
    assert calls[:4] == ["play", "next", "prev", "focus"]
    assert calls[4:6] == [("vol", round(0.5 + VOLUME_STEP, 2), True), ("vol", round(0.5 - VOLUME_STEP, 2), True)]
    assert {"MediaPlayPause", "MediaNext", "MediaPrev"} <= set(bound)


def test_volume_keys_follow_the_device_that_plays():
    from xmusic.player import Player

    remote = SimpleNamespace(is_remote_active=True, snapshot_remote=lambda: ({"volume": 0.3}, {}))
    p = SimpleNamespace(connect=remote, engine=SimpleNamespace(volume=0.9))
    p._is_remote = lambda: Player._is_remote(p)
    assert Player.volume_now(p) == 0.3
    p.connect = SimpleNamespace(is_remote_active=False)
    assert Player.volume_now(p) == 0.9
