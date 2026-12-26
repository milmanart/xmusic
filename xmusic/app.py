"""xMusic entry point: wires the services together and opens the window."""
from __future__ import annotations

import argparse
import ctypes
import logging
import logging.handlers
import sys
import threading
import time
from pathlib import Path
from urllib.parse import unquote, urlparse
from urllib.request import url2pathname

from . import __version__
from .paths import config_dir, data_dir, ensure_winget_on_path, find_ffmpeg, ui_dir
from .i18n import _

log = logging.getLogger("xmusic")
WARMUP_VIDEO = "rrTMQweIUzs"  # any public YouTube Music song: only warms the stream resolver
VOLUME_STEP = 0.05  # one press of the volume hotkeys


def _is_local_ui_url(url: str) -> bool:
    """Is ``url`` the packaged ``ui/index.html`` (a file path or a loopback http server)?

    pywebview's js_api bridge belongs to the window, not to a document: any other page that lands there could call
    into xMusic, so the window must only ever show this file.
    """
    if not url:
        return False
    if len(url) > 2 and url[1] == ":" and url[2] in ("\\", "/") and url[0].isalpha():
        url = Path(url).as_uri()  # a plain Windows drive path parses as a one-letter "scheme"
    try:
        parsed = urlparse(url)
    except ValueError:
        return False
    local = (ui_dir() / "index.html").resolve()
    if parsed.scheme == "file":
        try:
            return Path(url2pathname(parsed.path)).resolve() == local
        except (OSError, ValueError):
            return False
    if not parsed.scheme:
        try:
            return Path(url).resolve() == local
        except (OSError, ValueError):
            return False
    if parsed.scheme in ("http", "https") and parsed.hostname in ("127.0.0.1", "localhost", "::1"):
        return unquote(parsed.path or "/") == "/index.html"
    return False


def _setup_logging(debug: bool) -> None:
    root = logging.getLogger()
    root.setLevel(logging.DEBUG if debug else logging.INFO)
    fmt = logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s")
    fh = logging.handlers.RotatingFileHandler(data_dir() / "xmusic.log", maxBytes=1_000_000, backupCount=1,
                                              encoding="utf-8")
    fh.setFormatter(fmt)
    root.addHandler(fh)
    if sys.stderr is not None:
        sh = logging.StreamHandler()
        sh.setFormatter(fmt)
        root.addHandler(sh)
    for noisy in ("urllib3", "pywebview", "asyncio"):
        logging.getLogger(noisy).setLevel(logging.WARNING)


def sweep_stale_webview_profiles(temp_dir: str | None = None, min_age_s: float = 3600.0) -> int:
    """Remove the throwaway WebView2 profiles older builds left in %TEMP% (``tmpXXXX`` holding only ``EBWebView``).
    A profile still in use keeps its lockfile open, so it cannot be deleted and the folder is left alone."""
    import shutil
    import tempfile
    from pathlib import Path

    removed = 0
    freed = 0
    now = time.time()
    try:
        candidates = list(Path(temp_dir or tempfile.gettempdir()).glob("tmp*"))
    except OSError:
        return 0
    for d in candidates:
        try:
            if not d.is_dir() or [c.name for c in d.iterdir()] != ["EBWebView"]:
                continue
            eb = d / "EBWebView"
            if not (eb / ".xmusic-webview").is_file():
                continue
            if now - d.stat().st_mtime < min_age_s:
                continue
            lock = eb / "lockfile"
            if lock.exists():
                lock.unlink()  # raises while a WebView2 process still holds it: then the profile is live
            size = sum(f.stat().st_size for f in d.rglob("*") if f.is_file())
            shutil.rmtree(d)
            removed += 1
            freed += size
        except OSError:
            continue
    if removed:
        log.info("removed %d stale WebView2 profiles from %%TEMP%% (%.0f MB)", removed, freed / 1e6)
    return removed


_THEME_CACHE: tuple[float, bool] = (0.0, False)


def system_dark(max_age: float = 2.0) -> bool:
    """Read Windows AppsUseLightTheme (cached briefly for fast UI polling)."""
    global _THEME_CACHE
    now = time.monotonic()
    if max_age > 0 and now - _THEME_CACHE[0] < max_age:
        return _THEME_CACHE[1]
    dark = False
    try:
        import winreg

        with winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                            r"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize") as k:
            dark = winreg.QueryValueEx(k, "AppsUseLightTheme")[0] == 0
    except OSError:
        pass
    _THEME_CACHE = (now, dark)
    return dark


def _single_instance() -> bool:
    k32 = ctypes.windll.kernel32
    k32.CreateMutexW.restype = ctypes.c_void_p
    handle = k32.CreateMutexW(None, False, "Local\\xMusic.single-instance")
    if k32.GetLastError() == 183:  # ERROR_ALREADY_EXISTS: let go, or our handle would keep it alive
        k32.CloseHandle(ctypes.c_void_p(handle))
        return False
    return True  # the handle stays open for the life of the process


class App:
    def __init__(self, debug: bool = False, resume: bool = False) -> None:
        import truststore

        truststore.inject_into_ssl()  # TLS through the Windows certificate store (antivirus/corporate proxies)

        from .audio.engine import DualTrackAudioEngine
        from .cache import RamTrackCache
        from .discord_rpc import DiscordPresence
        from .hotkeys import HotkeyManager
        from .player import Player
        from .providers.ytmusic import YTMusicProvider
        from .auth import AuthStore
        from .render import RenderScheduler
        from .settings import Settings

        self.debug = debug
        self._resume = resume
        ensure_winget_on_path()
        self.settings = Settings.load()
        self.auth = AuthStore()
        self._login_window = None
        self._connect_linking = False
        self._yt_sync_lock = threading.Lock()
        self._yt_sync_offer: dict | None = None
        ffmpeg = find_ffmpeg()
        try:
            import av  # noqa: F401
            has_av = True
        except Exception:  # noqa: BLE001
            has_av = False
        if not ffmpeg and not has_av:
            raise SystemExit(_("ffmpeg не найден: установите его (winget install Gyan.FFmpeg) и запустите снова"))
        self._drop_legacy_auth()
        cookies = self.auth.session.load()
        self.provider = YTMusicProvider(cookies if isinstance(cookies, list) else None)
        self.engine = DualTrackAudioEngine(self.settings.output_device or None)
        self.engine.eq.set_gains(self.settings.eq_gains())
        self.renderer = RenderScheduler(self.settings, self.engine.position)
        self.cache = RamTrackCache(
            lambda vid, force=False: self.provider.resolve(vid, self.settings.audio_quality, force=force),
            ffmpeg or "", lambda: self.settings.preset["overlap"],
        )
        from .downloads import Downloads
        from .paths import data_dir
        self.downloads = Downloads(data_dir() / "downloads")
        self.cache.downloads = self.downloads
        from .phoecord import PhoeCordPresenceManager
        self.presence = DiscordPresence(self.settings)
        self.phoecord = PhoeCordPresenceManager(self.settings)
        # The Windows media flyout (xmusic.smtc); started once the window exists.
        self.smtc = None
        self._last_media: tuple[str, float] = ("", 0.0)
        self.player = Player(self.settings, self.provider, self.engine, self.cache, self.renderer, self.presence)
        from .connect import ConnectClient, GpuHost

        self.connect = ConnectClient(
            self.settings,
            on_cmd=self.player.handle_connect_cmd,
            on_yield=self.player.handle_connect_yield,
            on_take=self.player.handle_connect_take,
            on_remote_state=self.player.handle_connect_remote_state,
            on_toast=self.player.toast,
            caps_provider=lambda: {
                "host_available": self.renderer.host_available,
                "host_load": self.renderer.host_load,
            },
        )
        self.gpu_host = GpuHost(self.settings, self.renderer, self.connect)
        self.connect.set_rtc_handler(self.gpu_host.handle_signal)
        self.connect.set_host_release_handler(self._on_host_release)
        self.connect.set_yt_sync_handler(self._on_yt_sync_req)
        self.connect.set_yt_sync_ack_handler(self._on_yt_sync_ack)
        from .personalization import DesktopChoiceTracker, DesktopPersonalizationStore

        self.personalization = DesktopPersonalizationStore(device_id_fn=lambda: self.connect.device_id)
        self.personalization.set_history_enabled(bool(self.settings.personalization_enabled))
        self._prefs_push_timer: threading.Timer | None = None
        self._prefs_push_lock = threading.Lock()
        self.choice_tracker = DesktopChoiceTracker(
            self.personalization, on_bucket_changed=self._schedule_prefs_push,
        )
        self.player.attach_choice_tracker(self.choice_tracker)
        self.connect.set_prefs_handler(
            self._on_prefs_state,
            on_cleared=self._on_prefs_cleared,
            on_account_changed=self._on_prefs_account_changed,
        )
        self.player.attach_connect(self.connect)
        self.hotkeys = HotkeyManager()
        self.window = None
        from .updater import Updater

        self.updater = Updater()

    # -- lifecycle ------------------------------------------------------------------------------------------------
    def run(self) -> None:
        # Must be set before pywebview creates the native window; otherwise Windows
        # treats the hosted window as Python and pins the Python executable's icon.
        if sys.platform == "win32":
            try:
                set_app_id = ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID
                set_app_id.argtypes = [ctypes.c_wchar_p]
                set_app_id.restype = ctypes.c_long
                hr = set_app_id("xMusic.Player")
                if hr != 0:
                    log.warning("SetCurrentProcessExplicitAppUserModelID failed: 0x%08X", hr & 0xFFFFFFFF)
            except Exception:  # noqa: BLE001 - UI still starts if taskbar metadata is unavailable
                log.warning("could not set xMusic taskbar identity", exc_info=True)

        import webview

        from .api import Api

        self.engine.start()
        self.renderer.start()
        self.presence.start()
        self.connect.start()
        self._apply_hotkeys()
        theme_bg = "#0B0B0B" if self._dark() else "#EEEEEE"
        self.window = webview.create_window(
            "xMusic", url=str(ui_dir() / "index.html"), js_api=Api(self), width=1280, height=820,
            min_size=(980, 640), background_color=theme_bg, text_select=False,
        )
        self.window.events.loaded += self._on_loaded
        self.updater.start()
        # InPrivate as before (no cookies or site data kept), in one fixed profile folder so %TEMP% never fills up.
        webview.start(debug=self.debug, private_mode=True, storage_path=str(data_dir() / "webview"),
                      icon=str(ui_dir() / "xmusic.ico"))
        self.shutdown()
        # Everything is closed: leave now instead of waiting on library threads, so the mutex is free at once and
        # an update restart (which waits for it) starts without delay.
        import os

        logging.shutdown()
        os._exit(0)

    def _on_loaded(self) -> None:
        self._disable_external_drop()
        if not self._guard_window_url():
            return  # the reloaded local page fires 'loaded' again; startup work waits for it
        self._apply_window_theme()
        self._start_smtc()
        from .updater import confirm_started

        def _startup_housekeeping() -> None:
            confirm_started()
            self.phoecord.reconcile_startup()

        threading.Thread(target=_startup_housekeeping, name="startup-housekeeping", daemon=True).start()
        from .integration import ensure_registered

        threading.Thread(target=ensure_registered, name="win-integration", daemon=True).start()
        if self._resume:
            self._resume = False
            threading.Thread(target=self._restore_session, name="resume", daemon=True).start()
        else:
            # Start the JS challenge solver and fetch YouTube's player now, so the first click plays in ~0.5 s
            # instead of ~2.4 s (measured). One small request; nothing is downloaded.
            self.provider.warm(WARMUP_VIDEO)
        if self.settings.connect_gpu_host:
            threading.Thread(target=lambda: __import__("aiortc"), name="aiortc-warm", daemon=True).start()
        if self.provider.signed_in:
            self._probe_premium()

    def _guard_window_url(self) -> bool:
        """Load the packaged UI again if the window shows any other page; ``True`` means it is still local."""
        win = self.window
        if win is None:
            return True
        try:
            url = str(win.get_current_url() or "")
        except Exception:  # noqa: BLE001 - fail closed if the backend URL cannot be read
            log.warning("window URL is unavailable; reloading local UI")
            try:
                win.load_url(str(ui_dir() / "index.html"))
            except Exception:  # noqa: BLE001
                log.warning("could not reload the local xMusic UI", exc_info=True)
            return False
        if _is_local_ui_url(url):
            return True
        parsed_bad = urlparse(url)
        log.warning("xMusic window shows a foreign page (%s://%s); loading the local UI again",
                    parsed_bad.scheme or "?", parsed_bad.hostname or "?")
        try:
            win.load_url(str(ui_dir() / "index.html"))
        except Exception:  # noqa: BLE001 - a failed reload must not kill the app
            log.warning("could not reload the local xMusic UI", exc_info=True)
        return False

    def _disable_external_drop(self) -> None:
        """A link dragged into a WebView2 window would navigate there, and that page could call the js_api bridge."""
        form = getattr(self.window, "native", None)
        if form is None or not hasattr(form, "Invoke"):
            return  # not the WinForms backend

        def _set():
            try:
                form.webview.AllowExternalDrop = False
            except Exception:  # noqa: BLE001 - MSHTML fallback or an older WebView2 runtime: no such property
                pass

        # Every touch of WebView2, even reading a property (hasattr), must happen on its UI thread: doing it from
        # this event thread deadlocked the whole app (measured 09.12.2026). pywebview marshals the same way.
        try:
            try:
                from System import Func, Type  # pythonnet, loaded by the WinForms backend

                call = Func[Type](_set)
            except ImportError:
                call = _set  # no .NET here (tests, another backend): Invoke gets a plain callable
            form.Invoke(call)
        except Exception:  # noqa: BLE001
            log.debug("could not disable external drag-and-drop", exc_info=True)

    def _resume_file(self):
        return config_dir() / "resume.json"

    def _restore_session(self) -> None:
        """After an update: the same queue, track and moment, playing or paused as before."""
        import json

        path = self._resume_file()
        try:
            snap = json.loads(path.read_text(encoding="utf-8"))
            path.unlink(missing_ok=True)
            if time.time() - float(snap.get("at") or 0) < 600:
                self.player.restore(snap)
                log.info("resumed after the update at %.0f s", float(snap.get("pos") or 0))
        except (OSError, ValueError) as e:
            log.info("nothing to resume: %s", e)

    def restart(self) -> None:
        """Start a new xMusic that waits for this one to close, then close with the session saved (the same queue,
        track and moment come back, as after an update). Installed copies go through the launcher."""
        import subprocess

        from .paths import PROJECT_ROOT, install_root
        from .updater import _DETACHED, _NO_WINDOW, _pythonw_exe

        root = install_root()
        if root is not None:
            cmd, cwd = [str(_pythonw_exe(root)), str(root / "launcher.pyw"), "--after-update"], root
        else:
            cmd, cwd = [sys.executable, "-m", "xmusic", "--after-update"], PROJECT_ROOT
        try:
            subprocess.Popen(cmd, cwd=str(cwd), creationflags=_DETACHED | _NO_WINDOW, close_fds=True)
        except OSError as e:
            log.warning("restart failed: %s", e)
            self.player.toast(_("Не удалось перезапустить: {e}", e=e), "error")
            return
        log.info("restarting")
        self.quit_for_update()

    def quit_for_update(self) -> None:
        """The updater restarts xMusic: remember what plays, then close."""
        import json

        snap = self.player.snapshot()
        if snap:
            try:
                self._resume_file().write_text(json.dumps(snap, ensure_ascii=False), encoding="utf-8")
            except OSError as e:
                log.warning("could not save the session: %s", e)
        self.quit()

    def quit(self) -> None:
        """Close the window; ``run`` then shuts everything down."""
        try:
            self.window.destroy()
        except Exception:  # noqa: BLE001
            import os

            self.shutdown()
            os._exit(0)

    def shutdown(self) -> None:
        log.info("shutting down")
        t0 = time.monotonic()
        # Sound first: the window is gone, and the steps below may hold the audio callback off for seconds, which
        # the engine's watchdog would take for a lost device and reopen the output on the way out.
        steps = (("audio", self.engine.close), ("hotkeys", self.hotkeys.stop), ("gpu host", self.gpu_host.close),
                 ("connect", self.connect.stop), ("discord", self.presence.close), ("smtc", self._close_smtc),
                 ("separator", self.renderer.stop), ("personalization", self._close_personalization),
                 ("cache", self.cache.clear), ("youtube", self.provider.close))
        for name, step in steps:
            t = time.monotonic()
            try:
                step()
            except Exception as e:  # noqa: BLE001 - one stuck part must not keep the rest open
                log.warning("shutdown: %s failed: %s", name, e)
            if time.monotonic() - t > 0.5:
                log.info("shutdown: %s took %.1f s", name, time.monotonic() - t)
        log.info("shut down in %.1f s", time.monotonic() - t0)

    def _dark(self) -> bool:
        if self.settings.theme in ("light", "dark"):
            return self.settings.theme == "dark"
        return system_dark()

    def _window_handle(self) -> int:
        w = self.window
        hwnd = int(w.native.Handle.ToInt64()) if w is not None and getattr(w, "native", None) is not None else 0
        return hwnd or ctypes.windll.user32.FindWindowW(None, "xMusic")

    def _apply_window_theme(self) -> None:
        """Sync native Windows titlebar dark/light mode (DWMWA_USE_IMMERSIVE_DARK_MODE) with active theme."""
        try:
            hwnd = self._window_handle()
            if not hwnd:
                return
            val = ctypes.c_int(1 if self._dark() else 0)
            dwm = ctypes.windll.dwmapi
            for attr in (20, 19):
                dwm.DwmSetWindowAttribute(ctypes.c_void_p(hwnd), attr, ctypes.byref(val), ctypes.sizeof(val))
        except Exception:  # noqa: BLE001
            pass

    def _start_smtc(self) -> None:
        """The Windows media flyout for this window: what plays, and the buttons under it."""
        if self.smtc is not None:
            return
        hwnd = self._window_handle()
        if not hwnd:
            log.info("smtc: no window handle yet")
            return
        from .smtc import Smtc

        smtc = Smtc(hwnd, self._on_smtc_button)
        if not smtc.start():
            return
        self.smtc = smtc
        self.player.smtc = smtc
        self.player._presence()  # what is playing right now

    def _close_smtc(self) -> None:
        if self.smtc is not None:
            self.smtc.close()
            self.smtc = None

    def _media_action(self, name: str) -> None:
        """One transport action from a media key or the Windows flyout; a key that reaches both acts once."""
        now = time.monotonic()
        if name == self._last_media[0] and now - self._last_media[1] < 0.15:
            return
        self._last_media = (name, now)
        if name == "toggle":
            self.player.toggle_play()
        elif name == "next":
            self.player.next()
        elif name == "previous":
            self.player.prev()

    def _on_smtc_button(self, name: str) -> None:
        if name == "play" and not self.player.engine.playing:
            self._media_action("toggle")
        elif name == "pause" and self.player.engine.playing:
            self._media_action("toggle")
        elif name in ("next", "previous"):
            self._media_action(name)

    # -- settings -------------------------------------------------------------------------------------------------
    def _step_volume(self, delta: float) -> None:
        self.player.set_volume(min(1.0, max(0.0, self.player.volume_now() + delta)), commit=True)

    def _apply_hotkeys(self) -> None:
        from .settings import HOTKEY_FIELDS

        actions = {
            "hotkey_play_pause": lambda: self._media_action("toggle"),
            "hotkey_next": lambda: self._media_action("next"),
            "hotkey_prev": lambda: self._media_action("previous"),
            "hotkey_instrumental": self.player.toggle_instrumental,
            "hotkey_volume_up": lambda: self._step_volume(VOLUME_STEP),
            "hotkey_volume_down": lambda: self._step_volume(-VOLUME_STEP),
        }
        bindings = {}
        for name in HOTKEY_FIELDS:
            combo = getattr(self.settings, name)
            if combo and combo not in bindings:
                bindings[combo] = actions[name]
        if self.settings.media_keys:
            bindings.update({"MediaPlayPause": lambda: self._media_action("toggle"),
                             "MediaNext": lambda: self._media_action("next"),
                             "MediaPrev": lambda: self._media_action("previous")})
        taken = [c for c in self.hotkeys.apply(bindings) if not c.startswith("Media")]
        if taken:
            self.player.toast(_("Сочетание {k} занято другой программой", k=", ".join(taken)), "warn")

    def on_settings_changed(self, changed: list[str]) -> None:
        if {"quality", "device"} & set(changed):
            self.renderer.reconfigure()
        if "media_keys" in changed or any(n.startswith("hotkey_") for n in changed):
            self._apply_hotkeys()
        if {"discord_enabled", "discord_client_id", "discord_show_instrumental"} & set(changed):
            self.presence.refresh()
            self.player._presence()
        if {"discord_only_xmusic", "discord_keep_custom_status", "discord_client_id"} & set(changed):
            self.phoecord.sync(explicit=True)
        if "personalization_enabled" in changed:
            self.personalization.set_history_enabled(bool(self.settings.personalization_enabled))
        if {"eq_preset", "eq_custom"} & set(changed):
            self.engine.eq.set_gains(self.settings.eq_gains())
        if "audio_quality" in changed:
            self.player.requality()
        if "theme" in changed:
            self._apply_window_theme()
        if "output_device" in changed:
            try:
                self.engine.set_device(self.settings.output_device or None)
            except Exception as e:  # noqa: BLE001
                self.player.toast(_("Устройство вывода недоступно: {e}", e=e), "error")
        if {"connect_gpu_host", "connect_device_name"} & set(changed):
            if "connect_gpu_host" in changed and not self.settings.connect_gpu_host:
                self.gpu_host.close()
            takeover = "connect_gpu_host" in changed and self.settings.connect_gpu_host
            threading.Thread(
                target=lambda: self.connect.update_caps(
                    name=self.settings.connect_device_name or None, host_takeover=takeover,
                ),
                name="connect-caps",
                daemon=True,
            ).start()

    def _close_personalization(self) -> None:
        with self._prefs_push_lock:
            timer = self._prefs_push_timer
            self._prefs_push_timer = None
        if timer is not None:
            timer.cancel()
        self.personalization.close()

    def _schedule_prefs_push(self) -> None:
        if not self.connect.connected or not self.personalization.history_enabled():
            return
        with self._prefs_push_lock:
            old = self._prefs_push_timer
            if old is not None:
                old.cancel()
            t = threading.Timer(2.0, self._push_prefs_now)
            t.daemon = True
            self._prefs_push_timer = t
            t.start()

    def _on_prefs_account_changed(self, account_id: str | None) -> None:
        switched = self.personalization.set_account_id(account_id)
        if switched:
            self.choice_tracker.reset_for_erase()
        pending = self.personalization.pending_clear_epoch()
        if account_id and pending > 0 and self.connect.connected:
            self.connect.clear_prefs_async(pending)

    def _on_prefs_cleared(self, msg: dict) -> None:
        self.personalization.confirm_clear(
            int(msg.get("erase_epoch") or 0),
            int(msg.get("state_rev") or 0),
        )

    def _push_prefs_now(self) -> None:
        if not self.connect.connected or not self.personalization.history_enabled():
            return
        pending = self.personalization.pending_clear_epoch()
        if pending > 0:
            self.connect.clear_prefs_async(pending)
            return
        bucket = self.personalization.build_local_bucket()
        if bucket["global"] or bucket["impressions"]:
            self.connect.put_prefs_async(bucket)

    def _on_prefs_state(self, msg: dict) -> None:
        pending = self.personalization.pending_clear_epoch()
        remote_epoch = int(msg.get("erase_epoch") or 0)
        if pending > 0 and remote_epoch < pending:
            if self.connect.connected:
                self.connect.clear_prefs_async(pending)
            return
        wiped = self.personalization.apply_remote_state(msg)
        if wiped:
            self.choice_tracker.reset_for_erase()
            return
        if self.connect.connected and self.personalization.history_enabled():
            did = self.connect.device_id
            devices = msg.get("devices") if isinstance(msg.get("devices"), dict) else {}
            remote_seq = int((devices.get(did) or {}).get("seq") or -1) if did else -1
            if self.personalization.seq() > remote_seq:
                self._schedule_prefs_push()

    def erase_personalization(self) -> dict:
        with self._prefs_push_lock:
            old = self._prefs_push_timer
            if old is not None:
                old.cancel()
                self._prefs_push_timer = None
        new_epoch = self.personalization.erase_all()
        self.choice_tracker.reset_for_erase()
        if self.connect.connected:
            self.connect.clear_prefs_async(new_epoch)
        return {"ok": True, "eraseEpoch": new_epoch}

    def _on_host_release(self, host: dict | None) -> None:
        """The account's Focus host role went to another device (one host per account): switch hosting off here."""
        if not self.settings.connect_gpu_host:
            return
        self.settings.update({"connect_gpu_host": False})
        self.gpu_host.close()
        name = (host or {}).get("name")
        if name:
            self.player.toast(_("Хост Фокуса теперь «{name}», здесь он выключен", name=name))
        else:
            self.player.toast(_("Хост Фокуса на этом ПК выключен"))

    def output_devices(self) -> list[str]:
        try:
            import sounddevice as sd

            apis = sd.query_hostapis()
            wasapi = next((i for i, h in enumerate(apis) if "WASAPI" in h["name"]), None)
            return sorted({d["name"] for d in sd.query_devices()
                           if d["max_output_channels"] >= 2 and (wasapi is None or d["hostapi"] == wasapi)})
        except Exception:  # noqa: BLE001
            return []

    # -- sign-in: Google's own page in a sealed window -> youtube.com session ----------------------------------
    def _drop_legacy_auth(self) -> None:
        """Earlier builds kept OAuth tokens YouTube Music rejects: revoke them at Google and delete."""
        from .auth import revoke

        for f in self.auth.legacy:
            f.delete()
        token = self.auth.legacy_token.load()
        self.auth.legacy_token.delete()
        if isinstance(token, dict) and token.get("refresh_token"):
            threading.Thread(target=revoke, args=(token["refresh_token"],), daemon=True).start()
            log.info("revoked an old OAuth token")

    def open_login(self) -> None:
        """«Войти»: Google's real sign-in page (account choice, 2FA, passkeys) in its own window.

        * No bridge to the app (no js_api): the page cannot call into xMusic and xMusic injects nothing into it,
          so the password goes to Google only.
        * In-private WebView2: nothing of the sign-in stays on disk except the session below.
        * The title always shows the real address; leaving Google/YouTube domains sends the window back.
        * When it lands on YouTube Music, only the youtube.com cookies are kept, DPAPI-encrypted.
        """
        import webview

        if self._login_window is not None:
            try:
                self._login_window.restore()
                self._login_window.show()
            except Exception:  # noqa: BLE001
                pass
            return
        w = webview.create_window(_("Вход в Google · {host}", host="accounts.google.com"), LOGIN_URL, width=520, height=760)
        self._login_window = w
        closed = threading.Event()
        w.events.closed += lambda: closed.set()
        threading.Thread(target=self._watch_login, args=(w, closed), daemon=True).start()

    @property
    def login_open(self) -> bool:
        return self._login_window is not None

    def _watch_login(self, w, closed: threading.Event) -> None:
        from urllib.parse import urlparse

        try:
            deadline = time.monotonic() + 1800
            shown_host = ""
            while not closed.is_set() and time.monotonic() < deadline:
                time.sleep(0.5)
                if closed.is_set():
                    break
                try:
                    url = w.get_current_url() or ""
                except Exception:  # noqa: BLE001
                    continue
                host = (urlparse(url).hostname or "").lower()
                if host and host != shown_host:
                    shown_host = host
                    try:
                        w.title = _("Вход в Google · {host}", host=host)
                    except Exception:  # noqa: BLE001
                        pass
                if host and not is_google_host(host):
                    log.warning("sign-in window left Google (%s): sent back", host)
                    w.load_url(LOGIN_URL)
                    continue
                parsed_yt = urlparse(url)
                if parsed_yt.scheme != "https" or (parsed_yt.hostname or "").lower() != "music.youtube.com":
                    continue
                cookies = []
                for sc in w.get_cookies() or []:
                    for name, m in sc.items():
                        domain = (m["domain"] or ".youtube.com").lower()
                        dom = domain.lstrip(".")
                        if dom != "youtube.com" and not dom.endswith(".youtube.com"):
                            continue
                        cookies.append({"name": name, "value": m.value, "domain": domain,
                                        "path": m["path"] or "/", "secure": bool(m["secure"])})
                if not any(c["name"] == "__Secure-3PAPISID" for c in cookies):
                    continue
                self.auth.session.save(cookies)
                self.provider.set_cookies(cookies)
                log.info("signed in (%d youtube.com cookies stored DPAPI-encrypted)", len(cookies))
                linked, link_err = self._connect_auto_link(w, closed)
                try:
                    w.destroy()
                except Exception:  # noqa: BLE001
                    pass
                self.player.toast(_("Вы вошли"))
                if not linked and link_err == "disallowed_useragent":
                    # Google refuses OAuth in an embedded view: one system-browser fallback, still tied to the
                    # same Google account by the user's choice in the browser.
                    self.player.toast(_("Подтвердите вход в Google в браузере…"))
                    self.connect_google_start()
                self._focus_window()
                self._probe_premium()
                break
        finally:
            self._login_window = None

    def _connect_auto_link(self, window, cancel: threading.Event) -> tuple[bool, str]:
        """Create/link the Connect account from the Google account that just signed into YouTube.

        The sealed window still holds that Google session, so the OIDC request (``flow="implicit"``) can usually
        run in it silently (``prompt=none``); if Google asks for consent, the same window shows it once.
        Only the signed ID token is sent to the broker — the YouTube cookies never leave the app. If Google refuses
        OAuth in an embedded view (``disallowed_useragent`` / ``/signin/rejected``), the watcher aborts immediately
        so the caller can run the system-browser fallback.
        If a link already exists for a *different* Google identity, the old device is revoked and the new one is
        linked (the account follows the YouTube login).
        """
        from .connect import google_signin
        from .i18n import LANG

        if not google_signin.client_id():
            return False, "not_configured"
        if self._connect_linking:
            return False, "busy"
        self._connect_linking = True
        self._google_login = {"state": "waiting", "error": "", "action": "auto"}
        last_error = ""
        outcome = "unknown"

        def open_in_window(url: str) -> bool:
            # pywebview window calls from this watcher thread already drive the login flow in production;
            # guard against a window the user just closed.
            try:
                if cancel.is_set():
                    return False
                window.load_url(url)
                return True
            except Exception:  # noqa: BLE001 - the user may have closed the login window
                return False

        def attempt(prompt: str, timeout: float, nonce: str) -> str | None:
            nonlocal last_error
            attempt_cancel = threading.Event()
            done_evt = threading.Event()
            blocked = threading.Event()

            def watch_url() -> None:
                while not done_evt.is_set():
                    if cancel.is_set():
                        attempt_cancel.set()
                        return
                    if hasattr(window, "get_current_url"):
                        try:
                            url = str(window.get_current_url() or "").lower()
                        except Exception:  # noqa: BLE001
                            url = ""
                        if "disallowed_useragent" in url or "/signin/rejected" in url:
                            blocked.set()
                            attempt_cancel.set()
                            return
                    done_evt.wait(0.25)

            threading.Thread(target=watch_url, name="connect-autolink-watch", daemon=True).start()
            try:
                return google_signin.sign_in(lang=LANG, timeout=timeout, cancel=attempt_cancel,
                                             open_browser=open_in_window, prompt=prompt, flow="implicit", nonce=nonce)
            except google_signin.SignInError as e:
                last_error = "disallowed_useragent" if blocked.is_set() else str(e)
                log.info("connect-autolink: prompt=%s outcome=%s", prompt, last_error or "cancelled")
                return None
            finally:
                done_evt.set()

        try:
            challenge = self.connect.request_auth_challenge("sign_in")
            token = attempt("none", 12, challenge)
            if token is None and last_error in ("interaction_required", "consent_required",
                                                "login_required", "account_selection_required"):
                token = attempt("consent", 180, challenge)
            if token is None:
                outcome = last_error or "cancelled"
                self._google_login = {"state": "error" if last_error and last_error != "cancelled" else "idle",
                                      "error": last_error[:200], "action": "auto"}
                log.info("connect-autolink: outcome=%s (no token)", outcome)
                return False, last_error
            try:
                claims = google_signin._claims(token)
                sub = str(claims.get("sub") or "")
            except google_signin.SignInError:
                sub = ""
            stored = self.connect.google_sub
            if self.connect.linked:
                if stored and sub and stored != sub:
                    log.info("connect-autolink: outcome=relink (google identity changed)")
                    self.connect.login_google_token(token, challenge)
                    self.connect.note_google_sub(sub)
                    outcome = "relinked"
                    self._google_login = {"state": "done", "error": "", "action": "auto"}
                    return True, ""
                if not stored and sub:
                    self.connect.note_google_sub(sub)
                outcome = "already_linked"
                log.info("connect-autolink: outcome=already_linked")
                self._google_login = {"state": "done", "error": "", "action": "auto"}
                return True, ""
            self.connect.login_google_token(token, challenge)
            if sub:
                self.connect.note_google_sub(sub)
            outcome = "linked"
            self._google_login = {"state": "done", "error": "", "action": "auto"}
            try:
                yt_name = (self.provider.account_info() or {}).get("name")
                g_name = (self.connect.status().get("profile") or {}).get("name")
                if yt_name and g_name and yt_name != g_name:
                    log.info("connect-autolink: youtube profile differs from google profile (brand account?)")
            except Exception:  # noqa: BLE001 - informational only
                pass
            log.info("connect-autolink: outcome=linked")
            return True, ""
        except Exception as e:  # noqa: BLE001 - the YouTube login itself already succeeded
            outcome = str(e) or type(e).__name__
            log.info("connect-autolink: outcome=error %s", outcome[:120])
            self._google_login = {"state": "error", "error": str(e)[:200], "action": "auto"}
            return False, str(e)
        finally:
            self._connect_linking = False

    def _probe_premium(self) -> None:
        """Find out at once whether the account gets the 256 kbps formats (never from the current track: a cover
        or a plain upload has none even for Premium)."""

        def work() -> None:
            try:
                log.info("premium formats offered: %s", self.provider.probe_premium())
            except Exception as e:  # noqa: BLE001
                log.warning("premium probe: %s", e)

        threading.Thread(target=work, name="premium-probe", daemon=True).start()

    def _focus_window(self) -> None:
        try:
            if self.window is not None:
                self.window.restore()
                self.window.show()
        except Exception:  # noqa: BLE001
            pass

    # -- xMusic Connect: Sign in with Google (system browser, token back on 127.0.0.1) ---------------------------------
    def connect_google_start(self, action: str = "sign_in") -> dict:
        """``sign_in``: create / open the Connect account. ``delete``: a fresh Google sign-in, then delete the account."""
        from .connect import google_signin
        from .i18n import LANG

        if not google_signin.client_id():
            return {"error": _("Вход через Google для Connect ещё не настроен")}
        state = getattr(self, "_google_login", None)
        if state and state.get("state") == "waiting":
            return {"ok": True}
        cancel = threading.Event()
        self._google_cancel = cancel
        self._google_login = {"state": "waiting", "error": "", "action": action}

        def work() -> None:
            try:
                op = "delete" if action == "delete" else "sign_in"
                challenge = self.connect.request_auth_challenge(op)
                token = google_signin.sign_in(lang=LANG, cancel=cancel, nonce=challenge)
                try:
                    sub = str(google_signin._claims(token).get("sub") or "")
                except google_signin.SignInError:
                    sub = ""
                if action == "delete":
                    self.connect.delete_account(token, challenge)
                    self._google_login = {"state": "done", "error": "", "action": action}
                    self.player.toast(_("Данные синхронизации удалены"))
                    return
                self.connect.login_google_token(token, challenge)
                if sub:
                    self.connect.note_google_sub(sub)
                self._google_login = {"state": "done", "error": "", "action": action}
                self.player.toast(_("Синхронизация с Google включена"))
            except Exception as e:  # noqa: BLE001 - shown in the Connect card
                msg = "" if cancel.is_set() else str(e) or type(e).__name__
                log.info("Connect Google sign-in: %s", msg or "cancelled")
                self._google_login = {"state": "error" if msg else "idle", "error": msg[:200]}

        threading.Thread(target=work, name="connect-google-login", daemon=True).start()
        return {"ok": True}

    def connect_google_state(self) -> dict:
        from .connect import google_signin

        st = dict(getattr(self, "_google_login", None) or {"state": "idle", "error": ""})
        st["available"] = bool(google_signin.client_id())
        return st

    def connect_google_cancel(self) -> None:
        cancel = getattr(self, "_google_cancel", None)
        if cancel is not None:
            cancel.set()

    # -- QR E2E handoff of YouTube Music session to phone -------------------------------------------------------
    def create_yt_sync_qr(self) -> dict:
        import os
        import secrets
        from .qr import qr_svg, yt_sync_uri

        if not self.provider.signed_in:
            raise RuntimeError(_("Сначала войдите в YouTube Music на ПК"))
        if not (self.connect.connected and self.connect.device_id):
            raise RuntimeError(_("Синхронизация устройств не подключена"))
        sid = secrets.token_urlsafe(16)
        key = os.urandom(32)
        ttl = 180
        uri = yt_sync_uri(self.connect.device_id, sid, key)
        svg = qr_svg(uri)
        with self._yt_sync_lock:
            self._yt_sync_offer = {"sid": sid, "key": key, "expires": time.monotonic() + ttl,
                                   "sent": False, "done": False, "error": ""}
        return {"svg": svg, "expiresIn": ttl, "sid": sid}

    def yt_sync_qr_state(self) -> dict:
        with self._yt_sync_lock:
            offer = self._yt_sync_offer
            if offer is None:
                return {"active": False, "sent": False, "done": False, "remaining": 0, "error": ""}
            rem = max(0, int(offer["expires"] - time.monotonic()))
            active = not offer["done"] and not offer["error"] and rem > 0
            return {"active": active, "sent": bool(offer["sent"]), "done": bool(offer["done"]),
                    "remaining": rem, "error": str(offer["error"])}

    def cancel_yt_sync_qr(self) -> None:
        with self._yt_sync_lock:
            self._yt_sync_offer = None

    def _on_yt_sync_req(self, msg: dict) -> None:
        import hmac
        from .providers.ytmusic import cookie_header
        from .qr import seal_yt_sync

        from_did = str(msg.get("from") or "")
        req_id = msg.get("id")
        sid = str(msg.get("sid") or "")
        challenge = str(msg.get("challenge") or "")
        if not from_did or not challenge:
            return
        key: bytes | None = None
        with self._yt_sync_lock:
            offer = self._yt_sync_offer
            if (
                offer is None
                or offer["sent"]
                or offer["done"]
                or time.monotonic() >= offer["expires"]
                or not hmac.compare_digest(str(offer["sid"]), sid)
            ):
                self.connect.send_yt_sync_res(from_did, req_id, sid, error="expired")
                return
            key = offer["key"]
            offer["sent"] = True
            offer["key"] = b""

        cookies = self.auth.session.load()
        header = cookie_header(cookies) if isinstance(cookies, list) else ""
        if "__Secure-3PAPISID=" not in header and "SAPISID=" not in header:
            self.connect.send_yt_sync_res(from_did, req_id, sid, error="not_signed_in")
            return
        nonce, ct = seal_yt_sync(key, sid, self.connect.device_id or "", from_did, challenge, header)
        self.connect.send_yt_sync_res(from_did, req_id, sid, nonce=nonce, ct=ct)
        self.player.toast(_("Сессия YouTube Music передана на телефон"))

    def _on_yt_sync_ack(self, msg: dict) -> None:
        import hmac

        sid = str(msg.get("sid") or "")
        ok = bool(msg.get("ok"))
        err = str(msg.get("error") or "")
        with self._yt_sync_lock:
            offer = self._yt_sync_offer
            if offer is None or not hmac.compare_digest(str(offer["sid"]), sid):
                return
            if ok:
                offer["done"] = True
                offer["error"] = ""
            else:
                offer["error"] = err or "save_failed"
        if ok:
            self.player.toast(_("Сессия YouTube Music сохранена на телефоне"))
        else:
            self.player.toast(_("Телефон не смог сохранить сессию: {e}", e=err or "save_failed"), "error")

    def sign_out(self) -> None:
        self.auth.session.delete()
        self.provider.set_cookies(None)
        if self.connect.linked:
            try:
                self.connect.sign_out()
            except Exception as e:  # noqa: BLE001
                log.debug("connect sign_out: %s", e)
        self.player.toast(_("Вы вышли"))

    def on_session_failure(self) -> None:
        """YouTube no longer accepts the session (signed out elsewhere, password changed)."""
        self.auth.session.delete()
        self.provider.set_cookies(None)
        self.player.toast(_("Вход слетел — войдите снова"), "warn")


LOGIN_URL = (
    "https://accounts.google.com/ServiceLogin?ltmpl=music&service=youtube&passive=true"
    "&continue=https%3A%2F%2Fwww.youtube.com%2Fsignin%3Faction_handle_signin%3Dtrue%26app%3Ddesktop"
    "%26next%3Dhttps%253A%252F%252Fmusic.youtube.com%252F"
)


def is_google_host(host: str) -> bool:
    """accounts.google.com, *.google.<tld> (sign-in, consent, passkeys) and *.youtube.com."""
    import re

    host = host.lower().rstrip(".")
    return bool(re.fullmatch(r"(?:[a-z0-9-]+\.)*google\.(?:com|[a-z]{2,3}(?:\.[a-z]{2})?)", host)
                or re.fullmatch(r"(?:[a-z0-9-]+\.)*youtube\.com", host))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="xmusic")
    parser.add_argument("--debug", action="store_true", help="dev tools and verbose log")
    parser.add_argument("--after-update", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    _setup_logging(args.debug)
    # After an update the old window may still be closing: wait for it instead of quitting.
    deadline = time.monotonic() + (60 if args.after_update else 0)
    while not _single_instance():
        if time.monotonic() >= deadline:
            log.info("xMusic is already running")
            return 0
        time.sleep(0.5)
    log.info("xMusic %s starting", __version__)
    App(debug=args.debug, resume=args.after_update).run()
    return 0
