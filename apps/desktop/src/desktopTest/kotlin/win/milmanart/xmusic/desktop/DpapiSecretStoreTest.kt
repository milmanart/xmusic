package win.milmanart.xmusic.desktop

import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import win.milmanart.xmusic.connect.SecretReadResult
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.connect.StrictSecretStore
import win.milmanart.xmusic.connect.readStrict

class DpapiSecretStoreTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-dpapi-store-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private val isWindows: Boolean get() = DesktopOs.current() == DesktopOs.WINDOWS

    @AfterTest
    fun reportFilesystemFixtureCounts() {
        println(FilesystemTestFixtures.summaryLine())
    }

    private val endpointA: String = DpapiSecretStore.endpointId("wss://broker.example.test/v1/ws")
    private val endpointB: String = DpapiSecretStore.endpointId("wss://other.example.test/v1/ws")

    /** Deterministic fake protector for file/thread tests: marker + XOR; throws on anything it did not produce. */
    private class FakeProtector : SecretProtector {
        val failProtect = AtomicBoolean(false)
        val failUnprotect = AtomicBoolean(false)
        var protectCalls = 0

        override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
            protectCalls++
            if (failProtect.get()) throw IllegalStateException("simulated protector failure")
            val key = key(entropy)
            val out = ByteArray(MAGIC.size + plain.size + TAG)
            MAGIC.copyInto(out)
            for (i in plain.indices) out[MAGIC.size + i] = (plain[i].toInt() xor key[i % key.size].toInt()).toByte()
            val sum = tag(plain)
            for (i in 0 until TAG) out[MAGIC.size + plain.size + i] = (sum shr (8 * i)).toByte()
            return out
        }

        override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
            if (failUnprotect.get()) throw java.io.IOException("simulated transient unprotect failure")
            if (blob.size < MAGIC.size + TAG || !blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                throw IllegalArgumentException("bad blob")
            }
            val key = key(entropy)
            val plainSize = blob.size - MAGIC.size - TAG
            val body = blob.copyOfRange(MAGIC.size, MAGIC.size + plainSize)
            for (i in body.indices) body[i] = (body[i].toInt() xor key[i % key.size].toInt()).toByte()
            val expected = tag(body)
            var actual = 0
            for (i in 0 until TAG) actual = actual or ((blob[MAGIC.size + plainSize + i].toInt() and 0xFF) shl (8 * i))
            if (actual != expected) throw IllegalArgumentException("wrong purpose or tampered blob")
            return body
        }

        private fun key(entropy: ByteArray): ByteArray =
            java.security.MessageDigest.getInstance("SHA-256").digest(entropy)

        private fun tag(plain: ByteArray): Int {
            var h = 0x1F123BB5
            for (b in plain) h = (h * 31) xor (b.toInt() and 0xFF)
            return h
        }

        companion object {
            private val MAGIC = "FAKE1".toByteArray(Charsets.US_ASCII)
            private const val TAG = 4
        }
    }

    // ---- real Windows DPAPI ----

    @Test
    fun dpapiRoundTripPersistsCiphertextAndSurvivesNewStoreInstance() {
        FilesystemTestFixtures.skipUnlessWindows("dpapi-roundtrip", kind = "windows-dpapi")
        val dir = tempDir()
        try {
            val store = DesktopSecretStores.connectToken(dir, endpointA, DesktopOs.WINDOWS)
            assertIs<DpapiSecretStore>(store)
            assertTrue(store.isPersistent)
            assertTrue(store.selfTest(), "DPAPI self-test must pass for the current Windows user")
            assertNull(store.get(), "no secret before the first put")

            val secret = """{"account_id":"acc-1","device_id":"dev-1","device_token":"SUPER-SECRET-TOKEN-123"}"""
            store.put(secret)
            assertEquals(secret, store.get())

            val file = dir.resolve(DpapiSecretStore.SECRETS_DIR_NAME)
                .resolve("connect-$endpointA.v1.dpapi")
            assertTrue(Files.isRegularFile(file), "endpoint-scoped secret file must exist: $file")
            val raw = Files.readAllBytes(file)
            assertTrue(raw.size > 16)
            val rawText = String(raw, Charsets.ISO_8859_1)
            assertFalse(rawText.contains("SUPER-SECRET-TOKEN-123"), "plaintext token must not be on disk")
            assertFalse(rawText.contains("device_token"), "plaintext JSON keys must not be on disk")
            assertFalse(rawText.contains("account_id"), "plaintext JSON keys must not be on disk")

            // A fresh store instance (after an app restart) decrypts the same value through DPAPI.
            val reopened = DesktopSecretStores.connectToken(dir, endpointA, DesktopOs.WINDOWS)
            assertIs<DpapiSecretStore>(reopened)
            assertEquals(secret, reopened.get())

            // Overwrite atomically: new value wins, old value is gone.
            val updated = """{"account_id":"acc-1","device_id":"dev-1","device_token":"SECOND-TOKEN-456"}"""
            reopened.put(updated)
            assertEquals(updated, store.get())
            assertFalse(String(Files.readAllBytes(file), Charsets.ISO_8859_1).contains("SECOND-TOKEN-456"))

            // No temp files leak next to the secret.
            val leftovers = Files.list(file.parent).use { s -> s.filter { it.fileName.toString().endsWith(".tmp") }.count() }
            assertEquals(0L, leftovers, "atomic write must not leave temp files behind")

            // close() keeps the persistent credential (the app keeps the login across restarts).
            store.close()
            assertEquals(updated, reopened.get())

            store.clear()
            assertNull(store.get())
            assertFalse(Files.exists(file))
            store.clear() // idempotent on missing file
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun dpapiRejectsWrongEntropyTamperingTruncationAndGarbage() {
        FilesystemTestFixtures.skipUnlessWindows("dpapi-tamper", kind = "windows-dpapi")
        val dir = tempDir()
        try {
            val store = DpapiSecretStore(
                file = dir.resolve("secret.bin"),
                purpose = "connect/$endpointA",
            )
            val secret = """{"device_token":"tok-abc"}"""
            store.put(secret)
            val file = dir.resolve("secret.bin")
            val blob = Files.readAllBytes(file)

            // Different purpose/entropy -> DPAPI refuses (get returns null, never throws).
            val wrongPurpose = DpapiSecretStore(file = file, purpose = "connect/$endpointB")
            assertNull(wrongPurpose.get())

            // Copied Connect blob is rejected by the YouTube store at another path (purpose-separated entropy).
            val youtube = DesktopSecretStores.youtubeSession(dir, DesktopOs.WINDOWS)
            assertIs<DpapiSecretStore>(youtube)
            val ytFile = dir.resolve(DpapiSecretStore.SECRETS_DIR_NAME).resolve(DpapiSecretStore.YOUTUBE_SECRET_FILE)
            Files.createDirectories(ytFile.parent)
            Files.write(ytFile, blob)
            assertNull(youtube.get(), "Connect blob must not be accepted by the YouTube store")

            // Tampered bit -> null.
            val tampered = blob.copyOf()
            tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 0x01).toByte()
            Files.write(file, tampered)
            assertNull(store.get())

            // Truncated / empty / random garbage -> null.
            Files.write(file, blob.copyOf(blob.size / 2))
            assertNull(store.get())
            Files.write(file, ByteArray(0))
            assertNull(store.get())
            Files.write(file, "not an encrypted secret".toByteArray(Charsets.UTF_8))
            assertNull(store.get())

            // After all that the store still recovers with a fresh put.
            store.put(secret)
            assertEquals(secret, store.get())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun endpointScopedStoresAreIndependentAndCanonicalized() {
        val dir = tempDir()
        try {
            // Canonical URL identity: case, trailing slash, default port and fragment do not open a new credential.
            assertEquals(endpointA, DpapiSecretStore.endpointId("WSS://Broker.Example.Test:443/v1/ws/"))
            assertEquals(endpointA, DpapiSecretStore.endpointId("wss://broker.example.test/v1/ws#frag"))
            assertNotEquals(endpointA, endpointB)
            assertNotEquals(endpointA, DpapiSecretStore.endpointId("wss://broker.example.test/v1/ws2"))
            assertNotEquals(endpointA, DpapiSecretStore.endpointId("ws://broker.example.test/v1/ws"))
            assertEquals(32, endpointA.length)
            assertTrue(DpapiSecretStore.ENDPOINT_ID_PATTERN.matches(endpointA))

            // Non-Windows selection stays session-only and creates no files.
            val macConnect = DesktopSecretStores.connectToken(dir, endpointA, DesktopOs.MACOS)
            assertIs<InMemorySecretStore>(macConnect)
            assertFalse(macConnect.isPersistent)
            assertFalse(Files.exists(dir.resolve(DpapiSecretStore.SECRETS_DIR_NAME)))

            // Windows selection returns persistent DPAPI stores; an invalid endpoint id is rejected.
            if (isWindows) {
                val a = DesktopSecretStores.connectToken(dir, endpointA, DesktopOs.WINDOWS)
                val b = DesktopSecretStores.connectToken(dir, endpointB, DesktopOs.WINDOWS)
                assertIs<DpapiSecretStore>(a)
                assertIs<DpapiSecretStore>(b)
                a.put("""{"device_token":"a-token"}""")
                b.put("""{"device_token":"b-token"}""")
                assertEquals("""{"device_token":"a-token"}""", a.get())
                assertEquals("""{"device_token":"b-token"}""", b.get())
                // Credentials from one broker endpoint cannot be read by the other's store (distinct files/entropy).
                a.clear()
                assertNull(a.get())
                assertEquals("""{"device_token":"b-token"}""", b.get())
                assertFailsWith<IllegalArgumentException> {
                    DesktopSecretStores.connectToken(dir, "../../escape", DesktopOs.WINDOWS)
                }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun readStrictReportsMissingPresentAndTransientUnreadableThroughRealFileStore() {
        val dir = tempDir()
        try {
            val file = dir.resolve("secret.bin")
            val protector = FakeProtector()
            val store = DpapiSecretStore(file = file, purpose = "test", protector = protector, description = "test")
            val secret = """{"device_token":"tok-read-strict"}"""
            assertIs<SecretReadResult.Missing>(store.readStrict())
            store.put(secret)
            assertEquals(SecretReadResult.Present(secret), store.readStrict())

            // Transient protector failure must be reported Unreadable, not absence, and must not mutate the file.
            protector.failUnprotect.set(true)
            val failed = store.readStrict()
            assertIs<SecretReadResult.Unreadable>(failed)
            assertNull(store.get(), "legacy get stays null-compatible")
            assertEquals(secret, store.run {
                protector.failUnprotect.set(false)
                assertIs<SecretReadResult.Present>(readStrict()).value
            })
            assertTrue(Files.isRegularFile(file), "transient read failure must not delete the prior credential")

            Files.write(file, "garbage".toByteArray(Charsets.UTF_8))
            assertIs<SecretReadResult.Unreadable>(store.readStrict())
            Files.write(file, ByteArray(0))
            assertIs<SecretReadResult.Unreadable>(store.readStrict())
            store.clear()
            assertIs<SecretReadResult.Missing>(store.readStrict())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun readStrictExtensionDispatchesStrictImplementationThroughSecretStoreReference() {
        val store: SecretStore = object : StrictSecretStore {
            override fun get(): String? = null
            override fun put(json: String) = Unit
            override fun clear() = Unit
            override fun readStrict(): SecretReadResult =
                SecretReadResult.Unreadable(IllegalStateException("simulated strict read failure"))
        }
        assertNull(store.get(), "compatibility get must stay null-compatible")
        assertIs<SecretReadResult.Unreadable>(
            store.readStrict(),
            "SecretStore.readStrict() must dispatch to StrictSecretStore instead of mapping get()==null to Missing",
        )
    }

    // ---- file store mechanics with a fake protector (OS independent) ----

    @Test
    fun fileStoreIsAtomicThreadSafeAndValidatesInputs() {
        val dir = tempDir()
        try {
            val file = dir.resolve("nested").resolve("secret.bin")
            val store = DpapiSecretStore(file = file, purpose = "test", protector = FakeProtector(), description = "test")
            assertTrue(store.isPersistent)
            assertTrue(store.selfTest())
            assertNull(store.get(), "missing file -> null")
            store.clear() // missing file -> no-op

            // Plaintext is NOT stored: the fake protector XORs the bytes.
            val value = """{"device_token":"visible-in-plaintext-xyz"}"""
            store.put(value)
            assertEquals(value, store.get())
            val raw = String(Files.readAllBytes(file), Charsets.ISO_8859_1)
            assertFalse(raw.contains("visible-in-plaintext-xyz"))

            // Input validation.
            assertFailsWith<IllegalArgumentException> { store.put("") }
            assertFailsWith<IllegalArgumentException> { store.put("x".repeat(DpapiSecretStore.MAX_PLAIN_BYTES + 1)) }
            assertFailsWith<IllegalArgumentException> { DpapiSecretStore(file, purpose = "Bad Purpose!") }

            // Tampered/garbage file -> null, never throws.
            Files.write(file, "garbage".toByteArray(Charsets.UTF_8))
            assertNull(store.get())
            Files.write(file, ByteArray(0))
            assertNull(store.get())
            Files.write(file, ByteArray(5))
            assertNull(store.get())

            // A protector failure during put leaves the previous on-disk credential intact.
            val good = "previous-credential"
            store.put(good)
            val failing = FakeProtector().also { it.failProtect.set(true) }
            val failingStore = DpapiSecretStore(file = file, purpose = "test", protector = failing)
            assertFailsWith<IllegalStateException> { failingStore.put("new-credential") }
            assertEquals(good, store.get())
            assertEquals(0L, Files.list(file.parent).use { s -> s.filter { it.fileName.toString().endsWith(".tmp") }.count() })

            // Concurrent put/get/clear: every observed value must be a complete value written by some thread.
            val threads = 6
            val perThread = 25
            val start = CountDownLatch(1)
            val done = CountDownLatch(threads)
            val failures = AtomicInteger()
            repeat(threads) { t ->
                Thread({
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        for (i in 0 until perThread) {
                            val v = "worker-$t-value-$i-" + "z".repeat((t * 7 + i) % 200)
                            store.put(v)
                            val seen = store.get()
                            // Any worker may have written the current value; it must still be one complete value.
                            if (seen != null && !WORKER_VALUE.matches(seen)) failures.incrementAndGet()
                            if (i % 9 == 0) store.clear()
                        }
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }, "dpapi-test-worker-$t").start()
            }
            start.countDown()
            assertTrue(done.await(20, TimeUnit.SECONDS), "workers must finish")
            assertEquals(0, failures.get(), "concurrent secret access must never throw or corrupt")
            val leftovers = Files.list(file.parent).use { s -> s.filter { it.fileName.toString().endsWith(".tmp") }.count() }
            assertEquals(0L, leftovers, "no temp files after concurrent writes")

            store.put("final")
            assertEquals("final", store.get())
            store.clear()
            assertNull(store.get())
            assertFalse(Files.exists(file))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun fakeProtectorReversibleAndPurposeSeparated() {
        val dir = tempDir()
        try {
            val protector = FakeProtector()
            val entropy = "abc".toByteArray(Charsets.UTF_8)
            val blob = protector.protect("hello".toByteArray(Charsets.UTF_8), entropy, "d")
            assertNotEquals("hello", String(blob, Charsets.UTF_8))
            assertContentEquals("hello".toByteArray(Charsets.UTF_8), protector.unprotect(blob, entropy))

            val file = dir.resolve("p.bin")
            val connect = DpapiSecretStore(file, purpose = "connect/$endpointA", protector = protector)
            connect.put("""{"device_token":"one"}""")
            val blobOnDisk = Files.readAllBytes(file)
            // Same protector, different purpose -> different entropy, so the file does not decrypt.
            val other = DpapiSecretStore(file, purpose = "connect/$endpointB", protector = protector)
            assertNull(other.get())
            assertEquals("""{"device_token":"one"}""", connect.get())
            assertFalse(String(blobOnDisk, Charsets.ISO_8859_1).contains("device_token"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun rejectsSymlinkedSecretTarget() {
        val dir = tempDir()
        try {
            val protector = FakeProtector()
            val outsideDir = dir.resolve("outside")
            Files.createDirectories(outsideDir)
            val outside = outsideDir.resolve("real.bin")
            val outsideStore = DpapiSecretStore(outside, purpose = "test", protector = protector)
            outsideStore.put("outside-secret")
            val targetLink = dir.resolve("secret.bin")
            FilesystemTestFixtures.createSymlinkOrSkip(targetLink, outside, "dpapi-secret-target")
            val linked = DpapiSecretStore(targetLink, purpose = "test", protector = protector)
            assertNull(linked.get(), "symlinked secret target must not be read")
            assertFailsWith<Throwable> { linked.put("overwrite") }
            assertEquals("outside-secret", outsideStore.get())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun rejectsSymlinkedSecretParentDirectory() {
        val dir = tempDir()
        try {
            val protector = FakeProtector()
            val realParent = dir.resolve("real-secrets")
            Files.createDirectories(realParent)
            val parentLink = dir.resolve("linked-secrets")
            FilesystemTestFixtures.createSymlinkOrSkip(parentLink, realParent, "dpapi-secret-parent")
            val throughLink = DpapiSecretStore(parentLink.resolve("secret.bin"), purpose = "test", protector = protector)
            assertFailsWith<Throwable> { throughLink.put("secret") }
            assertFalse(Files.exists(realParent.resolve("secret.bin")), "must not write through linked parent")
            assertNull(throughLink.get())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun rejectsOversizedSecretRead() {
        val dir = tempDir()
        try {
            val protector = FakeProtector()
            val big = dir.resolve("big.bin")
            Files.write(big, ByteArray(DpapiSecretStore.MAX_BLOB_BYTES + 1) { 1 })
            val bigStore = DpapiSecretStore(big, purpose = "test", protector = protector)
            assertNull(bigStore.get())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun windowsJunctionSecretPathIsRejected() {
        FilesystemTestFixtures.skipUnlessWindows("dpapi-junction", kind = "windows-junction")
        val dir = tempDir()
        val target = dir.resolve("real")
        val link = dir.resolve("junc")
        try {
            Files.createDirectories(target)
            assertTrue(
                FilesystemTestFixtures.createJunctionOrFail(link, target),
                "Windows junction fixture creation must succeed in Windows CI",
            )
            assertTrue(DesktopPathSafety.isLinkOrReparsePoint(link))
            val store = DpapiSecretStore(link.resolve("secret.bin"), purpose = "test", protector = FakeProtector())
            assertFailsWith<Throwable> { store.put("secret") }
            assertFalse(Files.exists(target.resolve("secret.bin")))
            assertNull(store.get())
        } finally {
            runCatching {
                val p = ProcessBuilder("cmd", "/c", "rmdir", link.toString()).start()
                p.waitFor()
            }
            deleteRecursively(dir)
        }
    }

    @Test
    fun clearRetriesTransientFileSystemFailureAndTombstoneIsAtomic() {
        val dir = tempDir()
        try {
            val file = dir.resolve("secret.bin")
            val store = DpapiSecretStore(file, purpose = "test", protector = FakeProtector())
            store.put("value")
            assertTrue(Files.exists(file))
            val attempts = AtomicInteger()
            store.deleteForTest = { path ->
                if (attempts.incrementAndGet() < 3) {
                    throw java.nio.file.FileSystemException(path.toString(), null, "sharing violation")
                }
                Files.deleteIfExists(path)
            }
            store.clear()
            assertEquals(3, attempts.get(), "clear must retry transient sharing violations")
            assertFalse(Files.exists(file))
            store.deleteForTest = null

            // Tombstone and put/get/clear are serialized: concurrent access never exposes a torn/foreign value.
            val threads = 4
            val start = CountDownLatch(1)
            val done = CountDownLatch(threads)
            val failures = AtomicInteger()
            repeat(threads) { i ->
                Thread({
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(20) {
                            when (i) {
                                0 -> store.put("worker-0-value-$it")
                                1 -> store.tombstone()
                                else -> {
                                    val seen = store.get()
                                    if (seen != null && seen != DESKTOP_SECRET_TOMBSTONE && !WORKER_VALUE.matches(seen)) {
                                        failures.incrementAndGet()
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }, "dpapi-tombstone-worker-$i").start()
            }
            start.countDown()
            assertTrue(done.await(20, TimeUnit.SECONDS))
            assertEquals(0, failures.get())
            assertTrue(store.tombstone())
            assertEquals(DESKTOP_SECRET_TOMBSTONE, store.get())
        } finally {
            deleteRecursively(dir)
        }
    }

    private fun createDiscardableDpapiWrappers(dir: Path): Pair<WeakReference<DpapiSecretStore>, WeakReference<Any>> {
        val file = dir.resolve(DpapiSecretStore.SECRETS_DIR_NAME).resolve("reconstructed.v1.dpapi")
        val store = DpapiSecretStore(file, purpose = "test", protector = FakeProtector())
        val refs = WeakReference(store) to WeakReference(store.credentialTransactionLock)
        return refs
    }

    @Test
    fun reconstructedWrappersShareTransactionLockByNormalizedCredentialPath() {
        val dir = tempDir()
        try {
            val secretsDir = dir.resolve(DpapiSecretStore.SECRETS_DIR_NAME)
            val target = secretsDir.resolve("shared.v1.dpapi")
            val storeA = DpapiSecretStore(
                file = secretsDir.resolve("nested").resolve("..").resolve("shared.v1.dpapi"),
                purpose = "test",
                protector = FakeProtector(),
            )
            val storeB = DpapiSecretStore(
                file = target.toAbsolutePath(),
                purpose = "test",
                protector = FakeProtector(),
            )
            val lockA = storeA.credentialTransactionLock
            val lockB = storeB.credentialTransactionLock
            assertSame(lockA, lockB, "reconstructed wrappers for one normalized credential path must share a lock")

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val secondEntered = CountDownLatch(1)
            val holderTimedOut = AtomicBoolean(false)
            val holder = Thread({
                synchronized(lockA) {
                    entered.countDown()
                    if (!release.await(10, TimeUnit.SECONDS)) holderTimedOut.set(true)
                }
            }, "dpapi-lock-holder")
            val waiter = Thread({
                synchronized(lockB) {
                    secondEntered.countDown()
                }
            }, "dpapi-lock-waiter")
            try {
                holder.start()
                assertTrue(entered.await(10, TimeUnit.SECONDS), "holder must acquire the transaction lock")
                waiter.start()
                assertFalse(
                    secondEntered.await(250, TimeUnit.MILLISECONDS),
                    "overlapping wrapper must serialize on the shared destination lock",
                )
                release.countDown()
                assertTrue(secondEntered.await(10, TimeUnit.SECONDS), "waiter must proceed after release")
                assertFalse(holderTimedOut.get())
            } finally {
                release.countDown()
                holder.join(1_000)
                waiter.join(1_000)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    private fun assertWeakReferencesCollectable(vararg refs: WeakReference<*>) {
        var witnessObject: Any? = Any()
        val witness = WeakReference(witnessObject)
        witnessObject = null
        var attempts = 0
        while (attempts < 200 && (refs.any { it.get() != null } || witness.get() != null)) {
            System.gc()
            Thread.sleep(10)
            attempts++
        }
        if (refs.all { it.get() == null }) return
        if (witness.get() != null) {
            println("skipping explicit-GC collection assertion after $attempts attempts: independent witness was not collected")
            return
        }
        assertTrue(
            refs.all { it.get() == null },
            "discarded wrappers/locks must be collectable once explicit GC demonstrably collected the independent witness",
        )
    }

    @Test
    fun reconstructedCredentialTransactionLocksDoNotRetainDiscardedWrappers() {
        val dir = tempDir()
        try {
            val (storeRef, lockRef) = createDiscardableDpapiWrappers(dir)
            assertWeakReferencesCollectable(storeRef, lockRef)
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun windowsCaseAliasedCredentialPathsShareTransactionLock() {
        if (!isWindows) return
        val dir = tempDir()
        try {
            val protector = FakeProtector()
            val storeA = DpapiSecretStore(
                file = dir.resolve("Secrets").resolve("Shared.V1.dpapi"),
                purpose = "test",
                protector = protector,
            )
            val storeB = DpapiSecretStore(
                file = dir.resolve("secrets").resolve("shared.v1.dpapi"),
                purpose = "test",
                protector = protector,
            )
            val storeC = DpapiSecretStore(
                file = dir.resolve("SECRETS").resolve("nested").resolve("..").resolve("SHARED.V1.DPAPI"),
                purpose = "test",
                protector = protector,
            )
            assertSame(
                storeA.credentialTransactionLock,
                storeB.credentialTransactionLock,
                "differently capitalized Windows paths to one credential file must share a transaction lock",
            )
            assertSame(
                storeA.credentialTransactionLock,
                storeC.credentialTransactionLock,
                "case aliases combined with normalization must share a transaction lock",
            )
        } finally {
            deleteRecursively(dir)
        }
    }

    private companion object {
        val WORKER_VALUE = Regex("""worker-\d+-value-\d+(?:-z*)?""")
    }
}
