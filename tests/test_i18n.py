import ast
import pathlib
import re
from types import SimpleNamespace

from xmusic import i18n

ROOT = pathlib.Path(__file__).resolve().parent.parent
CYR = re.compile(r"[А-Яа-яЁё]")


def test_detect_respects_env_and_windows_ui_language(monkeypatch):
    monkeypatch.setenv("XMUSIC_LANG", "en")
    assert i18n.detect() == "en"
    monkeypatch.setenv("XMUSIC_LANG", "ru")
    assert i18n.detect() == "ru"
    monkeypatch.delenv("XMUSIC_LANG", raising=False)

    fake_k32 = SimpleNamespace(GetUserDefaultUILanguage=lambda: 0x0419)
    monkeypatch.setattr(i18n.ctypes, "windll", SimpleNamespace(kernel32=fake_k32))
    assert i18n.detect() == "ru"

    fake_k32.GetUserDefaultUILanguage = lambda: 0x0409  # en-US
    assert i18n.detect() == "en"

    fake_k32.GetUserDefaultUILanguage = lambda: 0x0415  # pl-PL
    assert i18n.detect() == "en"


def test_language_setting_wins_over_windows_and_env_wins_over_both(monkeypatch, tmp_path):
    import json

    monkeypatch.setenv("APPDATA", str(tmp_path))
    monkeypatch.delenv("XMUSIC_LANG", raising=False)
    monkeypatch.setattr(i18n.ctypes, "windll",
                        SimpleNamespace(kernel32=SimpleNamespace(GetUserDefaultUILanguage=lambda: 0x0419)))
    cfg = tmp_path / "xMusic" / "settings.json"
    cfg.parent.mkdir()

    assert i18n.detect() == "ru"  # no settings file yet: Windows' language
    cfg.write_text(json.dumps({"language": "en"}), encoding="utf-8")
    assert i18n.detect() == "en"
    assert i18n.system_language() == "ru"
    cfg.write_text(json.dumps({"language": "system"}), encoding="utf-8")
    assert i18n.detect() == "ru"
    cfg.write_text(json.dumps({"language": "de"}), encoding="utf-8")  # unknown: Windows' language
    assert i18n.detect() == "ru"
    cfg.write_text("{broken", encoding="utf-8")
    assert i18n.detect() == "ru"
    cfg.write_text(json.dumps({"language": "en"}), encoding="utf-8")
    monkeypatch.setenv("XMUSIC_LANG", "ru")
    assert i18n.detect() == "ru"


def test_language_setting_keeps_only_known_values(monkeypatch, tmp_path):
    monkeypatch.setenv("APPDATA", str(tmp_path))
    from xmusic.settings import Settings

    s = Settings()
    assert s.language == "system"
    assert s.update({"language": "en"}) == ["language"]
    assert s.language == "en"
    s.update({"language": "fr"})
    assert s.language == "system"
    assert Settings.load().language == "system"
    s.update({"language": "ru"})
    assert Settings.load().language == "ru"
    assert i18n.chosen_language() == "ru"


def test_every_ui_and_python_string_has_english_translation():
    missing = []
    for p in sorted((ROOT / "xmusic").rglob("*.py")):
        if p.name == "i18n.py":
            continue
        tree = ast.parse(p.read_text(encoding="utf-8-sig"), filename=str(p))
        for node in ast.walk(tree):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == "_":
                if node.args and isinstance(node.args[0], ast.Constant) and isinstance(node.args[0].value, str):
                    s = node.args[0].value
                    if CYR.search(s) and s not in i18n.EN:
                        missing.append((p.name, s))

    js = (ROOT / "xmusic" / "ui" / "app.js").read_text(encoding="utf-8")
    # the UI translator is tr() (it was renamed from t(), which a local variable used to shadow)
    for pat in (r'(?<![\w.])tr?\(\s*"([^"]+)"', r"(?<![\w.])tr?\(\s*'([^']+)'"):
        for m in re.finditer(pat, js):
            s = m.group(1)
            if CYR.search(s) and s not in i18n.EN:
                missing.append(("app.js", s))

    html = (ROOT / "xmusic" / "ui" / "index.html").read_text(encoding="utf-8")
    for m in re.finditer(r">([^<>]+)<", html):
        s = m.group(1).strip()
        if s and CYR.search(s) and s not in i18n.EN:
            missing.append(("index.html", s))
    for m in re.finditer(r'(?:title|aria-label|placeholder)="([^"]+)"', html):
        s = m.group(1).strip()
        if s and CYR.search(s) and s not in i18n.EN:
            missing.append(("index.html-attr", s))

    assert not missing, f"Missing English translations: {missing}"
