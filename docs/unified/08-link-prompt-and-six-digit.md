# Automatic QR sign-in (`link_prompt_v1`) and 6-digit TV-style decision

## Scope shipped

One unified **«Войти в Google аккаунт» / «Sign in to Google account»** action replaces the old split
«Привязать по QR» / «Привязать другое устройство» primary buttons on Windows and Android (settings card and library
guest card). The old manual QR/6-digit dialogs remain reachable only as compatibility/fallback:

- on an error/fallback screen inside the unified dialog (Android/Windows);
- as a secondary **«Ручная привязка по QR»** action once the device is already signed in;
- guest/Connect-only capability states where Google/YouTube sign-in is not interactive.

### Device A (requester)

1. Unlinked: Google OIDC first (`auth.challenge` → platform Google picker/browser → `auth.google`); explicit cancel
   returns quietly to guest mode; failures show a localized retryable error with fallbacks.
2. Linked but YouTube Music unsigned: `link.request(attempt)` asks the broker for one eligible same-account device B.
3. Waiting shows a localized "looking for a device" state; on `link.shown` the receiver opens:
   - Android: camera QR scanner automatically, with a masked paste-link fallback even while linked;
   - Windows: auto-focused masked paste-link field for the phone's "Copy link (for PC)" link.
4. The QR payload is validated locally against the broker's `from` device id and the 6-digit public reference derived
   from the QR SID (`linkShownReference`), then the receiver sends `yt.sync.req` tagged with `link_id` and pinned to the
   exact Connect session ticket. Saving and the positive `yt.sync.ack` are pinned/NonCancellable; the dialog closes
   only after save + ACK (and shows "Вы вошли").
5. Failures show a clear localized error plus retry, Android local YouTube sign-in fallback, and manual QR fallback.

### Device B (automatic QR sender)

- Publishes foreground/eligibility (`link.ready can_offer=true`) only when linked+ready with a real YouTube session
  (Android additionally requires the activity to be resumed/foreground; Windows stays eligible while minimized or
  hidden in the tray).
- On `link.prompt` it opens the QR modal automatically (no click), restores the Windows window from tray/minimized,
  and asks the host to mint a fresh targeted **YouTube-only** `yt-sync` QR (`k=` 256-bit key in the QR, no
  `pair.create`, pre-bound to requester device id + prompt id + expiry).
- The modal shows requester name and platform, QR, countdown and **Отклонить / Decline**. Android additionally shows
  **Скопировать ссылку (для ПК)** while the QR is visible.
- `link.shown(rid, ref)` is sent once after the QR matrix is actually composed. On the first valid pull the QR/copy
  buttons are hidden immediately while the offer key is wiped; the modal closes only after a positive ACK, decline,
  remote `link.ended`, or expiry/disconnect. Failed ACK/errors are shown localized; no passive 6-digit comparison
  code is ever displayed.

### Android cold start

On a cold launch (not debug/DEV_EXTRAS builds unless `--ez force_cold_signin true` is passed, not a debug probe
launch, no pending sign-out cleanup, capability snapshot settled, validated network available), if Connect is
unlinked and YouTube Music is unsigned, the app automatically starts the same unified Google sign-in flow
(`auth.challenge("sign_in")` → platform Google picker → `auth.google`). A process-scoped in-memory latch
(`XMusicApp.claimColdEntrySignIn`) allows one offer per process; explicit cancel returns quietly to guest mode,
errors are retryable, and the offer yields while Focus setup/model, active update, or account-deletion modals are open.
Windows has no startup auto-offer.

### Broker (`proto: 2`, additive)

Tracked source: `tools/connect_broker/connect_server/server.py`; deployed to
`/opt/apps/xmusic-connect/connect_server/server.py` (sha256 `11a981040e300cfe8ddb843b37f18532395128e9a7ff3a5342dafa4ab4d40980`,
backup `server.py.bak-20270102-linkprompt`).

- Welcome advertises `link_prompt_v1: true`; `PROTO` stays `2`.
- Ephemeral messages: `link.ready`, `link.request`/`link.queued`, `link.prompt`, `link.shown`, `link.end`,
  `link.ended`, plus tagged relayed `yt.sync.req`/`res`/`ack` carrying `link_id`.
- One active prompt per account; peer selection prefers the active playback device, then the most recently eligible,
  then device id; no self/cross-account selection; playback is never switched.
- TTL 90 s, shown timeout 8 s, bounded save grace after first tagged pull, 3 works/min per account, 2/min per device,
  30 s decline cooldown; prompt/relay cleanup on timeout, decline/cancel, disconnect, replacement socket, revoke,
  eviction, teardown and housekeeping. Prompt payloads contain only public ids/name/platform/expiry/ref; no secrets,
  QR keys, tokens or cookies are logged or persisted.
- Old 0.6.x clients ignore the new welcome key/pushes and are never selected as automatic peers; an old broker
  lacking `link_prompt_v1` downgrades clients to the manual QR/6-digit fallback.

## 6-digit TV-style sign-in decision: DOCUMENT AND DEFER

Recommendation (Neon review, with the Astra review attempt unavailable due to the Codex usage limit at the time):
**do not implement 6-digit-only YouTube sign-in now; keep the E2EE QR flow and document the decision.** No passive
"код сверки" UI was added.

Why 6 digits cannot simply replace the QR key:

- YouTube transfer carries Google session cookies, and today's broker is intentionally blind: a 256-bit random
  AES-256-GCM key `k=` travels only inside the QR. A 6-digit code has ~20 bits of entropy.
- Deriving the AES key from 6 digits (or letting the broker wrap cookies) breaks security: offline brute force over a
  captured ciphertext is trivial, and a broker that sees/wraps cookies stops being zero-knowledge.
- Commit-reveal ECDH + 6-digit short-authentication-string (SAS) protects the keys and broker channel, but it is a
  **comparison** flow requiring confirmation on both devices (and MITM user confirmation), not the pure TV-style
  "type six digits on the new device" UX; it also reintroduces the passive comparison code the owner did not want.
- A balanced PAKE (SPAKE2/CPace) over 6 digits is the only path to true short-code entry with online-only guessing,
  but it is a security-critical cryptographic protocol with online attempt/rate-limit and single-use requirements;
  it is a larger standalone security milestone, not a minimal stable slice.

Revisit later only as its own security-reviewed project (prefer PAKE with strict one-attempt/rate-limit rules and
external review); until then the QR `k=` protocol remains the safe default.
