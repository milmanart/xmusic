"""xMusic launcher (installed copy, never replaced by updates).

Starts the version named in current.json. A freshly installed version is «pending» until its window comes up
(xmusic.updater.confirm_started); if it fails to get there twice, the launcher goes back to the previous version.
"""
import json
import runpy
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CUR = ROOT / "current.json"


def pick() -> str:
    cur = json.loads(CUR.read_text(encoding="utf-8"))
    if cur.get("pending"):
        tries = int(cur.get("tries", 0)) + 1
        prev = cur.get("previous")
        if tries > 2 and prev and (ROOT / "versions" / prev / "xmusic").is_dir():
            cur = {"version": prev, "previous": None, "pending": False, "tries": 0, "rolledBackFrom": cur["version"]}
        else:
            cur["tries"] = tries
        CUR.write_text(json.dumps(cur), encoding="utf-8")
    return cur["version"]


version = pick()
sys.path.insert(0, str(ROOT / "versions" / version))
sys.argv = [sys.argv[0]] + [a for a in sys.argv[1:]]
if __name__ == "__main__":
    import multiprocessing

    multiprocessing.freeze_support()
    runpy.run_module("xmusic", run_name="__main__", alter_sys=True)
