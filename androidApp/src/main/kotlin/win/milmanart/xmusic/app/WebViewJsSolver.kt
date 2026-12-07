package win.milmanart.xmusic.app

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import win.milmanart.xmusic.innertube.JsChallengeSolver
import win.milmanart.xmusic.xlog

/**
 * Headless Chromium V8 challenge solver backed by a single lazy [WebView] executing `assets/yt_solver/lib.min.js`
 * and `core.min.js` (`yt_dlp_ejs`). Preprocessed players are cached in-JS by `playerKey`.
 */
class WebViewJsSolver(private val context: Context) : JsChallengeSolver {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mutex = Mutex()
    @Volatile private var webView: WebView? = null
    @Volatile private var loaded = false

    override suspend fun solve(
        playerKey: String,
        getPlayerJs: suspend () -> String,
        nChallenges: List<String>,
        sigChallenges: List<String>,
    ): Pair<Map<String, String>, Map<String, String>> = withTimeout(SOLVE_TIMEOUT_MS) {
        mutex.withLock {
            val wv = ensureReady()
            val reqs = buildList {
                if (nChallenges.isNotEmpty()) add("n" to nChallenges)
                if (sigChallenges.isNotEmpty()) add("sig" to sigChallenges)
            }
            if (reqs.isEmpty()) return@withLock emptyMap<String, String>() to emptyMap()

            var resp = evalSolve(wv, playerKey, playerCode = null, reqs = reqs)
            if (resp.str("type") == "error" && resp.str("error")?.contains("player_required") == true) {
                val playerCode = getPlayerJs()
                resp = evalSolve(wv, playerKey, playerCode = playerCode, reqs = reqs)
            }
            if (resp.str("type") != "result") {
                error("JS solver error: ${resp.str("error") ?: "unknown"}")
            }
            val arr = resp["responses"] as? JsonArray ?: error("JS solver missing responses")
            val nMap = LinkedHashMap<String, String>()
            val sigMap = LinkedHashMap<String, String>()
            for ((idx, pair) in reqs.withIndex()) {
                val item = arr.getOrNull(idx) as? JsonObject ?: continue
                if (item.str("type") == "error") {
                    error("JS challenge error (${pair.first}): ${item.str("error")}")
                }
                val data = item["data"] as? JsonObject ?: continue
                val target = if (pair.first == "n") nMap else sigMap
                for ((k, v) in data) {
                    val sval = (v as? JsonPrimitive)?.contentOrNull ?: continue
                    target[k] = sval
                }
            }
            nMap to sigMap
        }
    }

    private suspend fun ensureReady(): WebView {
        val existing = webView
        if (existing != null && loaded) {
            // The page can lose its globals (a navigation slipped through, or the renderer died): every later solve
            // would then fail and playback would silently drop to the signed-out clients (Opus ~130 instead of 774).
            val alive = withContext(Dispatchers.Main) { evalJsOnMain(existing, "typeof globalThis.__xmusicSolve") }
            if (alive == "\"function\"") return existing
            xlog("yt_solver: runtime lost, reloading")
            discard()
        }
        return withContext(Dispatchers.Main) {
            val cur = webView
            if (cur != null && loaded) return@withContext cur

            val pageDone = CompletableDeferred<Unit>()
            @SuppressLint("SetJavaScriptEnabled")
            val wv = WebView(context.applicationContext).apply {
                settings.apply {
                    javaScriptEnabled = true
                    blockNetworkLoads = true
                    allowFileAccess = false
                    domStorageEnabled = false
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        return if (request.url.toString() == BASE_URL) null
                        else WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }

                    // The player code assigns `location` while it is preprocessed; in a browser that navigates
                    // away from this page and drops the solver. Nothing here may ever leave the blank page.
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

                    override fun onPageFinished(view: WebView, url: String?) {
                        pageDone.complete(Unit)
                    }

                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        xlog("yt_solver: renderer gone (crash=${detail.didCrash()})")
                        if (webView === view) {
                            webView = null
                            loaded = false
                        }
                        view.destroy()
                        return true
                    }
                }
                loadDataWithBaseURL(BASE_URL, "<!doctype html><html></html>", "text/html", "utf-8", null)
            }
            pageDone.await()

            val libJs = context.assets.open("yt_solver/lib.min.js").bufferedReader().use { it.readText() }
            val coreJs = context.assets.open("yt_solver/core.min.js").bufferedReader().use { it.readText() }
            evalJsOnMain(wv, libJs)
            evalJsOnMain(wv, "Object.assign(globalThis, globalThis.lib);")
            evalJsOnMain(wv, coreJs)
            val ok = evalJsOnMain(wv, HELPER_JS)
            if (!ok.contains("ok")) {
                wv.destroy()
                error("yt_solver init failed: $ok")
            }
            webView = wv
            loaded = true
            xlog("yt_solver: WebView V8 runtime ready")
            wv
        }
    }

    private suspend fun evalSolve(
        wv: WebView,
        playerKey: String,
        playerCode: String?,
        reqs: List<Pair<String, List<String>>>,
    ): JsonObject {
        val reqJson = buildJsonObject {
            put("player_key", playerKey)
            if (playerCode != null) put("player", playerCode)
            putJsonArray("requests") {
                for ((kind, vals) in reqs) {
                    add(
                        buildJsonObject {
                            put("type", kind)
                            putJsonArray("challenges") {
                                for (v in vals) add(v)
                            }
                        },
                    )
                }
            }
        }.toString()
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

        val raw = withContext(Dispatchers.Main) {
            evalJsOnMain(wv, "globalThis.__xmusicSolve($reqJson)")
        }
        val unwrapped = runCatching { json.decodeFromString<String>(raw) }.getOrDefault(raw)
        return (runCatching { json.parseToJsonElement(unwrapped) as? JsonObject }.getOrNull())
            ?: error("unexpected JS solver reply: ${unwrapped.take(200)}")
    }

    private suspend fun discard() = withContext(Dispatchers.Main) {
        val wv = webView
        webView = null
        loaded = false
        wv?.destroy()
    }

    private suspend fun evalJsOnMain(wv: WebView, script: String): String {
        val res = CompletableDeferred<String>()
        wv.evaluateJavascript(script) { value ->
            res.complete(value ?: "null")
        }
        return res.await()
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private companion object {
        const val BASE_URL = "https://localhost/"
        const val SOLVE_TIMEOUT_MS = 18_000L
        val HELPER_JS = """
            (() => {
              const players = new Map();
              globalThis.__xmusicSolve = function(req) {
                try {
                  const key = req.player_key || "";
                  const pre = key ? players.get(key) : undefined;
                  if (pre) {
                    players.delete(key);
                    players.set(key, pre);
                    const out = globalThis.jsc({ type: "preprocessed", preprocessed_player: pre, requests: req.requests });
                    return JSON.stringify(out);
                  }
                  if (!req.player) {
                    return JSON.stringify({ type: "error", error: "player_required" });
                  }
                  const out = globalThis.jsc({
                    type: "player",
                    player: req.player,
                    requests: req.requests,
                    output_preprocessed: Boolean(key),
                  });
                  if (out && out.type === "result" && key && out.preprocessed_player) {
                    if (players.size >= 4) players.delete(players.keys().next().value);
                    players.set(key, out.preprocessed_player);
                  }
                  if (out && "preprocessed_player" in out) delete out.preprocessed_player;
                  return JSON.stringify(out);
                } catch (e) {
                  return JSON.stringify({ type: "error", error: e && e.stack ? String(e.stack) : String(e) });
                }
              };
              return "ok";
            })()
        """.trimIndent()
    }
}
