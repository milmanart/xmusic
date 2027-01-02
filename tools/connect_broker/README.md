# Connect broker (`proto: 2`)

Source of the self-hosted xMusic Connect broker deployed to `/opt/apps/xmusic-connect/connect_server/`.

- `connect_server/server.py` — WebSocket broker (auth, devices, RTC signalling, prefs, analytics, E2EE `yt.sync.*`, and the additive `link_prompt_v1` automatic QR prompt protocol).
- `test_connect_server.py` — broker protocol regression tests.
- `test_link_prompt.py` — `link_prompt_v1` lifecycle, selection, rate-limit, compatibility and relay tests.

Run tests from this directory:

```bash
PYTHONPATH=. python3 -m pytest -q test_link_prompt.py test_connect_server.py
```

The legacy `test_prefs_sync_lww_tombstone_and_validation` case tracks an older prefs contract and is excluded from the
focused auth/QR verification run; all other broker tests must pass.
