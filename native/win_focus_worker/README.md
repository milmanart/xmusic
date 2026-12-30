# win_focus_worker — isolated Focus inference worker (Wave 4a-W)

`xmusic-focus-worker.exe` is a separate C++17 process for Windows local Focus separation. It talks
bounded framed control/tensor messages over inherited stdin/stdout pipes, dynamically loads ONNX
Runtime and DirectML (when an approved payload is installed), and exits when the parent pipe closes,
when the parent's kill-on-close Job Object terminates it, or after the requested idle timeout.

## What is in this directory

- `src/protocol.cpp` — Wave 4a-P compatible framing: 4-byte big-endian length + kind (`1` control
  JSON, `2` tensor), bounded control/binary/tensor limits, strict overflow checks, strict JSON
  parser (no third-party JSON dependency). Tensor payloads carry little-endian float32 data.
- `src/json.cpp` — minimal bounded JSON reader/writer.
- `src/sha256.cpp` — worker-side SHA-256 re-verification of the managed model file.
- `src/runtime.cpp` — dynamic loader (`LoadLibrary`/`GetProcAddress` on Windows, `dlopen`/`dlsym`
  in portable builds). It verifies `OrtGetApiBase`/`GetApi(16)`/version, then binds the narrow
  versioned ABI in `include/focus_worker/ort_bridge_abi.h` (`xmusic_ort_bridge_get_v1`). The bridge
  ABI is intentionally small so the worker never links ORT/DirectML at build time; an approved
  Windows payload may ship it as `xmusic_ort_bridge.dll` next to `onnxruntime.dll`. CPU is only
  advertised when the runtime bridge reports a working CPU EP; DirectML is only advertised when the
  bridge reports a working DML EP. Session creation requests sequential execution and disabled
  memory pattern in the approved bridge implementation (mirrors the MDX reference settings).
- `src/worker.cpp` — handshake/control/heartbeat/job/slot/cancel/epoch/deadline state machine,
  inference thread, placement-report extension (only sent when the host negotiates `placement`),
  redacted logging, idle exit.
- `src/main.cpp` — stdio loop, CLI validation, host-clock deadline mapping, pipe-close handling.
- `tests/` — portable tests with a fake runtime and a fake dynamic ORT/bridge shared library.

## Protocol mapping to Wave 4a-P

- Frames and control messages match `WorkerProtocol.kt`: `hello`, `accepted`, `heartbeat`,
  `heartbeatAck`, `loadModel`, `unloadModel`, `submitJob`, `cancelJob`, `jobAccepted`,
  `jobProgress`, `jobResult`, `error`, and binary tensor frames.
- The worker sends `hello` first (role `focus-separation`, minor 2, artifact/nonce/sample layout
  from parent-supplied CLI arguments), the parent replies `accepted` with tightened limits/features.
- `supportedFeatures` includes `separate`, `cancel`, `progress`, `placement`, plus
  `provider.cpu` / `provider.dml` and `runtime.ort.<version>` only when actually loadable.
- `placement` is an additive negotiated feature: only hosts that accept it receive
  `placementReport` messages (so a Wave 4a-P host that does not know the type is unaffected).
- Input tensor data is sent in a binary tensor frame following `submitJob`; results are sent as
  `jobProgress`, `jobResult`, then the output tensor frame.
- Model loading token: the parent passes the verified artifact identity on the command line
  (`--artifact-sha256`) and a managed root `--model-root` plus a flat `--model-file`. The worker
  never accepts a raw path over IPC: `loadModel.artifactSha256` must match the token, path segments
  are validated, the file is re-hashed (SHA-256) and must match, and only then is the runtime asked
  to load it. The model path is never written to logs or error messages (path tokens redacted).
- `--idle-exit-ms N` requests process exit after N ms without frames/jobs (the Kotlin bridge passes
  300000 when long-lived idle exit is desired). Parent pipe EOF also exits cleanly.

## Build and test

Windows (MSVC + CMake, no ORT/DirectML payload required to build or test):

```powershell
native\win_focus_worker\scripts\build_windows.cmd
```

Portable Linux verification (what this wave was validated with, no CMake/JDK needed):

```bash
cd native/win_focus_worker
mkdir -p build
g++ -std=c++17 -Wall -Wextra -Wpedantic -g -O1 -Iinclude -fPIC -shared \
  tests/fake_ort_lib.cpp -o build/libonnxruntime.so
g++ -std=c++17 -Wall -Wextra -Wpedantic -g -O1 -Iinclude \
  -fsanitize=address,undefined -fno-omit-frame-pointer \
  src/json.cpp src/protocol.cpp src/sha256.cpp src/runtime.cpp src/worker.cpp \
  tests/focus_worker_tests.cpp -DFOCUS_FAKE_ORT_DIR=\"$PWD/build\" -ldl \
  -o build/focus_worker_tests
ASAN_OPTIONS=detect_leaks=1 ./build/focus_worker_tests
```

The tests cover malformed/hostile frames, JSON bounds/overflow, handshake validation, advertised
provider features, missing/corrupt model files, token mismatch, model path safety, queue/slot
bounds, tensor dimension/slot/epoch mismatches, cancel during running inference, deadline expiry,
non-finite outputs, unload rules, idle exit, log/path redaction, plus dynamic-library scenarios
(missing DLL, bad API ABI, bad bridge ABI, missing bridge, CPU-only, DirectML + profiler placement).

## Not in repository (explicit residual assets)

ONNX Runtime, DirectML, the approved bridge DLL and Focus model weights are not vendored here.
Without them the worker still builds and handshakes, advertises no provider features, and rejects
`loadModel` honestly (`runtime_missing` / `ort_bridge_missing` / `abi_incompatible`). Before
release: pin and license-review ORT + DirectML, implement/compile the approved bridge DLL against
that pinned ORT header (CPU + DML EP append, sequential mode, memory-pattern off, profiler query),
and add real model fixtures. A Job Object is assigned by the parent launcher; pipe-close exit is
implemented independently in the worker.
