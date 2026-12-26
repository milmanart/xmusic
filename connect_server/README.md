# xMusic Connect broker

Accounts, devices, one live playback state, remote commands, handoff and WebRTC signalling over one WebSocket.
No audio passes through it. Protocol and decisions: `docs/ARCHITECTURE.md` §6 and §10.

## Run locally (development)

```powershell
.venv\Scripts\python -m connect_server --port 8095 --data .\connect-data
```

- PC clients: `ws://127.0.0.1:8095/v1/ws`
- Android emulator: `ws://10.0.2.2:8095/v1/ws`
- Health: `http://127.0.0.1:8095/healthz` → `ok`

Tests: `.venv\Scripts\python -m pytest tests/test_connect_server.py`

## Production (xserver 92.5.189.91, Frankfurt)

- `wss://xmusic.milmanart.win/v1/ws` → Cloudflare (proxied, SSL Full; Configuration Rule skips browser integrity checks on `/v1/ws` and `/healthz`) → host nginx (`nginx.xmusic.conf`, Cloudflare Origin CA cert
  `origin-cert.pem` valid to 2041, key only on the server in `/etc/ssl/xmusic/`)
  → `127.0.0.1:8095` → container `xmusic-connect` (`compose.yml`, host network, 128 MB limit, read-only rootfs).
  nginx serves xmusic only to Cloudflare addresses (others: 444), and `nginx.default-deny.conf` (enabled as
  `00-default-deny`) rejects the bare IP and unknown names. After editing a conf: `sudo nginx -t` before reload.
- Folder `/opt/apps/xmusic-connect`: `connect_server/` (code + Dockerfile), `compose.yml`, `.env` (`XC_GOOGLE_CLIENT_IDS=...`), `data/` (JSON state,
  owned by uid 10001), `backups/` (daily tar, 7 kept).
- Diagnostics upload: Android sends `{"t":"analytics","events":[...]}` (max 80 events / 180 KB per batch); the broker appends
  them to `data/analytics/<account_id>_<device_id>.jsonl`. `analytics.clear` deletes the device's file (owner "erase history");
  revoking a device or deleting the account removes its files too. Never put tokens/cookies/passwords into event payloads.
- Update: copy `connect_server/` there, then `docker compose up -d --build`. State is flushed on stop (SIGTERM).

Clients must send their own User-Agent (`xMusic/<version> (<platform>)`): Cloudflare answers 403 to `Python-urllib`.
Backups: `/etc/cron.d/xmusic-connect`, daily 04:17, 7 days kept in `backups/` (root only).
