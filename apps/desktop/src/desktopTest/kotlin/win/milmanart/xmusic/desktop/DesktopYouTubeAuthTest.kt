package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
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
        var accountGate: CompletableDeferred<Unit>? = null
        var probeGate: CompletableDeferred<Unit>? = null
        var probeEntered: CompletableDeferred<Unit>? = null

        override fun setCookie(raw: String?) {
            cookieHeader = raw
            setCookieCalls++
        }

        override suspend fun accountInfo(): YouTubeAccountInfo? {
            accountGate?.await()
            return if (cookieHeader == null) null else info
        }

        override suspend fun probePremium(probeVideoId: String): Boolean {
            probeCalls++
            probeEntered?.complete(Unit)
            probeGate?.await()
            return premium
        }
    }

    private class FailingClearStore(initial: String? = null) : DesktopSecretStore {
        override val isPersistent: Boolean = true
        var stored: String? = initial
        var failClear = true
        override fun get(): String? = stored
        override fun put(json: String) { stored = json }
        override fun clear() {
            if (failClear) throw IllegalStateException("simulated clear failure")
            stored = null
        }
        override fun close() = Unit
    }

    private class MemoryPrefs : Prefs {
        private val values = LinkedHashMap<String, String>()
        @Synchronized override fun get(key: String): String? = values[key]
        @Synchronized override fun put(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private class FailingPrefs : Prefs {
        private val delegate = MemoryPrefs()
        override fun get(key: String): String? = delegate.get(key)
        override fun put(key: String, value: String?) {
            throw IllegalStateException("simulated prefs write failure")
        }
    }

    /** Simulates a prefs backend that silently drops writes; marker persistence verification must catch it. */
    private class DroppingPrefs : Prefs {
        private val delegate = MemoryPrefs()
        override fun get(key: String): String? = delegate.get(key)
        override fun put(key: String, value: String?) {
            // Intentionally ignored.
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
            val signedOut = auth.signOutAll()
            assertTrue(signedOut.isSuccess, "full sign-out without Connect should succeed")
            assertNull(store.get())
            assertNull(yt.cookieHeader)
            assertEquals(YouTubeAuthState(), auth.state.value)
        } finally {
            solver.close()
        }
    }

    @Test
    fun failedNewCookiesKeepsExistingValidSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = InMemorySecretStore()
        val yt = FakeInnerTube()
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val auth = DesktopYouTubeAuth(yt, store, solver, scope)
            val oldCookie = "SAPISID=old-sid; __Secure-3PAPISID=old-psid; PREF=f1=1"
            val oldResult = auth.applyCookies(oldCookie)
            assertTrue(oldResult.isSuccess, "initial apply failed: ${oldResult.exceptionOrNull()?.message}")
            val oldInfo = auth.state.value.account
            val oldCalls = yt.setCookieCalls

            // New cookies while a valid session exists must be refused without touching the old session.
            val replacement = auth.applyCookies("SAPISID=new-sid; __Secure-3PAPISID=new-psid")
            assertTrue(replacement.isFailure, "a second session must not overwrite the active one")
            assertEquals(oldCookie, store.get(), "stored session must remain intact")
            assertEquals(oldCookie, yt.cookieHeader, "InnerTube session must remain intact")
            assertEquals(oldCalls, yt.setCookieCalls, "rejected apply must not mutate InnerTube cookies")
            val state = auth.state.value
            assertTrue(state.signedIn)
            assertEquals(oldInfo, state.account)
            assertTrue(state.premium)
            assertFalse(state.loading)
            assertNull(auth.notice.value?.takeIf { it != tr("YouTube Music синхронизирован", "YouTube Music synced") })

            // Signed-out failure still rolls back cleanly and clears loading.
            val rejectYt = FakeInnerTube().apply { info = null }
            val rejectStore = InMemorySecretStore()
            val rejectAuth = DesktopYouTubeAuth(rejectYt, rejectStore, solver, scope)
            assertTrue(rejectAuth.applyCookies("SAPISID=bad; __Secure-3PAPISID=bad-psid").isFailure)
            assertNull(rejectStore.get())
            assertNull(rejectYt.cookieHeader)
            assertFalse(rejectAuth.state.value.signedIn)
            assertFalse(rejectAuth.state.value.loading)
        } finally {
            solver.close()
        }
    }

    @Test
    fun signOutDuringProbeCannotResurrectSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = InMemorySecretStore()
        val yt = FakeInnerTube().apply { premium = true }
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val auth = DesktopYouTubeAuth(yt, store, solver, scope)
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            yt.probeEntered = entered
            yt.probeGate = gate
            val attempt = async(Dispatchers.Default) {
                runCatching { auth.applyCookies("SAPISID=new; __Secure-3PAPISID=new-psid") }
            }
            withTimeout(3_000) { entered.await() }
            assertTrue(auth.state.value.loading, "probe should be in progress")
            val out = auth.signOut()
            assertTrue(out.isSuccess, "sign-out should succeed")
            gate.complete(Unit)
            val result = withTimeout(3_000) { attempt.await() }.getOrThrow()
            assertTrue(result.isFailure, "invalidated apply must not report success")
            val state = auth.state.value
            assertFalse(state.signedIn, "late probe must not resurrect signedIn")
            assertFalse(state.loading)
            assertNull(state.account)
            assertNull(store.get(), "cancelled/401 session must not be persisted")
            assertNull(yt.cookieHeader, "InnerTube cookies must stay cleared")
        } finally {
            solver.close()
        }
    }

    @Test
    fun cancelledProbeRollsBackAndClearsLoading() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = InMemorySecretStore()
        val yt = FakeInnerTube()
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val auth = DesktopYouTubeAuth(yt, store, solver, scope)
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            yt.probeEntered = entered
            yt.probeGate = gate
            val attempt = async(Dispatchers.Default) {
                try {
                    auth.applyCookies("SAPISID=new; __Secure-3PAPISID=new-psid")
                } catch (ce: CancellationException) {
                    throw ce
                }
            }
            withTimeout(3_000) { entered.await() }
            assertTrue(auth.state.value.loading)
            attempt.cancelAndJoin()
            gate.complete(Unit)
            val state = auth.state.value
            assertFalse(state.loading, "cancelled probe must clear loading")
            assertFalse(state.signedIn)
            assertNull(state.account)
            assertNull(store.get(), "cancelled probe must not persist cookies")
            assertNull(yt.cookieHeader, "cancelled probe must roll back InnerTube cookies")
        } finally {
            solver.close()
        }
    }

    @Test
    fun restoreResetsStaleAccountAndPremium() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = InMemorySecretStore()
        val yt = FakeInnerTube()
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val auth = DesktopYouTubeAuth(yt, store, solver, scope)
            assertTrue(auth.applyCookies("SAPISID=old; __Secure-3PAPISID=old-psid").isSuccess)
            assertEquals("Test User", auth.state.value.account?.name)
            assertTrue(auth.state.value.premium)

            // The next restore starts loading with no stale account/premium until the service answers.
            val newInfo = YouTubeAccountInfo("Fresh User", "fresh@example.com", "@fresh", null)
            yt.info = newInfo
            yt.premium = false
            val accountGate = CompletableDeferred<Unit>()
            val probeEntered = CompletableDeferred<Unit>()
            val probeGate = CompletableDeferred<Unit>()
            yt.accountGate = accountGate
            yt.probeEntered = probeEntered
            yt.probeGate = probeGate
            auth.restore()
            val loadingState = auth.state.value
            assertTrue(loadingState.signedIn)
            assertTrue(loadingState.loading)
            assertNull(loadingState.account, "restore must drop stale account while loading")
            assertFalse(loadingState.premium, "restore must drop stale premium while loading")
            accountGate.complete(Unit)
            withTimeout(3_000) { probeEntered.await() }
            probeGate.complete(Unit)
            withTimeout(3_000) {
                while (auth.state.value.loading) delay(10)
            }
            val finalState = auth.state.value
            assertTrue(finalState.signedIn)
            assertEquals(newInfo, finalState.account)
            assertFalse(finalState.premium, "probe false must not keep stale premium=true")
        } finally {
            solver.close()
        }
    }

    @Test
    fun signOutAllFailureSurfaces() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = FailingClearStore()
        val prefs = MemoryPrefs()
        val yt = FakeInnerTube()
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val auth = DesktopYouTubeAuth(yt, store, solver, scope, prefs = prefs)
            assertTrue(auth.applyCookies("SAPISID=sid; __Secure-3PAPISID=psid").isSuccess)
            assertTrue(auth.state.value.signedIn)
            val result = auth.signOutAll()
            assertTrue(result.isFailure, "failed secret deletion must surface as failure")
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertFalse(auth.state.value.signedIn)
            assertNull(yt.cookieHeader)
            assertTrue(store.stored != null, "failed clear leaves the old blob for retry")
            assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING), "pending-clear marker must be saved")
            // The public single-session sign-out reports the same failure.
            assertTrue(auth.applyCookies("SAPISID=sid2; __Secure-3PAPISID=psid2").isSuccess)
            val single = auth.signOut()
            assertTrue(single.isFailure, "failed YouTube-only sign-out must surface as failure")
        } finally {
            solver.close()
        }
    }

    @Test
    fun failedClearAndMarkerFallsBackToTombstoneAndStaysSignedOut() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val solver = DesktopJsSolver(denoPath = null)
        val oldCookie = "SAPISID=old-sid; __Secure-3PAPISID=old-psid"
        try {
            for (prefs in listOf<Prefs>(FailingPrefs(), DroppingPrefs())) {
                val store = FailingClearStore()
                val yt = FakeInnerTube()
                val auth = DesktopYouTubeAuth(yt, store, solver, scope, prefs = prefs)
                assertTrue(auth.applyCookies(oldCookie).isSuccess)
                assertEquals(oldCookie, store.stored)
                val result = auth.signOutAll()
                assertTrue(result.isFailure, "failed clear must be reported honestly")
                assertTrue(result.exceptionOrNull() is IllegalStateException)
                assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING), "marker could not be persisted")
                assertEquals(DESKTOP_SECRET_TOMBSTONE, store.stored, "fallback must overwrite old credentials")
                assertFalse(auth.state.value.signedIn)
                assertNull(yt.cookieHeader)
                assertNull(auth.currentCookieHeader())

                // A fresh instance against the same store must never restore/apply the old credentials.
                val yt2 = FakeInnerTube()
                val auth2 = DesktopYouTubeAuth(yt2, store, solver, scope, prefs = MemoryPrefs())
                auth2.restoreOnStart()
                assertFalse(auth2.state.value.signedIn, "tombstoned session must stay signed out")
                assertNull(auth2.state.value.account)
                assertNull(yt2.cookieHeader, "old credentials must not be applied on restore")
                assertNull(auth2.currentCookieHeader())

                // Successful retry path: once deletion works again, the tombstone is cleaned up.
                store.failClear = false
                val yt3 = FakeInnerTube()
                val auth3 = DesktopYouTubeAuth(yt3, store, solver, scope, prefs = MemoryPrefs())
                auth3.restoreOnStart()
                assertFalse(auth3.state.value.signedIn)
                assertNull(store.stored, "successful retry must delete the tombstone")
                assertNull(yt3.cookieHeader)
            }
        } finally {
            solver.close()
        }
    }

    @Test
    fun unauthorizedExpiryWithUnpersistedMarkerStillInvalidatesStoredSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val store = FailingClearStore()
            val prefs = FailingPrefs()
            val yt = FakeInnerTube()
            val auth = DesktopYouTubeAuth(yt, store, solver, scope, prefs = prefs)
            val hook = assertNotNull(yt.onUnauthorized)
            assertTrue(auth.applyCookies("SAPISID=expired-sid; __Secure-3PAPISID=expired-psid").isSuccess)
            hook.invoke()
            assertFalse(auth.state.value.signedIn)
            assertTrue(auth.state.value.sessionExpiredNotice)
            assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
            assertEquals(DESKTOP_SECRET_TOMBSTONE, store.stored)
            val yt2 = FakeInnerTube()
            val auth2 = DesktopYouTubeAuth(yt2, store, solver, scope, prefs = MemoryPrefs())
            auth2.restoreOnStart()
            assertFalse(auth2.state.value.signedIn)
            assertNull(yt2.cookieHeader)
        } finally {
            solver.close()
        }
    }

    @Test
    fun realFilePrefsWriteFailureFallsBackToTombstoneAndStaysSignedOut() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val solver = DesktopJsSolver(denoPath = null)
        val dir = Files.createTempDirectory("xmusic-ytauth-realprefs-")
        try {
            val prefsFile = dir.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val store = FailingClearStore()
            val yt = FakeInnerTube()
            val auth = DesktopYouTubeAuth(yt, store, solver, scope, prefs = prefs)
            assertTrue(auth.applyCookies("SAPISID=real-sid; __Secure-3PAPISID=real-psid").isSuccess)

            prefs.writeFailureForTest = { true }
            val result = auth.signOutAll()
            assertTrue(result.isFailure, "failed clear must be reported honestly")
            assertEquals(DESKTOP_SECRET_TOMBSTONE, store.stored, "real FilePrefs disk failure must trigger tombstone")
            assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING), "failed durable marker must not appear in RAM cache")
            assertNull(auth.currentCookieHeader(), "signed-out auth must never expose cookies")
            prefs.writeFailureForTest = null

            // Fresh FilePrefs + fresh auth on the same store must remain signed out (no resurrection).
            val yt2 = FakeInnerTube()
            val auth2 = DesktopYouTubeAuth(yt2, store, solver, scope, prefs = FilePrefs(prefsFile))
            auth2.restoreOnStart()
            assertFalse(auth2.state.value.signedIn)
            assertNull(yt2.cookieHeader)
            assertNull(auth2.currentCookieHeader())
        } finally {
            solver.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun persistedMarkerWithPrefsCorruptionStillCannotResurrectTombstonedSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val solver = DesktopJsSolver(denoPath = null)
        val dir = Files.createTempDirectory("xmusic-ytauth-corruptprefs-")
        try {
            val prefsFile = dir.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val store = FailingClearStore()
            val yt = FakeInnerTube()
            val auth = DesktopYouTubeAuth(yt, store, solver, scope, prefs = prefs)
            assertTrue(auth.applyCookies("SAPISID=corrupt-sid; __Secure-3PAPISID=corrupt-psid").isSuccess)
            assertTrue(auth.signOutAll().isFailure)
            assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
            assertEquals(DESKTOP_SECRET_TOMBSTONE, store.stored, "failed clear proactively tombstones the secret")
            assertNull(auth.currentCookieHeader())

            // Simulate prefs.json corruption/deletion before restart.
            Files.writeString(prefsFile, "{ broken json")
            val yt2 = FakeInnerTube()
            val auth2 = DesktopYouTubeAuth(yt2, store, solver, scope, prefs = FilePrefs(prefsFile))
            auth2.restoreOnStart()
            assertFalse(auth2.state.value.signedIn, "tombstoned secret must prevent resurrection without marker")
            assertNull(yt2.cookieHeader)
            assertNull(auth2.currentCookieHeader())
        } finally {
            solver.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun reLoginAfterFailedClearDropsPendingMarkerAndSurvivesRestart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val solver = DesktopJsSolver(denoPath = null)
        val dir = Files.createTempDirectory("xmusic-ytauth-relogin-")
        try {
            val prefsFile = dir.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val store = FailingClearStore()
            val yt = FakeInnerTube()
            val auth = DesktopYouTubeAuth(yt, store, solver, scope, prefs = prefs)
            assertTrue(auth.applyCookies("SAPISID=old-sid; __Secure-3PAPISID=old-psid").isSuccess)
            assertTrue(auth.signOutAll().isFailure)
            assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
            assertNull(auth.currentCookieHeader())

            // Signed-out user logs into a new account in the same process with durable real prefs.
            val newCookie = "SAPISID=new-sid; __Secure-3PAPISID=new-psid"
            assertTrue(auth.applyCookies(newCookie).isSuccess)
            assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING), "successful login must clear the old pending marker")
            assertNull(FilePrefs(prefsFile).get(PREF_YOUTUBE_CLEAR_PENDING))

            val yt2 = FakeInnerTube()
            val auth2 = DesktopYouTubeAuth(yt2, store, solver, scope, prefs = FilePrefs(prefsFile))
            auth2.restoreOnStart()
            assertTrue(auth2.state.value.signedIn, "new session must survive restart after clearing marker")
            assertEquals(newCookie, yt2.cookieHeader)
        } finally {
            solver.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun reLoginMarkerRemovalFailureEntersRecoveryAndFreshInstanceStaysSignedOut() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val solver = DesktopJsSolver(denoPath = null)
        val dir = Files.createTempDirectory("xmusic-ytauth-relogin-fail-")
        try {
            val prefsFile = dir.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val store = FailingClearStore()
            val yt = FakeInnerTube()
            val auth = DesktopYouTubeAuth(yt, store, solver, scope, prefs = prefs)
            assertTrue(auth.applyCookies("SAPISID=old-sid; __Secure-3PAPISID=old-psid").isSuccess)
            assertTrue(auth.signOutAll().isFailure)
            assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
            assertEquals(DESKTOP_SECRET_TOMBSTONE, store.stored)
            // The secret delete succeeds now, but durable marker removal is still failing on disk.
            store.failClear = false
            prefs.writeFailureForTest = { true }
            val newCookie = "SAPISID=new-sid; __Secure-3PAPISID=new-psid"
            val result = auth.applyCookies(newCookie)
            assertTrue(result.isFailure, "login must fail when the old pending marker cannot be durably removed")
            assertTrue(auth.state.value.recoveryRequired, "explicit recovery state must be reported")
            assertFalse(auth.state.value.signedIn)
            assertNull(auth.currentCookieHeader())
            assertNull(store.stored, "new credential must be rolled back when marker removal fails")
            assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
            prefs.writeFailureForTest = { false }

            // Fresh application instance on the same real on-disk state stays signed out and retries cleanup.
            val freshPrefs = FilePrefs(prefsFile)
            assertEquals("1", freshPrefs.get(PREF_YOUTUBE_CLEAR_PENDING))
            val yt2 = FakeInnerTube()
            val auth2 = DesktopYouTubeAuth(yt2, store, solver, scope, prefs = freshPrefs)
            auth2.restoreOnStart()
            assertFalse(auth2.state.value.signedIn)
            assertNull(auth2.currentCookieHeader())
            assertNull(yt2.cookieHeader)
            assertNull(store.stored)
            assertNull(freshPrefs.get(PREF_YOUTUBE_CLEAR_PENDING))
        } finally {
            solver.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun restoreDuringInFlightApplyDoesNotAbortApply() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = InMemorySecretStore()
        val yt = FakeInnerTube()
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val auth = DesktopYouTubeAuth(yt, store, solver, scope)
            val probeEntered = CompletableDeferred<Unit>()
            val probeGate = CompletableDeferred<Unit>()
            yt.probeEntered = probeEntered
            yt.probeGate = probeGate
            val cookie = "SAPISID=inflight-sid; __Secure-3PAPISID=inflight-psid"
            val attempt = async(Dispatchers.Default) { auth.applyCookies(cookie) }
            withTimeout(3_000) { probeEntered.await() }
            // restore() during the probe must return without clearing the in-flight apply or InnerTube state.
            auth.restore()
            assertEquals(cookie, yt.cookieHeader, "restore must not abort an in-flight apply")
            probeGate.complete(Unit)
            val result = withTimeout(3_000) { attempt.await() }
            assertTrue(result.isSuccess, "apply must still commit: ${result.exceptionOrNull()?.message}")
            assertTrue(auth.state.value.signedIn)
            assertEquals(cookie, store.get())
        } finally {
            solver.close()
        }
    }

    @Test
    fun persistedMarkerRetryClearsSessionWithoutResurrection() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val solver = DesktopJsSolver(denoPath = null)
        try {
            val store = FailingClearStore()
            val prefs = MemoryPrefs()
            val yt = FakeInnerTube()
            val auth = DesktopYouTubeAuth(yt, store, solver, scope, prefs = prefs)
            assertTrue(auth.applyCookies("SAPISID=retry-sid; __Secure-3PAPISID=retry-psid").isSuccess)
            assertTrue(auth.signOutAll().isFailure)
            assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
            assertNotNull(store.stored)
            store.failClear = false
            val yt2 = FakeInnerTube()
            val auth2 = DesktopYouTubeAuth(yt2, store, solver, scope, prefs = prefs)
            auth2.restoreOnStart()
            assertFalse(auth2.state.value.signedIn)
            assertNull(store.stored)
            assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
            assertNull(yt2.cookieHeader)
        } finally {
            solver.close()
        }
    }
}
