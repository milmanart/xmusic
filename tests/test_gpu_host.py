"""Tests for xmusic.connect.host binary framing, PyAV offload decode, separation roundtrip, and fast seek cancel."""
from __future__ import annotations

import asyncio
import io
import json
import time

import av
import numpy as np
import pytest
from aiortc import RTCConfiguration, RTCPeerConnection, RTCSessionDescription

from xmusic.connect.host import (
    GpuHost,
    KIND_INST_PCM,
    KIND_SRC_DATA,
    KIND_SRC_END,
    KIND_SRC_INIT,
    _filter_host_addresses,
    pack_frame,
    unpack_frame,
)
from xmusic.settings import Settings

CLUSTER_ID = bytes.fromhex("1f43b675")  # Matroska Cluster element



def _make_webm_opus_in_ram(seconds: float = 4.0, sr: int = 48000, freq: float = 440.0) -> bytes:
    bio = io.BytesIO()
    container = av.open(bio, mode="w", format="webm")
    stream = container.add_stream("libopus", rate=sr, layout="stereo")
    t = np.arange(int(seconds * sr), dtype=np.float32) / sr
    sine = (0.4 * np.sin(2 * np.pi * freq * t)).astype(np.float32)
    stereo = np.stack([sine, sine], axis=1)
    pcm16 = np.clip(stereo * 32767.0, -32768, 32767).astype(np.int16)
    step = 960
    pts = 0
    for pos in range(0, pcm16.shape[0] - step + 1, step):
        fr = av.AudioFrame.from_ndarray(pcm16[pos : pos + step].reshape(1, step * 2), format="s16", layout="stereo")
        fr.sample_rate = sr
        fr.pts = pts
        pts += step
        for pkt in stream.encode(fr):
            container.mux(pkt)
    for pkt in stream.encode(None):
        container.mux(pkt)
    container.close()
    return bio.getvalue()


async def _close(pc) -> None:
    try:  # aioice on Windows may never report a closed UDP socket
        await asyncio.wait_for(pc.close(), 3.0)
    except asyncio.TimeoutError:
        pass


def _decode_reference(webm: bytes) -> np.ndarray:
    """The whole file decoded front to back: sample 0 is the first sample after the Opus pre-skip."""
    c = av.open(io.BytesIO(webm))
    s = c.streams.audio[0]
    out = [fr.to_ndarray().T.astype(np.float32) for pkt in c.demux(s) for fr in pkt.decode()]
    c.close()
    return np.concatenate(out, axis=0)


def test_frame_pack_unpack_roundtrip_and_validation():
    payload = b"hello-pcm"
    raw = pack_frame(KIND_INST_PCM, 1, 7, 3, 123456, 9, payload)
    assert len(raw) == 24 + len(payload)
    fr = unpack_frame(raw)
    assert (fr.kind, fr.flags, fr.job, fr.epoch, fr.offset, fr.seq, fr.payload) == (
        KIND_INST_PCM, 1, 7, 3, 123456, 9, payload
    )
    with pytest.raises(ValueError):
        unpack_frame(b"short")
    with pytest.raises(ValueError):
        unpack_frame(b"\x00" + raw[1:])


class _DummyConnect:
    def __init__(self, on_answer):
        self.sent = []
        self._on_answer = on_answer

    def send_rtc(self, msg_type: str, to: str, sid: str, **payload):
        msg = {"t": msg_type, "to": to, "sid": sid, **payload}
        self.sent.append(msg)
        if msg_type == "rtc.answer":
            self._on_answer(msg)


def test_gpu_host_webrtc_offload_and_seek_cancel():
    webm = _make_webm_opus_in_ram(seconds=6.5, sr=48000, freq=440.0)
    cluster_pos = webm.find(CLUSTER_ID)
    assert cluster_pos > 0
    init_bytes = webm[:cluster_pos]
    data_bytes = webm[cluster_pos:]

    async def _run():
        loop = asyncio.get_running_loop()
        answer_fut = loop.create_future()

        def mock_separator(mix: np.ndarray):
            # Deterministic half-gain instrumental output (no GPU needed)
            return (0.5 * mix).astype(np.float32), {"model": "inst_hq_4", "device": "CPU Mock", "ms": 2.0}

        settings = Settings(connect_gpu_host=True)
        conn = _DummyConnect(lambda m: loop.call_soon_threadsafe(lambda: not answer_fut.done() and answer_fut.set_result(m)))
        host = GpuHost(settings, renderer=None, connect=conn, separator_fn=mock_separator)

        offerer = RTCPeerConnection(RTCConfiguration(iceServers=[]))  # LAN only, like the real host
        xa = offerer.createDataChannel("xa", ordered=True)
        xc = offerer.createDataChannel("xc", ordered=True)

        xa_open = asyncio.Event()
        xc_open = asyncio.Event()
        xa.on("open", xa_open.set)
        xc.on("open", xc_open.set)

        ctrl_msgs: list[dict] = []
        ctrl_evt = asyncio.Event()
        pcm_frames = []
        pcm_evt = asyncio.Event()

        @xc.on("message")
        def on_xc(data):
            ctrl_msgs.append(json.loads(data))
            ctrl_evt.set()

        @xa.on("message")
        def on_xa(data):
            pcm_frames.append(unpack_frame(bytes(data)))
            pcm_evt.set()

        try:
            offer = await offerer.createOffer()
            await offerer.setLocalDescription(offer)
            host.handle_signal({"t": "rtc.offer", "from": "d_phone", "sid": "s_1", "sdp": offerer.localDescription.sdp})

            ans = await asyncio.wait_for(answer_fut, timeout=10.0)
            await offerer.setRemoteDescription(RTCSessionDescription(sdp=ans["sdp"], type="answer"))
            await asyncio.wait_for(asyncio.gather(xa_open.wait(), xc_open.wait()), timeout=10.0)

            # Open job for [0, 144000) samples (3.0 s @ 48 kHz)
            xc.send(json.dumps({
                "t": "job.open", "job": 1, "epoch": 1, "track_id": "test", "itag": "251",
                "codec": "opus", "container": "webm", "sr": 48000, "channels": 2,
                "duration_samples": 6 * 48000, "from": 0, "until": 3 * 48000,
            }))
            seq = 0
            for pos in range(0, len(init_bytes), 16384):
                xa.send(pack_frame(KIND_SRC_INIT, 0, 1, 1, pos, seq, init_bytes[pos : pos + 16384]))
                seq += 1
            for pos in range(0, len(data_bytes), 16384):
                xa.send(pack_frame(KIND_SRC_DATA, 0, 1, 1, cluster_pos + pos, seq, data_bytes[pos : pos + 16384]))
                seq += 1
            xa.send(pack_frame(KIND_SRC_END, 1, 1, 1, len(webm), seq, b""))

            # Wait for job.ack + job.ready & INST_PCM frames
            deadline = loop.time() + 12.0
            while loop.time() < deadline:
                acks = [m for m in ctrl_msgs if m.get("t") == "job.ack" and m.get("epoch") == 1]
                readys = [m for m in ctrl_msgs if m.get("t") == "job.ready" and m.get("epoch") == 1]
                if acks and readys and pcm_frames:
                    break
                ctrl_evt.clear()
                await asyncio.sleep(0.05)

            assert any(m.get("t") == "job.ack" and m.get("model") == "inst_hq_4" for m in ctrl_msgs)
            assert any(m.get("t") == "job.ready" and m.get("until", 0) > 0 for m in ctrl_msgs)
            ep1_pcm = [f for f in pcm_frames if f.kind == KIND_INST_PCM and f.epoch == 1]
            assert ep1_pcm, "no INST_PCM frames received"
            total_pcm = np.frombuffer(b"".join(f.payload for f in ep1_pcm), dtype="<i2").astype(np.float32) / 32768.0
            # Mock returned 0.5 * 0.4 amplitude sine -> expect non-zero RMS near 0.5 * 0.4 * 0.707 ~= 0.14
            rms = float(np.sqrt(np.mean(total_pcm ** 2)))
            assert 0.08 < rms < 0.25

            # Sample alignment: the instrumental (0.5 x mix in this mock) sits on the client's own timeline.
            ref = _decode_reference(webm)
            got = {}
            for f in ep1_pcm:
                pcm = np.frombuffer(f.payload, dtype="<i2").astype(np.float32).reshape(-1, 2) / 32768.0
                for i in range(len(pcm)):
                    got[f.offset + i] = pcm[i]
            idx = np.array(sorted(i for i in got if 4800 <= i < min(len(ref), 3 * 48000) - 4800))
            assert len(idx) > 48000, "too little instrumental to compare"
            inst = np.stack([got[i] for i in idx])
            errs = {lag: float(np.max(np.abs(inst - 0.5 * ref[idx + lag]))) for lag in range(-3, 4)}
            assert min(errs, key=errs.get) == 0, errs
            assert errs[0] < 0.01, errs

            # Seek to epoch=2 at 3.5 s and check fast cancellation + epoch 2 output
            t_seek = time.perf_counter()
            xc.send(json.dumps({"t": "job.seek", "job": 1, "epoch": 2, "from": 168000, "until": 264000}))
            deadline = loop.time() + 10.0
            while loop.time() < deadline:
                if any(f.epoch == 2 for f in pcm_frames) and any(m.get("t") == "job.ack" and m.get("epoch") == 2 for m in ctrl_msgs):
                    break
                await asyncio.sleep(0.02)
            assert any(f.epoch == 2 and f.offset >= 140000 for f in pcm_frames)
            # Old epoch frames must stop arriving promptly (no queued ep1 flood after ack ep2)
            assert time.perf_counter() - t_seek < 5.0

            xc.send(json.dumps({"t": "job.close", "job": 1}))
        finally:
            await _close(offerer)
            host.close()

    asyncio.run(_run())


def _clusters(webm: bytes) -> list[tuple[int, int]]:
    """(byte offset, timecode ms) of every Cluster, read from the Cluster's own Timecode element."""
    out, i = [], webm.find(CLUSTER_ID)
    while i >= 0:
        j = i + 4
        n = 8 - webm[j].bit_length() + 1  # EBML vint length of the cluster size
        j += n
        if webm[j] == 0xE7:
            ln = webm[j + 1] & 0x7F
            out.append((i, int.from_bytes(webm[j + 2 : j + 2 + ln], "big")))
        i = webm.find(CLUSTER_ID, i + 4)
    return out


async def _offload_session(webm, job, start, until, first_cluster_at_ms, answer_needs):
    """Open a host and one job; send init + source from the last cluster at or before ``first_cluster_at_ms``;
    optionally answer job.need by sending from the cluster before the asked sample. Returns (pcm by sample, ctrl)."""
    loop = asyncio.get_running_loop()
    clusters = _clusters(webm)
    init_bytes = webm[: clusters[0][0]]
    answer_fut = loop.create_future()
    settings = Settings(connect_gpu_host=True)
    conn = _DummyConnect(lambda m: loop.call_soon_threadsafe(lambda: not answer_fut.done() and answer_fut.set_result(m)))
    host = GpuHost(settings, renderer=None, connect=conn,
                   separator_fn=lambda mix: ((0.5 * mix).astype(np.float32), {"model": "inst_hq_4", "device": "mock"}))
    offerer = RTCPeerConnection(RTCConfiguration(iceServers=[]))
    xa = offerer.createDataChannel("xa", ordered=True)
    xc = offerer.createDataChannel("xc", ordered=True)
    opened = [asyncio.Event(), asyncio.Event()]
    xa.on("open", opened[0].set)
    xc.on("open", opened[1].set)
    frames, ctrl = [], []
    seq = [0]
    sent_from = [None]

    def send_from(byte_off):
        for pos in range(byte_off, len(webm), 16384):
            xa.send(pack_frame(KIND_SRC_DATA, 0, job, 1, pos, seq[0], webm[pos : pos + 16384]))
            seq[0] += 1
        xa.send(pack_frame(KIND_SRC_END, 1, job, 1, len(webm), seq[0], b""))
        seq[0] += 1
        sent_from[0] = byte_off

    def on_ctrl(d):
        m = json.loads(d)
        ctrl.append(m)
        if answer_needs and m.get("t") == "job.need":
            ms = m["from"] * 1000 // 48000
            off = max((c for c in clusters if c[1] <= ms), key=lambda c: c[1])[0]
            if sent_from[0] is None or off < sent_from[0]:
                send_from(off)

    xa.on("message", lambda d: frames.append(unpack_frame(bytes(d))))
    xc.on("message", on_ctrl)
    try:
        await offerer.setLocalDescription(await offerer.createOffer())
        host.handle_signal({"t": "rtc.offer", "from": "d_phone", "sid": f"s_{job}", "sdp": offerer.localDescription.sdp})
        ans = await asyncio.wait_for(answer_fut, 10.0)
        await offerer.setRemoteDescription(RTCSessionDescription(sdp=ans["sdp"], type="answer"))
        await asyncio.wait_for(asyncio.gather(*(e.wait() for e in opened)), 10.0)
        xc.send(json.dumps({"t": "job.open", "job": job, "epoch": 1, "track_id": "t", "itag": "251", "codec": "opus",
                            "container": "webm", "sr": 48000, "channels": 2, "duration_samples": 0,
                            "from": start, "until": until}))
        for pos in range(0, len(init_bytes), 16384):
            xa.send(pack_frame(KIND_SRC_INIT, 0, job, 1, pos, seq[0], init_bytes[pos : pos + 16384]))
            seq[0] += 1
        send_from(max((c for c in clusters if c[1] <= first_cluster_at_ms), key=lambda c: c[1])[0])
        deadline = loop.time() + 15.0
        while loop.time() < deadline and not any(m.get("t") == "job.ready" and m["until"] >= until - 48000 for m in ctrl):
            await asyncio.sleep(0.05)
    finally:
        await _close(offerer)
        host.close()
    got = {}
    for f in frames:
        if f.kind == KIND_INST_PCM:
            pcm = np.frombuffer(f.payload, dtype="<i2").astype(np.float32).reshape(-1, 2) / 32768.0
            for j in range(len(pcm)):
                got[f.offset + j] = pcm[j]
    return got, ctrl


def _assert_aligned(got, ref, start, until, ctrl):
    idx = np.array(sorted(j for j in got if start + 4800 <= j < until - 4800))
    assert len(idx) > 2 * 48000, f"too little instrumental: {len(idx)}; ctrl={ctrl[-4:]}"
    inst = np.stack([got[j] for j in idx])
    errs = {lag: float(np.max(np.abs(inst - 0.5 * ref[idx + lag]))) for lag in range(-3, 4)}
    assert min(errs, key=errs.get) == 0, errs
    assert errs[0] < 0.01, errs


def test_gpu_host_mid_file_run_stays_sample_aligned():
    """A client after a seek sends the init segment plus bytes from the cluster 6 s before its window (§7.2)."""
    webm = _make_webm_opus_in_ram(seconds=16.0, sr=48000, freq=330.0)
    assert len(_clusters(webm)) >= 3
    ref = _decode_reference(webm)
    start, until = 11 * 48000, 15 * 48000
    got, ctrl = asyncio.run(_offload_session(webm, 3, start, until, first_cluster_at_ms=11000 - 6000, answer_needs=False))
    assert _clusters(webm)[1][1] > 0  # the run really starts mid-file
    assert not any(m.get("t") == "job.need" for m in ctrl), ctrl
    _assert_aligned(got, ref, start, until, ctrl)


def test_gpu_host_asks_for_missing_audio_by_time():
    """The client started too late for the model's lead-in: the host asks for audio from a sample, not a byte."""
    webm = _make_webm_opus_in_ram(seconds=16.0, sr=48000, freq=330.0)
    ref = _decode_reference(webm)
    start, until = 11 * 48000, 15 * 48000
    got, ctrl = asyncio.run(_offload_session(webm, 4, start, until, first_cluster_at_ms=11000, answer_needs=True))
    needs = [m for m in ctrl if m.get("t") == "job.need"]
    assert needs and all("from" in m and "offset" not in m for m in needs)
    assert needs[0]["from"] < start
    _assert_aligned(got, ref, start, until, ctrl)


def test_filter_host_addresses_drops_link_local_and_prefers_primary():
    raw = ['169.254.204.166', '192.168.251.1', '192.168.50.14', 'fe80::1', '127.0.0.1', '172.23.208.1']
    out = _filter_host_addresses(raw, primary='192.168.50.14')
    assert out == ['192.168.50.14', '192.168.251.1', '172.23.208.1']
    assert _filter_host_addresses(['169.254.1.2'], primary=None) == ['169.254.1.2']
    assert _filter_host_addresses(['169.254.1.2'], primary=None) == ['169.254.1.2']


def test_host_takes_only_home_network_candidates():
    """No internet path: an offer's server-reflexive/relay candidates are dropped (the broker also checks the LAN)."""
    from xmusic.connect.host import _is_host_candidate, _lan_only_sdp

    sdp = ("v=0\r\na=candidate:1 1 udp 2122 192.168.1.5 5000 typ host\r\n"
           "a=candidate:2 1 udp 1686 203.0.113.9 6000 typ srflx raddr 192.168.1.5 rport 5000\r\n"
           "a=candidate:3 1 udp 41 198.51.100.2 7000 typ relay raddr 0.0.0.0 rport 0\r\na=end-of-candidates\r\n")
    assert _lan_only_sdp(sdp) == ("v=0\r\na=candidate:1 1 udp 2122 192.168.1.5 5000 typ host\r\n"
                                  "a=end-of-candidates\r\n")
    assert _is_host_candidate("candidate:1 1 udp 2122 192.168.1.5 5000 typ host")
    assert not _is_host_candidate("candidate:2 1 udp 1686 203.0.113.9 6000 typ srflx raddr 192.168.1.5 rport 5000")
