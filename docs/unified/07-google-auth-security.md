# Google/YouTube auth security hardening (Neon re-review)

This note records the production configuration decision for desktop Google OAuth, Android platform differences,
and the confidential-data audit performed alongside the Neon re-review fixes.

## Desktop `google_oauth.json`

`apps/desktop/src/desktopMain/resources/google_oauth.json` still contains only `web_client_id` and `ports`, so the
production desktop sign-in remains the OIDC implicit flow (`response_type=id_token`). PKCE (RFC 8252 Authorization
Code + `S256`) is selected automatically as soon as a registered native/desktop OAuth client id is added as
`"desktop_client_id"`; no code change is required. No client id/secret was invented or committed: registering a new
Google Cloud OAuth client is an owner/console operation outside this repository. Recommended production migration:
register an installed-app/loopback client for `http://127.0.0.1:53682–53684/`, add `desktop_client_id`, and keep
`web_client_id` only if the legacy Android/web client still needs it.

Defense in depth applied to the implicit fallback:

- the loopback callback page clears `#id_token` from the URL/history immediately via `history.replaceState(null, "", "/")`;
- the page is served with a hash-pinned `Content-Security-Policy` (`default-src 'none'; script-src 'sha256-…';
  connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'`), `X-Frame-Options: DENY`,
  `Cache-Control: no-store`, `Referrer-Policy: no-referrer`, `X-Content-Type-Options: nosniff`;
- PKCE mode rejects `POST /done` and does not serve the implicit fragment-extractor page; malformed query/form
  encoding and oversized bodies return HTTP 400/413 without aborting an active attempt; token exchange disables
  redirects and bounds the response size.

## Android platform differences

- **QR session transfer** (`YtSyncHost` / `YtSyncOfferState` / `QrSync`) now has desktop parity: one request per
  code, exact recipient/SID ACK matching, key wipe on cancel/expiry/ACK, Connect session-ticket + YouTube session
  epoch pinning, fixed ACK categories, allowlisted UI errors, and control-character/32 KiB cookie sanitization.
- **`YouTubeLoginActivity`** uses constant-time state/nonce comparison, validates local ID-token claims (RS256 header
  without `crit`, Google issuer, expected audience/azp, nonce, exp/iat/nbf, non-empty subject) before calling
  `ConnectClient.signInGoogle`, and logs only fixed categories/class names. **Difference:** the RS256 signature is
  still verified authoritatively by the Connect broker (Android has no shared desktop JWKS verifier), so broker-side
  verification remains a requirement for the Android path.
- **Android secret storage**: production wiring (`XMusicApp`) now uses `DurableKeystoreSecretStore` (new file), which
  writes/clears with synchronous `.commit()` (throwing on failure), binds ciphertext to the preference purpose via
  AES-GCM AAD in a versioned `v2:` envelope, and migrates legacy `iv:ct` blobs once. The legacy
  `connect/src/androidMain/.../KeystoreSecretStore.kt` remains byte-identical because it is a sync-manifest `copy`
  file; it is no longer used by production wiring. `XMusicApp.saveYouTubeCookie(null)` propagates clear failures,
  persists a durable pending-clear marker, tombstones the secret, flushes `CookieManager`, and retries on startup.

## Confidential-data leak audit

Searched Google/YouTube account paths for `id_token`, access/refresh tokens, SAPISID/`__Secure-3PAPISID` and other
cookies, `Authorization`/`Cookie` headers, OAuth client secrets, account email/name, session identifiers, QR keys,
and Connect auth messages across logs (`xlog`, `System.err/out`, logcat), diagnostics, toasts/UI errors, exception
messages, URLs/queries, prefs/`FilePrefs`, backups/exports, telemetry, and child-process arguments.

Fixes applied:

- `ConnectClient` no longer persists account display name/email in plaintext `prefs` (`connect.profile.name/email`);
  they stay in RAM for the live session and legacy plaintext keys are purged on init. Failed auth errors carry only
  exception class names.
- Provider/broker/exception messages are no longer echoed into UI toasts, telemetry payloads, debug logs, or
  Android QR/scan errors. Telemetry device-transfer events no longer include device ids/names.
- Desktop startup failures no longer print raw exception messages/stack traces.
- `StructuredLog` diagnostics redaction and encrypted analytics backup remain scoped away from credentials/prefs;
  synthetic-marker regression tests cover logs, errors, prefs, secret files, diagnostics, and backup export.

Residual risks: Connect broker-side ID-token verification and `yt.sync.*` authorization remain outside this
repository; Android ID-token signature verification remains broker-authoritative; legacy `KeystoreSecretStore.kt`
stays in the tree unused (manifest copy constraint); the live account card intentionally displays the signed-in
user's own name/email in memory/UI (not logged or persisted); opening the system browser necessarily passes the
short-lived OAuth auth URL (state/nonce/code_challenge, never `id_token`/tokens) to the browser launcher process;
explicit `--xmusic-migrate-legacy` copies the legacy profile tree verbatim into `legacy-backup/` for wipe
verification, so operators should revoke/remove old legacy credential files before migrating.
