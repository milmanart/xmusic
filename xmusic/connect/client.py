"""xMusic Connect WebSocket client (docs/ARCHITECTURE.md §6, proto 1).

Runs an asyncio loop in a dedicated daemon thread so the UI, audio callback and player never block on network I/O.
Credentials (256-bit device token, device_id, account_id) stay DPAPI-encrypted in ``%APPDATA%\\xMusic\\connect.bin``.
"""
from __future__ import annotations

import asyncio
import json
import logging
import os
import platform
import random
import socket
import ssl
import threading
import time
from pathlib import Path
from typing import Any, Callable
from urllib.parse import urlparse

import websockets
from websockets.exceptions import ConnectionClosed

from .. import __version__
from ..paths import config_dir
from ..secure_store import SecretFile
from ..settings import Settings

log = logging.getLogger(__name__)

PROTO = 1
CLOCK_SYNC_INTERVAL_S = 600.0
CHECKPOINT_INTERVAL_S = 30.0
RECONNECT_DELAYS = (0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 30.0)


def _local_ms() -> int:
    return time.time_ns() // 1_000_000


def _ws_connect_kwargs(url: str) -> dict[str, Any]:
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    kw: dict[str, Any] = {
        "user_agent_header": f"xMusic/{__version__} (windows)",
        "max_size": 256 * 1024,
        "ping_interval": 30,
        "ping_timeout": 30,
        "open_timeout": 12,
    }
    if host in ("127.0.0.1", "localhost", "::1"):
        kw["proxy"] = None
    if parsed.scheme == "wss":
        kw["ssl"] = ssl.create_default_context()
    return kw


class ConnectError(RuntimeError):
    def __init__(self, code: str, message: str = "") -> None:
        self.code = code
        super().__init__(message or code)


class ConnectClient:
    def __init__(
        self,
        settings: Settings,
        *,
        on_cmd: Callable[[str, dict], tuple[bool, str | None]] | None = None,
        on_yield: Callable[[], dict] | None = None,
        on_take: Callable[[dict, dict, bool], None] | None = None,
        on_remote_state: Callable[[dict, dict | None], None] | None = None,
        on_rtc: Callable[[dict], None] | None = None,
        on_yt_sync: Callable[[dict], None] | None = None,
        on_toast: Callable[[str, str], None] | None = None,
        caps_provider: Callable[[], dict] | None = None,
        device_name: str | None = None,
        secret_path: Path | None = None,
    ) -> None:
        self.settings = settings
        self._on_cmd = on_cmd
        self._on_yield = on_yield
        self._on_take = on_take
        self._on_remote_state = on_remote_state
        self._on_rtc = on_rtc
        self._on_yt_sync = on_yt_sync
        self._on_toast = on_toast
        self._caps_provider = caps_provider
        self._override_name = device_name

        self._secret = SecretFile(secret_path or (config_dir() / "connect.bin"))
        self._creds: dict[str, Any] = self._load_creds()

        self._lock = threading.RLock()
        self._loop: asyncio.AbstractEventLoop | None = None
        self._loop_ready = threading.Event()
        self._thread: threading.Thread | None = None
        self._stopping = False
        self._wake_evt: asyncio.Event | None = None
        self._auth_req_evt: asyncio.Event | None = None
        self._pending_auth: tuple[dict, asyncio.Future] | None = None

        self._ws = None
        self._connected = False
        self._ready = False
        self.buffering_clock = False
        self.playback_metadata = False
        self._next_id = 1
        self._pending_rpcs: dict[int | str, asyncio.Future] = {}

        self._account_id: str | None = self._creds.get("account_id")
        self._device_id: str | None = self._creds.get("device_id")
        self._profile: dict[str, Any] = dict(self._creds.get("profile") or {})
        self._google_sub: str | None = self._creds.get("google_sub")
        self._state: dict[str, Any] = {}
        self._queue: dict[str, Any] = {"ver": 0, "context": None, "items": []}
        self._devices: list[dict[str, Any]] = []
        self._host: dict[str, Any] | None = None  # the account's one Focus host, from the broker
        self._host_takeover_pending = False  # switched on here while offline: claim the role on the next hello
        self._on_host_release: Callable[[dict | None], None] | None = None
        self._rev: int = 0
        self._clock_offset_ms: int = 0
        self._last_error: str | None = None
        self._pair_code: dict[str, Any] | None = None

    # -- credentials -----------------------------------------------------------------------------------------------
    def _load_creds(self) -> dict[str, Any]:
        raw = self._secret.load()
        return dict(raw) if isinstance(raw, dict) and raw.get("device_token") else {}

    def _save_creds(self, data: dict[str, Any]) -> None:
        with self._lock:
            self._creds = dict(data)
            self._account_id = data.get("account_id")
            self._device_id = data.get("device_id")
            self._profile = dict(data.get("profile") or {})
            self._google_sub = data.get("google_sub")
        try:
            self._secret.save(data)
        except OSError as e:  # a read-only or full profile must not kill the connect loop
            log.warning("could not save Connect credentials: %s", e)

    def _clear_creds(self) -> None:
        with self._lock:
            self._creds = {}
            self._account_id = None
            self._device_id = None
            self._profile = {}
            self._google_sub = None
            self._state = {}
            self._queue = {"ver": 0, "context": None, "items": []}
            self._devices = []
            self._rev = 0
            self._pair_code = None
        self._secret.delete()

    @property
    def linked(self) -> bool:
        with self._lock:
            return bool(self._creds.get("device_token"))

    @property
    def connected(self) -> bool:
        with self._lock:
            return self._connected and self._ready

    @property
    def google_sub(self) -> str | None:
        with self._lock:
            return self._google_sub

    def note_google_sub(self, sub: str | None) -> None:
        """Remember which Google identity this link belongs to (local comparison only; the broker verifies)."""
        with self._lock:
            self._google_sub = str(sub) if sub else None
            self._creds["google_sub"] = self._google_sub
            creds_to_save = dict(self._creds)
        try:
            self._secret.save(creds_to_save)
        except OSError as e:
            log.warning("could not save Connect credentials: %s", e)

    @property
    def device_id(self) -> str | None:
        with self._lock:
            return self._device_id

    @property
    def account_id(self) -> str | None:
        with self._lock:
            return self._account_id

    @property
    def clock_offset_ms(self) -> int:
        with self._lock:
            return self._clock_offset_ms

    def server_now_ms(self) -> int:
        return _local_ms() + self.clock_offset_ms

    @property
    def is_active_device(self) -> bool:
        with self._lock:
            if not (self._connected and self._ready and self._device_id):
                return False
            active = self._state.get("active_device_id")
            return active == self._device_id

    @property
    def is_remote_active(self) -> bool:
        with self._lock:
            if not (self._connected and self._ready and self._device_id):
                return False
            active = self._state.get("active_device_id")
            if not active or active == self._device_id:
                return False
            dev = next((d for d in self._devices if d.get("device_id") == active), None)
            return bool(dev and dev.get("online"))

    def remote_device(self) -> dict[str, Any] | None:
        with self._lock:
            active = self._state.get("active_device_id")
            if not active or active == self._device_id:
                return None
            return next((dict(d) for d in self._devices if d.get("device_id") == active), None)

    def interpolated_position_ms(self) -> int:
        with self._lock:
            pos = int(self._state.get("position_ms") or 0)
            if self._state.get("is_playing") and not self._state.get("is_buffering"):
                pos += max(0, self.server_now_ms() - int(self._state.get("server_ts") or self.server_now_ms()))
            return max(0, pos)

    def snapshot_remote(self) -> tuple[dict[str, Any], dict[str, Any]]:
        with self._lock:
            return dict(self._state), {
                "ver": self._queue.get("ver") or 0,
                "context": self._queue.get("context"),
                "items": [dict(it) for it in (self._queue.get("items") or [])],
            }

    def devices_snapshot(self) -> list[dict[str, Any]]:
        with self._lock:
            return [dict(d) for d in self._devices]

    def set_rtc_handler(self, fn: Callable[[dict], None] | None) -> None:
        self._on_rtc = fn

    def set_yt_sync_handler(self, fn: Callable[[dict], None] | None) -> None:
        self._on_yt_sync = fn

    def set_host_release_handler(self, fn: Callable[[dict | None], None] | None) -> None:
        """Called (on its own thread) when the broker switches this device's Focus host role off."""
        self._on_host_release = fn

    def set_caps_provider(self, fn: Callable[[], dict] | None) -> None:
        self._caps_provider = fn

    def device_info(self) -> dict[str, str]:
        name = (self._override_name or self.settings.connect_device_name or socket.gethostname() or "Windows PC").strip()
        model = platform.machine() or "x86_64"
        return {
            "name": name[:64],
            "platform": "windows",
            "model": f"Windows {platform.release()} ({model})"[:80],
            "app_version": str(__version__)[:32],
        }

    def current_caps(self) -> dict[str, Any]:
        extra = self._caps_provider() if self._caps_provider else {}
        return {
            "playback": True,
            "gpu_host": bool(self.settings.connect_gpu_host),
            "host_available": bool(extra.get("host_available", self.settings.connect_gpu_host)),
            "host_load": float(extra.get("host_load", 0.0)),
            "npu": False,
        }

    def status(self) -> dict[str, Any]:
        with self._lock:
            active_id = self._state.get("active_device_id")
            remote = self.is_remote_active
            rem_dev = self.remote_device() if remote else None
            return {
                "linked": bool(self._creds.get("device_token")),
                "connected": bool(self._connected and self._ready),
                "deviceId": self._device_id,
                "accountId": self._account_id,
                "activeDeviceId": active_id,
                "isRemote": remote,
                "remoteDevice": rem_dev,
                "profile": dict(self._profile),
                "devices": [dict(d) for d in self._devices],
                "host": dict(self._host) if self._host else None,
                "clockOffsetMs": self._clock_offset_ms,
                "pairCode": dict(self._pair_code) if self._pair_code else None,
                "error": self._last_error,
            }

    # -- lifecycle -------------------------------------------------------------------------------------------------
    def start(self) -> None:
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return
            self._stopping = False
            self._loop_ready.clear()
            self._thread = threading.Thread(target=self._run_thread, name="xmusic-connect", daemon=True)
            self._thread.start()
        self._loop_ready.wait(timeout=5.0)

    def stop(self) -> None:
        self._stopping = True
        loop = self._loop
        if loop is not None and not loop.is_closed():
            def _shutdown() -> None:
                if self._ws is not None:
                    asyncio.ensure_future(self._ws.close(1000, "client closing"))
                if self._wake_evt is not None:
                    self._wake_evt.set()
                if self._auth_req_evt is not None:
                    self._auth_req_evt.set()

            try:
                loop.call_soon_threadsafe(_shutdown)
            except RuntimeError:
                pass
        t = self._thread
        if t is not None and t.is_alive():
            t.join(timeout=3.0)

    def _run_thread(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        self._loop = loop
        self._wake_evt = asyncio.Event()
        self._publish_lock = asyncio.Lock()
        self._auth_req_evt = asyncio.Event()
        self._loop_ready.set()
        try:
            loop.run_until_complete(self._main_loop())
        finally:
            pending = asyncio.all_tasks(loop)
            for task in pending:
                task.cancel()
            if pending:
                loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
            loop.close()

    def _call_async(self, coro, timeout: float = 15.0):
        self.start()
        loop = self._loop
        if loop is None:
            raise RuntimeError("connect loop not running")
        fut = asyncio.run_coroutine_threadsafe(coro, loop)
        return fut.result(timeout=timeout)

    def _next_msg_id(self) -> int:
        with self._lock:
            mid = self._next_id
            self._next_id += 1
            return mid

    async def _send_raw(self, obj: dict) -> None:
        ws = self._ws
        if ws is None:
            raise ConnectError("offline", "not connected")
        await asyncio.wait_for(ws.send(json.dumps(obj, ensure_ascii=False, separators=(",", ":"))), timeout=5.0)

    async def _rpc(self, obj: dict, timeout: float = 10.0) -> dict:
        mid = self._next_msg_id()
        obj = {**obj, "id": mid}
        loop = asyncio.get_running_loop()
        fut = loop.create_future()
        self._pending_rpcs[mid] = fut
        try:
            await self._send_raw(obj)
            res = await asyncio.wait_for(fut, timeout=timeout)
        finally:
            self._pending_rpcs.pop(mid, None)
        if res.get("t") == "error":
            if isinstance(res.get("state"), dict):
                with self._lock:
                    self._state = dict(res["state"])
                    self._rev = int(self._state.get("rev") or self._rev)
            raise ConnectError(str(res.get("code") or "error"), str(res.get("message") or res.get("code") or "error"))
        return res

    # -- main session & reconnect loop -----------------------------------------------------------------------------
    async def _main_loop(self) -> None:
        attempt = 0
        while not self._stopping:
            pending = self._pending_auth
            token = self._creds.get("device_token")
            if pending is None and not token:
                self._auth_req_evt.clear()
                if self._pending_auth is None and not self._creds.get("device_token") and not self._stopping:
                    await self._auth_req_evt.wait()
                continue

            url = (self.settings.connect_url or "").strip()
            if not url:
                await asyncio.sleep(1.0)
                continue

            auth_msg = None
            auth_fut = None
            if pending is not None:
                auth_msg, auth_fut = pending
                self._pending_auth = None

            fatal_stop = False
            try:
                async with websockets.connect(url, **_ws_connect_kwargs(url)) as ws:
                    self._ws = ws
                    with self._lock:
                        self._connected = True
                        self._ready = False
                        self._last_error = None

                    # 1. Authenticate
                    reader_task = asyncio.create_task(self._reader_loop(ws))
                    try:
                        if auth_msg is not None:
                            ok_msg = await self._rpc({**auth_msg, "device": self.device_info()}, timeout=12.0)
                            creds = {
                                "account_id": ok_msg["account_id"],
                                "device_id": ok_msg["device_id"],
                                "device_token": ok_msg.get("device_token") or self._creds.get("device_token"),
                                "profile": self._profile,
                            }
                            self._save_creds(creds)
                        else:
                            ok_msg = await self._rpc({"t": "auth.token", "token": token}, timeout=12.0)
                            with self._lock:
                                self._account_id = ok_msg.get("account_id")
                                self._device_id = ok_msg.get("device_id")

                        # 2. Hello -> Welcome
                        hello = {"t": "hello", "proto": PROTO, "device": self.device_info(), "caps": self.current_caps()}
                        if self._host_takeover_pending and self.settings.connect_gpu_host:
                            hello["host_takeover"] = True
                        welcome = await self._rpc(hello, timeout=12.0)
                        self._host_takeover_pending = False
                        self._apply_welcome(welcome)
                        # Only a session that got past auth and hello counts as a fresh start: a broker that accepts
                        # the socket and then rejects/close it must back off, not reconnect twice a second.
                        attempt = 0
                        await self._sync_clock()
                        if auth_fut is not None and not auth_fut.done():
                            auth_fut.set_result({"ok": True, "account_id": self._account_id, "device_id": self._device_id})

                        # 3. Periodic clock calibration until disconnected
                        clock_task = asyncio.create_task(self._periodic_clock())
                        try:
                            await reader_task
                        finally:
                            clock_task.cancel()
                            await asyncio.gather(clock_task, return_exceptions=True)
                    except Exception as e:
                        if auth_fut is not None and not auth_fut.done():
                            auth_fut.set_exception(e)
                        if not reader_task.done():
                            reader_task.cancel()
                            await asyncio.gather(reader_task, return_exceptions=True)
                        raise
            except ConnectError as e:
                with self._lock:
                    self._last_error = str(e)
                if e.code in ("bad_token",):
                    self._clear_creds()
                    fatal_stop = True
                log.warning("connect auth failed (%s): %s", e.code, e)
            except ConnectionClosed as e:
                if e.code in (4001, 4002):
                    log.info("connect device removed/account deleted (%d)", e.code)
                    self._clear_creds()
                    fatal_stop = True
                elif not self._stopping:
                    with self._lock:
                        self._last_error = f"closed ({e.code})"
                    log.info("connect disconnected: %s", e)
            except asyncio.CancelledError:
                break
            except Exception as e:  # noqa: BLE001
                with self._lock:
                    self._last_error = str(e)
                if not self._stopping:
                    log.warning("connect error: %s", e)
            finally:
                self._ws = None
                with self._lock:
                    self._connected = False
                    self._ready = False
                    self._devices = []
                for fut in list(self._pending_rpcs.values()):
                    if not fut.done():
                        fut.set_exception(ConnectError("disconnected", "connection lost"))
                self._pending_rpcs.clear()

            if self._stopping:
                break
            if fatal_stop or not self._creds.get("device_token"):
                attempt = 0
                continue
            base = RECONNECT_DELAYS[min(attempt, len(RECONNECT_DELAYS) - 1)]
            attempt += 1
            delay = base + random.uniform(0.0, min(0.5, base * 0.2))
            self._wake_evt.clear()
            try:
                await asyncio.wait_for(self._wake_evt.wait(), timeout=delay)
            except asyncio.TimeoutError:
                pass

    async def _periodic_clock(self) -> None:
        while True:
            await asyncio.sleep(CLOCK_SYNC_INTERVAL_S)
            try:
                await self._sync_clock()
            except Exception as e:  # noqa: BLE001
                log.debug("clock resync failed: %s", e)

    async def _sync_clock(self) -> None:
        best_rtt: int | None = None
        best_offset = self._clock_offset_ms
        for _i in range(5):
            c0 = _local_ms()
            res = await self._rpc({"t": "time", "c0": c0}, timeout=5.0)
            c3 = _local_ms()
            s1 = int(res["s1"])
            s2 = int(res["s2"])
            rtt = max(0, (c3 - c0) - max(0, s2 - s1))
            offset = ((s1 - c0) + (s2 - c3)) // 2
            if best_rtt is None or rtt < best_rtt:
                best_rtt = rtt
                best_offset = offset
        with self._lock:
            self._clock_offset_ms = best_offset

    async def _reader_loop(self, ws) -> None:
        async for raw in ws:
            if not isinstance(raw, str):
                continue
            try:
                msg = json.loads(raw)
            except ValueError:
                continue
            if not isinstance(msg, dict):
                continue
            t = msg.get("t")
            re_id = msg.get("re")
            if re_id is not None and re_id in self._pending_rpcs:
                fut = self._pending_rpcs.get(re_id)
                if fut is not None and not fut.done():
                    fut.set_result(msg)
                continue
            self._handle_push(t, msg)

    def _apply_welcome(self, msg: dict) -> None:
        with self._lock:
            self._account_id = msg.get("account_id") or self._account_id
            self._device_id = msg.get("device_id") or self._device_id
            self._profile = dict(msg.get("profile") or {})
            self.buffering_clock = msg.get("buffering_clock") is True
            self.playback_metadata = msg.get("playback_metadata") is True
            if isinstance(msg.get("state"), dict):
                self._state = dict(msg["state"])
                self._rev = int(self._state.get("rev") or 0)
            if isinstance(msg.get("queue"), dict):
                self._queue = dict(msg["queue"])
            if isinstance(msg.get("devices"), list):
                self._devices = list(msg["devices"])
            self._host = dict(msg["host"]) if isinstance(msg.get("host"), dict) else None
            self._ready = True
            if self._creds.get("device_token"):
                self._creds["profile"] = dict(self._profile)
                creds_to_save = dict(self._creds)
            else:
                creds_to_save = None
        if creds_to_save is not None:
            try:
                self._secret.save(creds_to_save)
            except OSError as e:  # welcome must still apply even if the profile cannot be written
                log.warning("could not save Connect credentials: %s", e)
        if self._on_remote_state:
            self._on_remote_state(dict(self._state), dict(self._queue))

    def _handle_push(self, t: str | None, msg: dict) -> None:
        if t == "devices":
            with self._lock:
                self._devices = list(msg.get("devices") or [])
                self._host = dict(msg["host"]) if isinstance(msg.get("host"), dict) else None
            if self._on_remote_state:
                self._on_remote_state(dict(self._state), None)
        elif t == "state":
            st = msg.get("state")
            if isinstance(st, dict):
                with self._lock:
                    self._state = dict(st)
                    self._rev = int(st.get("rev") or self._rev)
                if self._on_remote_state:
                    self._on_remote_state(dict(st), None)
        elif t == "queue":
            q = msg.get("queue")
            if isinstance(q, dict):
                with self._lock:
                    self._queue = dict(q)
                if self._on_remote_state and self._state.get("active_device_id") != self._device_id:
                    self._on_remote_state(dict(self._state), dict(q))
        elif t == "host.release":
            host = dict(msg["host"]) if isinstance(msg.get("host"), dict) else None
            with self._lock:
                self._host = host
            log.info("connect: this device is no longer the Focus host")
            if self._on_host_release:
                threading.Thread(target=self._on_host_release, args=(host,), name="connect-host-release",
                                 daemon=True).start()
        elif t == "cmd":
            threading.Thread(target=self._exec_cmd, args=(msg,), name="connect-cmd", daemon=True).start()
        elif t == "yield":
            threading.Thread(target=self._exec_yield, args=(msg,), name="connect-yield", daemon=True).start()
        elif t == "take":
            st = dict(msg.get("state") or {})
            q = dict(msg.get("queue") or {})
            play = bool(msg.get("play", True))
            with self._lock:
                self._state = st
                self._rev = int(st.get("rev") or self._rev)
                if q:
                    self._queue = q
            if self._on_take:
                threading.Thread(target=self._on_take, args=(st, q, play), name="connect-take", daemon=True).start()
        elif t in ("rtc.offer", "rtc.answer", "rtc.ice", "rtc.close"):
            if self._on_rtc:
                self._on_rtc(msg)
        elif t == "yt.sync.req":
            if self._on_yt_sync:
                threading.Thread(target=self._on_yt_sync, args=(msg,), name="connect-yt-sync", daemon=True).start()

    def _exec_cmd(self, msg: dict) -> None:
        ok, err = False, "unsupported"
        if self._on_cmd:
            try:
                ok, err = self._on_cmd(str(msg.get("action") or ""), dict(msg.get("args") or {}))
            except Exception as e:  # noqa: BLE001
                ok, err = False, str(e)[:200]
        reply = {"t": "cmd.result", "re": msg.get("id"), "to": msg.get("from"), "ok": bool(ok)}
        if err and not ok:
            reply["error"] = str(err)[:200]
        loop = self._loop
        if loop and not loop.is_closed():
            asyncio.run_coroutine_threadsafe(self._safe_send(reply), loop)

    def _exec_yield(self, msg: dict) -> None:
        patch = {"is_playing": False}
        if self._on_yield:
            try:
                res = self._on_yield()
                if isinstance(res, dict):
                    patch.update(res)
            except Exception as e:  # noqa: BLE001
                log.warning("yield handler failed: %s", e)
        loop = self._loop
        if loop and not loop.is_closed():
            msg_out: dict[str, Any] = {
                "t": "yielded",
                "xfer": msg.get("xfer"),
                "position_ms": int(patch.get("position_ms") or 0),
            }
            if "track_id" in patch:
                msg_out["track_id"] = patch["track_id"]
            if "index" in patch:
                msg_out["index"] = patch["index"]
            if isinstance(patch.get("queue"), dict):
                msg_out["queue"] = patch["queue"]
            asyncio.run_coroutine_threadsafe(self._safe_send(msg_out), loop)

    async def _safe_send(self, obj: dict) -> None:
        try:
            await self._send_raw(obj)
        except Exception:  # noqa: BLE001
            pass

    def send_yt_sync_res(
        self, to: str, re_id, sid: str, *, nonce: str | None = None, ct: str | None = None, error: str | None = None,
    ) -> None:
        loop = self._loop
        if not self.connected or loop is None or loop.is_closed():
            return
        msg: dict[str, Any] = {"t": "yt.sync.res", "to": to, "re": re_id, "sid": sid}
        if error:
            msg["error"] = str(error)[:64]
        else:
            msg["nonce"] = nonce
            msg["ct"] = ct
        asyncio.run_coroutine_threadsafe(self._safe_send(msg), loop)

    # -- public synchronous API ------------------------------------------------------------------------------------
    def _authenticate(self, auth_payload: dict) -> dict:
        self.start()
        loop = self._loop
        assert loop is not None

        async def _submit() -> dict:
            fut = loop.create_future()
            self._pending_auth = (auth_payload, fut)
            if self._ws is not None:
                await self._ws.close(1000, "re-auth")
            self._auth_req_evt.set()
            self._wake_evt.set()
            return await fut

        return self._call_async(_submit(), timeout=18.0)

    def pair_with_code(self, code: str) -> dict:
        clean = "".join(ch for ch in str(code or "") if ch.isdigit())
        # 6 digits for older brokers, 8 now (item 23 of the review): accept both instead of refusing a valid code.
        if not 6 <= len(clean) <= 8:
            raise ConnectError("bad_code", "Code must be 6 to 8 digits")
        return self._authenticate({"t": "auth.pair", "code": clean})

    def login_google_token(self, id_token: str) -> dict:
        tok = str(id_token or "").strip()
        if not tok:
            raise ConnectError("bad_google_token", "Empty token")
        return self._authenticate({"t": "auth.google", "id_token": tok})

    def create_pair_code(self) -> dict:
        if not self.connected:
            raise ConnectError("offline", "Not connected")
        res = self._call_async(self._rpc({"t": "pair.create"}, timeout=8.0), timeout=10.0)
        info = {"code": res["code"], "expiresTs": res["expires_ts"]}
        with self._lock:
            self._pair_code = info
        return info

    def revoke_device(self, device_id: str) -> dict:
        if not self.connected:
            raise ConnectError("offline", "Not connected")
        self_revoke = device_id == self.device_id
        res = self._call_async(self._rpc({"t": "device.revoke", "device_id": device_id}, timeout=8.0), timeout=10.0)
        if self_revoke:
            self._clear_creds()
        return res

    def delete_account(self, id_token: str) -> dict:
        """Delete the Connect account and everything the broker keeps for it. The broker wants a Google sign-in from
        the last 10 minutes of the same account (a device token alone cannot delete it)."""
        if not self.connected:
            raise ConnectError("offline", "Not connected")
        res = self._call_async(self._rpc({"t": "account.delete", "id_token": str(id_token or "")}, timeout=15.0),
                               timeout=20.0)
        self._clear_creds()
        return res

    def sign_out(self) -> dict:
        did = self.device_id
        if self.connected and did:
            try:
                self.revoke_device(did)
                return {"ok": True}
            except Exception:  # noqa: BLE001
                pass
        self._clear_creds()
        loop = self._loop
        if loop and not loop.is_closed() and self._ws is not None:
            asyncio.run_coroutine_threadsafe(self._ws.close(1000, "sign out"), loop)
        return {"ok": True}

    def update_caps(self, caps_patch: dict | None = None, name: str | None = None, host_takeover: bool = False) -> None:
        """Send this device's caps. `host_takeover`: the user switched hosting on here, so the role moves to this
        device (the broker keeps one Focus host per account and tells the old one to stop)."""
        if host_takeover:
            self._host_takeover_pending = True  # cleared by the next successful send or hello
        if not self.connected:
            return
        msg: dict[str, Any] = {"t": "device.update", "caps": {**self.current_caps(), **(caps_patch or {})}}
        if host_takeover:
            msg["host_takeover"] = True
        if name is not None:
            msg["name"] = str(name)[:64]
        try:
            self._call_async(self._rpc(msg, timeout=6.0), timeout=8.0)
            if host_takeover:
                self._host_takeover_pending = False
        except Exception as e:  # noqa: BLE001
            log.debug("device.update failed: %s", e)

    def publish_state(self, patch: dict[str, Any], queue: dict[str, Any] | None = None) -> None:
        if not self.connected:
            return
        try:
            self._call_async(self._publish_async(patch, queue), timeout=8.0)
        except Exception as e:  # noqa: BLE001
            log.debug("publish_state failed: %s", e)

    def publish_state_async(self, patch: dict[str, Any], queue: dict[str, Any] | None = None) -> None:
        loop = self._loop
        if not self.connected or loop is None or loop.is_closed():
            return
        asyncio.run_coroutine_threadsafe(self._safe_publish(patch, queue), loop)

    async def _safe_publish(self, patch: dict[str, Any], queue: dict[str, Any] | None = None) -> None:
        try:
            await self._publish_async(patch, queue)
        except Exception as e:  # noqa: BLE001
            log.debug("publish_state_async failed: %s", e)

    async def _publish_async(self, patch: dict[str, Any], queue: dict[str, Any] | None = None) -> None:
        async with self._publish_lock:
            for _attempt in range(2):
                msg: dict[str, Any] = {"t": "state.put", "base_rev": self._rev, "patch": patch}
                if queue is not None:
                    msg["queue"] = queue
                try:
                    res = await self._rpc(msg, timeout=6.0)
                    with self._lock:
                        self._rev = int(res.get("rev") or self._rev)
                        self._state = {**self._state, **patch, "rev": self._rev,
                                       "active_device_id": self._device_id, "server_ts": self.server_now_ms()}
                        if queue is not None:
                            self._queue = {"ver": int(self._queue.get("ver") or 0) + 1, **queue}
                    return
                except ConnectError as e:
                    if e.code == "stale_rev":
                        continue
                    return

    def send_cmd(self, action: str, args: dict[str, Any] | None = None) -> dict:
        if not self.connected:
            raise ConnectError("offline", "Not connected")
        return self._call_async(
            self._rpc({"t": "cmd", "action": action, "args": args or {}}, timeout=7.0),
            timeout=9.0,
        )

    def send_cmd_async(self, action: str, args: dict[str, Any] | None = None) -> None:
        loop = self._loop
        if not self.connected or loop is None or loop.is_closed():
            if action == "set_queue" and self._on_cmd and not self.is_remote_active:
                self._on_cmd(action, args or {})
            return

        with self._lock:
            target = self._state.get("active_device_id")
            devices = self._devices

        async def _play_here() -> None:
            if action == "set_queue" and self._on_cmd and not self.is_remote_active:
                await asyncio.to_thread(self._on_cmd, action, args or {})

        async def _run() -> None:
            if not self.is_remote_active:
                await _play_here()
                return
            with self._lock:
                if self._state.get("active_device_id") != target:
                    return
            try:
                await self._rpc({"t": "cmd", "action": action, "args": args or {}}, timeout=7.0)
            except Exception as e:  # noqa: BLE001
                if isinstance(e, ConnectError) and e.code in ("active_offline", "no_active_device"):
                    with self._lock:
                        if self._state.get("active_device_id") == target and self._devices is devices:
                            self._devices = [d for d in devices if d.get("device_id") != target]
                        state = dict(self._state)
                    if self._on_remote_state:
                        self._on_remote_state(state, None)
                    await _play_here()
                    return
                log.warning("connect cmd %s failed: %s", action, e)
                if self._on_toast:
                    self._on_toast(str(e), "warn")

        asyncio.run_coroutine_threadsafe(_run(), loop)

    def transfer(self, to_device_id: str, play: bool = True) -> dict:
        if not self.connected:
            raise ConnectError("offline", "Not connected")
        return self._call_async(
            self._rpc({"t": "transfer", "to": to_device_id, "play": bool(play)}, timeout=8.0),
            timeout=10.0,
        )

    def send_rtc(self, msg_type: str, to: str, sid: str, **payload: Any) -> None:
        loop = self._loop
        if loop is None or loop.is_closed() or not self.connected:
            return
        msg = {"t": msg_type, "to": to, "sid": sid, **payload}
        asyncio.run_coroutine_threadsafe(self._safe_send(msg), loop)
