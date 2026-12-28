# xMusic Only Presence — Vencord userplugin

Shows only **xMusic Listening** activity (and optional Discord Custom Status) in
your local Discord activity list. Games, Spotify and other Rich Presence
activities are filtered before Discord publishes your presence.

## Important limits

- This plugin filters **local activity stores only** (`LocalActivityStore` and
  `ActivityTrackingStore`). It does not read or rewrite Gateway frames, your
  account, messages or tokens, and does not change Discord's saved Custom Status.
- Activities merged server-side (for example a linked Spotify account) or sent
  from another device cannot be suppressed by a local plugin.
- Vencord custom plugins require a source build (`src/userplugins`). A regular
  prebuilt Vencord install cannot load this directory dynamically.
- Discord/Vencord updates can change the internal module names or bundle code.
  You may need to update Vencord or this plugin; Discord stays running if a
  patch stops matching.
- Client modifications are not officially supported by Discord. Use at your own
  risk according to Discord's Terms.

## Install (manual)

1. Build Vencord from source using the official instructions.
2. Copy this directory to `<vencord-checkout>/src/userplugins/xmusicOnlyPresence/`.
3. From the Vencord checkout run `pnpm build` (and `pnpm inject` if required by
   your install), then restart Discord.
4. Enable **XMusicOnlyPresence** in Vencord → Settings → Plugins.
5. Set `allowedAppId` to your xMusic Discord application ID (default
   `1576693200893120772`) and choose whether to keep Custom Status.

The xMusic desktop app can stage these files into a verified checkout and track
what it copied with a SHA-256 receipt; it never runs `pnpm` or `git` for you and
never writes Vencord's `settings.json` while Discord is running.

## Development test

```powershell
node --test test/policy.test.mjs
```

The pure policy vectors live in `../../../spec/activity-filter-vectors.v1.json`.
