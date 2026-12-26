"""Fast direct InnerTube StreamResolver + warm Deno JS challenge solver (docs/ARCHITECTURE.md §2.1, §3).

* Path A (signed-in Premium): direct InnerTube ``/player`` (``web_music`` -> ``tv``) with cookies + SAPISIDHASH,
  solving ``sig`` and ``n`` once per player version inside a persistent ``deno`` process running ``yt_dlp_ejs``.
* Path B (signed-out / non-Premium / fallback): ``visionos`` (+ cached ``visitorData``) for plain Opus 251 (~180 ms)
  or ``ios_producer`` for plain AAC 140 (~150 ms) with zero JS overhead.
* Path C (caller fallback): full ``yt-dlp`` when all direct clients fail or demote due to repeated errors.
"""
from __future__ import annotations

import hashlib
import http.cookiejar
import itertools
import json
import logging
import queue
import re
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

from ..paths import find_deno

log = logging.getLogger(__name__)

_NO_WINDOW = 0x08000000
_EJS_WORKER = Path(__file__).resolve().with_name("_solver_worker.js")
_PLAYER_TTL_S = 6 * 3600.0
_VISITOR_TTL_S = 6 * 3600.0
_DEMOTE_THRESHOLD = 3
_DEMOTE_COOLDOWN_S = 30 * 60.0
# A wedged solver (new YouTube JS, a full stderr pipe) must not block every track: wait this long, then fall back to
# yt-dlp. Read in ``_rpc`` at call time so tests can shorten it.
SOLVER_TIMEOUT_S = 20.0

_FALLBACK_CLIENTS = {
    "web_music": {
        "host": "music.youtube.com",
        "client_id": 67,
        "client": {"clientName": "WEB_REMIX", "clientVersion": "1.20260707.12.00", "hl": "en"},
        "ua": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
        "cookies": True,
        "js": True,
    },
    "tv": {
        "host": "www.youtube.com",
        "client_id": 7,
        "client": {
            "clientName": "TVHTML5",
            "clientVersion": "7.20260707.07.00",
            "hl": "en",
            "userAgent": "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)",
        },
        "cookies": True,
        "js": True,
    },
    "visionos": {
        "host": "www.youtube.com",
        "client_id": 101,
        "client": {
            "clientName": "VISIONOS",
            "clientVersion": "1.02",
            "deviceMake": "Apple",
            "deviceModel": "RealityDevice17,1",
            "hl": "en",
            "osName": "visionOS",
            "osVersion": "26.5.23O471",
            "userAgent": "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        },
        "cookies": False,
        "js": False,
    },
    "ios_producer": {
        "host": "www.youtube.com",
        "client_id": 92,
        "client": {
            "clientName": "IOS_PRODUCER",
            "clientVersion": "0.147.945",
            "deviceMake": "Apple",
            "deviceModel": "iPhone16,2",
            "hl": "en",
            "osName": "iPhone",
            "osVersion": "18.3.2.22D82",
            "userAgent": "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        },
        "cookies": False,
        "js": False,
    },
}


def _client_spec(name: str) -> dict:
    spec = dict(_FALLBACK_CLIENTS[name])
    spec["client"] = dict(spec["client"])
    try:
        from yt_dlp.extractor.youtube._base import INNERTUBE_CLIENTS

        yt_spec = INNERTUBE_CLIENTS.get(name)
        if yt_spec:
            ctx = dict((yt_spec.get("INNERTUBE_CONTEXT") or {}).get("client") or {})
            if ctx:
                spec["client"] = ctx
            if yt_spec.get("INNERTUBE_CONTEXT_CLIENT_NAME"):
                spec["client_id"] = int(yt_spec["INNERTUBE_CONTEXT_CLIENT_NAME"])
            if yt_spec.get("INNERTUBE_HOST"):
                spec["host"] = str(yt_spec["INNERTUBE_HOST"])
            spec["cookies"] = bool(yt_spec.get("SUPPORTS_COOKIES", spec["cookies"]))
            spec["js"] = bool(yt_spec.get("REQUIRE_JS_PLAYER", spec["js"]))
    except Exception:  # noqa: BLE001 - fall back to static specs cleanly
        pass
    return spec


def sapisidhash(cookies: list[dict] | None, origin: str = "https://music.youtube.com", now: int | None = None) -> str | None:
    """Authorization header value required by cookie-authenticated InnerTube requests."""
    if not cookies:
        return None
    by_name = {c.get("name"): c.get("value") for c in cookies if c.get("name") and c.get("value")}
    sapisid = by_name.get("__Secure-3PAPISID") or by_name.get("SAPISID") or by_name.get("__Secure-1PAPISID")
    if not sapisid:
        return None
    ts = int(time.time()) if now is None else int(now)
    digest = hashlib.sha1(f"{ts} {sapisid} {origin}".encode("utf-8")).hexdigest()
    return f"SAPISIDHASH {ts}_{digest}"


def cookie_str(cookies: list[dict] | None) -> str:
    return "; ".join(f"{c['name']}={c['value']}" for c in (cookies or []) if c.get("name"))


class ClientHealth:
    """Tracks consecutive failures per client; 3 in a row demotes the client for 30 minutes."""

    def __init__(self, threshold: int = _DEMOTE_THRESHOLD, cooldown_s: float = _DEMOTE_COOLDOWN_S) -> None:
        self._threshold = threshold
        self._cooldown_s = cooldown_s
        self._lock = threading.Lock()
        self._fails: dict[str, int] = {}
        self._demoted_until: dict[str, float] = {}

    def healthy(self, name: str, now: float | None = None) -> bool:
        t = time.monotonic() if now is None else now
        with self._lock:
            until = self._demoted_until.get(name, 0.0)
            if until <= t:
                if name in self._demoted_until:
                    self._demoted_until.pop(name, None)
                    self._fails.pop(name, None)
                return True
            return False

    def record_ok(self, name: str) -> None:
        with self._lock:
            self._fails.pop(name, None)
            self._demoted_until.pop(name, None)

    def record_fail(self, name: str, now: float | None = None) -> None:
        t = time.monotonic() if now is None else now
        with self._lock:
            n = self._fails.get(name, 0) + 1
            self._fails[name] = n
            if n >= self._threshold:
                self._demoted_until[name] = t + self._cooldown_s
                log.warning("InnerTube client %s demoted for %.0f min after %d failures",
                            name, self._cooldown_s / 60, n)


class WarmJsSolver:
    """Persistent Deno child process running ``yt_dlp_ejs`` with in-V8 preprocessed-player cache."""

    MAX_SOLVER_REQ_BYTES = 16 * 1024 * 1024
    MAX_SOLVER_RES_BYTES = 1 * 1024 * 1024

    def __init__(self, deno_path: str | None = None) -> None:
        self._deno_override = deno_path
        self._lock = threading.Lock()
        self._proc: subprocess.Popen | None = None
        self._ids = itertools.count(1)
        self._cached_keys: set[str] = set()
        # One queue per child process: a reader thread pumps stdout into it, so ``_rpc`` can wait with a deadline
        # (select() does not work on Windows pipes, and reading stdout directly can block forever).
        self._out_q: queue.Queue[str | None] = queue.Queue(maxsize=16)

    def _script_paths(self) -> tuple[str, Path, Path]:
        deno = self._deno_override or find_deno()
        if not deno:
            raise RuntimeError("deno not found")
        if not _EJS_WORKER.is_file():
            raise RuntimeError(f"missing worker script {_EJS_WORKER}")
        import yt_dlp_ejs

        solver_dir = Path(yt_dlp_ejs.__file__).resolve().parent / "yt" / "solver"
        lib_path = solver_dir / "lib.min.js"
        core_path = solver_dir / "core.min.js"
        if not lib_path.is_file() or not core_path.is_file():
            raise RuntimeError(f"yt_dlp_ejs solver scripts not found in {solver_dir}")
        return deno, lib_path, core_path

    def _ensure_proc(self) -> subprocess.Popen:
        if self._proc is not None and self._proc.poll() is None:
            return self._proc
        deno, lib_path, core_path = self._script_paths()
        allow_read = f"{lib_path.parent},{_EJS_WORKER.parent}"
        cmd = [
            deno, "run", "--no-prompt", "--no-remote", "--no-lock",
            "--node-modules-dir=none", "--no-config", "--no-npm",
            f"--allow-read={allow_read}", str(_EJS_WORKER), str(lib_path), str(core_path),
        ]
        self._cached_keys.clear()
        out_q: queue.Queue[str | None] = queue.Queue(maxsize=16)
        self._out_q = out_q
        self._proc = subprocess.Popen(
            cmd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            # Nobody reads stderr: a pipe nobody drains fills up and blocks the child for good.
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            creationflags=_NO_WINDOW,
            bufsize=1,
        )
        proc = self._proc

        def pump() -> None:
            try:
                assert proc.stdout is not None
                for line in proc.stdout:
                    if len(line.encode("utf-8")) > self.MAX_SOLVER_RES_BYTES:
                        log.warning("deno solver response exceeded %d bytes; killing worker", self.MAX_SOLVER_RES_BYTES)
                        break
                    out_q.put(line)
            except Exception:  # noqa: BLE001 - a broken pipe means the child is gone
                pass
            finally:
                # EOF marker: a response that never comes fails fast instead of waiting out the timeout.
                try:
                    out_q.put_nowait(None)
                except queue.Full:
                    pass

        threading.Thread(target=pump, name="deno-solver-stdout", daemon=True).start()
        return proc

    def close(self) -> None:
        with self._lock:
            proc, self._proc = self._proc, None
            self._cached_keys.clear()
            if proc is not None and proc.poll() is None:
                try:
                    if proc.stdin:
                        proc.stdin.close()
                    proc.wait(timeout=1.5)
                except Exception:  # noqa: BLE001
                    proc.kill()

    def _read_line(self, deadline: float) -> str:
        """The next line the child prints, waiting no longer than ``deadline`` (``time.monotonic()``)."""
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError(f"deno solver did not answer within {SOLVER_TIMEOUT_S:.0f} s")
            try:
                line = self._out_q.get(timeout=min(remaining, 0.5))
            except queue.Empty:
                continue
            if line is None:
                raise RuntimeError("deno solver closed stdout")
            return line

    def _drop_proc(self) -> None:
        bad, self._proc = self._proc, None
        if bad is not None and bad.poll() is None:
            try:
                bad.kill()
            except OSError:
                pass

    def _rpc(self, payload: dict) -> dict:
        raw = json.dumps(payload, separators=(",", ":"))
        if len(raw.encode("utf-8")) > self.MAX_SOLVER_REQ_BYTES:
            raise ValueError("deno solver payload exceeds limit")
        for attempt in range(2):
            self._ensure_proc()
            deadline = time.monotonic() + SOLVER_TIMEOUT_S
            timed_out = threading.Event()

            def _on_timeout() -> None:
                timed_out.set()
                self._drop_proc()

            watchdog = threading.Timer(SOLVER_TIMEOUT_S, _on_timeout)
            watchdog.daemon = True
            watchdog.start()
            try:
                proc = self._proc
                assert proc is not None and proc.stdin
                proc.stdin.write(raw + "\n")
                proc.stdin.flush()
                line = self._read_line(deadline)
                out = json.loads(line)
                if out.get("type") == "error" and "player_required" in str(out.get("error")) and attempt == 0:
                    self._cached_keys.discard(payload.get("player_key", ""))
                    raise KeyError("player evicted")
                return out
            except TimeoutError:
                # A silent solver will not answer: kill it and let the caller fall back to yt-dlp right away (a
                # second attempt would only buy another whole timeout).
                self._cached_keys.discard(payload.get("player_key", ""))
                self._drop_proc()
                raise
            except Exception as exc:  # noqa: BLE001
                self._cached_keys.discard(payload.get("player_key", ""))
                self._drop_proc()
                if timed_out.is_set():
                    raise TimeoutError(f"deno solver did not answer within {SOLVER_TIMEOUT_S:.0f} s") from exc
                if attempt == 1:
                    raise
            finally:
                watchdog.cancel()
        raise RuntimeError("solver failed")

    def solve(self, player_key: str, get_player_js, requests: list[dict]) -> list[dict]:
        """Solve a batch of ``{'type': 'n'|'sig', 'challenges': [...]}`` requests."""
        if not requests:
            return []
        with self._lock:
            mid = next(self._ids)
            if player_key in self._cached_keys:
                try:
                    out = self._rpc({"id": mid, "player_key": player_key, "requests": requests})
                    if out.get("type") == "result":
                        return out.get("responses") or []
                except KeyError:
                    pass
            player_code = get_player_js()
            out = self._rpc({"id": next(self._ids), "player_key": player_key, "player": player_code, "requests": requests})
            if out.get("type") == "error":
                raise RuntimeError(f"JS solver error: {out.get('error')}")
            if out.get("type") == "result" and player_key:
                self._cached_keys.add(player_key)
            return out.get("responses") or []


def _default_get(url: str, headers: dict[str, str], timeout: float = 12.0) -> bytes:
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def _default_post(url: str, body: dict, headers: dict[str, str], timeout: float = 12.0) -> tuple[dict, http.cookiejar.CookieJar | None]:
    raw = json.dumps(body, separators=(",", ":")).encode("utf-8")
    req = urllib.request.Request(url, data=raw, headers={"Content-Type": "application/json", **headers})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read()), None


def _extract_ad_wait(data: dict) -> float:
    """Respect server-enforced ad wait slots (never strip/bypass ads)."""
    avail = 0.0
    for sd_key in ("streamingData",):
        sd = data.get(sd_key) or {}
        if sd.get("serverAbrStreamingUrl"):
            pass
    for ad in data.get("adPlacements") or []:
        ms = ((ad.get("adPlacementRenderer") or {}).get("config") or {}).get("adTimeOffset", {}).get("offsetStartMilliseconds")
        if isinstance(ms, (int, float)) and ms == 0:
            dur = ((((ad.get("adPlacementRenderer") or {}).get("renderer") or {}).get("linearAdSequenceRenderer") or {})
                   .get("linearAds", [{}])[0].get("instreamVideoAdRenderer", {}).get("skipOffsetMilliseconds"))
            if isinstance(dur, (int, float)) and dur > 0:
                avail = max(avail, time.time() + min(dur, 30_000) / 1000.0)
    return avail


def _parse_codec(mime: str | None) -> str | None:
    if not mime:
        return None
    m = re.search(r'codecs="([^"]+)"', mime)
    return m.group(1) if m else None


def _parse_qs_param(url: str, name: str) -> str | None:
    parsed = urllib.parse.urlsplit(url)
    vals = urllib.parse.parse_qs(parsed.query, keep_blank_values=True).get(name)
    return vals[0] if vals else None


def _replace_qs(url: str, updates: dict[str, str]) -> str:
    parsed = urllib.parse.urlsplit(url)
    qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
    for k, v in updates.items():
        qs[k] = [v]
    new_query = urllib.parse.urlencode(qs, doseq=True)
    return urllib.parse.urlunsplit((parsed.scheme, parsed.netloc, parsed.path, new_query, parsed.fragment))


def _original_caption_tracks(response: dict) -> list[dict]:
    renderer = (response.get("captions") or {}).get("playerCaptionsTracklistRenderer") or {}
    tracks = renderer.get("captionTracks") or []
    original = (response.get("videoDetails") or {}).get("defaultAudioLanguage")
    original = original or ((response.get("microformat") or {}).get("playerMicroformatRenderer") or {}).get("defaultAudioLanguage")

    def automatic(track):
        return track.get("kind") == "asr" or str(track.get("vssId") or "").startswith("a.")

    if not original and len(renderer.get("audioTracks") or []) <= 1:
        languages = {track["languageCode"] for track in tracks if automatic(track) and track.get("languageCode")}
        if len(languages) == 1:
            original = languages.pop()
    if not original:
        return []
    base = original.split("-")[0].lower()
    return sorted((track for track in tracks if not automatic(track) and
                   str(track.get("languageCode") or "").split("-")[0].lower() == base),
                  key=lambda track: track.get("languageCode") != original)


class StreamResolver:
    """Fast InnerTube ``/player`` stream resolver with persistent Deno solver and client health tracking."""

    def __init__(self, solver: WarmJsSolver | None = None, http_get=None, http_post=None) -> None:
        self._solver = solver or WarmJsSolver()
        self._http_get = http_get or _default_get
        self._http_post = http_post or _default_post
        self.health = ClientHealth()
        self._lock = threading.Lock()
        self._visitor_data: tuple[float, str] | None = None
        self._player_info: tuple[float, str, str, str] | None = None  # (ts, player_url, code, sts)

    def close(self) -> None:
        self._solver.close()

    def _get_player_bundle(self, ua: str) -> tuple[str, str, str]:
        """Return ``(player_url, player_js_code, signatureTimestamp)``, cached for 6 hours."""
        with self._lock:
            if self._player_info and time.monotonic() - self._player_info[0] < _PLAYER_TTL_S:
                return self._player_info[1], self._player_info[2], self._player_info[3]
        raw = self._http_get("https://www.youtube.com/iframe_api", {"User-Agent": ua}).decode("utf-8", "replace")
        m = re.search(r"www\.youtube\.com\\?/s\\?/player\\?/([A-Za-z0-9_-]+)\\?/", raw)
        if not m:
            raise RuntimeError("could not find YouTube player id in iframe_api")
        pid = m.group(1)
        last_err: Exception | None = None
        for variant in ("tv-player-ias.vflset/tv-player-ias.js", "player_ias.vflset/en_US/base.js"):
            player_url = f"https://www.youtube.com/s/player/{pid}/{variant}"
            try:
                code = self._http_get(player_url, {"User-Agent": ua}).decode("utf-8", "replace")
                break
            except Exception as e:  # noqa: BLE001
                last_err = e
        else:
            raise RuntimeError(f"failed to fetch YouTube player JS: {last_err}")
        m_sts = re.search(r"signatureTimestamp\s*:\s*(\d+)", code)
        sts = m_sts.group(1) if m_sts else ""
        with self._lock:
            self._player_info = (time.monotonic(), player_url, code, sts)
        return player_url, code, sts

    def _cached_visitor(self) -> str | None:
        with self._lock:
            if self._visitor_data and time.monotonic() - self._visitor_data[0] < _VISITOR_TTL_S:
                return self._visitor_data[1]
        return None

    def _save_visitor(self, data: dict) -> None:
        vd = (data.get("responseContext") or {}).get("visitorData")
        if isinstance(vd, str) and vd:
            with self._lock:
                self._visitor_data = (time.monotonic(), vd)

    def _ensure_visitor(self) -> str | None:
        vd = self._cached_visitor()
        if vd:
            return vd
        # Lightweight guide/visitor seed once per 6 h
        try:
            spec = _client_spec("visionos")
            body = {"context": {"client": {**spec["client"]}}}
            headers = {
                "User-Agent": spec["client"].get("userAgent", "Mozilla/5.0"),
                "X-YouTube-Client-Name": str(spec["client_id"]),
                "X-YouTube-Client-Version": str(spec["client"].get("clientVersion", "1.02")),
                "Origin": "https://www.youtube.com",
            }
            data, _ = self._http_post(f"https://{spec['host']}/youtubei/v1/visitor_id?prettyPrint=false", body, headers)
            self._save_visitor(data)
            return self._cached_visitor()
        except Exception:  # noqa: BLE001
            return None

    def _call_player(self, name: str, video_id: str, cookies: list[dict] | None) -> tuple[dict, str, str | None]:
        spec = _client_spec(name)
        client_ctx = dict(spec["client"])
        ua = str(client_ctx.pop("userAgent", None) or spec.get("ua") or "Mozilla/5.0")
        origin = f"https://{spec['host']}"
        headers = {
            "User-Agent": ua,
            "X-YouTube-Client-Name": str(spec["client_id"]),
            "X-YouTube-Client-Version": str(client_ctx.get("clientVersion", "")),
            "Origin": origin,
            "Referer": f"{origin}/",
        }
        playback_ctx: dict = {"html5Preference": "HTML5_PREF_WANTS"}
        player_bundle: tuple[str, str, str] | None = None
        if spec["js"]:
            player_bundle = self._get_player_bundle(ua)
            if player_bundle[2]:
                playback_ctx["signatureTimestamp"] = int(player_bundle[2])

        if spec["cookies"] and cookies:
            headers["Cookie"] = cookie_str(cookies)
            auth = sapisidhash(cookies, origin=origin)
            if auth:
                headers["Authorization"] = auth
                headers["X-Origin"] = origin
                headers["X-Goog-AuthUser"] = "0"
        else:
            vd = self._ensure_visitor()
            if vd:
                client_ctx["visitorData"] = vd
                headers["X-Goog-Visitor-Id"] = vd

        body = {
            "context": {"client": client_ctx},
            "videoId": video_id,
            "contentCheckOk": True,
            "racyCheckOk": True,
            "playbackContext": {"contentPlaybackContext": playback_ctx},
        }
        data, _ = self._http_post(f"{origin}/youtubei/v1/player?prettyPrint=false", body, headers)
        self._save_visitor(data)
        return data, ua, (player_bundle[0] if player_bundle else None)

    def _decode_formats(self, name: str, data: dict, ua: str, player_url: str | None, *, video: bool = False) -> dict:
        status = (data.get("playabilityStatus") or {}).get("status")
        if status and status not in ("OK", "CONTENT_CHECK_REQUIRED"):
            reason = (data.get("playabilityStatus") or {}).get("reason") or status
            raise RuntimeError(f"{name}: {reason}")
        sd = data.get("streamingData") or {}
        raw_fmts = [*(sd.get("adaptiveFormats") or []), *(sd.get("formats") or [])]
        if video:
            candidates = [
                f for f in raw_fmts
                if str(f.get("mimeType") or "").startswith("video/mp4") and 0 < (f.get("height") or 0) <= 480
            ]
            # Prefer video-only and cap the preview bandwidth. The audio engine stays in charge of sound.
            candidates.sort(key=lambda f: (not f.get("audioQuality"), f["height"]), reverse=True)
        else:
            candidates = [f for f in raw_fmts if str(f.get("mimeType") or "").startswith("audio/")]
        if not candidates:
            raise RuntimeError(f"{name}: no usable {'video' if video else 'audio'} formats")

        need_sig: list[str] = []
        need_n: list[str] = []
        parsed_cipher: list[dict | None] = []
        for f in candidates:
            sc = f.get("signatureCipher") or f.get("cipher")
            if sc:
                q = urllib.parse.parse_qs(sc, keep_blank_values=True)
                url = (q.get("url") or [""])[0]
                sp = (q.get("sp") or ["signature"])[0]
                s = (q.get("s") or [""])[0]
                parsed_cipher.append({"url": url, "sp": sp, "s": s})
                if s and s not in need_sig:
                    need_sig.append(s)
            else:
                url = f.get("url") or ""
                parsed_cipher.append({"url": url, "sp": None, "s": None})
            if url:
                n_val = _parse_qs_param(url, "n")
                if n_val and n_val not in need_n:
                    need_n.append(n_val)

        sig_map: dict[str, str] = {}
        n_map: dict[str, str] = {}
        if need_sig or need_n:
            if not player_url:
                raise RuntimeError(f"{name}: challenge present without JS player")
            reqs = []
            if need_n:
                reqs.append({"type": "n", "challenges": need_n})
            if need_sig:
                reqs.append({"type": "sig", "challenges": need_sig})
            resps = self._solver.solve(
                player_url,
                lambda: self._get_player_bundle(ua)[1],
                reqs,
            )
            for req, resp in zip(reqs, resps):
                if resp.get("type") == "error":
                    raise RuntimeError(f"challenge solve error: {resp.get('error')}")
                mapping = resp.get("data") or {}
                if req["type"] == "n":
                    n_map.update(mapping)
                else:
                    sig_map.update(mapping)

        avail = _extract_ad_wait(data)
        formats = []
        for f, info in zip(candidates, parsed_cipher):
            if not info or not info["url"]:
                continue
            url = info["url"]
            updates = {}
            if info["s"]:
                solved = sig_map.get(info["s"])
                if not solved:
                    continue
                updates[info["sp"] or "signature"] = solved
            n_val = _parse_qs_param(url, "n")
            if n_val and n_val in n_map:
                updates["n"] = n_map[n_val]
            if updates:
                url = _replace_qs(url, updates)
            # Audio URLs get the same check as video ones: never hand the engine a non-https or foreign host.
            parts = urllib.parse.urlsplit(url)
            if parts.scheme != "https" or not (parts.hostname or "").endswith(".googlevideo.com"):
                continue
            if video:
                return {"url": url}
            br = f.get("bitrate") or f.get("averageBitrate") or 0
            cl = f.get("contentLength")
            asr = f.get("audioSampleRate")
            ms = f.get("approxDurationMs")
            fmt = {
                "format_id": str(f.get("itag") or ""),
                "url": url,
                "vcodec": "none",
                "acodec": _parse_codec(f.get("mimeType")) or "opus",
                "abr": round(int(br) / 1000, 1) if br else None,
                "asr": int(asr) if asr and str(asr).isdigit() else 0,
                "filesize": int(cl) if cl and str(cl).isdigit() else None,
                "duration": int(ms) / 1000.0 if ms and str(ms).isdigit() else None,
                "http_headers": {"User-Agent": ua},
                "available_at": avail,
            }
            formats.append(fmt)

        if not formats:
            raise RuntimeError(f"{name}: no usable {'video' if video else 'audio'} URLs")
        vd = data.get("videoDetails") or {}
        dur = vd.get("lengthSeconds")
        duration = float(dur) if dur and str(dur).replace(".", "", 1).isdigit() else (formats[0].get("duration") or None)
        return {
            "id": video_id_from(vd, formats),
            "duration": duration,
            "formats": formats,
            "http_headers": {"User-Agent": ua},
            "available_at": avail,
            "client": name,
        }

    def captions(self, video_id: str, language: str) -> list[dict]:
        # Resolve official tracks from the player response. The caption URL uses the same client UA.
        for client in ("visionos", "ios_producer"):
            try:
                response, ua, _ = self._call_player(client, video_id, None)
                ordered = _original_caption_tracks(response)
                if language:
                    ordered.sort(key=lambda track: str(track.get("languageCode") or "").lower() != language.lower())
                for track in ordered[:3]:
                    url = track.get("baseUrl") or ""
                    parsed = urllib.parse.urlsplit(url)
                    if parsed.scheme != "https" or parsed.hostname not in ("www.youtube.com", "youtube.com", "music.youtube.com"):
                        continue
                    request = urllib.request.Request(_replace_qs(url, {"fmt": "json3"}), headers={"User-Agent": ua})
                    try:
                        with urllib.request.urlopen(request, timeout=7) as result:
                            data = json.loads(result.read(1024 * 1024))
                    except (OSError, ValueError):
                        continue
                    cues = []
                    for event in data.get("events") or []:
                        start, duration = event.get("tStartMs"), event.get("dDurationMs")
                        text = "".join(str(seg.get("utf8") or "") for seg in event.get("segs") or []).strip()
                        if text and isinstance(start, int) and start >= 0 and isinstance(duration, int) and duration > 0:
                            cues.append({"startMs": start, "endMs": start + duration, "text": text})
                    if cues:
                        return sorted(cues, key=lambda cue: cue["startMs"])
            except (OSError, RuntimeError, ValueError):
                continue
        return []

    def video_url(self, video_id: str, *, cookies: list[dict] | None = None) -> str | None:
        # Keep clip probes independent of the audio clients' circuit breaker.
        for name in (("web_music", "visionos", "ios_producer") if cookies else ("visionos", "ios_producer")):
            try:
                data, ua, player_url = self._call_player(name, video_id, cookies)
                if _extract_ad_wait(data) > time.time():
                    return None
                return self._decode_formats(name, data, ua, player_url, video=True)["url"]
            except Exception:
                log.debug("clip unavailable from %s for %s", name, video_id)
        return None

    def extract(self, video_id: str, *, cookies: list[dict] | None = None, want_premium: bool = True,
                prefer_maximum: bool = False) -> dict:
        chain: list[str] = []
        if cookies and want_premium:
            chain.extend(["web_music", "tv"])
        chain.extend(["visionos", "ios_producer"])

        errors: list[str] = []
        best: dict | None = None
        for name in chain:
            if not prefer_maximum and not self.health.healthy(name):
                continue
            data: dict = {}
            try:
                data, ua, player_url = self._call_player(name, video_id, cookies)
                info = self._decode_formats(name, data, ua, player_url)
                self.health.record_ok(name)
                if not prefer_maximum or any(f["format_id"] == HIGH_AUDIO_ITAGS[0] for f in info["formats"]):
                    return info
                if best is None or _audio_rank(info) > _audio_rank(best):
                    best = info
            except Exception as e:  # noqa: BLE001
                status = (data.get("playabilityStatus") or {}).get("status")
                if not status or status in ("OK", "CONTENT_CHECK_REQUIRED"):
                    self.health.record_fail(name)
                errors.append(f"{name}: {e}")
                log.debug("resolver %s failed for %s: %s", name, video_id, e)
        if best is not None:
            return best
        raise RuntimeError("; ".join(errors) or "all InnerTube clients demoted or failed")


HIGH_AUDIO_ITAGS = ("774", "141", "251", "140")


def _audio_rank(info: dict) -> tuple[int, float]:
    def rank(fmt: dict) -> tuple[int, float]:
        itag = fmt["format_id"]
        priority = len(HIGH_AUDIO_ITAGS) - HIGH_AUDIO_ITAGS.index(itag) if itag in HIGH_AUDIO_ITAGS else 0
        return priority, fmt.get("abr") or 0

    return max(map(rank, info["formats"]))


def video_id_from(vd: dict, formats: list[dict]) -> str | None:
    return vd.get("videoId")
