import multiprocessing
import sys
from pathlib import Path

# An installed version keeps its own pinned packages in <versions>/<v>/deps; put them ahead of the shared runtime so
# a version always sees exactly the dependencies it shipped with. Multiprocessing children inherit sys.path.
_DEPS = Path(__file__).resolve().parent.parent / "deps"
if _DEPS.is_dir():
    sys.path.insert(0, str(_DEPS))

if __name__ == "__main__":
    # The separator runs in a spawned child process; this guard keeps the child from starting another app.
    multiprocessing.freeze_support()
    from .app import main

    sys.exit(main())
