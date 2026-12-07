"""Integration bench for B4-2/B4-3: the Android emulator as the account's Focus host.

Local broker (test Google keys, same as ``dev_host.py``) on ws://127.0.0.1:8095/v1/ws plus two Python devices
of one test account: "Bench-PC" (platform windows) and "Bench-Phone" (platform android, the offerer). Both are
signed in with ``auth.google`` (``make_id_token``) and ``hello proto 1``. Control is HTTP on 127.0.0.1:8096:

  /pair                       -> a 6-digit pair code from Bench-PC and the adb line that starts the emulator with it
  /devices                    -> devices + the account host as each bench device sees them
  /pc_host?on=1&takeover=1    -> Bench-PC claims (on=1) or releases (on=0) the Focus role via device.update
  /run                        -> B4-3 probe against the emulator host: rtc.offer over the broker, a 6.5 s
                                 WebM/Opus job (Cues before the first Cluster), INST_PCM alignment, seek cancel,
                                 garbage input and the idle close. Returns a JSON verdict.
  /roles                      -> B4-2 role transfer: Bench-PC takes the role with takeover, then the operator
                                 toggles the emulator host on; Bench-PC must get host.release

Run from the xMusic repo root with its venv:
  .venv\\Scripts\\python mobile/tools/dev_bench/android_host_bench.py [--fresh]
  .venv\\Scripts\\python mobile/tools/dev_bench/android_host_bench.py --selftest [--fresh]

``--selftest`` needs no emulator: the broker and both bench devices, a not_host check and a host.release check
between the two bench devices, plus the WebM layout/reference self-check. ``--fresh`` wipes the broker data dir.
The emulator must be a debug build; /run needs ``--es focus_host_mock 1`` (the separator returns 0.5 x the window
centre, device "Mock"). Tokens, SDP and ICE candidates are never printed.
"""
import asyncio
import io
import itertools
import json
import logging
import shutil
import struct
import sys
import time
import urllib.parse
from pathlib import Path

import av
import numpy as np

sys.path.insert(0, str(Path.cwd()))
sys.path.insert(0, str(Path.cwd() / "tests"))
from aiortc import RTCConfiguration, RTCPeerConnection, RTCSessionDescription  # noqa: E402
from aiortc.sdp import candidate_from_sdp  # noqa: E402
from websockets.asyncio.client import connect  # noqa: E402

from connect_server import server as S  # noqa: E402
from connect_server.google import GoogleKeys  # noqa: E402
from test_connect_server import TEST_AUD_MOBILE, TEST_AUD_PC, _JWKS, make_id_token  # noqa: E402
from xmusic.connect.host import (  # noqa: E402
    FLAG_LAST,
    HEADER_FMT,
    KIND_INST_PCM,
    KIND_SRC_DATA,
    KIND_SRC_END,
    KIND_SRC_INIT,
    MAGIC,
    MAX_PAYLOAD,
    VERSION,
    pack_frame,
    unpack_frame,
)

BROKER_URL = "ws://127.0.0.1:8095/v1/ws"
CONTROL_HOST, CONTROL_PORT = "127.0.0.1", 8096
DATA = Path.home() / "xMusic" / "dev-connect-data"  # outside the repo, the same dir as dev_host.py

SR = 48_000
CLIP_S = 6.5
DURATION = int(round(CLIP_S * SR))  # 312000 samples of the test clip
UNTIL = 6 * SR  # the job window asked by /run: [0, 6.0 s)
SEEK_FROM = int(3.5 * SR)  # 168000
EDGE = 4800  # the D4 alignment check ignores 100 ms at both edges of the window
IDLE_CLOSE_S = 60.0  # the host closes a peer with no jobs and no traffic after 60 s

CLUSTER_ID = bytes.fromhex("1f43b675")  # Matroska Cluster
CUES_ID = bytes.fromhex("1c53bb6b")  # Matroska Cues

PC_DEVICE = {"name": "Bench-PC", "platform": "windows", "model": "bench", "app_version": "0.0.1"}
PHONE_DEVICE = {"name": "Bench-Phone", "platform": "android", "model": "bench", "app_version": "0.0.1"}
EMU_START = ("adb shell am start -n win.milmanart.xmusic/.app.MainActivity "
             "--es connect_url ws://10.0.2.2:8095/v1/ws --es connect_pair {code} --es focus_host_mock 1")

IDS = itertools.count(1)

PC: "BenchDevice | None" = None
PHONE: "BenchDevice | None" = None
BROKER_TASK: "asyncio.Task | None" = None
STOP: "asyncio.Event | None" = None
RUN_LOCK = asyncio.Lock()
ROLES_LOCK = asyncio.Lock()


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def check(results: list, name: str, ok: bool, detail: str = "") -> bool:
    results.append({"check": name, "ok": bool(ok), "detail": detail})
    print(("PASS " if ok else "FAIL ") + name + (f" - {detail}" if detail else ""), flush=True)
    return bool(ok)


def verdict(results: list) -> dict:
    ok = bool(results) and all(r["ok"] for r in results)
    print(("PASS " if ok else "FAIL ") + "verdict: " + ("all checks passed" if ok else "see the FAIL lines above"),
          flush=True)
    return {"ok": ok, "verdict": "PASS" if ok else "FAIL", "checks": results}


async def wait_for(pred, timeout: float, step: float = 0.05):
    """Polls ``pred()`` until it returns something truthy; returns that value or None."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        v = pred()
        if v:
            return v
        await asyncio.sleep(step)
    return None


def lan_only_sdp(sdp: str) -> str:
    """The offer without candidate lines: the Android client trickles only typ host over ``rtc.ice`` (A2/B3)."""
    keep = [ln for ln in sdp.splitlines()
            if not ln.startswith("a=candidate:") and not ln.startswith("a=end-of-candidates")]
    return "\r\n".join(keep) + "\r\n"


def is_host_candidate(candidate: str) -> bool:
    """``_is_host_candidate`` of host.py: no STUN/TURN, an empty string is end-of-candidates."""
    if not candidate:
        return True
    parts = candidate.split()
    try:
        return parts[parts.index("typ") + 1].lower() == "host"
    except (ValueError, IndexError):
        return False


# -- the bench devices (one websocket each) -------------------------------------------------------------------------

class BenchDevice:
    """One device of the test account: its own websocket, auth.google + hello proto 1, last devices/host push."""

    def __init__(self, key: str, device: dict, aud: str, caps: dict):
        self.key = key
        self.device = device
        self.aud = aud
        self.caps = dict(caps)
        self.ws = None
        self.did = None
        self.devices: list[dict] = []
        self.host = None
        self.releases: list[dict] = []  # {"at": mono, "host": HostInfo|None}
        self.errors: list[dict] = []  # {"at": mono, "code", "sid", "job"}
        self.rtc: list[dict] = []  # every rtc.* message as received (never printed)
        self.pending: dict[int, asyncio.Future] = {}
        self._reader = None

    async def sign_in(self) -> dict:
        self.ws = await connect(BROKER_URL, proxy=None,
                                user_agent_header=f"xMusic/bench ({self.device['platform']})")
        self._reader = asyncio.create_task(self._read())
        r = await self.req("auth.google", id_token=make_id_token(aud=self.aud), device=self.device)
        if not r.get("device_id"):
            raise RuntimeError(f"{self.key}: sign-in failed: {r.get('code') or r.get('t')}")
        self.did = r["device_id"]
        w = await self.req("hello", proto=1, device=self.device, caps=self.caps)
        if w.get("t") != "welcome":
            raise RuntimeError(f"{self.key}: hello failed: {w.get('code') or w.get('t')}")
        self._absorb(w)
        return w

    async def _read(self) -> None:
        try:
            async for raw in self.ws:
                try:
                    self._absorb(json.loads(raw))
                except ValueError:
                    continue
        except Exception:  # noqa: BLE001 - the socket closing ends the reader
            pass
        finally:
            for fut in list(self.pending.values()):
                if not fut.done():
                    fut.set_exception(ConnectionError("broker connection closed"))

    def _absorb(self, m: dict) -> None:
        if not isinstance(m, dict):
            return
        re = m.get("re")
        fut = self.pending.pop(re, None) if isinstance(re, int) else None
        if fut is not None and not fut.done():
            fut.set_result(m)
        t = m.get("t")
        if t in ("welcome", "devices"):
            if isinstance(m.get("devices"), list):
                self.devices = m["devices"]
            if "host" in m:
                self.host = m.get("host")
        elif t == "host.release":
            self.releases.append({"at": time.monotonic(), "host": m.get("host")})
            self.host = m.get("host")
            self.caps["gpu_host"] = False  # a released host switches itself off (B4)
            self.caps["host_available"] = False
        elif t == "error":
            self.errors.append({"at": time.monotonic(), "code": m.get("code"), "sid": m.get("sid"),
                                "job": m.get("job")})
        elif isinstance(t, str) and t.startswith("rtc."):
            self.rtc.append({"at": time.monotonic(), **m})

    async def req(self, t: str, timeout: float = 8.0, **body) -> dict:
        mid = next(IDS)
        fut = asyncio.get_running_loop().create_future()
        self.pending[mid] = fut
        await self.ws.send(json.dumps({"t": t, "id": mid, **body}))
        try:
            return await asyncio.wait_for(fut, timeout)
        finally:
            self.pending.pop(mid, None)

    async def send_rtc(self, t: str, to: str, sid: str, **payload) -> None:
        await self.ws.send(json.dumps({"t": t, "to": to, "sid": sid, **payload}))

    def caps_of(self, did: str) -> dict:
        for d in self.devices:
            if d.get("device_id") == did:
                return d.get("caps") or {}
        return {}

    def device_of(self, did: str) -> dict | None:
        for d in self.devices:
            if d.get("device_id") == did:
                return d
        return None

    async def set_host(self, on: bool, takeover: bool = False) -> dict:
        """device.update with gpu_host/host_available (and host_takeover only when claiming)."""
        self.caps.update({"playback": True, "gpu_host": on, "host_available": on, "host_load": 0.0})
        body = {"caps": self.caps}
        if takeover and on:
            body["host_takeover"] = True
        r = await self.req("device.update", **body)
        if r.get("t") != "ok":
            raise RuntimeError(f"{self.key}: device.update failed: {r.get('code') or r.get('t')}")
        return r

    async def close(self) -> None:
        if self.ws is not None:
            try:
                await asyncio.wait_for(self.ws.close(), 2.0)
            except Exception:  # noqa: BLE001 - closing is best effort
                pass


def devices_view(dev: BenchDevice) -> dict:
    return {"device_id": dev.did, "host": dev.host,
            "devices": [{k: d.get(k) for k in ("device_id", "name", "platform", "online", "caps", "same_lan_hint")}
                        for d in dev.devices]}


def emulator_device() -> dict | None:
    """The emulator as Bench-Phone sees it: android, online, neither Bench device."""
    if PHONE is None:
        return None
    for d in PHONE.devices:
        if d.get("device_id") in (PHONE.did, PC.did):
            continue
        if d.get("platform") == "android" and d.get("online"):
            return d
    return None


# -- test media -----------------------------------------------------------------------------------------------------

def ebml_size(buf: bytes, at: int) -> tuple[int, int]:
    """(length of the EBML size vint, value) at ``at``."""
    first = buf[at]
    if first == 0:
        raise ValueError("bad EBML size")
    mask, n = 0x80, 0
    while n < 8 and not first & mask:
        mask >>= 1
        n += 1
    if n == 8:
        raise ValueError("bad EBML size")
    size = first & (mask - 1)
    for i in range(n):
        size = (size << 8) | buf[at + 1 + i]
    return n + 1, size


def cues_before_clusters(webm: bytes) -> str | None:
    """None when the Cues element is complete and lies before the first Cluster (the YouTube layout)."""
    cues, cluster = webm.find(CUES_ID), webm.find(CLUSTER_ID)
    if cues < 0 or cluster < 0:
        return f"missing Cues/Cluster (cues={cues} cluster={cluster})"
    if not cues < cluster:
        return f"Cues at {cues} is not before the first Cluster at {cluster}"
    try:
        n, size = ebml_size(webm, cues + 4)
    except (ValueError, IndexError):
        return f"unreadable Cues size at {cues}"
    end = cues + 4 + n + size
    if end > cluster:
        return f"the Cues element ends at {end}, after the first Cluster at {cluster}"
    return None


def make_webm(seconds: float = CLIP_S) -> bytes:
    """6.5 s of WebM/Opus: 440 Hz on both channels, a quieter 1 kHz on the right only, Cues before the first Cluster.

    The right channel must differ so a swapped/duplicated channel shows up in the alignment check. This FFmpeg build
    has no ``cues_to_front`` muxer option; a seekable in-memory output plus ``reserve_index_space`` writes the
    SeekHead and the complete Cues element first (checked by ``cues_before_clusters``), like YouTube's WebM.
    """
    bio = io.BytesIO()
    container = av.open(bio, mode="w", format="webm", options={"reserve_index_space": "16384"})
    stream = container.add_stream("libopus", rate=SR, layout="stereo")
    stream.bit_rate = 128_000
    t = np.arange(int(round(seconds * SR)), dtype=np.float64) / SR
    left = 0.4 * np.sin(2 * np.pi * 440.0 * t)
    right = left + 0.12 * np.sin(2 * np.pi * 1000.0 * t)
    pcm16 = np.clip(np.stack([left, right], axis=1) * 32767.0, -32768, 32767).astype(np.int16)
    pts = 0
    for pos in range(0, pcm16.shape[0] - 960 + 1, 960):
        frame = av.AudioFrame.from_ndarray(pcm16[pos:pos + 960].reshape(1, 960 * 2), format="s16", layout="stereo")
        frame.sample_rate = SR
        frame.pts = pts
        pts += 960
        for pkt in stream.encode(frame):
            container.mux(pkt)
    for pkt in stream.encode(None):
        container.mux(pkt)
    container.close()
    return bio.getvalue()


def decode_reference(webm: bytes) -> np.ndarray:
    """The whole file decoded front to back (tests/test_gpu_host.py ``_decode_reference``)."""
    c = av.open(io.BytesIO(webm))
    s = c.streams.audio[0]
    out = [fr.to_ndarray().T.astype(np.float32) for pkt in c.demux(s) for fr in pkt.decode()]
    c.close()
    return np.concatenate(out, axis=0)


# -- the offerer session --------------------------------------------------------------------------------------------

class Session:
    """One aiortc peer connection to the host: xa frames, xc control messages, rtc.ice from the host."""

    def __init__(self, sid: str):
        self.sid = sid
        self.pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))  # LAN only, no STUN
        self.xa = self.pc.createDataChannel("xa", ordered=True)
        self.xc = self.pc.createDataChannel("xc", ordered=True)
        self.frames: list[dict] = []  # {"at": mono, "frame": Frame} of INST_PCM
        self.ctrl: list[dict] = []  # every xc JSON object
        self.pcm: dict[int, tuple[np.ndarray, np.ndarray]] = {}  # epoch -> (samples [DURATION, 2], seen mask)
        self.rtc_from = len(PHONE.rtc)  # the host's candidates are applied from here on
        self.bad_frames = 0
        self._ice_done = 0

        @self.xa.on("message")
        def on_xa(data):
            try:
                f = unpack_frame(bytes(data))
            except ValueError:
                self.bad_frames += 1
                return
            if f.kind == KIND_INST_PCM:
                self.frames.append({"at": time.monotonic(), "frame": f})
                self._note_pcm(f)

        @self.xc.on("message")
        def on_xc(data):
            try:
                m = json.loads(data)
            except ValueError:
                return
            if isinstance(m, dict):
                self.ctrl.append({"at": time.monotonic(), "msg": m})

    def send_ctrl(self, **msg) -> None:
        self.xc.send(json.dumps(msg))

    def _note_pcm(self, f) -> None:
        if f.job == 1:  # /run opens exactly one job
            note_pcm(self.pcm, f)

    def msg(self, t: str, **match) -> list[dict]:
        return [c["msg"] for c in self.ctrl if c["msg"].get("t") == t
                and all(c["msg"].get(k) == v for k, v in match.items())]

    async def drain_ice(self) -> None:
        """Applies the host's rtc.ice candidates (typ host only) in arrival order."""
        while self._ice_done < len(PHONE.rtc) - self.rtc_from:
            m = PHONE.rtc[self.rtc_from + self._ice_done]
            self._ice_done += 1
            if m.get("sid") != self.sid or m.get("t") != "rtc.ice":
                continue
            cand = m.get("candidate") or ""
            if not cand or not is_host_candidate(cand):  # empty = end-of-candidates
                continue
            sdp_cand = cand[len("candidate:"):] if cand.startswith("candidate:") else cand
            try:
                ice = candidate_from_sdp(sdp_cand)
                ice.sdpMid = m.get("sdp_mid") or "0"
                ice.sdpMLineIndex = int(m.get("sdp_mline_index") or 0)
                await self.pc.addIceCandidate(ice)
            except Exception as e:  # noqa: BLE001 - a bad candidate must not kill the bench
                log("bench: bad rtc.ice from the host:", type(e).__name__)

    async def close(self) -> None:
        try:  # aioice on Windows may never report a closed UDP socket
            await asyncio.wait_for(self.pc.close(), 3.0)
        except Exception:  # noqa: BLE001
            pass


def note_pcm(pcm: dict, f) -> None:
    """Accumulates one INST_PCM frame on the track timeline: epoch -> (samples [DURATION, 2], seen mask)."""
    buf = pcm.get(f.epoch)
    if buf is None:
        buf = (np.zeros((DURATION, 2), dtype=np.float32), np.zeros(DURATION, dtype=bool))
        pcm[f.epoch] = buf
    out, seen = buf
    if f.offset < 0 or len(f.payload) % 4:  # interleaved s16 stereo: never trust the length
        return
    samples = np.frombuffer(f.payload, dtype="<i2").astype(np.float32).reshape(-1, 2) / 32768.0
    lo = min(int(f.offset), DURATION)
    hi = min(lo + len(samples), DURATION)
    if hi <= lo:
        return
    out[lo:hi] = samples[:hi - lo]
    seen[lo:hi] = True


def pcm_arrays(session, epoch: int) -> tuple[np.ndarray, np.ndarray]:
    empty = (np.zeros((0, 2), dtype=np.float32), np.zeros(0, dtype=bool))
    return session.pcm.get(epoch, empty)


def coverage(session: Session, epoch: int, lo: int, hi: int) -> bool:
    buf = session.pcm.get(epoch)
    return buf is not None and bool(buf[1][lo:hi].all())


async def wait_coverage(session: Session, epoch: int, lo: int, hi: int, timeout: float) -> bool:
    return bool(await wait_for(lambda: coverage(session, epoch, lo, hi), timeout, 0.1))


def alignment(session: Session, epoch: int, ref: np.ndarray, start: int, until: int) -> tuple[bool, str]:
    """D4: best lag among -3..3 is 0 and max abs error < 0.01 against 0.5 x the decoded reference."""
    out, seen = pcm_arrays(session, epoch)
    lo, hi = start + EDGE, min(until - EDGE, len(ref) - 4)
    if hi <= lo:
        return False, f"empty check window [{lo}, {hi})"
    idx = np.nonzero(seen[lo:hi])[0] + lo
    if len(idx) <= SR:
        return False, f"too little instrumental: {len(idx)} samples in [{lo}, {hi})"
    inst = out[idx]
    errs = {lag: float(np.max(np.abs(inst - 0.5 * ref[idx + lag]))) for lag in range(-3, 4)}
    best = min(errs, key=errs.get)
    detail = f"n={len(idx)} best_lag={best} err0={errs[0]:.5f}"
    ok = best == 0 and errs[0] < 0.01
    if not ok:
        detail += " errs={" + ", ".join(f"{k}: {v:.4f}" for k, v in errs.items()) + "}"
    return ok, detail


async def open_offer(host_id: str, sid: str, timeout: float = 20.0) -> tuple[Session | None, str | None]:
    """Offers to the host through the broker; returns (session, None) or (None, error code)."""
    session = Session(sid)
    err_from, rtc_from = len(PHONE.errors), len(PHONE.rtc)
    code = None
    gathered: list = []

    @session.pc.on("icecandidate")
    def on_local_ice(candidate):
        gathered.append(candidate)

    try:
        await session.pc.setLocalDescription(await session.pc.createOffer())
        deadline = time.monotonic() + 5.0  # a real client gathers, then trickles: send the offer first
        while session.pc.iceGatheringState != "complete" and time.monotonic() < deadline:
            await asyncio.sleep(0.05)
        sdp = session.pc.localDescription.sdp
        cands = [(c.candidate or "", c.sdpMid, c.sdpMLineIndex) for c in gathered if c.candidate]
        if not cands:  # no icecandidate events: fall back to the SDP itself
            cands = [(line[len("a="):], "0", 0) for line in sdp.splitlines() if line.startswith("a=candidate:")]
        cands = [c for c in cands if is_host_candidate(c[0]) and c[0]]
        if not cands:
            code = "no_host_candidate"
        else:
            await PHONE.send_rtc("rtc.offer", to=host_id, sid=sid, sdp=lan_only_sdp(sdp))
            for candidate, mid, index in cands:
                await PHONE.send_rtc("rtc.ice", to=host_id, sid=sid, candidate=candidate,
                                     sdp_mid=mid or "0", sdp_mline_index=int(index or 0))
            await PHONE.send_rtc("rtc.ice", to=host_id, sid=sid, candidate="")  # end-of-candidates
            answer = None
            deadline = time.monotonic() + timeout
            while time.monotonic() < deadline and answer is None:
                for m in PHONE.rtc[rtc_from:]:
                    if m.get("sid") == sid and m.get("t") == "rtc.answer" and m.get("sdp"):
                        answer = m
                        break
                if answer is None:
                    for e in PHONE.errors[err_from:]:
                        if e.get("sid") == sid:
                            code = str(e.get("code") or "error")
                            break
                    if code is None:
                        await asyncio.sleep(0.02)
            if answer is None and code is None:
                code = "timeout"
            if answer is not None:
                await session.pc.setRemoteDescription(RTCSessionDescription(sdp=answer["sdp"], type="answer"))
                await session.drain_ice()
                opened = await wait_for(lambda: session.xa.readyState == "open"
                                                 and session.xc.readyState == "open", 15.0)
                if opened:
                    return session, None
                code = f"channels {session.xa.readyState}/{session.xc.readyState}"
    except Exception as e:  # noqa: BLE001 - report, do not crash the bench
        log("bench: offer failed:", type(e).__name__, str(e)[:120])
        code = "exception"
    await session.close()
    return None, code


# -- B4-3: the probe -------------------------------------------------------------------------------------------------

async def run_probe() -> dict:
    results: list = []
    print("run: waiting for the emulator to hold the Focus role (up to 60 s)...", flush=True)
    host = await wait_for(lambda: _emu_host_ready(), 60.0, 0.2)
    if not host:
        check(results, "host: the emulator is the account's Focus host (android, online, host_available)", False,
              "no such host in the broker's host/devices push; enable the Focus host on the emulator")
        return verdict(results)
    check(results, "host: the emulator is the account's Focus host (android, online, host_available)", True,
          f"host=\"{host.get('name')}\" platform={host.get('platform')}")

    webm = make_webm()
    ref = decode_reference(webm)
    cluster = webm.find(CLUSTER_ID)
    init = webm[:cluster]
    data = webm[cluster:]
    layout = cues_before_clusters(webm)
    check(results, "media: the test clip has Cues before the first Cluster", layout is None,
          layout or f"cues={webm.find(CUES_ID)} cluster={cluster} init_size={len(init)} bytes={len(webm)}")

    sid = ""
    session = None
    err = None
    for attempt in range(2):  # ICE on a busy dev machine is stochastic: one retry, protocol errors are final
        sid = f"bench-{int(time.monotonic() * 1000)}-{attempt}"
        session, err = await open_offer(host["device_id"], sid)
        reason = (err or "").split()
        if session is not None or (reason and reason[0] in ("not_host", "not_same_lan", "device_offline",
                                                           "no_host_candidate")):
            break
        if attempt == 0:
            print(f"run: the offer failed ({err}); retrying once...", flush=True)
    if session is None:
        detail = {"not_host": "the broker rejected the offer: not the account's host",
                  "not_same_lan": "the broker rejected the offer: different networks"}.get(err or "", "")
        check(results, "rtc: the broker relays the offer to the host, both channels open", False,
              f"code={err}" + (f" ({detail})" if detail else ""))
        return verdict(results)
    check(results, "rtc: the broker relays the offer to the host, both channels open", True,
          f"sid={sid} (SDP and candidates are never printed)")
    try:
        session.send_ctrl(**{"t": "job.open", "job": 1, "epoch": 1, "track_id": "bench", "itag": "251",
                             "codec": "opus", "container": "webm", "sr": SR, "channels": 2,
                             "duration_samples": DURATION, "content_length": len(webm),
                             "init_size": cluster, "from": 0, "until": UNTIL})
        seq = 0
        for pos in range(0, len(init), 16384):
            last = FLAG_LAST if pos + 16384 >= len(init) else 0
            session.xa.send(pack_frame(KIND_SRC_INIT, last, 1, 1, pos, seq, init[pos:pos + 16384]))
            seq += 1
        for pos in range(0, len(data), 16384):
            session.xa.send(pack_frame(KIND_SRC_DATA, 0, 1, 1, cluster + pos, seq, data[pos:pos + 16384]))
            seq += 1
        session.xa.send(pack_frame(KIND_SRC_END, FLAG_LAST, 1, 1, len(webm), seq, b""))

        acks = await wait_for(lambda: session.msg("job.ack", job=1, epoch=1), 20.0)
        if acks:
            ack = acks[0]
            await asyncio.sleep(0.2)  # a duplicate ack would arrive right after the first
            dups = len(session.msg("job.ack", job=1, epoch=1)) - 1
            check(results, "job.ack: once per epoch, with model/device", dups == 0,
                  f"model={ack.get('model')!r} device={ack.get('device')!r} duplicates={dups}")
        else:
            check(results, "job.ack: once per epoch, with model/device", False, "no job.ack for epoch 1")
            return verdict(results)

        ready = await wait_for(lambda: [m for m in session.msg("job.ready", job=1, epoch=1)
                                        if int(m.get("until") or 0) > 0], 20.0)
        check(results, "job.ready: until grows past 0", bool(ready),
              f"until={max((int(m.get('until') or 0) for m in ready), default=0)}")

        await wait_coverage(session, 1, 0, UNTIL, 30.0)
        ok, detail = alignment(session, 1, ref, 0, UNTIL)
        needs = len(session.msg("job.need", job=1))
        check(results, "alignment epoch 1: lag 0, max abs error < 0.01 vs 0.5 x reference", ok,
              detail + (f" job.need={needs}" if needs else ""))

        t_seek = time.monotonic()
        session.send_ctrl(**{"t": "job.seek", "job": 1, "epoch": 2, "from": SEEK_FROM, "until": UNTIL})
        await wait_for(lambda: session.msg("job.ack", job=1, epoch=2), 15.0)
        await wait_coverage(session, 2, SEEK_FROM, UNTIL, 30.0)
        ep2 = [f for f in session.frames if f["frame"].epoch == 2]
        check(results, "seek: epoch-2 output arrives", bool(ep2),
              f"{len(ep2)} frames, acks={len(session.msg('job.ack', job=1, epoch=2))}")
        late = [f["at"] for f in session.frames if f["frame"].epoch == 1 and f["at"] > t_seek + 0.1]
        check(results, "seek: no epoch-1 frame arrives later than 100 ms after the seek", not late,
              f"late frames={len(late)}" + (f", worst={max(late) - t_seek:.3f} s" if late else ""))
        ok2, detail2 = alignment(session, 2, ref, SEEK_FROM, UNTIL)
        check(results, "alignment epoch 2: lag 0, max abs error < 0.01 vs 0.5 x reference", ok2, detail2)

        # garbage on the wire: a bad magic, a short frame and an oversized payload; then a bad job.open
        session.xa.send(b"\x00" + bytes(23) + b"garbage")
        session.xa.send(b"\x58\x01")  # short frame
        session.xa.send(struct.pack(HEADER_FMT, MAGIC, VERSION, KIND_INST_PCM, 0, 1, 1, 0, 0)
                        + bytes(MAX_PAYLOAD + 1024))
        session.send_ctrl(**{"t": "job.open", "job": 2, "epoch": 1, "track_id": "bad", "itag": "251",
                             "codec": "opus", "container": "webm", "sr": 44100, "channels": 2,
                             "duration_samples": DURATION, "content_length": len(webm),
                             "init_size": cluster, "from": 0, "until": UNTIL})
        bad = await wait_for(lambda: session.msg("job.error", job=2), 10.0)
        check(results, "garbage: a bad job.open (sr 44100) gets job.error bad_job", bool(bad),
              f"code={bad[0].get('code') if bad else 'none'}")
        await asyncio.sleep(0.3)
        alive = session.pc.connectionState == "connected" and session.xa.readyState == "open"
        check(results, "garbage: the link is still alive after bad frames", alive,
              f"pc={session.pc.connectionState} xa={session.xa.readyState} bad_host_frames={session.bad_frames}")

        session.send_ctrl(**{"t": "job.close", "job": 1})
        print("run: job closed, waiting up to 75 s for the host to close the idle peer (60 s timeout)...", flush=True)
        t_close = time.monotonic()

        def peer_closed():
            if session.pc.connectionState in ("closed", "failed", "disconnected"):
                return True
            if session.xa.readyState == "closed" or session.xc.readyState == "closed":
                return True  # the host may close the channels first
            return any(m.get("sid") == sid and m.get("t") == "rtc.close" for m in PHONE.rtc)

        closed = await wait_for(peer_closed, IDLE_CLOSE_S + 15.0, 0.5)
        elapsed = time.monotonic() - t_close
        if closed:
            check(results, "idle: the host closed the peer after ~60 s without jobs", elapsed >= 55.0,
                  f"closed after {elapsed:.1f} s (pc={session.pc.connectionState} "
                  f"xa={session.xa.readyState} xc={session.xc.readyState})")
        else:
            check(results, "idle: the host closed the peer after ~60 s without jobs", False,
                  f"still pc={session.pc.connectionState} xa={session.xa.readyState} after {elapsed:.1f} s")
    finally:
        await session.close()
    return verdict(results)


def _emu_host_ready() -> dict | None:
    h = PHONE.host
    if not h or not h.get("online") or h.get("platform") != "android":
        return None
    if h.get("device_id") in (PHONE.did, PC.did):
        return None
    return h if PHONE.caps_of(h["device_id"]).get("host_available") else None


# -- B4-2: the role transfer ----------------------------------------------------------------------------------------

async def run_roles() -> dict:
    results: list = []
    emu = emulator_device()
    if emu is None:
        return {"ok": False, "verdict": "FAIL", "error": "no emulator device in the account (start it and pair it)",
                "checks": results}
    emu_id = emu["device_id"]
    if not (PHONE.host and PHONE.host.get("device_id") == emu_id):
        check(results, "roles: the emulator held the Focus role before the takeover", False,
              "enable the Focus host on the emulator (or run /run first) and retry")
        return {"ok": False, "verdict": "FAIL",
                "error": "the emulator does not hold the Focus role yet", "checks": results}
    t0 = time.monotonic()

    await PC.set_host(True, takeover=True)
    host = await wait_for(lambda: PC.host if PC.host and PC.host.get("device_id") == PC.did else None, 15.0)
    check(results, "roles: Bench-PC becomes the broker host after device.update host_takeover", bool(host),
          f"host={PC.host.get('name') if PC.host else None}")

    off = await wait_for(lambda: PHONE.caps_of(emu_id).get("gpu_host") is False, 15.0)
    check(results, "roles: the emulator got host.release (its caps.gpu_host is false in the devices push)",
          bool(off), f"emulator caps.gpu_host={PHONE.caps_of(emu_id).get('gpu_host')}")

    print("roles: now enable the Focus host on the emulator (Settings -> General -> Connect), or run:", flush=True)
    print("       adb shell am start -n win.milmanart.xmusic/.app.MainActivity --es focus_host 1", flush=True)
    print("roles: waiting up to 60 s for the emulator to take the role back...", flush=True)
    host = await wait_for(lambda: PHONE.host if PHONE.host and PHONE.host.get("device_id") == emu_id else None, 60.0,
                          0.2)
    check(results, "roles: the emulator becomes the broker host after the operator toggles it on", bool(host),
          f"host={PHONE.host.get('name') if PHONE.host else None}")
    releases = [r for r in PC.releases if r["at"] >= t0]
    good = bool(releases) and (releases[-1]["host"] or {}).get("device_id") == emu_id
    check(results, "roles: Bench-PC received host.release naming the emulator as the new host", good,
          f"releases={len(releases)} host={((releases[-1]['host'] or {}).get('name') if releases else None)}")
    return verdict(results)


# -- broker + devices -----------------------------------------------------------------------------------------------

async def start_broker(fresh: bool):
    global BROKER_TASK, STOP
    if fresh and DATA.exists():
        shutil.rmtree(DATA)
    DATA.mkdir(parents=True, exist_ok=True)
    loop = asyncio.get_running_loop()
    ready, STOP = loop.create_future(), asyncio.Event()
    keys = GoogleKeys(fetch=lambda: (_JWKS, 3600.0))
    BROKER_TASK = asyncio.create_task(S.run("127.0.0.1", 8095, DATA, False, ready=ready, stop=STOP,
                                            google_audiences={TEST_AUD_PC, TEST_AUD_MOBILE}, google_keys=keys))
    done, _ = await asyncio.wait({ready, BROKER_TASK}, timeout=15.0, return_when=asyncio.FIRST_COMPLETED)
    if BROKER_TASK in done:
        raise RuntimeError(f"broker failed to start (port 8095 busy?): {BROKER_TASK.exception()!r}")
    if ready not in done:
        BROKER_TASK.cancel()
        raise RuntimeError("broker did not report ready within 15 s (port 8095 busy?)")
    log("broker on", BROKER_URL)


async def start_devices() -> None:
    global PC, PHONE
    PC = BenchDevice("pc", PC_DEVICE, TEST_AUD_PC,
                     {"playback": True, "gpu_host": False, "host_available": False, "host_load": 0.0})
    PHONE = BenchDevice("phone", PHONE_DEVICE, TEST_AUD_MOBILE, {"playback": True})
    await PC.sign_in()
    log(f"Bench-PC signed in: {PC.did}")
    await PHONE.sign_in()
    log(f"Bench-Phone signed in: {PHONE.did}")
    if not await wait_for(lambda: len(PHONE.devices) >= 2 and len(PC.devices) >= 2, 10.0):
        raise RuntimeError("the two bench devices do not see each other in the account")


async def shutdown() -> None:
    for dev in (PC, PHONE):
        if dev is not None:
            await dev.close()
    if STOP is not None:
        STOP.set()
    if BROKER_TASK is not None and not BROKER_TASK.done():
        try:
            await asyncio.wait_for(BROKER_TASK, 5.0)
        except asyncio.TimeoutError:
            BROKER_TASK.cancel()


# -- HTTP control ---------------------------------------------------------------------------------------------------

async def handle_http(reader, writer) -> None:
    try:
        line = (await asyncio.wait_for(reader.readline(), 10)).decode()
        while (await reader.readline()) not in (b"\r\n", b"", b"\n"):
            pass
        path = line.split(" ")[1] if " " in line else "/"
        u = urllib.parse.urlparse(path)
        q = dict(urllib.parse.parse_qsl(u.query))
        out = await dispatch(u, q)
    except Exception as e:  # noqa: BLE001 - one bad request never kills the bench
        out = {"error": f"{type(e).__name__}: {e}"}
    body = json.dumps(out, ensure_ascii=False, default=str).encode()
    try:
        writer.write(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                     + str(len(body)).encode() + b"\r\nConnection: close\r\n\r\n" + body)
        await writer.drain()
    except (ConnectionError, asyncio.CancelledError):
        pass
    finally:
        writer.close()


async def dispatch(u: urllib.parse.ParseResult, q: dict) -> dict:
    if PC is None or PHONE is None:
        return {"error": "the bench devices are not signed in yet"}
    if u.path == "/pair":
        r = await PC.req("pair.create")
        code = r.get("code")
        if not code:
            return {"error": f"pair.create failed: {r.get('code') or r.get('t')}"}
        log("pair code for the emulator:", code)
        log("  " + EMU_START.format(code=code))
        return {"code": code, "emulator": EMU_START.format(code=code)}
    if u.path == "/devices":
        return {"pc": devices_view(PC), "phone": devices_view(PHONE)}
    if u.path == "/pc_host":
        on = q.get("on", "1") not in ("0", "false")
        takeover = on and q.get("takeover", "1") not in ("0", "false")
        await PC.set_host(on, takeover=takeover)
        want = PC.did if on else None  # wait for the broker's devices push, not just the ok
        await wait_for(lambda: (PC.host or {}).get("device_id") == want, 2.0)
        log(f"Bench-PC host {'on' if on else 'off'} (takeover={takeover}); broker host:",
            (PC.host or {}).get("name"))
        return {"ok": True, "pc_caps": PC.caps, "host": PC.host, "phone_view": devices_view(PHONE)}
    if u.path == "/run":
        if RUN_LOCK.locked():
            return {"ok": False, "error": "busy: a probe is already running"}
        async with RUN_LOCK:
            return await run_probe()
    if u.path == "/roles":
        if ROLES_LOCK.locked():
            return {"ok": False, "error": "busy: a role check is already running"}
        async with ROLES_LOCK:
            return await run_roles()
    if u.path in ("/", ""):
        return {"bench": "Android Focus host", "endpoints": ["/pair", "/devices", "/pc_host?on=1&takeover=1",
                                                             "/run", "/roles"]}
    return {"error": f"unknown path {u.path}"}


# -- self-test (no emulator) ----------------------------------------------------------------------------------------

async def selftest() -> bool:
    results: list = []

    webm = make_webm()
    ref = decode_reference(webm)
    layout = cues_before_clusters(webm)
    check(results, "media: Cues element is complete and before the first Cluster", layout is None,
          layout or f"cues={webm.find(CUES_ID)} cluster={webm.find(CLUSTER_ID)} bytes={len(webm)}")
    check(results, "media: the reference decodes the whole clip", len(ref) >= DURATION - 960,
          f"{len(ref)} samples (asked {DURATION})")
    if len(ref) >= DURATION - 960:
        left, right = ref[:DURATION, 0], ref[:DURATION, 1]
        diff = float(np.sqrt(np.mean((right - left) ** 2)))
        check(results, "media: the right channel carries the quieter 1 kHz tone (the channels differ)",
              diff > 0.05 and float(np.sqrt(np.mean(right ** 2))) > float(np.sqrt(np.mean(left ** 2))),
              f"rms left={np.sqrt(np.mean(left ** 2)):.4f} right={np.sqrt(np.mean(right ** 2)):.4f} diff={diff:.4f}")

    # A local dry run of the D4 check: synthesise "host output" as 0.5 x the reference on the sample grid, then
    # deliberately shift it by one sample and expect the best lag to move.
    class _DryFrames:
        def __init__(self):
            self.pcm = {}

    def dry_frames(shift: int) -> "_DryFrames":
        dry = _DryFrames()
        for first in range(0, UNTIL, 8192):
            a, b = max(0, first + shift), min(first + 8192 + shift, UNTIL)
            block = (0.5 * ref[a:b] * 32768.0).astype("<i2").tobytes()
            note_pcm(dry.pcm, unpack_frame(pack_frame(KIND_INST_PCM, 0, 1, 1, first, 0, block)))
        return dry

    ok, detail = alignment(dry_frames(0), 1, ref, 0, UNTIL)
    check(results, "media: the alignment check accepts exact 0.5 x output", ok, detail)
    bad, bdetail = alignment(dry_frames(-1), 1, ref, 0, UNTIL)
    check(results, "media: the alignment check rejects a one-sample shift", not bad, bdetail)

    check(results, "broker: both bench devices signed in and see each other",
          len(PC.devices) >= 2 and len(PHONE.devices) >= 2,
          f"pc.sees={len(PC.devices)} phone.sees={len(PHONE.devices)} host={(PC.host or {}).get('name')}")

    await PC.set_host(True, takeover=True)
    host = await wait_for(lambda: PC.host if PC.host and PC.host.get("device_id") == PC.did else None, 15.0)
    check(results, "broker: Bench-PC holds the Focus role after host_takeover", bool(host),
          f"host={(PC.host or {}).get('name')}")

    await PC.set_host(False)
    gone = await wait_for(lambda: PC.host is None, 15.0)
    check(results, "broker: gpu_host=false frees the role (host is null)", bool(gone),
          f"host={(PC.host or {}).get('name')}")

    t_offer = time.monotonic()
    sid = f"selftest-{int(t_offer * 1000)}"
    await PHONE.send_rtc("rtc.offer", to=PC.did, sid=sid, sdp="v=0\r\n")
    err = await wait_for(lambda: next((e for e in PHONE.errors if e.get("sid") == sid), None), 10.0)
    check(results, "broker: an rtc.offer to a non-host device returns error not_host",
          bool(err) and err.get("code") == "not_host", f"code={err.get('code') if err else 'none'}")

    await PC.set_host(True, takeover=True)
    await wait_for(lambda: PC.host and PC.host.get("device_id") == PC.did, 15.0)
    t_take = time.monotonic()
    PHONE.caps.update({"playback": True, "gpu_host": True, "host_available": True, "host_load": 0.0})
    r = await PHONE.req("device.update", caps=PHONE.caps, host_takeover=True)
    rel = await wait_for(lambda: next((x for x in PC.releases if x["at"] >= t_take), None), 15.0)
    new_host = (rel or {}).get("host") or {}
    check(results, "broker: a takeover sends host.release to the old host",
          r.get("t") == "ok" and bool(rel) and new_host.get("device_id") == PHONE.did,
          f"released_host={new_host.get('name')}")

    return verdict(results)["ok"]


# -- entry point ----------------------------------------------------------------------------------------------------

async def main(argv: list[str]) -> int:
    args = set(argv)
    logging.basicConfig(level=logging.INFO if "--verbose" in args else logging.WARNING,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    for noisy in ("aioice", "aiortc", "websockets"):
        logging.getLogger(noisy).setLevel(logging.WARNING)
    unknown = args - {"--fresh", "--selftest", "--verbose"}
    if unknown:
        log("bench: unknown arguments ignored:", " ".join(sorted(unknown)))
    log("bench: Android Focus host (B4-2/B4-3)" + (" - selftest" if "--selftest" in args else ""))
    try:
        await start_broker("--fresh" in args)
        await start_devices()
        if "--selftest" in args:
            ok = await selftest()
            log("selftest:", "PASS" if ok else "FAIL")
            return 0 if ok else 1
        server = await asyncio.start_server(handle_http, CONTROL_HOST, CONTROL_PORT)
        log(f"control on http://{CONTROL_HOST}:{CONTROL_PORT}: /pair /devices /pc_host /run /roles")
        log("emulator: start it with --es connect_url ws://10.0.2.2:8095/v1/ws --es connect_pair <code> "
            "--es focus_host_mock 1")
        async with server:
            await asyncio.Event().wait()
        return 0
    finally:
        await shutdown()


if __name__ == "__main__":
    try:
        raise SystemExit(asyncio.run(main(sys.argv[1:])))
    except KeyboardInterrupt:
        print("bench: stopped")
