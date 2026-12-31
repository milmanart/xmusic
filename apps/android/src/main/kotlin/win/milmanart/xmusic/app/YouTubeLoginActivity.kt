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
import androidx.lifecycle.lifecycleScope
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.GoogleIdTokenVerifier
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

/**
 * Unified single-step Google + YouTube Music sign-in on Android (mirrors the PC flow):
 * 1) Sign in to Google -> YouTube Music once to capture YouTube Music session cookies for Home/Library.
 * 2) Immediately reuse that Google browser session for OpenID `id_token` (using `prompt=none`, falling
 *    back to interactive 1-tap confirmation if needed) so Connect links the matching account in the background.
 */
class YouTubeLoginActivity : ComponentActivity() {
    private val idTokenVerifier by lazy {
        GoogleIdTokenVerifier(allowedPresenters = googleAllowedPresenters())
    }
    private var webView: WebView? = null
    private var authJob: Job? = null
    @Volatile private var oauthClient: ConnectClient? = null
    @Volatile private var oauthAuthGeneration: Long? = null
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
            // Never flush WebView login cookies to disk; the captured header is stored only in Keystore and the
            // WebView profile is wiped on logout/destroy/startup.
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
            // Capture the immutable client and sign-out generation before requesting the challenge; both must stay
            // current through browser completion and the terminal auth commit (a recreated client is a mismatch).
            val authClient = app.connect
            val authGeneration = authClient.authorizationGeneration()
            oauthClient = authClient
            oauthAuthGeneration = authGeneration
            authJob?.cancel()
            authJob = lifecycleScope.launch(Dispatchers.IO + crashLogger("yt-challenge")) {
                val ch = authClient.requestAuthChallenge("sign_in").getOrNull()?.ifBlank { null }
                ensureActive()
                if (isFinishing || isDestroyed || done) return@launch
                if (!authClient.isAuthorizationCurrent(authGeneration)) {
                    xlog("connect: unified oauth skipped (signed_out)")
                    withContext(Dispatchers.Main) { if (!isFinishing && !isDestroyed) finish() }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed || done) return@withContext
                    if (ch == null) {
                        done = true
                        xlog("connect: unified oauth skipped (no challenge)")
                        finish()
                        return@withContext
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
            "?client_id=${enc(GOOGLE_WEB_CLIENT_ID)}" +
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
            // Strict RS256/JWKS + claim verification runs off the UI thread and fails closed before Connect.
            done = true
            val expectedNonce = oauthNonce
            val authClient = oauthClient
            val expectedGeneration = oauthAuthGeneration
            if (authClient == null || expectedGeneration == null) {
                done = true
                xlog("connect: unified oauth skipped (stale_client)")
                finish()
                return
            }
            authJob?.cancel()
            authJob = lifecycleScope.launch(Dispatchers.IO + crashLogger("yt-login")) {
                val verified = try {
                    idTokenVerifier.verify(idTok, GOOGLE_WEB_CLIENT_ID, expectedNonce)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
                ensureActive()
                if (isFinishing || isDestroyed) return@launch
                if (!verified) {
                    xlog("connect: unified oauth skipped (token)")
                    withContext(Dispatchers.Main) { if (!isFinishing && !isDestroyed) finish() }
                    return@launch
                }
                if (!authClient.isAuthorizationCurrent(expectedGeneration)) {
                    xlog("connect: unified oauth skipped (signed_out)")
                    withContext(Dispatchers.Main) { if (!isFinishing && !isDestroyed) finish() }
                    return@launch
                }
                val r = try {
                    authClient.signInGoogle(idTok, expectedNonce, expectedAuthGeneration = expectedGeneration)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                ensureActive()
                val resultClass = if (r.isSuccess) "ok" else r.exceptionOrNull()?.let { it::class.simpleName } ?: "error"
                xlog("connect: unified google sign-in $resultClass")
                withContext(Dispatchers.Main) { if (!isFinishing && !isDestroyed) finish() }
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
        done = true
        authJob?.cancel()
        authJob = null
        oauthClient = null
        oauthAuthGeneration = null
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
        private const val REDIRECT_URI = "http://127.0.0.1:53682/"
        private const val CHROME_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
