"""Install (or repair) the updatable copy of xMusic in ``~/xMusic`` from the signed feed, and point the desktop
shortcut at it. Run once with the project's Python: .venv\\Scripts\\python.exe tools\\install_app.py
Later versions arrive through the «Обновить» button in the app."""
from __future__ import annotations

import json
import shutil
import subprocess
import sys
from pathlib import Path

SRC = Path(__file__).resolve().parent.parent
HOME = Path.home() / "xMusic"
sys.path.insert(0, str(SRC))
from xmusic import updater  # noqa: E402


def main() -> int:
    cfg = json.loads((SRC / "xmusic" / "update_config.json").read_text(encoding="utf-8"))
    # The feed may be a local folder or an https URL; _read handles both, a bare Path() would break the latter.
    feed = str(cfg["feed"])
    raw = updater._read(feed, "latest.json")
    man = updater.verify_manifest(raw, updater._read(feed, "latest.json.sig", timeout=15).decode("utf-8"),
                                  cfg["publicKey"])
    v = man["version"]
    venv = HOME / "venv"
    if not (venv / "Scripts" / "python.exe").is_file():
        print("creating", venv)
        subprocess.run(["py", "-3.12", "-m", "venv", str(venv)], check=True)
    dest = HOME / "versions" / v
    if not (dest / "xmusic").is_dir():
        # Same size/SHA-256 check and zip-slip guard as the in-app updater.
        data = updater._read(feed, man["file"], timeout=120, expected_size=int(man["size"]))
        dest.mkdir(parents=True, exist_ok=True)
        updater.verify_and_extract(data, man, dest)
    print("installing dependencies…")
    subprocess.run([str(venv / "Scripts" / "python.exe"), "-m", "pip", "install", "-q", "--upgrade", "pip"], check=True)
    subprocess.run([str(venv / "Scripts" / "python.exe"), "-m", "pip", "install", "-q", "-r",
                    str(dest / "requirements.txt")], check=True)
    shutil.copy2(SRC / "tools" / "launcher.pyw", HOME / "launcher.pyw")
    updater._write_json_atomic(HOME / "current.json",
                               {"version": v, "previous": None, "pending": False, "tries": 0})
    models = HOME / "models"
    models.mkdir(exist_ok=True)
    for m in (SRC / "models").glob("*.onnx"):
        if not (models / m.name).exists():
            shutil.copy2(m, models / m.name)
    for j in (SRC / "models").glob("*.json"):
        shutil.copy2(j, models / j.name)
    ps = f"""
$s = New-Object -ComObject WScript.Shell
$l = $s.CreateShortcut([Environment]::GetFolderPath('Desktop') + '\\xMusic.lnk')
$l.TargetPath = '{venv}\\Scripts\\pythonw.exe'
$l.Arguments = '"{HOME}\\launcher.pyw"'
$l.WorkingDirectory = '{HOME}'
$l.IconLocation = '{dest}\\xmusic\\ui\\xmusic.ico,0'
$l.Description = 'xMusic'
$l.Save()
"""
    subprocess.run(["powershell", "-NoProfile", "-Command", ps], check=True)
    shutil.copy2(dest / "xmusic" / "ui" / "xmusic.ico", HOME / "xmusic.ico")
    subprocess.run(["powershell", "-NoProfile", "-Command",
                    f"$s=New-Object -ComObject WScript.Shell;$l=$s.CreateShortcut([Environment]::GetFolderPath('Desktop')+'\\xMusic.lnk');$l.IconLocation='{HOME}\\xmusic.ico,0';$l.Save()"],
                   check=True)
    print(f"xMusic {v} installed in {HOME}; desktop shortcut updated")
    return 0


if __name__ == "__main__":
    sys.exit(main())
