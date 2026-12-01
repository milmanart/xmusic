# Dev bench (Connect / offload) — run from the xMusic repo root with its .venv

- `dev_pc.py [--fresh]` — local broker on 127.0.0.1:8095 (test Google keys from tests/test_connect_server.py)
  + a fake PC device; control on http://127.0.0.1:8096: `/pair`, `/state`, `/pcplay`, `/cmd?action=..&args=..`,
  `/transfer?to=phone`. M2 checks.
- `dev_host.py [--fresh] [--mock]` — the same, but the PC is a real `GpuHost` (xmusic/connect/host.py) with the
  desktop model (`--mock`: half gain); `/host` shows the host's jobs and model timing. M3 checks.
- `m3_run.sh` — pairs the emulator (debug build, `--es connect_url ws://10.0.2.2:8095/v1/ws --es connect_pair`),
  plays a track from Home and taps the mic button (coordinates for the Pixel 7 API 36 emulator).
- `dc_speed.py` — aiortc→aiortc DataChannel throughput on loopback (compare with the emulator path).

Debug builds allow ws:// only to 10.0.2.2/127.0.0.1. Broker data lives in ~/xMusic/dev-connect-data (test data).
