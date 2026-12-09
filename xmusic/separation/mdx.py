"""MDX-Net vocal removal on ONNX Runtime: DirectML on any DX12 GPU (NVIDIA, AMD, Intel), CPU as the fallback."""
from __future__ import annotations

import hashlib
import logging
import os
import time
import urllib.request
from pathlib import Path
from typing import Callable

import numpy as np

from ..paths import model_dirs
from .models import MdxModel
from .stft import MdxStft

log = logging.getLogger(__name__)


def find_model(model: MdxModel) -> Path | None:
    for d in model_dirs():
        p = d / model.filename
        if p.is_file() and p.stat().st_size == model.size_bytes:
            return p
    return None


def download_model(model: MdxModel, progress: Callable[[float], None] | None = None) -> Path:
    """Fetch the model from UVR's release into the per-user folder and check its SHA-256."""
    target_dir = model_dirs()[-1]
    target_dir.mkdir(parents=True, exist_ok=True)
    target = target_dir / model.filename
    part = target.with_suffix(".part")
    sha = hashlib.sha256()
    done = 0
    req = urllib.request.Request(model.url, headers={"User-Agent": "xMusic"})
    with urllib.request.urlopen(req, timeout=30) as resp, open(part, "wb") as f:
        while True:
            block = resp.read(1 << 16)
            if not block:
                break
            f.write(block)
            sha.update(block)
            done += len(block)
            if progress:
                progress(min(1.0, done / model.size_bytes))
    if sha.hexdigest() != model.sha256:
        part.unlink(missing_ok=True)
        raise RuntimeError("model checksum mismatch, download discarded")
    part.replace(target)
    return target


def fp16_variant(path: Path) -> Path | None:
    """A half-precision copy of the model for GPUs (built once, next to the original). On an RTX 3060 it runs in
    58 ms instead of 109 ms and differs from FP32 by -42 dB, far below the separation error itself (~-15 dB)."""
    target = path.with_name(path.stem + ".fp16.onnx")
    if target.is_file():
        return target
    # Runs inside the separator process (see worker.py), so holding the GIL here never touches the player.
    tmp = target.with_suffix(".tmp")
    try:
        import warnings

        import onnx
        from onnxconverter_common import float16

        with warnings.catch_warnings():
            warnings.simplefilter("ignore")
            converted = float16.convert_float_to_float16(onnx.load(str(path)), keep_io_types=True)
        onnx.save(converted, str(tmp))
        tmp.replace(target)
        return target
    except Exception as e:  # noqa: BLE001 - FP32 still works
        tmp.unlink(missing_ok=True)
        log.warning("fp16 conversion failed, staying on fp32: %s", e)
        return None


def lower_gpu_priority() -> None:
    """Ask the GPU scheduler to serve games and other apps first (below-normal priority class)."""
    try:
        import ctypes

        gdi = ctypes.WinDLL("gdi32")
        fn = gdi.D3DKMTSetProcessSchedulingPriorityClass
        fn.argtypes = [ctypes.c_void_p, ctypes.c_int]
        fn(ctypes.windll.kernel32.GetCurrentProcess(), 1)  # D3DKMT_SCHEDULINGPRIORITYCLASS_BELOW_NORMAL
    except Exception:  # noqa: BLE001 - best effort
        pass


class MdxSeparator:
    def __init__(self, model: MdxModel, path: Path, device: str = "auto", denoise: bool = True) -> None:
        import onnxruntime as ort

        self.model = model
        self.denoise = denoise
        self.stft = MdxStft(model.n_fft, model.hop, model.dim_f)
        self.chunk = model.chunk
        avail = ort.get_available_providers()
        attempts: list[tuple[str, Path, list]] = []
        if device in ("auto", "gpu"):
            gpu_path = path
            if "DmlExecutionProvider" in avail or "CUDAExecutionProvider" in avail:
                gpu_path = fp16_variant(path) or path
            if "CUDAExecutionProvider" in avail:
                attempts.append(("CUDA", gpu_path, [("CUDAExecutionProvider", {}), "CPUExecutionProvider"]))
            if "DmlExecutionProvider" in avail:
                attempts.append((
                    "DirectML", gpu_path,
                    [("DmlExecutionProvider", {"performance_preference": "high_performance", "device_filter": "gpu"}),
                     "CPUExecutionProvider"],
                ))
                attempts.append(("DirectML", gpu_path,
                                 [("DmlExecutionProvider", {"device_id": 0}), "CPUExecutionProvider"]))
        attempts.append(("CPU", path, ["CPUExecutionProvider"]))

        last_error: Exception | None = None
        for label, model_path, providers in attempts:
            so = ort.SessionOptions()
            so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
            so.log_severity_level = 3
            uses_dml = any((p[0] if isinstance(p, tuple) else p) == "DmlExecutionProvider" for p in providers)
            if uses_dml:
                so.enable_mem_pattern = False
                so.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
            else:
                # Leave cores for the UI and the audio callback.
                so.intra_op_num_threads = max(2, (os.cpu_count() or 4) // 2)
            try:
                self.sess = ort.InferenceSession(str(model_path), sess_options=so, providers=providers)
            except Exception as e:  # noqa: BLE001 - try the next provider
                last_error = e
                log.warning("separator: %s unavailable: %s", label, e)
                continue
            active = self.sess.get_providers()[0]
            self.device_label = {"DmlExecutionProvider": "DirectML", "CUDAExecutionProvider": "CUDA"}.get(
                active, "CPU")
            self.precision = "FP16" if model_path.name.endswith(".fp16.onnx") else "FP32"
            if self.device_label != "CPU":
                lower_gpu_priority()
            break
        else:
            raise RuntimeError(f"no ONNX Runtime provider could load the model: {last_error}")

        inp = self.sess.get_inputs()[0]
        self.input_name = inp.name
        shape = inp.shape
        if isinstance(shape[2], int) and shape[2] != model.dim_f:
            raise RuntimeError(f"model expects dim_f {shape[2]}, table says {model.dim_f}")
        if isinstance(shape[3], int) and shape[3] != model.dim_t:
            raise RuntimeError(f"model expects dim_t {shape[3]}, table says {model.dim_t}")
        self.gpu_name = _gpu_name() if self.device_label != "CPU" else None
        self.last_ms = 0.0
        # Single fast warm-up so the first real window runs at full speed with minimal cold start.
        self.separate(np.zeros((2, self.chunk), dtype=np.float32), denoise=False)
        log.info("separator ready on %s %s (%s), denoise=%s, %.0f ms/window",
                 self.device_label, self.precision, self.gpu_name or "-", denoise, self.last_ms)

    def _run(self, spec: np.ndarray) -> np.ndarray:
        return self.sess.run(None, {self.input_name: spec})[0]

    def separate(self, mix: np.ndarray, denoise: bool | None = None) -> np.ndarray:
        """``mix``: float32 ``[2, chunk]`` in [-1, 1] → the instrumental, same shape."""
        t0 = time.perf_counter()
        spec = self.stft.forward(mix)
        spec[:, :, :3, :] = 0.0
        use_denoise = self.denoise if denoise is None else denoise
        if use_denoise:
            pred = 0.5 * self._run(spec) - 0.5 * self._run(-spec)
        else:
            pred = self._run(spec)
        y = self.stft.inverse(pred, self.chunk)
        y *= self.model.compensate
        if self.model.primary != "Instrumental":
            y = mix - y
        self.last_ms = (time.perf_counter() - t0) * 1000.0
        return y


def _gpu_name() -> str | None:
    """The high-performance adapter's name, for the settings page."""
    try:
        import ctypes
        import ctypes.wintypes as wt

        class DXGI_ADAPTER_DESC1(ctypes.Structure):
            _fields_ = [
                ("Description", wt.WCHAR * 128), ("VendorId", wt.UINT), ("DeviceId", wt.UINT),
                ("SubSysId", wt.UINT), ("Revision", wt.UINT), ("DedicatedVideoMemory", ctypes.c_size_t),
                ("DedicatedSystemMemory", ctypes.c_size_t), ("SharedSystemMemory", ctypes.c_size_t),
                ("AdapterLuid", ctypes.c_int64), ("Flags", wt.UINT),
            ]

        factory = ctypes.c_void_p()
        # IID_IDXGIFactory1 {770aae78-f26f-4dba-a829-253c83d1b387}, in GUID memory order
        iid = (ctypes.c_ubyte * 16)(*bytes.fromhex("78ae0a776ff2ba4da829253c83d1b387"))
        if ctypes.windll.dxgi.CreateDXGIFactory1(ctypes.byref(iid), ctypes.byref(factory)) != 0:
            return None
        vtbl = ctypes.cast(factory, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
        enum_adapters1 = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, wt.UINT, ctypes.POINTER(ctypes.c_void_p))(
            vtbl[12])
        best, best_mem = None, -1
        i = 0
        while True:
            adapter = ctypes.c_void_p()
            if enum_adapters1(factory, i, ctypes.byref(adapter)) != 0:
                break
            avt = ctypes.cast(adapter, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
            get_desc1 = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.POINTER(DXGI_ADAPTER_DESC1))(avt[10])
            desc = DXGI_ADAPTER_DESC1()
            if get_desc1(adapter, ctypes.byref(desc)) == 0 and not (desc.Flags & 2):  # skip software adapters
                if desc.DedicatedVideoMemory > best_mem:
                    best, best_mem = desc.Description, desc.DedicatedVideoMemory
            release = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(avt[2])
            release(adapter)
            i += 1
        ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(vtbl[2])(factory)
        return best
    except Exception:  # noqa: BLE001 - cosmetic only
        return None
