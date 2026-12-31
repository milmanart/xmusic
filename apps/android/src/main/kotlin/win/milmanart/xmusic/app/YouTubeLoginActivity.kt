package win.milmanart.xmusic.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog

/** The lowercased host of an absolute URL, or "" when it has none (a malformed or opaque one is never allowed). */
internal fun urlHost(url: String): String =
    runCatching { java.net.URI(url).host }.getOrNull()?.lowercase().orEmpty()

/**
 * Only Google's own sign-in pages: `https`, host exactly google.com / youtube.com or a subdomain of either.
 * The OAuth redirect (a loopback address) is handled separately, before this check.
 */
internal fun isAllowedLoginHost(url: String): Boolean {
    val scheme = runCatching { java.net.URI(url).scheme }.getOrNull() ?: return false
    if (!scheme.equals("https", ignoreCase = true)) return false
    val host = urlHost(url)
    return host == "google.com" || host == "youtube.com" ||
        host.endsWith(".google.com") || host.endsWith(".youtube.com")
}

internal fun constantTimeStringEquals(a: String, b: String): Boolean = runCatching {
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}.getOrDefault(false)

private fun idTokenSegmentJson(segment: String): JsonObject? {
    if (segment.isEmpty() || segment.length > 16 * 1024) return null
    val json = runCatching { String(java.util.Base64.getUrlDecoder().decode(segment), Charsets.UTF_8) }
        .getOrNull() ?: return null
    return runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull()
}

/** The `nonce` claim of an OpenID id_token, or null when the token is malformed or has none. */
internal fun idTokenNonce(idToken: String): String? {
    val payload = idToken.split('.').getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
    val json = runCatching { String(java.util.Base64.getUrlDecoder().decode(payload), Charsets.UTF_8) }
        .getOrNull() ?: return null
    return runCatching { Json.parseToJsonElement(json).jsonObject["nonce"]?.jsonPrimitive?.contentOrNull }
        .getOrNull()
}

/**
 * Local structural/claim validation of a Google ID token before handing it to Connect:
 * RS256 header without `crit`, Google issuer, expected audience (+azp), constant-time nonce, bounded exp/iat/nbf,
 * and non-empty subject. Cryptographic signature verification remains authoritative on the Connect broker (Android
 * has no shared desktop JWKS verifier); this closes local claim/nonce/audience confusion and malformed-token paths.
 */
internal fun validateGoogleIdTokenClaims(
    idToken: String,
    expectedAud: String,
    expectedNonce: String,
    nowSeconds: Long = System.currentTimeMillis() / 1000L,
): String? {
    if (idToken.isEmpty() || idToken.length > 16 * 1024 || expectedAud.isBlank() || expectedNonce.isEmpty()) return null
    val parts = idToken.split('.')
    if (parts.size != 3 || parts[2].isEmpty()) return null
    val header = idTokenSegmentJson(parts[0]) ?: return null
    if (header["alg"]?.jsonPrimitive?.contentOrNull != "RS256") return null
    if (header.containsKey("crit")) return null
    val payload = idTokenSegmentJson(parts[1]) ?: return null
    val issuer = (payload["iss"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
    if (issuer != "https://accounts.google.com" && issuer != "accounts.google.com") return null
    when (val aud = payload["aud"]) {
        is JsonPrimitive -> {
            if (!aud.isString || aud.content != expectedAud) return null
        }
        is JsonArray -> {
            if (aud.isEmpty()) return null
            val audiences = aud.map { entry ->
                (entry as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }
                    ?: return null
            }
            if (expectedAud !in audiences) return null
            if (audiences.size > 1 && (payload["azp"] as? JsonPrimitive)?.contentOrNull == null) return null
        }
        else -> return null
    }
    (payload["azp"] as? JsonPrimitive)?.let { azp ->
        if (!azp.isString || azp.contentOrNull != expectedAud) return null
    }
    val nonce = (payload["nonce"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
    if (!constantTimeStringEquals(nonce, expectedNonce)) return null
    val sub = (payload["sub"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    if (sub.isNullOrBlank()) return null
    val exp = (payload["exp"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
    if (exp < nowSeconds - 60L) return null
    // OIDC Core 1.0 §2 requires iat; reject missing/non-numeric/future values.
    val iat = (payload["iat"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
    if (iat > nowSeconds + 60L) return null
    if (payload.containsKey("nbf")) {
        val nbf = (payload["nbf"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
        if (nbf > nowSeconds + 60L) return null
    }
    return sub
}

/**
 * Unified single-step Google + YouTube Music sign-in on Android (mirrors the PC flow):
 * 1) Sign in to Google -> YouTube Music once to capture YouTube Music session cookies for Home/Library.
 * 2) Immediately reuse that Google browser session for OpenID `id_token` (using `prompt=none`, falling
 *    back to interactive 1-tap confirmation if needed) so Connect links the matching account in the background.
 */
class YouTubeLoginActivity : ComponentActivity() {
    private var webView: WebView? = null
    private var titleView: TextView? = null
    private var ytSaved = false
    private var oauthPhase = false
    private var retriedInteractive = false
    private var done = false

    @Volatile private var oauthNonce: String = ""
    private val oauthState = UUID.randomUUID().toString().replace("-", "")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111113"))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(32, 24, 24, 24)
        }
        val title = TextView(this).apply {
            text = tr("Вход через Google", "Sign in with Google")
            setTextColor(Color.WHITE)
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = title
        val closeBtn = Button(this).apply {
            text = tr("Закрыть", "Close")
            setOnClickListener { finish() }
        }
        bar.addView(title)
        bar.addView(closeBtn)

        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            isFocusable = true
            isFocusableInTouchMode = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // The login page never needs the file system or content:// providers.
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.userAgentString = CHROME_MOBILE_UA
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString().orEmpty()
                    if (oauthPhase && u.startsWith(REDIRECT_URI)) {
                        handleOAuthRedirect(u)
                        return true
                    }
                    if (request?.isForMainFrame == true && !isAllowedLoginHost(u)) {
                        xlog("yt-login: blocked navigation to ${urlHost(u)}")
                        return true
                    }
                    checkYouTubeCookies(u)
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    val u = url.orEmpty()
                    if (oauthPhase && u.startsWith(REDIRECT_URI)) {
                        view?.stopLoading()
                        handleOAuthRedirect(u)
                        return
                    }
                    // about:blank is WebView's own empty page (no host, nothing loaded from anywhere).
                    if (u != "about:blank" && !isAllowedLoginHost(u)) {
                        xlog("yt-login: blocked navigation to ${urlHost(u)}")
                        view?.stopLoading()
                        return
                    }
                    super.onPageStarted(view, url, favicon)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val u = url.orEmpty()
                    if (oauthPhase && u.startsWith(REDIRECT_URI)) {
                        handleOAuthRedirect(u)
                    } else {
                        checkYouTubeCookies(u)
                    }
                }
            }
            loadUrl(LOGIN_URL)
        }
        webView = wv
        root.addView(bar)
        root.addView(wv)
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val cur = webView
                if (cur != null && cur.canGoBack()) cur.goBack() else finish()
            }
        })
    }

    private fun checkYouTubeCookies(url: String) {
        if (ytSaved || done) return
        val host = urlHost(url)
        if (host != "youtube.com" && !host.endsWith(".youtube.com")) return
        val cm = CookieManager.getInstance()
        val merged = LinkedHashMap<String, String>()
        for (domain in listOf("https://youtube.com", "https://.youtube.com", "https://music.youtube.com")) {
            val raw = cm.getCookie(domain) ?: continue
            for (part in raw.split(';')) {
                val eq = part.indexOf('=')
                if (eq > 0) merged[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
        }
        if ("__Secure-3PAPISID" in merged || "SAPISID" in merged) {
            ytSaved = true
            cm.flush()
            val header = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
            xlog("yt: captured web session cookies (${merged.size})")
            val app = application as XMusicApp
            if (!app.saveYouTubeCookie(header)) {
                done = true
                xlog("yt: could not persist web session cookies")
                finish()
                return
            }
            if (app.connect.ui.value.linked) {
                done = true
                finish()
                return
            }
            oauthPhase = true
            CoroutineScope(Dispatchers.IO + crashLogger("yt-challenge")).launch {
                val ch = app.connect.requestAuthChallenge("sign_in").getOrNull()?.ifBlank { null }
                runOnUiThread {
                    if (isFinishing || isDestroyed || done) return@runOnUiThread
                    if (ch == null) {
                        done = true
                        xlog("connect: unified oauth skipped (no challenge)")
                        finish()
                        return@runOnUiThread
                    }
                    oauthNonce = ch
                    titleView?.text = tr("Подключаю аккаунт…", "Linking your account…")
                    webView?.loadUrl(oauthUrl(promptNone = true))
                }
            }
        }
    }

    private fun oauthUrl(promptNone: Boolean): String {
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
        val base = "https://accounts.google.com/o/oauth2/v2/auth" +
            "?client_id=${enc(WEB_CLIENT_ID)}" +
            "&redirect_uri=${enc(REDIRECT_URI)}" +
            "&response_type=id_token" +
            "&scope=${enc("openid email profile")}" +
            "&nonce=${enc(oauthNonce)}" +
            "&state=${enc(oauthState)}"
        return if (promptNone) "$base&prompt=none" else base
    }

    private fun handleOAuthRedirect(url: String) {
        if (done) return
        val frag = url.substringAfter('#', "")
        val params = LinkedHashMap<String, String>()
        if (frag.isNotEmpty()) {
            val parsed = runCatching {
                for (pair in frag.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq > 0) {
                        val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                        val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                        params[k] = v
                    }
                }
            }.isSuccess
            if (!parsed) {
                xlog("connect: unified oauth skipped (malformed_redirect)")
                done = true
                finish()
                return
            }
        }
        val idTok = params["id_token"]
        val st = params["state"]
        val err = params["error"]
        if (!idTok.isNullOrBlank() && constantTimeStringEquals(st.orEmpty(), oauthState)) {
            // Claims (issuer/audience/nonce/expiry) are checked locally and the signature on the Connect broker.
            if (validateGoogleIdTokenClaims(idTok, WEB_CLIENT_ID, oauthNonce) == null) {
                done = true
                xlog("connect: unified oauth skipped (claims)")
                finish()
                return
            }
            done = true
            val app = application as XMusicApp
            CoroutineScope(Dispatchers.IO + crashLogger("yt-login")).launch {
                val r = runCatching { app.connect.signInGoogle(idTok, oauthNonce) }.getOrElse { Result.failure(it) }
                val resultClass = if (r.isSuccess) "ok" else r.exceptionOrNull()?.let { it::class.simpleName } ?: "error"
                xlog("connect: unified google sign-in $resultClass")
                runOnUiThread { finish() }
            }
            return
        }
        if (err in setOf("interaction_required", "consent_required", "login_required") && !retriedInteractive) {
            retriedInteractive = true
            runOnUiThread {
                titleView?.text = tr("Подтвердите аккаунт", "Confirm your account")
                webView?.loadUrl(oauthUrl(promptNone = false))
            }
            return
        }
        val safeError = when (err) {
            "access_denied", "interaction_required", "consent_required", "login_required", "invalid_request" -> err
            else -> "error"
        }
        xlog("connect: unified oauth skipped ($safeError)")
        done = true
        finish()
    }

    override fun onDestroy() {
        webView?.let { wv ->
            runCatching { wv.clearCache(true) }
            runCatching { wv.clearHistory() }
            runCatching { wv.clearFormData() }
            runCatching { wv.destroy() }
        }
        val app = application as? XMusicApp
        if (app != null) {
            app.cleanupWebViewCookies()
        } else {
            WebViewCleanup.clearAllCookies(AndroidCookieCleanupTarget { CookieManager.getInstance() })
        }
        webView = null
        super.onDestroy()
    }

    companion object {
        private const val LOGIN_URL =
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F"
        private const val WEB_CLIENT_ID =
            "305808898597-vogmsg7b0vagcohsrtk1nk3kbepu4ugj.apps.googleusercontent.com"
        private const val REDIRECT_URI = "http://127.0.0.1:53682/"
        private const val CHROME_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
