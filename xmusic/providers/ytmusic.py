"""YTMusicProvider: library, search, radio through ``ytmusicapi``; stream URLs through ``yt-dlp`` (never downloads).

Sign-in is the user's own YouTube session, made on Google's own page in a sealed window (see ``app.open_login``)
and kept DPAPI-encrypted. YouTube Music accepts nothing else: OAuth tokens of third-party clients get HTTP 400.
Nothing is sent anywhere except to Google/YouTube.
"""
from __future__ import annotations

import http.cookiejar
import logging
import queue
import re
import threading
import time

from ..audio.decoder import StreamInfo
from ..netspeed import NET
from ..track import Track, big_thumb, dedupe_tracks
from ..i18n import _
from .resolver import HIGH_AUDIO_ITAGS, StreamResolver

log = logging.getLogger(__name__)

ORIGIN = "https://music.youtube.com"


class _YdlLog:
    def debug(self, msg):  # noqa: D401, ANN001
        pass

    def info(self, msg):  # noqa: ANN001
        pass

    def warning(self, msg):  # noqa: ANN001
        log.debug("yt-dlp: %s", msg)

    def error(self, msg):  # noqa: ANN001
        log.warning("yt-dlp: %s", msg)


# Audio quality, like YouTube Music's own setting. YouTube itags: 774 = Opus ~256 kbps and 141 = AAC 256 kbps
# (only when YouTube offers them), 251 = Opus ~130-160, 140 = AAC 128, 250/249 = Opus ~70/~50, 139 = AAC 48.
FORMATS = {
    "high": "/".join((*HIGH_AUDIO_ITAGS, "bestaudio")),  # the best YouTube gives this account
    "normal": "251/140/bestaudio",  # used by «Авто» on a middling connection
    "low": "250/249/139/worstaudio",  # «Экономия»
}
PREMIUM_ITAGS = HIGH_AUDIO_ITAGS[:2]
# An official YouTube Music song (ATV): a Premium account always gets 774/141 for it, any other account never.
# Covers and plain uploads (UGC) carry no 256 kbps formats even for Premium, so they cannot answer «no».
PROBE_VIDEO = "rrTMQweIUzs"


def cookie_header(cookies: list[dict]) -> str:
    return "; ".join(f"{c['name']}={c['value']}" for c in cookies if c.get("name"))


def premium_offered(formats: list[dict] | None) -> bool:
    """YouTube lists the 256 kbps formats only for a Premium account."""
    return any(str(f.get("format_id")) in PREMIUM_ITAGS for f in formats or [])


def format_for(quality: str) -> str:
    """«auto» follows the measured connection speed (see ``netspeed``)."""
    if quality not in FORMATS:
        quality = NET.pick()
    return FORMATS[quality]


def pick_format(formats: list[dict], spec: str) -> dict | None:
    """Apply a «774/141/251/bestaudio» preference to already extracted formats (audio only)."""
    audio = [f for f in formats or [] if f.get("url") and f.get("vcodec") in (None, "none") and f.get("acodec") not in (None, "none")]
    by_id = {str(f.get("format_id")): f for f in audio}
    for want in spec.split("/"):
        if want in by_id:
            return by_id[want]
        if want in ("bestaudio", "worstaudio") and audio:
            ranked = sorted(audio, key=lambda f: f.get("abr") or 0)
            return ranked[-1] if want == "bestaudio" else ranked[0]
    return None


INFO_TTL_S = 20 * 60  # stream URLs live for hours; formats are re-fetched after 20 minutes anyway
MAXIMUM_FALLBACK_TTL_S = 30  # allow a short-lived authenticated failure to recover


class YTMusicProvider:
    def __init__(self, cookies: list[dict] | None = None) -> None:
        self._lock = threading.Lock()
        self._cookies: list[dict] = []
        self.api = None
        self.public_api = None
        self._lyrics_api = None
        self._lyrics_lock = threading.Lock()
        self.account: dict | None = None
        self.premium: bool | None = None  # True once any stream offers 774/141; False only from probe_premium()
        # yt-dlp: a few long-lived instances (reusing one saves its warm-up), extracted infos cached per video,
        # and in-flight extractions shared, so a hover pre-fetch and the click that follows cost one request.
        self._pool: "queue.Queue" = queue.Queue()
        self._pool_gen = 0
        self._infos: dict[tuple[str, bool], tuple[float, dict]] = {}
        self._inflight: dict[tuple[str, bool], threading.Event] = {}
        self._info_lock = threading.Lock()
        self._warming = threading.Semaphore(1)
        self._resolver = StreamResolver()
        self._configure(cookies)

    def close(self) -> None:
        self._resolver.close()

    # -- auth -----------------------------------------------------------------------------------------------------
    @property
    def signed_in(self) -> bool:
        return bool(self._cookies)

    def set_cookies(self, cookies: list[dict] | None) -> None:
        self._configure(cookies)

    def _configure(self, cookies: list[dict] | None) -> None:
        from ytmusicapi import YTMusic

        with self._lock:
            cookies = list(cookies or [])
            if cookies and not any(c["name"] == "__Secure-3PAPISID" for c in cookies):
                cookies = []
            self._cookies = cookies
            self.account = None
            self.premium = None
            self._pool_gen += 1  # instances carry the old cookies: build new ones
            self._pool = queue.Queue()
            with self._info_lock:
                self._infos.clear()
            auth = {
                "cookie": cookie_header(cookies),
                "authorization": "SAPISIDHASH 0_0",  # recomputed by ytmusicapi on every request
                "x-goog-authuser": "0",
                "origin": ORIGIN,
                "user-agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                              "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
            } if cookies else None
            # YouTube Music metadata is requested in English regardless of the UI language: xMusic translates its own
            # interface, while YouTube's Russian localization renames artists (Ado → «Адо») and makes ytmusicapi parse
            # the likes row in watch-playlist subtitles («Отметок "Нравится": 77 тыс.») as a second artist. English
            # returns the original artist/track titles; filtering the likes row in Track.from_ytm remains a safety net.
            # It also fixes filtered search: the Russian shelf names «Треки»/«Исполнители» don't match ytmusicapi's
            # «песня»/«художник», so songs/artists filters came back empty.
            if self.public_api is None:
                self.public_api = YTMusic(language="en")
                self._lyrics_api = YTMusic(language="en")
            self.api = YTMusic(language="en", auth=auth) if auth else self.public_api
            self.search_api = self.api

    def account_info(self) -> dict | None:
        if not self.signed_in:
            return None
        if self.account is None:
            info = self.api.get_account_info()
            self.account = {"name": info.get("accountName"), "photo": info.get("accountPhotoUrl")}
        return self.account

    # -- browsing -------------------------------------------------------------------------------------------------
    @staticmethod
    def _tracks(items) -> list[Track]:
        out = []
        for it in items or []:
            t = Track.from_ytm(it)
            if t is not None:
                out.append(t)
        return out

    def search(self, query: str) -> dict:
        from concurrent.futures import ThreadPoolExecutor

        def _fetch_songs():
            return self._tracks(self.search_api.search(query, filter="songs", limit=30))

        def _fetch_videos():
            return self._tracks(self.search_api.search(query, filter="videos", limit=24))

        def _fetch_artists():
            return [_card(a, "artist") for a in (self.api.search(query, filter="artists", limit=12) or [])
                    if isinstance(a, dict) and a.get("browseId")]

        def _fetch_albums():
            return [_card(a, "album") for a in (self.api.search(query, filter="albums", limit=12) or [])
                    if isinstance(a, dict)]

        def _fetch_playlists():
            return [_card(p, "playlist") for p in (self.api.search(query, filter="playlists", limit=12) or [])
                    if isinstance(p, dict)]

        def _safe(label: str, fn):
            try:
                return fn()
            except Exception as e:  # noqa: BLE001 - partial search results are still useful
                log.warning("search %s: %s", label, e)
                return []

        with ThreadPoolExecutor(max_workers=5) as pool:
            f_songs = pool.submit(_fetch_songs)
            f_videos = pool.submit(_safe, "videos", _fetch_videos)
            f_artists = pool.submit(_safe, "artists", _fetch_artists)
            f_albums = pool.submit(_safe, "albums", _fetch_albums)
            f_playlists = pool.submit(_safe, "playlists", _fetch_playlists)
            songs = f_songs.result()
            seen = {t.video_id for t in songs}
            videos = [t for t in f_videos.result() if t.video_id not in seen]
            artists = [a for a in f_artists.result() if a.get("title") and a.get("id")]
            albums = f_albums.result()
            playlists = f_playlists.result()

        return {
            "songs": [t.to_dict() for t in songs],
            "videos": [t.to_dict() for t in videos[:12]],
            "artists": artists,
            "albums": albums,
            "playlists": playlists,
        }

    def home(self, filter_params: str = "", continuation: str = "", guest: bool = False) -> dict:
        from ytmusicapi.continuations import get_continuation_string
        from ytmusicapi.navigation import SINGLE_COLUMN_TAB, SECTION, nav

        api = self.public_api if guest else self.api
        body = {"browseId": "FEmusic_home"}
        if filter_params:
            body["params"] = filter_params
        if continuation:
            response = api._send_request("browse", body, get_continuation_string(continuation))
            section = nav(response, ["continuationContents", "sectionListContinuation"], True) or next(
                (action["appendContinuationItemsAction"] for action in response.get("onResponseReceivedActions", [])
                 if "appendContinuationItemsAction" in action), {})
        else:
            response = api._send_request("browse", body)
            section = nav(response, SINGLE_COLUMN_TAB + SECTION, True) or {}

        rows = section.get("contents") or section.get("continuationItems") or []
        sections = _home_sections(rows)
        if not continuation and not sections:
            raise RuntimeError(_("Рекомендации ещё загружаются"))
        next_page = nav(section, ["continuations", 0, "nextContinuationData", "continuation"], True)
        if not next_page and rows:
            next_page = nav(rows[-1], ["continuationItemRenderer", "continuationEndpoint", "continuationCommand", "token"], True)
        filters = _home_filters(section.get("header")) if not continuation else []
        return {"sections": sections, "filters": filters, "next": next_page if next_page != continuation else None}

    def explore(self, view: str = "") -> dict:
        endpoints = {"": "FEmusic_explore", "releases": "FEmusic_new_releases_albums",
                     "charts": "FEmusic_charts", "moods": "FEmusic_moods_and_genres"}
        endpoint = endpoints[view]
        api = self.api if self.signed_in else self.public_api
        rows = _browse_rows(api, endpoint)
        if not rows and api is not self.public_api:
            rows = _browse_rows(self.public_api, endpoint)
        sections = _home_sections(rows)
        if not sections and view != "moods":
            raise RuntimeError(_("Рекомендации ещё загружаются"))
        groups = _mood_groups(rows)
        return {"sections": sections, "groups": groups}

    def mood_playlists(self, params: str) -> list[dict]:
        from ytmusicapi.navigation import SINGLE_COLUMN_TAB, SECTION, nav

        response = self.public_api._send_request("browse", {"browseId": "FEmusic_moods_and_genres_category", "params": params})
        rows = nav(response, SINGLE_COLUMN_TAB + SECTION + ["contents"], True) or []
        seen = set()
        mood_shelves = []
        for shelf in _home_sections(rows):
            items = []
            for card in shelf["items"]:
                if card["kind"] == "playlist" and card["id"] not in seen:
                    seen.add(card["id"])
                    items.append(card)
            if items:
                mood_shelves.append({"title": shelf["title"], "items": items})
        return mood_shelves

    def library(self, category: str = "", order: str = "", continuation: str = "") -> dict:
        if not self.signed_in:
            return {"signedIn": False, "items": []}
        from ytmusicapi.mixins._utils import prepare_order_params

        # The mixed shelf arrives in the account's activity order.
        endpoints = {
            "": "FEmusic_library_landing", "playlists": "FEmusic_liked_playlists",
            "songs": "FEmusic_liked_videos", "albums": "FEmusic_liked_albums",
            "artists": "FEmusic_library_corpus_artists", "podcasts": "FEmusic_library_non_music_audio_list",
            "uploads": "FEmusic_library_privately_owned_tracks",
        }
        source = "FEmusic_library_landing" if category == "profiles" else endpoints[category]
        body = {"browseId": source}
        if order:
            body["params"] = prepare_order_params(order)
        if continuation:
            from ytmusicapi.continuations import get_continuation_string
            response = self.api._send_request("browse", body, get_continuation_string(continuation))
        else:
            response = self.api._send_request("browse", body)
        rows, token = _catalog_page(response)
        items = [item for shelf in _home_sections(rows) for item in shelf["items"]]
        if category == "profiles":
            items = [item for item in items if item["kind"] == "profile"]
        if category == "uploads":
            items = [{**item, "kind": "upload", "id": item["videoId"]} for item in items if item.get("videoId")]
        return {"signedIn": True, "items": items, "next": token if token != continuation else None}

    def playlist(self, playlist_id: str) -> dict:
        if playlist_id.startswith("RD"):
            mix = self.api.get_watch_playlist(playlistId=playlist_id, limit=100)
            return {"id": playlist_id, "kind": "playlist", "title": "", "subtitle": "", "art": "",
                    "tracks": [track.to_dict() for track in dedupe_tracks(self._tracks(mix.get("tracks")))]}
        data = self.api.get_playlist(playlist_id, limit=None)
        return {
            "id": playlist_id,
            "kind": "playlist",
            "title": data.get("title") or "",
            "subtitle": (data.get("author") or {}).get("name") if isinstance(data.get("author"), dict) else "",
            "art": big_thumb(((data.get("thumbnails") or [{}])[-1]).get("url")),
            "tracks": [t.to_dict() for t in self._tracks(data.get("tracks"))],
        }

    def album(self, browse_id: str) -> dict:
        data = self.api.get_album(browse_id)
        art = big_thumb(((data.get("thumbnails") or [{}])[-1]).get("url"))
        tracks = []
        for t in self._tracks(data.get("tracks")):
            t.thumbnail = t.thumbnail or art
            t.album = t.album or data.get("title")
            tracks.append(t.to_dict())
        artists = ", ".join(a.get("name", "") for a in (data.get("artists") or []) if isinstance(a, dict))
        return {"id": browse_id, "kind": "album", "title": data.get("title") or "",
                "subtitle": " · ".join(x for x in (artists, str(data.get("year") or "")) if x),
                "art": art, "tracks": tracks}

    def find_artist(self, name: str) -> str | None:
        """The channel id of an artist known only by name (tracks queued by older builds carry no ids)."""
        want = name.strip().casefold()
        found = self.search_api.search(name, filter="artists", limit=5) or []
        exact = [a for a in found if str(a.get("artist") or "").strip().casefold() == want and a.get("browseId")]
        best = (exact or [a for a in found if a.get("browseId")] or [None])[0]
        return best.get("browseId") if best else None

    def artist(self, channel_id: str) -> dict:
        data = self.api.get_artist(channel_id)
        songs = data.get("songs") or {}
        tracks = []
        for t in self._tracks(songs.get("results")):
            if not t.artists:
                t.artists, t.artist_ids = [data.get("name") or ""], [channel_id]
            tracks.append(t.to_dict())

        def cards(key: str, kind: str) -> list[dict]:
            out = []
            for it in (data.get(key) or {}).get("results") or []:
                if isinstance(it, dict) and it.get("browseId"):
                    card = _card(it, kind)
                    if kind == "artist":
                        card["subtitle"] = it.get("subscribers") or ""
                    elif not card["subtitle"]:
                        card["subtitle"] = " · ".join(str(x) for x in (it.get("type"), it.get("year")) if x)
                    out.append(card)
            return out

        monthly_listeners = (data.get("monthlyListeners") or "").removesuffix(" слушателей в месяц")
        subscribers = data.get("subscribers")
        listeners = monthly_listeners or subscribers or ""
        thumbs = data.get("thumbnails") or []
        return {
            "id": channel_id, "kind": "artist", "title": data.get("name") or "",
            "subtitle": listeners, "description": (data.get("description") or "")[:600],
            "monthlyListeners": monthly_listeners or None, "subscribers": subscribers,
            "art": big_thumb((thumbs[-1] if thumbs else {}).get("url"), 544),
            "allSongs": (songs.get("browseId") or "").removeprefix("VL") or None,
            "tracks": tracks, "albums": cards("albums", "album"), "singles": cards("singles", "album"),
            "related": cards("related", "artist"),
        }

    def liked(self) -> dict:
        data = self.playlist("LM")
        data["title"] = "Понравившиеся"
        return data

    def track_info(self, video_id: str) -> dict:
        """Fresh title/artists/album for a track (English metadata), e.g. to repair a queue saved by an older build."""
        if not re.fullmatch(r"[A-Za-z0-9_-]{11}", video_id):
            return {}
        watch = self.api.get_watch_playlist(videoId=video_id, limit=1)
        item = next((entry for entry in watch.get("tracks") or [] if entry.get("videoId") == video_id), None)
        track = Track.from_ytm(item) if item else None
        return track.to_dict() if track else {}

    def track_media(self, video_id: str) -> dict:
        if not re.fullmatch(r"[A-Za-z0-9_-]{11}", video_id):
            return {}
        watch = self.api.get_watch_playlist(videoId=video_id, limit=1)
        items = watch.get("tracks") or []
        item = next((entry for entry in items if entry.get("videoId") == video_id), {})
        video_types = {"MUSIC_VIDEO_TYPE_OMV", "MUSIC_VIDEO_TYPE_UGC"}
        clip = item if item.get("videoType") in video_types else item.get("counterpart") or {}
        clip_id = clip.get("videoId") or ""
        # Older watch responses can omit the type on an explicitly paired clip.
        clip_type = clip.get("videoType")
        if (clip_type and clip_type not in video_types) or not re.fullmatch(r"[A-Za-z0-9_-]{11}", clip_id):
            clip_id = ""
        return {"clipId": clip_id, "year": item.get("year"), "lyricsId": watch.get("lyrics")}

    def track_subtitles(self, video_id: str, clip_id: str, lyrics_id: str) -> dict:
        if re.fullmatch(r"MPLY[A-Za-z0-9_-]{1,220}", lyrics_id):
            with self._lyrics_lock:
                try:
                    lyrics = self._lyrics_api.get_lyrics(lyrics_id, timestamps=True)
                except Exception as e:  # The web endpoint can still supply the plain official text.
                    log.debug("Timed song lyrics unavailable: %s", type(e).__name__)
                    lyrics = None
            if not lyrics or not lyrics.get("lyrics"):
                lyrics = self.api.get_lyrics(lyrics_id)
            if lyrics and lyrics.get("lyrics"):
                source = lyrics.get("source")
                if not lyrics.get("hasTimestamps"):
                    return {"kind": "lyrics", "text": lyrics["lyrics"], "source": source, "cues": []}
                lines = [line for line in lyrics["lyrics"] if line.text.strip()]
                cues = [{"startMs": line.start_time, "endMs": line.end_time, "text": line.text}
                        for line in lines if isinstance(line.start_time, int) and isinstance(line.end_time, int)
                        and 0 <= line.start_time < line.end_time]
                if lines:
                    return {"kind": "lyrics", "source": source, "text": "\n".join(line.text for line in lines),
                            "cues": sorted(cues, key=lambda cue: cue["startMs"]) if len(cues) == len(lines) else []}
        captions = self.track_captions(video_id, clip_id, "")
        return {"kind": "captions", **captions} if captions["cues"] else {"kind": "unavailable"}

    def track_captions(self, video_id: str, clip_id: str, language: str) -> dict:
        for ident in dict.fromkeys((video_id, clip_id)):
            if re.fullmatch(r"[A-Za-z0-9_-]{11}", ident):
                cues = self._resolver.captions(ident, language)
                if cues:
                    return {"cues": cues}
        return {"cues": []}

    def clip_url(self, video_id: str) -> dict:
        if not re.fullmatch(r"[A-Za-z0-9_-]{11}", video_id):
            return {}
        return {"url": self._resolver.video_url(video_id, cookies=self._cookies)}

    def radio(self, video_id: str, limit: int = 25) -> list[Track]:
        data = self.api.get_watch_playlist(videoId=video_id, limit=limit, radio=True)
        return dedupe_tracks(self._tracks(data.get("tracks")), exclude_ids=(video_id,))

    def rate(self, video_id: str, like: bool) -> None:
        if not self.signed_in:
            raise RuntimeError(_("войдите в аккаунт, чтобы ставить лайки"))
        self.api.rate_song(video_id, "LIKE" if like else "INDIFFERENT")

    # -- streams --------------------------------------------------------------------------------------------------
    def _ydl_opts(self, fast: bool) -> dict:
        opts = {
            "quiet": True, "no_warnings": True, "noplaylist": True, "noprogress": True,
            "cachedir": False,  # nothing on disk
            "format": "bestaudio/best",
            "logger": _YdlLog(),
        }
        if fast and self._cookies:
            # A signed-in session: the YouTube Music client straight away, without the watch page and the client
            # config (about 2 s instead of 5); falls back to yt-dlp's defaults if YouTube refuses.
            opts["extractor_args"] = {"youtube": {"player_client": ["web_music"], "player_skip": ["webpage", "configs"]}}
        return opts

    def _new_ydl(self, fast: bool):
        from yt_dlp import YoutubeDL

        ydl = YoutubeDL(self._ydl_opts(fast))
        for c in self._cookies:
            ydl.cookiejar.set_cookie(_to_cookie(c))
        return ydl

    def _extract(self, video_id: str, *, prefer_maximum: bool = False) -> dict:
        try:
            want_prem = bool(self._cookies) and (prefer_maximum or self.premium is not False)
            return self._resolver.extract(video_id, cookies=self._cookies, want_premium=want_prem,
                                          prefer_maximum=prefer_maximum)
        except Exception as e:  # noqa: BLE001 - fall back to yt-dlp (Path C)
            log.info("direct resolve of %s failed (%s), falling back to yt-dlp", video_id, e)
        gen = self._pool_gen
        pool = self._pool
        try:
            ydl = pool.get_nowait()
        except queue.Empty:
            ydl = self._new_ydl(fast=True)
        url = f"{ORIGIN}/watch?v={video_id}"
        try:
            try:
                return ydl.extract_info(url, download=False)
            except Exception as e:  # noqa: BLE001 - the short path failed: yt-dlp's full defaults once
                log.info("fast resolve of %s failed (%s), trying the full path", video_id, e)
                return self._new_ydl(fast=False).extract_info(url, download=False)
        finally:
            if gen == self._pool_gen and pool.qsize() < 3:
                pool.put(ydl)

    def _info(self, video_id: str, *, prefer_maximum: bool = False, force: bool = False) -> dict:
        """Cache formats separately for the scan that checks every eligible profile for maximum quality."""
        key = (video_id, prefer_maximum)
        while True:
            with self._info_lock:
                hit = None if force else self._infos.get(key)
                if hit and time.monotonic() < hit[0]:
                    return hit[1]
                ev = self._inflight.get(key)
                if ev is None:
                    ev = self._inflight[key] = threading.Event()
                    cookies = self._cookies
                    break
            ev.wait(30)  # someone else is extracting it: take their result
        try:
            t0 = time.perf_counter()
            info = self._extract(video_id, prefer_maximum=prefer_maximum)
            ttl = INFO_TTL_S
            if prefer_maximum and cookies and not premium_offered(info.get("formats")):
                ttl = MAXIMUM_FALLBACK_TTL_S
            with self._info_lock:
                if len(self._infos) > 40:
                    for stale_key, _ in sorted(self._infos.items(), key=lambda kv: kv[1][0])[:10]:
                        self._infos.pop(stale_key, None)
                if self._cookies is cookies:
                    self._infos[key] = (time.monotonic() + ttl, info)
            log.info("extracted %s in %.1f s", video_id, time.perf_counter() - t0)
            return info
        finally:
            with self._info_lock:
                self._inflight.pop(key, None)
            ev.set()

    def probe_premium(self) -> bool | None:
        """Ask once with a song that always has the 256 kbps formats for Premium; None when signed out."""
        cookies = self._cookies
        if not cookies:
            return None
        offered = premium_offered(self._info(PROBE_VIDEO, prefer_maximum=True).get("formats"))
        if self._cookies is cookies:  # not signed out or into another account meanwhile
            self.premium = offered
        return offered

    def warm(self, video_id: str) -> None:
        """Hover pre-fetch: get the stream address ready before the click (one at a time, never blocks)."""
        with self._info_lock:
            key = (video_id, False)
            hit = self._infos.get(key)
            if (hit and time.monotonic() < hit[0]) or key in self._inflight:
                return
        if not self._warming.acquire(blocking=False):
            return

        def work() -> None:
            try:
                self._info(video_id)
            except Exception as e:  # noqa: BLE001 - the click will try again and report
                log.info("warm %s: %s", video_id, e)
            finally:
                self._warming.release()

        threading.Thread(target=work, name="warm", daemon=True).start()

    def resolve(self, video_id: str, quality: str = "auto", *, force: bool = False) -> StreamInfo:
        t0 = time.perf_counter()
        tier = quality if quality in FORMATS else NET.pick()
        info = self._info(video_id, prefer_maximum=tier == "high", force=force)
        spec = FORMATS[tier]
        f = pick_format(info.get("formats"), spec)
        if f is None:
            raise RuntimeError(_("YouTube не отдал аудиопоток"))
        best = pick_format(info.get("formats"), FORMATS["high"]) or f
        if self._cookies and premium_offered(info.get("formats")):
            self.premium = True  # «no» from one track proves nothing: see PROBE_VIDEO
        log.info("resolved %s in %.1f s (%s → %s): itag %s %s %s kbps", video_id, time.perf_counter() - t0, quality,
                 spec.split("/")[0], f.get("format_id"), f.get("acodec"), f.get("abr"))
        return StreamInfo(
            url=f["url"],
            headers=dict(f.get("http_headers") or info.get("http_headers") or {}),
            duration=info.get("duration"),
            codec=f.get("acodec"),
            bitrate=f.get("abr"),
            size=f.get("filesize") or f.get("filesize_approx"),
            available_at=float(f.get("available_at") or info.get("available_at") or 0),
            format_id=str(f.get("format_id") or ""),
            sample_rate=int(f.get("asr") or 0),
            tier=tier,
            best=StreamInfo(url="", codec=best.get("acodec"), bitrate=best.get("abr"),
                            format_id=str(best.get("format_id") or "")),
        )


def _catalog_page(response: dict) -> tuple[list[dict], str | None]:
    from ytmusicapi.navigation import SINGLE_COLUMN_TAB, SECTION, nav

    section = nav(response, SINGLE_COLUMN_TAB + SECTION, True) or {}
    if not section:
        section = next(iter((response.get("continuationContents") or {}).values()), {}) or next(
            (action["appendContinuationItemsAction"] for key in ("onResponseReceivedActions", "onResponseReceivedCommands")
             for action in response.get(key, []) if "appendContinuationItemsAction" in action), {})
    rows = section.get("contents") or section.get("items") or section.get("continuationItems") or []
    token = _continuation(section, rows)
    if rows and next(iter(rows[0]), "") in ("musicTwoRowItemRenderer", "musicResponsiveListItemRenderer"):
        rows = [{"musicShelfRenderer": {"contents": rows}}]
    return rows, token


def _continuation(section: dict, rows: list[dict]) -> str | None:
    from ytmusicapi.navigation import nav

    token = nav(section, ["continuations", 0, "nextContinuationData", "continuation"], True)
    for row in reversed(rows):
        token = token or nav(row, ["continuationItemRenderer", "continuationEndpoint", "continuationCommand", "token"], True)
        name, entry = next(iter(row.items()), ("", {}))
        if not token and name in ("itemSectionRenderer", "musicShelfRenderer", "gridRenderer"):
            token = _continuation(entry, entry.get("contents") or entry.get("items") or [])
        if token:
            return token
    return token


def _browse_rows(api, endpoint: str) -> list[dict]:
    return _catalog_page(api._send_request("browse", {"browseId": endpoint}))[0]


def _nav_topics(entries: list[dict]) -> list[dict]:
    """Genre/mood chips (`musicNavigationButtonRenderer`) -> [{title, params}] for the moods category endpoint."""
    from ytmusicapi.navigation import nav

    topics = []
    seen = set()
    for item in entries:
        button = item.get("musicNavigationButtonRenderer") or {}
        endpoint = nav(button, ["clickCommand", "browseEndpoint"], True) or {}
        label = nav(button, ["buttonText", "runs", 0, "text"], True)
        params = endpoint.get("params")
        if (label and params and params not in seen
                and endpoint.get("browseId") == "FEmusic_moods_and_genres_category"):
            seen.add(params)
            topics.append({"title": label, "params": params})
    return topics


def _mood_groups(rows: list[dict]) -> list[dict]:
    groups = []
    for row in rows:
        shelf = row.get("gridRenderer") or row.get("musicCarouselShelfRenderer") or {}
        title = _shelf_title(shelf)
        topics = _nav_topics(shelf.get("items") or shelf.get("contents") or [])
        if topics:
            groups.append({"title": title, "topics": topics})
    return groups


def _shelf_title(shelf: dict) -> str:
    from ytmusicapi.navigation import nav

    header = shelf.get("header") or {}
    title = shelf.get("title") or next(iter(header.values()), {}).get("title") or {}
    return "".join(run.get("text", "") for run in title.get("runs", [])) or title.get("simpleText", "")


def _home_sections(rows: list[dict]) -> list[dict]:
    from ytmusicapi.navigation import nav
    from ytmusicapi.parsers.browsing import parse_mixed_content

    sections = []
    for row in rows:
        name, shelf = next(iter(row.items()), ("", None))
        if not isinstance(shelf, dict):
            continue
        if name == "itemSectionRenderer":
            sections.extend(_home_sections(shelf.get("contents") or []))
            continue
        entries = shelf.get("contents") or shelf.get("items") or []
        # Home's "Рекомендуемые жанры" / "Recommended genres" shelf is a row of navigation buttons, not cards.
        topics = _nav_topics(entries)
        items = []
        seen = set()
        for entry in entries:
            renderer = entry.get("musicTwoRowItemRenderer") or entry.get("musicResponsiveListItemRenderer") or {}
            try:
                parsed = parse_mixed_content([{name: {"contents": [entry]}}])
                raw = (parsed[0]["contents"] or [None])[0]
            except (IndexError, KeyError, TypeError, ValueError):
                raw = None
            endpoint = renderer.get("navigationEndpoint") or nav(renderer, ["title", "runs", 0, "navigationEndpoint"], True) or {}
            browse = endpoint.get("browseEndpoint") or {}
            info = nav(browse, ["browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig"], True) or {}
            page_type = info.get("pageType")
            browse_id = browse.get("browseId", "")
            if not raw and browse_id:
                raw = {"browseId": browse_id,
                       "title": nav(renderer, ["flexColumns", 0, "musicResponsiveListItemFlexColumnRenderer", "text", "runs", 0, "text"], True),
                       "thumbnails": nav(renderer, ["thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails"], True)}
            if not isinstance(raw, dict):
                continue
            if raw.get("videoId"):
                track = Track.from_ytm(raw)
                if not track:
                    continue
                thumb = (raw.get("thumbnails") or [{}])[-1]
                wide = (thumb.get("width") or 0) > (thumb.get("height") or 0) * 1.3
                card = {"kind": "song", **track.to_dict(), "wide": wide}
            else:
                browse_id = raw.get("browseId") or browse_id
                kind = ("profile" if page_type == "MUSIC_PAGE_TYPE_USER_CHANNEL" else
                        "podcast" if page_type == "MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE" or browse_id.startswith("MPSP") else
                        "album" if browse_id.startswith("MPRE") else "artist" if browse_id.startswith("UC") else "playlist")
                card = _card({**raw, "browseId": browse_id}, kind)
            key = (card["kind"], card.get("videoId") or card.get("id"))
            if not card.get("title") or not key[1] or key in seen:
                continue
            seen.add(key)
            items.append(card)
        if items or topics:
            compact = bool(items) and all("musicResponsiveListItemRenderer" in entry for entry in entries
                                          if "continuationItemRenderer" not in entry
                                          and "musicNavigationButtonRenderer" not in entry)
            section = {"title": _shelf_title(shelf), "items": items, "compact": compact}
            if topics:
                section["topics"] = topics
            sections.append(section)
    return sections


def _home_filters(header: dict | None) -> list[dict]:
    from ytmusicapi.navigation import nav

    def chips(node):
        if isinstance(node, dict):
            for name, value in node.items():
                if name == "chipCloudChipRenderer":
                    yield value
                else:
                    yield from chips(value)
        elif isinstance(node, list):
            for value in node:
                yield from chips(value)

    filters = {}
    for chip in chips(header):
        endpoint = nav(chip, ["navigationEndpoint", "browseEndpoint"], True) or {}
        params = endpoint.get("params")
        title = nav(chip, ["text", "runs", 0, "text"], True)
        if endpoint.get("browseId") == "FEmusic_home" and params and title:
            filters.setdefault(params, {"title": title, "params": params})
    return list(filters.values())


def _card(item: dict, kind: str) -> dict:
    thumbs = item.get("thumbnails") or []
    if kind == "artist":
        ident = item.get("browseId")
        sub = item.get("subscribers") or ""
    elif kind == "album":
        ident = item.get("browseId")
        sub = ", ".join(a.get("name", "") for a in (item.get("artists") or []) if isinstance(a, dict))
        if item.get("year"):
            sub = f"{sub} · {item['year']}" if sub else str(item["year"])
    else:
        ident = item.get("playlistId") or item.get("browseId")
        if ident and ident.startswith("VL"):
            ident = ident[2:]
        author = item.get("author")
        sub = author if isinstance(author, str) else (
            ", ".join(a.get("name", "") for a in author) if isinstance(author, list) else "")
        sub = sub or item.get("description") or ""
    return {"kind": kind, "id": ident, "title": item.get("title") or item.get("artist") or "",
            "subtitle": sub, "art": big_thumb((thumbs[-1] if thumbs else {}).get("url"), 360)}


def _to_cookie(c: dict) -> http.cookiejar.Cookie:
    domain = c.get("domain") or ".youtube.com"
    return http.cookiejar.Cookie(
        version=0, name=c["name"], value=c["value"], port=None, port_specified=False,
        domain=domain, domain_specified=True, domain_initial_dot=domain.startswith("."),
        path=c.get("path") or "/", path_specified=True, secure=bool(c.get("secure", True)),
        expires=None, discard=False, comment=None, comment_url=None, rest={"HttpOnly": None}, rfc2109=False,
    )
