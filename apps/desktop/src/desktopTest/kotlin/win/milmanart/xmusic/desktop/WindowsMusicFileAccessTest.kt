package win.milmanart.xmusic.desktop

import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.SaveIssue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsMusicFileAccessTest {
    private class HookHandle(
        val inner: MusicHandle,
        val path: String,
        val desired: Int,
    ) : MusicHandle {
        var infoCalls = 0
        var closed = false
    }

    private class HookBackend(private val delegate: WinFileBackend = JnaWinFileBackend()) : WinFileBackend {
        val openCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val activeHandles = AtomicInteger()
        val readCalls = AtomicInteger()
        val writeCalls = AtomicInteger()
        val doubleCloses = AtomicInteger()
        var driveTypeOverride: ((String, Int) -> Int)? = null
        var pathAttributesOverride: ((String, PathAttributes?) -> PathAttributes?)? = null
        var beforeOpen: ((String, Int, Int, Int, Int) -> Boolean)? = null
        var handleInfoOverride: ((HookHandle, FileStamp?) -> FileStamp?)? = null
        var finalPathOverride: ((HookHandle, String?) -> String?)? = null
        var readOverride: ((HookHandle, ByteArray, Int, Int, (Int) -> Int) -> Int)? = null

        override fun driveType(rootPath: String): Int {
            val real = delegate.driveType(rootPath)
            return driveTypeOverride?.invoke(rootPath, real) ?: real
        }

        override fun pathAttributes(path: String): PathAttributes? {
            val real = delegate.pathAttributes(path)
            return pathAttributesOverride?.invoke(path, real) ?: real
        }

        override fun open(path: String, desiredAccess: Int, shareMode: Int, disposition: Int, flags: Int): MusicHandle? {
            openCalls.incrementAndGet()
            val allow = beforeOpen?.invoke(path, desiredAccess, shareMode, disposition, flags) ?: true
            if (!allow) return null
            val inner = delegate.open(path, desiredAccess, shareMode, disposition, flags) ?: return null
            activeHandles.incrementAndGet()
            return HookHandle(inner, path, desiredAccess)
        }

        override fun handleInfo(handle: MusicHandle): FileStamp? {
            val hook = handle as HookHandle
            hook.infoCalls++
            val real = delegate.handleInfo(hook.inner)
            return handleInfoOverride?.invoke(hook, real) ?: real
        }

        override fun finalPath(handle: MusicHandle): String? {
            val hook = handle as HookHandle
            val real = delegate.finalPath(hook.inner)
            return finalPathOverride?.invoke(hook, real) ?: real
        }

        override fun read(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int {
            readCalls.incrementAndGet()
            val hook = handle as HookHandle
            val override = readOverride
            if (override != null) {
                return override(hook, buffer, offset, length) { requested ->
                    delegate.read(hook.inner, buffer, offset, requested)
                }
            }
            return delegate.read(hook.inner, buffer, offset, length)
        }

        override fun write(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int {
            writeCalls.incrementAndGet()
            return delegate.write((handle as HookHandle).inner, buffer, offset, length)
        }

        override fun flush(handle: MusicHandle): Boolean = delegate.flush((handle as HookHandle).inner)

        override fun close(handle: MusicHandle) {
            val hook = handle as? HookHandle
            if (hook == null) return
            if (hook.closed) {
                doubleCloses.incrementAndGet()
                return
            }
            hook.closed = true
            closeCalls.incrementAndGet()
            activeHandles.decrementAndGet()
            delegate.close(hook.inner)
        }
    }

    private fun tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    private fun scannerFor(backend: WinFileBackend, freeSpace: (Path) -> Long = { Long.MAX_VALUE }): DesktopMusicFolderScanner =
        DesktopMusicFolderScanner(
            fs = WindowsMusicFileAccess(backend),
            forbiddenRoots = { emptyList() },
            freeSpace = freeSpace,
        )

    private suspend fun scan(
        scanner: DesktopMusicFolderScanner,
        root: Path,
        videoId: String,
        generation: Long = 1L,
    ): Pair<FolderIndex, FolderMatch.Unique> {
        val index = scanner.indexFolder(root, generation)
        assertTrue(index.complete)
        val match = scanner.match(index, Song(videoId = videoId, title = "Song"))
        assertIs<FolderMatch.Unique>(match)
        return index to match
    }

    private fun payload(size: Int): ByteArray = ByteArray(size) { index -> ((index * 31 + 7) and 0xFF).toByte() }

    @Test
    fun copiesVerifiedSourceToUniquePartWithoutTouchingSourceOrLeavingHandles(): Unit = runBlocking {
        val base = tempDir("xmusic-folder-access-")
        val root = Files.createDirectories(base.resolve("root"))
        val cache = Files.createDirectories(base.resolve("cache"))
        try {
            val source = root.resolve("trackid.mp3")
            val bytes = payload(300_000)
            Files.write(source, bytes)
            val sourceTime = Files.getLastModifiedTime(source)
            val backend = HookBackend()
            val scanner = scannerFor(backend)

            val index = scanner.indexFolder(root, 11L)
            assertTrue(index.complete)
            assertEquals(0, backend.readCalls.get(), "scanning must not read audio content")
            assertEquals(0, backend.writeCalls.get(), "scanning must not write")
            assertEquals(0, backend.activeHandles.get(), "scanning must not retain handles")

            val match = scanner.match(index, Song(videoId = "trackid", title = "Song"))
            assertIs<FolderMatch.Unique>(match)
            val part = cache.resolve("trackid.unique.part")
            var currentChecks = 0
            val copied = scanner.copyMatch(index, match, part, limit = 10L * 1024 * 1024, stillCurrent = {
                currentChecks++
                true
            })
            assertEquals(bytes.size.toLong(), copied)
            assertContentEquals(bytes, Files.readAllBytes(part))
            assertContentEquals(bytes, Files.readAllBytes(source))
            assertEquals(sourceTime, Files.getLastModifiedTime(source))
            assertTrue(currentChecks > 0)
            assertTrue(backend.readCalls.get() > 0)
            assertTrue(backend.writeCalls.get() > 0)
            assertEquals(0, backend.activeHandles.get(), "all handles must be closed")
            assertEquals(0, backend.doubleCloses.get())

            // Destination is closed before return (rename works) and source ancestors are no longer held.
            val finalFile = cache.resolve("trackid.audio")
            Files.move(part, finalFile)
            assertTrue(Files.isRegularFile(finalFile))
            val renamedRoot = base.resolve("root-moved")
            Files.move(root, renamedRoot)
            assertTrue(Files.isRegularFile(renamedRoot.resolve("trackid.mp3")))
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun rejectsRealAndInjectedReparsePointsAndJunctions(): Unit = runBlocking {
        val base = tempDir("xmusic-folder-access-")
        val root = Files.createDirectories(base.resolve("root"))
        val target = Files.createDirectories(base.resolve("target"))
        try {
            Files.write(root.resolve("real.mp3"), payload(128))
            Files.write(target.resolve("outside.mp3"), payload(256))
            var junctionCreated = false
            val junction = root.resolve("junction")
            val process = runCatching {
                ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), target.toString())
                    .redirectErrorStream(true)
                    .start()
            }.getOrNull()
            if (process != null) {
                junctionCreated = process.waitFor() == 0 && Files.exists(junction)
                process.inputStream.close()
            }
            var symlinkCreated = false
            val symlink = root.resolve("sym.mp3")
            val linkResult = runCatching { Files.createSymbolicLink(symlink, target.resolve("outside.mp3")) }
            symlinkCreated = linkResult.isSuccess && Files.isSymbolicLink(symlink)
            try {
                val scanner = scannerFor(JnaWinFileBackend())
                val index = scanner.indexFolder(root, 1)
                assertTrue(index.complete)
                if (junctionCreated) {
                    assertFalse(index.matches.containsKey("outside"), "junction target must not be traversed")
                    assertFalse(index.matches.containsKey("sym"))
                }
                if (symlinkCreated) {
                    assertFalse(index.matches.containsKey("sym"))
                }
                assertEquals(FolderMatch.Missing, scanner.match(index, Song(videoId = "outside", title = "x")))
                assertIs<FolderMatch.Unique>(scanner.match(index, Song(videoId = "real", title = "x")))
            } finally {
                if (junctionCreated) {
                    runCatching {
                        ProcessBuilder("cmd", "/c", "rmdir", junction.toString()).redirectErrorStream(true).start().waitFor()
                    }
                }
            }

            // Injected reparse attributes on a regular file/directory cause skipping during enumeration.
            val injectedRoot = Files.createDirectories(base.resolve("injected-root"))
            Files.write(injectedRoot.resolve("real.mp3"), payload(64))
            Files.write(injectedRoot.resolve("fake-link.mp3"), payload(64))
            val injDir = Files.createDirectories(injectedRoot.resolve("fake-junction"))
            Files.write(injDir.resolve("inside.mp3"), payload(64))
            val backend = HookBackend()
            val linkKey = FolderPathPolicy.comparisonText(injectedRoot.resolve("fake-link.mp3"))
            val dirKey = FolderPathPolicy.comparisonText(injDir)
            backend.pathAttributesOverride = { path, real ->
                val key = FolderPathPolicy.comparisonText(Paths.get(path))
                when (key) {
                    linkKey -> real?.copy(rawAttributes = real.rawAttributes or WinAttributes.REPARSE_POINT)
                    dirKey -> real?.copy(rawAttributes = real.rawAttributes or WinAttributes.REPARSE_POINT)
                    else -> real
                }
            }
            val scanner = scannerFor(backend)
            val index = scanner.indexFolder(injectedRoot, 1)
            assertTrue(index.complete)
            assertEquals(setOf("real"), index.matches.keys)

            // Reparse attributes on the chosen root are rejected.
            val rootKey = FolderPathPolicy.comparisonText(injectedRoot)
            val rootBackend = HookBackend().also { b ->
                b.pathAttributesOverride = { path, real ->
                    if (FolderPathPolicy.comparisonText(Paths.get(path)) == rootKey) {
                        real?.copy(rawAttributes = real.rawAttributes or WinAttributes.REPARSE_POINT)
                    } else {
                        real
                    }
                }
            }
            val rootFailure = assertFailsWith<FolderException> {
                WindowsMusicFileAccess(rootBackend).validateRoot(injectedRoot, emptyList())
            }
            assertEquals(SaveIssue.INVALID, rootFailure.issue)

            // Reparse attributes reported by the verified source handle are rejected at copy time.
            val copyBackend = HookBackend()
            copyBackend.handleInfoOverride = { hook, real ->
                if (hook.desired == WinFileFlags.GENERIC_READ && real != null) {
                    real.copy(attributes = real.attributes or WinAttributes.REPARSE_POINT)
                } else {
                    real
                }
            }
            val copyScanner = scannerFor(copyBackend)
            val normalRoot = Files.createDirectories(base.resolve("normal-root"))
            Files.write(normalRoot.resolve("trackid.mp3"), payload(512))
            val (copyIndex, copyMatch) = scan(copyScanner, normalRoot, "trackid")
            val part = base.resolve("reparse.part")
            val failure = assertFailsWith<FolderException> {
                copyScanner.copyMatch(copyIndex, copyMatch, part, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, failure.issue)
            assertFalse(Files.exists(part))
            assertEquals(0, copyBackend.activeHandles.get())
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun rejectsRootSwapAtOpenEvenWhenReplacementHasSameNameAndSize(): Unit = runBlocking {
        val base = tempDir("xmusic-folder-access-")
        val root = Files.createDirectories(base.resolve("root"))
        val cache = Files.createDirectories(base.resolve("cache"))
        try {
            val bytesA = ByteArray(4096) { 'A'.code.toByte() }
            val bytesB = ByteArray(4096) { 'B'.code.toByte() }
            Files.write(root.resolve("trackid.mp3"), bytesA)
            val backend = HookBackend()
            val scanner = scannerFor(backend)
            val (index, match) = scan(scanner, root, "trackid")
            val moved = base.resolve("root-old")
            Files.move(root, moved)
            Files.createDirectories(root)
            Files.write(root.resolve("trackid.mp3"), bytesB)

            val part = cache.resolve("swap.part")
            val failure = assertFailsWith<FolderException> {
                scanner.copyMatch(index, match, part, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, failure.issue)
            assertFalse(Files.exists(part), "no bytes from the swapped root may be copied")
            assertContentEquals(bytesA, Files.readAllBytes(moved.resolve("trackid.mp3")))
            assertContentEquals(bytesB, Files.readAllBytes(root.resolve("trackid.mp3")))
            assertEquals(0, backend.activeHandles.get())
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun rejectsHardlinkedAndMultiLinkSources(): Unit = runBlocking {
        val base = tempDir("xmusic-folder-access-")
        val root = Files.createDirectories(base.resolve("root"))
        val cache = Files.createDirectories(base.resolve("cache"))
        try {
            val source = root.resolve("trackid.mp3")
            val bytes = payload(2048)
            Files.write(source, bytes)
            val link = base.resolve("other-hardlink.mp3")
            val linked = runCatching { Files.createLink(link, source) }.isSuccess
            val backend = HookBackend()
            val scanner = scannerFor(backend)
            val (index, match) = scan(scanner, root, "trackid")

            if (linked) {
                val part = cache.resolve("hardlink.part")
                val failure = assertFailsWith<FolderException> {
                    scanner.copyMatch(index, match, part, Long.MAX_VALUE, { true })
                }
                assertEquals(SaveIssue.INVALID, failure.issue)
                assertFalse(Files.exists(part))
                assertContentEquals(bytes, Files.readAllBytes(source))
                assertEquals(0, backend.activeHandles.get())
                Files.deleteIfExists(link)
            }

            // Injected link count is rejected even when the real file has one link.
            val injectedBase = Files.createDirectories(base.resolve("injected-root"))
            Files.write(injectedBase.resolve("trackid.mp3"), bytes)
            val injected = HookBackend()
            injected.handleInfoOverride = { hook, real ->
                if (hook.desired == WinFileFlags.GENERIC_READ && real != null) real.copy(linkCount = 2) else real
            }
            val injectedScanner = scannerFor(injected)
            val (injIndex, injMatch) = scan(injectedScanner, injectedBase, "trackid")
            val injPart = base.resolve("injected.part")
            val injFailure = assertFailsWith<FolderException> {
                injectedScanner.copyMatch(injIndex, injMatch, injPart, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, injFailure.issue)
            assertFalse(Files.exists(injPart))
            assertContentEquals(bytes, Files.readAllBytes(injectedBase.resolve("trackid.mp3")))
            assertEquals(0, injected.activeHandles.get())
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun deniedSourceAccessIsTypedIoFailureWithoutPathLeakOrPartialPart(): Unit = runBlocking {
        val base = tempDir("xmusic-folder-access-")
        val root = Files.createDirectories(base.resolve("root"))
        val cache = Files.createDirectories(base.resolve("cache"))
        try {
            val source = root.resolve("trackid.mp3")
            Files.write(source, payload(4096))
            val backend = HookBackend()
            val scanner = scannerFor(backend)
            val (index, match) = scan(scanner, root, "trackid")

            // Hold a real exclusive read handle without sharing, so the copy's CreateFileW is denied.
            val realBackend = JnaWinFileBackend()
            val holder = realBackend.open(
                source.toString(),
                WinFileFlags.GENERIC_READ,
                0,
                WinFileFlags.OPEN_EXISTING,
                WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
            )
            assertNotNull(holder)
            try {
                val part = cache.resolve("denied.part")
                val failure = assertFailsWith<FolderException> {
                    scanner.copyMatch(index, match, part, Long.MAX_VALUE, { true })
                }
                assertTrue(failure.issue == SaveIssue.IO || failure.issue == SaveIssue.INVALID)
                assertFalse(Files.exists(part))
                assertNull(failure.message)
                assertNull(failure.cause)
                assertFalse(failure.toString().contains(source.toString()))
                assertFalse(failure.toString().contains(base.toString()))
            } finally {
                realBackend.close(holder)
            }
            assertEquals(0, backend.activeHandles.get())

            // Injected open denial is also a typed failure and leaves no part.
            val deniedBackend = HookBackend()
            deniedBackend.beforeOpen = { path, desired, _, _, _ ->
                !(desired == WinFileFlags.GENERIC_READ && path.endsWith("trackid.mp3"))
            }
            val deniedScanner = scannerFor(deniedBackend)
            val (deniedIndex, deniedMatch) = scan(deniedScanner, root, "trackid")
            val deniedPart = cache.resolve("denied-injected.part")
            val denied = assertFailsWith<FolderException> {
                deniedScanner.copyMatch(deniedIndex, deniedMatch, deniedPart, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.IO, denied.issue)
            assertFalse(Files.exists(deniedPart))
            assertEquals(0, deniedBackend.activeHandles.get())
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun rejectsDifferentVolumeAliasesAdsTooLargeAndBadFinalPaths(): Unit = runBlocking {
        val base = tempDir("xmusic-folder-access-")
        val root = Files.createDirectories(base.resolve("root"))
        val cache = Files.createDirectories(base.resolve("cache"))
        try {
            val source = root.resolve("trackid.mp3")
            val bytes = payload(4096)
            Files.write(source, bytes)

            // Lexical ADS/UNC/device/traversal rejection.
            for (bad in listOf(
                "C:\\music\\trackid.mp3:stream",
                "\\\\server\\share\\trackid.mp3",
                "\\\\?\\C:\\music\\trackid.mp3",
                "C:\\music\\..\\secret.mp3",
                "relative\\trackid.mp3",
            )) {
                assertTrue(FolderPathPolicy.isDisallowedPathForm(bad), "must reject $bad")
                assertNull(FolderPathPolicy.parseSafeAbsolutePath(bad))
            }
            // Component boundary: a sibling prefix is not a descendant.
            assertFalse(FolderPathPolicy.isSameOrDescendant(Paths.get("C:\\music-evil\\a.mp3"), Paths.get("C:\\music")))
            assertTrue(FolderPathPolicy.isSameOrDescendant(Paths.get("C:\\music\\a.mp3"), Paths.get("C:\\music")))

            // Different volume serial on the source handle is rejected.
            val volumeBackend = HookBackend()
            volumeBackend.handleInfoOverride = { hook, real ->
                if (hook.desired == WinFileFlags.GENERIC_READ && real != null) {
                    real.copy(volumeSerial = real.volumeSerial + 1)
                } else {
                    real
                }
            }
            val volumeScanner = scannerFor(volumeBackend)
            val (volIndex, volMatch) = scan(volumeScanner, root, "trackid")
            val volPart = cache.resolve("volume.part")
            val volFailure = assertFailsWith<FolderException> {
                volumeScanner.copyMatch(volIndex, volMatch, volPart, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, volFailure.issue)
            assertFalse(Files.exists(volPart))
            assertEquals(0, volumeBackend.activeHandles.get())

            // Final handle path outside root (and sibling prefix / UNC / ADS-looking) is rejected.
            val finalBackends = listOf(
                "\\\\?\\" + base.resolve("root-evil").resolve("trackid.mp3"),
                "D:\\music\\trackid.mp3",
                "\\\\?\\UNC\\server\\share\\trackid.mp3",
                "\\\\?\\" + source.toString() + ":stream",
            )
            for (fakeFinal in finalBackends) {
                val backend = HookBackend()
                backend.finalPathOverride = { hook, real ->
                    if (hook.desired == WinFileFlags.GENERIC_READ) fakeFinal else real
                }
                val scanner = scannerFor(backend)
                val (index, match) = scan(scanner, root, "trackid")
                val part = cache.resolve("final-${finalBackends.indexOf(fakeFinal)}.part")
                val failure = assertFailsWith<FolderException> {
                    scanner.copyMatch(index, match, part, Long.MAX_VALUE, { true })
                }
                assertEquals(SaveIssue.INVALID, failure.issue)
                assertFalse(Files.exists(part))
                assertEquals(0, backend.activeHandles.get())
            }

            // Limit smaller than the source file -> INVALID, no part, source untouched.
            val backend = HookBackend()
            val scanner = scannerFor(backend)
            val (index, match) = scan(scanner, root, "trackid")
            val limitedPart = cache.resolve("limited.part")
            val limited = assertFailsWith<FolderException> {
                scanner.copyMatch(index, match, limitedPart, 1024L, { true })
            }
            assertEquals(SaveIssue.INVALID, limited.issue)
            assertFalse(Files.exists(limitedPart))
            assertContentEquals(bytes, Files.readAllBytes(source))

            // The 128 MiB hard cap applies even with a larger caller limit (injected oversized metadata).
            val huge = 128L * 1024 * 1024 + 1L
            val hugeBackend = HookBackend()
            hugeBackend.handleInfoOverride = { hook, real ->
                if (real != null && hook.path.endsWith("trackid.mp3")) real.copy(size = huge) else real
            }
            val hugeScanner = scannerFor(hugeBackend)
            val (hugeIndex, hugeMatch) = scan(hugeScanner, root, "trackid")
            val hugePart = cache.resolve("huge.part")
            val hugeFailure = assertFailsWith<FolderException> {
                hugeScanner.copyMatch(hugeIndex, hugeMatch, hugePart, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, hugeFailure.issue)
            assertFalse(Files.exists(hugePart))
            assertEquals(0, hugeBackend.activeHandles.get())

            // Existing part or part overlapping the source root is rejected without touching existing files.
            val existingPart = cache.resolve("existing.part")
            Files.write(existingPart, byteArrayOf(7, 7, 7))
            val existingFailure = assertFailsWith<FolderException> {
                scanner.copyMatch(index, match, existingPart, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, existingFailure.issue)
            assertContentEquals(byteArrayOf(7, 7, 7), Files.readAllBytes(existingPart))
            val overlappingPart = root.resolve("overlap.part")
            val overlapFailure = assertFailsWith<FolderException> {
                scanner.copyMatch(index, match, overlappingPart, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, overlapFailure.issue)
            assertFalse(Files.exists(overlappingPart))
            assertContentEquals(bytes, Files.readAllBytes(source))
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun changedSizeDuringOrBeforeCopyShortReadAndCancellationNeverWriteSource(): Unit = runBlocking {
        val base = tempDir("xmusic-folder-access-")
        val root = Files.createDirectories(base.resolve("root"))
        val cache = Files.createDirectories(base.resolve("cache"))
        try {
            // Size changed between scan and copy -> identity/size mismatch rejected.
            val sourceA = root.resolve("changed.mp3")
            val originalA = payload(2048)
            Files.write(sourceA, originalA)
            val backendA = HookBackend()
            val scannerA = scannerFor(backendA)
            val (indexA, matchA) = scan(scannerA, root, "changed")
            Files.write(sourceA, byteArrayOf(1, 2, 3), StandardOpenOption.APPEND)
            val sizeBefore = Files.size(sourceA)
            val partA = cache.resolve("changed.part")
            val changedFailure = assertFailsWith<FolderException> {
                scannerA.copyMatch(indexA, matchA, partA, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, changedFailure.issue)
            assertFalse(Files.exists(partA))
            assertEquals(sizeBefore, Files.size(sourceA))
            assertEquals(0, backendA.activeHandles.get())

            // Size/last-write changes during copy -> end verification fails and part is removed.
            val sourceB = root.resolve("during.mp3")
            val originalB = payload(300_000)
            Files.write(sourceB, originalB)
            val backendB = HookBackend()
            var tamper = false
            backendB.readOverride = { hook, buffer, offset, length, realRead ->
                val count = realRead(length)
                if (hook.desired == WinFileFlags.GENERIC_READ && count > 0) tamper = true
                count
            }
            backendB.handleInfoOverride = { hook, real ->
                if (tamper && hook.desired == WinFileFlags.GENERIC_READ && real != null) {
                    real.copy(size = real.size + 1)
                } else {
                    real
                }
            }
            val scannerB = scannerFor(backendB)
            val (indexB, matchB) = scan(scannerB, root, "during")
            val partB = cache.resolve("during.part")
            val duringFailure = assertFailsWith<FolderException> {
                scannerB.copyMatch(indexB, matchB, partB, Long.MAX_VALUE, { true })
            }
            assertTrue(duringFailure.issue == SaveIssue.INVALID || duringFailure.issue == SaveIssue.IO)
            assertFalse(Files.exists(partB))
            assertContentEquals(originalB, Files.readAllBytes(sourceB))
            assertEquals(0, backendB.activeHandles.get())

            // Short read / early EOF fails typed IO, removes the part, and leaves source untouched.
            val sourceC = root.resolve("eof.mp3")
            val originalC = payload(600_000)
            Files.write(sourceC, originalC)
            val backendC = HookBackend()
            var firstRead = true
            backendC.readOverride = { hook, buffer, offset, length, realRead ->
                if (hook.desired == WinFileFlags.GENERIC_READ && hook.path.endsWith("eof.mp3")) {
                    if (firstRead) {
                        firstRead = false
                        realRead(minOf(length, 1024))
                    } else {
                        0
                    }
                } else {
                    realRead(length)
                }
            }
            val scannerC = scannerFor(backendC)
            val (indexC, matchC) = scan(scannerC, root, "eof")
            val partC = cache.resolve("eof.part")
            val eofFailure = assertFailsWith<FolderException> {
                scannerC.copyMatch(indexC, matchC, partC, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.IO, eofFailure.issue)
            assertFalse(Files.exists(partC))
            assertContentEquals(originalC, Files.readAllBytes(sourceC))
            assertEquals(0, backendC.activeHandles.get())

            // Legitimate short reads are looped until the complete file is copied.
            val backendD = HookBackend()
            backendD.readOverride = { hook, buffer, offset, length, realRead ->
                if (hook.desired == WinFileFlags.GENERIC_READ) realRead(minOf(length, 777)) else realRead(length)
            }
            val scannerD = scannerFor(backendD)
            val (indexD, matchD) = scan(scannerD, root, "eof")
            val partD = cache.resolve("chunked.part")
            val copied = scannerD.copyMatch(indexD, matchD, partD, Long.MAX_VALUE, { true })
            assertEquals(originalC.size.toLong(), copied)
            assertContentEquals(originalC, Files.readAllBytes(partD))
            assertContentEquals(originalC, Files.readAllBytes(sourceC))
            assertEquals(0, backendD.activeHandles.get())

            // Generation/stillCurrent turning false mid-copy aborts and removes the part; source untouched.
            val backendE = HookBackend()
            val scannerE = scannerFor(backendE)
            val (indexE, matchE) = scan(scannerE, root, "eof")
            val partE = cache.resolve("stale.part")
            var checks = 0
            val stale = assertFailsWith<FolderException> {
                scannerE.copyMatch(indexE, matchE, partE, Long.MAX_VALUE, {
                    checks++
                    checks < 3
                })
            }
            assertEquals(SaveIssue.INVALID, stale.issue)
            assertFalse(Files.exists(partE))
            assertContentEquals(originalC, Files.readAllBytes(sourceC))
            assertEquals(0, backendE.activeHandles.get())

            // Insufficient free space is reported as SPACE before creating a part.
            val spaceScanner = scannerFor(HookBackend(), freeSpace = { 0L })
            val (spaceIndex, spaceMatch) = scan(spaceScanner, root, "eof")
            val spacePart = cache.resolve("space.part")
            val space = assertFailsWith<FolderException> {
                spaceScanner.copyMatch(spaceIndex, spaceMatch, spacePart, Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.SPACE, space.issue)
            assertFalse(Files.exists(spacePart))
            assertContentEquals(originalC, Files.readAllBytes(sourceC))

            // Incomplete index and stale generation (rescan) are rejected.
            val genScanner = scannerFor(HookBackend())
            val (genIndex, genMatch) = scan(genScanner, root, "eof", generation = 1L)
            val incompleteFailure = assertFailsWith<FolderException> {
                genScanner.copyMatch(genIndex.copy(complete = false), genMatch, cache.resolve("incomplete.part"), Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, incompleteFailure.issue)
            scan(genScanner, root, "eof", generation = 2L)
            val staleGenFailure = assertFailsWith<FolderException> {
                genScanner.copyMatch(genIndex, genMatch, cache.resolve("stale-gen.part"), Long.MAX_VALUE, { true })
            }
            assertEquals(SaveIssue.INVALID, staleGenFailure.issue)
            assertFalse(Files.exists(cache.resolve("incomplete.part")))
            assertFalse(Files.exists(cache.resolve("stale-gen.part")))
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun rootValidationRejectsUnsafeFormsOverlapNetworkCloudAndMissingRoots() {
        val base = tempDir("xmusic-folder-access-")
        val root = Files.createDirectories(base.resolve("root"))
        try {
            val access = WindowsMusicFileAccess()
            val validated = access.validateRoot(root, emptyList())
            assertEquals(root.toRealPath(), validated.canonical)
            assertTrue(validated.chain.isNotEmpty())
            assertTrue(validated.volumeSerial != 0L)

            for (bad in listOf(
                "relative\\music",
                "\\\\server\\share\\music",
                "\\\\?\\C:\\music",
                "C:\\music\\..\\other",
                "C:\\music:ads",
            )) {
                assertTrue(FolderPathPolicy.isDisallowedPathForm(bad), "must reject $bad")
            }
            val relative = assertFailsWith<FolderException> {
                access.validateRoot(Paths.get("relative-folder"), emptyList())
            }
            assertEquals(SaveIssue.INVALID, relative.issue)
            val unc = assertFailsWith<FolderException> {
                access.validateRoot(Paths.get("\\\\server\\share"), emptyList())
            }
            assertEquals(SaveIssue.INVALID, unc.issue)

            // Missing directory -> typed IO (unavailable).
            val missingFailure = assertFailsWith<FolderException> {
                access.validateRoot(base.resolve("does-not-exist"), emptyList())
            }
            assertEquals(SaveIssue.IO, missingFailure.issue)

            // Regular file instead of directory -> INVALID.
            val file = base.resolve("not-a-dir.txt")
            Files.writeString(file, "x")
            val fileFailure = assertFailsWith<FolderException> {
                access.validateRoot(file, emptyList())
            }
            assertEquals(SaveIssue.INVALID, fileFailure.issue)

            // Overlap with profile/cache in either direction is rejected.
            val childOverlap = assertFailsWith<FolderException> {
                access.validateRoot(root, listOf(root.resolve("cache")))
            }
            assertEquals(SaveIssue.INVALID, childOverlap.issue)
            val parentOverlap = assertFailsWith<FolderException> {
                access.validateRoot(root, listOf(base))
            }
            assertEquals(SaveIssue.INVALID, parentOverlap.issue)
            // A sibling cache tree does not overlap.
            assertEquals(root.toRealPath(), access.validateRoot(root, listOf(base.resolve("cache"))).canonical)

            // Injected network drive type (REMOTE=4) is rejected.
            val networkBackend = HookBackend()
            networkBackend.driveTypeOverride = { _, _ -> 4 }
            val networkFailure = assertFailsWith<FolderException> {
                WindowsMusicFileAccess(networkBackend).validateRoot(root, emptyList())
            }
            assertEquals(SaveIssue.INVALID, networkFailure.issue)

            // Injected cloud recall/offline flags on the root or a component are rejected.
            for (flag in listOf(WinAttributes.OFFLINE, WinAttributes.RECALL_ON_OPEN, WinAttributes.RECALL_ON_DATA_ACCESS)) {
                val cloudBackend = HookBackend()
                cloudBackend.pathAttributesOverride = { path, real ->
                    if (FolderPathPolicy.samePath(Paths.get(path), root.toRealPath()) && real != null) {
                        real.copy(rawAttributes = real.rawAttributes or flag)
                    } else {
                        real
                    }
                }
                val cloudFailure = assertFailsWith<FolderException> {
                    WindowsMusicFileAccess(cloudBackend).validateRoot(root, emptyList())
                }
                assertEquals(SaveIssue.INVALID, cloudFailure.issue)
            }

            // Real hidden chosen root is rejected.
            val hiddenRoot = Files.createDirectories(base.resolve("hidden-root"))
            val marked = runCatching { Files.setAttribute(hiddenRoot, "dos:hidden", true) }.isSuccess
            if (marked) {
                try {
                    val hiddenFailure = assertFailsWith<FolderException> {
                        access.validateRoot(hiddenRoot, emptyList())
                    }
                    assertEquals(SaveIssue.INVALID, hiddenFailure.issue)
                } finally {
                    runCatching { Files.setAttribute(hiddenRoot, "dos:hidden", false) }
                }
            }
        } finally {
            deleteRecursively(base)
        }
    }
}
