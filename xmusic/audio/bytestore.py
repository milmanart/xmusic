"""Sparse RAM byte store + 512 KiB HTTP Range fetcher + seekable file adapter for PyAV (docs/ARCHITECTURE.md §4.2).

Nothing ever touches the disk. Any seek triggers a priority Range fetch from the target byte offset so playback
and scrubbing resume in a fraction of a second.
"""
from __future__ import annotations

import logging
import os
import re
import threading
import time
import urllib.error
import urllib.request
from typing import Callable

log = logging.getLogger(__name__)

CHUNK_BYTES = 512 * 1024
PAGE_BYTES = 256 * 1024
_CONTENT_RANGE_RE = re.compile(r"bytes\s+(\d+)-(\d+)/(\d+|\*)")


class StreamChangedError(RuntimeError):
    """A refreshed stream URL returned a different format or container size and needs a decoder reopen."""

    def __init__(self, new_stream) -> None:
        super().__init__("stream changed")
        self.new_stream = new_stream


# -- interval helpers (shared with TrackAudio PCM ranges) -------------------------------------------------------------
def merge_interval(ranges: list[list[int]], a: int, b: int) -> None:
    """Merge half-open ``[a, b)`` into sorted disjoint ``ranges`` in place."""
    if a >= b:
        return
    i = 0
    while i < len(ranges) and ranges[i][1] < a:
        i += 1
    while i < len(ranges) and ranges[i][0] <= b:
        a = min(a, ranges[i][0])
        b = max(b, ranges[i][1])
        ranges.pop(i)
    ranges.insert(i, [a, b])


def has_interval(ranges: list[list[int]], a: int, b: int) -> bool:
    if a >= b:
        return True
    for r0, r1 in ranges:
        if r0 <= a and b <= r1:
            return True
        if r0 > a:
            break
    return False


def first_gap_in(ranges: list[list[int]], a: int, b: int) -> tuple[int, int]:
    cur = a
    for r0, r1 in ranges:
        if r1 <= cur:
            continue
        if r0 > cur:
            return cur, min(b, r0)
        cur = max(cur, r1)
        if cur >= b:
            return b, b
    return (cur, b) if cur < b else (b, b)


def run_end_at(ranges: list[list[int]], pos: int) -> int:
    for r0, r1 in ranges:
        if r0 <= pos < r1:
            return r1
        if r0 > pos:
            break
    return pos


# -- ByteStore --------------------------------------------------------------------------------------------------------
class StallError(TimeoutError):
    """The store delivered nothing for longer than the deadline while still being incomplete: the network stalled.

    This is *not* the end of the file: a decoder that treats it as EOF silently cuts the track and plays the rest as
    silence (a 20 s stall when the lid is closed, a captive portal), so it is raised instead of returning ``b""``.
    """


class ByteStore:
    """Thread-safe sparse RAM byte map backed by fixed pages."""

    def __init__(self, content_length: int = 0) -> None:
        self._cond = threading.Condition()
        self.content_length = max(0, int(content_length or 0))
        self._pages: dict[int, bytearray] = {}
        self._ranges: list[list[int]] = []
        self._priority: int | None = None
        self._eof = False
        self._closed = False
        self.error: str | None = None
        self.stream_changed_to = None

    @property
    def bytes_loaded(self) -> int:
        with self._cond:
            return sum(r1 - r0 for r0, r1 in self._ranges)

    @property
    def allocated_bytes(self) -> int:
        with self._cond:
            return len(self._pages) * PAGE_BYTES

    def will_exceed_pages(self, offset: int, length: int, max_bytes: int) -> bool:
        if offset < 0 or length <= 0:
            return False
        with self._cond:
            p0 = offset // PAGE_BYTES
            p1 = (offset + length - 1) // PAGE_BYTES
            new_pages = sum(1 for pidx in range(p0, p1 + 1) if pidx not in self._pages)
            return (len(self._pages) + new_pages) * PAGE_BYTES > max_bytes

    @property
    def ended(self) -> bool:
        """No more bytes will come: end of file reached, closed, or failed."""
        with self._cond:
            return self._eof or self._closed or self.error is not None

    def ranges(self) -> list[tuple[int, int]]:
        with self._cond:
            return [(a, b) for a, b in self._ranges]

    @property
    def complete(self) -> bool:
        with self._cond:
            return self._eof or (self.content_length > 0 and has_interval(self._ranges, 0, self.content_length))

    def set_content_length(self, length: int) -> None:
        with self._cond:
            if length > 0 and length != self.content_length:
                self.content_length = int(length)
                self._cond.notify_all()

    def mark_eof(self, end_offset: int | None = None) -> None:
        with self._cond:
            if end_offset is not None and end_offset > 0 and self.content_length == 0:
                self.content_length = int(end_offset)
            self._eof = True
            self._cond.notify_all()

    def set_error(self, message: str) -> None:
        with self._cond:
            self.error = message
            self._cond.notify_all()

    def set_stream_changed(self, new_stream) -> None:
        with self._cond:
            self.stream_changed_to = new_stream
            self.error = "stream_changed"
            self._cond.notify_all()

    def close(self) -> None:
        with self._cond:
            self._closed = True
            self._cond.notify_all()

    def clear(self) -> None:
        """The track is done with: free every page right away and wake anyone still waiting on it."""
        with self._cond:
            self._pages.clear()
            self._ranges.clear()
            self._priority = None
            self._closed = True
            self._cond.notify_all()

    def write(self, offset: int, data: bytes | bytearray | memoryview) -> None:
        if offset < 0 or not data:
            return
        mv = memoryview(data)
        with self._cond:
            pos = offset
            rem = len(mv)
            idx = 0
            while rem > 0:
                pidx = pos // PAGE_BYTES
                poff = pos % PAGE_BYTES
                n = min(rem, PAGE_BYTES - poff)
                page = self._pages.get(pidx)
                if page is None:
                    page = self._pages[pidx] = bytearray(PAGE_BYTES)
                page[poff : poff + n] = mv[idx : idx + n]
                pos += n
                idx += n
                rem -= n
            merge_interval(self._ranges, offset, offset + len(mv))
            self._cond.notify_all()

    def has(self, start: int, end: int) -> bool:
        with self._cond:
            return has_interval(self._ranges, max(0, start), end)

    def first_gap(self, start: int, end: int) -> tuple[int, int]:
        with self._cond:
            return first_gap_in(self._ranges, max(0, start), end)

    def request_priority(self, offset: int) -> None:
        with self._cond:
            if not self._eof and (self.content_length == 0 or offset < self.content_length):
                self._priority = max(0, int(offset))
                self._cond.notify_all()

    def take_priority(self) -> int | None:
        with self._cond:
            p, self._priority = self._priority, None
            return p

    def _read_contiguous_locked(self, offset: int, size: int) -> bytes:
        avail = run_end_at(self._ranges, offset) - offset
        if avail <= 0:
            return b""
        n = min(size, avail) if size >= 0 else avail
        out = bytearray(n)
        pos = offset
        done = 0
        while done < n:
            pidx = pos // PAGE_BYTES
            poff = pos % PAGE_BYTES
            take = min(n - done, PAGE_BYTES - poff)
            out[done : done + take] = self._pages[pidx][poff : poff + take]
            pos += take
            done += take
        return bytes(out)

    def read(self, offset: int, size: int) -> bytes:
        with self._cond:
            return self._read_contiguous_locked(max(0, offset), size)

    def wait_read(self, offset: int, size: int, timeout: float = 20.0, raise_on_stall: bool = False) -> bytes:
        """Read from ``offset``, requesting priority download if absent and blocking until bytes arrive or EOF.

        ``b""`` means end of file (complete, closed or failed). With ``raise_on_stall`` a deadline that passes while
        the store is still incomplete raises :class:`StallError` instead, so a seekable decoder fails the track rather
        than taking a network pause for the end of the file.
        """
        if offset < 0:
            offset = 0
        deadline = time.monotonic() + timeout
        with self._cond:
            while True:
                if self._closed or self.error:
                    return b""
                if self.content_length and offset >= self.content_length:
                    return b""
                data = self._read_contiguous_locked(offset, size)
                if data:
                    return data
                if self._eof or (self.content_length and has_interval(self._ranges, 0, self.content_length)):
                    return b""
                self._priority = offset
                self._cond.notify_all()
                left = deadline - time.monotonic()
                if left <= 0:
                    if raise_on_stall:
                        raise StallError(f"no data at byte {offset} for {timeout:g} s "
                                         f"({self.bytes_loaded} of {self.content_length} bytes)")
                    return b""
                self._cond.wait(min(left, 0.25))

    def wait_length(self, timeout: float = 15.0) -> int:
        deadline = time.monotonic() + timeout
        with self._cond:
            while self.content_length == 0 and not self._eof and not self._closed and not self.error:
                left = deadline - time.monotonic()
                if left <= 0:
                    break
                self._cond.wait(min(left, 0.2))
            return self.content_length


class ByteStoreFile:
    """Seekable read-only binary stream over ``ByteStore`` for ``av.open(..., mode='r')``."""

    def __init__(self, store: ByteStore, stall_timeout: float = 20.0) -> None:
        self._store = store
        self._pos = 0
        self._stall_timeout = stall_timeout

    def readable(self) -> bool:
        return True

    def writable(self) -> bool:
        return False

    def seekable(self) -> bool:
        return True

    def tell(self) -> int:
        return self._pos

    def read(self, size: int = -1) -> bytes:
        want = 65536 if size is None or size < 0 else int(size)
        if want == 0:
            return b""
        # A stalled download is neither the end of the track (that cut it and played the rest as silence) nor an error
        # (that skipped to the next track, and offline the whole queue went by): keep waiting, the player shows
        # buffering and goes on from here when the network is back. Stopping the decoder closes the store, which
        # ends the wait at once; a fetcher that gives up sets store.error, which ends it as well.
        stalled_since = None
        while True:
            try:
                data = self._store.wait_read(self._pos, want, timeout=self._stall_timeout, raise_on_stall=True)
                break
            except StallError:
                if stalled_since is None:
                    stalled_since = time.monotonic()
                    log.warning("download stalled at byte %d; waiting for the network", self._pos)
        if stalled_since is not None:
            log.info("download resumed after %.0f s", time.monotonic() - stalled_since)
        self._pos += len(data)
        return data

    def seek(self, offset: int, whence: int = os.SEEK_SET) -> int:
        if whence == os.SEEK_SET:
            self._pos = max(0, int(offset))
        elif whence == os.SEEK_CUR:
            self._pos = max(0, self._pos + int(offset))
        elif whence == os.SEEK_END:
            total = self._store.content_length or self._store.wait_length()
            self._pos = max(0, total + int(offset))
        return self._pos


class RangeFetcher:
    """Fills ``ByteStore`` in 512 KiB Range blocks, servicing priority seek requests immediately."""

    def __init__(
        self,
        store: ByteStore,
        url: str,
        headers: dict[str, str] | None = None,
        on_progress: Callable[[int, int], None] | None = None,
        chunk_bytes: int = CHUNK_BYTES,
        refresh_url: Callable[[], object] | None = None,
        format_id: str = "",
    ) -> None:
        self.store = store
        self.url = url
        self.headers = dict(headers or {})
        self.on_progress = on_progress
        self.chunk_bytes = chunk_bytes
        self.refresh_url = refresh_url
        self.format_id = str(format_id or "")
        self._exact_total: int | None = None
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, name="range-fetch", daemon=True)

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        self.store.close()

    def _next_range(self) -> tuple[int, int] | None:
        prio = self.store.take_priority()
        L = self.store.content_length
        if prio is not None and (L == 0 or prio < L):
            end = min(L, prio + self.chunk_bytes) if L > 0 else prio + self.chunk_bytes
            gap = self.store.first_gap(prio, end)
            if gap[0] < gap[1]:
                return gap[0], min(gap[1], gap[0] + self.chunk_bytes)
        if L > 0:
            g0, g1 = self.store.first_gap(0, L)
            if g0 < g1:
                return g0, min(g1, g0 + self.chunk_bytes)
            return None
        loaded = self.store.bytes_loaded
        return loaded, loaded + self.chunk_bytes

    def _run(self) -> None:
        from ..netspeed import NET

        attempts = 0
        refreshes = 0
        active_s = 0.0
        total_xfer = 0
        recorded = False
        try:
            while not self._stop.is_set() and not self.store.complete:
                nxt = self._next_range()
                if nxt is None:
                    self.store.mark_eof()
                    if total_xfer > 0:
                        NET.record(total_xfer, max(0.01, active_s))
                    recorded = True
                    return
                start, end_excl = nxt
                headers = {"Accept-Encoding": "identity", **self.headers, "Range": f"bytes={start}-{end_excl - 1}"}
                req = urllib.request.Request(self.url, headers=headers)
                req_t0 = time.monotonic()
                try:
                    with urllib.request.urlopen(req, timeout=20) as resp:
                        cr = resp.headers.get("Content-Range") or ""
                        m = _CONTENT_RANGE_RE.search(cr)
                        if m:
                            cr_start = int(m.group(1))
                            cr_end = int(m.group(2))
                            if cr_end < cr_start or not (cr_start <= start <= cr_end):
                                raise ValueError(f"bad Content-Range {cr!r} for byte {start}")
                            write_off = cr_start
                            if m.group(3) != "*":
                                cr_total = int(m.group(3))
                                if cr_total <= cr_end:
                                    raise ValueError(f"bad Content-Range total {cr!r}")
                                if self._exact_total is not None and cr_total != self._exact_total:
                                    raise ValueError(f"Content-Range total changed {self._exact_total} -> {cr_total}")
                                self._exact_total = cr_total
                                self.store.set_content_length(cr_total)
                        elif resp.status == 200:
                            write_off = 0
                            cl = resp.headers.get("Content-Length")
                            if cl and cl.isdigit():
                                cl_val = int(cl)
                                if self._exact_total is not None and cl_val != self._exact_total:
                                    raise ValueError(f"Content-Length total changed {self._exact_total} -> {cl_val}")
                                self._exact_total = cl_val
                                self.store.set_content_length(cl_val)
                        else:
                            write_off = start

                        read_bytes = 0
                        while not self._stop.is_set():
                            block = resp.read(1 << 16)
                            if not block:
                                break
                            self.store.write(write_off + read_bytes, block)
                            read_bytes += len(block)
                            total_xfer += len(block)
                            attempts = 0
                            if self.on_progress:
                                self.on_progress(self.store.bytes_loaded, self.store.content_length)
                        active_s += max(0.0, time.monotonic() - req_t0)
                        if resp.status == 200 or read_bytes == 0:
                            self.store.mark_eof(write_off + read_bytes)
                            if total_xfer > 0:
                                NET.record(total_xfer, max(0.01, active_s))
                            recorded = True
                            return
                except urllib.error.HTTPError as e:
                    active_s += max(0.0, time.monotonic() - req_t0)
                    if self._stop.is_set():
                        return
                    if e.code in (401, 403, 410) and self.refresh_url is not None and refreshes < 2:
                        refreshes += 1
                        new_stream = self.refresh_url()
                        if new_stream is not None and getattr(new_stream, "url", ""):
                            new_fmt = str(getattr(new_stream, "format_id", "") or "")
                            new_size = getattr(new_stream, "size", None)
                            same_fmt = not self.format_id or not new_fmt or new_fmt == self.format_id
                            same_size = not self._exact_total or not new_size or int(new_size) == self._exact_total
                            if same_fmt and same_size:
                                self.url = new_stream.url
                                self.headers = dict(getattr(new_stream, "headers", None) or {})
                                attempts = 0
                                continue
                            self.store.set_stream_changed(new_stream)
                            return
                    attempts += 1
                    NET.stall()
                    if attempts > 4:
                        self.store.set_error(f"сеть: {e}")
                        return
                    log.warning("range fetch %d-%d HTTP %s, retry %d", start, end_excl - 1, e.code, attempts)
                    if self._stop.wait(min(4.0, 0.4 * 2 ** attempts)):
                        return
                except (urllib.error.URLError, TimeoutError, ConnectionError, OSError, ValueError) as e:
                    active_s += max(0.0, time.monotonic() - req_t0)
                    if self._stop.is_set():
                        return
                    attempts += 1
                    NET.stall()
                    if attempts > 4:
                        self.store.set_error(f"сеть: {e}")
                        return
                    log.warning("range fetch %d-%d failed (%s), retry %d", start, end_excl - 1, e, attempts)
                    if self._stop.wait(min(4.0, 0.4 * 2 ** attempts)):
                        return
            if not recorded and not self._stop.is_set() and self.store.complete and total_xfer > 0:
                NET.record(total_xfer, max(0.01, active_s))
        except Exception as e:  # noqa: BLE001
            if not self._stop.is_set():
                self.store.set_error(str(e))
