"""The separator runs in its own process.

* Model loading, the STFT and the GPU calls never hold the player's GIL, so the audio callback is never starved.
* A GPU driver crash cannot take the app down.
* Turning the instrumental off really frees the RAM and the video memory: the process exits.

Windows are exchanged through shared memory (2 MB each way), commands through a pipe.
"""
from __future__ import annotations

import logging
import multiprocessing as mp
import threading
from multiprocessing import shared_memory
from pathlib import Path

import numpy as np

from .models import MdxModel
from ..i18n import _

log = logging.getLogger(__name__)

_BELOW_NORMAL_PRIORITY_CLASS = 0x4000
CLOSE_LOCK_WAIT_S = 3.0  # how long close() waits for a window that is still running before killing the child
JOIN_WAIT_S = 3.0


def _child(conn, in_name: str, out_name: str, model_key: str, path: str, device: str, denoise: bool) -> None:
    import ctypes

    try:
        ctypes.windll.kernel32.SetPriorityClass(ctypes.windll.kernel32.GetCurrentProcess(),
                                                _BELOW_NORMAL_PRIORITY_CLASS)
    except Exception:  # noqa: BLE001
        pass
    from .mdx import MdxSeparator
    from .models import MODELS

    model = MODELS[model_key]
    shm_in = shared_memory.SharedMemory(name=in_name)
    shm_out = shared_memory.SharedMemory(name=out_name)
    x = np.ndarray((2, model.chunk), dtype=np.float32, buffer=shm_in.buf)
    y = np.ndarray((2, model.chunk), dtype=np.float32, buffer=shm_out.buf)
    try:
        sep = MdxSeparator(model, Path(path), device=device, denoise=denoise)
    except Exception as e:  # noqa: BLE001 - reported to the parent
        conn.send(("error", str(e)))
        return
    conn.send(("ready", {"device": sep.device_label, "precision": sep.precision, "gpu": sep.gpu_name,
                         "ms": sep.last_ms}))
    try:
        while True:
            try:
                msg = conn.recv()
            except (EOFError, OSError):
                break
            if msg == "run":
                denoise_arg = None
            elif isinstance(msg, tuple) and msg and msg[0] == "run":
                denoise_arg = msg[1]
            else:
                break
            try:
                y[:] = sep.separate(x, denoise=denoise_arg)
                conn.send(("done", sep.last_ms))
            except Exception as e:  # noqa: BLE001
                conn.send(("error", str(e)))
    finally:
        del x, y
        shm_in.close()
        shm_out.close()


class SeparatorProcess:
    """Same interface as ``MdxSeparator`` (``separate``, ``device_label``, ``precision``, ``gpu_name``,
    ``last_ms``), backed by a child process."""

    def __init__(self, model: MdxModel, path: Path, device: str = "auto", denoise: bool = True,
                 start_timeout: float = 240.0) -> None:
        self.chunk = model.chunk
        # One window at a time over the pipe; close() takes the same lock, so a "quit" can never land in the middle of
        # a request/response pair (the child would then answer a command nobody waits for, or die with a reply queued).
        self._lock = threading.Lock()
        self._closing = False
        nbytes = 2 * model.chunk * 4
        self._shm_in = shared_memory.SharedMemory(create=True, size=nbytes)
        self._shm_out = shared_memory.SharedMemory(create=True, size=nbytes)
        self._x = np.ndarray((2, model.chunk), dtype=np.float32, buffer=self._shm_in.buf)
        self._y = np.ndarray((2, model.chunk), dtype=np.float32, buffer=self._shm_out.buf)
        ctx = mp.get_context("spawn")
        self._conn, child_conn = ctx.Pipe()
        self._proc = ctx.Process(
            target=_child, name="xmusic-separator", daemon=True,
            args=(child_conn, self._shm_in.name, self._shm_out.name, model.key, str(path), device, denoise),
        )
        self._proc.start()
        child_conn.close()
        self.last_ms = 0.0
        try:
            if not self._conn.poll(start_timeout):
                raise RuntimeError(_("модель не запустилась вовремя"))
            kind, info = self._conn.recv()
        except (EOFError, OSError) as e:
            self.close()
            raise RuntimeError(_("процесс модели завершился: {e}", e=e)) from e
        except Exception:
            self.close()
            raise
        if kind != "ready":
            self.close()
            raise RuntimeError(info)
        self.device_label = info["device"]
        self.precision = info["precision"]
        self.gpu_name = info["gpu"]
        self.last_ms = info["ms"]
        log.info("separator process %d: %s %s (%s)", self._proc.pid, self.device_label, self.precision,
                 self.gpu_name or "-")

    def separate(self, mix: np.ndarray, denoise: bool | None = None) -> np.ndarray:
        with self._lock:
            if self._closing:
                raise RuntimeError("separator is closing")  # same wording as render.py's "separator unavailable"
            self._x[:] = mix
            self._conn.send("run" if denoise is None else ("run", denoise))
            if not self._conn.poll(120.0):
                raise RuntimeError(_("модель не ответила"))
            kind, value = self._conn.recv()
            if kind != "done":
                raise RuntimeError(value)
            self.last_ms = value
            return self._y.copy()

    def close(self) -> None:
        """Stop the child without racing a running window.

        The pipe is used under ``self._lock``, so closing takes the same lock and waits for a bounded time; a window
        that does not let go (GPU stuck, model still loading) has its process killed, which breaks its ``poll``/``recv``
        at once instead of waiting out the 120 s model timeout.
        """
        proc = getattr(self, "_proc", None)
        if self._lock.acquire(timeout=CLOSE_LOCK_WAIT_S):
            try:
                self._closing = True
                try:
                    self._conn.send("quit")
                except Exception:  # noqa: BLE001 - the child may already be gone
                    pass
            finally:
                self._lock.release()
        else:
            self._closing = True
            log.warning("separator %s is still busy: killing it", getattr(proc, "pid", "?"))
        if proc is not None:
            proc.join(JOIN_WAIT_S)
            if proc.is_alive():
                proc.terminate()
                proc.join(JOIN_WAIT_S)
            if proc.is_alive():
                try:
                    proc.kill()
                except Exception:  # noqa: BLE001 - already gone
                    pass
                proc.join(1.0)
        for name in ("_x", "_y"):
            if hasattr(self, name):
                delattr(self, name)
        for shm in (getattr(self, "_shm_in", None), getattr(self, "_shm_out", None)):
            if shm is not None:
                try:
                    shm.close()
                    shm.unlink()
                except Exception:  # noqa: BLE001
                    pass
