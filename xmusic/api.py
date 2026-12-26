"""The JS bridge (``window.pywebview.api``). Every public method here is callable from the UI; everything else is
kept in underscore attributes so pywebview does not expose it."""
from __future__ import annotations

import logging
import threading
import time
import webbrowser
from typing import Callable

from .settings import PRESETS
from .track import Track
from .i18n import _
from . import __version__

log = logging.getLogger(__name__)

SAFE_LINK_PREFIXES = (
    "https://music.youtube.com/", "https://www.youtube.com/", "https://discord.com/developers/",
    "https://myaccount.google.com/",
)


def _err(e: Exception) -> dict:
    text = str(e).strip().splitlines()[0] if str(e).strip() else type(e).__name__
    return {"error": text[:240]}


class Api:
    def __init__(self, app) -> None:
        self._app = app

    # -- state ----------------------------------------------------------------------------------------------------
    def state(self) -> dict:
        from .app import system_dark

        st = self._app.player.state()
        st["discord"] = self._app.presence.status
        st["discordFilter"] = self._app.phoecord.snapshot()
        st["signedIn"] = self._app.provider.signed_in
        st["audioQuality"] = self._app.settings.audio_quality
        st["premium"] = self._app.provider.premium
        sys_dark = system_dark()
        if getattr(self, "_last_sys_dark", None) != sys_dark:
            self._last_sys_dark = sys_dark
            if self._app.settings.theme == "system":
                self._app._apply_window_theme()
        st["systemDark"] = sys_dark
        return st

    def queue(self) -> dict:
        return self._app.player.queue_state()

    def offline(self):
        return self._app.downloads.snapshot()

    def offline_folder(self):
        import webview
        picked = self._app.window.create_file_dialog(webview.FileDialog.FOLDER)
        if picked:
            self._app.downloads.configure(folder=picked[0])
        return bool(picked)

    def offline_smart(self, enabled):
        self._app.downloads.configure(smart=enabled)

    def offline_limit(self, max_bytes):
        """Storage limit for smart downloads (manual saves are never evicted)."""
        try:
            value = int(max_bytes)
        except (TypeError, ValueError):
            return self._app.downloads.snapshot()
        self._app.downloads.configure(max_bytes=value)
        return self._app.downloads.snapshot()

    def offline_save(self, rows, group="", title=""):
        return self._call(self._app.downloads.save, [Track.from_dict(t) for t in rows], group, title,
                          session_sensitive=False)

    def offline_remove(self, vid):
        return self._call(self._app.downloads.remove, vid, session_sensitive=False)

    # -- browsing -------------------------------------------------------------------------------------------------
    def _call(self, fn: Callable, *args, session_sensitive: bool = True):
        try:
            return fn(*args)
        except Exception as e:  # noqa: BLE001 - every error becomes a message in the UI
            log.warning("%s failed: %s", getattr(fn, "__name__", fn), e)
            text = str(e).lower()
            # A dead session shows up as 401 from YouTube.
            if session_sensitive and self._app.provider.signed_in and ("401" in text or "unauthorized" in text):
                self._app.on_session_failure()
            return _err(e)

    def home(self, filter_params: str = "", continuation: str = "", guest: bool = False):
        return self._call(self._app.provider.home, str(filter_params or "")[:2048], str(continuation or "")[:4096],
                          bool(guest), session_sensitive=not guest)

    def home_filter_ranking(self, filters: list | None = None):
        if not isinstance(filters, list) or not filters:
            return {}
        try:
            from .personalization import rank_home_filters
            import uuid

            probs = self._app.personalization.score_now(focus_mode=bool(self._app.player.inst_on))
            return {
                "filters": rank_home_filters(filters, probs),
                "rankSessionId": f"pc_home_{uuid.uuid4().hex[:12]}",
            }
        except Exception:  # noqa: BLE001 - ranking failure must never break Home
            log.debug("home filter ranking failed", exc_info=True)
            return {}

    def home_chip_impressions(self, session_id: str = "", items: list | None = None):
        if not session_id or not isinstance(items, list):
            return {"ok": False}
        added = self._app.choice_tracker.record_visible_impressions(str(session_id)[:80], items[:40])
        return {"ok": True, "added": added}

    def personalization_erase(self):
        return self._app.erase_personalization()

    def explore(self, view: str = ""):
        return self._call(self._app.provider.explore, view if view in ("releases", "charts", "moods") else "",
                          session_sensitive=False)

    def mood_playlists(self, params: str):
        return self._call(self._app.provider.mood_playlists, str(params or "")[:2048], session_sensitive=False)

    def search(self, query: str):
        query = (query or "").strip()
        if not query:
            return {"songs": [], "albums": [], "playlists": []}
        return self._call(self._app.provider.search, query[:200])

    def library(self, category: str = "", order: str = "", continuation: str = ""):
        categories = ("playlists", "songs", "albums", "artists", "profiles", "podcasts", "uploads")
        orders = ("a_to_z", "z_to_a", "recently_added")
        return self._call(self._app.provider.library, category if category in categories else "",
                          order if order in orders else "", str(continuation or "")[:4096])

    def liked(self):
        return self._call(self._app.provider.liked)

    def playlist(self, playlist_id: str):
        return self._call(self._app.provider.playlist, str(playlist_id))

    def album(self, browse_id: str):
        return self._call(self._app.provider.album, str(browse_id))

    def artist(self, channel_id: str = "", name: str = ""):
        """An artist page by channel id, or by name for tracks that carry no id (queued by older builds)."""
        prov = self._app.provider

        def work():
            cid = str(channel_id or "")
            if not cid and name:
                cid = prov.find_artist(str(name)[:200]) or ""
            if not cid:
                raise RuntimeError(_("исполнитель не найден"))
            return prov.artist(cid)

        return self._call(work)

    def track_media(self, video_id: str):
        return self._call(self._app.provider.track_media, str(video_id))

    def track_captions(self, video_id: str, clip_id: str = "", language: str = ""):
        return self._call(self._app.provider.track_captions, str(video_id), str(clip_id), str(language)[:8])

    def track_subtitles(self, video_id: str, clip_id: str = "", lyrics_id: str = ""):
        return self._call(self._app.provider.track_subtitles, str(video_id), str(clip_id or ""), str(lyrics_id or ""))

    def clip_url(self, video_id: str):
        return self._call(self._app.provider.clip_url, str(video_id))

    def copy_text(self, text: str):
        from .clipboard import copy_text

        return {"ok": copy_text(str(text or "")[:2000])}

    # -- playback -------------------------------------------------------------------------------------------------
    def play(self, tracks: list, index: int = 0, context: str | None = None, meta: dict | None = None):
        items = [Track.from_dict(t) for t in (tracks or []) if isinstance(t, dict) and t.get("videoId")]
        if not items:
            return {"error": _("нет треков")}
        sel_meta = meta if isinstance(meta, dict) else None
        if len(items) == 1 and context != "downloads":
            self._app.player.play_track(items[0], selection_meta=sel_meta)
        else:
            self._app.player.play_list(items, int(index or 0), context, selection_meta=sel_meta)
        return {"ok": True}

    def warm(self, video_id: str):
        """The pointer rests on a track: get its stream address ready so the click starts at once."""
        vid = str(video_id or "")
        if vid and len(vid) <= 20:
            self._app.provider.warm(vid)

    def play_next(self, track: dict):
        self._app.player.play_next(Track.from_dict(track))
        return {"ok": True}

    def enqueue(self, track: dict):
        self._app.player.enqueue(Track.from_dict(track))
        return {"ok": True}

    def toggle_play(self):
        self._app.player.toggle_play()

    def next(self):
        self._app.player.next()

    def prev(self):
        self._app.player.prev()

    def seek(self, seconds: float):
        self._app.player.seek(float(seconds))

    def jump(self, index: int):
        self._app.player.jump(int(index))

    def remove(self, index: int):
        self._app.player.remove(int(index))

    def set_volume(self, value: float, commit: bool = False):
        self._app.player.set_volume(float(value), bool(commit))

    def set_instrumental(self, on: bool):
        self._app.player.set_instrumental(bool(on))

    def set_repeat(self, mode: str):
        self._app.player.set_repeat(str(mode or "off"))
        return {"ok": True, "repeat": self._app.player.repeat}

    def set_shuffle(self, on: bool):
        self._app.player.set_shuffle(bool(on))
        return {"ok": True, "shuffle": self._app.player.shuffle}

    def toggle_instrumental(self):
        self._app.player.toggle_instrumental()
        return self._app.player.inst_on

    def like(self, video_id: str, on: bool):
        return self._call(self._app.player.like, str(video_id), bool(on))

    # -- settings -------------------------------------------------------------------------------------------------
    def settings(self) -> dict:
        from .app import system_dark

        s = self._app.settings.public()
        s["systemDark"] = system_dark(max_age=0)
        s["presets"] = {k: _(v["title"]) for k, v in PRESETS.items()}
        s["version"] = __version__
        from .audio.eq import LABELS, MAX_DB, PRESETS as EQ

        s["eq"] = {"presets": {k: {"title": _(t), "gains": list(g)} for k, (t, g) in EQ.items()},
                   "labels": [_(x) for x in LABELS], "max": MAX_DB}
        s["hotkeyFailed"] = list(self._app.hotkeys.failed)
        s["signedIn"] = self._app.provider.signed_in
        s["devices"] = self._app.output_devices()
        return s

    def set_audio_quality(self, value: str) -> dict:
        """From the player's quality popup: unlike the setting itself, it switches the current track too."""
        value = str(value or "")
        if value not in ("auto", "high", "low"):
            return {"error": "bad quality"}
        if self._app.player._is_remote():
            self._app.connect.send_cmd_async("set_quality", {"quality": value})
            return {"ok": True, "audio_quality": value, "premium": self._app.provider.premium}
        if self._app.settings.audio_quality != value:
            self._app.settings.update({"audio_quality": value})
            self._app.player.requality(now=True)
        return {"ok": True, "audio_quality": value, "premium": self._app.provider.premium}

    def save_settings(self, values: dict) -> dict:
        changed = self._app.settings.update(values or {})
        self._app.on_settings_changed(changed)
        return self.settings()

    def retry_discord_filter(self) -> dict:
        self._app.phoecord.retry()
        return self._app.phoecord.snapshot()

    def account(self):
        prov = self._app.provider
        base = {"signedIn": prov.signed_in}
        if not prov.signed_in:
            return base
        info = self._call(prov.account_info)
        if isinstance(info, dict) and "error" not in info:
            base.update({"name": info.get("name") or "", "photo": info.get("photo") or ""})
        return base

    # sign-in: Google's own page in a sealed window
    def login(self):
        self._app.open_login()
        return {"ok": True}

    def login_state(self):
        return {"open": self._app.login_open, "signedIn": self._app.provider.signed_in}

    def logout(self):
        self._app.sign_out()
        return {"ok": True}

    # -- xMusic Connect -------------------------------------------------------------------------------------------
    def connect_status(self):
        return self._app.connect.status()

    def connect_pair_enter(self, code: str):
        return self._call(self._app.connect.pair_with_code, str(code or ""))

    def connect_google(self):
        return self._app.connect_google_start()

    def connect_delete_account(self):
        return self._app.connect_google_start("delete")

    def connect_google_state(self):
        return self._app.connect_google_state()

    def connect_google_cancel(self):
        self._app.connect_google_cancel()
        return {"ok": True}

    def yt_sync_qr(self):
        return self._call(self._app.create_yt_sync_qr)

    def yt_sync_qr_state(self):
        return self._app.yt_sync_qr_state()

    def yt_sync_qr_cancel(self):
        self._app.cancel_yt_sync_qr()
        return {"ok": True}

    def connect_pair_create(self):
        return self._call(self._app.connect.create_pair_code)

    def connect_pair_confirm(self, req_id: str, approve: bool):
        return self._call(self._app.connect.respond_pair_confirm, str(req_id or ""), bool(approve))

    def connect_history(self, limit: int = 50):
        return self._call(self._app.connect.get_history, int(limit))

    def connect_transfer(self, device_id: str = "", play: bool = True):
        target = str(device_id or "") or (self._app.connect.device_id or "")
        if not target:
            return {"error": _("Устройство не выбрано")}
        return self._call(self._app.connect.transfer, target, bool(play))

    def connect_revoke(self, device_id: str):
        return self._call(self._app.connect.revoke_device, str(device_id or ""))

    def connect_sign_out(self):
        return self._call(self._app.connect.sign_out)

    # updates (like XCoder: a button in the sidebar when a new version waits)
    def update_state(self):
        return self._app.updater.public()

    def update_check(self):
        return self._app.updater.check()

    def update_focus(self):
        self._app.updater.on_focus()
        return {"ok": True}

    def update_install(self):
        self._app.updater.install(self._app.quit_for_update)
        return self._app.updater.public()

    def open_link(self, url: str):
        url = str(url or "")
        if url.startswith(SAFE_LINK_PREFIXES):
            threading.Thread(target=webbrowser.open, args=(url,), daemon=True).start()
        return {"ok": True}

    def i18n(self):
        from .i18n import EN, LANG, system_language

        return {"lang": LANG, "system": system_language(), "en": EN if LANG == "en" else {}}

    def restart(self):
        """Start xMusic again from the same moment (a new language applies at start)."""
        threading.Thread(target=self._app.restart, name="restart", daemon=True).start()
        return {"ok": True}

    def ping(self):
        return time.time()

    def log_js(self, message: str):
        """UI errors and milestones land in the app log (%LOCALAPPDATA%\\xMusic\\xmusic.log)."""
        log.info("ui: %s", str(message)[:500])
