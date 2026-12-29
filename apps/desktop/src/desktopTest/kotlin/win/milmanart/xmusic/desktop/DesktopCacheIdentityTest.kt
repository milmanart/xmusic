package win.milmanart.xmusic.desktop

import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.ADTS_LC
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.FLAC
import win.milmanart.xmusic.audio.MP3
import win.milmanart.xmusic.audio.MP4_LC
import win.milmanart.xmusic.audio.OGG_OPUS
import win.milmanart.xmusic.audio.OGG_VORBIS
import win.milmanart.xmusic.audio.PROBE_INVALID
import win.milmanart.xmusic.audio.WAV
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DOWNLOAD_HEADROOM_BYTES
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Package F acceptance: verified private-cache identity/pinning, link/parent isolation and store handoffs. */
class DesktopCacheIdentityTest {
    private val fullMask = WEBM_OPUS or MP4_LC or ADTS_LC or WAV or FLAC or MP3 or OGG_OPUS or OGG_VORBIS

    private fun tempDir(prefix: String = "xmusic-cache-identity-"): Path = Files.createTempDirectory(prefix)

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    private fun fileKey(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun downloadsDir(dir: Path): Path = dir.resolve("downloads")

    private fun audioFile(dir: Path, id: String): Path = downloadsDir(dir).resolve("${fileKey(id)}.audio")

    private fun webmBytes(tag: String, payloadSize: Int = 64): ByteArray {
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "A_OPUS".toByteArray(Charsets.US_ASCII)
        val body = ByteArray(payloadSize) { i -> ((tag.hashCode() + i) and 0xFF).toByte() }
        return header + tag.toByteArray(Charsets.US_ASCII) + body
    }

    private fun contentProbe(stats: AtomicInteger? = null): (Path, Long) -> CachedAudioProbe = { path, _ ->
        stats?.incrementAndGet()
        val head = runCatching { Files.newInputStream(path).use { it.readNBytes(32) } }.getOrDefault(ByteArray(0))
        val text = String(head, Charsets.ISO_8859_1)
        if (head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() && text.contains("A_OPUS") &&
            !text.contains("V_VP") && !text.contains("V_AV1")
        ) {
            CachedAudioProbe(WEBM_OPUS, 48_000, 2, 48_000, 0)
        } else {
            CachedAudioProbe(0, 0, 0, 0, PROBE_INVALID)
        }
    }

    private fun newStore(
        dir: Path,
        probes: AtomicInteger = AtomicInteger(),
        mask: Int = fullMask,
    ): DesktopDownloads = DesktopDownloads(
        profileDir = dir,
        downloadAudio = { videoId, _, maxBytes, write ->
            val data = webmBytes(videoId.take(4), 64)
            if (data.size > maxBytes) {
                0L
            } else {
                var off = 0
                while (off < data.size) {
                    val n = minOf(16, data.size - off)
                    write(data.copyOfRange(off, off + n), n)
                    off += n
                }
                data.size.toLong()
            }
        },
        qualityProvider = { Quality.HIGH },
        toast = {},
        freeSpace = { 10L * 1024 * 1024 * 1024 + DOWNLOAD_HEADROOM_BYTES },
        maskProvider = { mask },
        cachedProbe = contentProbe(probes),
    )

    private fun touchFuture(file: Path, millisAhead: Long) {
        val old = Files.getLastModifiedTime(file).toMillis()
        Files.setLastModifiedTime(file, FileTime.fromMillis(old + millisAhead))
    }

    @Test
    fun sameSizeReplacementAfterValidatedOpenIsReprobedAndReadsOnlyCurrentBytes() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val probes = AtomicInteger()
            val store = newStore(dir, probes)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("row", "Row")))
                store.awaitIdle()
                val file = audioFile(dir, "row")
                val original = Files.readAllBytes(file)
                assertEquals(1, probes.get(), "completed transfer is probed once before commit")

                // First open uses the verified identity recorded at commit: no extra probe.
                val first = assertNotNull(store.open("row"))
                val originalRead = ByteArray(original.size)
                first.read(0, originalRead, original.size)
                assertTrue(originalRead.contentEquals(original))
                first.close()
                assertEquals(1, probes.get())

                // Same-size, different valid bytes with an updated stamp: identity mismatch forces a re-probe and
                // the reader returns the new bytes, never the previously validated generation.
                val replacement = original.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
                Files.write(file, replacement)
                touchFuture(file, 5_000L)
                val second = assertNotNull(store.open("row"))
                assertEquals(2, probes.get(), "same-size replacement must be re-probed")
                val replacementRead = ByteArray(replacement.size)
                second.read(0, replacementRead, replacement.size)
                assertTrue(replacementRead.contentEquals(replacement))
                second.close()

                // Same-size corrupt bytes: re-probe rejects the open and keeps the row (isolation by identity).
                Files.write(file, ByteArray(original.size) { 0x11 })
                touchFuture(file, 10_000L)
                assertNull(store.open("row"))
                assertEquals(3, probes.get())
                assertEquals(listOf("row"), store.state.value.saved.map { it.song.videoId })

                // Restoring bytes changes identity again; the next open re-validates and succeeds.
                Files.write(file, original)
                touchFuture(file, 15_000L)
                val restored = assertNotNull(store.open("row"))
                assertEquals(4, probes.get())
                val restoredRead = ByteArray(original.size)
                restored.read(0, restoredRead, original.size)
                assertTrue(restoredRead.contentEquals(original))
                restored.close()
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun hardlinkSymlinkAndJunctionAreRejectedFailClosed() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val root = Files.createDirectories(downloadsDir(dir))
            val outside = Files.createDirectories(dir.resolve("outside"))
            val outsideFile = outside.resolve("source.audio")
            val bytes = webmBytes("hard", 64)
            Files.write(outsideFile, bytes)
            val cache = DesktopCacheAccess(root)
            assertTrue(cache.bindRoot())

            // Hardlink under the trusted root to an external same-size valid file.
            val hard = root.resolve("hard.audio")
            var hardlinkCreated = false
            try {
                Files.createLink(hard, outsideFile)
                hardlinkCreated = true
            } catch (_: Throwable) {
            }
            if (hardlinkCreated) {
                assertNull(cache.pinVerified(hard, bytes.size.toLong()), "hardlink must not be pinnable")
                assertNull(cache.safeFileIdentity(hard))
                assertFalse(cache.safeDeleteFile(hard), "hardlink cleanup fails closed")
                assertTrue(Files.exists(outsideFile), "external target must stay untouched")
            }

            // Symlink under the trusted root.
            val sym = root.resolve("sym.audio")
            var symlinkCreated = false
            try {
                Files.createSymbolicLink(sym, outsideFile)
                symlinkCreated = Files.isSymbolicLink(sym)
            } catch (_: Throwable) {
            }
            if (symlinkCreated) {
                assertNull(cache.pinVerified(sym, bytes.size.toLong()))
                assertFalse(cache.safeDeleteFile(sym))
                assertTrue(Files.exists(outsideFile))
            }

            // Windows directory junction above the file (and a junction used as the root itself).
            val junction = root.resolve("junction")
            var junctionCreated = false
            runCatching {
                val proc = ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), outside.toString())
                    .redirectErrorStream(true).start()
                junctionCreated = proc.waitFor() == 0 && Files.exists(junction)
                proc.inputStream.close()
            }
            if (junctionCreated) {
                try {
                    val viaJunction = junction.resolve("source.audio")
                    assertNull(cache.pinVerified(viaJunction, bytes.size.toLong()), "junction must not be traversed")
                    val rootCache = DesktopCacheAccess(junction)
                    assertFalse(rootCache.bindRoot(), "junction trusted root must be rejected")
                } finally {
                    runCatching {
                        ProcessBuilder("cmd", "/c", "rmdir", junction.toString()).redirectErrorStream(true).start().waitFor()
                    }
                }
            }

            // Through the real store: replacing a validated row with a hardlink alias fails open closed.
            if (hardlinkCreated) {
                val store = newStore(dir)
                try {
                    assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                    store.save(listOf(Song("alias", "Alias")))
                    store.awaitIdle()
                    val dest = audioFile(dir, "alias")
                    val cachedBytes = Files.readAllBytes(dest)
                    val outsideCopy = outside.resolve("alias-copy.audio")
                    Files.write(outsideCopy, cachedBytes)
                    Files.delete(dest)
                    Files.createLink(dest, outsideCopy)
                    assertNull(store.open("alias"), "hardlink replacement must not open")
                    assertEquals(listOf("alias"), store.state.value.saved.map { it.song.videoId })
                } finally {
                    store.closeAndJoin()
                }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun parentOrRootSwapFailsClosedForCacheAccessAndStore() = runBlocking<Unit> {
        // Standalone cache root swapped under the same path must invalidate the bound evidence.
        val dir = tempDir()
        try {
            val parent = Files.createDirectories(dir.resolve("profile"))
            val root = Files.createDirectories(parent.resolve("downloads"))
            val file = root.resolve("item.audio")
            val bytes = webmBytes("swap", 64)
            Files.write(file, bytes)
            val cache = DesktopCacheAccess(root)
            assertTrue(cache.bindRoot())
            assertNotNull(cache.pinVerified(file, bytes.size.toLong())).close()

            val movedParent = dir.resolve("profile-moved")
            Files.move(parent, movedParent)
            val newParent = Files.createDirectories(dir.resolve("profile"))
            val newRoot = Files.createDirectories(newParent.resolve("downloads"))
            Files.write(newRoot.resolve("item.audio"), bytes)
            assertNull(cache.pinVerified(file, bytes.size.toLong()), "swapped ancestor/root must fail closed")
            assertNull(cache.safeFileIdentity(file))

            val cache2 = DesktopCacheAccess(newRoot)
            assertTrue(cache2.bindRoot())
            val movedRoot = newParent.resolve("downloads-moved")
            Files.move(newRoot, movedRoot)
            val replacementRoot = Files.createDirectories(newParent.resolve("downloads"))
            Files.write(replacementRoot.resolve("item.audio"), bytes)
            assertNull(cache2.pinVerified(newRoot.resolve("item.audio"), bytes.size.toLong()))
        } finally {
            deleteRecursively(dir)
        }

        // Real store root swap: the row remains but cannot be opened through a replaced downloads directory.
        val storeDir = tempDir()
        try {
            val store = newStore(storeDir)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("srow", "Swap Row")))
                store.awaitIdle()
                val downloads = downloadsDir(storeDir)
                val moved = storeDir.resolve("downloads-old")
                Files.move(downloads, moved)
                val attacker = Files.createDirectories(downloads)
                Files.write(attacker.resolve(fileKey("srow") + ".audio"), webmBytes("srow", 64))
                assertNull(store.open("srow"), "replaced downloads root must not be used")
                assertEquals(listOf("srow"), store.state.value.saved.map { it.song.videoId })
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(storeDir)
        }
    }

    @Test
    fun heldLeaseBlocksSameSizeReplacementAndParentRenameOnWindows() = runBlocking<Unit> {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return@runBlocking
        val dir = tempDir()
        try {
            val root = Files.createDirectories(downloadsDir(dir))
            val file = root.resolve("pinned.audio")
            val bytes = webmBytes("pin", 64)
            val replacement = bytes.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
            val staged = dir.resolve("swap.audio")
            Files.write(file, bytes)
            Files.write(staged, replacement)
            val cache = DesktopCacheAccess(root)
            assertTrue(cache.bindRoot())
            val lease = assertNotNull(cache.pinVerified(file, bytes.size.toLong()))
            try {
                assertTrue(runCatching { Files.write(file, replacement) }.isFailure, "write must be denied")
                assertTrue(runCatching { Files.delete(file) }.isFailure, "delete must be denied")
                assertTrue(
                    runCatching { Files.move(staged, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }.isFailure,
                    "same-size replacement while pinned must be denied",
                )
                val movedParent = dir.resolveSibling(dir.fileName.toString() + "-moved")
                assertTrue(
                    runCatching { Files.move(dir, movedParent) }.isFailure,
                    "ancestor chain is held so parent swap must be denied while pinned",
                )
                assertTrue(Files.readAllBytes(file).contentEquals(bytes), "pinned file stays unchanged")
                assertTrue(lease.stillCurrent())
            } finally {
                lease.close()
            }
            assertTrue(cache.safeFileIdentity(file, bytes.size.toLong()) != null)
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun twoReadersPendingDeletionAndResaveKeepVerifiedFileIntact() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val probes = AtomicInteger()
            val store = newStore(dir, probes)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("busy", "Busy")))
                store.awaitIdle()
                val file = audioFile(dir, "busy")
                val original = Files.readAllBytes(file)
                val r1 = assertNotNull(store.open("busy"))
                val r2 = assertNotNull(store.open("busy"))

                store.remove("busy")
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertTrue(Files.exists(file), "pending deletion keeps the file while readers hold it")

                store.save(listOf(Song("busy", "Busy")))
                store.awaitIdle()
                val resurrected = assertNotNull(store.state.value.saved.singleOrNull())
                assertEquals("webm", resurrected.format?.container)
                val bytesAfterResave = Files.readAllBytes(file)
                assertTrue(bytesAfterResave.contentEquals(original))

                val r3 = assertNotNull(store.open("busy"))
                val out = ByteArray(original.size)
                r3.read(0, out, original.size)
                assertTrue(out.contentEquals(original))
                assertEquals(2, probes.get(), "save + resurrection validation probe once; the live open reuses verified identity")

                r1.close()
                assertTrue(Files.exists(file), "second reader still pins the file")
                r2.close()
                assertTrue(Files.exists(file), "resurrected pending delete must not fire after old readers close")
                r3.close()
                assertTrue(Files.exists(file), "live resurrected row stays on disk")
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun corruptSingleFileIsIsolatedFromOtherRowsAndCanBeRestored() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val probes = AtomicInteger()
            val store = newStore(dir, probes)
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.save(listOf(Song("badrow", "Bad"), Song("goodrow", "Good")))
                store.awaitIdle()
                assertEquals(setOf("badrow", "goodrow"), store.state.value.saved.map { it.song.videoId }.toSet())
                val bad = audioFile(dir, "badrow")
                val good = audioFile(dir, "goodrow")
                val badOriginal = Files.readAllBytes(bad)
                val goodOriginal = Files.readAllBytes(good)
                val probesBeforeCorrupt = probes.get()

                Files.write(bad, ByteArray(badOriginal.size) { 0x22 })
                touchFuture(bad, 7_000L)
                assertNull(store.open("badrow"), "corrupt row is rejected")
                assertTrue(probes.get() > probesBeforeCorrupt, "corrupt row identity change re-probed once")

                val goodHandle = assertNotNull(store.open("goodrow"), "other saved rows remain playable")
                val read = ByteArray(goodOriginal.size)
                goodHandle.read(0, read, goodOriginal.size)
                assertTrue(read.contentEquals(goodOriginal))
                goodHandle.close()
                assertEquals(setOf("badrow", "goodrow"), store.state.value.saved.map { it.song.videoId }.toSet())
                assertTrue(Files.readAllBytes(good).contentEquals(goodOriginal))

                Files.write(bad, badOriginal)
                touchFuture(bad, 14_000L)
                val restored = assertNotNull(store.open("badrow"))
                val restoredRead = ByteArray(badOriginal.size)
                restored.read(0, restoredRead, badOriginal.size)
                assertTrue(restoredRead.contentEquals(badOriginal))
                restored.close()
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
