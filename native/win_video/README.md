# win_video — muted desktop video clip worker

C++17 worker used by the Compose Desktop `TrackVideo` surface (`DesktopClipSurface.kt`). It decodes **video only**
(no audio renderer) and streams timestamped BGRA frames over a bounded binary protocol on stdin/stdout. The app
plays the audio and synchronizes the muted video frames against the audible position (output latency + EQ delay,
drift rate correction, adaptive seek lead).

## Layout

- `src/protocol.{h,cpp}`: framed protocol (`XMV1`), payload limits, clip URL (`https` only, no LAN/loopback/userinfo)
  and user-agent validation, redacted logging.
- `src/frame_source.h`: portable video-only `FrameSource` + factory interfaces.
- `src/fake_frame_source.{h,cpp}`: deterministic portable fake frame source (no network/hardware).
- `src/worker_core.{h,cpp}`: deterministic `WorkerSession` clock state machine, bounded drop-oldest queue and the
  blocking single-thread worker loop (command stream + paced frame stream, idle/handshake timeouts, EOF cleanup).
- `src/temp_file.{h,cpp}`: RAII owned temp file used by portable tests.
- `src/win_mf_backend.cpp`: Windows-only backend. Loads Media Foundation (`mfplat.dll`, `mfreadwrite.dll`), COM and
  WinHTTP dynamically via `LoadLibraryW`/`GetProcAddress`; only static `mfuuid.lib` GUID data is linked. Downloads
  the clip through WinHTTP with a user-agent, https-only URL, redirects disabled, 64 MiB / 25 s bounds, into a
  `FILE_FLAG_DELETE_ON_CLOSE` temp file (cleaned up on close or abrupt process termination). Decodes with
  `IMFSourceReader` video-only (`SetStreamSelection(ALL_STREAMS, FALSE)`, first video stream only), converts to
  RGB32/BGRA and downscales to at most 640×360 before sending frames.
- `src/worker_main_win.cpp`: `xmusic-video-worker.exe` entry point (`--idle-ms=N`, `--handshake-ms=N`, `--probe`).
- `src/fake_worker_main.cpp`: portable fake worker used by process/protocol tests.
- `tests/video_tests.cpp`: portable tests (protocol roundtrips/overflow/truncation, URL/user-agent validation,
  redaction, fake source, deterministic sync/seek/EOF/cancel, temp cleanup, subprocess handshake/frames/seek/close,
  overflow/malformed rejection, idle/handshake timeout, kill/termination).
- `scripts/build_windows.cmd`: MSVC x64 build helper (CMake or direct `cl` fallback instructions).

## Build and test (portable, Linux)

```sh
g++ -std=c++17 -Wall -Wextra -Wpedantic -fsanitize=address,undefined -fno-omit-frame-pointer \
  -Inative/win_video/src \
  native/win_video/src/protocol.cpp native/win_video/src/fake_frame_source.cpp \
  native/win_video/src/temp_file.cpp native/win_video/src/worker_core.cpp \
  native/win_video/src/fake_worker_main.cpp -o /tmp/xmusic_video_fake_worker
g++ -std=c++17 -Wall -Wextra -Wpedantic -fsanitize=address,undefined -fno-omit-frame-pointer \
  -Inative/win_video/src \
  native/win_video/src/protocol.cpp native/win_video/src/fake_frame_source.cpp \
  native/win_video/src/temp_file.cpp native/win_video/src/worker_core.cpp \
  native/win_video/tests/video_tests.cpp -o /tmp/xmusic_video_tests
/tmp/xmusic_video_tests /tmp/xmusic_video_fake_worker
```

With CMake: `cmake -S native/win_video -B build/win_video -DXMUSIC_VIDEO_SANITIZE=ON && cmake --build ... && ctest ...`.

## Build (Windows)

```bat
native\win_video\scripts\build_windows.cmd
```

Outputs `native/win_video/build/windows-x64/xmusic-video-worker.exe` next to the worker core. Link only
`mfuuid.lib` for GUID data; do **not** link `mfplat.lib`/`mfreadwrite.lib` (all MF entry points are resolved
dynamically so the worker starts and reports `caps=0` honestly when MF is missing).

## Protocol summary

Frame header: magic `XMV1` (4), type (u8), request id (u32 LE), payload length (u32 LE). Max payload: control
128 KiB, frame 8 MiB (validated frame ≤ 640×360 BGRA, 2 MiB).

Client → worker: `HELLO(version, flags)`, `OPEN(url, userAgent)`, `PLAY`, `PAUSE`, `SEEK(ms)`, `SET_RATE(milli)`,
`PING`, `CLOSE`. Worker → client: `HELLO_ACK(version, caps, backend)`, `OPENED(w,h,durationMs,backend)`,
`OK(reqId)`, `PONG(reqId)`, `ERROR(reqId, code, message)`, `FRAME(epoch, ptsMs, w, h, format=BGRA, stride, bytes)`,
`ENDED(epoch)`. `caps & 1` means video decode is actually available. Frames are tagged with a seek epoch; playback
is paused on open and emits one frame, paces frames against the media clock while playing, and re-emits a fresh
epoch after seeks. Stdout backpressure slows decoding; the JVM client keeps a bounded latest-frame channel and
drops stale/late frames.
