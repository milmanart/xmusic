package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.tr
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.prefs.AbstractPreferences
import java.util.prefs.BackingStoreException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopFolderSettingsTest {
    private class FakeProtector : SecretProtector {
        val failProtect = AtomicBoolean(false)
        var protectCalls = 0
        var lastEntropy: ByteArray? = null
        var lastDescription: String? = null

        override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
            protectCalls++
            lastEntropy = entropy.copyOf()
            lastDescription = description
            if (failProtect.get()) throw IllegalStateException("simulated protector failure")
            val key = sha256(entropy)
            val out = ByteArray(MAGIC.size + plain.size + TAG)
            MAGIC.copyInto(out)
            for (i in plain.indices) {
                out[MAGIC.size + i] = (plain[i].toInt() xor key[i % key.size].toInt()).toByte()
            }
            val sum = tag(plain)
            for (i in 0 until TAG) out[MAGIC.size + plain.size + i] = (sum shr (8 * i)).toByte()
            return out
        }

        override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
            if (blob.size < MAGIC.size + TAG || !blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                throw IllegalArgumentException("bad blob")
            }
            val key = sha256(entropy)
            val plainSize = blob.size - MAGIC.size - TAG
            val body = blob.copyOfRange(MAGIC.size, MAGIC.size + plainSize)
            for (i in body.indices) body[i] = (body[i].toInt() xor key[i % key.size].toInt()).toByte()
            val expected = tag(body)
            var actual = 0
            for (i in 0 until TAG) actual = actual or ((blob[MAGIC.size + plainSize + i].toInt() and 0xFF) shl (8 * i))
            if (actual != expected) throw IllegalArgumentException("wrong purpose or tampered blob")
            return body
        }

        private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

        private fun tag(plain: ByteArray): Int {
            var hash = 0x1F123BB5
            for (b in plain) hash = (hash * 31) xor (b.toInt() and 0xFF)
            return hash
        }

        companion object {
            private val MAGIC = "FAKE1".toByteArray(Charsets.US_ASCII)
            private const val TAG = 4
        }
    }

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    private fun tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

    private object LocalAccess : MusicFileSystem {
        override fun validateRoot(root: Path, forbiddenRoots: List<Path>): ValidatedRoot {
            val canonical = root.toRealPath()
            return ValidatedRoot(canonical, emptyList(), 7L)
        }
        override fun attributes(path: Path): PathAttributes? = null
        override fun listDirectory(directory: Path): List<String>? = null
        override fun stamp(path: Path): FileStamp? = null
        override fun copyVerified(
            validatedRoot: ValidatedRoot,
            directoryStamps: Map<String, FileStamp>,
            sourcePath: Path,
            expectedFileStamp: FileStamp,
            part: Path,
            limit: Long,
            freeSpace: (Path) -> Long,
            stillCurrent: () -> Boolean,
            checkCancelled: () -> Unit,
        ): Long = 0L
    }

    private fun newSettings(
        base: Path,
        protector: SecretProtector,
        prefsFile: Path = base.resolve("profile").resolve("prefs.json"),
        access: MusicFileSystem = WindowsMusicFileAccess(),
    ): Pair<DesktopFolderSettings, FilePrefs> {
        Files.createDirectories(prefsFile.parent)
        val prefs = FilePrefs(prefsFile)
        return DesktopFolderSettings(
            prefs,
            protector,
            independentRevocation = MemoryFolderRevocationPersistence(),
            access = access,
        ) to prefs
    }

    @Test
    fun roundTripProtectsRootPersistsNetworkAndUsesSeparateEntropy() {
        val base = tempDir("xmusic-folder-settings-")
        val folder = tempDir("xmusic-folder-music-")
        try {
            val canonical = folder.toRealPath()
            val protector = FakeProtector()
            val (settings, prefs) = newSettings(base, protector)

            val initial = settings.load()
            assertNull(initial.root)
            assertTrue(initial.allowNetwork)
            assertFalse(initial.blocked)
            assertFalse(settings.sessionOnly)
            assertNull(settings.lastError)
            assertNull(settings.notice)

            assertTrue(settings.save(FolderConfig(root = canonical, allowNetwork = false)))
            assertEquals(
                DesktopFolderSettings.ENTROPY_TEXT.toByteArray(Charsets.UTF_8).toList(),
                protector.lastEntropy?.toList(),
            )
            assertEquals("xMusic Music Folder", protector.lastDescription)
            assertEquals("0", prefs.get(DesktopFolderSettings.KEY_NETWORK))
            val encoded = prefs.get(DesktopFolderSettings.KEY_FOLDER)
            assertNotNull(encoded)
            assertFalse(encoded.contains(folder.fileName.toString()))
            assertFalse(encoded.contains(canonical.toString()))

            val prefsFile = base.resolve("profile").resolve("prefs.json")
            val onDisk = Files.readString(prefsFile)
            assertFalse(onDisk.contains(canonical.toString()), "no plaintext path in prefs.json")
            assertFalse(onDisk.contains("xmusic-folder-music-"), "no raw folder name in prefs.json")
            val decoded = Base64.getDecoder().decode(encoded)
            val plain = String(protector.unprotect(decoded, DesktopFolderSettings.ENTROPY), Charsets.UTF_8)
            assertEquals(canonical.toString(), plain)

            // A fresh FilePrefs/settings instance restores the canonical root and network flag.
            val (reloaded, _) = newSettings(base, protector, prefsFile)
            val loaded = reloaded.load()
            assertEquals(canonical, loaded.root)
            assertFalse(loaded.allowNetwork)
            assertFalse(loaded.blocked)
            assertNull(reloaded.lastError)
            assertFalse(reloaded.sessionOnly)

            // Same persisted root may enable the explicit hybrid fallback; both keys persist.
            assertTrue(reloaded.save(FolderConfig(root = canonical, allowNetwork = true)))
            val persistedAfterToggle = FilePrefs(prefsFile)
            assertEquals("1", persistedAfterToggle.get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals(encoded, persistedAfterToggle.get(DesktopFolderSettings.KEY_FOLDER))
            val (again, _) = newSettings(base, protector, prefsFile)
            val afterToggle = again.load()
            assertEquals(canonical, afterToggle.root)
            assertTrue(afterToggle.allowNetwork)
            assertFalse(afterToggle.blocked)
            assertFalse(again.sessionOnly)
            assertTrue(again.save(FolderConfig(root = canonical, allowNetwork = false)))
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals(encoded, FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_FOLDER))
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun choosingNewFolderStartsNetworkFlagOffAndKeepsUnrelatedPrefs() {
        val base = tempDir("xmusic-folder-settings-")
        val first = tempDir("xmusic-folder-a-")
        val second = tempDir("xmusic-folder-b-")
        try {
            val protector = FakeProtector()
            val (settings, prefs) = newSettings(base, protector)
            prefs.put("ui.theme", "dark")
            assertTrue(settings.save(FolderConfig(first.toRealPath(), allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(first.toRealPath(), allowNetwork = true)))
            assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals("dark", prefs.get("ui.theme"))

            // A different root is a newly chosen folder: starts at "0" even if the caller passed true.
            val oldEncoded = prefs.get(DesktopFolderSettings.KEY_FOLDER)
            assertTrue(settings.save(FolderConfig(second.toRealPath(), allowNetwork = true)))
            assertEquals("0", prefs.get(DesktopFolderSettings.KEY_NETWORK))
            assertTrue(oldEncoded != prefs.get(DesktopFolderSettings.KEY_FOLDER))
            assertEquals("dark", prefs.get("ui.theme"))
            val reloaded = newSettings(base, protector).first.load()
            assertEquals(second.toRealPath(), reloaded.root)
            assertFalse(reloaded.allowNetwork)

            // Invalid/unsafe roots are rejected without overwriting the persisted pair.
            val before = prefs.snapshot()
            assertFalse(settings.save(FolderConfig(root = java.nio.file.Paths.get("relative\\music"), allowNetwork = false)))
            assertEquals(FolderSettingsError.INVALID_ROOT, settings.lastError)
            assertEquals(
                tr("Не удалось сохранить настройку", "Could not save setting"),
                settings.notice,
            )
            assertFalse(
                settings.save(
                    FolderConfig(root = java.nio.file.Paths.get(second.toString(), "..", "evil"), allowNetwork = false),
                ),
            )
            assertEquals(before, prefs.snapshot())
        } finally {
            deleteRecursively(base)
            deleteRecursively(first)
            deleteRecursively(second)
        }
    }

    @Test
    fun malformedOrUnreadableSavedBlobIsBlockedNeverUnset() {
        val base = tempDir("xmusic-folder-settings-")
        val folder = tempDir("xmusic-folder-music-")
        try {
            val protector = FakeProtector()
            val prefsFile = base.resolve("profile").resolve("prefs.json")
            Files.createDirectories(prefsFile.parent)
            val prefs = FilePrefs(prefsFile)
            val settings = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())

            // Invalid base64, with network key even "1": must be BLOCKED, not network-only mode.
            prefs.put(DesktopFolderSettings.KEY_FOLDER, "!!!not-base64!!!")
            prefs.put(DesktopFolderSettings.KEY_NETWORK, "1")
            val malformed = settings.load()
            assertEquals(null, malformed.root)
            assertTrue(malformed.blocked)
            assertFalse(malformed.allowNetwork)
            assertEquals(FolderSettingsError.SAVED_BLOB_UNREADABLE, settings.lastError)
            assertTrue(settings.blocked)
            // Only a user action re-enables it.
            assertEquals(malformed, settings.load())

            // Random/foreign/tampered ciphertext is blocked.
            for (badBlob in listOf(
                ByteArray(0),
                byteArrayOf(1, 2, 3, 4),
                protector.protect("not a path".toByteArray(), "wrong entropy".toByteArray(), "x"),
            )) {
                prefs.put(DesktopFolderSettings.KEY_FOLDER, Base64.getEncoder().encodeToString(badBlob))
                val fresh = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())
                val result = fresh.load()
                assertTrue(result.blocked)
                assertNull(result.root)
                assertEquals(FolderSettingsError.SAVED_BLOB_UNREADABLE, fresh.lastError)
            }

            // Oversized encoded value is rejected before decoding.
            prefs.put(DesktopFolderSettings.KEY_FOLDER, "A".repeat(DesktopFolderSettings.MAX_ENCODED_CHARS + 8))
            val oversizedSettings = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())
            val oversized = oversizedSettings.load()
            assertTrue(oversized.blocked)
            assertEquals(FolderSettingsError.SAVED_BLOB_UNREADABLE, oversizedSettings.lastError)

            // Encrypted invalid UTF-8 is blocked.
            val invalidUtf8 = protector.protect(
                byteArrayOf(0xC3.toByte(), 0x28),
                DesktopFolderSettings.ENTROPY,
                DesktopFolderSettings.DESCRIPTION,
            )
            prefs.put(DesktopFolderSettings.KEY_FOLDER, Base64.getEncoder().encodeToString(invalidUtf8))
            assertTrue(DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence()).load().blocked)

            // Encrypted path traversal/ADS/relative forms are blocked.
            for (unsafe in listOf("relative\\folder", "C:\\music\\..\\secret", "C:\\music:ads", "\\\\server\\share")) {
                val blob = protector.protect(unsafe.toByteArray(Charsets.UTF_8), DesktopFolderSettings.ENTROPY, DesktopFolderSettings.DESCRIPTION)
                prefs.put(DesktopFolderSettings.KEY_FOLDER, Base64.getEncoder().encodeToString(blob))
                val result = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence()).load()
                assertTrue(result.blocked, "unsafe path must block: $unsafe")
                assertNull(result.root)
            }

            // Encrypted safe path that no longer exists/validates is blocked too (never silently unset).
            val missingBlob = protector.protect(
                base.resolve("missing-folder").toString().toByteArray(Charsets.UTF_8),
                DesktopFolderSettings.ENTROPY,
                DesktopFolderSettings.DESCRIPTION,
            )
            prefs.put(DesktopFolderSettings.KEY_FOLDER, Base64.getEncoder().encodeToString(missingBlob))
            val missing = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())
            val missingConfig = missing.load()
            assertTrue(missingConfig.blocked)
            assertNull(missingConfig.root)
            assertEquals(FolderSettingsError.INVALID_ROOT, missing.lastError)

            // A valid user save re-enables a previously blocked root.
            assertTrue(settings.save(FolderConfig(folder.toRealPath(), allowNetwork = false)))
            assertFalse(settings.blocked)
            assertNull(settings.lastError)
            val restored = settings.load()
            assertEquals(folder.toRealPath(), restored.root)
            assertFalse(restored.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun protectFailurePermitsSessionOnlyUseAndNeverSelectsNetworkOnly() {
        val base = tempDir("xmusic-folder-settings-")
        val first = tempDir("xmusic-folder-a-")
        val second = tempDir("xmusic-folder-b-")
        try {
            val protector = FakeProtector()
            val (settings, prefs) = newSettings(base, protector)
            val canonicalFirst = first.toRealPath()
            val canonicalSecond = second.toRealPath()

            // No persisted value yet + protection failure: session root is usable, never null/network-only.
            protector.failProtect.set(true)
            assertFalse(settings.save(FolderConfig(canonicalFirst, allowNetwork = false)))
            assertTrue(settings.sessionOnly)
            assertEquals(FolderSettingsError.PROTECT_FAILED, settings.lastError)
            assertEquals(
                tr("Папка только для этого сеанса", "Folder for this session only"),
                settings.notice,
            )
            assertNull(prefs.get(DesktopFolderSettings.KEY_FOLDER))
            assertNull(prefs.get(DesktopFolderSettings.KEY_NETWORK))
            val session = settings.load()
            assertEquals(canonicalFirst, session.root)
            assertFalse(session.allowNetwork)
            assertFalse(session.blocked)

            // Protect works: persists first. Then a protect failure for a new folder keeps the old persisted
            // setting on disk while the current session uses the new folder.
            protector.failProtect.set(false)
            assertTrue(settings.save(FolderConfig(canonicalFirst, allowNetwork = false)))
            assertFalse(settings.sessionOnly)
            val persistedBlob = prefs.get(DesktopFolderSettings.KEY_FOLDER)
            protector.failProtect.set(true)
            assertFalse(settings.save(FolderConfig(canonicalSecond, allowNetwork = true)))
            assertTrue(settings.sessionOnly)
            assertEquals(FolderSettingsError.PROTECT_FAILED, settings.lastError)
            assertEquals(
                tr("Папка только для этого сеанса", "Folder for this session only"),
                settings.notice,
            )
            assertEquals(persistedBlob, prefs.get(DesktopFolderSettings.KEY_FOLDER))
            val sessionSecond = settings.load()
            assertEquals(canonicalSecond, sessionSecond.root)
            assertTrue(sessionSecond.allowNetwork)
            assertFalse(sessionSecond.blocked)

            // A fresh process restores the previously persisted first folder (no plaintext fallback).
            val restarted = newSettings(base, protector).first
            val restored = restarted.load()
            assertEquals(canonicalFirst, restored.root)
            assertFalse(restored.allowNetwork)
            assertFalse(restarted.sessionOnly)

            // Recovery: protecting again persists and clears the session-only notice.
            protector.failProtect.set(false)
            assertTrue(settings.save(FolderConfig(canonicalSecond, allowNetwork = false)))
            assertFalse(settings.sessionOnly)
            assertNull(settings.lastError)
            assertNull(settings.notice)
            assertEquals(canonicalSecond, newSettings(base, protector).first.load().root)
        } finally {
            deleteRecursively(base)
            deleteRecursively(first)
            deleteRecursively(second)
        }
    }

    @Test
    fun failedWriteIsSurfacedAndKeepsSessionRoot() {
        val base = tempDir("xmusic-folder-settings-")
        val folder = tempDir("xmusic-folder-music-")
        try {
            val protector = FakeProtector()
            val blockedTarget = base.resolve("blocked-prefs")
            Files.createDirectories(blockedTarget.resolve("child"))
            Files.writeString(blockedTarget.resolve("child").resolve("x.txt"), "x")
            val prefs = FilePrefs(blockedTarget)
            val settings = DesktopFolderSettings(prefs, protector, MemoryFolderRevocationPersistence())
            val canonical = folder.toRealPath()

            assertFalse(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertEquals(FolderSettingsError.WRITE_FAILED, settings.lastError)
            assertEquals(
                tr("Не удалось сохранить настройку", "Could not save setting"),
                settings.notice,
            )
            assertTrue(settings.sessionOnly)
            assertTrue(Files.isDirectory(blockedTarget), "prefs target must stay untouched")
            val session = settings.load()
            assertEquals(canonical, session.root)
            assertFalse(session.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun clearRemovesBothKeysAndFailedClearDisablesScansInMemory() {
        val base = tempDir("xmusic-folder-settings-")
        val folder = tempDir("xmusic-folder-music-")
        try {
            val protector = FakeProtector()
            val prefsFile = base.resolve("profile").resolve("prefs.json")
            val (settings, prefs) = newSettings(base, protector, prefsFile)
            prefs.put("ui.theme", "dark")
            val canonical = folder.toRealPath()
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK))
            assertNotNull(prefs.get(DesktopFolderSettings.KEY_FOLDER))

            assertTrue(settings.clear())
            assertNull(prefs.get(DesktopFolderSettings.KEY_FOLDER))
            assertNull(prefs.get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals("dark", prefs.get("ui.theme"))
            val cleared = settings.load()
            assertNull(cleared.root)
            assertTrue(cleared.allowNetwork)
            assertFalse(cleared.blocked)
            assertFalse(settings.sessionOnly)
            assertNull(settings.lastError)
            assertNull(settings.notice)
            val freshFile = FilePrefs(prefsFile)
            assertNull(freshFile.get(DesktopFolderSettings.KEY_FOLDER))
            assertNull(freshFile.get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals("dark", freshFile.get("ui.theme"))
            assertEquals(cleared, DesktopFolderSettings(freshFile, protector, MemoryFolderRevocationPersistence()).load())

            // Failed clear: replace the prefs target with a non-empty directory so the atomic replace fails.
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertNotNull(prefs.get(DesktopFolderSettings.KEY_FOLDER))
            Files.delete(prefsFile)
            Files.createDirectories(prefsFile.resolve("child"))
            Files.writeString(prefsFile.resolve("child").resolve("x.txt"), "x")
            assertFalse(settings.clear())
            assertEquals(FolderSettingsError.CLEAR_FAILED, settings.lastError)
            assertEquals(
                tr("Не удалось сохранить настройку", "Could not save setting"),
                settings.notice,
            )
            assertFalse(settings.sessionOnly)
            assertTrue(settings.blocked)
            val blocked = settings.load()
            assertNull(blocked.root)
            assertFalse(blocked.allowNetwork)
            assertTrue(blocked.blocked)
            // Repeated load keeps scans disabled; only a successful user action clears it.
            assertTrue(settings.load().blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun transactionalConsentWriteFailuresInBothDirectionsDoNotLeakAcrossFlushAndRestart() {
        val base = tempDir("xmusic-folder-tx-")
        val folder = tempDir("xmusic-folder-tx-music-")
        try {
            val prefsFile = base.resolve("profile").resolve("prefs.json")
            val protector = FakeProtector()
            val (settings, prefs) = newSettings(base, protector, prefsFile)
            val canonical = folder.toRealPath()
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertEquals("0", prefs.get(DesktopFolderSettings.KEY_NETWORK))

            // Failed grant: durable "0" stays untouched in memory and on disk; later flush/restart stay disabled.
            prefs.writeFailureForTest = { true }
            assertFalse(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertEquals(FolderSettingsError.WRITE_FAILED, settings.lastError)
            assertNotNull(settings.notice)
            assertFalse(settings.sessionOnly, "an already durable root must stay durable across a failed toggle")
            assertEquals("0", prefs.get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            prefs.writeFailureForTest = null
            assertTrue(prefs.flush())
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertFalse(DesktopFolderSettings(FilePrefs(prefsFile), protector, MemoryFolderRevocationPersistence()).load().allowNetwork)

            // Successful grant, then failed withdrawal: durable grant remains visible until flush, while the
            // withdrawal is queued fail-closed and wins after the next successful flush/restart.
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK))
            prefs.writeFailureForTest = { true }
            assertFalse(settings.withdrawNetworkConsent(canonical))
            assertEquals(FolderSettingsError.WRITE_FAILED, settings.lastError)
            assertNotNull(settings.notice)
            assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK), "durable view stays old until flush")
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertTrue(prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK))
            prefs.writeFailureForTest = null
            assertTrue(prefs.flush())
            assertEquals("0", prefs.get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            val restarted = DesktopFolderSettings(FilePrefs(prefsFile), protector, MemoryFolderRevocationPersistence())
            val restored = restarted.load()
            assertEquals(canonical, restored.root)
            assertFalse(restored.allowNetwork)
            assertFalse(restored.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun failedWithdrawalStaysRevokedAcrossRestartBeforeAnyFlushWhileWritesRemainUnavailable() {
        val base = tempDir("xmusic-folder-revoke-")
        val folder = tempDir("xmusic-folder-revoke-music-")
        try {
            val prefsFile = base.resolve("profile").resolve("prefs.json")
            val protector = FakeProtector()
            val (settings, prefs) = newSettings(base, protector, prefsFile, access = LocalAccess)
            val canonical = folder.toRealPath()
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            prefs.writeFailureForTest = { true }
            assertFalse(settings.withdrawNetworkConsent(canonical))
            // No intervening successful flush: durable prefs still says "1", but the separate tombstone exists.
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertTrue(Files.exists(prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)))

            // Restart while writes remain unavailable: automatic restoration must stay revoked/fail closed.
            val restartedPrefs = FilePrefs(prefsFile)
            restartedPrefs.writeFailureForTest = { true }
            val restarted = DesktopFolderSettings(restartedPrefs, protector, independentRevocation = MemoryFolderRevocationPersistence(), access = LocalAccess)
            val loaded = restarted.load()
            assertEquals(canonical, loaded.root)
            assertFalse(loaded.allowNetwork)
            assertFalse(loaded.blocked)
            assertEquals("1", restartedPrefs.get(DesktopFolderSettings.KEY_NETWORK))

            // A later successful withdrawal flush and a fresh committed grant clear/survive the tombstone correctly.
            prefs.writeFailureForTest = null
            assertTrue(prefs.flush())
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            val afterGrant = newSettings(base, protector, prefsFile, access = LocalAccess).first.load()
            assertEquals(canonical, afterGrant.root)
            assertTrue(afterGrant.allowNetwork)
            assertFalse(afterGrant.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    private class FakeIndependentRevocation : FolderRevocationPersistence {
        private val lock = Any()
        private val revoked = HashSet<String>()
        override fun read(profileKey: String): FolderRevocationState = synchronized(lock) {
            if (profileKey in revoked) FolderRevocationState.REVOKED else FolderRevocationState.NOT_REVOKED
        }
        override fun markRevoked(profileKey: String): Boolean = synchronized(lock) {
            revoked.add(profileKey)
            true
        }
        override fun clearRevoked(profileKey: String): Boolean = synchronized(lock) {
            revoked.remove(profileKey)
            true
        }
        fun keys(): List<String> = synchronized(lock) { revoked.toList() }
    }

    @Test
    fun simultaneousPrefsAndMarkerFailureStillRevokesAcrossObjectRestart() {
        val base = tempDir("xmusic-folder-bothfail-")
        val folder = tempDir("xmusic-folder-bothfail-music-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            var independentFailing = false
            val independentRevoked = HashSet<String>()
            val failingIndependent = object : FolderRevocationPersistence {
                override fun read(profileKey: String): FolderRevocationState =
                    if (profileKey in independentRevoked) FolderRevocationState.REVOKED
                    else FolderRevocationState.NOT_REVOKED
                override fun markRevoked(profileKey: String): Boolean {
                    if (independentFailing) return false
                    independentRevoked.add(profileKey)
                    return true
                }
                override fun clearRevoked(profileKey: String): Boolean {
                    if (independentFailing) return false
                    independentRevoked.remove(profileKey)
                    return true
                }
            }
            val prefs = FilePrefs(prefsFile)
            val settings = DesktopFolderSettings(prefs, protector, failingIndependent, LocalAccess)
            val canonical = folder.toRealPath()
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            independentFailing = true
            prefs.writeFailureForTest = { true }
            settings.revocationMarkerFailureForTest = { true }
            assertFalse(settings.withdrawNetworkConsent(canonical))
            // Both disk writes failed; disk still says "1" and no tombstone exists.
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertFalse(Files.exists(prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)))

            // New settings/FilePrefs objects in the same process (restart without flush) stay revoked.
            val restartedPrefs = FilePrefs(prefsFile)
            restartedPrefs.writeFailureForTest = { true }
            val restarted = DesktopFolderSettings(restartedPrefs, protector, failingIndependent, LocalAccess)
            val loaded = restarted.load()
            assertEquals(canonical, loaded.root)
            assertFalse(loaded.allowNetwork)
            assertFalse(loaded.blocked)
        } finally {
            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun independentRevocationSurvivesProcessRestartWhenPrefsAndMarkerFail() {
        val base = tempDir("xmusic-folder-independent-")
        val folder = tempDir("xmusic-folder-independent-music-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            val independent = FakeIndependentRevocation()
            val prefs = FilePrefs(prefsFile)
            val settings = DesktopFolderSettings(prefs, protector, independent, LocalAccess)
            val canonical = folder.toRealPath()
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))

            prefs.writeFailureForTest = { true }
            settings.revocationMarkerFailureForTest = { true }
            assertFalse(settings.withdrawNetworkConsent(canonical))
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertFalse(Files.exists(prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)))
            assertEquals(1, independent.keys().size, "independent store must durably record revocation")

            // Simulate a fresh process: drop in-memory session invalidation, keep the independent store.
            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            val restartedPrefs = FilePrefs(prefsFile)
            restartedPrefs.writeFailureForTest = { true }
            val restarted = DesktopFolderSettings(restartedPrefs, protector, independent, LocalAccess)
            val loaded = restarted.load()
            assertEquals(canonical, loaded.root)
            assertFalse(loaded.allowNetwork)
            assertFalse(loaded.blocked)

            // A later successful grant clears the independent revocation and restores consent durably.
            prefs.writeFailureForTest = null
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertTrue(independent.keys().isEmpty())
            val afterGrant = DesktopFolderSettings(FilePrefs(prefsFile), protector, independent, LocalAccess).load()
            assertEquals(canonical, afterGrant.root)
            assertTrue(afterGrant.allowNetwork)
        } finally {
            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun savingPreviouslySessionOnlyRootWithConsentPersistsOneInsteadOfReportingSuccessWithZero() {
        val base = tempDir("xmusic-folder-session-save-")
        val folder = tempDir("xmusic-folder-session-save-music-")
        try {
            val prefsFile = base.resolve("profile").resolve("prefs.json")
            val protector = FakeProtector()
            val (settings, _) = newSettings(base, protector, prefsFile, access = LocalAccess)
            val canonical = folder.toRealPath()
            protector.failProtect.set(true)
            assertFalse(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertTrue(settings.sessionOnly)
            protector.failProtect.set(false)

            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertFalse(settings.sessionOnly)
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            val loaded = newSettings(base, protector, prefsFile, access = LocalAccess).first.load()
            assertEquals(canonical, loaded.root)
            assertTrue(loaded.allowNetwork)
            assertFalse(loaded.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    private class FailingReadAfterSyncPreferences : AbstractPreferences(null, "") {
        override fun putSpi(key: String, value: String) = Unit
        override fun getSpi(key: String): String? = throw IllegalStateException("simulated backing read failure")
        override fun removeSpi(key: String) = Unit
        override fun removeNodeSpi() = Unit
        override fun childSpi(name: String): AbstractPreferences = throw UnsupportedOperationException("no children")
        override fun keysSpi(): Array<String> = emptyArray()
        override fun childrenNamesSpi(): Array<String> = emptyArray()
        override fun flushSpi() = Unit
        override fun syncSpi() = Unit
    }

    private class WorkingRevocationPreferences : AbstractPreferences(null, "") {
        private val values = HashMap<String, String>()
        fun stored(key: String): String? = values[key]
        override fun putSpi(key: String, value: String) { values[key] = value }
        override fun getSpi(key: String): String? = values[key]
        override fun removeSpi(key: String) { values.remove(key) }
        override fun removeNodeSpi() = Unit
        override fun childSpi(name: String): AbstractPreferences = throw UnsupportedOperationException("no children")
        override fun keysSpi(): Array<String> = values.keys.toTypedArray()
        override fun childrenNamesSpi(): Array<String> = emptyArray()
        override fun flushSpi() = Unit
        override fun syncSpi() = Unit
    }

    private class FailingFlushPreferences : AbstractPreferences(null, "") {
        private val values = HashMap<String, String>()
        var flushAttempts = 0

        override fun putSpi(key: String, value: String) { values[key] = value }
        override fun getSpi(key: String): String? = values[key]
        override fun removeSpi(key: String) { values.remove(key) }
        override fun removeNodeSpi() = Unit
        override fun childSpi(name: String): AbstractPreferences = throw UnsupportedOperationException("no children")
        override fun keysSpi(): Array<String> = values.keys.toTypedArray()
        override fun childrenNamesSpi(): Array<String> = emptyArray()
        override fun flushSpi() {
            flushAttempts++
            throw BackingStoreException("simulated flush failure")
        }
        override fun syncSpi() { throw BackingStoreException("simulated sync failure") }
    }

    @Test
    fun preferencesRevocationReportsFalseWhenFlushFailsForMarkAndClear() {
        val prefs = FailingFlushPreferences()
        val persistence = PreferencesFolderRevocationPersistence { prefs }

        assertFalse(persistence.markRevoked("profile-key"), "unflushed revocation must not report durable success")
        assertEquals(1, prefs.flushAttempts)
        assertFalse(persistence.clearRevoked("profile-key"), "unflushed clear must not report durable success")
        assertEquals(2, prefs.flushAttempts)
    }

    @Test
    fun preferencesRevocationReadDistinguishesUnavailableStoreFromVerifiedAbsent() {
        val unavailable = FailingFlushPreferences()
        val persistence = PreferencesFolderRevocationPersistence { unavailable }
        assertEquals(
            FolderRevocationState.UNAVAILABLE,
            persistence.read("profile-key"),
            "inaccessible backing store must not be reported as verified NOT_REVOKED",
        )
        val afterSuccessfulSync = PreferencesFolderRevocationPersistence { FailingReadAfterSyncPreferences() }
        assertEquals(
            FolderRevocationState.UNAVAILABLE,
            afterSuccessfulSync.read("profile-key"),
            "successful sync followed by failing get must be UNAVAILABLE, not a defaulted NOT_REVOKED",
        )
        val working = WorkingRevocationPreferences()
        val healthy = PreferencesFolderRevocationPersistence { working }
        assertEquals(
            FolderRevocationState.UNAVAILABLE,
            healthy.read("profile-key"),
            "missing key is not a verified affirmative not-revoked state",
        )
        assertTrue(healthy.clearRevoked("profile-key"), "clear must persist explicit affirmative 0")
        assertEquals("0", working.stored("profile-key"))
        assertEquals(FolderRevocationState.NOT_REVOKED, healthy.read("profile-key"))
        assertTrue(healthy.markRevoked("profile-key"))
        assertEquals(FolderRevocationState.REVOKED, healthy.read("profile-key"))
    }

    @Test
    fun freshProcessUnavailableIndependentStoreFailsClosed() {
        val base = tempDir("xmusic-folder-unavailable-prefs-")
        val folder = tempDir("xmusic-folder-unavailable-music-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            val canonical = folder.toRealPath()
            val settings = newSettings(base, protector, prefsFile, access = LocalAccess).first
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = true)))
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            val unavailable = PreferencesFolderRevocationPersistence { FailingFlushPreferences() }
            val fresh = DesktopFolderSettings(
                FilePrefs(prefsFile),
                protector,
                unavailable,
                LocalAccess,
            ).load()
            assertEquals(canonical, fresh.root)
            assertFalse(fresh.allowNetwork, "fresh process with unavailable independent store must fail closed")
            assertFalse(fresh.blocked)
        } finally {
            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun earlyWithdrawalForSessionOnlyReplacementDoesNotRevokePreviousPersistedFolder() {
        val base = tempDir("xmusic-folder-m5-")
        val folderA = tempDir("xmusic-folder-m5-a-")
        val folderB = tempDir("xmusic-folder-m5-b-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        val marker = prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            val independent = MemoryFolderRevocationPersistence()
            val prefs = FilePrefs(prefsFile)
            val settings = DesktopFolderSettings(prefs, protector, independent, LocalAccess)
            val canonicalA = folderA.toRealPath()
            val canonicalB = folderB.toRealPath()
            assertTrue(settings.save(FolderConfig(canonicalA, allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(canonicalA, allowNetwork = true)))
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            // Failed persistence of B leaves B as a session-only replacement while durable A stays configured.
            protector.failProtect.set(true)
            assertFalse(settings.save(FolderConfig(canonicalB, allowNetwork = true)))
            assertTrue(settings.sessionOnly)
            settings.recordAcceptedWithdrawal(canonicalB)
            assertTrue(settings.withdrawNetworkConsent(canonicalB))
            assertFalse(
                prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK),
                "session-only B withdrawal must not stage profile-wide revocation",
            )
            assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK))
            assertTrue(prefs.flush(), "original preferences writer must flush without staged revocation")
            assertFalse(prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK))

            assertTrue(independent.keys().isEmpty(), "session-only B withdrawal must not revoke independent state")
            assertFalse(Files.exists(marker), "session-only B withdrawal must not write profile-wide marker")
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK))

            protector.failProtect.set(false)
            val restarted = DesktopFolderSettings(
                FilePrefs(prefsFile),
                protector,
                MemoryFolderRevocationPersistence(),
                LocalAccess,
            ).load()
            assertEquals(canonicalA, restarted.root)
            assertTrue(restarted.allowNetwork, "durable A consent must survive Off on session-only B")
            assertFalse(restarted.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folderA)
            deleteRecursively(folderB)
        }
    }

    @Test
    fun repeatedSessionOnlyRootSaveFailureDoesNotStageRevocationOfPersistedFolder() {
        val base = tempDir("xmusic-folder-m5-repeat-")
        val folderA = tempDir("xmusic-folder-m5-repeat-a-")
        val folderB = tempDir("xmusic-folder-m5-repeat-b-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        val marker = prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            val independent = MemoryFolderRevocationPersistence()
            val prefs = FilePrefs(prefsFile)
            val settings = DesktopFolderSettings(prefs, protector, independent, LocalAccess)
            val canonicalA = folderA.toRealPath()
            val canonicalB = folderB.toRealPath()
            assertTrue(settings.save(FolderConfig(canonicalA, allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(canonicalA, allowNetwork = true)))
            val persistedABlob = prefs.get(DesktopFolderSettings.KEY_FOLDER)
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            // First selection of B fails protection: B is usable for this session only, durable A is untouched.
            protector.failProtect.set(true)
            assertFalse(settings.save(FolderConfig(canonicalB, allowNetwork = false)))
            assertTrue(settings.sessionOnly)
            assertEquals(FolderSettingsError.PROTECT_FAILED, settings.lastError)
            assertEquals(canonicalB, settings.load().root)
            assertFalse(settings.load().allowNetwork)

            // Repeating the selection of session-only B must remain a session failure, never durable-root failure
            // against persisted A (which would stage a profile-wide fail-closed "0" against A).
            assertFalse(settings.save(FolderConfig(canonicalB, allowNetwork = false)))
            assertTrue(settings.sessionOnly)
            assertEquals(FolderSettingsError.PROTECT_FAILED, settings.lastError)
            assertEquals(
                tr("Папка только для этого сеанса", "Folder for this session only"),
                settings.notice,
            )
            assertFalse(
                prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK),
                "repeated session-only failure must not stage profile-wide revocation",
            )
            assertEquals(persistedABlob, prefs.get(DesktopFolderSettings.KEY_FOLDER))
            assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK))

            // Flush the original writer (the one holding any staged state) before restarting.
            assertTrue(prefs.flush(), "original preferences writer must flush cleanly")
            assertFalse(prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK))
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals(persistedABlob, FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_FOLDER))
            assertTrue(independent.keys().isEmpty())
            assertFalse(Files.exists(marker))

            protector.failProtect.set(false)
            val restarted = DesktopFolderSettings(
                FilePrefs(prefsFile),
                protector,
                MemoryFolderRevocationPersistence(),
                LocalAccess,
            ).load()
            assertEquals(canonicalA, restarted.root)
            assertTrue(restarted.allowNetwork, "durable A consent must survive repeated session-only B failures")
            assertFalse(restarted.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folderA)
            deleteRecursively(folderB)
        }
    }

    @Test
    fun sessionOnlyRootWriteFailureDoesNotStageRevocationOfPersistedFolder() {
        val base = tempDir("xmusic-folder-m5-write-")
        val folderA = tempDir("xmusic-folder-m5-write-a-")
        val folderB = tempDir("xmusic-folder-m5-write-b-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        val marker = prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            val independent = MemoryFolderRevocationPersistence()
            val prefs = FilePrefs(prefsFile)
            val settings = DesktopFolderSettings(prefs, protector, independent, LocalAccess)
            val canonicalA = folderA.toRealPath()
            val canonicalB = folderB.toRealPath()
            assertTrue(settings.save(FolderConfig(canonicalA, allowNetwork = false)))
            assertTrue(settings.save(FolderConfig(canonicalA, allowNetwork = true)))
            val persistedABlob = prefs.get(DesktopFolderSettings.KEY_FOLDER)

            // B becomes session-only after a protection failure.
            protector.failProtect.set(true)
            assertFalse(settings.save(FolderConfig(canonicalB, allowNetwork = false)))
            assertTrue(settings.sessionOnly)

            // Protection now succeeds, but the write for session-only B fails. This must not be treated as a
            // durable failure for persisted A and must not stage A's network revocation.
            protector.failProtect.set(false)
            prefs.writeFailureForTest = { true }
            assertFalse(settings.save(FolderConfig(canonicalB, allowNetwork = false)))
            assertTrue(settings.sessionOnly)
            assertEquals(FolderSettingsError.WRITE_FAILED, settings.lastError)
            assertFalse(
                prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK),
                "failed session-only write must not stage profile-wide revocation",
            )
            assertEquals(persistedABlob, prefs.get(DesktopFolderSettings.KEY_FOLDER))
            assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK))

            prefs.writeFailureForTest = null
            assertTrue(prefs.flush(), "original preferences writer must flush cleanly")
            assertFalse(prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK))
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            assertEquals(persistedABlob, FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_FOLDER))
            assertTrue(independent.keys().isEmpty())
            assertFalse(Files.exists(marker))

            val restarted = DesktopFolderSettings(
                FilePrefs(prefsFile),
                protector,
                MemoryFolderRevocationPersistence(),
                LocalAccess,
            ).load()
            assertEquals(canonicalA, restarted.root)
            assertTrue(restarted.allowNetwork, "durable A consent must survive failed session-only B write")
            assertFalse(restarted.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folderA)
            deleteRecursively(folderB)
        }
    }

    @Test
    fun revocationMarkerDirectoryIsRejectedAndPreserved() {
        val base = tempDir("xmusic-folder-marker-dir-")
        val folder = tempDir("xmusic-folder-marker-dir-music-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            val canonical = folder.toRealPath()
            val independent = MemoryFolderRevocationPersistence()
            val prefs = FilePrefs(prefsFile)
            val settings = DesktopFolderSettings(prefs, protector, independent, LocalAccess)
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            val marker = prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
            Files.createDirectory(marker)

            assertFalse(
                settings.save(FolderConfig(canonical, allowNetwork = true)),
                "ambiguous directory at the marker path must prevent clearing durable revocation",
            )
            assertTrue(Files.isDirectory(marker, LinkOption.NOFOLLOW_LINKS), "marker directory must be preserved")
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            val fresh = DesktopFolderSettings(FilePrefs(prefsFile), protector, independent, LocalAccess).load()
            assertEquals(canonical, fresh.root)
            assertFalse(fresh.allowNetwork)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun indeterminateMarkerExistenceIsNeverReportedCleared() {
        val base = tempDir("xmusic-folder-marker-indeterminate-")
        val folder = tempDir("xmusic-folder-marker-indeterminate-music-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        val marker = prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
        fun realState(path: Path): Boolean? {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return false
            return null
        }
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            val canonical = folder.toRealPath()
            val independent = MemoryFolderRevocationPersistence()
            val settings = DesktopFolderSettings(FilePrefs(prefsFile), protector, independent, LocalAccess)
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            Files.writeString(marker, "revoked\n")

            // Denied attribute access before deletion must not be mistaken for a cleared marker.
            DesktopPathSafety.existsProbeForTest = { path ->
                if (path == marker) null else realState(path)
            }
            assertFalse(
                settings.save(FolderConfig(canonical, allowNetwork = true)),
                "indeterminate marker existence must fail closed",
            )
            assertTrue(Files.exists(marker, LinkOption.NOFOLLOW_LINKS), "ambiguous marker must be preserved")
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            // Denied attribute access after deletion must still not report a confirmed clear.
            DesktopPathSafety.existsProbeForTest = { path ->
                if (path == marker) {
                    if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) true else null
                } else {
                    realState(path)
                }
            }
            assertFalse(
                settings.save(FolderConfig(canonical, allowNetwork = true)),
                "indeterminate post-delete existence must not be reported cleared",
            )
            assertFalse(Files.exists(marker, LinkOption.NOFOLLOW_LINKS))
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
        } finally {
            DesktopPathSafety.existsProbeForTest = null
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun revocationMarkerSymlinkIsRejectedAndPreserved() {
        val base = tempDir("xmusic-folder-marker-link-")
        val folder = tempDir("xmusic-folder-marker-link-music-")
        val outsideDir = tempDir("xmusic-folder-marker-outside-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        try {
            Files.createDirectories(prefsFile.parent)
            val outside = outsideDir.resolve("outside.txt")
            Files.writeString(outside, "external")
            val marker = prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
            FilesystemTestFixtures.createSymlinkOrSkip(marker, outside, "revocation-marker-target")
            val protector = FakeProtector()
            val canonical = folder.toRealPath()
            val independent = MemoryFolderRevocationPersistence()
            val settings = DesktopFolderSettings(FilePrefs(prefsFile), protector, independent, LocalAccess)
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertFalse(
                settings.save(FolderConfig(canonical, allowNetwork = true)),
                "symlink at marker path must not be treated as cleared",
            )
            assertTrue(Files.isSymbolicLink(marker), "marker symlink must be preserved")
            assertEquals("external", Files.readString(outside))
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
            deleteRecursively(outsideDir)
        }
    }

    @Test
    fun windowsJunctionRevocationMarkerIsRejectedAndPreserved() {
        FilesystemTestFixtures.skipUnlessWindows("folder-revocation-marker-junction", kind = "windows-junction")
        val base = tempDir("xmusic-folder-marker-junction-")
        val folder = tempDir("xmusic-folder-marker-junction-music-")
        val target = tempDir("xmusic-folder-marker-junction-target-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        val marker = prefsFile.parent.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
        try {
            Files.createDirectories(prefsFile.parent)
            assertTrue(
                FilesystemTestFixtures.createJunctionOrFail(marker, target),
                "Windows junction fixture creation must succeed in Windows CI",
            )
            val protector = FakeProtector()
            val canonical = folder.toRealPath()
            val independent = MemoryFolderRevocationPersistence()
            val settings = DesktopFolderSettings(FilePrefs(prefsFile), protector, independent, LocalAccess)
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            assertFalse(
                settings.save(FolderConfig(canonical, allowNetwork = true)),
                "junction at marker path must not be treated as cleared",
            )
            assertTrue(DesktopPathSafety.isLinkOrReparsePoint(marker), "junction must be preserved")
            assertTrue(Files.isDirectory(target), "junction target must be preserved")
        } finally {
            runCatching {
                val p = ProcessBuilder("cmd", "/c", "rmdir", marker.toString()).start()
                p.waitFor()
            }
            deleteRecursively(base)
            deleteRecursively(folder)
            deleteRecursively(target)
        }
    }

    @Test
    fun supersededGrantAfterMoveIsCompensatedToZero() {
        val base = tempDir("xmusic-folder-compensate-")
        val folder = tempDir("xmusic-folder-compensate-music-")
        val prefsFile = base.resolve("profile").resolve("prefs.json")
        try {
            Files.createDirectories(prefsFile.parent)
            val protector = FakeProtector()
            val canonical = folder.toRealPath()
            val independent = MemoryFolderRevocationPersistence()
            val settings = DesktopFolderSettings(FilePrefs(prefsFile), protector, independent, LocalAccess)
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            var checks = 0
            val saved = settings.save(
                FolderConfig(canonical, allowNetwork = true),
                stillDesired = {
                    checks++
                    // Allow pre-write and pre-move guards, then supersede immediately after the move.
                    checks <= 2
                },
            )
            assertFalse(saved, "superseded grant after commit must report failure")
            assertTrue(checks >= 3, "post-commit revalidation must observe the superseded grant")
            assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            val fresh = DesktopFolderSettings(FilePrefs(prefsFile), protector, independent, LocalAccess).load()
            assertEquals(canonical, fresh.root)
            assertFalse(fresh.allowNetwork, "compensated superseded grant must not authorize network")
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

    @Test
    fun realDpapiRoundTripPersistsProtectedCanonicalPath() {
        FilesystemTestFixtures.skipUnlessWindows("dpapi-roundtrip", kind = "windows-dpapi")
        val base = tempDir("xmusic-folder-settings-")
        val folder = tempDir("xmusic-folder-music-")
        try {
            val prefsFile = base.resolve("profile").resolve("prefs.json")
            Files.createDirectories(prefsFile.parent)
            val canonical = folder.toRealPath()
            val prefs = FilePrefs(prefsFile)
            val settings = DesktopFolderSettings(prefs, DpapiSecretProtector, MemoryFolderRevocationPersistence())
            assertTrue(settings.save(FolderConfig(canonical, allowNetwork = false)))
            val raw = Files.readString(prefsFile)
            assertFalse(raw.contains(canonical.toString()))
            val encoded = prefs.get(DesktopFolderSettings.KEY_FOLDER)
            assertNotNull(encoded)
            assertTrue(encoded.isNotBlank())
            assertFalse(String(Base64.getDecoder().decode(encoded), Charsets.ISO_8859_1).contains(canonical.toString()))
            val restored = DesktopFolderSettings(FilePrefs(prefsFile), DpapiSecretProtector, MemoryFolderRevocationPersistence()).load()
            assertEquals(canonical, restored.root)
            assertFalse(restored.allowNetwork)
            assertFalse(restored.blocked)
        } finally {
            deleteRecursively(base)
            deleteRecursively(folder)
        }
    }

}
