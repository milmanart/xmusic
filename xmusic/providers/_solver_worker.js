// Long-lived Deno worker for YouTube sig/n challenges via yt_dlp_ejs.
// Invoked: deno run --no-prompt --no-remote --no-lock --node-modules-dir=none --no-config --no-npm --allow-read=<dir> _solver_worker.js <lib.min.js> <core.min.js>
const [libPath, corePath] = Deno.args;
const libCode = Deno.readTextFileSync(libPath);
const coreCode = Deno.readTextFileSync(corePath);
(0, eval)(libCode);
Object.assign(globalThis, globalThis.lib);
(0, eval)(coreCode);

const players = new Map();
const dec = new TextDecoder();
const enc = new TextEncoder();
let buf = "";

function respond(obj) {
  const line = enc.encode(JSON.stringify(obj) + "\n");
  let off = 0;
  while (off < line.length) {
    off += Deno.stdout.writeSync(line.subarray(off));
  }
}

for await (const chunk of Deno.stdin.readable) {
  buf += dec.decode(chunk, { stream: true });
  for (;;) {
    const nl = buf.indexOf("\n");
    if (nl < 0) break;
    const raw = buf.slice(0, nl).trim();
    buf = buf.slice(nl + 1);
    if (!raw) continue;
    let req;
    try {
      req = JSON.parse(raw);
    } catch (e) {
      respond({ id: null, type: "error", error: String(e) });
      continue;
    }
    const id = req.id ?? null;
    try {
      const key = req.player_key || "";
      const pre = key ? players.get(key) : undefined;
      if (pre) {
        players.delete(key);
        players.set(key, pre);
        const out = globalThis.jsc({ type: "preprocessed", preprocessed_player: pre, requests: req.requests });
        respond({ id, cached: true, ...out });
      } else {
        if (!req.player) {
          respond({ id, type: "error", error: "player_required" });
          continue;
        }
        const out = globalThis.jsc({
          type: "player",
          player: req.player,
          requests: req.requests,
          output_preprocessed: Boolean(key),
        });
        if (out && out.type === "result" && key && out.preprocessed_player) {
          if (players.size >= 4) {
            players.delete(players.keys().next().value);
          }
          players.set(key, out.preprocessed_player);
        }
        if (out && "preprocessed_player" in out) delete out.preprocessed_player;
        respond({ id, cached: false, ...out });
      }
    } catch (e) {
      respond({ id, type: "error", error: e instanceof Error ? `${e.message}\n${e.stack}` : String(e) });
    }
  }
}
