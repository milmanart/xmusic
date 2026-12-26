"""Desktop GPU offload host over WebRTC DataChannels (docs/ARCHITECTURE.md §7).

Channels opened by the mobile offerer:
- ``xa`` (ordered, reliable): 24-byte LE header + <=32 KiB binary frames (SRC_INIT, SRC_DATA, INST_PCM, SRC_END).
- ``xc`` (ordered, reliable): JSON control messages (job.open/window/seek/close -> job.ack/ready/need/error/host.state).
"""
from __future__ import annotations

import asyncio
import bisect
from dataclasses import dataclass
import inspect
import io
import ipaddress
import json
import logging
import socket
import struct
import threading
import time
from typing import Any, Callable

import av
import numpy as np

from ..audio.bytestore import ByteStore
from ..audio.resample import HALF, input_span, output_span, ratio, resample_range
from ..audio.track_audio import RenderPlan, SR
from ..separation.models import DEFAULT_MODEL, MODELS

log = logging.getLogger(__name__)

MAGIC = 0x58
VERSION = 1
HEADER_FMT = "<BBBBIIQI"
HEADER_SIZE = struct.calcsize(HEADER_FMT)  # 24 bytes
MAX_PAYLOAD = 32 * 1024

KIND_SRC_INIT = 1
KIND_SRC_DATA = 2
KIND_INST_PCM = 3
KIND_INST_FLAC = 4
KIND_SRC_END = 5

FLAG_LAST = 1

BUFFER_HIGH_WATER = 1024 * 1024
BUFFER_LOW_WATER = 256 * 1024
IDLE_CLOSE_S = 60.0
PREROLL_S = 0.08  # an Opus/AAC decoder needs this long to converge after starting mid-file (RFC 7845)
AHEAD_S = 30.0  # decoders run at most this far past the client's window
MAX_DECODERS = 3
MAX_JOBS = 2  # the current track and the next one
MAX_PEERS = 4
MAX_XC_BYTES = 8 * 1024
MAX_INIT_BYTES = 512 * 1024
MAX_JOB_SOURCE_BYTES = 48 * 1024 * 1024
MAX_SOURCE_OFFSET = 256 * 1024 * 1024
JOB_STALE_S = 120.0
MAX_JOB_DURATION_S = 3 * 3600  # a client-declared track length above this is a bug or an attack, not a song
EARLY_HOLD_S = 10.0  # source frames that beat their job.open (different SCTP streams) wait this long
EARLY_MAX_BYTES = 16 * 1024 * 1024
OFFER_LIMIT = 10  # rtc.offer messages one device may send per OFFER_WINDOW_S
OFFER_WINDOW_S = 10.0
OPUS_FRAME = 960


@dataclass(slots=True)
class Frame:
    kind: int
    flags: int
    job: int
    epoch: int
    offset: int
    seq: int
    payload: bytes


def pack_frame(kind: int, flags: int, job: int, epoch: int, offset: int, seq: int, payload: bytes = b"") -> bytes:
    if len(payload) > MAX_PAYLOAD:
        raise ValueError(f"payload {len(payload)} exceeds {MAX_PAYLOAD}")
    hdr = struct.pack(HEADER_FMT, MAGIC, VERSION, kind & 0xFF, flags & 0xFF, job, epoch, offset, seq)
    return hdr + payload


def unpack_frame(buf: bytes) -> Frame:
    if len(buf) < HEADER_SIZE:
        raise ValueError("short frame")
    magic, ver, kind, flags, job, epoch, offset, seq = struct.unpack_from(HEADER_FMT, buf, 0)
    if magic != MAGIC or ver != VERSION:
        raise ValueError(f"bad header magic={magic:#x} ver={ver}")
    payload = bytes(buf[HEADER_SIZE:])
    if len(payload) > MAX_PAYLOAD:
        raise ValueError("oversized frame payload")
    return Frame(kind=kind, flags=flags, job=job, epoch=epoch, offset=offset, seq=seq, payload=payload)


_CGNAT_NET = ipaddress.ip_network("100.64.0.0/10")


def _is_lan_host_ip(addr: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    """Allow RFC1918 IPv4, link-local (169.254/16, fe80::/10), and IPv6 ULA (fc00::/7) only; reject loopback/CGNAT/public."""
    if addr.version == 6 and addr.ipv4_mapped is not None:
        addr = addr.ipv4_mapped
    if addr.is_loopback or addr.is_unspecified or addr.is_multicast:
        return False
    if addr.version == 4:
        return (addr.is_private or addr.is_link_local) and addr not in _CGNAT_NET
    return addr.is_link_local or addr in ipaddress.ip_network("fc00::/7")


def _is_host_candidate(candidate_str: str, local_addrs: list[str] | None = None) -> bool:
    """A candidate the host may use: ``typ host`` on a home-network address only."""
    if not candidate_str:
        return True  # end-of-candidates signal
    parts = candidate_str.split()
    try:
        idx = parts.index("typ")
        typ = parts[idx + 1].lower()
    except (ValueError, IndexError):
        return False
    if typ != "host":
        return False
    raw_host = parts[4].split("%", 1)[0] if len(parts) > 4 else ""
    try:
        addr = ipaddress.ip_address(raw_host)
    except ValueError:
        # An mDNS ``*.local`` name resolves on the LAN only.
        return len(parts) > 4 and raw_host.lower().endswith(".local")
    if addr.version == 6 and addr.ipv4_mapped is not None:
        addr = addr.ipv4_mapped
    if not _is_lan_host_ip(addr):
        return False
    if local_addrs is not None:
        if addr.version == 4:
            subnet = int(addr) & 0xFFFFFF00
            for local in local_addrs:
                try:
                    lip = ipaddress.ip_address(str(local).split("%", 1)[0])
                except ValueError:
                    continue
                if lip.version == 4 and int(lip) & 0xFFFFFF00 == subnet:
                    return True
            return False
        if not addr.is_link_local:
            net64 = ipaddress.ip_network(f"{addr}/64", strict=False)
            local_v6_ula: list[ipaddress.IPv6Address] = []
            for local in local_addrs:
                try:
                    lip = ipaddress.ip_address(str(local).split("%", 1)[0])
                except ValueError:
                    continue
                if lip.version == 6 and lip.ipv4_mapped is None and not lip.is_link_local and _is_lan_host_ip(lip):
                    local_v6_ula.append(lip)
            if local_v6_ula:
                return any(ipaddress.ip_network(f"{lip}/64", strict=False) == net64 for lip in local_v6_ula)
    return True


def _local_ipv4s() -> list[str]:
    """Every non-loopback local IPv4 and ULA IPv6 address of this PC."""
    found: list[str] = []
    for fam in (socket.AF_INET, socket.AF_INET6):
        try:
            for _f, _t, _p, _c, sockaddr in socket.getaddrinfo(socket.gethostname(), None, fam):
                raw_ip = str(sockaddr[0]).split("%", 1)[0]
                try:
                    ip = ipaddress.ip_address(raw_ip)
                except ValueError:
                    continue
                if _is_lan_host_ip(ip) and raw_ip not in found:
                    found.append(raw_ip)
        except OSError:
            pass
    primary = _primary_ipv4()
    if primary and primary not in found:
        found.insert(0, primary)
    return found


def _lan_only_sdp(sdp: str, local_addrs: list[str] | None = None) -> str:
    """The offer without non-host/non-LAN candidates: Focus is served inside the home network only."""
    keep = []
    for line in sdp.splitlines():
        if line.startswith("a=candidate:") and not _is_host_candidate(line[2:], local_addrs):
            continue
        keep.append(line)
    return "\r\n".join(keep) + "\r\n"


def _primary_ipv4() -> str | None:
    """Best-effort local IPv4 address on the default route (instant, sends no packets)."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        return ip if ip and not ip.startswith("127.") else None
    except OSError:
        return None
    finally:
        s.close()


def _filter_host_addresses(addrs: list[str], primary: str | None = None) -> list[str]:
    """Drop dead link-local addresses (169.254.x.x / fe80::) and put the primary LAN IPv4 first."""
    kept: list[str] = []
    for a in addrs:
        try:
            ip = ipaddress.ip_address(a)
        except ValueError:
            continue
        if ip.is_link_local or ip.is_loopback:
            continue
        kept.append(a)
    if not kept:
        kept = list(addrs)
    if primary and primary in kept:
        kept = [primary] + [a for a in kept if a != primary]
    return kept


_FAST_ICE_PATCHED = False
_FAST_ICE_LOCK = threading.Lock()


def _install_fast_ice_patch() -> None:
    """Bound Windows ICE gathering while probing every viable IPv4 interface in parallel."""
    global _FAST_ICE_PATCHED
    if _FAST_ICE_PATCHED:
        return
    with _FAST_ICE_LOCK:
        if _FAST_ICE_PATCHED:
            return
        try:
            import aioice.ice as _aice  # type: ignore[import-untyped]
        except Exception:  # noqa: BLE001
            return

        orig_get_addrs = _aice.get_host_addresses
        orig_get_comp = _aice.Connection.get_component_candidates

        def _fast_get_host_addresses(use_ipv4: bool, use_ipv6: bool) -> list[str]:
            addrs = orig_get_addrs(use_ipv4=use_ipv4, use_ipv6=use_ipv6)
            return _filter_host_addresses(addrs, _primary_ipv4() if use_ipv4 else None)

        async def _fast_get_component_candidates(self, component: int, addresses: list[str], timeout: float = 5):
            return await orig_get_comp(self, component, addresses, timeout=min(float(timeout), 4.0))

        _aice.get_host_addresses = _fast_get_host_addresses
        _aice.Connection.get_component_candidates = _fast_get_component_candidates
        _FAST_ICE_PATCHED = True


class PcmRuns:
    """Decoded source on the track timeline: sorted runs of float32 ``(n, 2)`` chunks (thread-safe)."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._runs: list[list] = []  # [start, end, [chunk starts], [chunks]]

    def write(self, start: int, pcm: np.ndarray) -> None:
        with self._lock:
            end = start + len(pcm)
            for r in self._runs:  # never overwrite: two decoders may overlap after a seek
                if r[0] <= start < r[1]:
                    cut = min(end, r[1]) - start
                    start, pcm = start + cut, pcm[cut:]
                elif start < r[0] < end:
                    pcm, end = pcm[: r[0] - start], r[0]
            if end <= start:
                return
            for r in self._runs:
                if r[1] == start:  # the usual case: a decoder appends to its own run
                    r[1] = end
                    r[2].append(start)
                    r[3].append(pcm)
                    break
            else:
                self._runs.append([start, end, [start], [pcm]])
                self._runs.sort(key=lambda r: r[0])
            merged: list[list] = []
            for r in self._runs:
                if merged and merged[-1][1] == r[0]:
                    merged[-1][1] = r[1]
                    merged[-1][2].extend(r[2])
                    merged[-1][3].extend(r[3])
                else:
                    merged.append(r)
            self._runs = merged

    def has(self, a: int, b: int) -> bool:
        with self._lock:
            return b <= a or any(r[0] <= a and r[1] >= b for r in self._runs)

    def read(self, a: int, b: int) -> np.ndarray:
        out = np.zeros((max(0, b - a), 2), dtype=np.float32)
        with self._lock:
            for r in self._runs:
                if r[1] <= a or r[0] >= b:
                    continue
                starts = r[2]
                i = max(0, bisect.bisect_right(starts, a) - 1)
                while i < len(starts) and starts[i] < b:
                    s, chunk = starts[i], r[3][i]
                    lo, hi = max(a, s), min(b, s + len(chunk))
                    if hi > lo:
                        out[lo - a : hi - a] = chunk[lo - s : hi - s]
                    i += 1
        return out

    def first_gap(self, a: int, b: int) -> int | None:
        """The first sample in ``[a, b)`` that is not decoded, or ``None``."""
        with self._lock:
            pos = a
            for r in self._runs:
                if r[1] <= pos:
                    continue
                if r[0] > pos:
                    break
                pos = r[1]
                if pos >= b:
                    return None
            return pos if pos < b else None

    def max_end(self) -> int:
        with self._lock:
            return self._runs[-1][1] if self._runs else 0

    def trim(self, lo: int, hi: int) -> None:
        """Keep only ``[lo, hi)``: after a seek the old window's audio would sit in RAM for the whole job (§27).

        Runs are merged and their chunks are contiguous, so the window maps to a slice of chunks; list slicing
        keeps this cheap even when a track has millions of decoded frames.
        """
        with self._lock:
            kept: list[list] = []
            for start, end, starts, chunks in self._runs:
                if end <= lo or start >= hi:
                    continue
                i = max(0, bisect.bisect_right(starts, lo) - 1)
                j = bisect.bisect_left(starts, hi)
                if i >= j:
                    continue
                new_starts = starts[i:j]
                new_chunks = chunks[i:j]
                if new_starts[0] < lo:
                    cut = lo - new_starts[0]
                    new_chunks = [new_chunks[0][cut:]] + new_chunks[1:]
                    new_starts = [lo] + new_starts[1:]
                if new_starts[-1] + len(new_chunks[-1]) > hi:
                    new_chunks = new_chunks[:-1] + [new_chunks[-1][: hi - new_starts[-1]]]
                kept.append([new_starts[0], new_starts[-1] + len(new_chunks[-1]), new_starts, new_chunks])
            self._runs = kept

    def clear(self) -> None:
        with self._lock:
            self._runs.clear()

    @property
    def nbytes(self) -> int:
        with self._lock:
            return sum(c.nbytes for r in self._runs for c in r[3])


class _RunFile(io.RawIOBase):
    """One contiguous run of source bytes as a sequential (non-seekable) file. A run that starts mid-file is
    prefixed with the init segment, so the demuxer sees a valid stream that begins at a cluster / fragment."""

    def __init__(self, store: ByteStore, prefix: bytes, start: int, stop: threading.Event) -> None:
        self._store, self._prefix, self._start, self._stop = store, prefix, start, stop
        self._pos = 0
        self.waiting_at: int | None = None  # the byte offset this run is blocked on, if any

    def readable(self) -> bool:
        return True

    def seekable(self) -> bool:
        return False

    def readinto(self, b) -> int:
        n = len(b)
        if self._pos < len(self._prefix):
            chunk = self._prefix[self._pos : self._pos + n]
        else:
            off = self._start + self._pos - len(self._prefix)
            while True:
                if self._stop.is_set():
                    return 0
                chunk = self._store.wait_read(off, n, timeout=0.5)
                if chunk or self._store.ended:
                    break
                self.waiting_at = off
            self.waiting_at = None
        b[: len(chunk)] = chunk
        self._pos += len(chunk)
        return len(chunk)


def _frame_pcm(fr) -> np.ndarray:
    """A decoded audio frame as float32 ``(n, 2)``."""
    arr = fr.to_ndarray()
    ch = len(fr.layout.channels) or 1
    arr = arr.T if fr.format.is_planar else arr.reshape(-1, ch)
    if arr.dtype == np.int16:
        arr = arr.astype(np.float32) / 32768.0
    elif arr.dtype == np.int32:
        arr = arr.astype(np.float32) / 2147483648.0
    else:
        arr = arr.astype(np.float32, copy=False)
    if ch == 1:
        arr = np.repeat(arr, 2, axis=1)
    return np.ascontiguousarray(arr[:, :2])


class _RunDecoder(threading.Thread):
    """Decodes one run of source bytes into ``job.pcm`` on the track timeline, as the bytes arrive.

    Opus in WebM (measured on YouTube files): block timecodes in ms already have the codec delay taken off, so a
    frame starts at ``960k - pre_skip``; the rounded timecode is snapped to that grid. FFmpeg applies the pre-skip to
    the first packet it reads, even mid-file, so the first frame of a run is the tail of its frame. A decoder that
    starts mid-file also needs 80 ms to converge (RFC 7845): that part is dropped. AAC in MP4 has exact timestamps.
    """

    def __init__(self, job: "OffloadJob", run_start: int) -> None:
        super().__init__(name=f"gpu-host-decode-{job.job_id}@{run_start}", daemon=True)
        self.job = job
        self.run_start = run_start
        self.stop_evt = threading.Event()
        self.last_write = time.monotonic()  # counts from the start: opening the stream is work too
        self.file = _RunFile(job.store, b"" if run_start == 0 else job.init_bytes, run_start, self.stop_evt)

    def run(self) -> None:
        job = self.job
        try:
            container = av.open(self.file, mode="r")
        except Exception as e:  # noqa: BLE001
            if not self.stop_evt.is_set():
                log.warning("gpu host job %d: cannot open source run @%d: %s", job.job_id, self.run_start, e)
            return
        try:
            stream = next((s for s in container.streams if s.type == "audio"), None)
            if stream is None:
                return
            fmt = container.format.name or ""
            matroska = "matroska" in fmt or "webm" in fmt
            pre_skip = int(getattr(stream.codec_context, "delay", 0) or 0) if matroska else 0
            unit = OPUS_FRAME * job.sr // 48000
            keep_from = 0 if self.run_start == 0 else None
            first = True
            for packet in container.demux(stream):
                if self.stop_evt.is_set():
                    return
                try:
                    frames = packet.decode()
                except av.error.FFmpegError:
                    continue
                for fr in frames:
                    if fr.pts is None:
                        continue
                    pcm = _frame_pcm(fr)
                    n = len(pcm)
                    if n == 0:
                        continue
                    est = float(fr.pts * fr.time_base) * job.sr
                    if matroska:
                        grid = int(round((est + pre_skip) / unit)) * unit - pre_skip
                        start = grid + (unit - n) if (first and n < unit) else grid
                    else:
                        start = int(round(est))
                    first = False
                    if keep_from is None:
                        keep_from = start + int(PREROLL_S * job.sr)
                    if start + n <= keep_from:
                        continue
                    if start < keep_from:
                        pcm, start = pcm[keep_from - start :], keep_from
                    if start < 0:
                        pcm, start = pcm[-start:], 0
                    if len(pcm):
                        job.pcm.write(start, pcm)
                        self.last_write = time.monotonic()
                        job.poke()
                    job.wait_room(start + len(pcm), self.stop_evt)
        except Exception as e:  # noqa: BLE001 - a broken run never takes the host down
            if not self.stop_evt.is_set():
                log.warning("gpu host job %d: decoding run @%d stopped: %s", job.job_id, self.run_start, e)
        finally:
            container.close()
            job.poke()


class OffloadJob:
    """One track's instrumental, computed for a client from the client's own compressed bytes (§7)."""

    def __init__(self, msg: dict, separator_fn: Callable[[np.ndarray], tuple[np.ndarray, dict]], peer: "_HostPeer",
                 overlap: int = 2) -> None:
        self.job_id = int(msg["job"])
        self.epoch = int(msg.get("epoch") or 1)
        self.track_id = str(msg.get("track_id") or "")
        self.sr = int(msg.get("sr") or 48000)
        if self.sr not in (SR, 48000):
            raise ValueError(f"unsupported sample rate {self.sr}")
        self.duration_samples = max(0, int(msg.get("duration_samples") or 0))
        if self.duration_samples > MAX_JOB_DURATION_S * self.sr:
            raise ValueError(f"duration_samples {self.duration_samples} exceeds {MAX_JOB_DURATION_S} s at {self.sr} Hz")
        self.win_from = max(0, int(msg.get("from") or 0))
        self.win_until = max(self.win_from, int(msg.get("until") or 0))
        self._separator_fn = separator_fn
        try:
            sig = inspect.signature(separator_fn)
            self._sep_accepts_denoise = "denoise" in sig.parameters or any(
                p.kind == inspect.Parameter.VAR_KEYWORD for p in sig.parameters.values()
            )
        except (TypeError, ValueError):
            self._sep_accepts_denoise = False
        self._fast_started_epoch = -1
        self._peer = peer
        self._loop = asyncio.get_running_loop()

        model = MODELS[DEFAULT_MODEL]
        self._chunk, self._n_fft, self._overlap = model.chunk, model.n_fft, max(1, int(overlap))
        self.plan = RenderPlan(self._chunk, self._n_fft, self._overlap)
        self.to44 = ratio(self.sr, SR)  # track rate -> model rate (up, down)
        self.from44 = ratio(SR, self.sr)  # model rate -> track rate

        self.store = ByteStore()
        self.init_bytes = b""
        self.src_end = False
        self.pcm = PcmRuns()
        self._decoders: list[_RunDecoder] = []
        self._room = threading.Condition()

        self._inst44: dict[int, np.ndarray] = {}  # segment -> float32 (2, step) at 44.1 kHz
        self._emit_at: int | None = None  # next track-rate sample to send
        self._tx_seq = 0
        self._task: asyncio.Task | None = None
        self._acked_epoch = -1
        self._last_need: tuple[int, float] = (-1, 0.0)
        self._poke_pending = False
        self._last_src = time.monotonic()  # source bytes may still be on their way right after job.open
        self._last_activity = self._last_src
        self.closed = False

    # -- timeline -----------------------------------------------------------------------------------------------
    def _t44(self, track_sample: int) -> int:
        return (track_sample * SR) // self.sr

    @property
    def duration44(self) -> int:
        return self._t44(self.duration_samples) if self.duration_samples else 0

    def n_segments(self) -> int:
        if self.duration44:
            return self.plan.segments_for(self.duration44)
        return self._t44(self.win_until) // self.plan.step + self._overlap + 2  # unknown length: just ahead

    # -- source bytes -------------------------------------------------------------------------------------------
    def feed_frame(self, fr: Frame) -> None:
        if fr.epoch != self.epoch or self.closed:
            return
        if fr.offset < 0 or fr.offset + len(fr.payload) > MAX_SOURCE_OFFSET:
            return
        if fr.kind in (KIND_SRC_INIT, KIND_SRC_DATA):
            if self.store.bytes_loaded + len(fr.payload) > MAX_JOB_SOURCE_BYTES:
                return
            if self.store.will_exceed_pages(fr.offset, len(fr.payload), MAX_JOB_SOURCE_BYTES):
                return
        if fr.kind == KIND_SRC_INIT and len(self.init_bytes) + len(fr.payload) > MAX_INIT_BYTES:
            return
        now = time.monotonic()
        self._last_src = now
        self._last_activity = now
        if fr.kind == KIND_SRC_INIT:
            if fr.offset == len(self.init_bytes):
                self.init_bytes += fr.payload
            self.store.write(fr.offset, fr.payload)
            if fr.offset == 0:
                self._start_decoder(0)
        elif fr.kind == KIND_SRC_DATA:
            new_run = fr.offset > 0 and not self.store.has(fr.offset - 1, fr.offset)
            self.store.write(fr.offset, fr.payload)
            if new_run:
                self._start_decoder(fr.offset)
        elif fr.kind == KIND_SRC_END:
            self.src_end = True
            self.store.mark_eof(fr.offset or None)
            self.poke()

    def _start_decoder(self, run_start: int) -> None:
        alive = [d for d in self._decoders if d.is_alive() or not d.ident]
        if any(d.run_start == run_start for d in alive):
            return
        while len(alive) >= MAX_DECODERS:  # a far seek: the oldest run is no longer needed
            alive.pop(0).stop_evt.set()
        d = _RunDecoder(self, run_start)
        self._decoders = alive + [d]
        d.start()

    def _decoding(self) -> bool:
        return any(d.is_alive() for d in self._decoders)

    def wait_room(self, decoded_to: int, stop: threading.Event) -> None:
        """Decoders stay at most ``AHEAD_S`` ahead of what the client asked for (bounded RAM)."""
        with self._room:
            while (decoded_to > self.win_until + int(AHEAD_S * self.sr) and not stop.is_set()
                   and not self.closed):
                self._room.wait(0.5)

    def poke(self) -> None:
        """New audio or a new window: wake the worker (thread-safe, coalesced)."""
        if self._poke_pending or self.closed:
            return
        self._poke_pending = True

        def go() -> None:
            self._poke_pending = False
            self.schedule()

        try:
            self._loop.call_soon_threadsafe(go)
        except RuntimeError:  # the loop is gone
            self._poke_pending = False

    # -- window & seek ------------------------------------------------------------------------------------------
    def update_window(self, msg: dict, is_seek: bool) -> None:
        self._last_activity = time.monotonic()
        ep = int(msg.get("epoch") or self.epoch)
        if ep < self.epoch:
            return
        frm = max(0, int(msg.get("from") or 0))
        until = max(frm, int(msg.get("until") or 0))
        if is_seek or ep > self.epoch:
            self.cancel_worker()  # drops whatever was being computed or queued for the old epoch
            self.epoch = ep
            self.plan = RenderPlan(self._chunk, self._n_fft, self._overlap)
            self._inst44.clear()
            self._emit_at = None
            self._acked_epoch = -1
        elif self._emit_at is not None and frm > self._emit_at + self.sr:
            self._emit_at = None  # the client moved on past what we sent: start again at its playhead
        self.win_from, self.win_until = frm, until
        # The client never plays outside its window: drop everything a previous seek left behind, plus the
        # look-ahead the decoders legitimately keep (they stop at win_until + AHEAD_S).
        self.pcm.trim(max(0, self.win_from - self._lead_samples()),
                      self.win_until + int((AHEAD_S + 1.0) * self.sr))
        with self._room:
            self._room.notify_all()
        self.schedule()

    def cancel_worker(self) -> None:
        task = self._task
        if task is not None and not task.done():
            task.cancel()
        self._task = None

    def close(self) -> None:
        self.closed = True
        self.cancel_worker()
        for d in self._decoders:
            d.stop_evt.set()
        self.store.clear()
        with self._room:
            self._room.notify_all()
        self.pcm.clear()
        self._inst44.clear()

    # -- model input --------------------------------------------------------------------------------------------
    def _src_have(self, a: int, b: int) -> bool:
        """Is track-rate source ``[a, b)`` decoded? Before 0 and after the end of the file is silence."""
        a = max(0, a)
        if self.duration_samples:
            b = min(b, self.duration_samples)
        if self.src_end and not self._decoding():  # the file is over and fully decoded: after it is silence
            b = min(b, self.pcm.max_end())
        return b <= a or self.pcm.has(a, b)

    def _has_input44(self, a44: int, b44: int) -> bool:
        if self.sr == SR:
            return self._src_have(a44, b44)
        a, b = input_span(a44, b44, *self.to44)
        return self._src_have(a, b)

    def _read_src(self, a: int, b: int) -> np.ndarray:
        if b <= 0:
            return np.zeros((max(0, b - a), 2), np.float32)
        out = self.pcm.read(max(0, a), b)
        if a < 0:
            out = np.concatenate([np.zeros((-a, 2), np.float32), out], axis=0)
        return out

    def _run_sep(self, mix: np.ndarray, denoise: bool | None = None):
        if self._sep_accepts_denoise:
            return self._separator_fn(mix, denoise=denoise)
        return self._separator_fn(mix)

    def _window_input_at(self, a44: int) -> np.ndarray:
        b44 = a44 + self._chunk
        x = self._read_src(a44, b44) if self.sr == SR else resample_range(self._read_src, a44, b44, *self.to44)
        if self.duration44 and b44 > self.duration44:
            x[max(0, self.duration44 - a44) :] = 0.0  # nothing after the end of the track
        return np.ascontiguousarray(x.T)

    def _window_input(self, k: int) -> np.ndarray:
        return self._window_input_at(self.plan.window_start(k))

    # -- the worker -----------------------------------------------------------------------------------------------
    def schedule(self) -> None:
        if self.closed or (self._task is not None and not self._task.done()):
            return
        self._task = asyncio.ensure_future(self._worker())

    async def _worker(self) -> None:
        epoch = self.epoch
        try:
            while epoch == self.epoch and not self.closed:
                from44 = self._t44(self.win_from)
                if self._emit_at is None and self._overlap > 1 and self._fast_started_epoch != epoch:
                    seg = max(0, from44 // self.plan.step)
                    trim = self._n_fft // 2
                    a44 = seg * self.plan.step - trim
                    b44 = a44 + self._chunk
                    if 0 <= seg < self.n_segments() and self._has_input44(a44, b44):
                        self._fast_started_epoch = epoch
                        mix = await asyncio.to_thread(self._window_input_at, a44)
                        y, info = await asyncio.to_thread(self._run_sep, mix, False)
                        if epoch != self.epoch or self.closed:
                            return
                        if self._acked_epoch != epoch:
                            self._acked_epoch = epoch
                            await self._peer.send_ctrl({"t": "job.ack", "job": self.job_id, "epoch": epoch,
                                                        "model": info.get("model", DEFAULT_MODEL),
                                                        "device": info.get("device", "")})
                        y_arr = np.asarray(y, dtype=np.float32)
                        n_segs = self.n_segments()
                        self.plan.ensure(n_segs)
                        for j in range(self._overlap):
                            s_idx = seg + j
                            s0 = trim + j * self.plan.step
                            if s_idx >= n_segs or s0 + self.plan.step > self._chunk - trim:
                                break
                            seg_data = y_arr[:, s0 : s0 + self.plan.step]
                            self._keep_segment(s_idx, seg_data)
                            if not self.plan.ready[s_idx]:
                                self.plan.ready[s_idx] = True
                                self.plan.ready_count += 1
                        await self._emit(epoch)
                        continue
                upto = min(self.n_segments(), -(-self._t44(self.win_until) // self.plan.step) + 1)
                k = self.plan.next_window(from44, upto, 0, False, has_range=self._has_input44)
                log.debug("job %d e%d: next window %s (from44 %d upto %d)", self.job_id, epoch, k, from44, upto)
                if k is None:
                    await self._emit(epoch)
                    await self._maybe_need(epoch)
                    return
                mix = await asyncio.to_thread(self._window_input, k)
                y, info = await asyncio.to_thread(self._run_sep, mix, None)
                if epoch != self.epoch or self.closed:
                    return
                if self._acked_epoch != epoch:
                    self._acked_epoch = epoch
                    await self._peer.send_ctrl({"t": "job.ack", "job": self.job_id, "epoch": epoch,
                                                "model": info.get("model", DEFAULT_MODEL),
                                                "device": info.get("device", "")})
                self.plan.add(k, np.asarray(y, dtype=np.float32), self.n_segments(), self._keep_segment)
                await self._emit(epoch)
        except asyncio.CancelledError:
            return
        except Exception as e:  # noqa: BLE001
            log.exception("gpu host job %d failed", self.job_id)
            await self._peer.send_ctrl({"t": "job.error", "job": self.job_id, "code": "internal",
                                        "message": str(e)[:200]})

    def _keep_segment(self, seg: int, data: np.ndarray) -> None:
        self._inst44[seg] = np.ascontiguousarray(data, dtype=np.float32)

    # -- output ---------------------------------------------------------------------------------------------------
    def _ready_run44(self, pos44: int) -> tuple[int, int] | None:
        """The contiguous finished instrumental (44.1 kHz) around ``pos44``."""
        step = self.plan.step
        seg = max(0, pos44) // step
        if seg not in self._inst44:
            return None
        s, e = seg, seg
        while s - 1 in self._inst44:
            s -= 1
        while e in self._inst44:
            e += 1
        return s * step, (min(e * step, self.duration44) if self.duration44 else e * step)

    def _read_inst44(self, a: int, b: int) -> np.ndarray:
        out = np.zeros((max(0, b - a), 2), dtype=np.float32)
        step = self.plan.step
        for seg in range(max(0, a) // step, max(0, b - 1) // step + 1):
            data = self._inst44.get(seg)
            if data is None:
                continue
            s = seg * step
            lo, hi = max(a, s), min(b, s + data.shape[1])
            if hi > lo:
                out[lo - a : hi - a] = data[:, lo - s : hi - s].T
        return out

    async def _emit(self, epoch: int) -> None:
        """Send the newly finished instrumental at the track's own rate, on the track's own sample timeline."""
        start = self._emit_at if self._emit_at is not None else self.win_from
        run = self._ready_run44(self._t44(start))
        if run is None:
            return
        r0, r1 = run
        at_end = bool(self.duration44) and r1 >= self.duration44
        if self.sr == SR:
            a = start if self._emit_at is not None else max(self.win_from, r0)
            b = r1
        else:
            up, down = self.from44
            if self._emit_at is not None:
                a = self._emit_at
            else:  # first output: it may only read instrumental that exists (or silence before the track)
                a = max(self.win_from, 0 if r0 == 0 else output_span(r0, r0 + 4 * HALF, up, down)[0])
            b = self.duration_samples if at_end else output_span(r0, r1, up, down)[1]
        if self.duration_samples:
            b = min(b, self.duration_samples)
        if self._emit_at is None:
            log.info("job %d e%d: first emit run44 [%d,%d) -> [%d,%d)", self.job_id, epoch, r0, r1, a, b)
        else:
            log.debug("job %d e%d: emit run44 [%d,%d) -> [%d,%d)", self.job_id, epoch, r0, r1, a, b)
        if b <= a:
            return
        if self.sr == SR:
            out = self._read_inst44(a, b)
        else:
            out = await asyncio.to_thread(resample_range, self._read_inst44, a, b, *self.from44)
        if epoch != self.epoch or self.closed:
            return
        pcm = np.clip(np.rint(out * 32767.0), -32768, 32767).astype("<i2").tobytes()
        sent = await self._peer.send_pcm_segment(self.job_id, epoch, a, pcm, self)
        if sent <= 0 or epoch != self.epoch:
            return
        self._emit_at = a + sent
        await self._peer.send_ctrl({"t": "job.ready", "job": self.job_id, "epoch": epoch, "until": self._emit_at})
        need44 = input_span(self._emit_at, self._emit_at + 1, *self.from44)[0] if self.sr != SR else self._t44(self._emit_at)
        for seg in [s for s in self._inst44 if (s + 1) * self.plan.step <= need44]:
            del self._inst44[seg]  # wholly behind everything still to be sent

    def _lead_samples(self) -> int:
        """How far before a segment its model windows reach, in track samples (plus the decoder pre-roll)."""
        lead44 = self.plan.lead + self.plan.trim
        return (lead44 * self.sr) // SR + int(PREROLL_S * self.sr) + 1

    async def _maybe_need(self, epoch: int) -> None:
        """The window waits for source audio that has not arrived: tell the client from which sample (§7.2).
        The client maps it to a cluster / fragment with its own index and sends the bytes from there."""
        lo = max(0, self.win_from - self._lead_samples())
        hi = self.win_until
        if self.duration_samples:
            hi = min(hi, self.duration_samples)
        if self.src_end and not self._decoding():
            hi = min(hi, self.pcm.max_end())
        gap = self.pcm.first_gap(lo, hi) if hi > lo else None
        if gap is None:
            return
        now = time.monotonic()
        busy = now - self._last_src < 0.5 or any(  # bytes still arriving, or a decoder still working through them
            d.is_alive() and d.file.waiting_at is None and now - d.last_write < 1.0 for d in self._decoders)
        if busy:
            self._loop.call_later(0.6, self.poke)  # look again once things settle
            return
        if self._last_need[0] == gap and now - self._last_need[1] < 1.0:
            return
        self._last_need = (gap, now)
        await self._peer.send_ctrl({"t": "job.need", "job": self.job_id, "epoch": epoch, "from": gap})

    def next_seq(self) -> int:
        seq = self._tx_seq
        self._tx_seq += 1
        return seq


class _HostPeer:
    def __init__(self, host: "GpuHost", peer_id: str, sid: str) -> None:
        _install_fast_ice_patch()
        from aiortc import RTCConfiguration, RTCPeerConnection

        self.host = host
        self.peer_id = peer_id
        self.sid = sid
        # No STUN/TURN: only host candidates, so the link exists inside the home network only (the broker also
        # relays an offer only between devices behind one public address, connect_server.server.same_lan).
        self.pc = RTCPeerConnection(configuration=RTCConfiguration(iceServers=[]))
        self.xa = None
        self.xc = None
        self.jobs: dict[int, OffloadJob] = {}
        # xa and xc are separate SCTP streams: a job's first source frames can arrive before its job.open
        self._early: dict[int, list[Frame]] = {}
        self._early_bytes = 0
        self._early_since: dict[int, float] = {}
        self.last_activity = time.monotonic()
        self._send_lock = asyncio.Lock()
        self._closed = False

        @self.pc.on("datachannel")
        def on_dc(ch):
            if ch.label == "xa":
                if self.xa is not None:
                    try:
                        ch.close()
                    except Exception:  # noqa: BLE001
                        pass
                    return
                self.xa = ch
                ch.bufferedAmountLowThreshold = BUFFER_LOW_WATER

                @ch.on("message")
                def on_xa(data):
                    self.last_activity = time.monotonic()
                    self._on_xa_message(data)

            elif ch.label == "xc":
                if self.xc is not None:
                    try:
                        ch.close()
                    except Exception:  # noqa: BLE001
                        pass
                    return
                self.xc = ch

                @ch.on("message")
                def on_xc(data):
                    self.last_activity = time.monotonic()
                    self._on_xc_message(data)

        @self.pc.on("connectionstatechange")
        async def on_state():
            log.info("gpu host peer %s (%s) state=%s", self.peer_id, self.sid, self.pc.connectionState)
            if self.pc.connectionState in ("failed", "closed", "disconnected"):
                await self.close()

    def _on_xa_message(self, data: Any) -> None:
        if not isinstance(data, (bytes, bytearray, memoryview)):
            return
        try:
            fr = unpack_frame(bytes(data))
        except ValueError as e:
            log.debug("bad xa frame: %s", e)
            return
        job = self.jobs.get(fr.job)
        if job is None:
            self._hold_early(fr)
            return
        job.feed_frame(fr)

    def _hold_early(self, fr: Frame) -> None:
        now = time.monotonic()
        for jid in [j for j, t in self._early_since.items() if now - t > EARLY_HOLD_S]:
            self._early_bytes -= sum(len(f.payload) for f in self._early.pop(jid, []))
            self._early_since.pop(jid, None)
        if self._early_bytes + len(fr.payload) > EARLY_MAX_BYTES:
            return
        self._early.setdefault(fr.job, []).append(fr)
        self._early_since.setdefault(fr.job, now)
        self._early_bytes += len(fr.payload)

    def _on_xc_message(self, data: Any) -> None:
        if not isinstance(data, str) or len(data.encode("utf-8")) > MAX_XC_BYTES:
            return
        try:
            msg = json.loads(data)
        except ValueError:
            return
        if not isinstance(msg, dict):
            return
        t = msg.get("t")
        try:
            jid = int(msg.get("job") or 0)
        except (TypeError, ValueError):
            return
        if t == "job.open":
            old = self.jobs.pop(jid, None)
            if old:
                old.close()
            while len(self.jobs) >= MAX_JOBS:
                self.jobs.pop(next(iter(self.jobs))).close()
            try:
                job = OffloadJob(msg, self.host.separator_fn, self, overlap=self.host.overlap())
            except (KeyError, ValueError, TypeError) as e:
                asyncio.ensure_future(self.send_ctrl({"t": "job.error", "job": jid, "code": "bad_job",
                                                      "message": str(e)[:200]}))
                return
            self.jobs[jid] = job
            log.info("gpu host job %d open track=%s from=%d until=%d sr=%d",
                     jid, msg.get("track_id", ""), job.win_from, job.win_until, job.sr)
            early = self._early.pop(jid, [])
            self._early_since.pop(jid, None)
            self._early_bytes -= sum(len(f.payload) for f in early)
            for f in early:
                job.feed_frame(f)
            job.schedule()
        elif t == "job.window":
            job = self.jobs.get(jid)
            if job:
                job.update_window(msg, is_seek=False)
        elif t == "job.seek":
            job = self.jobs.get(jid)
            if job:
                job.update_window(msg, is_seek=True)
        elif t == "job.close":
            job = self.jobs.pop(jid, None)
            if job:
                job.close()

    async def send_ctrl(self, obj: dict) -> None:
        ch = self.xc
        if ch is None or self._closed or ch.readyState != "open":
            return
        async with self._send_lock:
            try:
                ch.send(json.dumps(obj, ensure_ascii=False, separators=(",", ":")))
            except Exception:  # noqa: BLE001
                pass

    async def send_pcm_segment(self, job_id: int, epoch: int, start_sample: int, pcm_bytes: bytes, job: OffloadJob) -> int:
        ch = self.xa
        if ch is None or self._closed or ch.readyState != "open" or not pcm_bytes:
            return 0
        bytes_per_frame = 4  # s16le stereo
        max_chunk = (MAX_PAYLOAD // bytes_per_frame) * bytes_per_frame
        total_len = len(pcm_bytes)
        pos = 0
        sample_cur = start_sample
        while pos < total_len:
            if epoch != job.epoch or self._closed or ch.readyState != "open":
                break
            while ch.bufferedAmount > BUFFER_HIGH_WATER and ch.readyState == "open" and epoch == job.epoch and not self._closed:
                await asyncio.sleep(0.01)
            chunk = pcm_bytes[pos : pos + max_chunk]
            pos += len(chunk)
            is_last = pos >= total_len
            frame = pack_frame(
                KIND_INST_PCM,
                FLAG_LAST if is_last else 0,
                job_id,
                epoch,
                sample_cur,
                job.next_seq(),
                chunk,
            )
            ch.send(frame)
            sample_cur += len(chunk) // bytes_per_frame
        return sample_cur - start_sample

    async def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        for job in list(self.jobs.values()):
            job.close()
        self.jobs.clear()
        try:  # aioice on Windows can wait forever for a UDP socket to report it closed
            await asyncio.wait_for(self.pc.close(), 3.0)
        except Exception:  # noqa: BLE001
            pass


class GpuHost:
    """WebRTC GPU offload answerer wired to ConnectClient signaling and RenderScheduler."""

    def __init__(self, settings, renderer, connect, separator_fn: Callable[[np.ndarray], tuple[np.ndarray, dict]] | None = None) -> None:
        self.settings = settings
        self.renderer = renderer
        self.connect = connect
        self.separator_fn = separator_fn or renderer.separate_external
        self._peers: dict[str, _HostPeer] = {}
        self._offers: dict[str, list[float]] = {}  # device id -> recent rtc.offer times (flood protection)
        self._offer_lock = threading.Lock()
        self._local_v4: list[str] | None = None  # read lazily: it is only needed once a candidate arrives
        self._loop: asyncio.AbstractEventLoop | None = None
        self._thread: threading.Thread | None = None
        self._loop_ready = threading.Event()
        self._stopping = False

    def overlap(self) -> int:
        """Windows per sample, as in the user's own quality preset (the instrumental sounds the same everywhere)."""
        try:
            return int(self.settings.preset["overlap"])
        except (AttributeError, KeyError, TypeError, ValueError):
            return 2

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            return
        self._stopping = False
        self._loop_ready.clear()
        self._thread = threading.Thread(target=self._run_loop, name="xmusic-gpu-host", daemon=True)
        self._thread.start()
        self._loop_ready.wait(timeout=5.0)

    def _run_loop(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        self._loop = loop
        self._loop_ready.set()
        try:
            loop.run_until_complete(self._idle_gc())
        finally:
            pending = asyncio.all_tasks(loop)
            for t in pending:
                t.cancel()
            if pending:
                loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
            loop.close()

    async def _idle_gc(self) -> None:
        while not self._stopping:
            await asyncio.sleep(5.0)
            now = time.monotonic()
            for sid, peer in list(self._peers.items()):
                for jid, job in list(peer.jobs.items()):
                    if (now - job._last_activity > JOB_STALE_S
                            and (job._task is None or job._task.done())
                            and not job._decoding()):
                        peer.jobs.pop(jid, None)
                        job.close()
                if not peer.jobs and now - peer.last_activity >= IDLE_CLOSE_S:
                    self._peers.pop(sid, None)
                    await peer.close()

    def close(self) -> None:
        self._stopping = True
        loop = self._loop
        if loop and not loop.is_closed():
            async def _close_all():
                for peer in list(self._peers.values()):
                    await peer.close()
                self._peers.clear()

            try:
                asyncio.run_coroutine_threadsafe(_close_all(), loop).result(timeout=3.0)
            except Exception:  # noqa: BLE001
                pass
        t = self._thread
        if t and t.is_alive():
            t.join(timeout=2.0)

    def _allow_offer(self, from_id: str) -> bool:
        """A broken or hostile client must not be able to make the host build peers in a loop (§28)."""
        now = time.monotonic()
        with self._offer_lock:
            recent = [t for t in self._offers.get(from_id, ()) if now - t < OFFER_WINDOW_S]
            if len(recent) >= OFFER_LIMIT:
                self._offers[from_id] = recent
                return False
            recent.append(now)
            self._offers[from_id] = recent
            return True

    def handle_signal(self, msg: dict) -> None:
        """Called by ConnectClient when rtc.offer / rtc.ice / rtc.close arrives."""
        if not self.settings.connect_gpu_host:
            return
        if msg.get("t") == "rtc.offer":
            from_id = str(msg.get("from") or "")
            if from_id and not self._allow_offer(from_id):
                log.warning("gpu host: dropping rtc.offer from %s: more than %d in %.0f s",
                            from_id, OFFER_LIMIT, OFFER_WINDOW_S)
                return
        self.start()
        loop = self._loop
        if loop and not loop.is_closed():
            fut = asyncio.run_coroutine_threadsafe(self._on_signal(msg), loop)
            fut.add_done_callback(lambda f: None if f.cancelled() else f.exception())

    async def _on_signal(self, msg: dict) -> None:
        from aiortc import RTCSessionDescription
        from aiortc.sdp import candidate_from_sdp

        t = msg.get("t")
        sid = str(msg.get("sid") or "")
        from_id = str(msg.get("from") or "")
        if not sid or not from_id:
            return
        peer: _HostPeer | None = None
        try:
            if t == "rtc.offer":
                existing = self._peers.get(sid)
                if existing is not None and existing.peer_id != from_id:
                    log.warning("gpu host: ignoring offer for active sid %s from wrong peer %s", sid, from_id)
                    return
                if self.renderer is not None:
                    asyncio.ensure_future(asyncio.to_thread(self.renderer.warm_separator))
                old = self._peers.pop(sid, None)
                if old:
                    await old.close()
                while len(self._peers) >= MAX_PEERS:
                    oldest_sid = next(iter(self._peers))
                    await self._peers.pop(oldest_sid).close()
                peer = _HostPeer(self, from_id, sid)
                self._peers[sid] = peer
                await peer.pc.setRemoteDescription(
                    RTCSessionDescription(sdp=_lan_only_sdp(str(msg["sdp"]), self._local_addrs()), type="offer"))
                ans = await peer.pc.createAnswer()
                await peer.pc.setLocalDescription(ans)
                if self._peers.get(sid) is peer:
                    self.connect.send_rtc("rtc.answer", from_id, sid, sdp=peer.pc.localDescription.sdp)
            elif t == "rtc.ice":
                peer = self._peers.get(sid)
                if peer is None or peer.peer_id != from_id:
                    return
                cand = str(msg.get("candidate") or "")
                if not _is_host_candidate(cand, self._local_addrs()):
                    return
                if not cand:
                    await peer.pc.addIceCandidate(None)
                else:
                    sdp_cand = cand[len("candidate:"):] if cand.startswith("candidate:") else cand
                    ice = candidate_from_sdp(sdp_cand)
                    ice.sdpMid = msg.get("sdp_mid") or "0"
                    ice.sdpMLineIndex = int(msg.get("sdp_mline_index") or 0)
                    await peer.pc.addIceCandidate(ice)
            elif t == "rtc.close":
                peer = self._peers.get(sid)
                if peer and peer.peer_id == from_id:
                    self._peers.pop(sid, None)
                    await peer.close()
        except Exception as e:  # noqa: BLE001 - a malformed offer must not leave a half-built peer behind
            log.warning("gpu host: bad %s from %s (%s): %s", t, from_id, sid, e)
            if peer is not None and self._peers.get(sid) is peer:
                self._peers.pop(sid, None)
            if peer is not None:
                try:
                    await peer.close()
                except Exception:  # noqa: BLE001
                    pass

    def _local_addrs(self) -> list[str]:
        if self._local_v4 is None:
            self._local_v4 = _local_ipv4s()
        return self._local_v4
