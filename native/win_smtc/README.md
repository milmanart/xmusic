# win_smtc — Windows SMTC JNI bridge for xMusic desktop

Small C++/WinRT DLL that exposes Windows System Media Transport Controls (media flyout + hardware media keys) to
`win.milmanart.xmusic.desktop.WindowsSmtcBridge` via JNI.

- `src/win_smtc_jni.cpp`: one dedicated STA thread owns a hidden top-level window, gets
  `ISystemMediaTransportControlsInterop::GetForWindow(hwnd)` for it, subscribes to `ButtonPressed` and
  `PlaybackPositionChangeRequested`, and applies queued metadata/timeline updates (`DisplayUpdater`, MusicProperties,
  thumbnail from artwork URI, `UpdateTimelineProperties`). Java callbacks: `WindowsSmtcBridge.onButton(int, long)`.
- Build (MSVC + Windows SDK 10.0.26100 C++/WinRT headers + JDK 21):

```
native\win_smtc\scripts\build_windows.cmd
```

Output: `native/win_smtc/build/windows-x64/win_smtc.dll` (picked up automatically by Gradle tests, `run` and
`stageDesktopRuntime` via `-Dxmusic.smtc.dir=...`; override with `-PsmtcDir=<dir>`).

If the DLL or the WinRT session is unavailable, `WindowsSmtcBridge.isSupported` stays `false`, the capability row
`MEDIA_SESSION` reports `Unavailable(ADAPTER_NOT_WIRED)` and no OS calls are made.
