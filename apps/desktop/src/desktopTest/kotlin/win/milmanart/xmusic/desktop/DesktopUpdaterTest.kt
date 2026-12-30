package win.milmanart.xmusic.desktop

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.desktop.update.FeedLocation
import win.milmanart.xmusic.desktop.update.ResolvedUpdateFeed
import win.milmanart.xmusic.desktop.update.UpdateFailureException
import win.milmanart.xmusic.desktop.update.UpdateFailureKind
import win.milmanart.xmusic.desktop.update.UpdateFeedResolution
import win.milmanart.xmusic.desktop.update.UpdateFeedResolver
import win.milmanart.xmusic.desktop.update.UpdateManifest
import win.milmanart.xmusic.desktop.update.UpdateManifestCodec
import win.milmanart.xmusic.desktop.update.UpdateRuntime
import win.milmanart.xmusic.desktop.update.UpdateTransport
import win.milmanart.xmusic.desktop.update.updateFailureMessage
import win.milmanart.xmusic.update.State as UpdateState
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class DesktopUpdaterTest {
    private data class SignedFeed(val key: TestSigningKey, val manifest: UpdateManifest, val raw: ByteArray, val sigBytes: ByteArray)

    private fun signedFeed(version: String = "9.9.9"): SignedFeed {
        val key = TestSigningKey.generate()
        val zip = TestZips.validUpdateZip(version)
        val manifest = TestZips.manifestFor(version, zip)
        val raw = TestZips.encodeManifest(manifest)
        val sigBytes = (key.sign(raw).joinToString("") { "%02x".format(it) } + "\n").toByteArray()
        return SignedFeed(key, manifest, raw, sigBytes)
    }

    private class FakeTransport(
        private val manifestRaw: ByteArray? = null,
        private val manifestSig: ByteArray? = null,
        private val fetchBlocker: (() -> Unit)? = null,
        private val failure: UpdateFailureKind? = null,
    ) : UpdateTransport {
        val manifestFetches = AtomicInteger()
        val signatureFetches = AtomicInteger()
        override fun fetchBytes(source: FeedLocation, name: String, maxBytes: Int, timeoutMs: Int): ByteArray {
            fetchBlocker?.invoke()
            failure?.let { throw UpdateFailureException(it) }
            return when (name) {
                "latest.json" -> {
                    manifestFetches.incrementAndGet()
                    manifestRaw ?: throw UpdateFailureException(UpdateFailureKind.NETWORK)
                }
                "latest.json.sig" -> {
                    signatureFetches.incrementAndGet()
                    manifestSig ?: throw UpdateFailureException(UpdateFailureKind.NETWORK)
                }
                else -> throw UpdateFailureException(UpdateFailureKind.NETWORK)
            }
        }
        override fun download(
            source: FeedLocation,
            name: String,
            maxBytes: Long,
            expectedSize: Long,
            timeoutMs: Int,
            sink: (ByteArray, Int) -> Unit,
            onProgress: (Long, Long) -> Unit,
        ) {
            throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
        }
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-updater-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private fun explicitFeed(manifest: SignedFeed): ResolvedUpdateFeed =
        ResolvedUpdateFeed(FeedLocation.Local(Files.createTempDirectory("xmusic-feed-")), manifest.key.publicKeyHex, true)

    private fun updaterWithFeed(
        profileDir: Path,
        manifest: SignedFeed,
        transport: UpdateTransport,
        clockMs: () -> Long = { 1_000_000L },
        startupDelayMs: Long = DesktopUpdater.STARTUP_DELAY_MS,
        checkEveryMs: Long = DesktopUpdater.CHECK_EVERY_MS,
    ): DesktopUpdater = DesktopUpdater(
        profileDir = profileDir,
        prefs = UpdateMapPrefs(),
        currentVersion = "0.5.0-unified",
        installedTarget = null,
        autoDetectInstalled = false,
        feedConfig = explicitFeed(manifest),
        transport = transport,
        relaunch = null,
        smoke = false,
        env = emptyMap(),
        clockMs = clockMs,
        startupDelayMs = startupDelayMs,
        checkEveryMs = checkEveryMs,
    )

    @Test
    fun manifestSignatureAndFieldCapsAreStrict() {
        val signed = signedFeed()
        val parsed = UpdateManifestCodec.verifyAndParse(signed.raw, signed.sigBytes, signed.key.publicKeyHex)
        assertEquals("9.9.9", parsed.version)
        assertEquals(signed.manifest.file, parsed.file)
        assertEquals(signed.manifest.size, parsed.size)
        assertEquals(signed.manifest.sha256, parsed.sha256)
        assertEquals("Russian notes", parsed.notes)
        assertEquals("English notes", parsed.notesEn)

        // Tampered exact bytes and foreign keys must fail the signature check.
        val tampered = signed.raw.copyOf()
        tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 0x01).toByte()
        assertEquals(
            UpdateFailureKind.BAD_SIGNATURE,
            assertFailsWith<UpdateFailureException> {
                UpdateManifestCodec.verifyAndParse(tampered, signed.sigBytes, signed.key.publicKeyHex)
            }.kind,
        )
        val foreign = signedFeed()
        assertEquals(
            UpdateFailureKind.BAD_SIGNATURE,
            assertFailsWith<UpdateFailureException> {
                UpdateManifestCodec.verifyAndParse(signed.raw, signed.sigBytes, foreign.key.publicKeyHex)
            }.kind,
        )
        assertFailsWith<UpdateFailureException> {
            UpdateManifestCodec.verifyAndParse(signed.raw, ByteArray(4097) { 'a'.code.toByte() }, signed.key.publicKeyHex)
        }
        assertEquals(
            UpdateFailureKind.MANIFEST_TOO_LARGE,
            assertFailsWith<UpdateFailureException> {
                UpdateManifestCodec.verifyAndParse(ByteArray(256 * 1024 + 1), byteArrayOf(), signed.key.publicKeyHex)
            }.kind,
        )

        fun signedRaw(manifest: UpdateManifest): Pair<ByteArray, ByteArray> {
            val raw = TestZips.encodeManifest(manifest)
            val sig = (signed.key.sign(raw).joinToString("") { "%02x".format(it) }).toByteArray()
            return raw to sig
        }
        fun expectKind(kind: UpdateFailureKind, manifest: UpdateManifest) {
            val (raw, sig) = signedRaw(manifest)
            assertEquals(
                kind,
                assertFailsWith<UpdateFailureException> {
                    UpdateManifestCodec.verifyAndParse(raw, sig, signed.key.publicKeyHex)
                }.kind,
            )
        }
        val base = signed.manifest
        expectKind(UpdateFailureKind.BAD_VERSION, base.copy(version = "v1.2.3"))
        expectKind(UpdateFailureKind.BAD_VERSION, base.copy(version = "1"))
        expectKind(UpdateFailureKind.BAD_VERSION, base.copy(version = "1.2.3.4.5"))
        expectKind(UpdateFailureKind.BAD_FILE, base.copy(file = "../x.zip"))
        expectKind(UpdateFailureKind.BAD_FILE, base.copy(file = "dir/x.zip"))
        expectKind(UpdateFailureKind.BAD_FILE, base.copy(file = "x.exe"))
        expectKind(UpdateFailureKind.BAD_FILE, base.copy(file = "x..zip"))
        expectKind(UpdateFailureKind.BAD_FILE, base.copy(file = "CON.zip"))
        expectKind(UpdateFailureKind.BAD_SIZE, base.copy(size = 0))
        expectKind(UpdateFailureKind.BAD_SIZE, base.copy(size = 351L * 1024 * 1024))
        expectKind(UpdateFailureKind.BAD_SHA, base.copy(sha256 = "abc"))
        expectKind(UpdateFailureKind.BAD_MANIFEST, base.copy(notes = "n".repeat(4001)))
        expectKind(UpdateFailureKind.BAD_MANIFEST, base.copy(notesEn = "n".repeat(4001)))

        val normalized = UpdateManifestCodec.validate(
            base.copy(sha256 = base.sha256.uppercase(), notes = "  note  ", notesEn = "  what  "),
        )
        assertEquals(base.sha256, normalized.sha256)
        assertEquals("note", normalized.notes)
        assertEquals("what", normalized.notesEn)
    }

    @Test
    fun versionComparisonOffersOnlyNewerCompatibleVersions() {
        assertTrue(UpdateManifestCodec.isNewer("0.10.0", "0.9.9"))
        assertTrue(UpdateManifestCodec.isNewer("0.5.1", "0.5.0-unified"))
        assertTrue(UpdateManifestCodec.isNewer("0.6.0", "0.5.0-unified"))
        assertFalse(UpdateManifestCodec.isNewer("0.5.0", "0.5.0-unified"))
        assertFalse(UpdateManifestCodec.isNewer("0.5.0", "0.5.0"))
        assertFalse(UpdateManifestCodec.isNewer("v9.9.9", "0.5.0"))
        assertFalse(UpdateManifestCodec.isNewer("9.9.9", "dev"))
    }

    @Test
    fun feedResolverHonorsExplicitOverridesAndRejectsUnsafeUrls() {
        val dir = tempDir()
        try {
            val default = UpdateFeedResolver.resolve(dir, env = emptyMap())
            val defaultResolved = assertIs<UpdateFeedResolution.Resolved>(default).config
            assertFalse(defaultResolved.explicitOverride)
            assertEquals(FeedLocation.Http(UpdateFeedResolver.DEFAULT_FEED_URL), defaultResolved.location)
            assertEquals(UpdateFeedResolver.PUBLIC_KEY_HEX, defaultResolved.publicKeyHex)

            val feedDir = dir.resolve("local-feed")
            Files.createDirectories(feedDir)
            val envResolved = assertIs<UpdateFeedResolution.Resolved>(
                UpdateFeedResolver.resolve(dir, env = mapOf(UpdateFeedResolver.ENV_FEED to feedDir.toString())),
            ).config
            assertTrue(envResolved.explicitOverride)
            assertEquals(FeedLocation.Local(feedDir.toAbsolutePath().normalize()), envResolved.location)

            val loopback = assertIs<UpdateFeedResolution.Resolved>(
                UpdateFeedResolver.resolve(dir, env = mapOf(UpdateFeedResolver.ENV_FEED to "http://127.0.0.1:8123/updates")),
            ).config
            assertEquals(FeedLocation.Http("http://127.0.0.1:8123/updates"), loopback.location)

            val fileFeed = dir.resolve("update_feed.txt")
            Files.writeString(fileFeed, "https://example.test/updates/windows/\n", Charsets.UTF_8)
            val fileResolved = assertIs<UpdateFeedResolution.Resolved>(
                UpdateFeedResolver.resolve(dir, env = emptyMap()),
            ).config
            assertTrue(fileResolved.explicitOverride)
            assertEquals(FeedLocation.Http("https://example.test/updates/windows"), fileResolved.location)

            // Environment wins over the profile file.
            val envWins = assertIs<UpdateFeedResolution.Resolved>(
                UpdateFeedResolver.resolve(
                    dir,
                    env = mapOf(UpdateFeedResolver.ENV_FEED to "https://env.test/feed"),
                ),
            ).config
            assertEquals(FeedLocation.Http("https://env.test/feed"), envWins.location)

            // Non-loopback HTTP, userinfo, query/fragment and traversal are rejected.
            for (bad in listOf(
                "http://example.com/feed",
                "http://localhost.evil.test/feed",
                "https://user:pass@example.com/feed",
                "https://example.com/feed?x=1",
                "https://example.com/feed#frag",
                "https://example.com/../feed",
                "file://remote-host/feed",
                "relative/path",
                "",
            )) {
                assertNull(UpdateFeedResolver.parseLocation(bad), "must reject feed override '$bad'")
            }
            assertIs<UpdateFeedResolution.InvalidOverride>(
                UpdateFeedResolver.resolve(dir, env = mapOf(UpdateFeedResolver.ENV_FEED to "http://example.com/feed")),
            )
            // Blank feed file is ignored (default feed remains).
            Files.writeString(fileFeed, "   \n", Charsets.UTF_8)
            val afterBlank = assertIs<UpdateFeedResolution.Resolved>(
                UpdateFeedResolver.resolve(dir, env = emptyMap()),
            ).config
            assertFalse(afterBlank.explicitOverride)
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun installedLayoutDetectionRequiresVersionedAppRootLauncherAndCurrentJson() {
        val dir = tempDir()
        try {
            val devCwd = dir.resolve("checkout").resolve("apps")
            Files.createDirectories(devCwd)
            assertNull(
                UpdateRuntime.detectInstalledTarget(cwd = devCwd, javaHome = null, overrideRoot = null, osName = "Linux"),
                "dev checkout is never an installed layout",
            )

            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version)
            val appCwd = root.resolve("versions").resolve(version).resolve("app")
            val detected = assertNotNull(
                UpdateRuntime.detectInstalledTarget(cwd = appCwd, javaHome = null, overrideRoot = null, osName = "Linux"),
            )
            assertEquals(root.toAbsolutePath().normalize(), detected.root)
            assertEquals(version, detected.runningVersion)
            assertTrue(UpdateRuntime.isInstalledLayout(root, version))

            Files.delete(root.resolve("xMusic.exe"))
            assertNull(
                UpdateRuntime.detectInstalledTarget(cwd = appCwd, javaHome = null, overrideRoot = null, osName = "Linux"),
                "missing root xMusic.exe is not an installed layout",
            )
            Files.write(root.resolve("xMusic.exe"), "launcher".toByteArray())
            Files.delete(root.resolve("current.json"))
            assertNull(
                UpdateRuntime.detectInstalledTarget(cwd = appCwd, javaHome = null, overrideRoot = null, osName = "Linux"),
                "missing current.json is not an installed layout",
            )
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun devCheckoutReportsUnavailableHonestlyWithoutOverrideUnlessExplicitOverride() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val profile = dir.resolve("profile")
            Files.createDirectories(profile)
            val transport = FakeTransport()
            val dev = DesktopUpdater(
                profileDir = profile,
                prefs = UpdateMapPrefs(),
                currentVersion = "0.5.0-unified",
                installedTarget = null,
                autoDetectInstalled = false,
                transport = transport,
                env = emptyMap(),
                smoke = false,
            )
            val capability = assertIs<FeatureState.Unavailable>(dev.capabilityState())
            assertTrue(capability.message.contains("dev", ignoreCase = true), capability.message)
            dev.start()
            assertTrue(dev.isStarted)
            dev.onForeground()
            dev.checkNow(true)
            assertEquals(0, transport.manifestFetches.get(), "dev checkout must not contact the feed")
            assertTrue(dev.ui.value.checkMessage.orEmpty().contains("dev", ignoreCase = true))
            dev.install()
            assertEquals(0, transport.manifestFetches.get())
            dev.close()
            assertTrue(dev.closeAndJoin())
            assertTrue(dev.isClosed)
            dev.close()
            assertTrue(dev.closeAndJoin())
            dev.start()
            dev.checkNow(true)
            assertEquals(0, transport.manifestFetches.get(), "closed updater must not restart")

            // Explicit override enables checks even in a dev checkout (local/loopback test support).
            val override = DesktopUpdater(
                profileDir = profile,
                prefs = UpdateMapPrefs(),
                currentVersion = "0.5.0-unified",
                installedTarget = null,
                autoDetectInstalled = false,
                feedConfig = ResolvedUpdateFeed(FeedLocation.Local(dir), "00".repeat(32), explicitOverride = true),
                transport = FakeTransport(),
                env = emptyMap(),
                smoke = false,
            )
            assertIs<FeatureState.Ready>(override.capabilityState())
            assertTrue(override.closeAndJoin())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun feedFileOverrideEnablesDevChecksAndInvalidOverrideIsReportedSafely() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val profile = dir.resolve("profile")
            Files.createDirectories(profile)
            val feed = signedFeed("9.9.9")
            val transport = FakeTransport(feed.raw, feed.sigBytes)
            Files.writeString(profile.resolve(UpdateFeedResolver.FEED_FILE_NAME), dir.toString(), Charsets.UTF_8)
            val updater = DesktopUpdater(
                profileDir = profile,
                prefs = UpdateMapPrefs(),
                currentVersion = "0.5.0-unified",
                installedTarget = null,
                autoDetectInstalled = false,
                transport = transport,
                env = emptyMap(),
                smoke = false,
                clockMs = { 1_000_000L },
                feedPublicKeyHex = feed.key.publicKeyHex,
            )
            updater.checkNow(true)
            assertTrue(awaitTrue { !updater.isChecking }, "check should finish")
            assertEquals(1, transport.manifestFetches.get())
            assertEquals(UpdateState.AVAILABLE, updater.ui.value.state)
            assertEquals("9.9.9", updater.ui.value.version)
            assertEquals("Russian notes", updater.ui.value.notes)
            assertEquals("English notes", updater.ui.value.notesEn)
            updater.close()
            assertTrue(updater.closeAndJoin())

            val invalidProfile = dir.resolve("invalid-profile")
            Files.createDirectories(invalidProfile)
            Files.writeString(invalidProfile.resolve(UpdateFeedResolver.FEED_FILE_NAME), "http://remote.example/feed", Charsets.UTF_8)
            val invalidTransport = FakeTransport(feed.raw, feed.sigBytes)
            val invalid = DesktopUpdater(
                profileDir = invalidProfile,
                prefs = UpdateMapPrefs(),
                currentVersion = "0.5.0-unified",
                installedTarget = null,
                autoDetectInstalled = false,
                transport = invalidTransport,
                env = emptyMap(),
                smoke = false,
                feedPublicKeyHex = feed.key.publicKeyHex,
            )
            assertIs<FeatureState.Unavailable>(invalid.capabilityState())
            invalid.checkNow(true)
            assertEquals(0, invalidTransport.manifestFetches.get())
            assertEquals(updateFailureMessage(UpdateFailureKind.INVALID_FEED), invalid.ui.value.checkMessage)
            invalid.close()
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun checkCoalescesConcurrentManualAndAutomaticRequestsAndLocalizesErrors() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val feed = signedFeed("9.9.9")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val transport = FakeTransport(feed.raw, feed.sigBytes, fetchBlocker = {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            })
            val updater = updaterWithFeed(dir, feed, transport)
            updater.checkNow(true)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            updater.checkNow(true)
            updater.checkNow(false)
            release.countDown()
            assertTrue(awaitTrue { !updater.isChecking })
            assertEquals(1, transport.manifestFetches.get(), "concurrent checks must coalesce into one fetch")
            assertEquals(UpdateState.AVAILABLE, updater.ui.value.state)
            assertEquals("9.9.9", updater.ui.value.version)
            updater.close()
            assertTrue(updater.closeAndJoin())

            // A failed check is localized and never offers an update.
            val failing = FakeTransport(failure = UpdateFailureKind.BAD_SIGNATURE)
            val failingUpdater = updaterWithFeed(dir, feed, failing)
            failingUpdater.checkNow(true)
            assertTrue(awaitTrue { !failingUpdater.isChecking && failingUpdater.ui.value.checkMessage != null })
            assertEquals(updateFailureMessage(UpdateFailureKind.BAD_SIGNATURE), failingUpdater.ui.value.checkMessage)
            assertFalse(failingUpdater.ui.value.state == UpdateState.AVAILABLE)
            assertNull(failingUpdater.currentManifest)
            failingUpdater.close()
            assertTrue(failingUpdater.closeAndJoin())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun foregroundChecksAreThrottledTo600sButManualChecksOverride() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val feed = signedFeed("9.9.9")
            val transport = FakeTransport(feed.raw, feed.sigBytes)
            val clock = AtomicLong(1_000_000L)
            val updater = updaterWithFeed(
                dir,
                feed,
                transport,
                clockMs = { clock.get() },
                startupDelayMs = 60_000L,
            )
            updater.start()
            updater.onForeground()
            delay(80)
            assertEquals(0, transport.manifestFetches.get(), "foreground check is throttled right after start")

            clock.set(1_600_000L)
            updater.onForeground()
            assertTrue(awaitTrue { transport.manifestFetches.get() == 1 && !updater.isChecking })
            assertEquals(1, transport.manifestFetches.get())

            clock.set(1_600_001L)
            updater.onForeground()
            delay(80)
            assertEquals(1, transport.manifestFetches.get(), "600 s throttle blocks another foreground check")

            updater.checkNow(true)
            assertTrue(awaitTrue { transport.manifestFetches.get() == 2 && !updater.isChecking })
            assertEquals(2, transport.manifestFetches.get(), "user-initiated check bypasses throttle")
            updater.close()
            assertTrue(updater.closeAndJoin())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun schedulerRunsDelayedStartupAndPeriodicChecksAndCloseIsIdempotent() = runBlocking<Unit> {
        assertEquals(3_000L, DesktopUpdater.STARTUP_DELAY_MS)
        assertEquals(4L * 60L * 60L * 1000L, DesktopUpdater.CHECK_EVERY_MS)
        assertEquals(600_000L, DesktopUpdater.FOREGROUND_GAP_MS)

        val dir = tempDir()
        try {
            val feed = signedFeed("9.9.9")
            val transport = FakeTransport(feed.raw, feed.sigBytes)
            val updater = updaterWithFeed(
                dir,
                feed,
                transport,
                startupDelayMs = 1_000L,
                checkEveryMs = 200L,
            )
            updater.start()
            updater.start()
            assertEquals(0, transport.manifestFetches.get(), "startup check must be delayed")
            assertTrue(awaitTrue(5_000) { transport.manifestFetches.get() >= 1 }, "startup check should run")
            assertTrue(awaitTrue(5_000) { transport.manifestFetches.get() >= 2 }, "periodic check should run")
            updater.close()
            updater.close()
            assertTrue(updater.closeAndJoin())
            val countAfterClose = transport.manifestFetches.get()
            delay(350)
            assertEquals(countAfterClose, transport.manifestFetches.get(), "closed scheduler must stop checking")
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun smokeUpdaterPerformsNoIoOrNetworkAndInstallWithoutTargetIsSafeError() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val profile = dir.resolve("missing-profile")
            val transport = FakeTransport(failure = UpdateFailureKind.NETWORK)
            val smoke = DesktopUpdater(
                profileDir = profile,
                prefs = UpdateMapPrefs(),
                installedTarget = null,
                autoDetectInstalled = false,
                transport = transport,
                smoke = true,
                env = mapOf(UpdateFeedResolver.ENV_FEED to "http://127.0.0.1:1/feed"),
            )
            smoke.start()
            smoke.checkNow(true)
            smoke.install()
            smoke.onForeground()
            assertFalse(Files.exists(profile), "smoke updater must not create/touch profile files")
            assertEquals(0, transport.manifestFetches.get())
            assertEquals(UpdateState.IDLE, smoke.ui.value.state)
            assertTrue(smoke.closeAndJoin())
            assertTrue(smoke.isClosed)

            // Dev override can check but installing without an installed layout reports ERROR safely.
            val feed = signedFeed("9.9.9")
            val devWithFeed = updaterWithFeed(dir, feed, FakeTransport(feed.raw, feed.sigBytes))
            devWithFeed.checkNow(true)
            assertTrue(awaitTrue { !devWithFeed.isChecking && devWithFeed.ui.value.state == UpdateState.AVAILABLE })
            devWithFeed.install()
            assertTrue(awaitTrue { devWithFeed.ui.value.state == UpdateState.ERROR })
            assertEquals(updateFailureMessage(UpdateFailureKind.NOT_INSTALLED), devWithFeed.ui.value.error)
            devWithFeed.close()
            assertTrue(devWithFeed.closeAndJoin())
        } finally {
            deleteTree(dir)
        }
    }
}
