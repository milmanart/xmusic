<!-- gemini-flow plan | model: gemini-4-neon-xhigh | utc: 20261228T120822Z | complete: True | workdir: C:\Users\milma\RiderProjects\xMusic -->

> **Read-only advisory mode:** No project files were created or modified and no shell commands or subagents were run. Below is the complete, ready-to-save supplement (**Sections 5–9**) for `docs/unified/brain/2026-12-28-neon-discord-spec-completion.md`, continuing [2026-12-28-astra-discord-dual-modloader-spec.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-discord-dual-modloader-spec.md) after §4.2.

---

# xMusic unified desktop · Discord dual-modloader specification completion (§§5–9)

Neon · 2026-12-28 · Supplement to [2026-12-28-astra-discord-dual-modloader-spec.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-discord-dual-modloader-spec.md) (§§1–4.2)

## 5. Vencord edition (`R9b-V`) — concrete design

### 5.1 Repository layout, metadata and settings contract

Place the plugin and the shared activity-policy golden vectors in a new top-level `discord/` tree (zero edits to `old/`, `tools/`, or existing KMP modules):

```text
discord/
  spec/
    activity-filter-vectors.v1.json           # Single versioned policy corpus for JS, Kotlin and Rust
  vencord/
    xmusicOnlyPresence/
      index.ts                                # Vencord plugin entry (definePlugin, settings, patches, lifecycle gate)
      policy.js                               # Pure zero-dependency filter + uint64 ID validation (ESM)
      policy.d.ts                             # Strict TypeScript declarations for Vencord tsc/esbuild
      plugin-manifest.json                    # Staging manifest: id, pluginName, version, files[], sha256, compat
      README.md                               # Manual userplugins build/inject guide, limits, Discord ToS notice
      LICENSE                                 # MIT (matches legacy plugin license)
      test/
        policy.test.mjs                       # Offline Node built-in test runner (`node --test`), 0 npm deps
```

- **Why `policy.js` + `policy.d.ts`:** Pure ESM runs directly under `node --test` on Node 18/20/22+ with zero `npm install`, zero transpilation, and zero Gradle changes, while Vencord's TypeScript typecheck (`pnpm check`) resolves `policy.d.ts` and esbuild (`pnpm build`) bundles `policy.js`. *(Assumption: verify `policy.js` + `policy.d.ts` import resolution against a real Vencord checkout in D0; if target Vencord's `tsconfig.json` rejects `.js` siblings, switch to `policy.ts` and require Node ≥22.6 `--experimental-strip-types` for `node --test`.)*
- **Plugin identity and branding:**
  - Userplugin directory name: `xmusicOnlyPresence` (camelCase under `<vencord-checkout>\src\userplugins\xmusicOnlyPresence\`).
  - Vencord `name`: `"XMusicOnlyPresence"` — matches [Astra §3.2 step 5](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-discord-dual-modloader-spec.md#L62) (`plugins.XMusicOnlyPresence.enabled` in `settings.json`, matching Vencord's `ignoreActivities` → `IgnoreActivities` naming pattern).
  - `description`: `"Publishes only xMusic Listening activity (and optional Custom Status), hiding games, Spotify and other local activities."`
  - `authors`: `[{ name: "xMusic", id: 0n }]` *(placeholder Snowflake `0n` — pin owner ID in D0 if desired)*.
  - `dependencies`: **none**. Do **not** depend on `UserSettingsAPI` or mutate Discord's native activity-sharing toggle or saved custom status (honoring [Astra §4.1](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-discord-dual-modloader-spec.md#L71)).
- **Settings keys** (declared via `definePluginSettings` from `@api/Settings` and `OptionType` from `@utils/types`; auto-rendered in Vencord's native plugin settings modal, avoiding fragile custom Discord React component imports):
  - `allowedAppId` (`OptionType.STRING`, default `"1576693200893120772"`, `restartNeeded: false`) — single effective ID (never a general allowlist; blank/whitespace-only resolves to bundled default; non-blank invalid value invalidates Listening matching per §4.1).
  - `keepCustomStatus` (`OptionType.BOOLEAN`, default `true`, `restartNeeded: false`).
  - `debug` (`OptionType.BOOLEAN`, default `false`, `restartNeeded: false`) — logs only counts (`activities N -> M`) and patch/config diagnostics via `@utils/Logger`; never logs track titles, artist names, custom status text, user IDs, or tokens.

### 5.2 Pure filter contract (`policy.js`) and uint64 safety

Export pure, side-effect-free functions used by both `index.ts` and `test/policy.test.mjs`:

- `BUNDLED_XMUSIC_APP_ID = "1576693200893120772"`, `MAX_UINT64_STR = "18446744073709551615"`.
- `validatePrefAppId(raw)`: trims outer ASCII whitespace on the **preference only**; blank → `{ ok: true, id: BUNDLED_XMUSIC_APP_ID }`; otherwise must match `/^[1-9][0-9]{0,19}$/` and `(s.length < 20 || s <= MAX_UINT64_STR)`. Rejects JS `number` (critical: `1576693200893120772 > Number.MAX_SAFE_INTEGER = 9007199254740991`, so `Number(...)` silently rounds to `1576693200893120800`), leading zero, `"0"`, signs, fractions, Unicode digits, internal whitespace, and overflow.
- `resolvePolicy({ allowedAppId, keepCustomStatus })`: returns `{ validId: boolean, effectiveId: string | null, keepCustomStatus: boolean }` — invalid `allowedAppId` sets `validId = false, effectiveId = null` (so zero Listening entries pass) while still preserving a valid boolean `keepCustomStatus` (default `true` if non-boolean).
- `canonicalActivityAppId(raw)`: accepts canonical ASCII decimal `string` (no trimming) OR `bigint` in `[1n, 18446744073709551615n]` → string; rejects all JS `number` values, `null`, `undefined`, objects, and malformed strings.
- `isGenuineCustomStatus(item)`: non-null plain object with `Number.isInteger(item.type) && item.type === 4`, `item.application_id == null`, and `(item.id === "custom" || item.name === "Custom Status")` (rejects spoofed `type: 4` carrying an `application_id` or non-object entries).
- `shouldKeepActivity(item, policy)`:
  - `isGenuineCustomStatus(item)` → `policy.keepCustomStatus`
  - `Number.isInteger(item?.type) && item.type === 2` → `policy.validId && canonicalActivityAppId(item.application_id) === policy.effectiveId`
  - everything else (Playing `0`, Streaming `1`, Spotify `2` without matching ID, Watching `3`, Competing `5`, Hang Status `6`, malformed/null/primitive items) → `false`.
- `filterActivities(list, policy)`: if `!Array.isArray(list)`, returns `{ ok: false, changed: false, activities: list, before: 0, after: 0 }` (never throws into Discord). Otherwise builds a new array (never mutates `list`), preserves surviving item references in original order, emits `[]` when all items are removed, and is strictly idempotent.

### 5.3 Vencord patches, lifecycle safety and `IgnoreActivities` coexistence

- **Local-store hooks only (zero network/Gateway patching):**
  - Target 1 — **`LocalActivityStore`** (anchor pattern inspired by Vencord `src/plugins/ignoreActivities/index.tsx`, `find: '="LocalActivityStore",'`, exact regex pinned in D0 against a live Electron Discord bundle): intercept the final assembled local activity list right after all local sources (`LISTENING` / RPC / Spotify / games / `HANG_STATUS` / `CUSTOM_STATUS`) have been appended and immediately before `LocalActivityStore` commits/publishes it, assigning `<arr> = $self.filterLocalActivities(<arr>)`.
  - Target 2 — **`ActivityTrackingStore`** (anchor pattern `find: '="ActivityTrackingStore",'`, `getVisibleRunningGames`, exact regex pinned in D0): wrap visible running games output with `$self.filterRunningGames(<list>)` (returns `[]` while active, since detected games are `type: 0` Playing, never `type: 2` xMusic Listening, without breaking local game detection).
  - **D0 mandatory audit of other local producers:** Before certifying `LOCAL_HOOK_READY`, verify on real Electron Discord whether local Spotify (`SpotifyStore`), Go Live streaming (`ApplicationStreamingStore`), or embedded Discord Activities bypass `LocalActivityStore`. Any unpatched local path that leaks an activity to a second observer blocks promotion and keeps `coverage = UNVERIFIED` / `UNSUPPORTED`.
- **Lifecycle safety (no patch-before-start / post-stop leaks):**
  - Vencord applies Webpack `patches` at module load, not dynamically on `start()`/`stop()`. Maintain module state `let active = false;` flipped in `start()` / `stop()`.
  - `$self.filterLocalActivities(list)` and `$self.filterRunningGames(list)` immediately return `list` untouched when `!active`, and wrap all logic in `try { ... } catch { return list; }` so Discord never crashes on unexpected shapes.
  - On `start()`, `stop()`, or setting change (`onChange`), trigger a best-effort local store refresh only if a verified Flux action/method is pinned in D0; otherwise remain safe and let Discord's next presence recalculation or client reload apply it.
- **Coexistence with Vencord `IgnoreActivities`:**
  - Anchor `XMusicOnlyPresence`'s replacement cleanly so it does not consume or collide with `IgnoreActivities`'s regex span (verify both enabled simultaneously in D0).
  - Never silently disable `IgnoreActivities` ([Astra §3.2](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-discord-dual-modloader-spec.md#L65)). When xMusic's read-only inventory detects `plugins.IgnoreActivities.enabled === true` in `settings.json`, surface an informational `OVERLAPPING_FILTERS` notice (warning that ignoring `Listening` or xMusic inside `IgnoreActivities` can hide xMusic too).
- **Safe failure on unmatched patches:** If a Discord Electron update breaks a regex, Vencord skips the failed patch cleanly without crashing Discord. Because xMusic cannot prove live hook execution from files alone, inventory reports configured vs runtime unknown (or `UNSUPPORTED` when the detected Discord Electron build is outside the pinned compatibility table).

### 5.4 Detection, source-checkout staging and ownership lifecycle (Kotlin)

Because [Vencord custom plugins](https://docs.vencord.dev/installing/custom-plugins/) require a source build (`src/userplugins/` + `pnpm build` + `pnpm inject`), xMusic splits **detection** from **source staging**:

1. **Read-only detection (all Electron channels independently):**
   - Probe `%APPDATA%\Vencord\{dist\patcher.js,settings\settings.json}` (bounded ≤1 MiB for `settings.json`; streaming/allowlisted read of only `plugins.XMusicOnlyPresence.{enabled,allowedAppId,keepCustomStatus,debug}` and `plugins.IgnoreActivities.enabled`).
   - For each validated Electron install (`%LOCALAPPDATA%\{Discord,DiscordPTB,DiscordCanary}\app-<ver>\resources\{app.asar,_app.asar}`), read ≤64 KiB of the small bootstrap `app.asar` inertly (never evaluate JS, never follow arbitrary paths) to classify whether it references:
     - prebuilt `%APPDATA%\Vencord\dist\patcher.js`,
     - a verified user-selected Vencord checkout's `<checkout>\dist\patcher.js`, or
     - unpatched Electron.
   - Prebuilt Vencord without a linked source checkout → report honestly as `compatibility = UNSUPPORTED` (`VENCORD_SOURCE_BUILD_REQUIRED`) with manual instructions; never attempt to overwrite `%APPDATA%\Vencord\dist\patcher.js`.
2. **Verified source-checkout staging (explicit user action only):**
   - User selects a local Vencord checkout directory via `JFileChooser.DIRECTORIES_ONLY` (following the W3-J `DesktopFolderPicker` EDT pattern; persist canonical path DPAPI-encrypted in `FilePrefs` key `discord.vencord.checkout.v1` with entropy `xmusic.discord.vencord.checkout.v1`, reusing `DpapiSecretProtector` as in W3-H).
   - Validate checkout before any write: no reparse points/junctions in path chain ([DesktopPathSafety](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopRunProfile.kt#L211-L264) + Win32 `CreateFileW(FILE_FLAG_OPEN_REPARSE_POINT)` handle checks), no overlap with xMusic profile/cache or `old/`, and pinned checkout markers (`package.json` with `"name": "vencord"` and `build` script, `pnpm-lock.yaml`, `src/plugins/`, `scripts/build/`).
   - **Never run `git`, `pnpm install`, `pnpm build`, or `pnpm inject` automatically.** Under cross-process mutex `Local\xMusic.DiscordVencordStage`:
     - Inspect `<checkout>\src\userplugins\xmusicOnlyPresence\`: if existing files do not match our receipt (`<profile>/discord/vencord-receipt.json`) or bundled manifest SHA-256 → refuse with `plugin = FOREIGN` or `DRIFT` (zero overwrites).
     - Copy staged plugin files (`index.ts`, `policy.js`, `policy.d.ts`, `plugin-manifest.json`, `README.md`, `LICENSE`) into a same-volume temp dir, verify SHA-256, atomically move into place, and write `<profile>/discord/vencord-receipt.json` (`state = "source_staged"`).
     - Show exact manual build steps (`pnpm build`, close Discord, `pnpm inject` if needed, enable `XMusicOnlyPresence` in Vencord Plugins, restart Discord).
   - **Post-build read-only verification:** On explicit Refresh, check `<checkout>\dist\renderer.js` (bounded static presence check for `"XMusicOnlyPresence"` without executing code) + bootstrap `app.asar` association + `settings.json` `enabled`/`allowedAppId`/`keepCustomStatus` to distinguish `SOURCE_STAGED`, `INSTALLED`, `DISABLED`, `DRIFT`, and `ID_MISMATCH`. **Never write Vencord's `settings.json` while Discord is running** (avoids racing Vencord's own writer; show exact ID/toggle mismatch to update in Vencord UI or when Discord is closed).
   - **Safe removal:** Removes `<checkout>\src\userplugins\xmusicOnlyPresence\` only after re-verifying canonical checkout, zero reparse points, and matching file SHA-256 (or explicit drift-removal confirmation), then removes `<profile>/discord/vencord-receipt.json` and instructs the user to run `pnpm build`.
   - **Shared scope & multi-channel:** If one Vencord checkout or `%APPDATA%\Vencord` covers Stable + PTB + Canary, consent preview explicitly enumerates all affected channels/builds and refuses per-channel promises on shared settings.

---

## 6. PhoeCord edition (`R9b-P`) — pragmatic port & safety reconciliation

### 6.1 Reconciling Astra's Gateway constraint with owner's existing plugin

Inspection of [plugin.toml](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tools/phoecord-xmusic-presence/plugin.toml#L1-L30), [src/lib.rs](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tools/phoecord-xmusic-presence/src/lib.rs#L1-L286), [Cargo.toml](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tools/phoecord-xmusic-presence/Cargo.toml#L13-L16) (`phoecord-plugin-sdk` tag `v1.5.7`), and [phoecord.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L1-L916) confirms two simultaneous facts:

1. **Astra's architectural finding stands:** PhoeCord's Plugin API v1 (`layers = ["network"]`, `events = ["send:2", "send:3"]`) filters outgoing Gateway `IDENTIFY` / `PRESENCE_UPDATE` frames and offers **no** local pre-publish host store hook. PhoeCord and Vencord do **not** share a transport or risk profile.
2. **Owner's live setup must be respected:** The owner already built and runs `xmusic_only_presence` v0.1.0 (`plugin.wasm`, 70,683 bytes, SHA-256 `ea87f22011c2357bd1785c4a22b63b037a8245dd2d97a62a709a9cabb989e0c5`, per [test_phoecord.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tests/test_phoecord.py#L102-L106)) under `%APPDATA%\phoecord\plugins\xmusic_only_presence\`.

Resolve this honestly with a **two-tier pragmatic split** — never silently rewriting/deleting the user's existing plugin, and never labeling Gateway-frame filtering as `LOCAL_HOOK_READY`:

| Tier | Scope | Ships when | Honest status / coverage |
|---|---|---|---|
| **Tier 1 (Default, ships in Wave 6-D)** | Full read-only PhoeCord + Phoenix inventory, config/drift audit (`allowed_app_ids`, `keep_custom_status`, `plugins_off`, `debug_log`), and explicit safe **Remove/Cleanup** (CLI `remove` + verified fallback + surgical TOML strip). Zero Gateway-rewriting WASM installed by xMusic. | **Now (Wave 6-D)** — 100% compliant with [Astra §1–§3](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-discord-dual-modloader-spec.md#L11) | Existing manual plugin shown as `plugin = LEGACY`, `coverage = UNSUPPORTED`, reason `NO_LOCAL_HOOK` (never auto-adopted, never auto-deleted) |
| **Tier 2 (Owner-gated opt-in bridge)** | Copy static assets + Rust source from read-only `old/` into new unified `discord/phoecord/xmusic_only_presence/` with recorded provenance; allow explicit risk-acknowledged install + `plugins import` sync behind `discord.phoecord.network_opt_in = "1"` (default `"0"`). | **Only if owner explicitly approves Tier 2** (§9 Q1) | Shown with explicit warning + distinct `coverage = LEGACY_NETWORK_MODE` (separate from Vencord's `LOCAL_HOOK_READY`); Astra's compliant local-hook milestone stays **OPEN** |

### 6.2 Concrete bugs found in legacy `phoecord.py` & `lib.rs` to fix in the Kotlin port

When porting the safe lifecycle layer from [phoecord.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py) into desktop Kotlin (`DiscordPhoeCordManager.kt` + `PhoeCordToml.kt`), fix all 10 verified defects:

1. **Arbitrary executable via env vars ([phoecord.py:82-84](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L82-L84)):** `PHOECORD_EXE`/`PHOECORD_DATA`/`PHOECORD_CONFIG` redirect subprocess execution. **Fix:** Remove env overrides in production; resolve only via Windows Known Folders (`%LOCALAPPDATA%\PhoeCord\phoecord.exe`, `%APPDATA%\phoecord`) + injected `KnownRoots` in tests, and verify CLI PE metadata + pinned SHA-256 before executing.
2. **Silent startup adoption ([phoecord.py:700-726](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L700-L726)):** Auto-adopts a 2-file match on startup and mutates settings/receipt without user action. **Fix:** Zero startup scans or silent adoption; require explicit user Refresh + explicit Adopt/Remove action.
3. **Receipt-only deletion ([phoecord.py:881-890](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L881-L890)):** Fallback `shutil.rmtree` trusts receipt existence alone even if files in `plugin_dir` were later edited. **Fix:** Re-verify SHA-256 of every file inside `plugin_dir` against receipt/manifest before deletion; refuse on drift unless user confirms.
4. **Shallow reparse check & TOCTOU ([phoecord.py:102-122](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L102-L122)):** Only walks upward from target path; misses symlinks/junctions *inside* `plugin_dir` (`i18n/`, `plugin.wasm`). **Fix:** Check ancestor chain AND every child entry with `NOFOLLOW_LINKS` + Win32 `FILE_ATTRIBUTE_REPARSE_POINT` / `CreateFileW(FILE_FLAG_OPEN_REPARSE_POINT)` (mirroring W3-H's `WindowsMusicFileAccess` pattern).
5. **Fragile TOML parser/stripper ([phoecord.py:317-406](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L317-L406)):** `_HEADER_RE` breaks on `[[array.of.tables]]` and quoted keys with dots (`[plugins."a.b"]`); dotted keys (`plugins.xmusic_only_presence.enabled = true`) or inline tables (`plugins = { ... }`) aren't stripped. **Fix:** Implement a bounded strict TOML subset parser + comment-preserving surgical stripper in `PhoeCordToml.kt` (supporting UTF-8 BOM, CRLF/LF, multiline `plugins_off`, quoted table keys, subtables) with mandatory post-edit structural re-parse verification; fail closed (`CONFIG_UNSUPPORTED_TOML`) rather than corrupting `config.toml`.
6. **Substring process heuristic & `tasklist` fallback ([phoecord.py:494-571](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L494-L571)):** Checks `"phoenix-" in low`, misses PTB/Canary, falls back to `tasklist`. **Fix:** Use Astra §3.2 probes 1–2 (`CreateToolhelp32Snapshot` + `QueryFullProcessImageNameW` + canonical file identity + PE check; zero `tasklist`).
7. **Raw CLI stderr in UI ([phoecord.py:798-813](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L798-L813)):** Leaks paths/OS messages into Settings detail. **Fix:** Map exit code and sharing-violation retry (`WinError 32` / `ERROR_SHARING_VIOLATION`) to bounded localized codes only.
8. **Unicode digit bypass in `effective_client_id` ([discord_rpc.py:80-86](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/discord_rpc.py#L80-L86)):** Python `str.isdigit()` accepts Arabic-Indic/superscript digits (`"١٢٣"`, `"²"`). **Fix:** Enforce strict ASCII `^[1-9][0-9]{0,19}$` + uint64 range in shared Kotlin/JS/Rust validator.
9. **Legacy Rust `lib.rs` policy deltas ([lib.rs:93-105, 214-238](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tools/phoecord-xmusic-presence/src/lib.rs#L93-L105)):** v0.1.0 falls back to `BUNDLED_XMUSIC_APP_ID` if `allowed_app_ids` contains only malformed values (violating §4.1 fail-closed rule), trims `application_id` inside activity frames, and accepts any `type == 4` without checking genuine custom-status shape. **Fix:** Keep v0.1.0 hash pinned as legacy reference if Tier 2 is approved, or rebuild v0.2.0 against `activity-filter-vectors.v1.json` before any Tier 2 promotion; document the delta explicitly in provenance.
10. **Profile isolation ([phoecord.py:91](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py#L91)):** Legacy wrote `%LOCALAPPDATA%\xMusic\phoecord-presence.json`. **Fix:** Unified writes receipts exclusively under `<profileDir>/discord/phoecord-receipt.json` (inside `xMusic-Unified`, never legacy `%LOCALAPPDATA%\xMusic\`, per [DesktopOs.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopOs.kt#L32-L35)), while keeping cross-process Windows mutex `Local\xMusic.PhoeCordPresence` so old and unified installers/cleaners never race on `%APPDATA%\phoecord\`.

### 6.3 Asset provenance rule (if Tier 2 is approved)

`old/` is strictly read-only and must **never** be a Gradle/build input. If Tier 2 is approved, copy static files (`plugin.toml`, `plugin.wasm`, `LICENSE`, `README.md`, `i18n/{en,ru}.ftl`) and Rust source (`Cargo.toml`, `src/lib.rs`) into new `discord/phoecord/xmusic_only_presence/` with a `PROVENANCE.md` recording: source repo `old/xmusic-desktop`, commit SHA (`549595c`), exact SHA-256 of every copied file, MIT license, `phoecord-plugin-sdk v1.5.7`, and explicit `gateway-frame-rewrite` quarantine classification.

---

## 7. Work packages, file allowlists & integration points

### 7.1 Wave 3 coordination & invariants

- **Wave 3 ownership respected:** Verified in [2026-12-28-astra-port-wave3-spec.md §2.0](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-port-wave3-spec.md#L146-L303) (`QUEUE.md` was not present at checked repo paths; check any live coordinator queue before D6): W3-E/W3-J own `DesktopUiBindings.kt`, `App.kt`, `Pages.kt`; W3-F/W3-J own `DesktopGraph.kt`, `Main.kt`, and reserve `apps/desktop/build.gradle.kts`.
- **Zero-conflict parallelism:** Packages **D0–D5** touch **only new files** under `discord/` and `apps/desktop/src/{desktopMain,desktopTest}/kotlin/win/milmanart/xmusic/desktop/discord/` — safe to implement and test completely before W3-J lands. **D6** (wiring into `DesktopGraph.kt`, `Main.kt`, `DesktopSettingsCard.kt`) executes **only after W3-J merges**.
- **Unmodified boundaries:** Zero edits to `old/`, `tools/`, Android/iOS sources, `:audio`, `:player`, `:net`, `:connect`, `:offload`, `:ml`, or any of the **73 `copy` targets** in [tools/upstream-manifest.json](file:///C:/Users/milma/RiderProjects/xMusic/tools/upstream-manifest.json).
- **Zero new Gradle dependencies:** [apps/desktop/build.gradle.kts](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/build.gradle.kts#L34-L40) and [gradle/libs.versions.toml](file:///C:/Users/milma/RiderProjects/xMusic/gradle/libs.versions.toml#L23-L60) already provide `jna-platform` (`5.18.1`), `kotlinx-serialization-json` (`1.13.0`), and `kotlinx-coroutines-core/swing` (`1.11.0`). No Gradle file change is needed for D0–D5; for D6, either copy staged plugin templates into `apps/desktop/src/desktopMain/resources/discord/` with a hash-parity test against `discord/` (keeping `apps/desktop/build.gradle.kts` untouched) OR add one read-only resource source dir in D6 only if justified.

### 7.2 Ordered work packages & exclusive allowlists

Let `DD = apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/discord` and `DDT = apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/discord`.

| Pkg | Depends on | Exclusive allowlist | Deliverables |
|---|---|---|---|
| **D0** | None | `discord/spec/activity-filter-vectors.v1.json`, `discord/spec/compatibility-matrix.v1.json` | Pin golden activity-policy vectors (type 0/1/2/3/4/5/6, Spotify, uint64 boundary `2^53`, `2^64-1`, `2^64`, malformed IDs, custom status edge cases, idempotency, empty-list clear) and initial compatibility matrix (Electron/Phoenix layouts, PE publisher checks, Vencord checkout markers, PhoeCord CLI SHA-256). |
| **D1** | D0 | `DD/{DiscordModels,DiscordPolicy,DiscordInventoryPorts,DiscordInventoryReducer,WindowsDiscordProbes}.kt`, `DDT/{DiscordPolicyTest,DiscordInventoryReducerTest,WindowsDiscordProbesTest}.kt` | `DiscordService` interface (§3.1), snapshot/model types, strict ASCII uint64 ID validator + policy matching `activity-filter-vectors.v1.json`, pure reducer over injected `Clock`/`KnownRoots`/`SafeFiles`/`ProcessSnapshot`/`PipeNames`, Windows JNA probes (Known Folders, Toolhelp + `QueryFullProcessImageNameW`, `FindFirstFileW` pipe names with zero opens, bounded reads/caps, PE metadata check). |
| **D2** | D0, D1 | `DD/{DiscordRpcProtocol,WindowsNamedPipeTransport,DiscordRpcPublisher}.kt`, `DDT/{DiscordRpcProtocolTest,WindowsDiscordRpcTest}.kt` | Minimal Discord IPC client (§4.2): LE 8-byte framing, 64 KiB cap, handshake v1, nonce ack, `GetNamedPipeServerProcessId` peer verification, Listening payload (128 Unicode scalar trim, `U+2009` pad, frozen seek timestamps, validated HTTPS links, approved art/CDN hosts, Focus badge), `SET_ACTIVITY` clear, 4 s/60 s coalescing, 15 s/5 s bounded retry, isolated status enum. |
| **D3** | D0 | `discord/vencord/xmusicOnlyPresence/{index.ts,policy.js,policy.d.ts,plugin-manifest.json,README.md,LICENSE,test/policy.test.mjs}` | Complete Vencord plugin source, pure ESM filter passing all `activity-filter-vectors.v1.json` cases under `node --test`, `LocalActivityStore` + `ActivityTrackingStore` patches with `start()`/`stop()` active gate and fail-open `try/catch`, `IgnoreActivities` coexistence guard. |
| **D4** | D1, D3 | `DD/{DiscordVencordManager,DiscordReceipts,DiscordMutex}.kt`, `DDT/{DiscordVencordManagerTest,DiscordPathSafetyTest}.kt` | Checkout validation, cross-process `Local\xMusic.DiscordVencordStage` mutex, atomic staging into `src/userplugins/xmusicOnlyPresence`, SHA-256 receipt (`<profile>/discord/vencord-receipt.json`), read-only `settings.json` / bootstrap `app.asar` / `dist/` verification, shared-scope multi-channel preview, safe removal. |
| **D5** | D1, D4 | `DD/{PhoeCordToml,DiscordPhoeCordManager}.kt`, `DDT/{PhoeCordTomlTest,DiscordPhoeCordManagerTest}.kt` *(+ optional Tier 2 `discord/phoecord/xmusic_only_presence/*` + `PROVENANCE.md` only if owner approves §9 Q1)* | Strict bounded TOML parser/stripper (BOM, CRLF, multiline `plugins_off`, fail-closed on unsupported syntax), `Local\xMusic.PhoeCordPresence` mutex, read-only legacy/drift status, safe explicit cleanup (hash-verified before delete, `ca.pem` & other plugins untouched); Tier 2 warning-gated CLI `install`/`plugins import` only if approved. |
| **D6** | **Post-W3-J merge** + D1–D5 | `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/{DesktopGraph.kt,Main.kt,DesktopSettingsCard.kt}`, `DD/DesktopDiscordCard.kt`, `DDT/{DesktopDiscordGraphTest,DesktopDiscordCardUiTest}.kt` *(+ optional `FeatureKey.kt`/`CapabilityUi.kt` only if §9 Q4 approves `DISCORD_PRESENCE`)* | Wire `DesktopDiscordService` into [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt): construct off-UI (noop in `smoke` & non-Windows), observe `combine(player.ui, player.progress, connectUiFlow)` alongside line 329 remote guard (R9a opt-in only), suspend/clear in `onPowerSuspend()`, cancel/clear/close in `runCleanup()` and `create()` catch unwind. Render collapsible opt-in Discord section inside [DesktopSettingsCard.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopSettingsCard.kt) (zero changes needed to [DesktopUiBindings.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopUiBindings.kt) or `:ui` pages!) with explicit Refresh, consent preview, checkout folder picker (`JFileChooser.DIRECTORIES_ONLY` on EDT), and honest per-target badges. |

### 7.3 Preferences (`FilePrefs`) & capability status mapping

All keys in [FilePrefs.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/FilePrefs.kt) avoid its `SECRET_KEY_MARKERS` (`cookie/password/passwd/secret/token/authorization/credential`):

- `discord.enabled` (`"0"` default, opt-in; legacy `discord_enabled` was `True` in [settings.py:43](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/settings.py#L43)) — R9a RPC toggle.
- `discord.client_id` (`""` default → `"1576693200893120772"`; legacy `discord_client_id`).
- `discord.show_instrumental` (`"1"` default; legacy `discord_show_instrumental`).
- `discord.keep_custom_status` (`"1"` default; legacy `discord_keep_custom_status`).
- `discord.filter.vencord.desired` (`"0"` default) & `discord.filter.phoecord.desired` (`"0"` default) — splits legacy `discord_only_xmusic` per loader so choices persist independently across restarts without authorizing automatic writes.
- `discord.vencord.checkout.v1` (absent default) — Base64 current-user DPAPI blob (entropy `xmusic.discord.vencord.checkout.v1`) holding canonical Vencord checkout path (matches W3-H `downloads.folder.v1` privacy bar; unreadable blob → `BLOCKED`, never silently unset).
- `discord.phoecord.network_opt_in` (`"0"` default, Tier 2 only) — explicit risk acknowledgement for Gateway-frame filtering.
- **Capabilities:** Keep [FeatureKey.kt](file:///C:/Users/milma/RiderProjects/xMusic/base/src/commonMain/kotlin/win/milmanart/xmusic/capability/FeatureKey.kt) unchanged during D0–D5. In D6, either surface Discord RPC & per-loader statuses directly in `DesktopDiscordCard` via `DiscordService.state` (zero `:base`/`:ui`/Android churn) OR add `FeatureKey.DISCORD_PRESENCE(FeatureCategory.SYSTEM)` with matching RU/EN strings in [CapabilityUi.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/CapabilityUi.kt), [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L1359-L1452), and Android defaults if global capability-table visibility is wanted (§9 Q4).

---

## 8. Verification, test fixtures & gate checklist

### 8.1 Automated offline gates (Windows PowerShell, JDK 21, zero network)

Follow the offline pattern from [2026-12-28-astra-port-wave3-spec.md §3.2](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-port-wave3-spec.md#L332-L414). Use one PowerShell session from repo root:

```powershell
$ErrorActionPreference = 'Stop'
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10' }
$env:Path = (Join-Path $env:JAVA_HOME 'bin') + ';' + $env:Path
function Assert-XMusicExit { if ($LASTEXITCODE -ne 0) { throw "Command failed ($LASTEXITCODE)" } }
& (Join-Path $env:JAVA_HOME 'bin\java.exe') -version; Assert-XMusicExit
node --version; Assert-XMusicExit
$nativeArgs = @('-PxcoreDir=native/xcore/build/windows-x64','-PsmtcDir=native/win_smtc/build/windows-x64')
$gradleArgs = @('--offline','--console=plain','--rerun-tasks')

# 1. Pure JS Vencord policy & golden vectors (offline, 0 npm deps)
node --test .\discord\vencord\xmusicOnlyPresence\test\policy.test.mjs
Assert-XMusicExit

# 2. Desktop Kotlin unit + synthetic fixture + loopback named-pipe tests
.\gradlew.bat :apps:desktop:desktopTest @nativeArgs @gradleArgs
Assert-XMusicExit

# 3. Full Kotlin + Android regression (required for D6 / any shared module touch)
.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest :apps:android:compileDebugKotlin :apps:android:testDebugUnitTest @nativeArgs @gradleArgs
Assert-XMusicExit

# 4. Scope, read-only old/tools, and 73-copy mobile drift gate (replace $base with merged post-W3 SHA)
$base = '<merged-base-sha>'
git diff --check $base; Assert-XMusicExit
git diff --exit-code $base -- old tools; Assert-XMusicExit
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1; Assert-XMusicExit
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\sync-mobile.ps1 -Mode Check; Assert-XMusicExit

# 5. Stage & smoke gate (must make ZERO Discord probes/pipes/fs touches and exit 0 cleanly)
.\gradlew.bat :apps:desktop:stageDesktopRuntime :apps:desktop:verifyDesktopArgfile @nativeArgs @gradleArgs
Assert-XMusicExit
.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000
Assert-XMusicExit
```

*(If Tier 2 Rust source is copied/updated under `discord/phoecord/xmusic_only_presence/`, additionally run `cargo test --offline` inside that crate.)*

### 8.2 Synthetic fixture test matrix (mandatory before D6 sign-off)

- **Golden policy parity (`policy.test.mjs` + `DiscordPolicyTest`):** Identical assertions over `discord/spec/activity-filter-vectors.v1.json` — default ID, custom uint64 override (`1`, `18446744073709551615`), overflow (`18446744073709551616`), JS `Number` rejection (`1576693200893120772` as number vs string), leading zero, `"0"`, Unicode digits, invalid override blocks Listening while honoring `keepCustomStatus`, genuine vs spoofed `type: 4`, Spotify `type: 2` dropped, Playing/Streaming/Watching/Competing/Hang dropped, empty list emitted, no input mutation, idempotency.
- **Inventory & targeting (`DiscordInventoryReducerTest`, `WindowsDiscordProbesTest`):**
  - Classic Electron (`Stable`/`PTB`/`Canary` `app-<ver>` + `resources\app.asar`) vs Phoenix (`phoenix-<ver>`) vs dual simultaneous installs + dormant PTB + `Update.exe` / empty dir / untrusted PE rejection.
  - Pipe name enumeration (`discord-ipc-0`, `discord-ipc-2`, `discord-ipc-10` sorted numerically as `0, 2, 10`; rejects `discord-ipc-01`, `discord-ipc-1000`, non-ASCII; verifies **zero** open/connect probes during scan).
  - Multi-target independence: PhoeCord blocked (`NO_LOCAL_HOOK`) while Vencord target remains actionable; shared Vencord destination affecting Stable + PTB emits shared-scope warning; two active filters on one host emit `OVERLAPPING_FILTERS`; 30 s monotonic staleness badge; scan cap truncation (`>32` versions, `>64` pipes, `>1 MiB` config) yields `PARTIAL` and blocks writes.
- **R9a RPC (`DiscordRpcProtocolTest`, `WindowsDiscordRpcTest`):** Real temporary Windows Named Pipe (`\\.\pipe\xmusic-test-ipc-*`): LE 8-byte framing, partial read/write chunks, 64 KiB oversize rejection, handshake v1 + nonce ack, `GetNamedPipeServerProcessId` peer check mismatch rejection, 128-scalar truncation, 1-char `U+2009` padding, frozen seek timestamps, pause/remote/suspend/shutdown `SET_ACTIVITY` clear, close even when clear fails, 4 s/60 s coalescing, 15 s/5 s single retry.
- **Vencord & PhoeCord safety (`DiscordVencordManagerTest`, `DiscordPhoeCordManagerTest`, `PhoeCordTomlTest`, `DiscordPathSafetyTest`):**
  - Prebuilt `%APPDATA%\Vencord` → `VENCORD_SOURCE_BUILD_REQUIRED`; invalid folder rejected; valid mock checkout stages 6 files + receipt; tampered file → `DRIFT`/`FOREIGN` no overwrite; `settings.json` streaming read ignores unrelated plugins and detects `IgnoreActivities`; safe removal verifies hashes.
  - PhoeCord legacy detection leaves existing files untouched; surgical TOML strip handles UTF-8 BOM, CRLF, comments, multiline `plugins_off`, subtables, quoted keys, and fails closed on malformed/inline-table TOML; `ca.pem` & unrelated `[plugins.no_track]` survive untouched; cross-process mutex contention → `BUSY`.
  - Real temp symlink/junction tests (where OS permits) **plus** injected `SafeFiles` reparse/Unicode-Cyrillic/denied-access/size-cap fakes; smoke test verifies zero Discord IO or pipes on startup/shutdown.

### 8.3 Separate manual real-client qualification (never claimed from automated tests)

Do **not** mark R9b-V or R9b-P qualified until verified manually on a real Windows rig with a **second consenting observer Discord account** (recording exact Discord build, Vencord/PhoeCord commit/version, and SHA):

1. **Vencord (R9b-V):** Stage plugin into real Vencord checkout → `pnpm check` & `pnpm build` (clean, 0 errors) → `pnpm inject` into Electron Discord → enable `XMusicOnlyPresence` → test (a) game + xMusic playing, (b) Spotify desktop + xMusic playing, (c) xMusic paused/closed with game running, (d) `keepCustomStatus = true` vs `false`, (e) coexistence with `IgnoreActivities` enabled, (f) Discord client update re-check. Confirm from observer account that only xMusic Listening (+ optional Custom Status) appears.
2. **PhoeCord (R9b-P):** Against live `%LOCALAPPDATA%\PhoeCord` + Discord Phoenix, verify Tier 1 read-only detection, drift reporting (e.g. `debug_log = true` / custom ID), and explicit safe removal on a test backup; if Tier 2 is approved, verify explicit opt-in consent, `install`/`plugins import`, and observer verification on Phoenix.

---

## 9. Open questions, assumptions & honest limits

### 9.1 Decisions needed from the owner

1. **PhoeCord Tier 2 gate:** Should Wave 6-D ship **Tier 1 only** (read-only inventory, drift audit, safe removal; PhoeCord publishing stays `NO_LOCAL_HOOK` until upstream adds a non-network local hook), OR also include **Tier 2** (explicit warning-gated `discord.phoecord.network_opt_in` bundling `xmusic_only_presence` with recorded provenance and honest `LEGACY_NETWORK_MODE` badge)?
2. **RPC default (`discord.enabled`):** Confirm opt-in `"0"` (matching [Astra §1](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-discord-dual-modloader-spec.md#L9) and [modular plan §3](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-modular-architecture-plan.md#L92)) vs legacy `"1"` ([settings.py:43](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/settings.py#L43)).
3. **Custom Status strict mode (`keepCustomStatus = false`) on Vencord:** Confirm that removing `type: 4` from the local activity list without modifying Discord's saved custom status is acceptable, and that any server-synced custom status residual seen by an observer is reported honestly as `"strict status suppression unavailable on this client"`.
4. **Capability table wiring & Vencord author ID:** Add `FeatureKey.DISCORD_PRESENCE` in `:base` during D6 (updating desktop/Android exhaustive tables) or keep Discord status local to `DesktopSettingsCard` until modularization? Provide owner Discord Snowflake ID if wanted in Vencord `authors` metadata.

### 9.2 Explicit assumptions & honest limits

- **Vencord source-build requirement:** Official Vencord prebuilt installs (`%APPDATA%\Vencord`) cannot load external plugins dynamically; `R9b-V` requires a user-owned Vencord source checkout and manual `pnpm build`/`pnpm inject`.
- **Vencord internal store fragility:** `LocalActivityStore` and `ActivityTrackingStore` are unversioned internal Discord Webpack modules; exact patch regexes are assumptions until pinned against a live Electron Discord bundle in D0 and can break on any Discord Electron update (failing safe without crashing Discord, dropping coverage to unverified/unsupported).
- **Phoenix local hook absent:** Reviewed PhoeCord Plugin API v1 (`wit/phoecord.wit`, SDK `v1.5.7`) exposes no local pre-publish activity hook; Phoenix × Vencord remains `UNSUPPORTED_HOST` and Phoenix × PhoeCord remains `NO_LOCAL_HOOK` for compliant local-only filtering.
- **Non-local activity sources:** Neither R9b-V nor R9b-P can suppress server-side connected integrations (e.g. Discord ↔ Spotify account link) or activities sent by another device (phone/console).
- **Discord Terms of Service risk:** Both Vencord and PhoeCord are unauthorized third-party client modifications ([Discord Terms](https://discord.com/terms)); xMusic must explain account risk before consent and never promise official approval or guaranteed invisibility.
- **Read-only inspection scope:** Grounded in direct reads of [2026-12-28-astra-discord-dual-modloader-spec.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-discord-dual-modloader-spec.md), [2026-12-28-astra-port-wave3-spec.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-port-wave3-spec.md), [2026-12-28-astra-modular-architecture-plan.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-28-astra-modular-architecture-plan.md), [2026-12-27-neon-parity-audit-part2.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-neon-parity-audit-part2.md), [phoecord.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py), [discord_rpc.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/discord_rpc.py), [discord_app.json](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/discord_app.json), [settings.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/settings.py), [test_phoecord.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tests/test_phoecord.py), [plugin.toml](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tools/phoecord-xmusic-presence/plugin.toml), [src/lib.rs](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tools/phoecord-xmusic-presence/src/lib.rs), [Cargo.toml](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/tools/phoecord-xmusic-presence/Cargo.toml), [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt), [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt), [DesktopSettingsCard.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopSettingsCard.kt), [DesktopRunProfile.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopRunProfile.kt), [FilePrefs.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/FilePrefs.kt), [DesktopOs.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopOs.kt), [DesktopUiBindings.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopUiBindings.kt), [FeatureKey.kt](file:///C:/Users/milma/RiderProjects/xMusic/base/src/commonMain/kotlin/win/milmanart/xmusic/capability/FeatureKey.kt), [FeatureState.kt](file:///C:/Users/milma/RiderProjects/xMusic/base/src/commonMain/kotlin/win/milmanart/xmusic/capability/FeatureState.kt), [apps/desktop/build.gradle.kts](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/build.gradle.kts), and [gradle/libs.versions.toml](file:///C:/Users/milma/RiderProjects/xMusic/gradle/libs.versions.toml). No live Discord/Vencord/PhoeCord installations, builds, or tests were executed during this pass.
