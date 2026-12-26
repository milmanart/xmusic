"""Windows system media controls (SMTC): the media flyout and its buttons, through the WinRT interop in ctypes.

A desktop app cannot activate SystemMediaTransportControls: it needs ISystemMediaTransportControlsInterop.GetForWindow
for the window's HWND. Everything below is plain COM in the ABI order of the Windows SDK's windows.media.idl, on one STA
thread that owns the object and pumps the messages the button events arrive on.
"""
from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import logging
import queue
import threading
import uuid
from typing import Callable

log = logging.getLogger(__name__)

ole32 = ctypes.windll.ole32
combase = ctypes.windll.combase
kernel32 = ctypes.windll.kernel32
user32 = ctypes.windll.user32

_HRESULT = ctypes.c_long
_COINIT_APARTMENTTHREADED = 0x2
_QS_ALLINPUT = 0x04FF
_WAIT_OBJECT_0 = 0
_WAIT_FAILED = 0xFFFFFFFF
_E_NOINTERFACE = -2147467262

_IID_IUNKNOWN = "00000000-0000-0000-c000-000000000046"
_IID_SMTC = "99FA3FF4-1742-42A6-902E-087D41F965EC"
_IID_INTEROP = "ddb0472d-c911-4a1f-86d9-dc3d71a95f5a"
_IID_MUSIC_PROPERTIES_2 = "00368462-97D3-44B9-B00F-008AFCEFAF18"
# TypedEventHandler<SystemMediaTransportControls, SystemMediaTransportControlsButtonPressedEventArgs>: the interface the
# runtime asks a handler for when it is registered.
_IID_BUTTON_HANDLER = "0557e996-7b23-5bae-aa81-ea0d671143a4"

_BUTTONS = {0: "play", 1: "pause", 2: "stop", 3: "record", 4: "fast_forward", 5: "rewind", 6: "next", 7: "previous",
            8: "channel_up", 9: "channel_down"}

# ISystemMediaTransportControls, in the order of windows.media.idl after IUnknown + IInspectable.
_PUT_PLAYBACK_STATUS = 7
_GET_DISPLAY_UPDATER = 8
_PUT_IS_ENABLED = 11
_PUT_IS_PLAY_ENABLED = 13
_PUT_IS_PAUSE_ENABLED = 17
_PUT_IS_PREVIOUS_ENABLED = 25
_PUT_IS_NEXT_ENABLED = 27
_ADD_BUTTON_PRESSED = 32
_REMOVE_BUTTON_PRESSED = 33
# ISystemMediaTransportControlsDisplayUpdater
_UPDATER_PUT_TYPE = 7
_UPDATER_GET_MUSIC_PROPERTIES = 12
_UPDATER_UPDATE = 17
# IMusicDisplayProperties / IMusicDisplayProperties2
_MUSIC_PUT_TITLE = 7
_MUSIC_PUT_ARTIST = 11
_MUSIC2_PUT_ALBUM_TITLE = 7
# ISystemMediaTransportControlsButtonPressedEventArgs
_ARGS_GET_BUTTON = 6
# MediaPlaybackStatus / MediaPlaybackType
_STATUS_CLOSED, _STATUS_PLAYING, _STATUS_PAUSED = 0, 3, 4
_TYPE_MUSIC = 1


def _guid(text: str):
    return (ctypes.c_ubyte * 16).from_buffer_copy(uuid.UUID(text).bytes_le)


def _call(obj, index: int, restype, *args):
    """One vtable slot; args are (ctypes type, value) pairs after `this`."""
    vtable = ctypes.cast(obj, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
    fn = ctypes.WINFUNCTYPE(restype, ctypes.c_void_p, *[t for t, _ in args])(vtable[index])
    return fn(obj, *[v for _, v in args])


def _checked(hr: int, what: str) -> None:
    if hr != 0:
        raise OSError(f"{what} failed: {hr & 0xFFFFFFFF:#x}")


def _hstring(text: str) -> ctypes.c_void_p:
    handle = ctypes.c_void_p()
    combase.WindowsCreateString.argtypes = [wt.LPCWSTR, wt.UINT, ctypes.POINTER(ctypes.c_void_p)]
    combase.WindowsCreateString.restype = _HRESULT
    # Windows counts UTF-16 code units, not Python code points (an emoji is two units).
    units = len(text.encode("utf-16-le")) // 2
    _checked(combase.WindowsCreateString(text, units, ctypes.byref(handle)), "WindowsCreateString")
    return handle


def _release(ptr) -> None:
    """IUnknown::Release for a pointer this module owns; a null pointer is fine."""
    try:
        if ptr and ptr.value:
            _call(ptr, 2, ctypes.c_ulong)
    except Exception:  # noqa: BLE001 - a failed release must not mask the real work
        pass


def _put_text(obj, index: int, text: str) -> None:
    handle = _hstring(text)
    try:
        _checked(_call(obj, index, _HRESULT, (ctypes.c_void_p, handle)), "put text")
    finally:
        combase.WindowsDeleteString(handle)


class _ButtonHandler:
    """A WinRT TypedEventHandler: IUnknown + Invoke, exactly the four slots of the SDK header."""

    def __init__(self, on_button: Callable[[str], None]) -> None:
        self._on_button = on_button
        self._refs = 1
        self._query = ctypes.WINFUNCTYPE(_HRESULT, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p)(
            self._query_interface)
        self._add = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(self._add_ref)
        self._rel = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(self._release)
        self._inv = ctypes.WINFUNCTYPE(_HRESULT, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p)(self._invoke)
        self._vtable = (ctypes.c_void_p * 4)(*[ctypes.cast(f, ctypes.c_void_p) for f in
                                               (self._query, self._add, self._rel, self._inv)])
        self._field = ctypes.pointer(self._vtable)  # the object's only field: a pointer to the vtable
        self.pointer = ctypes.cast(ctypes.byref(self._field), ctypes.c_void_p)

    def _query_interface(self, this, iid_ptr, out) -> int:
        iid = str(uuid.UUID(bytes_le=ctypes.string_at(iid_ptr, 16)))
        if iid in (_IID_IUNKNOWN, _IID_BUTTON_HANDLER):
            self._refs += 1
            ctypes.cast(out, ctypes.POINTER(ctypes.c_void_p))[0] = this
            return 0
        return _E_NOINTERFACE

    def _add_ref(self, this) -> int:
        self._refs += 1
        return self._refs

    def _release(self, this) -> int:
        self._refs = max(0, self._refs - 1)
        return self._refs

    def _invoke(self, this, sender, args) -> int:
        try:
            button = ctypes.c_int(0)
            if _call(args, _ARGS_GET_BUTTON, _HRESULT, (ctypes.c_void_p, ctypes.byref(button))) == 0:
                name = _BUTTONS.get(button.value)
                if name:
                    self._on_button(name)
        except Exception as e:  # noqa: BLE001 - a COM callback must never raise into the OS
            log.debug("smtc button failed: %s", e)
        return 0


class Smtc:
    """The Windows media flyout for the xMusic window: what plays, and the buttons under it."""

    def __init__(self, hwnd: int, on_button: Callable[[str], None]) -> None:
        self._hwnd = hwnd
        self._handler = _ButtonHandler(on_button)
        self._updates: queue.Queue[tuple[str, str, str, bool]] = queue.Queue()
        kernel32.CreateEventW.argtypes = [ctypes.c_void_p, wt.BOOL, wt.BOOL, wt.LPCWSTR]
        kernel32.CreateEventW.restype = wt.HANDLE
        self._event = wt.HANDLE(kernel32.CreateEventW(None, True, False, None))
        self._stop = threading.Event()
        self._ready = threading.Event()
        self._thread = threading.Thread(target=self._run, name="smtc", daemon=True)
        self._smtc: ctypes.c_void_p | None = None
        self._token = 0
        self._broken = False

    def start(self) -> bool:
        """Returns False when this Windows has no SMTC for the window; the app then simply goes without."""
        self._thread.start()
        self._ready.wait(5.0)
        return self._smtc is not None

    def show(self, title: str, artist: str, album: str, playing: bool) -> None:
        """Queue what the flyout shows; the SMTC thread applies it. An empty title turns the session off."""
        self._updates.put((title, artist, album, playing))
        kernel32.SetEvent(self._event)

    def close(self) -> None:
        self._stop.set()
        kernel32.SetEvent(self._event)
        self._thread.join(2.0)

    # ------------------------------------------------------------------------------------------------------------
    def _run(self) -> None:
        try:
            ole32.CoInitializeEx(None, _COINIT_APARTMENTTHREADED)
            smtc, token = self._create()
            self._smtc, self._token = smtc, token
        except Exception as e:  # noqa: BLE001
            log.info("smtc unavailable: %s", e)
            self._ready.set()
            return
        self._ready.set()

        user32.MsgWaitForMultipleObjects.argtypes = [wt.DWORD, ctypes.POINTER(wt.HANDLE), wt.BOOL, wt.DWORD, wt.DWORD]
        user32.MsgWaitForMultipleObjects.restype = wt.DWORD
        user32.PeekMessageW.argtypes = [ctypes.POINTER(wt.MSG), wt.HWND, wt.UINT, wt.UINT, wt.UINT]
        msg = wt.MSG()
        try:
            while not self._stop.is_set():
                rc = user32.MsgWaitForMultipleObjects(1, ctypes.byref(self._event), False, 500, _QS_ALLINPUT)
                if rc == _WAIT_OBJECT_0:
                    kernel32.ResetEvent(self._event)
                    self._drain()
                elif rc == _WAIT_OBJECT_0 + 1:
                    while user32.PeekMessageW(ctypes.byref(msg), None, 0, 0, 1):
                        user32.TranslateMessage(ctypes.byref(msg))
                        user32.DispatchMessageW(ctypes.byref(msg))
                elif rc == _WAIT_FAILED:
                    log.debug("smtc wait failed")
                    self._stop.wait(0.5)
        except Exception as e:  # noqa: BLE001 - the flyout must never take the app down
            log.warning("smtc stopped: %s", e)
        self._teardown()

    def _create(self) -> tuple[ctypes.c_void_p, int]:
        factory = ctypes.c_void_p()
        class_id = _hstring("Windows.Media.SystemMediaTransportControls")
        try:
            combase.RoGetActivationFactory.argtypes = [ctypes.c_void_p, ctypes.c_void_p,
                                                       ctypes.POINTER(ctypes.c_void_p)]
            combase.RoGetActivationFactory.restype = _HRESULT
            _checked(combase.RoGetActivationFactory(class_id, _guid(_IID_INTEROP), ctypes.byref(factory)),
                     "RoGetActivationFactory")
        finally:
            combase.WindowsDeleteString(class_id)
        smtc = ctypes.c_void_p()
        try:
            _checked(_call(factory, 6, _HRESULT, (wt.HWND, self._hwnd), (ctypes.c_void_p, _guid(_IID_SMTC)),
                           (ctypes.c_void_p, ctypes.byref(smtc))), "GetForWindow")
        finally:
            _release(factory)
        token = ctypes.c_int64(0)
        _checked(_call(smtc, _ADD_BUTTON_PRESSED, _HRESULT, (ctypes.c_void_p, self._handler.pointer),
                       (ctypes.c_void_p, ctypes.byref(token))), "add_ButtonPressed")
        return smtc, token.value

    def _drain(self) -> None:
        while not self._broken:
            try:
                want = self._updates.get_nowait()
            except queue.Empty:
                return
            try:
                self._apply(want)
            except Exception as e:  # noqa: BLE001 - one bad call must not repeat on every track
                log.warning("smtc update failed, switching it off: %s", e)
                self._broken = True

    def _apply(self, want: tuple[str, str, str, bool]) -> None:
        smtc = self._smtc
        title, artist, album, playing = want
        enabled = bool(title or artist)
        _checked(_call(smtc, _PUT_IS_ENABLED, _HRESULT, (ctypes.c_ubyte, 1 if enabled else 0)), "put_IsEnabled")
        if not enabled:
            _checked(_call(smtc, _PUT_PLAYBACK_STATUS, _HRESULT, (ctypes.c_int, _STATUS_CLOSED)),
                     "put_PlaybackStatus")
            return
        for index in (_PUT_IS_PLAY_ENABLED, _PUT_IS_PAUSE_ENABLED, _PUT_IS_PREVIOUS_ENABLED, _PUT_IS_NEXT_ENABLED):
            _checked(_call(smtc, index, _HRESULT, (ctypes.c_ubyte, 1)), "put_Is*Enabled")
        status = _STATUS_PLAYING if playing else _STATUS_PAUSED
        _checked(_call(smtc, _PUT_PLAYBACK_STATUS, _HRESULT, (ctypes.c_int, status)), "put_PlaybackStatus")

        updater = ctypes.c_void_p()
        music = ctypes.c_void_p()
        props2 = ctypes.c_void_p()
        try:
            _checked(_call(smtc, _GET_DISPLAY_UPDATER, _HRESULT, (ctypes.c_void_p, ctypes.byref(updater))),
                     "get_DisplayUpdater")
            _checked(_call(updater, _UPDATER_PUT_TYPE, _HRESULT, (ctypes.c_int, _TYPE_MUSIC)), "put_Type")
            _checked(_call(updater, _UPDATER_GET_MUSIC_PROPERTIES, _HRESULT, (ctypes.c_void_p, ctypes.byref(music))),
                     "get_MusicProperties")
            _put_text(music, _MUSIC_PUT_TITLE, title)
            _put_text(music, _MUSIC_PUT_ARTIST, artist)
            if album:
                hr = _call(music, 0, _HRESULT, (ctypes.c_void_p, _guid(_IID_MUSIC_PROPERTIES_2)),
                           (ctypes.c_void_p, ctypes.byref(props2)))
                if hr == 0:  # an older Windows without IMusicDisplayProperties2: the album is simply not shown
                    _put_text(props2, _MUSIC2_PUT_ALBUM_TITLE, album)
            _checked(_call(updater, _UPDATER_UPDATE, _HRESULT), "Update")
        finally:
            # Each get_/QI returned a counted reference; without these the flyout leaks one per update.
            _release(props2)
            _release(music)
            _release(updater)

    def _teardown(self) -> None:
        smtc = self._smtc
        self._smtc = None
        if smtc is None:
            return
        try:
            _call(smtc, _PUT_IS_ENABLED, _HRESULT, (ctypes.c_ubyte, 0))
            _call(smtc, _REMOVE_BUTTON_PRESSED, _HRESULT, (ctypes.c_int64, self._token))
        except Exception as e:  # noqa: BLE001
            log.debug("smtc teardown: %s", e)
        _release(smtc)
        try:
            kernel32.CloseHandle(self._event)
        except Exception:  # noqa: BLE001
            pass
        ole32.CoUninitialize()
