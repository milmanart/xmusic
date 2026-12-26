"""Network → RAM (ByteStore) → PyAV (in-process FFmpeg) → PCM → RAM. Falls back to ffmpeg subprocess if PyAV is absent.

No temporary files anywhere on disk. Supports both WebM/Opus and MP4/AAC containers and instant RAM/Range seeks.
"""
from __future__ import annotations

import logging
import subprocess
import threading
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field

import numpy as np

from .bytestore import ByteStore, ByteStoreFile, RangeFetcher, StallError, StreamChangedError, first_gap_in
from .track_audio import SR, TrackAudio
from ..i18n import _

log = logging.getLogger(__name__)

_NO_WINDOW = 0x08000000  # CREATE_NO_WINDOW

try:
    import av as _av  # noqa: F401
except ImportError:
    _av = None


@dataclass
class StreamInfo:
    url: str
    headers: dict = field(default_factory=dict)
    duration: float | None = None
    codec: str | None = None
    bitrate: float | None = None
    size: int | None = None
    # YouTube opens the stream only after its ad slot (server-enforced); 0 when there is none.
    available_at: float = 0.0
    format_id: str = ""
    sample_rate: int = 0
    tier: str = ""  # the quality step it was picked for: high | normal | low
    best: "StreamInfo | None" = None  # the best format this track offers this account (for the quality popup)

    @property
    def premium(self) -> bool:
        return self.format_id in ("774", "141")

    def public(self) -> dict:
        """What the player bar and its quality popup show."""
        kbps = round(self.bitrate) if self.bitrate else None
        out = {"label": self.label, "itag": self.format_id, "premium": self.premium, "tier": self.tier,
               "codec": self.label.split(" ")[0], "kbps": kbps, "hz": self.sample_rate or None,
               "mbHour": round(self.bitrate * 3600 / 8 / 1000) if self.bitrate else None}
        if self.best is not None:
            out["best"] = {"label": self.best.label, "premium": self.best.premium, "same": self.best.format_id == self.format_id}
        return out

    @property
    def label(self) -> str:
        """«Opus 256», «AAC 128»: what the player badge shows."""
        codec = (self.codec or "").lower()
        name = "Opus" if codec.startswith("opus") else "AAC" if codec.startswith("mp4a") else (self.codec or "?")
        return f"{name} {round(self.bitrate)}" if self.bitrate else name


class StreamDecoder:
    """Fetches compressed audio chunks into ``ByteStore`` and decodes via PyAV (with ffmpeg subprocess fallback)."""

    def __init__(self, ta: TrackAudio, stream: StreamInfo, ffmpeg: str | None = None,
                 store: ByteStore | None = None, refresh_url=None) -> None:
        self.ta = ta
        self.stream = stream
        self.ffmpeg = ffmpeg
        self._store = store
        self.refresh_url = refresh_url
        self._fetcher: RangeFetcher | None = None
        self._stop = threading.Event()
        self._proc: subprocess.Popen | None = None
        self._seek_lock = threading.Lock()
        self._pending_seek: int | None = None
        self._thread = threading.Thread(target=self._run, name=f"decode-{ta.track.video_id}", daemon=True)

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._fetcher is not None:
            self._fetcher.stop()
        if self._store is not None:
            self._store.close()
        proc = self._proc
        if proc and proc.poll() is None:
            try:
                proc.kill()
            except OSError:
                pass

    @property
    def stopped(self) -> bool:
        return self._stop.is_set()

    def seek(self, frame: int) -> None:
        """Ask the active PyAV decoder to jump to ``frame`` immediately."""
        with self._seek_lock:
            self._pending_seek = max(0, int(frame))
        if self._store is not None:
            L = self._store.content_length
            total = self.ta.track.duration or self.stream.duration or 0.0
            if L > 0 and total > 0:
                approx_byte = int(max(0.0, min(1.0, (frame / SR) / total)) * L)
                self._store.request_priority(approx_byte)

    def _take_seek(self) -> int | None:
        with self._seek_lock:
            s, self._pending_seek = self._pending_seek, None
            return s

    # ------------------------------------------------------------------------------------------------------------
    def _wait_ad(self) -> bool:
        wait = self.stream.available_at - time.time()
        if wait > 0:
            self.ta.state = "ad"
            self.ta.ad_until = self.stream.available_at
            if self._stop.wait(wait + 0.3):
                return False
        self.ta.state = "loading"
        return True

    def _run(self) -> None:
        if not self._wait_ad():
            return
        if _av is not None:
            reopens = 0
            while not self._stop.is_set():
                try:
                    self._run_pyav()
                    return
                except StreamChangedError as sc:
                    if self._stop.is_set() or reopens >= 2:
                        if not self._stop.is_set() and not self.ta.error:
                            self.ta.fail(_("сеть: поток устарел"))
                        return
                    reopens += 1
                    log.info("stream changed for %s, reopening at frame %d", self.ta.track.video_id, self.ta.decoded)
                    if self._fetcher is not None:
                        self._fetcher.stop()
                        self._fetcher = None
                    if self._store is not None:
                        self._store.close()
                        self._store = None
                    self.stream = sc.new_stream
                    self.ta.stream = sc.new_stream
                    if self.ta.decoded > 0:
                        with self._seek_lock:
                            self._pending_seek = self.ta.decoded
                    continue
                except StallError as e:
                    # The download went quiet (lid closed, captive portal): fail the track instead of "finishing" it with
                    # silence where the audio stops, and do not re-download everything through the ffmpeg fallback.
                    log.warning("decode %s stalled: %s", self.ta.track.video_id, e)
                    if not self._stop.is_set() and not self.ta.error:
                        self.ta.fail(_("сеть: {e}", e=e))
                    return
                except Exception as e:  # noqa: BLE001 - fall back to ffmpeg subprocess on live stream failures
                    if self._stop.is_set() or self.ta.error or self.ta.decoded > 0 or not self.ffmpeg or self._store is None:
                        if not self._stop.is_set() and not self.ta.error:
                            self.ta.fail(f"decode: {e}")
                        return
                    log.warning("PyAV failed for %s (%s), falling back to ffmpeg", self.ta.track.video_id, e)
                    if self._fetcher is not None:
                        self._fetcher.stop()
                        self._fetcher = None
                    break
        self._run_ffmpeg()

    def _run_pyav(self) -> None:
        import av

        ta = self.ta
        store = self._store
        if store is None:
            store = ByteStore(self.stream.size or 0)
            self._store = store
            ta.bytes_total = store.content_length

            def on_prog(loaded: int, total: int) -> None:
                ta.bytes_loaded = loaded
                if total > 0:
                    ta.bytes_total = total

            self._fetcher = RangeFetcher(
                store, self.stream.url, self.stream.headers, on_progress=on_prog,
                refresh_url=self.refresh_url, format_id=self.stream.format_id,
            )
            self._fetcher.start()
        else:
            ta.bytes_total = store.content_length
            ta.bytes_loaded = store.bytes_loaded
        ta._byte_store_ref = store

        ta.on_seek = self.seek
        bio = ByteStoreFile(store)
        try:
            container = av.open(bio, mode="r")
        except Exception:
            if store.stream_changed_to is not None:
                raise StreamChangedError(store.stream_changed_to)
            if store.error:
                ta.fail(store.error)
                return
            raise

        with container:
            streams = [s for s in container.streams if s.type == "audio"]
            if not streams:
                raise RuntimeError("no audio stream in container")
            stream = streams[0]
            if not ta.track.duration and stream.duration and stream.time_base:
                ta.track.duration = float(stream.duration * stream.time_base)
            tb = float(stream.time_base) if stream.time_base else (1.0 / SR)

            resampler = av.AudioResampler(format="s16", layout="stereo", rate=SR)
            cursor: int | None = None
            stop_at: int | None = None
            saw_seek = False
            backfill_tries = 0
            demux = iter(container.demux(stream))

            def apply_seek(target_frame: int, limit_frame: int | None = None) -> None:
                nonlocal resampler, cursor, stop_at, demux
                pts = int(round((target_frame / SR) / tb))
                if stream.start_time is not None and pts < stream.start_time:
                    pts = stream.start_time
                container.seek(max(0, pts), stream=stream, backward=True)
                resampler = av.AudioResampler(format="s16", layout="stereo", rate=SR)
                cursor = None
                stop_at = limit_frame
                demux = iter(container.demux(stream))

            while not self._stop.is_set():
                if store.stream_changed_to is not None:
                    raise StreamChangedError(store.stream_changed_to)
                if store.error:
                    ta.fail(store.error)
                    return

                pending = self._take_seek()
                if pending is not None and not ta.has_pcm(pending, pending + 1):
                    saw_seek = True
                    apply_seek(pending)
                    continue

                try:
                    pkt = next(demux)
                except StopIteration:
                    if not store.complete and not store.ended:
                        # PyAV saw the end of the demuxer only because a read returned nothing: the track is not over.
                        raise StallError(
                            f"demux ended at {store.bytes_loaded} of {store.content_length} bytes") from None
                    # Flush remaining resampled frames
                    for out_fr in resampler.resample(None):
                        arr = out_fr.to_ndarray().reshape(-1, 2)
                        if len(arr):
                            if cursor is None:
                                base_pts = int(out_fr.pts) if out_fr.pts is not None else 0
                                cursor = max(0, base_pts)
                            ta.write_pcm(cursor, arr)
                            cursor += len(arr)
                    pending2 = self._take_seek()
                    if pending2 is not None and not ta.has_pcm(pending2, pending2 + 1):
                        saw_seek = True
                        apply_seek(pending2)
                        continue
                    # Backfill earlier un-decoded regions created by mid-track seeks
                    if saw_seek and backfill_tries < 4 and ta.decoded > 0:
                        g0, g1 = first_gap_in(ta._pcm_ranges, 0, ta.decoded)
                        if g0 < g1 and g1 - g0 > SR // 2:
                            backfill_tries += 1
                            apply_seek(max(0, g0 - 2048), limit_frame=g1)
                            continue
                    break

                if store.stream_changed_to is not None:
                    raise StreamChangedError(store.stream_changed_to)
                if store.error:
                    ta.fail(store.error)
                    return
                if pkt.dts is None and pkt.pts is None:
                    continue

                for frame in pkt.decode():
                    if self._stop.is_set():
                        return
                    for out_fr in resampler.resample(frame):
                        arr = out_fr.to_ndarray().reshape(-1, 2)
                        if not len(arr):
                            continue
                        if cursor is None:
                            if out_fr.pts is not None:
                                cursor = max(0, int(out_fr.pts))
                            elif frame.pts is not None:
                                cursor = max(0, int(round(float(frame.pts * tb) * SR)))
                            else:
                                cursor = 0
                        if stop_at is not None and cursor >= stop_at:
                            # Finished closing this backfill gap
                            break
                        ta.write_pcm(cursor, arr)
                        cursor += len(arr)
                    else:
                        continue
                    # Broke out because stop_at reached
                    g0, g1 = first_gap_in(ta._pcm_ranges, 0, ta.decoded)
                    if g0 < g1 and g1 - g0 > SR // 2 and backfill_tries < 4:
                        backfill_tries += 1
                        apply_seek(max(0, g0 - 2048), limit_frame=g1)
                        break
                    else:
                        if self._stop.is_set():
                            return
                        ta.bytes_loaded = store.bytes_loaded
                        ta.finish()
                        log.info("decoded %s (PyAV): %.1f s, %.1f MB compressed",
                                 ta.track.video_id, ta.decoded / SR, ta.bytes_loaded / 1e6)
                        return

        if self._stop.is_set() or ta.error:
            return
        if store.stream_changed_to is not None:
            raise StreamChangedError(store.stream_changed_to)
        if store.error:
            ta.fail(store.error)
            return
        ta.bytes_loaded = store.bytes_loaded
        if ta.decoded == 0:
            raise RuntimeError("PyAV decoded 0 frames")
        ta.finish()
        log.info("decoded %s (PyAV): %.1f s, %.1f MB compressed", ta.track.video_id, ta.decoded / SR,
                 ta.bytes_loaded / 1e6)

    # ------------------------------------------------------------------------------------------------------------
    def _run_ffmpeg(self) -> None:
        ta = self.ta
        if not self.ffmpeg:
            ta.fail(_("ffmpeg не найден"))
            return
        ta.bytes_total = self.stream.size or 0
        cmd = [
            self.ffmpeg, "-hide_banner", "-loglevel", "error",
            "-i", "pipe:0", "-vn", "-ac", "2",
            "-af", f"aresample={SR}:filter_size=64:phase_shift=12:cutoff=0.97",
            "-f", "s16le", "-acodec", "pcm_s16le", "pipe:1",
        ]
        try:
            self._proc = subprocess.Popen(
                cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                creationflags=_NO_WINDOW, bufsize=0,
            )
        except OSError as e:
            ta.fail(_("ffmpeg не запустился: {e}", e=e))
            return
        proc = self._proc
        errors: list[bytes] = []
        feeder = threading.Thread(target=self._feed, args=(proc,), daemon=True)
        drain = threading.Thread(target=lambda: errors.append(proc.stderr.read()), daemon=True)
        feeder.start()
        drain.start()
        rest = b""
        try:
            while not self._stop.is_set():
                block = proc.stdout.read(1 << 16)
                if not block:
                    break
                block = rest + block
                usable = len(block) - (len(block) % 4)
                rest = block[usable:]
                if usable:
                    ta.append(np.frombuffer(block[:usable], dtype=np.int16).reshape(-1, 2))
        finally:
            code = proc.wait()
            feeder.join(timeout=2)
            drain.join(timeout=2)
        if self._stop.is_set() or ta.error:
            return
        if code != 0 and ta.decoded == 0:
            msg = b"".join(e for e in errors if e).decode("utf-8", "replace").strip()
            ta.fail(f"ffmpeg: {msg or code}")
            return
        ta.finish()
        log.info("decoded %s (ffmpeg): %.1f s, %.1f MB compressed", ta.track.video_id, ta.decoded / SR,
                 ta.bytes_loaded / 1e6)

    def _feed(self, proc: subprocess.Popen) -> None:
        """Stream the bytes into ffmpeg, resuming with a Range request after a network error."""
        from ..netspeed import NET

        offset = 0
        attempts = 0
        refreshes = 0
        active_s = 0.0
        try:
            while not self._stop.is_set():
                headers = {"Accept-Encoding": "identity", **(self.stream.headers or {})}
                headers["Range"] = f"bytes={offset}-"
                req = urllib.request.Request(self.stream.url, headers=headers)
                req_t0 = time.monotonic()
                try:
                    with urllib.request.urlopen(req, timeout=20) as resp:
                        if not self.ta.bytes_total:
                            length = resp.headers.get("Content-Length")
                            if length and length.isdigit():
                                self.ta.bytes_total = int(length) + offset
                        while not self._stop.is_set():
                            block = resp.read(1 << 16)
                            if not block:
                                active_s += max(0.0, time.monotonic() - req_t0)
                                NET.record(offset, max(0.01, active_s))
                                return
                            proc.stdin.write(block)
                            offset += len(block)
                            self.ta.bytes_loaded = offset
                            attempts = 0
                        active_s += max(0.0, time.monotonic() - req_t0)
                except urllib.error.HTTPError as e:
                    active_s += max(0.0, time.monotonic() - req_t0)
                    if self._stop.is_set():
                        return
                    if e.code in (401, 403, 410) and self.refresh_url is not None and refreshes < 2:
                        refreshes += 1
                        new_stream = self.refresh_url()
                        if new_stream is not None and getattr(new_stream, "url", ""):
                            self.stream = new_stream
                            self.ta.stream = new_stream
                            attempts = 0
                            continue
                    attempts += 1
                    NET.stall()
                    if attempts > 4:
                        self.ta.fail(_("сеть: {e}", e=e))
                        return
                    log.warning("stream %s HTTP %s, retry %d from byte %d", self.ta.track.video_id, e.code, attempts, offset)
                    time.sleep(min(4.0, 0.5 * 2 ** attempts))
                except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as e:
                    active_s += max(0.0, time.monotonic() - req_t0)
                    if isinstance(e, BrokenPipeError) or self._stop.is_set():
                        return
                    attempts += 1
                    NET.stall()
                    if attempts > 4:
                        self.ta.fail(_("сеть: {e}", e=e))
                        return
                    log.warning("stream %s: %s, retry %d from byte %d", self.ta.track.video_id, e, attempts, offset)
                    time.sleep(min(4.0, 0.5 * 2 ** attempts))
        finally:
            try:
                proc.stdin.close()
            except OSError:
                pass
