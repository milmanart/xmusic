# xMusic mobile

The xMusic client for phones and tablets: Android now, iOS in phase M5. The shared protocol and phase plan are in
`../docs/CONNECT.md` (the desktop/lead session owns that document; this folder implements phases M0–M5).

## Stack

| Part | What |
|---|---|
| UI and app logic | Kotlin Multiplatform 2.4 + Compose Multiplatform 1.12 (`shared/`), Android host app (`androidApp/`) |
| Audio core | `xcore/`: C++17 + C ABI (`xcore/include/xcore.h`). miniaudio 0.11.26 (AAudio / OpenSL ES / Core Audio), libopus 1.6.1, an in-house WebM reader, the mixer and the scheduled vocal switch |
| Network | Ktor 3 (OkHttp on Android, Darwin on iOS), no disk cache |
| Offload (M3) | WebRTC DataChannel through `webrtc-kmp` (LAN-only ICE policy via `IceFilter`, `typ host` RFC1918/link-local/ULA/`*.local`) |
| Connect | WebSocket sync protocol `proto: 2`: challenge-bound Google auth/delete, 2-step pairing approval, signed remote config, E2EE QR YouTube sync with ack, explicit transfer `take.ack`, offline device management, repeat/shuffle/history parity |

## Rules this code keeps

- **Audio stays in RAM.** Stream bytes go from the HTTP response straight into the native ByteStore. Decoded PCM lives in
  1-second pages around the playhead: 30 s behind it and 15 s ahead. No temp files, no disk cache (Coil runs with
  `diskCache(null)`, OkHttp has no cache).
- **YouTube Music only.** Catalog via InnerTube `WEB_REMIX`. Streams via a player client that returns cipher-free Opus
  URLs (§ «InnerTube clients» below). If the player response has an ad slot before the content, the loader waits it out and
  does not cut it.
- **Opus/WebM only**, itags 774 > 251 > 250 > 249.

## InnerTube clients (measured 30.11.2026, signed out)

| Client | Player | Opus URL | googlevideo |
|---|---|---|---|
| `VISIONOS` 1.02 | OK on 5/5 tracks | plain `url`, no cipher, no `n` | 206 for the whole file, any order |
| `ANDROID_VR` 1.65.10 | OK | plain `url` | 403 on some tracks (selective PO token) |
| `ANDROID_VR` 1.60.19 | LOGIN_REQUIRED | – | – |
| `IOS`, `ANDROID` 21.26 | OK | `signatureCipher` | – |

Order used: `VISIONOS`, then `ANDROID_VR`. On HTTP 403 the loader resolves the stream again and skips the client that was
refused. The bytes already downloaded are kept.

## Build

Needs the Android SDK (platform 36, NDK 27.0.12077973, CMake 3.22.1) and **JDK 21**. On this PC use Oracle JDK 21:
Norton intercepts TLS here, and the JBR bundled with Android Studio cannot read the Windows root store.

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21.0.10"
$env:GRADLE_OPTS = "-Djavax.net.ssl.trustStoreType=Windows-ROOT"
.\gradlew :androidApp:assembleDebug
adb install -r androidApp\build\outputs\apk\debug\androidApp-debug.apk
```

The emulator AVD is `xmusic_api36` (Pixel 7, API 36, x86_64). The APK contains `arm64-v8a` and `x86_64` libraries.

## Layout

```
mobile/
  xcore/           C++ core: include/xcore.h (C ABI), src/ (ByteStore, WebM, PcmStore, Track, Engine), android/ (JNI)
  shared/          KMP: innertube/, player/ (Player, StreamLoader), audio/ (engine interface + JNI binding), ui/
  androidApp/      MainActivity, PlaybackService (foreground media service, MediaSession, audio focus)
```
