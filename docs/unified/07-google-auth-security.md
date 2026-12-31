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
- Every loopback request requires exact `Host: 127.0.0.1:<port>` (missing/foreign Host is rejected). `POST /done`
  additionally requires exact `Origin: http://127.0.0.1:<port>`, rejects non-`same-origin` `Sec-Fetch-Site` when
  present, and requires a per-attempt `X-XMusic-Csrf` header sent by the hash-pinned inline script; `OPTIONS`
  preflights are rejected without CORS allow headers. A new Google sign-in attempt cancels any previous OIDC job
  (`activeOidc.getAndSet(job)?.cancel()`), preventing overlapping loopback races.
- The packaged release runtime image (both Compose `nativeDistributions` and jlink `releaseRuntimeModules`) includes
  `jdk.httpserver`; staging/verification tasks assert the module is present in the generated runtime `release` file.

## Desktop ID-token and credential lifecycle notes

- `GoogleIdTokenVerifier` requires a numeric `iat` claim (OIDC Core 1.0 §2) and rejects missing, non-numeric, or
  too-far-future values in addition to `exp`/`nbf` checks. Android uses a JVM mirror of the same strict verifier
  (RS256/JWKS signature, strict UTF-8, duplicate JSON-key rejection, issuer/audience/azp/nonce/exp/iat/nbf/subject)
  in `GoogleAuth` and `YouTubeLoginActivity`; the Connect broker remains an independent authoritative verifier.
- InnerTube sends authenticated `youtubei/v1/*` player/remix requests through a dedicated non-redirecting HTTP client
  (`followRedirects=false` at both Ktor and OkHttp) so manually attached `Cookie` headers cannot leak across hosts;
  authenticated `playerResponse()` HTTP 401 calls `notifyUnauthorizedOnce` like `remix()`.
- Android wires `yt.onUnauthorized` to clear only the YouTube session (Keystore, persistence, in-memory cookie,
  WebView cleanup) and raise the localized expiry notice.
- Connect authentication captures a sign-out generation when the auth request is created and carries it through the
  broker reply, credential commit, welcome handling, and completion. `auth.google` subject persistence, manual-unlink
  clearing, and the device token are written in one serialized, epoch-checked credential commit. Cancellation or a
  sign-out racing the blocking secret write is re-checked after `secrets.put` and rolls the blob back via
  clear/tombstone without committing in-memory credentials or clearing manual-unlink state; sign-out/cancelled
  terminal errors do not re-pollute `ui.error`, and a non-Google pair that switches accounts clears any carried
  `google_sub`. A sign-out before the broker reply leaves no persisted credential and a fresh client stays unlinked.
- Successful login after a failed clear requires checked durable removal of the prior pending-clear marker. If marker
  removal fails, the new secret is rolled back/tombstoned and states report an explicit recovery/fail-closed condition
  instead of claiming a login that would be deleted on restart.

## Android platform differences

- **QR session transfer** (`YtSyncHost` / `YtSyncOfferState` / `QrSync`) has desktop parity: one request per
  code, exact recipient/SID ACK matching, immediate key wipe when the single request copies the key for sealing
  (plus cancel/expiry/successful ACK), 90-second offer TTL, Connect session-ticket + YouTube session epoch pinning,
  fixed ACK categories, allowlisted UI errors, control-character/32 KiB cookie sanitization, ciphertext size bounds
  before decryption, desktop/Android sanitize + SAPISID-cookie parity, and plaintext byte wiping in seal/decrypt.
- **`YouTubeLoginActivity`** uses constant-time state/nonce comparison and the strict JVM GoogleIdTokenVerifier
  (signature/JWKS + claims + duplicate-key/UTF-8 checks) off the UI thread before calling
  `ConnectClient.signInGoogle`, and logs only fixed categories/class names. The activity never calls
  `CookieManager.flush()` on cookie capture; captured cookies go only to Keystore.
- **Android Connect endpoint validation/scoping**: `connect.url` is validated with the same rules as desktop
  (`wss://` or loopback `ws://`, no credentials/fragment/sensitive query/traversal); explicit invalid URLs fail
  closed. The Connect Keystore token is stored under `token_<endpointId>` (SHA-256 of canonical broker URL), with
  one-time legacy `token` migration and old-key cleanup.
- **Android secret storage**: production wiring (`XMusicApp`) now uses `DurableKeystoreSecretStore` (new file), which
  writes/clears with synchronous `.commit()` (throwing on failure), binds ciphertext to the preference purpose via
  AES-GCM AAD in a versioned `v2:` envelope, and attempts a best-effort one-time migration of legacy `iv:ct` blobs:
  the legacy blob is still readable once, and migration only rewrites it to `v2:` if that write succeeds (a failed
  migration leaves the legacy ciphertext in place for a later attempt). The legacy
  `connect/src/androidMain/.../KeystoreSecretStore.kt` remains byte-identical because it is a sync-manifest `copy`
  file; it is no longer used by production wiring.
- **WebView cookie cleanup**: `XMusicApp.cleanupWebViewCookies()` / `WebViewCleanup` centralize
  `CookieManager.removeAllCookies(callback)` and call `flush()` only after the asynchronous callback completes.
  `AndroidCookieCleanupTarget` obtains `CookieManager.getInstance()` lazily through a provider inside the guarded
  cleanup call, so a missing/updating WebView package records `requested=false, completed=false, flushed=false`
  without crashing sign-out/`onDestroy` and without calling `flush()`. Callback invocation itself means
  `completed=true`; `removedAny` separately records `true` (cookies existed and were removed) vs `false` (the jar was
  already empty, which is still a successful cleanup). `WebViewCleanup` also calls
  `WebStorage.getInstance().deleteAllData()` through a guarded test seam and reports `webStorageCleared`; combined
  failure is tracked independently from Keystore/marker deletion. `XMusicApp.onCreate()` performs a proactive
  startup sweep, and `YouTubeLoginActivity.onDestroy` / `saveYouTubeCookie(null)` use the same path. Deterministic JVM
  unit seams cover provider/removal/storage throws, empty-jar callback `false`, late callbacks, failed flushes and
  separation from Keystore deletion. **Native-platform verification:** the API-36 emulator job in
  `.github/workflows/android-test.yml` runs an ADB-only debug probe in `.github/scripts/android_adb_tests.py`
  (`--es cookie_cleanup_probe seed|verify`) that seeds a real WebView cookie, exercises cleanup, force-stops and
  restarts the process, and asserts the cookie stays removed, `webStorageCleared=true`, and an empty-jar cleanup
  reports `completed=true/ok=true`. The probe requires the Android emulator workflow and was not executed in this
  local environment (no Android SDK/emulator; still a CI residual risk until the workflow run passes).
- **Pending-marker recovery**: `YouTubeSessionPersistence` makes failed marker removal on re-login fail closed, rolls
  back the new blob, exposes `ytRecoveryRequired`, keeps it set on failed/invalid saves while the pending marker
  remains, and retries cleanup on a fresh instance. In the desktop tests,
  Windows junction fixtures fail if creation fails, unsupported symbolic-link fixtures are explicit JUnit skips, and
  executed fixture counts are printed into the test report (`FILESYSTEM_FIXTURE_COUNTS`).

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
- Android backup failure telemetry carries only `errorType` (never raw exception messages); pending backup passwords
  are zeroed on SAF cancellation/completion; desktop/Android backup PBKDF2 raw key bytes are zeroed after copying
  into the AES key.

Residual risks: Connect broker-side ID-token verification and `yt.sync.*` authorization remain outside this
repository (Android now additionally verifies signatures locally); legacy `KeystoreSecretStore.kt`
stays in the tree unused (manifest copy constraint); native-platform WebView cookie cleanup completion/restart is
covered by deterministic seams and the ADB emulator probe wired into the Android CI workflow, but that workflow run
was not executed locally; Windows DPAPI/junction safety requires the Windows CI job (junction fixture creation is now required
to succeed and fixture counts are reported); the live account card intentionally displays the signed-in user's own
name/email in memory/UI (not logged or persisted); opening the system browser necessarily passes the short-lived OAuth
auth URL (state/nonce/code_challenge, never `id_token`/tokens) to the browser launcher process; explicit
`--xmusic-migrate-legacy` copies the legacy profile tree verbatim into `legacy-backup/` for wipe verification, so
operators should revoke/remove old legacy credential files before migrating.
