"""Install (or repair) the updatable copy of xMusic in ``~/xMusic`` from the signed feed, and point the desktop
shortcut at it. Run once with the project's Python: .venv\\Scripts\\python.exe tools\\install_app.py
Later versions arrive through the «Обновить» button in the app."""
from __future__ import annotations

import io
import json
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

SRC = Path(__file__).resolve().parent.parent
HOME = Path.home() / "xMusic"
sys.path.insert(0, str(SRC))
from xmusic.updater import verify_manifest  # noqa: E402


def main() -> int:
    cfg = json.loads((SRC / "xmusic" / "update_config.json").read_text(encoding="utf-8"))
    feed = Path(cfg["feed"])
    raw = (feed / "latest.json").read_bytes()
    man = verify_manifest(raw, (feed / "latest.json.sig").read_text(), cfg["publicKey"])
    v = man["version"]
    venv = HOME / "venv"
    if not (venv / "Scripts" / "python.exe").is_file():
        print("creating", venv)
        subprocess.run(["py", "-3.12", "-m", "venv", str(venv)], check=True)
    dest = HOME / "versions" / v
    if not (dest / "xmusic").is_dir():
        data = (feed / man["file"]).read_bytes()
        dest.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(io.BytesIO(data)) as z:
            z.extractall(dest)
    print("installing dependencies…")
    subprocess.run([str(venv / "Scripts" / "python.exe"), "-m", "pip", "install", "-q", "--upgrade", "pip"], check=True)
    subprocess.run([str(venv / "Scripts" / "python.exe"), "-m", "pip", "install", "-q", "-r",
                    str(dest / "requirements.txt")], check=True)
    shutil.copy2(SRC / "tools" / "launcher.pyw", HOME / "launcher.pyw")
    (HOME / "current.json").write_text(json.dumps({"version": v, "previous": None, "pending": False, "tries": 0}),
                                       encoding="utf-8")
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
