"""The installer itself is C# (tools/installer/csharp) and was checked by hand with real clicks; here: its UI texts."""
import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parent.parent


def test_setup_ui_has_dark_and_light_themes_and_matching_ru_en_keys():
    html = (ROOT / "tools" / "installer" / "setup_ui.html").read_text(encoding="utf-8")
    assert ":root {" in html and ":root.dark {" in html
    assert "themeBtn" in html
    ru_block = re.search(r"ru:\s*\{(.*?)\},\s*\n\s*en:", html, re.S).group(1)
    en_block = re.search(r"en:\s*\{(.*?)\},\s*\n\};", html, re.S).group(1)
    ru_keys = set(re.findall(r"(\w+):\s*\"", ru_block))
    en_keys = set(re.findall(r"(\w+):\s*\"", en_block))
    assert ru_keys == en_keys
    assert {"toLight", "toDark", "unNote", "unKeep", "unAll", "needAdmin", "noWindows"} <= ru_keys


def test_app_ui_never_shadows_the_translator():
    """The UI translator is tr(); a bare t(...) call would hit a local `t` (a track) — that broke the home page."""
    js = (ROOT / "xmusic" / "ui" / "app.js").read_text(encoding="utf-8")
    assert "function tr(text, vars)" in js
    assert not re.search(r'(?<![.\w$])t\("', js)
