"""«Авто» audio quality: picks the stream by how fast the network actually delivers audio.

Every stream download reports its throughput; network errors and resumed downloads count as stalls and halve
the estimate. The next track then takes the best quality the connection can fetch well ahead of playback.
"""
from __future__ import annotations

import threading
import time

# Comfortable margins: the whole track is fetched into RAM, so the link must beat the bitrate by a wide margin
# for the start and seeks to be instant.
HIGH_BPS = 1_200_000  # ~4.5× the best (256 kbps) stream
NORMAL_BPS = 450_000  # ~3× the ~140 kbps stream
STALL_MEMORY_S = 600  # a stall keeps «Авто» careful for 10 minutes


class NetSpeed:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.bps: float | None = None  # smoothed bits per second
        self._last_stall = 0.0

    def record(self, nbytes: int, seconds: float) -> None:
        """A finished (or long enough) download: ``nbytes`` in ``seconds`` of wall time."""
        if seconds < 0.3 or nbytes < 64_000:
            return  # too short to say anything
        bps = nbytes * 8 / seconds
        with self._lock:
            self.bps = bps if self.bps is None else 0.6 * self.bps + 0.4 * bps

    def stall(self) -> None:
        with self._lock:
            self._last_stall = time.monotonic()
            if self.bps is not None:
                self.bps *= 0.5

    def pick(self) -> str:
        """«high» | «normal» | «low» for the next stream."""
        with self._lock:
            bps = self.bps
            recent_stall = self._last_stall and time.monotonic() - self._last_stall < STALL_MEMORY_S
        if bps is None:
            return "normal" if recent_stall else "high"
        if bps >= HIGH_BPS and not recent_stall:
            return "high"
        return "normal" if bps >= NORMAL_BPS else "low"


NET = NetSpeed()
