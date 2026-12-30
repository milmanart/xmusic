package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.SaveIssue
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer
import java.util.Locale
import java.util.regex.Pattern

internal data class FolderConfig(
    val root: Path?,
    val allowNetwork: Boolean,
    val blocked: Boolean = false,
)

internal data class FolderIndex(
    val generation: Long,
    val root: Path,
    val matches: Map<String, Path?>,
    val complete: Boolean,
)

internal sealed interface FolderMatch {
    data class Unique(val path: Path) : FolderMatch
    data object Missing : FolderMatch
    data object Ambiguous : FolderMatch
    data object Incomplete : FolderMatch
}

private val FOLDER_WHITESPACE = Pattern.compile("[\\s\\p{Z}]+", Pattern.UNICODE_CHARACTER_CLASS)

/** NFC, trim, collapse whitespace and locale-root lowercase (same normalization for stems, IDs and artist-title). */
internal fun normalizeFolderKey(raw: String): String {
    val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC).trim()
    if (normalized.isEmpty()) return ""
    val collapsed = FOLDER_WHITESPACE.matcher(normalized).replaceAll(" ").trim()
    return collapsed.lowercase(Locale.ROOT)
}

private val ACCEPTED_AUDIO_EXTENSIONS = setOf(
    ".webm", ".opus", ".ogg", ".mp3", ".flac", ".m4a", ".wav", ".aac",
)

private fun acceptsAudioExtension(fileName: String): Boolean {
    val dot = fileName.lastIndexOf('.')
    if (dot <= 0 || dot == fileName.length - 1) return false
    return fileName.substring(dot).lowercase(Locale.ROOT) in ACCEPTED_AUDIO_EXTENSIONS
}

private fun utf8Length(text: String): Long = text.toByteArray(Charsets.UTF_8).size.toLong()

internal fun defaultFolderForbiddenRoots(): List<Path> {
    val roots = LinkedHashSet<Path>()
    runCatching { DesktopProfile.resolveProfileDir() }.getOrNull()?.let { profile ->
        roots.add(profile)
        roots.add(profile.resolve("downloads"))
    }
    return roots.toList()
}

/**
 * Bounded, cancellation-aware music folder index. Paths stay inside this desktop worker and are never included in
 * failure text; failures carry only [SaveIssue]. Scanning performs no tag/codec/hash/audio reads.
 */
internal class DesktopMusicFolderScanner(
    private val fs: MusicFileSystem = WindowsMusicFileAccess(),
    private val forbiddenRoots: () -> List<Path> = { defaultFolderForbiddenRoots() },
    private val freeSpace: (Path) -> Long = { dir ->
        runCatching { Files.getFileStore(dir).usableSpace }.getOrDefault(0L)
    },
    private val maxDepth: Int = MusicFolderLimits.MAX_DEPTH,
    private val maxEntries: Int = MusicFolderLimits.MAX_ENTRIES,
    private val maxTextBytes: Long = MusicFolderLimits.MAX_TEXT_BYTES,
) {
    private val evidenceLock = Any()
    private var lastEvidence: FolderEvidence? = null

    private data class FolderEvidence(
        val generation: Long,
        val validatedRoot: ValidatedRoot,
        val directoryStamps: Map<String, FileStamp>,
        val fileStamps: Map<String, FileStamp>,
    )

    private sealed interface KeyLookup {
        data object Absent : KeyLookup
        data object Ambiguous : KeyLookup
        data class Found(val path: Path) : KeyLookup
    }

    suspend fun indexFolder(root: Path, generation: Long): FolderIndex = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        context.ensureActive()
        val forbidden = try {
            forbiddenRoots()
        } catch (_: Throwable) {
            emptyList()
        }
        val validated = fs.validateRoot(root, forbidden)
        context.ensureActive()

        val canonicalRoot = validated.canonical
        val rootVolume = validated.volumeSerial
        val rootComponent = validated.chain.lastOrNull() ?: throw FolderException(SaveIssue.INVALID)
        if (!FolderPathPolicy.samePath(rootComponent.path, canonicalRoot)) throw FolderException(SaveIssue.INVALID)

        val matches = LinkedHashMap<String, Path?>()
        val directoryStamps = HashMap<String, FileStamp>()
        val fileStamps = HashMap<String, FileStamp>()
        directoryStamps[FolderPathPolicy.comparisonText(canonicalRoot)] = rootComponent.stamp

        var complete = true
        var visited = 0
        var textBytes = 0L
        var stop = false
        val stack = ArrayDeque<Pair<Path, Int>>()
        stack.addLast(canonicalRoot to 0)

        while (stack.isNotEmpty() && !stop) {
            context.ensureActive()
            val (directory, depth) = stack.removeLast()
            // Verify the directory identity again immediately before listing it (a swap to a link/reparse point
            // or a different directory makes the index incomplete instead of traversing outside the chosen root).
            val expectedDirectoryStamp = directoryStamps[FolderPathPolicy.comparisonText(directory)]
            val currentDirectoryStamp = try {
                fs.stamp(directory)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: FolderException) {
                complete = false
                continue
            } catch (_: Exception) {
                complete = false
                continue
            }
            if (expectedDirectoryStamp == null || currentDirectoryStamp == null ||
                !WinAttributes.isSafeLocalDirectory(currentDirectoryStamp.attributes) ||
                currentDirectoryStamp.fileId != expectedDirectoryStamp.fileId ||
                currentDirectoryStamp.volumeSerial != expectedDirectoryStamp.volumeSerial
            ) {
                complete = false
                continue
            }
            val isRootDirectory = depth == 0 || FolderPathPolicy.samePath(directory, canonicalRoot)
            val names = try {
                fs.listDirectory(directory)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: FolderException) {
                if (isRootDirectory) throw e
                complete = false
                continue
            } catch (_: Exception) {
                complete = false
                continue
            }
            if (names == null) {
                // Denied/inaccessible enumeration is never treated as an empty directory: a root failure fails
                // the scan as unavailable, while a nested failure makes the index incomplete (no hybrid fallback).
                if (isRootDirectory) throw FolderException(SaveIssue.IO)
                complete = false
                continue
            }
            if (depth >= maxDepth) {
                if (names.isNotEmpty()) complete = false
                continue
            }

            for (name in names) {
                context.ensureActive()
                if (name.isEmpty() || name == "." || name == "..") continue
                visited++
                if (visited > maxEntries) {
                    complete = false
                    stop = true
                    break
                }
                if (name.startsWith(".")) continue
                if (name.any { it == '/' || it == '\\' || it == ':' || it == '\u0000' }) {
                    complete = false
                    continue
                }
                val path = directory.resolve(name)
                if (!FolderPathPolicy.isSameOrDescendant(path, canonicalRoot)) {
                    complete = false
                    continue
                }

                val attrs = try {
                    fs.attributes(path)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: FolderException) {
                    complete = false
                    continue
                } catch (_: Exception) {
                    complete = false
                    continue
                } ?: continue

                val raw = attrs.rawAttributes
                if (WinAttributes.isReparse(raw) || WinAttributes.isHidden(raw) || WinAttributes.isSystem(raw) ||
                    WinAttributes.isCloudPlaceholder(raw) || WinAttributes.isDevice(raw)
                ) {
                    continue
                }

                if (WinAttributes.isDirectory(raw)) {
                    if (depth + 1 > maxDepth) {
                        complete = false
                        continue
                    }
                    val stamp = try {
                        fs.stamp(path)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: FolderException) {
                        complete = false
                        continue
                    } catch (_: Exception) {
                        complete = false
                        continue
                    } ?: continue
                    if (!WinAttributes.isSafeLocalDirectory(stamp.attributes)) continue
                    if (stamp.volumeSerial != rootVolume) {
                        complete = false
                        continue
                    }
                    val addedDirectoryText = utf8Length(path.toString())
                    if (addedDirectoryText > maxTextBytes - textBytes) {
                        complete = false
                        stop = true
                        break
                    }
                    textBytes += addedDirectoryText
                    directoryStamps[FolderPathPolicy.comparisonText(path)] = stamp
                    stack.addLast(path to (depth + 1))
                } else if (WinAttributes.isRecognizedRegular(raw)) {
                    if (!acceptsAudioExtension(name)) continue
                    val dot = name.lastIndexOf('.')
                    if (dot <= 0) continue
                    val key = normalizeFolderKey(name.substring(0, dot))
                    if (key.isEmpty()) continue
                    val stamp = try {
                        fs.stamp(path)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: FolderException) {
                        complete = false
                        continue
                    } catch (_: Exception) {
                        complete = false
                        continue
                    } ?: continue
                    if (!WinAttributes.isSafeLocalFile(stamp.attributes)) continue
                    if (stamp.volumeSerial != rootVolume) {
                        complete = false
                        continue
                    }
                    val addedText = utf8Length(key) + utf8Length(path.toString())
                    if (addedText > maxTextBytes - textBytes) {
                        complete = false
                        stop = true
                        break
                    }
                    textBytes += addedText
                    fileStamps[FolderPathPolicy.comparisonText(path)] = stamp
                    if (!matches.containsKey(key)) {
                        matches[key] = path
                    } else {
                        val existing = matches[key]
                        if (existing != null && existing != path) {
                            matches[key] = null
                        }
                    }
                }
            }
        }

        context.ensureActive()
        val index = FolderIndex(generation, canonicalRoot, matches.toMap(), complete)
        synchronized(evidenceLock) {
            lastEvidence = FolderEvidence(
                generation = generation,
                validatedRoot = validated,
                directoryStamps = directoryStamps.toMap(),
                fileStamps = fileStamps.toMap(),
            )
        }
        index
    }

    /**
     * Cheap root accessibility revalidation without walking the tree (used before cached-index/hybrid paths).
     * Verifies not only attributes/handles but also real directory-enumeration permission and, when bound to a
     * scanned [expectedGeneration], that the root's underlying file identity (file id + volume) still matches the
     * evidence of that scan. Any failure fails closed.
     */
    suspend fun validateRootAvailability(root: Path, expectedGeneration: Long? = null): Boolean =
        withContext(Dispatchers.IO) {
            val forbidden = try {
                forbiddenRoots()
            } catch (_: Throwable) {
                emptyList()
            }
            try {
                val validated = fs.validateRoot(root, forbidden)
                // Enumeration permission is part of root availability: a listing denial must never fall through
                // to a cached index or network hybrid fallback.
                fs.listDirectory(validated.canonical) ?: return@withContext false
                if (expectedGeneration != null) {
                    val evidence = synchronized(evidenceLock) { lastEvidence }
                        ?: return@withContext false
                    if (evidence.generation != expectedGeneration) return@withContext false
                    if (!FolderPathPolicy.samePath(evidence.validatedRoot.canonical, validated.canonical)) {
                        return@withContext false
                    }
                    val oldRoot = evidence.validatedRoot.chain.lastOrNull() ?: return@withContext false
                    val newRoot = validated.chain.lastOrNull() ?: return@withContext false
                    if (!FolderPathPolicy.samePath(oldRoot.path, newRoot.path) ||
                        oldRoot.stamp.fileId != newRoot.stamp.fileId ||
                        oldRoot.stamp.volumeSerial != newRoot.stamp.volumeSerial
                    ) {
                        return@withContext false
                    }
                }
                true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                false
            }
        }

    fun match(index: FolderIndex, song: Song): FolderMatch {
        if (!index.complete) return FolderMatch.Incomplete
        val idLookup = if (song.videoId.isNotBlank()) {
            lookupKey(index.matches, normalizeFolderKey(song.videoId))
        } else {
            KeyLookup.Absent
        }
        val artistKey = if (song.artistLine.isNotBlank() && song.title.isNotBlank()) {
            normalizeFolderKey(song.artistLine + " - " + song.title)
        } else {
            ""
        }
        val artistLookup = if (artistKey.isNotEmpty()) lookupKey(index.matches, artistKey) else KeyLookup.Absent

        val idUnique = idLookup as? KeyLookup.Found
        if (idUnique != null) return FolderMatch.Unique(idUnique.path)
        val artistUnique = artistLookup as? KeyLookup.Found
        if (artistUnique != null) return FolderMatch.Unique(artistUnique.path)
        if (idLookup is KeyLookup.Ambiguous || artistLookup is KeyLookup.Ambiguous) return FolderMatch.Ambiguous
        return FolderMatch.Missing
    }

    private fun lookupKey(matches: Map<String, Path?>, key: String): KeyLookup {
        if (key.isEmpty() || !matches.containsKey(key)) return KeyLookup.Absent
        val path = matches[key]
        return if (path != null) KeyLookup.Found(path) else KeyLookup.Ambiguous
    }

    suspend fun copyMatch(
        index: FolderIndex,
        match: FolderMatch.Unique,
        part: Path,
        limit: Long,
        stillCurrent: () -> Boolean,
    ): Long = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (!index.complete) throw FolderException(SaveIssue.INVALID)
        if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
        val evidence = synchronized(evidenceLock) { lastEvidence }
        if (evidence == null || evidence.generation != index.generation ||
            !FolderPathPolicy.samePath(evidence.validatedRoot.canonical, index.root)
        ) {
            throw FolderException(SaveIssue.INVALID)
        }
        val sourcePath = try {
            match.path.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            throw FolderException(SaveIssue.INVALID)
        }
        if (!FolderPathPolicy.isSameOrDescendant(sourcePath, index.root) ||
            !FolderPathPolicy.isSameOrDescendant(sourcePath, evidence.validatedRoot.canonical)
        ) {
            throw FolderException(SaveIssue.INVALID)
        }
        val expectedStamp = evidence.fileStamps[FolderPathPolicy.comparisonText(sourcePath)]
            ?: throw FolderException(SaveIssue.INVALID)
        val effectiveLimit = minOf(limit, MusicFolderLimits.MAX_COPY_BYTES)
        if (effectiveLimit <= 0L) throw FolderException(SaveIssue.INVALID)
        fs.copyVerified(
            validatedRoot = evidence.validatedRoot,
            directoryStamps = evidence.directoryStamps,
            sourcePath = sourcePath,
            expectedFileStamp = expectedStamp,
            part = part,
            limit = effectiveLimit,
            freeSpace = freeSpace,
            stillCurrent = stillCurrent,
            checkCancelled = { context.ensureActive() },
        )
    }

    companion object {
        const val MAX_DEPTH = MusicFolderLimits.MAX_DEPTH
        const val MAX_ENTRIES = MusicFolderLimits.MAX_ENTRIES
        const val MAX_TEXT_BYTES = MusicFolderLimits.MAX_TEXT_BYTES
    }
}
