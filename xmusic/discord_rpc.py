"""Discord activity «Слушает …» (Listening), like Spotify's: title, artist, cover, progress bar, a link button.

Discord needs an application ID for Rich Presence; its name is what Discord shows («Слушает <name>»). The app ships
one (``discord_app.json``); Settings can override it with your own.
"""
from __future__ import annotations

import asyncio
import glob
import json
import logging
import re
import sys
import threading
import time
from pathlib import Path
from urllib.parse import quote_plus
from .i18n import _

log = logging.getLogger(__name__)

_IPC_PIPE_RE = re.compile(r"discord-ipc-(\d+)$")


def _pick_ipc_path(paths: list[str], pipe=None) -> str | None:
    """Lowest-numbered matching Discord IPC pipe, without opening it.

    Phoenix exposes a single-use ``discord-ipc-0`` pipe: pypresence's discovery opens and closes every
    candidate to test it (and ``os.path.exists`` is false for named pipes on Windows), which consumes
    the only instance and leaves the real connection unable to open.
    """
    found = []
    for path in paths:
        match = _IPC_PIPE_RE.search(path)
        if match and (pipe is None or match.group(1) == str(pipe)):
            found.append((int(match.group(1)), path))
    return min(found)[1] if found else None


def _patch_pypresence_ipc() -> None:
    """Make pypresence look up Windows pipes by name only (classic Discord and Phoenix both work)."""
    if sys.platform != "win32":
        return
    import pypresence.baseclient as baseclient

    def get_ipc_path(pipe=None):
        return _pick_ipc_path(glob.glob(r"\\.\pipe\discord-ipc-*"), pipe)

    baseclient.get_ipc_path = get_ipc_path


def _close_rpc(rpc) -> None:
    try:
        rpc.close()
    except Exception:
        # pypresence sends a final frame before closing the loop. A failed
        # handshake or a dead pipe can prevent that cleanup on every retry.
        writer = getattr(rpc, "sock_writer", None)
        loop = getattr(rpc, "loop", None)
        if writer is not None:
            try:
                writer.close()
            except Exception:
                log.debug("Discord transport already closed", exc_info=True)
        if loop is not None and not loop.is_closed():
            loop.close()


def _bundled_app() -> dict:
    try:
        return json.loads((Path(__file__).with_name("discord_app.json")).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


_APP = _bundled_app()
BUNDLED_APP_ID = str(_APP.get("id") or "")


def effective_client_id(settings) -> str:
    """Validated decimal uint64 Discord application ID shared by RPC and PhoeCord filtering."""
    cid = (getattr(settings, "discord_client_id", "") or "").strip() or BUNDLED_APP_ID
    if not cid.isdigit():
        return ""
    value = int(cid)
    return cid if 1 <= value < (1 << 64) else ""


def _badge(key: str, app_id: str) -> str:
    """The badge as a CDN URL of the bundled app's art asset: Discord clients cache an app's asset keys, so a key
    alone may show nothing until Discord restarts; a URL always shows. Own apps (Settings) use the key."""
    asset = (_APP.get("assets") or {}).get(key)
    if asset and app_id == BUNDLED_APP_ID:
        if str(asset).startswith("https://"):
            return str(asset)
        return f"https://cdn.discordapp.com/app-assets/{app_id}/{asset}.png"
    return key

MIN_INTERVAL = 4.0  # Discord allows 5 activity updates per 20 s


_SAFE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{2,128}$")


def _field(text: str | None) -> str | None:
    """Discord wants 2-128 characters."""
    if not text:
        return None
    text = text.strip()[:128]
    return text if len(text) >= 2 else text + " "


def _artist_url(track) -> str | None:
    for raw_id in getattr(track, "artist_ids", None) or ():
        aid = str(raw_id or "").strip()
        if _SAFE_ID_RE.match(aid):
            return f"https://music.youtube.com/channel/{aid}"
    artists = getattr(track, "artists", None) or ()
    first = str(artists[0] or "").strip() if artists else ""
    if first:
        url = f"https://music.youtube.com/search?q={quote_plus(first)}"
        if len(url) <= 256:
            return url
    return None


def _album_url(track) -> str | None:
    aid = str(getattr(track, "album_id", None) or "").strip()
    if _SAFE_ID_RE.match(aid):
        if aid.startswith(("OLAK", "PL", "VL")):
            return f"https://music.youtube.com/playlist?list={aid}"
        return f"https://music.youtube.com/browse/{aid}"
    album = str(getattr(track, "album", None) or "").strip()
    if album:
        artists = getattr(track, "artists", None) or ()
        first = str(artists[0] or "").strip() if artists else ""
        query = f"{album} {first}".strip()
        url = f"https://music.youtube.com/search?q={quote_plus(query)}"
        if len(url) <= 256:
            return url
    return getattr(track, "url", None)


class DiscordPresence:
    def __init__(self, settings) -> None:
        self.settings = settings
        self._want: dict | None = None
        self._dirty = threading.Event()
        self._closed = False
        self._rpc = None
        self._client_id: str | None = None
        self.status = "off"
        self._shown: tuple | None = None
        self._last_payload: dict | None = None
        self._retry_timer: threading.Timer | None = None
        self._thread = threading.Thread(target=self._run, name="discord", daemon=True)

    def start(self) -> None:
        self._thread.start()

    def close(self) -> None:
        self._closed = True
        timer = self._retry_timer
        if timer is not None:
            timer.cancel()
        self._dirty.set()

    def _retry_in(self, seconds: float) -> None:
        """A daemon timer: a plain Timer would hold the process open on exit until it fires. Only one at a time."""
        old = self._retry_timer
        if old is not None:
            old.cancel()
        t = threading.Timer(seconds, self._dirty.set)
        t.daemon = True
        self._retry_timer = t
        t.start()

    def refresh(self) -> None:
        """Settings changed."""
        self._dirty.set()

    def show(self, track, playing: bool, position: float, duration: float | None, instrumental: bool) -> None:
        if track is None or not playing:
            self._want = None
        else:
            self._want = {"track": track, "playing": True, "position": position, "duration": duration,
                          "instrumental": instrumental, "at": time.time()}
        self._dirty.set()

    # ------------------------------------------------------------------------------------------------------------
    def _payload(self, want: dict) -> dict:
        from pypresence.types import ActivityType, StatusDisplayType

        t = want["track"]
        state = t.artist_line or None
        inst = want["instrumental"] and self.settings.discord_show_instrumental
        if inst:
            state = f"{state} · {_('Фокус')}" if state else _("Фокус")
        # The badge on the cover corner: art assets uploaded to the Discord application (tools/discord_assets).
        if inst:
            badge, badge_text = "focus", _("Режим фокуса · xMusic")
        else:
            badge, badge_text = "playing", _("Играет в xMusic")
        p = {
            "activity_type": ActivityType.LISTENING,
            "status_display_type": StatusDisplayType.STATE if state else StatusDisplayType.DETAILS,
            "details": _field(t.title),
            "details_url": t.url,
            "state": _field(state),
            "state_url": _artist_url(t) if state else None,
            "large_image": t.to_dict().get("art") or None,
            "large_text": _field(t.album or t.title),
            "large_url": _album_url(t),
            "small_image": _badge(badge, effective_client_id(self.settings) or BUNDLED_APP_ID),
            "small_text": badge_text,
            "buttons": [{"label": _("Слушать в YouTube Music"), "url": t.url}],
        }
        if want["playing"] and want["duration"]:
            # The wall-clock start is fixed when the state was sampled: recomputing it from time.time() on every
            # update made the progress bar jitter by a second and re-sent an identical activity every 30 s.
            start = int(want["at"] - want["position"])
            p["start"] = start
            p["end"] = int(start + want["duration"])
        return {k: v for k, v in p.items() if v is not None}

    def _disconnect(self, clear: bool = True) -> None:
        rpc, self._rpc = self._rpc, None
        self._client_id = None
        self._shown = None
        self._last_payload = None
        if rpc is not None:
            # close() must run even when the pipe is already dead and clear() raises
            if clear:
                try:
                    rpc.clear()
                except Exception:  # noqa: BLE001
                    pass
            _close_rpc(rpc)

    def _run(self) -> None:
        from pypresence import Presence

        _patch_pypresence_ipc()
        last = 0.0
        while not self._closed:
            self._dirty.wait(timeout=30.0)
            self._dirty.clear()
            if self._closed:
                break
            cid = effective_client_id(self.settings)
            if not self.settings.discord_enabled:
                self._disconnect()
                self.status = "off"
                continue
            if not cid:
                self._disconnect()
                self.status = "no-client-id"
                continue
            if self._rpc is None or self._client_id != cid:
                self._disconnect()
                rpc = None
                try:
                    rpc = Presence(cid)
                    # Presence.connect() replaces the loop created by Presence()
                    # and leaves the read of Phoenix's handshake reply unbounded.
                    rpc.loop.run_until_complete(asyncio.wait_for(rpc.handshake(), timeout=10))
                    self._rpc, self._client_id = rpc, cid
                    self.status = "connected"
                    log.info("discord connected")
                except Exception as e:  # noqa: BLE001 - Discord not running: retry later
                    self.status = "discord-not-running"
                    log.debug("discord connect: %s", e)
                    if rpc is not None:
                        _close_rpc(rpc)
                    self._rpc = None
                    if not self._closed:
                        self._retry_in(15.0)
                    continue
            if self._want is None and self._shown is None:
                continue
            wait = MIN_INTERVAL - (time.monotonic() - last)
            if wait > 0:
                time.sleep(wait)  # coalesce bursts (seek drags, quick skips) into one update
            if self._closed or not self.settings.discord_enabled or self._client_id != effective_client_id(self.settings):
                continue
            want = self._want
            try:
                if want is None:
                    if self._shown is None:
                        continue
                    self._rpc.clear()
                    self._last_payload = None
                    shown = None
                else:
                    payload = self._payload(want)
                    # The 30 s wake-up is only a connection keepalive: resend the identical payload at most once a
                    # minute, so a paused/steady track does not spam op: 3 or move the progress bar.
                    if payload == self._last_payload and self._shown is not None and time.monotonic() - last < 60:
                        continue
                    self._rpc.update(**payload)
                    self._last_payload = payload
                    shown = (payload.get("details"), payload.get("state"))
                if shown != self._shown:
                    self._shown = shown
                    log.info("discord shows: %s", " — ".join(x for x in shown if x) if shown else "nothing")
                last = time.monotonic()
            except Exception as e:  # noqa: BLE001 - Discord closed: reconnect on the next change
                log.info("discord update failed: %s", e)
                self._disconnect(clear=False)
                self.status = "discord-not-running"
                self._retry_in(5.0)
        self._disconnect(clear=False)
