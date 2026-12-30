package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.diagnostics.DiagCode
import win.milmanart.xmusic.diagnostics.DiagSeverity
import win.milmanart.xmusic.diagnostics.StructuredLog
import win.milmanart.xmusic.personalization.AnalyticsSnapshot
import win.milmanart.xmusic.tr
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Synthetic-marker regression suite for the owner's confidential-data audit: unique markers representing an ID token,
 * access token, YouTube cookies, OAuth client secret, account email/name and QR transfer key must never appear in
 * logs, diagnostics, plaintext prefs, backup/export or user-facing error strings.
 */
class GoogleSecretLeakRegressionTest {
    private val idTokenMarker = "SYNTH_ID_TOKEN_MARKER_9f3a1"
    private val accessTokenMarker = "SYNTH_ACCESS_TOKEN_MARKER_72bc"
    private val cookieMarker = "SYNTH_COOKIE_MARKER_41de"
    private val clientSecretMarker = "SYNTH_CLIENT_SECRET_MARKER_0a9c"
    private val emailMarker = "SYNTH_EMAIL_MARKER_55aa@example.test"
    private val nameMarker = "SYNTH_NAME_MARKER_7b31"
    private val qrKeyMarker = "SYNTH_QR_KEY_MARKER_c0ffee"

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-leak-regression-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private class FakeInnerTube : InnerTube(HttpClient()) {
        var cookieHeader: String? = null
        override fun setCookie(raw: String?) { cookieHeader = raw }
        override suspend fun accountInfo(): YouTubeAccountInfo? =
            if (cookieHeader == null) null else YouTubeAccountInfo("Test User", "user@example.test", "@test", null)

        override suspend fun probePremium(probeVideoId: String): Boolean = true
    }

    private class FakeProtector : SecretProtector {
        override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
            val key = MessageDigest.getInstance("SHA-256").digest(entropy)
            val out = ByteArray(plain.size + 8)
            "XMSECRET".toByteArray(Charsets.US_ASCII).copyInto(out)
            for (i in plain.indices) out[8 + i] = (plain[i].toInt() xor key[i % key.size].toInt()).toByte()
            return out
        }

        override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
            require(blob.size >= 8 && blob.copyOfRange(0, 8).contentEquals("XMSECRET".toByteArray(Charsets.US_ASCII)))
            val key = MessageDigest.getInstance("SHA-256").digest(entropy)
            val out = ByteArray(blob.size - 8)
            for (i in out.indices) out[i] = (blob[8 + i].toInt() xor key[i % key.size].toInt()).toByte()
            return out
        }
    }

    private suspend fun captureStderr(block: suspend () -> Unit): String {
        val err = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(err, true, "UTF-8"))
        try {
            block()
        } finally {
            System.setErr(original)
        }
        return err.toString("UTF-8")
    }

    private fun b64Url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun parseQuery(url: String): Map<String, String> {
        val raw = runCatching { URI(url).rawQuery }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val k = URLDecoder.decode(if (eq < 0) part else part.substring(0, eq), "UTF-8")
            val v = if (eq < 0) "" else URLDecoder.decode(part.substring(eq + 1), "UTF-8")
            out[k] = v
        }
        return out
    }

    private fun formEncode(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    private fun postForm(url: String, body: String): Pair<Int, String> {
        val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5_000
            readTimeout = 5_000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return status to text
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun accountSecretsNeverLeakIntoLogsPrefsErrorsOrPlaintextStorage() = runBlocking {
        val dir = tempDir()
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val prefsFile = dir.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            // Legacy plaintext profile identity must be purged by ConnectClient init and stay out of prefs.
            prefs.put("connect.profile.email", emailMarker)
            prefs.put("connect.profile.name", nameMarker)
            val connect = ConnectClient(
                http = HttpClient(),
                secrets = InMemorySecretStore().apply { put("""{"device_token":"$accessTokenMarker","account_id":"a1","device_id":"me"}""") },
                prefs = prefs,
                device = { DeviceInfo("pc", "windows", "model", "1.0") },
                urlProvider = { "ws://127.0.0.1:9/never-connected" },
                userAgent = "xMusic/test",
            )
            try {
                assertNull(prefs.get("connect.profile.email"), "legacy plaintext email must be purged")
                assertNull(prefs.get("connect.profile.name"), "legacy plaintext name must be purged")
                val prefsText = Files.readString(prefsFile)
                assertFalse(emailMarker in prefsText)
                assertFalse(nameMarker in prefsText)
                assertFalse(accessTokenMarker in prefsText)
            } finally {
                connect.close()
            }

            val cookieStore = DpapiSecretStore(
                file = dir.resolve("secrets").resolve("youtube.v1.dpapi"),
                purpose = "youtube",
                protector = FakeProtector(),
            )
            val yt = FakeInnerTube()
            val store = object : DesktopSecretStore {
                var delegate: DesktopSecretStore = cookieStore
                var failClear = false
                override val isPersistent: Boolean = true
                override fun get(): String? = delegate.get()
                override fun put(json: String) { delegate.put(json) }
                override fun clear() {
                    if (failClear) throw IllegalStateException("simulated clear failure")
                    delegate.clear()
                }
                override fun close() = delegate.close()
            }
            val auth = DesktopYouTubeAuth(yt, store, solver, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), prefs = prefs)
            val cookie = "SAPISID=$cookieMarker; __Secure-3PAPISID=$cookieMarker"
            val stderr = captureStderr {
                val applied = auth.applyCookies(cookie)
                assertTrue(applied.isSuccess)
                assertNull(applied.exceptionOrNull())
                // Secret blob on disk must not contain the cookie marker in plaintext.
                val rawSecret = Files.readAllBytes(dir.resolve("secrets").resolve("youtube.v1.dpapi"))
                assertFalse(String(rawSecret, Charsets.ISO_8859_1).contains(cookieMarker))

                store.failClear = true
                val signedOut = auth.signOutAll()
                assertTrue(signedOut.isFailure)
                val errorText = signedOut.exceptionOrNull()?.message.orEmpty()
                assertFalse(cookieMarker in errorText, "logout error must be localized and marker-free: $errorText")
                assertFalse(cookieMarker in auth.notice.value.orEmpty())
                assertNull(auth.currentCookieHeader())
                val prefsSnapshot = prefs.snapshot().toString()
                assertFalse(cookieMarker in prefsSnapshot)
                val prefsDisk = if (Files.exists(prefsFile)) Files.readString(prefsFile) else ""
                assertFalse(cookieMarker in prefsDisk)
            }
            assertFalse(cookieMarker in stderr)
            assertFalse(idTokenMarker in stderr)
            assertFalse(accessTokenMarker in stderr)
            assertFalse(emailMarker in stderr)
            assertFalse(clientSecretMarker in stderr)

            // A failed Google OAuth verification must exercise the real loopback callback and JWKS-fetch failure path.
            val freePort = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val fetchCalls = AtomicInteger()
            val fetchFailure = buildString {
                append("JWKS failure markers: ")
                append(listOf(idTokenMarker, accessTokenMarker, cookieMarker, clientSecretMarker, emailMarker, nameMarker, qrKeyMarker).joinToString(" "))
            }
            val callbackStatus = AtomicInteger(0)
            val callbackBody = AtomicReference("")
            val oauthErrorText = tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")
            val oauthStderr = captureStderr {
                val failingAuth = DesktopGoogleAuth(
                    GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(freePort)),
                    jwksFetcher = GoogleJwksFetcher {
                        fetchCalls.incrementAndGet()
                        throw IllegalStateException(fetchFailure)
                    },
                )
                val nowSeconds = System.currentTimeMillis() / 1000L
                val jwt = b64Url("""{"alg":"RS256","typ":"JWT","kid":"leak-test-kid"}""") + "." +
                    b64Url(
                        """{"iss":"https://accounts.google.com","aud":"web-client","nonce":"nonce-marker","sub":"$idTokenMarker","email":"$emailMarker","exp":${nowSeconds + 3600},"iat":$nowSeconds}""",
                    ) + "." + b64Url("signature-marker")
                val oauthResult = failingAuth.signIn(
                    nonce = "nonce-marker",
                    timeoutMs = 10_000,
                    openBrowser = { url ->
                        val query = parseQuery(url)
                        val redirect = query.getValue("redirect_uri")
                        val (status, body) = postForm(
                            redirect.trimEnd('/') + "/done",
                            formEncode(mapOf("id_token" to jwt, "state" to query.getValue("state"))),
                        )
                        callbackStatus.set(status)
                        callbackBody.set(body)
                        true
                    },
                )
                assertTrue(oauthResult.isFailure, "JWKS failure must fail sign-in")
                val oauthError = oauthResult.exceptionOrNull()?.message.orEmpty()
                assertEquals(oauthErrorText, oauthError, "localized sanitized error expected")
                for (marker in listOf(idTokenMarker, accessTokenMarker, clientSecretMarker, emailMarker, nameMarker, qrKeyMarker)) {
                    assertFalse(marker in oauthError, "returned OAuth error leaked marker $marker")
                }
            }
            assertTrue(fetchCalls.get() >= 1, "injected JWKS fetcher must be invoked by ID-token verification")
            assertEquals(200, callbackStatus.get(), "loopback callback must respond with the sanitized failure text")
            val body = callbackBody.get()
            assertTrue(body.contains(oauthErrorText), "callback response should show the localized error")
            assertTrue(body.isNotEmpty())
            for (marker in listOf(idTokenMarker, accessTokenMarker, cookieMarker, clientSecretMarker, emailMarker, nameMarker, qrKeyMarker)) {
                assertFalse(marker in body, "callback response leaked marker $marker")
                assertFalse(marker in oauthStderr, "captured stderr leaked marker $marker")
            }
        } finally {
            solver.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun diagnosticsAndEncryptedBackupExcludeGoogleSecretMarkers() = runBlocking {
        val dir = tempDir()
        try {
            // Diagnostics redaction removes token/cookie/email/URL query/QR-key marker classes from stored reports.
            val rawDiagnostic = "id_token=$idTokenMarker SAPISID=$cookieMarker email=$emailMarker " +
                "qr_key=$qrKeyMarker https://accounts.google.com/?access_token=$accessTokenMarker"
            val diagnosticsExtra = "client_secret=$clientSecretMarker refresh_token=$accessTokenMarker " +
                "qr_key=$qrKeyMarker email=$emailMarker"
            val diagnosticsInputs = rawDiagnostic + " " + diagnosticsExtra
            for (marker in listOf(idTokenMarker, accessTokenMarker, cookieMarker, emailMarker, clientSecretMarker, qrKeyMarker)) {
                assertTrue(marker in diagnosticsInputs, "diagnostic input must actually contain marker $marker")
            }
            StructuredLog.record(
                code = DiagCode.CONNECT_FLAP,
                severity = DiagSeverity.WARN,
                params = mapOf("reason" to rawDiagnostic),
            )
            val report = StructuredLog.buildManualReport(
                version = "test",
                device = "test",
                androidApi = 0,
                extraSection = diagnosticsExtra,
            )
            assertTrue(report.contains("[redacted]"), "redaction must have run over diagnostic inputs")
            for (marker in listOf(idTokenMarker, accessTokenMarker, cookieMarker, emailMarker, clientSecretMarker, qrKeyMarker)) {
                assertFalse(marker in report, "diagnostics report leaked marker $marker")
            }

            // Export backup is scoped to analytics tables; secret stores and prefs must not appear in it.
            val prefsFile = dir.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            prefs.put("connect.name", nameMarker)
            assertTrue(nameMarker in Files.readString(prefsFile), "prefs input marker must actually be present")
            val secretFile = dir.resolve("secrets").resolve("youtube.v1.dpapi")
            val secretStore = DpapiSecretStore(secretFile, purpose = "youtube", protector = FakeProtector())
            secretStore.put("SAPISID=$cookieMarker; __Secure-3PAPISID=$cookieMarker; qr_key=$qrKeyMarker")
            assertTrue(assertNotNull(secretStore.get()).contains(cookieMarker), "secret input marker must be present")
            assertTrue(assertNotNull(secretStore.get()).contains(qrKeyMarker), "QR key input marker must be present")
            val connectFile = dir.resolve("secrets").resolve("connect-0123456789abcdef0123456789abcdef.v1.dpapi")
            val connectStore = DpapiSecretStore(connectFile, purpose = "connect/0123456789abcdef0123456789abcdef", protector = FakeProtector())
            connectStore.put("""{"device_token":"$accessTokenMarker","google_sub":"$idTokenMarker","email":"$emailMarker"}""")

            val service = DesktopPersonalizationService(dir, prefs) { null }
            try {
                service.start()
                service.flushTelemetry(1_000L)
                val password = "leak-test-pw".toCharArray()
                val blob = service.exportBackup(password).getOrThrow()
                assertFalse(String(blob, Charsets.ISO_8859_1).contains(cookieMarker))
                assertFalse(String(blob, Charsets.ISO_8859_1).contains(accessTokenMarker))
                val snapshot = DesktopBackupCrypto.decrypt(blob, password)
                val json = Json.encodeToString(AnalyticsSnapshot.serializer(), snapshot)
                for (marker in listOf(idTokenMarker, accessTokenMarker, cookieMarker, clientSecretMarker, emailMarker, nameMarker, qrKeyMarker)) {
                    assertFalse(marker in json, "backup snapshot leaked marker $marker")
                    assertFalse(marker in String(blob, Charsets.ISO_8859_1), "raw backup leaked marker $marker")
                }
                assertNotNull(snapshot)
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(dir)
        }
        Unit
    }
}
