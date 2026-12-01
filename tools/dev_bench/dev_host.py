"""Dev bench for M3: local broker (test Google keys) + a "PC" device that is a real GpuHost (host.py).
--mock: half-gain instead of the model.

Run from the repo root:  .venv\\Scripts\\python <this file>
Broker: ws://127.0.0.1:8095/v1/ws (emulator: ws://10.0.2.2:8095/v1/ws). Control: http://127.0.0.1:8096/<cmd>
  /pair                      -> new 6-digit code from the PC
  /state                     -> current state, queue size and devices as the PC sees them
  /pcplay?vid=..&title=..    -> the PC becomes active and "plays" a one-item queue
  /cmd?action=pause&args={}  -> remote command from the PC
  /transfer?to=<device_id|phone>&play=1
Every message the PC receives is printed (tokens are never printed).
"""
import asyncio
import logging
import itertools
import json
import shutil
import sys
import time
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path.cwd()))
sys.path.insert(0, str(Path.cwd() / "tests"))
from websockets.asyncio.client import connect  # noqa: E402

from connect_server import server as S  # noqa: E402
from test_connect_server import TEST_AUD_MOBILE, TEST_AUD_PC, _JWKS, make_id_token  # noqa: E402
from connect_server.google import GoogleKeys  # noqa: E402

PC = {"name": "Bench-GPU-PC", "platform": "windows", "model": "bench", "app_version": "0.0.1"}
DATA = Path.home() / "xMusic" / "dev-connect-data"  # outside the repo
MAIN_LOOP = None
HOST = None
ids = itertools.count(1)
pc = {"ws": None, "pending": {}, "state": {}, "queue": {}, "devices": [], "did": None}


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


async def req(t, **body):
    mid = next(ids)
    fut = asyncio.get_running_loop().create_future()
    pc["pending"][mid] = fut
    await pc["ws"].send(json.dumps({"t": t, "id": mid, **body}))
    return await asyncio.wait_for(fut, 8)


async def reader():
    async for raw in pc["ws"]:
        m = json.loads(raw)
        t = m.get("t")
        if m.get("re") in pc["pending"]:
            pc["pending"].pop(m["re"]).set_result(m)
        if t == "state":
            pc["state"] = m["state"]
        elif t == "queue":
            pc["queue"] = m["queue"]
        elif t == "devices":
            pc["devices"] = m["devices"]
        if t in ("pong", "time"):
            continue
        if t and t.startswith("rtc."):
            log("PC <- rtc", t, "from", m.get("from"), "sid", m.get("sid"))
            HOST.handle_signal(m)
            continue
        shown = {k: v for k, v in m.items() if k not in ("device_token", "queue")}
        if t == "queue":
            shown["items"] = len(m["queue"].get("items", []))
        log("PC <-", json.dumps(shown, ensure_ascii=False)[:600])
        if t == "cmd":
            await pc["ws"].send(json.dumps({"t": "cmd.result", "re": m["id"], "to": m["from"], "ok": True}))
        elif t == "yield":
            st = pc["state"]
            pos = int(st.get("position_ms", 0)) + (int(time.time() * 1000) - int(st.get("server_ts", 0)) if st.get("is_playing") else 0)
            await pc["ws"].send(json.dumps({"t": "state.put", "id": next(ids), "base_rev": st.get("rev", 0),
                                            "patch": {"is_playing": False, "position_ms": pos}}))
            await pc["ws"].send(json.dumps({"t": "yielded", "xfer": m["xfer"]}))
        elif t == "take":
            st = m["state"]
            await pc["ws"].send(json.dumps({"t": "state.put", "id": next(ids), "base_rev": st.get("rev", 0),
                                            "patch": {"is_playing": True}}))


def _v(x):
    return x() if callable(x) else x


async def http(reader_, writer):
    line = (await reader_.readline()).decode()
    while (await reader_.readline()) not in (b"\r\n", b""):
        pass
    path = line.split(" ")[1] if " " in line else "/"
    u = urllib.parse.urlparse(path)
    q = dict(urllib.parse.parse_qsl(u.query))
    try:
        if u.path == "/pair":
            r = await req("pair.create")
            out = {"code": r.get("code")}
        elif u.path == "/state":
            out = {"state": pc["state"], "queue_items": len(pc["queue"].get("items", [])),
                   "devices": [{k: d.get(k) for k in ("device_id", "name", "online", "is_active")} for d in pc["devices"]]}
        elif u.path == "/host":
            r = getattr(HOST, "renderer", None)
            out = {"renderer": dict(getattr(r, "status", {}) or {})}
            for pid, peer in list(HOST._peers.items()):
                jobs = {}
                for jid, j in list(peer.jobs.items()):
                    jobs[jid] = {"epoch": j.epoch, "from": j.win_from, "until": j.win_until, "init": len(j.init_bytes),
                                 "src_end": j.src_end, "pcm_end": _v(j.pcm.max_end), "pcm_bytes": _v(j.pcm.nbytes),
                                 "segments": len(j._inst44), "emit_at": j._emit_at, "tx_seq": j._tx_seq,
                                 "decoders": len(j._decoders), "closed": j.closed}
                out[pid] = {"xa": getattr(peer.xa, "readyState", None), "xc": getattr(peer.xc, "readyState", None),
                            "state": peer.pc.connectionState, "early": peer._early_bytes, "jobs": jobs}
        elif u.path == "/pcplay":
            item = {"video_id": q.get("vid", "5qZQEq_C3vc"), "title": q.get("title", "Numb"), "artists": ["Linkin Park"],
                    "duration_ms": 187000}
            r = await req("state.put", base_rev=pc["state"].get("rev", 0),
                          patch={"track_id": item["video_id"], "index": 0, "position_ms": int(q.get("pos", 10000)),
                                 "is_playing": True}, queue={"context": "bench", "items": [item]})
            out = r
        elif u.path == "/cmd":
            r = await req("cmd", action=q["action"], args=json.loads(q.get("args", "{}")))
            out = r
        elif u.path == "/transfer":
            to = q["to"]
            if to == "phone":
                to = next(d["device_id"] for d in pc["devices"] if d["device_id"] != pc["did"])
            out = await req("transfer", to=to, play=q.get("play", "1") == "1")
        else:
            out = {"error": "unknown"}
    except Exception as e:  # noqa: BLE001
        out = {"error": repr(e)}
    body = json.dumps(out, ensure_ascii=False).encode()
    writer.write(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body)
    await writer.drain()
    writer.close()


class BenchConnect:
    def send_rtc(self, msg_type, to, sid, **payload):
        log("PC -> rtc", msg_type, "to", to)
        asyncio.run_coroutine_threadsafe(pc["ws"].send(json.dumps({"t": msg_type, "to": to, "sid": sid, **payload})), MAIN_LOOP)


def make_host():
    import numpy as np
    from xmusic.connect.host import GpuHost
    from xmusic.settings import Settings
    st = Settings(connect_gpu_host=True, connect_p2p_allowed=False)
    if "--mock" in sys.argv:
        return GpuHost(st, renderer=None, connect=BenchConnect(),
                       separator_fn=lambda mix: ((0.5 * mix).astype(np.float32), {"model": "mock-half", "device": "cpu"}))
    from xmusic.render import RenderScheduler
    return GpuHost(st, RenderScheduler(st, lambda: 0), BenchConnect())


async def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(levelname)s %(message)s")
    for noisy in ("aioice", "aiortc", "websockets"):
        logging.getLogger(noisy).setLevel(logging.WARNING)
    global MAIN_LOOP, HOST
    MAIN_LOOP = asyncio.get_running_loop()
    HOST = make_host()
    if "--fresh" in sys.argv and DATA.exists():
        shutil.rmtree(DATA)
    DATA.mkdir(exist_ok=True)
    loop = asyncio.get_running_loop()
    ready, stop = loop.create_future(), asyncio.Event()
    keys = GoogleKeys(fetch=lambda: (_JWKS, 3600.0))
    task = asyncio.create_task(S.run("127.0.0.1", 8095, DATA, False, ready=ready, stop=stop,
                                     google_audiences={TEST_AUD_PC, TEST_AUD_MOBILE}, google_keys=keys))
    await ready
    log("broker on ws://127.0.0.1:8095/v1/ws")
    pc["ws"] = await connect("ws://127.0.0.1:8095/v1/ws", proxy=None, user_agent_header="xMusic/bench (windows)")
    rt = asyncio.create_task(reader())
    ok = await req("auth.google", id_token=make_id_token(aud=TEST_AUD_PC), device=PC)
    pc["did"] = ok.get("device_id")
    w = await req("hello", proto=1, device=PC, caps={"playback": True, "gpu_host": True, "host_available": True, "host_load": 0.0})
    pc["state"], pc["queue"], pc["devices"] = w["state"], w["queue"], w["devices"]
    log("PC signed in:", pc["did"])
    srv = await asyncio.start_server(http, "127.0.0.1", 8096)
    log("control on http://127.0.0.1:8096")
    async with srv:
        await asyncio.gather(rt, task)


if __name__ == "__main__":  # the separator child process (spawn) re-imports this file
    asyncio.run(main())
