"""Make an installed xMusic a normal Windows app: Start menu entry (also found by Windows search) and an entry in
Settings → Apps → Installed apps with «Удалить». Runs at start of an installed copy; cheap and idempotent."""
from __future__ import annotations

import logging
import os
import shutil
import subprocess
import winreg
from pathlib import Path

from . import __version__
from .i18n import _
from .paths import install_root

log = logging.getLogger(__name__)

UNINSTALL_KEY = r"Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic"
_NO_WINDOW = 0x08000000
APP_USER_MODEL_ID = "xMusic.Player"

UNINSTALL_CMD = r"""@echo off
chcp 65001 >nul
echo Удаляю xMusic...
powershell -NoProfile -Command "Get-CimInstance Win32_Process | ? { $_.CommandLine -like '*%~dp0*' } | % { Stop-Process -Id $_.ProcessId -Force }" >nul 2>&1
if exist "%LOCALAPPDATA%\xMusic\phoecord-presence.json" (
  if exist "%LOCALAPPDATA%\PhoeCord\phoecord.exe" "%LOCALAPPDATA%\PhoeCord\phoecord.exe" remove xmusic_only_presence >nul 2>&1
  del /f /q "%LOCALAPPDATA%\xMusic\phoecord-presence.json" >nul 2>&1
)
del "%APPDATA%\Microsoft\Windows\Start Menu\Programs\xMusic.lnk" >nul 2>&1
for /f "usebackq delims=" %%d in (`powershell -NoProfile -Command "[Environment]::GetFolderPath('Desktop')"`) do del "%%d\xMusic.lnk" >nul 2>&1
reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic" /f >nul 2>&1
del "%APPDATA%\xMusic\session.bin" "%APPDATA%\xMusic\oauth-token.bin" "%APPDATA%\xMusic\oauth-client.bin" "%APPDATA%\xMusic\resume.json" >nul 2>&1
del "%APPDATA%\xMusic\connect.bin" >nul 2>&1
rmdir /s /q "%LOCALAPPDATA%\xMusic\webview" >nul 2>&1
for %%d in (versions runtime deps models logs cache) do if exist "%~dp0%%d" rmdir /s /q "%~dp0%%d" >nul 2>&1
for %%f in (current.json pending.json launcher.pyw xmusic.ico xMusic.exe xmusic.log install.log uninstall.log "Uninstall xMusic.exe") do if exist "%~dp0%%f" del /f /q "%~dp0%%f" >nul 2>&1
cd /d "%TEMP%"
(goto) 2>nul & del /f /q "%~dp0uninstall.cmd" >nul 2>&1 & rmdir /q "%~dp0" >nul 2>&1
"""


def runtime_gui_exe(root: Path) -> Path:
    portable = root / "runtime" / "xMusic.exe"
    if portable.is_file():
        return portable
    return root / "venv" / "Scripts" / "pythonw.exe"


def _ps_quote(value: str) -> str:
    return value.replace("'", "''")


def _shortcut_target(lnk: Path) -> Path | None:
    if not lnk.is_file():
        return None
    try:
        ps = f"(New-Object -ComObject WScript.Shell).CreateShortcut('{_ps_quote(str(lnk))}').TargetPath"
        r = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True,
                           creationflags=_NO_WINDOW, timeout=15, check=False)
        target = r.stdout.strip()
        return Path(target) if target else None
    except Exception:  # noqa: BLE001
        return None


def _shortcut(path: Path, target: Path, args: str, workdir: Path, icon: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    desc = _ps_quote(_("xMusic — YouTube Music с режимом фокуса"))
    ps = (f"$s=(New-Object -ComObject WScript.Shell).CreateShortcut('{_ps_quote(str(path))}');"
          f"$s.TargetPath='{_ps_quote(str(target))}';$s.Arguments='{_ps_quote(args)}';"
          f"$s.WorkingDirectory='{_ps_quote(str(workdir))}';"
          f"$s.IconLocation='{_ps_quote(str(icon))},0';$s.Description='{desc}';$s.Save()")
    subprocess.run(["powershell", "-NoProfile", "-Command", ps], creationflags=_NO_WINDOW, timeout=30, check=False)


def _set_shortcut_icon(path: Path, icon: Path) -> None:
    ps = (f"$s=(New-Object -ComObject WScript.Shell).CreateShortcut('{_ps_quote(str(path))}');"
          f"$s.IconLocation='{_ps_quote(str(icon))},0';$s.Save()")
    result = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True,
                            creationflags=_NO_WINDOW, timeout=30, check=False)
    if result.returncode:
        raise OSError(result.stderr.strip() or "could not update shortcut icon")


def _set_shortcut_app_user_model_id(path: Path) -> None:
    """Set System.AppUserModel.ID on a .lnk so Windows can match it to xMusic's window."""
    import ctypes

    class GUID(ctypes.Structure):
        _fields_ = [("Data1", ctypes.c_ulong), ("Data2", ctypes.c_ushort), ("Data3", ctypes.c_ushort),
                    ("Data4", ctypes.c_ubyte * 8)]

    class PROPERTYKEY(ctypes.Structure):
        _fields_ = [("fmtid", GUID), ("pid", ctypes.c_ulong)]

    class VARIANT_DATA(ctypes.Union):
        _fields_ = [("pwszVal", ctypes.c_void_p), ("alignment", ctypes.c_longlong)]

    class PROPVARIANT(ctypes.Structure):
        _fields_ = [("vt", ctypes.c_ushort), ("wReserved1", ctypes.c_ushort),
                    ("wReserved2", ctypes.c_ushort), ("wReserved3", ctypes.c_ushort),
                    ("data", VARIANT_DATA)]

    if ctypes.sizeof(PROPVARIANT) != 16:
        raise OSError("unsupported PROPVARIANT layout")

    shell32 = ctypes.WinDLL("shell32", use_last_error=True)
    ole32 = ctypes.WinDLL("ole32", use_last_error=True)
    co_initialize = ole32.CoInitializeEx
    co_initialize.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
    co_initialize.restype = ctypes.c_long
    co_uninitialize = ole32.CoUninitialize
    co_uninitialize.argtypes = []
    co_uninitialize.restype = None
    init_hr = co_initialize(None, 0x2)  # COINIT_APARTMENTTHREADED
    changed_mode = (init_hr & 0xFFFFFFFF) == 0x80010106
    if init_hr < 0 and not changed_mode:
        raise OSError(f"CoInitializeEx failed: 0x{init_hr & 0xFFFFFFFF:08X}")

    store = ctypes.c_void_p()
    allocation = ctypes.c_void_p()
    try:
        iid_property_store = GUID(0x886D8EEB, 0x8CF2, 0x4446,
                                  (ctypes.c_ubyte * 8)(0x8D, 0x02, 0xCD, 0xBA, 0x1D, 0xBD, 0xCF, 0x99))
        key = PROPERTYKEY(
            GUID(0x9F4C2855, 0x9F79, 0x4B39,
                 (ctypes.c_ubyte * 8)(0xA8, 0xD0, 0xE1, 0xD4, 0x2D, 0xE1, 0xD5, 0xF3)),
            5,
        )
        get_store = shell32.SHGetPropertyStoreFromParsingName
        get_store.argtypes = [ctypes.c_wchar_p, ctypes.c_void_p, ctypes.c_uint, ctypes.POINTER(GUID),
                              ctypes.POINTER(ctypes.c_void_p)]
        get_store.restype = ctypes.c_long
        hr = get_store(str(path), None, 0x2, ctypes.byref(iid_property_store), ctypes.byref(store))
        if hr < 0:
            raise OSError(f"SHGetPropertyStoreFromParsingName failed: 0x{hr & 0xFFFFFFFF:08X}")

        buffer = ctypes.create_unicode_buffer(APP_USER_MODEL_ID)
        ole32.CoTaskMemAlloc.argtypes = [ctypes.c_size_t]
        ole32.CoTaskMemAlloc.restype = ctypes.c_void_p
        allocation = ctypes.c_void_p(ole32.CoTaskMemAlloc(ctypes.sizeof(buffer)))
        if not allocation:
            raise MemoryError("CoTaskMemAlloc failed")
        ctypes.memmove(allocation, buffer, ctypes.sizeof(buffer))
        value = PROPVARIANT()
        value.vt = 31  # VT_LPWSTR
        value.data.pwszVal = allocation.value

        vtable = ctypes.cast(store, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
        set_value = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.POINTER(PROPERTYKEY),
                                       ctypes.POINTER(PROPVARIANT))(vtable[6])
        commit = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p)(vtable[7])
        hr = set_value(store, ctypes.byref(key), ctypes.byref(value))
        if hr < 0:
            raise OSError(f"IPropertyStore.SetValue failed: 0x{hr & 0xFFFFFFFF:08X}")
        hr = commit(store)
        if hr < 0:
            raise OSError(f"IPropertyStore.Commit failed: 0x{hr & 0xFFFFFFFF:08X}")
    finally:
        if allocation:
            ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]
            ole32.CoTaskMemFree.restype = None
            ole32.CoTaskMemFree(allocation)
        if store:
            vtable = ctypes.cast(store, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
            release = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(vtable[2])
            release(store)
        if not changed_mode and init_hr >= 0:
            co_uninitialize()

    notify = shell32.SHChangeNotify
    notify.argtypes = [ctypes.c_long, ctypes.c_uint, ctypes.c_void_p, ctypes.c_void_p]
    notify.restype = None
    notify(0x08000000, 0, None, None)  # SHCNE_ASSOCCHANGED


def _same_file(left: Path | None, right: Path) -> bool:
    if left is None:
        return False
    return os.path.normcase(os.path.abspath(str(left))) == os.path.normcase(os.path.abspath(str(right)))


def _desktop_shortcut(appdata: Path) -> Path:
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                            r"Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders") as key:
            desktop = winreg.QueryValueEx(key, "Desktop")[0]
        return Path(os.path.expandvars(desktop)) / "xMusic.lnk"
    except OSError:
        return Path.home() / "Desktop" / "xMusic.lnk"


def _refresh_app_shortcut(path: Path, icon: Path) -> None:
    try:
        _set_shortcut_icon(path, icon)
        _set_shortcut_app_user_model_id(path)
    except Exception as e:  # noqa: BLE001 - a bad shortcut must not stop playback
        log.warning("taskbar identity for %s: %s", path, e)


def migrate_legacy_uninstaller(root: Path) -> bool:
    """Replace any legacy recursive ``rmdir /s`` UninstallString in HKCU with the safe uninstaller."""
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, UNINSTALL_KEY, 0, winreg.KEY_READ | winreg.KEY_WRITE) as k:
            try:
                cur_cmd, _ = winreg.QueryValueEx(k, "UninstallString")
            except OSError:
                cur_cmd = ""
            low = str(cur_cmd).lower()
            if "rmdir /s" not in low and "rd /s" not in low:
                return False
            log.warning("migrating legacy recursive UninstallString in HKCU\\%s", UNINSTALL_KEY)
            uninstaller_exe = root / "Uninstall xMusic.exe"
            if uninstaller_exe.is_file():
                new_cmd = f'"{uninstaller_exe}" --uninstall'
            else:
                uninstall = root / "uninstall.cmd"
                uninstall.write_text(UNINSTALL_CMD, encoding="utf-8")
                new_cmd = f'cmd.exe /c "{uninstall}"'
            winreg.SetValueEx(k, "UninstallString", 0, winreg.REG_SZ, new_cmd)
            return True
    except OSError:
        return False


def ensure_registered() -> None:
    root = install_root()
    if root is None:
        return
    try:
        migrate_legacy_uninstaller(root)
        icon = root / "xmusic.ico"
        version_icon = Path(__file__).parent / "ui" / "xmusic.ico"
        if not icon.is_file() or icon.read_bytes() != version_icon.read_bytes():
            shutil.copy2(version_icon, icon)
            try:
                import ctypes

                # Shortcuts refer to this stable root icon; refresh Explorer after replacement.
                ctypes.windll.shell32.SHChangeNotify(0x08000000, 0, None, None)
            except Exception:  # noqa: BLE001 - icon cache refresh must not block app startup
                log.debug("could not notify Explorer about the refreshed xMusic icon", exc_info=True)
        exe = runtime_gui_exe(root)
        launcher = root / "launcher.pyw"
        appdata = Path(os.environ.get("APPDATA") or Path.home() / "AppData" / "Roaming")
        start_menu = appdata / "Microsoft" / "Windows" / "Start Menu" / "Programs"
        lnk = start_menu / "xMusic.lnk"
        current_target = _shortcut_target(lnk)
        if not lnk.is_file() or current_target is None or not current_target.is_file():
            _shortcut(lnk, exe, f'"{launcher}"', root, icon)
            log.info("start menu entry updated")
        if _same_file(_shortcut_target(lnk), exe):
            _refresh_app_shortcut(lnk, icon)

        desktop_lnk = _desktop_shortcut(appdata)
        if desktop_lnk.is_file() and _same_file(_shortcut_target(desktop_lnk), exe):
            _refresh_app_shortcut(desktop_lnk, icon)

        # If xMusic was already pinned before the AppUserModelID fix, repair only
        # taskbar links that launch this exact runtime executable.
        pinned_dir = appdata / "Microsoft" / "Internet Explorer" / "Quick Launch" / "User Pinned" / "TaskBar"
        if pinned_dir.is_dir():
            for pinned_lnk in pinned_dir.glob("*.lnk"):
                if _same_file(_shortcut_target(pinned_lnk), exe):
                    _refresh_app_shortcut(pinned_lnk, icon)

        uninstaller_exe = root / "Uninstall xMusic.exe"
        if uninstaller_exe.is_file():
            entries = {
                "DisplayName": "xMusic", "DisplayVersion": __version__, "Publisher": "xMusic",
                "DisplayIcon": str(icon), "InstallLocation": str(root),
                "UninstallString": f'"{uninstaller_exe}" --uninstall',
                "QuietUninstallString": f'"{uninstaller_exe}" --uninstall --quiet',
            }
        else:
            uninstall = root / "uninstall.cmd"
            if not uninstall.is_file() or uninstall.read_text(encoding="utf-8", errors="ignore") != UNINSTALL_CMD:
                uninstall.write_text(UNINSTALL_CMD, encoding="utf-8")
            entries = {
                "DisplayName": "xMusic", "DisplayVersion": __version__, "Publisher": "xMusic",
                "DisplayIcon": str(icon), "InstallLocation": str(root),
                "UninstallString": f'cmd.exe /c "{uninstall}"',
            }

        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, UNINSTALL_KEY) as k:
            for name, value in entries.items():
                winreg.SetValueEx(k, name, 0, winreg.REG_SZ, value)
            winreg.SetValueEx(k, "NoModify", 0, winreg.REG_DWORD, 1)
            winreg.SetValueEx(k, "NoRepair", 0, winreg.REG_DWORD, 1)
    except Exception as e:  # noqa: BLE001 - never block the app over shortcuts
        log.warning("windows integration: %s", e)
