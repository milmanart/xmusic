"""Discord activity «Слушает …» (Listening), like Spotify's: title, artist, cover, progress bar, a link button.

Discord needs an application ID for Rich Presence; its name is what Discord shows («Слушает <name>»). The app ships
one (``discord_app.json``); Settings can override it with your own.
"""
from __future__ import annotations

import asyncio
import json
import logging
import threading
import time
from pathlib import Path
from .i18n import _

log = logging.getLogger(__name__)


def _bundled_app() -> dict:
    try:
        return json.loads((Path(__file__).with_name("discord_app.json")).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


_APP = _bundled_app()
BUNDLED_APP_ID = str(_APP.get("id") or "")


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


def _field(text: str | None) -> str | None:
    """Discord wants 2-128 characters."""
    if not text:
        return None
    text = text.strip()[:128]
    return text if len(text) >= 2 else text + " "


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
        self._thread = threading.Thread(target=self._run, name="discord", daemon=True)

    def start(self) -> None:
        self._thread.start()

    def close(self) -> None:
        self._closed = True
        self._dirty.set()

    def _retry_in(self, seconds: float) -> None:
        """A daemon timer: a plain Timer would hold the process open on exit until it fires."""
        t = threading.Timer(seconds, self._dirty.set)
        t.daemon = True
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
            "large_image": t.to_dict().get("art") or None,
            "large_text": _field(t.album or t.title),
            "large_url": t.url,
            "small_image": _badge(badge, (self.settings.discord_client_id or "").strip() or BUNDLED_APP_ID),
            "small_text": badge_text,
            "buttons": [{"label": _("Слушать в YouTube Music"), "url": t.url}],
        }
        if want["playing"] and want["duration"]:
            elapsed = want["position"] + (time.time() - want["at"])
            start = int(time.time() - elapsed)
            p["start"] = start
            p["end"] = int(start + want["duration"])
        return {k: v for k, v in p.items() if v is not None}

    def _disconnect(self) -> None:
        if self._rpc is not None:
            try:
                self._rpc.clear()
                self._rpc.close()
            except Exception:  # noqa: BLE001
                pass
        self._rpc = None
        self._client_id = None
        self._shown = None

    def _run(self) -> None:
        asyncio.set_event_loop(asyncio.new_event_loop())
        from pypresence import Presence

        last = 0.0
        while not self._closed:
            self._dirty.wait(timeout=30.0)
            self._dirty.clear()
            if self._closed:
                break
            cid = (self.settings.discord_client_id or "").strip() or BUNDLED_APP_ID
            if not self.settings.discord_enabled:
                self._disconnect()
                self.status = "off"
                continue
            if not cid.isdigit():
                self._disconnect()
                self.status = "no-client-id"
                continue
            if self._rpc is None or self._client_id != cid:
                self._disconnect()
                try:
                    rpc = Presence(cid)
                    rpc.connect()
                    self._rpc, self._client_id = rpc, cid
                    self.status = "connected"
                    log.info("discord connected")
                except Exception as e:  # noqa: BLE001 - Discord not running: retry later
                    self.status = "discord-not-running"
                    log.debug("discord connect: %s", e)
                    self._rpc = None
                    if not self._closed:
                        time.sleep(1.0)
                        self._retry_in(15.0)
                    continue
            if self._want is None and self._shown is None:
                continue
            wait = MIN_INTERVAL - (time.monotonic() - last)
            if wait > 0:
                time.sleep(wait)  # coalesce bursts (seek drags, quick skips) into one update
            want = self._want
            try:
                if want is None:
                    if self._shown is None:
                        continue
                    self._rpc.clear()
                    shown = None
                else:
                    payload = self._payload(want)
                    self._rpc.update(**payload)
                    shown = (payload.get("details"), payload.get("state"))
                if shown != self._shown:
                    self._shown = shown
                    log.info("discord shows: %s", " — ".join(x for x in shown if x) if shown else "nothing")
                last = time.monotonic()
            except Exception as e:  # noqa: BLE001 - Discord closed: reconnect on the next change
                log.info("discord update failed: %s", e)
                self._rpc = None
                self._shown = None
                self.status = "discord-not-running"
                self._retry_in(5.0)
        self._disconnect()
