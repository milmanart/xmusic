package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.SaveIssue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopMusicFolderScannerTest {
    private class FakeNode(
        var directory: Boolean,
        var rawAttributes: Int = if (directory) WinAttributes.DIRECTORY else WinAttributes.ARCHIVE,
        var size: Long = 100L,
        var lastWrite: Long = 1000L,
        var linkCount: Int = 1,
        var volumeSerial: Long = 7L,
        var fileId: Long = 0L,
    ) {
        val children = LinkedHashMap<String, FakeNode>()
    }

    private class FakeFs(val root: Path) : MusicFileSystem {
        private val rootNode = FakeNode(directory = true)
        private var nextFileId = 100L
        val attributeCalls = AtomicInteger()
        val stampCalls = AtomicInteger()
        val listCalls = AtomicInteger()
        val copyCalls = AtomicInteger()
        var validateFailure: FolderException? = null
        var copyResult: Long = 0L
        var onAttributes: ((Path) -> Unit)? = null
        var onStamp: ((Path) -> Unit)? = null
        var onList: ((Path) -> Unit)? = null
        val listHandlers = HashMap<String, (Path) -> List<String>?>()
        val attributeHandlers = HashMap<String, (Path) -> PathAttributes?>()

        fun addDirectory(relative: String, rawAttributes: Int = WinAttributes.DIRECTORY): FakeNode {
            val node = resolveOrCreateParent(relative)
            node.directory = true
            node.rawAttributes = rawAttributes
            return node
        }

        fun addFile(
            relative: String,
            rawAttributes: Int = WinAttributes.ARCHIVE,
            size: Long = 100L,
            linkCount: Int = 1,
            volumeSerial: Long = 7L,
            lastWrite: Long? = null,
        ): FakeNode {
            val segments = relative.split('/')
            var current = rootNode
            for (i in 0 until segments.size - 1) {
                current = current.children.getOrPut(segments[i]) { FakeNode(directory = true) }
            }
            val leafName = segments.last()
            val node = FakeNode(
                directory = false,
                rawAttributes = rawAttributes,
                size = size,
                lastWrite = lastWrite ?: (1000L + nextFileId),
                linkCount = linkCount,
                volumeSerial = volumeSerial,
                fileId = nextFileId++,
            )
            current.children[leafName] = node
            return node
        }

        private fun resolveOrCreateParent(relative: String): FakeNode {
            var current = rootNode
            for (segment in relative.split('/')) {
                current = current.children.getOrPut(segment) { FakeNode(directory = true) }
            }
            return current
        }

        private fun find(path: Path): FakeNode? {
            val normalized = path.toAbsolutePath().normalize()
            if (!FolderPathPolicy.isSameOrDescendant(normalized, root)) return null
            val relative = root.relativize(normalized)
            if (relative.toString().isEmpty()) return rootNode
            var current = rootNode
            for (index in 0 until relative.nameCount) {
                val name = relative.getName(index).toString()
                current = current.children[name] ?: return null
            }
            return current
        }

        private fun stampOf(node: FakeNode): FileStamp = FileStamp(
            volumeSerial = node.volumeSerial,
            fileId = node.fileId,
            size = node.size,
            lastWriteTime = node.lastWrite,
            attributes = node.rawAttributes,
            linkCount = node.linkCount,
        )

        override fun validateRoot(root: Path, forbiddenRoots: List<Path>): ValidatedRoot {
            validateFailure?.let { throw it }
            return ValidatedRoot(
                canonical = root,
                chain = listOf(StampedPath(root, stampOf(rootNode))),
                volumeSerial = rootNode.volumeSerial,
            )
        }

        override fun attributes(path: Path): PathAttributes? {
            attributeCalls.incrementAndGet()
            onAttributes?.invoke(path)
            attributeHandlers[FolderPathPolicy.comparisonText(path)]?.let { return it(path) }
            val node = find(path) ?: return null
            return PathAttributes(node.rawAttributes, node.size, node.lastWrite)
        }

        override fun listDirectory(directory: Path): List<String>? {
            listCalls.incrementAndGet()
            onList?.invoke(directory)
            listHandlers[FolderPathPolicy.comparisonText(directory)]?.let { return it(directory) }
            val node = find(directory) ?: return null
            return node.children.keys.toList()
        }

        override fun stamp(path: Path): FileStamp? {
            stampCalls.incrementAndGet()
            onStamp?.invoke(path)
            val node = find(path) ?: return null
            return stampOf(node)
        }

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
        ): Long {
            copyCalls.incrementAndGet()
            return copyResult
        }
    }

    private val root: Path = Paths.get("C:\\Library")

    private fun scanner(fs: FakeFs, maxDepth: Int = DesktopMusicFolderScanner.MAX_DEPTH, maxEntries: Int = DesktopMusicFolderScanner.MAX_ENTRIES, maxTextBytes: Long = DesktopMusicFolderScanner.MAX_TEXT_BYTES): DesktopMusicFolderScanner =
        DesktopMusicFolderScanner(
            fs = fs,
            forbiddenRoots = { emptyList() },
            freeSpace = { Long.MAX_VALUE },
            maxDepth = maxDepth,
            maxEntries = maxEntries,
            maxTextBytes = maxTextBytes,
        )

    private fun song(videoId: String, vararg artists: String, title: String = ""): Song =
        Song(videoId = videoId, title = title, artists = artists.toList())

    @Test
    fun acceptsOnlySupportedAudioExtensionsAndKeepsOriginalPaths(): Unit = runBlocking {
        val fs = FakeFs(root)
        val accepted = listOf(
            "abcdefghijk.mp3",
            "video2.WEBM",
            "song3.Opus",
            "song4.OGG",
            "song5.flac",
            "song6.m4a",
            "song7.wav",
            "song8.AAC",
            "nested/sub/folderhit.Mp3",
        )
        for (relative in accepted) fs.addFile(relative)
        fs.addFile("cover.jpg")
        fs.addFile("readme.txt")
        fs.addFile("song.mp3.bak")
        fs.addFile("video.mp4")
        fs.addFile("noext")
        fs.addFile("song.mp3x")
        fs.addFile(".dotfile.mp3")
        fs.addFile(".dotdir/inside.mp3")

        val index = scanner(fs).indexFolder(root, 42)
        assertEquals(42, index.generation)
        assertEquals(root, index.root)
        assertTrue(index.complete)
        assertEquals(9, index.matches.size)
        assertTrue(index.matches.containsKey("abcdefghijk"))
        assertTrue(index.matches.containsKey("video2"))
        assertTrue(index.matches.containsKey("song3"))
        assertTrue(index.matches.containsKey("song4"))
        assertTrue(index.matches.containsKey("song5"))
        assertTrue(index.matches.containsKey("song6"))
        assertTrue(index.matches.containsKey("song7"))
        assertTrue(index.matches.containsKey("song8"))
        assertTrue(index.matches.containsKey("folderhit"))
        assertFalse(index.matches.containsKey("cover"))
        assertFalse(index.matches.containsKey("readme"))
        assertFalse(index.matches.containsKey("song"))
        assertFalse(index.matches.containsKey("video"))
        assertFalse(index.matches.containsKey("noext"))
        assertFalse(index.matches.containsKey("dotfile"))
        assertFalse(index.matches.containsKey("inside"))
        assertEquals(root.resolve("abcdefghijk.mp3"), index.matches["abcdefghijk"])
        assertEquals(root.resolve("nested/sub/folderhit.Mp3"), index.matches["folderhit"])
        val result = scanner(fs).match(index, song("folderhit"))
        assertIs<FolderMatch.Unique>(result)
        assertEquals(root.resolve("nested/sub/folderhit.Mp3"), result.path)
        assertEquals(0, fs.copyCalls.get(), "scanning must not read/copy audio")
    }

    @Test
    fun normalizesCaseUnicodeCyrillicWhitespaceAndLastSuffix(): Unit = runBlocking {
        val fs = FakeFs(root)
        fs.addFile("Track Name.MP3")
        fs.addFile("Cafe\u0301.mp3") // NFD decomposed filename
        fs.addFile("Артист   -   Песня.mp3")
        fs.addFile("Ёлка - Песня.ogg")
        fs.addFile("Мультимир.flac")
        fs.addFile("a.b.webm")
        fs.addFile("Song\u00A0Name.wav")

        val index = scanner(fs).indexFolder(root, 1)
        assertTrue(index.complete)
        // Windows case-insensitive recording + whitespace/case normalization of the song ID.
        assertEquals(FolderMatch.Unique(root.resolve("Track Name.MP3")), scanner(fs).match(index, song("  TRACK   NAME ")))
        assertEquals(FolderMatch.Unique(root.resolve("Track Name.MP3")), scanner(fs).match(index, song("track name")))
        // NFD filename normalized to NFC; NFC song ID matches.
        assertEquals(FolderMatch.Unique(root.resolve("Cafe\u0301.mp3")), scanner(fs).match(index, song("Caf\u00e9")))
        // artistLine + " - " + title, normalized.
        assertEquals(
            FolderMatch.Unique(root.resolve("Артист   -   Песня.mp3")),
            scanner(fs).match(index, song("missing", "Артист", title = "Песня")),
        )
        assertEquals(
            FolderMatch.Unique(root.resolve("Ёлка - Песня.ogg")),
            scanner(fs).match(index, song("nope", "Ёлка", title = "ПЕСНЯ")),
        )
        // Cyrillic video ID with case normalization.
        assertEquals(FolderMatch.Unique(root.resolve("Мультимир.flac")), scanner(fs).match(index, song("мультимир")))
        // Last suffix is removed only: "a.b.webm" -> stem "a.b".
        assertEquals(FolderMatch.Unique(root.resolve("a.b.webm")), scanner(fs).match(index, song("A.B")))
        // Non-breaking/unicode whitespace collapses too.
        assertEquals(FolderMatch.Unique(root.resolve("Song\u00A0Name.wav")), scanner(fs).match(index, song("song name")))
    }

    @Test
    fun skipsHiddenSystemReparseOfflineRecallDotAndInaccessibleEntries(): Unit = runBlocking {
        val fs = FakeFs(root)
        fs.addFile("good.mp3")
        fs.addFile("hidden.mp3", WinAttributes.ARCHIVE or WinAttributes.HIDDEN)
        fs.addFile("system.mp3", WinAttributes.ARCHIVE or WinAttributes.SYSTEM)
        fs.addFile("link.mp3", WinAttributes.ARCHIVE or WinAttributes.REPARSE_POINT)
        fs.addFile("offline.mp3", WinAttributes.ARCHIVE or WinAttributes.OFFLINE)
        fs.addFile("recall1.mp3", WinAttributes.ARCHIVE or WinAttributes.RECALL_ON_OPEN)
        fs.addFile("recall2.mp3", WinAttributes.ARCHIVE or WinAttributes.RECALL_ON_DATA_ACCESS)
        fs.addFile("special.mp3", WinAttributes.ARCHIVE or WinAttributes.DEVICE)
        fs.addFile("hiddenDir/inside.mp3")
        fs.addDirectory("hiddenDir", WinAttributes.DIRECTORY or WinAttributes.HIDDEN)
        fs.addFile("systemDir/inside.mp3")
        fs.addDirectory("systemDir", WinAttributes.DIRECTORY or WinAttributes.SYSTEM)
        fs.addFile("junction/jinside.mp3")
        fs.addDirectory("junction", WinAttributes.DIRECTORY or WinAttributes.REPARSE_POINT)
        fs.addFile("offlineDir/offinside.mp3")
        fs.addDirectory("offlineDir", WinAttributes.DIRECTORY or WinAttributes.OFFLINE)
        fs.addFile(".dot.mp3")
        fs.addFile(".cache/cachehit.mp3")
        fs.addFile("inaccessibleDir/inhidden.mp3")
        fs.addDirectory("inaccessibleDir")
        fs.addFile("inaccessible.mp3")
        fs.addFile("okdir/nested.mp3")

        val hiddenDirKey = FolderPathPolicy.comparisonText(root.resolve("inaccessibleDir"))
        fs.listHandlers[hiddenDirKey] = { null }
        val inaccessibleFileKey = FolderPathPolicy.comparisonText(root.resolve("inaccessible.mp3"))
        fs.attributeHandlers[inaccessibleFileKey] = { null }

        val index = scanner(fs).indexFolder(root, 1)
        assertFalse(index.complete, "denied directory enumeration must make the index incomplete")
        assertEquals(setOf("good", "nested"), index.matches.keys)
        for (excluded in listOf(
            "hidden", "system", "link", "offline", "recall1", "recall2", "special",
            "inside", "jinside", "offinside", "dot", "cachehit", "inhidden", "inaccessible",
        )) {
            assertFalse(index.matches.containsKey(excluded), "excluded key leaked: $excluded")
        }
        assertEquals(FolderMatch.Incomplete, scanner(fs).match(index, song("good")))
        assertEquals(FolderMatch.Incomplete, scanner(fs).match(index, song("nested")))
        assertEquals(FolderMatch.Incomplete, scanner(fs).match(index, song("hidden")))
    }

    @Test
    fun duplicateStemsBecomePermanentlyAmbiguousEvenOnThirdHit(): Unit = runBlocking {
        val fs = FakeFs(root)
        fs.addFile("dup.mp3")
        fs.addFile("one/dup.ogg")
        fs.addFile("two/dup.flac")
        fs.addFile("pair.mp3")
        fs.addFile("pair.WEBM")
        fs.addFile("ext.mp3")
        fs.addFile("artist - title.mp3")
        fs.addFile("sub/artist - title.ogg")

        val index = scanner(fs).indexFolder(root, 1)
        assertTrue(index.complete)
        assertTrue(index.matches.containsKey("dup"))
        assertNull(index.matches["dup"], "three matches remain ambiguous/null")
        assertTrue(index.matches.containsKey("pair"))
        assertNull(index.matches["pair"])
        assertEquals(root.resolve("ext.mp3"), index.matches["ext"])
        assertEquals(FolderMatch.Ambiguous, scanner(fs).match(index, song("dup")))
        assertEquals(FolderMatch.Ambiguous, scanner(fs).match(index, song("pair")))
        assertEquals(FolderMatch.Ambiguous, scanner(fs).match(index, song("missing", "Artist", title = "Title")))
        assertEquals(FolderMatch.Unique(root.resolve("ext.mp3")), scanner(fs).match(index, song("ext")))
    }

    @Test
    fun uniqueIdPriorityAndSeparatelyUniqueArtistTitleFallback(): Unit = runBlocking {
        val fs = FakeFs(root)
        fs.addFile("unique-id.mp3")
        fs.addFile("dup-id.mp3")
        fs.addFile("sub/dup-id.ogg")
        fs.addFile("Artist One - Song One.ogg")
        fs.addFile("Dup Artist - Dup Song.mp3")
        fs.addFile("sub/Dup Artist - Dup Song.flac")
        fs.addFile("Fallback Artist - Fallback Song.wav")

        val index = scanner(fs).indexFolder(root, 1)
        assertTrue(index.complete)
        // Unique ID wins over a separately unique artist-title.
        assertEquals(
            FolderMatch.Unique(root.resolve("unique-id.mp3")),
            scanner(fs).match(index, song("unique-id", "Fallback Artist", title = "Fallback Song")),
        )
        // Unique ID wins even when artist-title is ambiguous.
        assertEquals(
            FolderMatch.Unique(root.resolve("unique-id.mp3")),
            scanner(fs).match(index, song("unique-id", "Dup Artist", title = "Dup Song")),
        )
        // Ambiguous ID falls back only to a separately unique artist-title.
        assertEquals(
            FolderMatch.Unique(root.resolve("Fallback Artist - Fallback Song.wav")),
            scanner(fs).match(index, song("dup-id", "Fallback Artist", title = "Fallback Song")),
        )
        // Both keys ambiguous -> AMBIGUOUS.
        assertEquals(
            FolderMatch.Ambiguous,
            scanner(fs).match(index, song("dup-id", "Dup Artist", title = "Dup Song")),
        )
        // Absent ID + ambiguous artist-title -> AMBIGUOUS (not Missing).
        assertEquals(
            FolderMatch.Ambiguous,
            scanner(fs).match(index, song("absent-id", "Dup Artist", title = "Dup Song")),
        )
        // Absent ID + unique artist-title -> Unique.
        assertEquals(
            FolderMatch.Unique(root.resolve("Artist One - Song One.ogg")),
            scanner(fs).match(index, song("absent-id", "Artist One", title = "Song One")),
        )
        // Blank videoId still allows unique artist-title fallback.
        assertEquals(
            FolderMatch.Unique(root.resolve("Fallback Artist - Fallback Song.wav")),
            scanner(fs).match(index, song("  ", "Fallback Artist", title = "Fallback Song")),
        )
        // Nothing matches -> Missing; blank artist/title never builds an artist-title key.
        assertEquals(FolderMatch.Missing, scanner(fs).match(index, song("none", "Nobody", title = "Nothing")))
        assertEquals(FolderMatch.Missing, scanner(fs).match(index, song("none", title = "Fallback Song")))
        // Incomplete index never returns a winner, even for a unique ID.
        val incomplete = index.copy(complete = false)
        assertEquals(
            FolderMatch.Incomplete,
            scanner(fs).match(incomplete, song("unique-id")),
        )
        assertEquals(FolderMatch.Incomplete, scanner(fs).match(incomplete, song("none")))
    }

    @Test
    fun boundsProducePartialIndexAndNoArbitraryWinner(): Unit = runBlocking {
        assertEquals(32, DesktopMusicFolderScanner.MAX_DEPTH)
        assertEquals(100_000, DesktopMusicFolderScanner.MAX_ENTRIES)
        assertEquals(16L * 1024 * 1024, DesktopMusicFolderScanner.MAX_TEXT_BYTES)

        // Depth bound: root (0) -> a (1) -> b (2) -> c (3); c's children are beyond depth 2.
        val deepFs = FakeFs(root)
        deepFs.addFile("shallow.mp3")
        deepFs.addFile("a/b/c/deep.mp3")
        val deepScanner = scanner(deepFs, maxDepth = 2)
        val deepIndex = deepScanner.indexFolder(root, 1)
        assertFalse(deepIndex.complete)
        assertEquals(FolderMatch.Incomplete, deepScanner.match(deepIndex, song("shallow")))
        assertEquals(FolderMatch.Incomplete, deepScanner.match(deepIndex, song("deep")))

        // Entry bound: 4 entries visited with maxEntries=3 truncates.
        val entryFs = FakeFs(root)
        entryFs.addFile("wanted.mp3")
        entryFs.addFile("b.mp3")
        entryFs.addFile("c.mp3")
        entryFs.addFile("d.mp3")
        val entryScanner = scanner(entryFs, maxEntries = 3)
        val entryIndex = entryScanner.indexFolder(root, 1)
        assertFalse(entryIndex.complete)
        assertEquals(FolderMatch.Incomplete, entryScanner.match(entryIndex, song("wanted")))

        // Text bound: key + path text over the limit truncates.
        val textFs = FakeFs(root)
        textFs.addFile("longfilenamefortest.mp3")
        val textScanner = scanner(textFs, maxTextBytes = 16)
        val textIndex = textScanner.indexFolder(root, 1)
        assertFalse(textIndex.complete)
        assertEquals(FolderMatch.Incomplete, textScanner.match(textIndex, song("longfilenamefortest")))

        // Exactly at the bound is still complete (no truncation).
        val exactFs = FakeFs(root)
        exactFs.addFile("abc.mp3")
        val key = "abc"
        val pathText = root.resolve("abc.mp3").toString()
        val exactBytes = key.toByteArray(Charsets.UTF_8).size.toLong() + pathText.toByteArray(Charsets.UTF_8).size.toLong()
        val exactIndex = scanner(exactFs, maxTextBytes = exactBytes).indexFolder(root, 1)
        assertTrue(exactIndex.complete)
    }

    @Test
    fun unexpectedEnumerationErrorsProducePartialAndRootFailuresAreTyped(): Unit = runBlocking {
        val fs = FakeFs(root)
        fs.addFile("wanted.mp3")
        val dirKey = FolderPathPolicy.comparisonText(root)
        fs.listHandlers[dirKey] = { throw IllegalStateException("unexpected disk failure") }
        val index = scanner(fs).indexFolder(root, 1)
        assertFalse(index.complete)
        assertEquals(FolderMatch.Incomplete, scanner(fs).match(index, song("wanted")))

        val subFs = FakeFs(root)
        subFs.addFile("wanted.mp3")
        subFs.addFile("a/b.mp3")
        subFs.listHandlers[FolderPathPolicy.comparisonText(root.resolve("a"))] = { throw FolderException(SaveIssue.IO) }
        val subIndex = scanner(subFs).indexFolder(root, 1)
        assertFalse(subIndex.complete)
        assertEquals(FolderMatch.Incomplete, scanner(subFs).match(subIndex, song("wanted")))

        val deniedRootFs = FakeFs(root)
        deniedRootFs.addFile("wanted.mp3")
        deniedRootFs.listHandlers[FolderPathPolicy.comparisonText(root)] = { null }
        val denied = assertFailsWith<FolderException> {
            scanner(deniedRootFs).indexFolder(root, 1)
        }
        assertEquals(SaveIssue.IO, denied.issue, "denied root enumeration fails the scan instead of an empty index")

        val failingFs = FakeFs(root)
        failingFs.validateFailure = FolderException(SaveIssue.INVALID)
        val failure = assertFailsWith<FolderException> { scanner(failingFs).indexFolder(root, 1) }
        assertEquals(SaveIssue.INVALID, failure.issue)
        assertNull(failure.message)
        assertNull(failure.cause)
        assertFalse(failure.toString().contains(root.toString()))
    }

    @Test
    fun cancellationBetweenVisitsAndBeforePublishPropagatesWithoutIndex(): Unit = runBlocking {
        // Cancel on the last (only) entry: scanner must not publish an index.
        val fs = FakeFs(root)
        fs.addFile("only.mp3")
        val jobRef = AtomicReference<kotlinx.coroutines.Job?>()
        fs.onAttributes = {
            val job = jobRef.get()
            if (job != null) {
                job.cancel()
                jobRef.set(null)
            }
        }
        val scan = scanner(fs)
        val resultRef = AtomicReference<FolderIndex?>()
        val job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            resultRef.set(scan.indexFolder(root, 1))
        }
        jobRef.set(job)
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertNull(resultRef.get(), "cancelled scan must not publish an index")

        // Direct CancellationException from filesystem injection propagates unchanged.
        val cancelFs = FakeFs(root)
        cancelFs.addFile("only.mp3")
        cancelFs.listHandlers[FolderPathPolicy.comparisonText(root)] = { throw CancellationException("stop") }
        assertFailsWith<CancellationException> {
            scanner(cancelFs).indexFolder(root, 1)
        }
    }

    @Test
    fun scanningNeverCallsCopyOrReadsContentAndRealTempTreeWorks(): Unit = runBlocking {
        val temp = Files.createTempDirectory("xmusic-folder-scan-real-")
        try {
            val canonical = temp.toRealPath()
            Files.write(canonical.resolve("RealVideo.MP3"), byteArrayOf(1, 2, 3, 4, 5))
            Files.write(canonical.resolve("Ёлка - Песня.m4a"), byteArrayOf(9, 8, 7))
            val nested = Files.createDirectories(canonical.resolve("nested"))
            Files.write(nested.resolve("NestedTrack.webm"), ByteArray(2048) { it.toByte() })
            Files.write(canonical.resolve("ignore.txt"), "text".toByteArray())
            Files.write(canonical.resolve("hidden.mp3"), ByteArray(4))
            runCatching { Files.setAttribute(canonical.resolve("hidden.mp3"), "dos:hidden", true) }

            val realScanner = DesktopMusicFolderScanner(forbiddenRoots = { emptyList() })
            val index = realScanner.indexFolder(canonical, 5)
            assertEquals(5, index.generation)
            assertEquals(canonical, index.root)
            assertTrue(index.complete, "real temp tree should index completely")
            assertEquals(FolderMatch.Unique(canonical.resolve("RealVideo.MP3")), realScanner.match(index, song("RealVideo")))
            assertEquals(
                FolderMatch.Unique(canonical.resolve("Ёлка - Песня.m4a")),
                realScanner.match(index, song("missing", "Ёлка", title = "Песня")),
            )
            assertEquals(
                FolderMatch.Unique(canonical.resolve("nested/NestedTrack.webm")),
                realScanner.match(index, song("NestedTrack")),
            )
            assertFalse(index.matches.containsKey("hidden"))
            assertFalse(index.matches.containsKey("ignore"))
            runCatching { Files.setAttribute(canonical.resolve("hidden.mp3"), "dos:hidden", false) }
        } finally {
            runCatching {
                Files.walk(temp).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            }
        }
    }
}
