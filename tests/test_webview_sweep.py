"""Old builds left a WebView2 profile in %TEMP% on every start: only those, and only when not in use, are removed."""
import os
import sys
import time

import pytest

from xmusic.app import sweep_stale_webview_profiles


def _profile(root, name, age_s, extra=None):
    d = root / name
    (d / "EBWebView" / "Default").mkdir(parents=True)
    (d / "EBWebView" / "Default" / "cache.bin").write_bytes(b"x" * 1000)
    (d / "EBWebView" / "lockfile").write_bytes(b"")
    if extra:
        (d / extra).write_text("keep me")
    old = time.time() - age_s
    os.utime(d, (old, old))
    return d


def test_only_stale_unused_webview_profiles_go(tmp_path):
    stale = _profile(tmp_path, "tmpstale1", 7200)
    fresh = _profile(tmp_path, "tmpfresh1", 10)
    other = _profile(tmp_path, "tmpother1", 7200, extra="notes.txt")  # not only EBWebView: someone else's
    unrelated = tmp_path / "keepme"
    (unrelated / "EBWebView").mkdir(parents=True)
    os.utime(unrelated, (time.time() - 7200,) * 2)
    assert sweep_stale_webview_profiles(str(tmp_path)) == 1
    assert not stale.exists()
    assert fresh.exists() and other.exists() and unrelated.exists()


@pytest.mark.skipif(sys.platform != "win32", reason="an open file blocks deletion only on Windows")
def test_a_profile_in_use_is_left_alone(tmp_path):
    live = _profile(tmp_path, "tmplive1", 7200)
    with open(live / "EBWebView" / "lockfile", "rb"):  # WebView2 keeps it open while the profile is used
        assert sweep_stale_webview_profiles(str(tmp_path)) == 0
    assert (live / "EBWebView" / "Default" / "cache.bin").exists()
