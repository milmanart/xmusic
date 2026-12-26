"""In-process async stress benchmark for Connect Broker (50 concurrent clients, bursts, slow consumers, transfer contention)."""
from __future__ import annotations

import asyncio
import json
import os
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from websockets.asyncio.client import connect as ws_connect
from websockets.asyncio.server import serve

from connect_server import server as S


def _rss_bytes() -> int:
    if os.name == "nt":
        import ctypes
        from ctypes import wintypes

        class PROCESS_MEMORY_COUNTERS(ctypes.Structure):
            _fields_ = [
                ("cb", wintypes.DWORD),
                ("PageFaultCount", wintypes.DWORD),
                ("PeakWorkingSetSize", ctypes.c_size_t),
                ("WorkingSetSize", ctypes.c_size_t),
                ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
                ("QuotaNonPagedPoolUsage", ctypes.c_size_t),
                ("PagefileUsage", ctypes.c_size_t),
                ("PeakPagefileUsage", ctypes.c_size_t),
            ]

        counters = PROCESS_MEMORY_COUNTERS()
        counters.cb = ctypes.sizeof(counters)
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.GetCurrentProcess.restype = wintypes.HANDLE
        psapi = ctypes.WinDLL("psapi", use_last_error=True)
        psapi.GetProcessMemoryInfo.argtypes = [wintypes.HANDLE, ctypes.POINTER(PROCESS_MEMORY_COUNTERS), wintypes.DWORD]
        psapi.GetProcessMemoryInfo.restype = wintypes.BOOL
        proc = kernel32.GetCurrentProcess()
        if psapi.GetProcessMemoryInfo(proc, ctypes.byref(counters), counters.cb):
            return int(counters.WorkingSetSize)
    try:
        for line in Path("/proc/self/status").read_text(encoding="utf-8").splitlines():
            if line.startswith("VmRSS:"):
                return int(line.split()[1]) * 1024
    except OSError:
        pass
    return 0


async def _run_bench() -> dict:
    with tempfile.TemporaryDirectory(prefix="xmusic-bench-") as tmp:
        data_dir = Path(tmp)
        broker = S.Broker(data_dir, trust_proxy=True)

        # Pre-seed 25 accounts x 2 devices (50 clients total).
        creds: list[tuple[int, str, str, str]] = []
        for idx in range(25):
            acc = broker.store.create_account(f"bench-sub-{idx}", {"name": f"PC-{idx}", "platform": "windows"})
            did1, tok1 = broker.store.add_device(acc, {"name": f"PC-{idx}", "platform": "windows"})
            did2, tok2 = broker.store.add_device(acc, {"name": f"Phone-{idx}", "platform": "android"})
            creds.append((idx, tok1, did1, f"198.51.100.{idx + 1}"))
            creds.append((idx, tok2, did2, f"198.51.101.{idx + 1}"))
        broker.store.write_prepared(broker.store.prepare_flush())

        max_lag_ms = 0.0
        peak_rss = _rss_bytes()

        async with serve(broker.handler, "127.0.0.1", 0, max_size=S.MAX_MSG, max_queue=16, compression=None) as srv:
            port = srv.sockets[0].getsockname()[1]
            url = f"ws://127.0.0.1:{port}/v1/ws"

            # Connect all 50 clients with distinct X-Real-IP headers.
            sockets = []
            for i, (_acc_idx, tok, _did, ip) in enumerate(creds):
                ws = await ws_connect(url, proxy=None, additional_headers={"X-Real-IP": ip}, max_size=256 * 1024)
                await ws.send(json.dumps({"t": "auth.token", "id": 1, "token": tok}))
                r = json.loads(await ws.recv())
                assert r["t"] == "auth.ok", r
                await ws.send(json.dumps({
                    "t": "hello", "id": 2, "proto": S.PROTO,
                    "device": {"name": f"Dev-{i}", "platform": "windows" if i % 2 == 0 else "android"},
                }))
                w = json.loads(await ws.recv())
                assert w["t"] == "welcome", w
                sockets.append(ws)

            stop_lag = asyncio.Event()

            async def measure_loop_lag() -> None:
                nonlocal max_lag_ms, peak_rss
                while not stop_lag.is_set():
                    t0 = time.perf_counter()
                    await asyncio.sleep(0.01)
                    lag = (time.perf_counter() - t0 - 0.01) * 1000.0
                    if lag > max_lag_ms:
                        max_lag_ms = lag
                    rss = _rss_bytes()
                    if rss > peak_rss:
                        peak_rss = rss

            lag_task = asyncio.create_task(measure_loop_lag())

            async def drain_until(ws, target_re: int | None = None, timeout: float = 4.0):
                deadline = time.monotonic() + timeout
                out = []
                while time.monotonic() < deadline:
                    try:
                        raw = await asyncio.wait_for(ws.recv(), timeout=0.05)
                    except asyncio.TimeoutError:
                        if target_re is None:
                            return out
                        continue
                    msg = json.loads(raw)
                    out.append(msg)
                    if target_re is not None and msg.get("re") == target_re:
                        return out
                return out

            # Burst state.put + cmd across first 24 active devices while readers drain,
            # leaving pair 24 as a slow consumer test (receiver doesn't drain until end of burst).
            async def drive_pair(pair_idx: int) -> None:
                pc = sockets[pair_idx * 2]
                phone = sockets[pair_idx * 2 + 1]
                rev = 0
                for step in range(15):
                    mid = 100 + step
                    await pc.send(json.dumps({
                        "t": "state.put", "id": mid, "base_rev": rev,
                        "patch": {"track_id": f"t-{step}", "is_playing": True, "position_ms": step * 100},
                    }))
                    msgs = await drain_until(pc, target_re=mid)
                    ok = [m for m in msgs if m.get("re") == mid]
                    assert ok and "rev" in ok[0], ok
                    rev = ok[0]["rev"]
                    await phone.send(json.dumps({"t": "cmd", "op": "seek", "position_ms": step * 50}))
                if pair_idx < 24:
                    await drain_until(phone, target_re=None, timeout=0.15)

            await asyncio.gather(*(drive_pair(i) for i in range(25)))

            # 3 concurrent transfer attempts on account 0 must return transfer_busy on the 3rd.
            pc0 = sockets[0]
            phone0_did = creds[1][2]
            await pc0.send(json.dumps({"t": "transfer", "id": 9001, "to": phone0_did, "play": True}))
            await pc0.send(json.dumps({"t": "transfer", "id": 9002, "to": phone0_did, "play": True}))
            await asyncio.sleep(0.05)
            await pc0.send(json.dumps({"t": "transfer", "id": 9003, "to": phone0_did, "play": True}))
            saw_busy = False
            for m in await drain_until(pc0, target_re=9003, timeout=3.0):
                if m.get("re") == 9003 and m.get("code") == "transfer_busy":
                    saw_busy = True
            assert saw_busy, "Expected transfer_busy on 3rd concurrent transfer"

            stop_lag.set()
            await lag_task

            for ws in sockets:
                await ws.close()
            await asyncio.sleep(0.25)

        assert not broker.live, f"Leaked live accounts: {list(broker.live)}"
        assert broker.store.loaded == 0, f"Leaked store entries: {broker.store.loaded}"
        cur = asyncio.current_task()
        dangling = [t for t in asyncio.all_tasks() if t is not cur and not t.done()]
        assert not dangling, f"Leaked asyncio tasks: {dangling}"
        rss_mb = peak_rss / (1024 * 1024)
        assert rss_mb < 128.0, f"Peak RSS too high: {rss_mb:.1f} MiB"
        assert max_lag_ms < 500.0, f"Event-loop lag too high: {max_lag_ms:.1f} ms"
        return {"clients": len(creds), "peak_rss_mb": round(rss_mb, 2), "max_loop_lag_ms": round(max_lag_ms, 2)}


def main() -> int:
    stats = asyncio.run(_run_bench())
    print(json.dumps(stats))
    return 0


if __name__ == "__main__":
    sys.exit(main())
