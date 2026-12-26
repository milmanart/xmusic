"""Old builds left a WebView2 profile in %TEMP% on every start: only those, and only when not in use, are removed."""
import os
import sys
import time

import pytest

from xmusic.app import sweep_stale_webview_profiles


def _profile(root, name, age_s, extra=None, owned=True):
    d = root / name
    (d / "EBWebView" / "Default").mkdir(parents=True)
    (d / "EBWebView" / "Default" / "cache.bin").write_bytes(b"x" * 1000)
    (d / "EBWebView" / "lockfile").write_bytes(b"")
    if owned:
        (d / "EBWebView" / ".xmusic-webview").write_text("1")
    if extra:
        (d / extra).write_text("keep me")
    old = time.time() - age_s
    os.utime(d, (old, old))
    return d


def test_only_stale_unused_webview_profiles_go(tmp_path):
    stale = _profile(tmp_path, "tmpstale1", 7200, owned=True)
    foreign_unmarked = _profile(tmp_path, "tmpforeign1", 7200, owned=False)
    fresh = _profile(tmp_path, "tmpfresh1", 10, owned=True)
    other = _profile(tmp_path, "tmpother1", 7200, extra="notes.txt", owned=True)  # not only EBWebView: someone else's
    unrelated = tmp_path / "keepme"
    (unrelated / "EBWebView").mkdir(parents=True)
    os.utime(unrelated, (time.time() - 7200,) * 2)
    assert sweep_stale_webview_profiles(str(tmp_path)) == 1
    assert not stale.exists()
    assert foreign_unmarked.exists() and fresh.exists() and other.exists() and unrelated.exists()


@pytest.mark.skipif(sys.platform != "win32", reason="an open file blocks deletion only on Windows")
def test_a_profile_in_use_is_left_alone(tmp_path):
    live = _profile(tmp_path, "tmplive1", 7200)
    with open(live / "EBWebView" / "lockfile", "rb"):  # WebView2 keeps it open while the profile is used
        assert sweep_stale_webview_profiles(str(tmp_path)) == 0
    assert (live / "EBWebView" / "Default" / "cache.bin").exists()
