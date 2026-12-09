import multiprocessing
import sys

if __name__ == "__main__":
    # The separator runs in a spawned child process; this guard keeps the child from starting another app.
    multiprocessing.freeze_support()
    from .app import main

    sys.exit(main())
