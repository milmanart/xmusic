# native/win_rtc — isolated RTC transport worker

`xmusic-rtc-worker.exe` (Windows x64) / `xmusic-rtc-worker` (portable build) is the native half of desktop
`RtcLink`/`RtcAnswerer` (`offload/src/desktopMain/.../RtcLink.desktop.kt`). It owns the WebRTC peer connection and
data channels so a native networking failure cannot take down playback. The focus-host protocol (`FocusHostCore`,
XA frames, XC JSON) stays in Kotlin.

## Build

```sh
# Portable core + fake-backend tests (no WebRTC dependency, default on Linux/Windows)
cmake -S native/win_rtc -B native/win_rtc/build/linux-x64 -DCMAKE_BUILD_TYPE=Release \
  -DXMUSIC_WIN_RTC_SANITIZE=ON
cmake --build native/win_rtc/build/linux-x64
./native/win_rtc/build/linux-x64/win_rtc_tests

# Test-only worker with the fake backend (used by portable process/IPC tests; never ship this binary)
#   -DXMUSIC_WIN_RTC_FAKE_BACKEND=ON

# Windows worker with an approved, externally installed libdatachannel (nothing is vendored or downloaded)
cmake -S native/win_rtc -B native/win_rtc/build/windows-x64 -G Ninja \
  -DXMUSIC_WIN_RTC_USE_LIBDATACHANNEL=ON
```

Without `XMUSIC_WIN_RTC_USE_LIBDATACHANNEL=ON` the worker still builds and speaks the protocol, but rejects the
handshake with `BACKEND_UNAVAILABLE`; the desktop proxy reports `LinkState.FAILED` honestly. The Windows CI build
now links an owner-approved vcpkg `libdatachannel:x64-windows-static-md` package (see `THIRD_PARTY_NOTICES.md` for
MPL-2.0 and transitive notices). No library source or binary is vendored in the repository; the build script never
downloads it automatically outside the explicit CI dependency-install step.

## Protocol

All frames on inherited stdin/stdout pipes: `u32be body length (1..64 KiB)` + body. The body starts with a `u8`
frame type; integers are big-endian; strings are `u32be length + UTF-8` bytes. No raw pointers, credentials,
cookies or environment secrets cross the pipe. The Kotlin proxy clears the child environment on launch.

| Type | Direction | Payload |
|---|---|---|
| `0x01 Hello` | host → worker | `u8 major, u8 minor, u8 role(0 offerer/1 answerer), str appBuild, str platform, str arch, str runtimeAbi, u16 featureCount + str[] features, str nonce, Limits` |
| `0x02 Accepted` | worker → host | `u8 major, u8 minor, str nonce, u16 featureCount + str[] features, Limits` |
| `0x03 Rejected` / `0x04 Error` | worker → host | `u16 code, str message` (messages are fixed short strings, never raw traffic) |
| `0x10 Offer` | host → worker | empty |
| `0x11 AcceptOffer` / `0x12 ApplyAnswer` | host → worker | `str sdp` |
| `0x13 AddRemoteIce` / `0x22 LocalIce` | both | `str candidate, u8 hasMid, [str mid], i32 mlineIndex` |
| `0x14 Close` / `0x15 Reset` | host → worker | empty (`Reset` bounded to 4 per worker: closes the peer connection and allows a fresh offer/accept) |
| `0x20 SdpOffer` / `0x21 SdpAnswer` | worker → host | `str sdp` (LAN-only filtered) |
| `0x23 LocalIceEnd` | worker → host | empty |
| `0x24 State` | worker → host | `u8 state(0 NEW,1 CONNECTING,2 OPEN,3 FAILED,4 CLOSED)` |
| `0x30 XaData` | both | raw `1..32792` bytes (XaFrame wire cap) |
| `0x31 XcText` | both | raw UTF-8 `0..8192` bytes |
| `0x32 XaResult` | worker → host | `u8 accepted, u64 buffered` |
| `0x33 XaBuffered` | worker → host | `u64 buffered` |

`Limits` = `u32 maxFrameBytes, u32 maxXaFrameBytes, u32 maxXcBytes, u32 maxSdpBytes, u64 maxXaBufferedBytes`
(hard caps 64 KiB / 32792 / 8 KiB / 32 KiB / 1 MiB; negotiated as element-wise min of host request and hard caps).

Negotiation: host sends `Hello` listing required features (`rtc`, `xa-binary`, `xc-text`, `lan-ice`); worker
validates major/role/features/limits, checks the backend is available, tightens the limits and replies `Accepted`
with the lower compatible minor and matching nonce. A second Hello or any frame before Hello is fatal.

Policy and caps:

- LAN-only ICE: only `typ host` on RFC1918/link-local/ULA/`*.local` survives; srflx/relay/prflx and
  loopback/unspecified/multicast/CGNAT/public addresses are dropped in SDP and candidate paths on both sides
  (`ice_policy.cpp` matches the shared Kotlin `IceFilter`).
- XA send backpressure: 1 MiB aggregate cap. `XaData` over the cap gets `XaResult(false, buffered)`; the worker
  never queues unbounded output (outbound queue capped at 256 KiB and inbound/outbound frame sizes are capped
  before allocation).
- Termination: explicit `Close`, parent pipe EOF (`stdin` read ends), and on Windows a `--parent-pid` watcher
  (`OpenProcess(SYNCHRONIZE)` + `WaitForSingleObject`) that exits when the parent dies. The Kotlin proxy also
  closes stdin, waits a bounded time and destroys the process; the parent-side Windows Job Object binding is left to
  the deferred Win32 process-control adapter because `:offload` has no JNA/Win32 dependency (no new Gradle deps).
- Redaction: logging is constructed only from states, roles, codes and byte counts; SDP, ICE addresses/candidates,
  XA bytes and credentials are never logged or echoed in errors.

## Portable tests

`win_rtc_tests` drives `WorkerCore`, the protocol codec, ICE policy and `run_worker_stream` with `FakeBackend`:
framing/malformed/caps, Hello negotiation (major/limits/features/backend unavailable), offer/answer/ICE/data
channels, LAN policy, 1 MiB backpressure + drain, cancellation/close, Reset reconnect bounds, pipe-EOF termination
and redacted logs. Run under ASan/UBSan with the flag above.
