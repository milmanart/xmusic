# Dev bench (Connect / offload) — run from the xMusic repo root with its .venv

- `dev_pc.py [--fresh]` — local broker on 127.0.0.1:8095 (test Google keys from tests/test_connect_server.py)
  + a fake PC device; control on http://127.0.0.1:8096: `/pair`, `/state`, `/pcplay`, `/cmd?action=..&args=..`,
  `/transfer?to=phone`. M2 checks.
- `dev_host.py [--fresh] [--mock]` — the same, but the PC is a real `GpuHost` (xmusic/connect/host.py) with the
  desktop model (`--mock`: half gain); `/host` shows the host's jobs and model timing. M3 checks.
- `m3_run.sh` — pairs the emulator (debug build, `--es connect_url ws://10.0.2.2:8095/v1/ws --es connect_pair`),
  plays a track from Home and taps the mic button (coordinates for the Pixel 7 API 36 emulator).
- `dc_speed.py` — aiortc→aiortc DataChannel throughput on loopback (compare with the emulator path).
- `android_host_bench.py [--fresh]` — the Android emulator as the account's Focus host (spec B4-2/B4-3). Same local
  broker as `dev_host.py` (test keys, `~/xMusic/dev-connect-data`) plus two Python devices of the test account:
  `Bench-PC` (windows) and `Bench-Phone` (android, the offerer). Control on http://127.0.0.1:8096:
  `/pair` (code + the adb line that starts the emulator), `/devices` (devices + `host` as each bench device sees
  them), `/pc_host?on=1&takeover=1` (Bench-PC claims or releases the role), `/run` (offer through the broker → a
  6.5 s WebM/Opus job with Cues before the first Cluster → `job.ack`/`job.ready`, INST_PCM alignment lag 0 and
  error < 0.01, seek to epoch 2 with no late epoch-1 frame, garbage frames + a bad `job.open`, then the 60 s idle
  close), `/roles` (Bench-PC takes the role with takeover, then the operator enables the host on the emulator and
  Bench-PC must get `host.release`).
  - The emulator is a debug build started with `--es connect_url ws://10.0.2.2:8095/v1/ws --es connect_pair <code>
    --es focus_host_mock 1`; without the mock the separator is the real NPU/CPU and the 0.5 × source alignment
    check cannot hold. `/run` waits up to 60 s for the emulator to be the broker's host and takes ~90-120 s in
    total (the idle close); use `curl --max-time 180`.
  - `--selftest` needs no emulator: broker + both bench devices, `not_host` for an offer to a non-host, `host.release`
    on takeover between the two bench devices, and the WebM/media/alignment self-checks. It prints PASS lines and
    exits 0/1.

Debug builds allow ws:// only to 10.0.2.2/127.0.0.1. Broker data lives in ~/xMusic/dev-connect-data (test data).
