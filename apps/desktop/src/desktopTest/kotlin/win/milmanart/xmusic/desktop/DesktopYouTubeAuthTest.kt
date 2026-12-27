package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.tr
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopYouTubeAuthTest {
    private class FakeInnerTube : InnerTube(HttpClient()) {
        var cookieHeader: String? = null
        var setCookieCalls = 0
        var info: YouTubeAccountInfo? =
            YouTubeAccountInfo("Test User", "user@example.com", "@testuser", "https://example.com/avatar.jpg")
        var premium = true
        var probeCalls = 0

        override fun setCookie(raw: String?) {
            cookieHeader = raw
            setCookieCalls++
        }

        override suspend fun accountInfo(): YouTubeAccountInfo? = if (cookieHeader == null) null else info

        override suspend fun probePremium(probeVideoId: String): Boolean {
            probeCalls++
            return premium
        }
    }

    /** Deterministic fake protector for a real [DpapiSecretStore] file without touching OS key material. */
    private class FakeProtector : SecretProtector {
        private val magic = "XMFAKE1".toByteArray(Charsets.US_ASCII)

        override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
            val key = java.security.MessageDigest.getInstance("SHA-256").digest(entropy)
            val out = ByteArray(magic.size + plain.size)
            magic.copyInto(out)
            for (i in plain.indices) {
                out[magic.size + i] = (plain[i].toInt() xor key[i % key.size].toInt()).toByte()
            }
            return out
        }

        override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
            require(blob.size >= magic.size && blob.copyOfRange(0, magic.size).contentEquals(magic)) { "bad blob" }
            val key = java.security.MessageDigest.getInstance("SHA-256").digest(entropy)
            val out = ByteArray(blob.size - magic.size)
            for (i in out.indices) {
                out[i] = (blob[magic.size + i].toInt() xor key[i % key.size].toInt()).toByte()
            }
            return out
        }
    }

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    @Test
    fun applyCookiesValidatesPersistsAndRestoresViaDpapiOrMemoryStore() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tempDir = Files.createTempDirectory("xmusic-ytauth-test-")
        val fakeDeno = tempDir.resolve("deno.exe").also { Files.writeString(it, "fake") }
        val availableSolver = DesktopJsSolver(denoPath = fakeDeno.toString())
        val unavailableSolver = DesktopJsSolver(denoPath = null)
        try {
            // ---- memory store ----
            val memStore = InMemorySecretStore()
            val yt1 = FakeInnerTube()
            val auth1 = DesktopYouTubeAuth(yt1, memStore, availableSolver, scope)

            // Missing SAPISID is rejected without touching the store or InnerTube.
            assertTrue(auth1.applyCookies("PREF=abc; VISITOR_INFO1_LIVE=xyz").isFailure)
            assertNull(memStore.get())
            assertNull(yt1.cookieHeader)
            // Oversized cookie header is rejected.
            assertTrue(auth1.applyCookies("SAPISID=abc; huge=" + "a".repeat(40 * 1024)).isFailure)
            assertNull(memStore.get())

            // Valid cookies are sanitized, persisted and verified through accountInfo().
            val applied = auth1.applyCookies("SAPISID=abc123;\r\n __Secure-3PAPISID=def456; \tPREF=f1=50000000")
            assertTrue(applied.isSuccess, "applyCookies failed: ${applied.exceptionOrNull()?.message}")
            assertEquals("Test User", applied.getOrNull()?.name)
            val saved = assertNotNull(memStore.get())
            assertFalse('\r' in saved || '\n' in saved || '\t' in saved, "control characters must be removed")
            assertTrue("SAPISID=abc123" in saved && "__Secure-3PAPISID=def456" in saved)
            assertEquals(saved, yt1.cookieHeader)
            val st1 = auth1.state.value
            assertTrue(st1.signedIn)
            assertEquals("Test User", st1.account?.name)
            assertEquals("user@example.com", st1.account?.email)
            assertTrue(st1.premium)
            assertFalse(st1.loading)
            assertFalse(st1.sessionExpiredNotice)
            assertEquals(tr("YouTube Music синхронизирован", "YouTube Music synced"), auth1.notice.value)

            // Verification refusal rolls back both the secret store and InnerTube cookies.
            val rejectYt = FakeInnerTube().apply { info = null }
            val rejectStore = InMemorySecretStore()
            val rejectAuth = DesktopYouTubeAuth(rejectYt, rejectStore, availableSolver, scope)
            assertTrue(rejectAuth.applyCookies("SAPISID=abc; __Secure-3PAPISID=def").isFailure)
            assertNull(rejectStore.get())
            assertNull(rejectYt.cookieHeader)
            assertFalse(rejectAuth.state.value.signedIn)

            // A fresh instance restores cookies from the store and refreshes account + Premium.
            val yt2 = FakeInnerTube().apply { premium = false }
            val auth2 = DesktopYouTubeAuth(yt2, memStore, availableSolver, scope)
            auth2.restoreOnStart()
            assertTrue(auth2.state.value.signedIn)
            assertEquals(saved, yt2.cookieHeader)
            assertEquals("Test User", auth2.state.value.account?.name)
            assertFalse(auth2.state.value.premium)
            assertFalse(auth2.state.value.loading)

            // RAM-only store is honest: not Ready, and missing Deno reports RUNTIME_MISSING.
            val memCap = assertIs<FeatureState.Degraded>(auth1.capabilityState())
            assertEquals(ReasonCode.PLATFORM_UNSUPPORTED, memCap.reasonCode)
            val noDenoAuth = DesktopYouTubeAuth(FakeInnerTube(), memStore, unavailableSolver, scope)
            val noDenoCap = assertIs<FeatureState.Degraded>(noDenoAuth.capabilityState())
            assertEquals(ReasonCode.RUNTIME_MISSING, noDenoCap.reasonCode)

            // ---- DPAPI-format file store (with deterministic protector) ----
            val file = tempDir.resolve("secrets").resolve("youtube.v1.dpapi")
            val protector = FakeProtector()
            val dpapiStore = DpapiSecretStore(file, purpose = "youtube", protector = protector)
            assertTrue(dpapiStore.isPersistent)
            val yt3 = FakeInnerTube()
            val auth3 = DesktopYouTubeAuth(yt3, dpapiStore, availableSolver, scope)
            assertTrue(auth3.applyCookies("__Secure-3PAPISID=dpapi-val; SAPISID=dpapi-sid").isSuccess)
            assertTrue(Files.isRegularFile(file))
            assertFalse("dpapi-val" in String(Files.readAllBytes(file), Charsets.ISO_8859_1), "secret must be encrypted at rest")
            val ready = assertIs<FeatureState.Ready>(auth3.capabilityState())
            assertEquals("youtube-auth", ready.detail)

            // Restore through a new store instance on the same encrypted file.
            val yt4 = FakeInnerTube()
            val auth4 = DesktopYouTubeAuth(
                yt4,
                DpapiSecretStore(file, purpose = "youtube", protector = protector),
                availableSolver,
                scope,
            )
            auth4.restoreOnStart()
            assertTrue(auth4.state.value.signedIn)
            assertTrue("dpapi-val" in (yt4.cookieHeader ?: ""))
            assertEquals("Test User", auth4.state.value.account?.name)
            assertTrue(auth4.state.value.premium)
        } finally {
            availableSolver.close()
            unavailableSolver.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun unauthorizedCallbackClearsSessionAndRaisesNotice() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = InMemorySecretStore()
        val yt = FakeInnerTube()
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val auth = DesktopYouTubeAuth(yt, store, solver, scope)
            val hook = assertNotNull(yt.onUnauthorized, "DesktopYouTubeAuth must install the InnerTube 401 hook")
            assertTrue(auth.applyCookies("SAPISID=sid; __Secure-3PAPISID=psid").isSuccess)
            assertTrue(auth.state.value.signedIn)
            assertNotNull(store.get())

            val notices = mutableListOf<String>()
            auth.onNotice = { notices += it }
            hook.invoke()

            val st = auth.state.value
            assertFalse(st.signedIn)
            assertNull(st.account)
            assertFalse(st.premium)
            assertTrue(st.sessionExpiredNotice)
            assertNull(store.get(), "expired YouTube session must clear the YouTube secret")
            assertNull(yt.cookieHeader, "expired YouTube session must clear InnerTube cookies")

            val expiredMessage =
                tr("Сессия YouTube Music истекла — войдите снова", "YouTube Music session expired — sign in again")
            assertEquals(expiredMessage, auth.notice.value)
            assertTrue(notices.contains(expiredMessage))

            // Explicit sign-out resets the notice.
            auth.signOut()
            assertFalse(auth.state.value.sessionExpiredNotice)
            assertNull(auth.notice.value)

            // Full sign-out clears the YouTube session as well (Connect is null here).
            assertTrue(auth.applyCookies("SAPISID=sid2; __Secure-3PAPISID=psid2").isSuccess)
            auth.signOutAll()
            assertNull(store.get())
            assertNull(yt.cookieHeader)
            assertEquals(YouTubeAuthState(), auth.state.value)
        } finally {
            solver.close()
        }
    }
}
