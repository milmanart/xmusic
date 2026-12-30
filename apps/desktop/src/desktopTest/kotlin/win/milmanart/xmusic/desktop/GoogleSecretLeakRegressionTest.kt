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
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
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

            // A failed Google OAuth attempt with sensitive response text must return only a localized error.
            val freePort = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val failingAuth = DesktopGoogleAuth(
                GoogleOAuthConfig(webClientId = "web-client", desktopClientId = null, ports = listOf(freePort)),
                jwksFetcher = GoogleJwksFetcher { error("JWKS with marker $clientSecretMarker $accessTokenMarker") },
            )
            val oauthResult = failingAuth.signIn(
                nonce = "nonce-marker",
                timeoutMs = 1_000,
                openBrowser = { false },
            )
            assertTrue(oauthResult.isFailure)
            val oauthError = oauthResult.exceptionOrNull()?.message.orEmpty()
            assertFalse(idTokenMarker in oauthError)
            assertFalse(accessTokenMarker in oauthError)
            assertFalse(clientSecretMarker in oauthError)
            assertFalse(emailMarker in oauthError)
        } finally {
            solver.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun diagnosticsAndEncryptedBackupExcludeGoogleSecretMarkers() = runBlocking {
        val dir = tempDir()
        try {
            // Diagnostics redaction removes token/cookie/email/URL query marker classes from stored reports.
            val rawDiagnostic = "id_token=$idTokenMarker SAPISID=$cookieMarker email=$emailMarker " +
                "https://accounts.google.com/?access_token=$accessTokenMarker"
            StructuredLog.record(
                code = DiagCode.CONNECT_FLAP,
                severity = DiagSeverity.WARN,
                params = mapOf("reason" to rawDiagnostic),
            )
            val report = StructuredLog.buildManualReport(
                version = "test",
                device = "test",
                androidApi = 0,
                extraSection = "client_secret=$clientSecretMarker refresh_token=$accessTokenMarker",
            )
            for (marker in listOf(idTokenMarker, accessTokenMarker, cookieMarker, emailMarker, clientSecretMarker)) {
                assertFalse(marker in report, "diagnostics report leaked marker $marker")
            }

            // Export backup is scoped to analytics tables; secret stores and prefs must not appear in it.
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            prefs.put("connect.name", nameMarker)
            val secretFile = dir.resolve("secrets").resolve("youtube.v1.dpapi")
            val secretStore = DpapiSecretStore(secretFile, purpose = "youtube", protector = FakeProtector())
            secretStore.put("SAPISID=$cookieMarker; __Secure-3PAPISID=$cookieMarker")
            val connectFile = dir.resolve("secrets").resolve("connect-0123456789abcdef0123456789abcdef.v1.dpapi")
            val connectStore = DpapiSecretStore(connectFile, purpose = "connect/0123456789abcdef0123456789abcdef", protector = FakeProtector())
            connectStore.put("""{"device_token":"$accessTokenMarker","google_sub":"$idTokenMarker"}""")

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
