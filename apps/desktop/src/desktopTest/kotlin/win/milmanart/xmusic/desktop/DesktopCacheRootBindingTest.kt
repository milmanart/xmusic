package win.milmanart.xmusic.desktop

import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.innertube.Quality
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Package F fix round: root binding/creation must verify lexical components before resolving or creating. */
class DesktopCacheRootBindingTest {
    private fun tempDir(prefix: String = "xmusic-root-binding-"): Path = Files.createTempDirectory(prefix)

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    private class FakeHandle(val path: Path, val id: Int) : MusicHandle

    private class FakeWinBackend : WinFileBackend {
        val openCalls = ArrayList<Path>()
        var driveCalls = 0
        var drive: Int = WinFileFlags.DRIVE_FIXED
        var existing: (Path) -> Boolean = { true }
        var attributesFor: (Path) -> Int = { WinAttributes.DIRECTORY }
        var volumeFor: (Path) -> Long = { 7L }
        var finalPathFor: (Path) -> String? = { it.toString() }
        var queryOverride: ((Path) -> PathAttributesQuery)? = null
        var failOpen: (Path) -> Boolean = { false }
        private var nextId = 0
        private val pathIds = HashMap<String, Int>()

        private fun normalized(raw: String): Path? = try {
            Paths.get(raw).toAbsolutePath().normalize()
        } catch (_: Throwable) {
            null
        }

        override fun driveType(rootPath: String): Int {
            driveCalls++
            return drive
        }

        override fun pathAttributes(path: String): PathAttributes? =
            (queryPathAttributes(path) as? PathAttributesQuery.Present)?.attributes

        override fun queryPathAttributes(path: String): PathAttributesQuery {
            val normalized = normalized(path) ?: return PathAttributesQuery.Indeterminate(-1)
            queryOverride?.let { return it(normalized) }
            if (!existing(normalized)) return PathAttributesQuery.Missing
            return PathAttributesQuery.Present(PathAttributes(attributesFor(normalized), 0L, 0L))
        }

        override fun open(
            path: String,
            desiredAccess: Int,
            shareMode: Int,
            disposition: Int,
            flags: Int,
        ): MusicHandle? {
            val normalized = normalized(path) ?: return null
            openCalls.add(normalized)
            if (!existing(normalized) || failOpen(normalized)) return null
            val key = FolderPathPolicy.comparisonText(normalized)
            val id = pathIds.getOrPut(key) { ++nextId }
            return FakeHandle(normalized, id)
        }

        override fun handleInfo(handle: MusicHandle): FileStamp? {
            val hook = handle as? FakeHandle ?: return null
            return FileStamp(
                volumeSerial = volumeFor(hook.path),
                fileId = hook.id.toLong(),
                size = 0L,
                lastWriteTime = 0L,
                attributes = attributesFor(hook.path),
                linkCount = 1,
            )
        }

        override fun finalPath(handle: MusicHandle): String? {
            val hook = handle as? FakeHandle ?: return null
            return finalPathFor(hook.path)
        }

        override fun read(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int = 0
        override fun write(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int = 0
        override fun flush(handle: MusicHandle): Boolean = true
        override fun close(handle: MusicHandle) = Unit
    }

    private fun same(first: Path, second: Path): Boolean = FolderPathPolicy.samePath(first, second)

    @Test
    fun windowsRootBindChecksDriveAndHandleChainWithoutToRealPath() {
        val base = tempDir()
        try {
            // Nonexistent lexical root: binding must rely only on the injected handle backend, never toRealPath().
            val root = base.resolve("virtual").resolve("profile").resolve("downloads")
            val backend = FakeWinBackend()
            val cache = DesktopCacheAccess(root, backend = backend)
            assertTrue(cache.bindRoot())
            assertEquals(root.toAbsolutePath().normalize(), cache.canonicalRootPath())
            assertTrue(backend.driveCalls >= 1)
            assertTrue(backend.openCalls.isNotEmpty())

            // driveType is rejected before any component is opened.
            val deniedDrive = FakeWinBackend().also { it.drive = 4 }
            val deniedCache = DesktopCacheAccess(root, backend = deniedDrive)
            assertFalse(deniedCache.bindRoot())
            assertEquals(1, deniedDrive.driveCalls)
            assertTrue(deniedDrive.openCalls.isEmpty(), "disallowed drive type must reject before opening components")

            // Reparse/cloud/device attributes on the chosen root reject immediately without descending further.
            val chainSize = FolderPathPolicy.parentChain(root.toAbsolutePath().normalize()).size
            fun rejects(onRoot: FakeWinBackend.() -> Unit) {
                val b = FakeWinBackend().also(onRoot)
                assertFalse(DesktopCacheAccess(root, backend = b).bindRoot())
                assertEquals(chainSize, b.openCalls.size, "must stop at the rejected component")
            }
            rejects { attributesFor = { p -> if (same(p, root)) WinAttributes.DIRECTORY or WinAttributes.REPARSE_POINT else WinAttributes.DIRECTORY } }
            rejects { attributesFor = { p -> if (same(p, root)) WinAttributes.DIRECTORY or WinAttributes.OFFLINE else WinAttributes.DIRECTORY } }
            rejects { attributesFor = { p -> if (same(p, root)) WinAttributes.DIRECTORY or WinAttributes.RECALL_ON_OPEN else WinAttributes.DIRECTORY } }
            rejects { attributesFor = { p -> if (same(p, root)) WinAttributes.DIRECTORY or WinAttributes.DEVICE else WinAttributes.DIRECTORY } }
            rejects { volumeFor = { p -> if (same(p, root)) 9L else 7L } }

            // Parent-child continuity mismatch in the handles' final paths is rejected.
            val mismatched = FakeWinBackend().also {
                it.finalPathFor = { p ->
                    if (same(p, root)) base.resolve("other-parent").resolve("downloads").toString() else p.toString()
                }
            }
            assertFalse(DesktopCacheAccess(root, backend = mismatched).bindRoot())

            // Hidden/system on the bound root are rechecked by rootStillBound().
            val hiddenBackend = FakeWinBackend()
            val hiddenCache = DesktopCacheAccess(root, backend = hiddenBackend)
            assertTrue(hiddenCache.bindRoot())
            assertTrue(hiddenCache.rootStillBound())
            hiddenBackend.attributesFor = { p ->
                if (same(p, root)) WinAttributes.DIRECTORY or WinAttributes.HIDDEN else WinAttributes.DIRECTORY
            }
            assertFalse(hiddenCache.rootStillBound())

            // Existing-ancestor precreate verification rejects an unsafe ancestor and allows a missing suffix.
            val reparseAncestor = FakeWinBackend().also { b ->
                b.attributesFor = { p ->
                    if (same(p, base)) WinAttributes.DIRECTORY or WinAttributes.REPARSE_POINT else WinAttributes.DIRECTORY
                }
            }
            assertFalse(DesktopCacheAccess(root, backend = reparseAncestor).verifyRootAncestorsForCreate())
            val rootParent = assertNotNull(root.parent)
            val missingSuffix = FakeWinBackend().also { b ->
                b.existing = { p -> !same(p, root) && !same(p, rootParent) }
            }
            assertTrue(DesktopCacheAccess(root, backend = missingSuffix).verifyRootAncestorsForCreate())

            // Indeterminate attribute-query errors (access denied / IO) are not confirmed absence and must reject.
            val indeterminate = FakeWinBackend().also { b ->
                b.existing = { p -> !same(p, root) && !same(p, rootParent) }
                b.queryOverride = { p ->
                    if (same(p, rootParent)) PathAttributesQuery.Indeterminate(5)
                    else if (b.existing(p)) PathAttributesQuery.Present(PathAttributes(b.attributesFor(p), 0L, 0L))
                    else PathAttributesQuery.Missing
                }
            }
            val indeterminateCache = DesktopCacheAccess(root, backend = indeterminate)
            assertFalse(indeterminateCache.verifyRootAncestorsForCreate())
            assertFalse(indeterminateCache.ensureRootDirectory())
            assertFalse(Files.exists(rootParent), "indeterminate verification must not create directories")
            assertTrue(
                indeterminate.openCalls.none { same(it, root) },
                "must stop at the indeterminate ancestor before querying the full downloads path",
            )

            // A component that exists (Present) but cannot be opened is not confirmed absent either.
            val presentButUnopenable = FakeWinBackend().also { b ->
                b.existing = { p -> !same(p, root) }
                b.failOpen = { p -> same(p, rootParent) }
            }
            assertFalse(DesktopCacheAccess(root, backend = presentButUnopenable).verifyRootAncestorsForCreate())
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun windowsEnsureRootDirectoryCreatesConfirmedMissingSuffixAndBinds() {
        val base = tempDir()
        try {
            val profile = base.resolve("new-profile")
            val root = profile.resolve("downloads")
            val backend = FakeWinBackend().also { b ->
                b.existing = { p -> Files.exists(p) }
                b.attributesFor = { p -> if (Files.isDirectory(p)) WinAttributes.DIRECTORY else 0 }
            }
            val cache = DesktopCacheAccess(root, backend = backend)
            assertTrue(cache.ensureRootDirectory())
            assertTrue(Files.isDirectory(root), "confirmed missing components are created component-by-component")
            assertTrue(cache.rootStillBound())
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun symlinkedAncestorIsRejectedBeforeBindingAndBeforeCreatingDownloads() = runBlocking<Unit> {
        val base = tempDir()
        try {
            val realProfile = Files.createDirectories(base.resolve("real-profile"))
            val linkProfile = base.resolve("link-profile")
            val linked = runCatching { Files.createSymbolicLink(linkProfile, realProfile) }.isSuccess
            if (!linked) return@runBlocking
            val root = Files.createDirectories(realProfile.resolve("downloads"))
            assertFalse(
                DesktopCacheAccess(linkProfile.resolve("downloads")).bindRoot(),
                "symlinked ancestor must not bind",
            )
            assertTrue(DesktopCacheAccess(root).bindRoot())

            // Store initialization must not create downloads/ through a symlinked profile directory.
            val external = Files.createDirectories(base.resolve("external"))
            val link2 = base.resolve("link2")
            val linked2 = runCatching { Files.createSymbolicLink(link2, external) }.isSuccess
            assertTrue(linked2)
            val store = DesktopDownloads(
                profileDir = link2,
                downloadAudio = { _, _, _, _ -> 0L },
                qualityProvider = { Quality.HIGH },
                toast = {},
            )
            try {
                assertEquals(DownloadsInitState.FAILED, store.awaitInitialized())
                assertFalse(
                    Files.exists(external.resolve("downloads")),
                    "must verify existing ancestors before creating downloads/ inside a symlink target",
                )
            } finally {
                store.closeAndJoin()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun indeterminatePathLookupPreventsSafeDeleteAndMove() {
        val base = tempDir()
        try {
            val root = Files.createDirectories(base.resolve("downloads"))
            val backend = FakeWinBackend().also { b ->
                b.existing = { Files.exists(it) }
                b.attributesFor = { p -> if (Files.isDirectory(p)) WinAttributes.DIRECTORY else 0 }
            }
            val cache = DesktopCacheAccess(root, backend = backend)
            assertTrue(cache.bindRoot())
            val target = root.resolve("target.bin")
            val source = root.resolve("source.bin")
            Files.write(target, byteArrayOf(1, 2, 3))
            Files.write(source, byteArrayOf(4, 5, 6))
            backend.queryOverride = { p ->
                when {
                    same(p, target) -> PathAttributesQuery.Indeterminate(5)
                    Files.exists(p) -> PathAttributesQuery.Present(
                        PathAttributes(if (Files.isDirectory(p)) WinAttributes.DIRECTORY else 0, 0L, 0L),
                    )
                    else -> PathAttributesQuery.Missing
                }
            }
            assertFalse(cache.safeDeleteFile(target), "indeterminate presence must fail closed, not report deleted")
            assertTrue(Files.exists(target))
            assertFalse(cache.safeMoveReplacing(source, target), "indeterminate target must never be replaced")
            assertTrue(Files.exists(source))
            assertTrue(Files.readAllBytes(target).contentEquals(byteArrayOf(1, 2, 3)))
        } finally {
            deleteRecursively(base)
        }
    }
}
