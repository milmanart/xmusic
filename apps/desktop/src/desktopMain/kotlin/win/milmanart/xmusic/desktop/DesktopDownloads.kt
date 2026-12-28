package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.audio.probeCachedAudio
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DOWNLOAD_DEFAULT_MAX_BYTES
import win.milmanart.xmusic.player.DOWNLOAD_HEADROOM_BYTES
import win.milmanart.xmusic.player.Download
import win.milmanart.xmusic.player.DownloadRepresentationLost
import win.milmanart.xmusic.player.DownloadState
import win.milmanart.xmusic.player.DownloadedStream
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.FolderState
import win.milmanart.xmusic.player.MONTH_MS
import win.milmanart.xmusic.player.OfflineFile
import win.milmanart.xmusic.player.OfflineList
import win.milmanart.xmusic.player.Plays
import win.milmanart.xmusic.player.SMART_ADD_PLAYS
import win.milmanart.xmusic.player.SMART_KEEP_PLAYS
import win.milmanart.xmusic.player.clampDownloadBudgetBytes
import win.milmanart.xmusic.player.downloadTrackAudio
import win.milmanart.xmusic.player.downloadTrackAudioDetailed
import win.milmanart.xmusic.player.rankedDownloads
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Lifecycle of the desktop downloads storage (published to the capability registry). */
enum class DownloadsInitState { LOADING, READY, FAILED }

@Serializable
private data class DesktopDownloadIndex(
    val version: Int = DesktopDownloads.INDEX_VERSION,
    var smart: Boolean = false,
    var maxBytes: Long = DOWNLOAD_DEFAULT_MAX_BYTES,
    var budgetConfigured: Boolean = false,
    val saved: MutableMap<String, Download> = linkedMapOf(),
    val groups: MutableMap<String, OfflineList> = linkedMapOf(),
    val plays: MutableMap<String, Plays> = mutableMapOf(),
)

@Serializable
private data class V1Download(
    val song: Song,
    val bytes: Long,
    val manual: Boolean,
)

@Serializable
private data class V1Index(
    val version: Int? = null,
    var smart: Boolean = false,
    var maxBytes: Long = DOWNLOAD_DEFAULT_MAX_BYTES,
    val saved: Map<String, V1Download> = emptyMap(),
    val groups: Map<String, OfflineList> = emptyMap(),
    val plays: Map<String, Plays> = emptyMap(),
)

private val DEFAULT_CACHED_PROBE: (Path, Long) -> CachedAudioProbe = { file, length ->
    probeCachedAudio(canonicalProbePath(file), length)
}

private fun cachedProbeFor(root: Path): (Path, Long) -> CachedAudioProbe = { file, length ->
    probeCachedAudio(canonicalProbePath(file, root), length)
}

/**
 * Desktop [Downloads] backed by the isolated profile directory:
 *
 * ```
 * <profile>/downloads/
 *   index.json                 versioned v2 saved tracks, groups, smart plays and budget (atomic replace)
 *   <sha256(videoId)>.audio    complete, validated files (atomic rename after fsync)
 *   <sha256(videoId)>.*.part   in-flight downloads (removed on failure/cancel and on startup)
 * ```
 *
 * The index is migrated once from v1 (including historical files without a version field) to v2 with explicit
 * per-row format/source and a desktop-only `budgetConfigured` marker; a durable v1 backup is retained. Every saved
 * representation is validated through the injected/native probe before it can be published; temporarily missing
 * decoder support keeps the row (published in `unavailableIds`) instead of deleting the saved copy. One serialized
 * mutation worker on [Dispatchers.IO] performs index changes and transfers; [open] never waits behind a transfer
 * and returns a positional [OfflineFile] reader carrying the stored format/source. Deleting a track that is
 * currently open is deferred until the last reader closes, and an intact pending file can be resurrected without
 * a new transfer.
 */
class DesktopDownloads(
    profileDir: Path,
    private val downloadAudio: suspend (
        videoId: String,
        quality: Quality,
        maxBytes: Long,
        write: (ByteArray, Int) -> Unit,
    ) -> Long,
    private val qualityProvider: () -> Quality,
    private val toast: (String) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val freeSpace: (Path) -> Long = { dir ->
        runCatching { Files.getFileStore(dir).usableSpace }.getOrDefault(0L)
    },
    private val perTrackMaxBytes: Long = MAX_TRACK_FILE_BYTES,
    private val downloadDetailed: (suspend (
        videoId: String,
        quality: Quality,
        maxBytes: Long,
        exclude: Set<FileIdentity>,
        write: (ByteArray, Int) -> Unit,
    ) -> DownloadedStream?)? = null,
    maskProvider: () -> Int = { WEBM_OPUS },
    private val cachedProbe: ((Path, Long) -> CachedAudioProbe)? = null,
    private val onDecoderRuntimeFailure: ((AudioFormat) -> Unit)? = null,
    /** Legacy/test-double seam: validate synthetic cached files with the header-only WebM/Opus check. */
    private val legacyWebmOnly: Boolean = false,
) : Downloads, AutoCloseable {
    val directory: Path = profileDir.toAbsolutePath().normalize().resolve(DOWNLOADS_DIR_NAME)
    private val indexFile: Path = directory.resolve(INDEX_FILE_NAME)
    private val recoveryMarker: Path = directory.resolve(RECOVERY_MARKER_NAME)
    private val indexV1Backup: Path = directory.resolve(INDEX_V1_BACKUP_NAME)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val ioJob = SupervisorJob()
    // A single-lane IO dispatcher gives strict FIFO ordering: init -> submit(block) -> awaitIdle() barrier.
    private val io = CoroutineScope(ioJob + Dispatchers.IO.limitedParallelism(1))
    private val lock = Mutex()
    private val handleLock = Any()
    private val activeHandles = HashMap<String, Int>()
    private val pendingDelete = HashMap<String, PendingDelete>()
    private val pendingReplace = HashMap<String, PendingReplace>()
    private val fileGeneration = HashMap<String, Long>()
    private var generationCounter = 0L
    private val publishedRows = HashMap<String, Download>()
    private val publishedGeneration = HashMap<String, Long>()
    private val validatedRows = HashMap<String, String>()
    private var rowGenerationCounter = 0L
    @Volatile private var activeMask: Int = runCatching { maskProvider() }.getOrDefault(WEBM_OPUS)
    private val useLegacyWebmValidation: Boolean = legacyWebmOnly || (downloadDetailed == null && cachedProbe == null)
    @Volatile private var closed = false
    private var db = DesktopDownloadIndex()

    override val state = MutableStateFlow(DownloadState())
    private val _initState = MutableStateFlow(DownloadsInitState.LOADING)
    val initState: StateFlow<DownloadsInitState> = _initState.asStateFlow()

    private class PendingDelete(val row: Download, val generation: Long)

    private class PendingReplace(
        val part: Path,
        val song: Song,
        val manual: Boolean,
        val bytes: Long,
        val format: AudioFormat,
        val source: String,
        val group: String = "",
        val title: String = "",
        val oldRow: Download? = null,
        val oldPending: PendingDelete? = null,
    )

    private sealed interface TrackOutcome {
        data class Saved(val bytes: Long) : TrackOutcome
        data object Deferred : TrackOutcome
        data object Failed : TrackOutcome
    }

    private class Staged(val part: Path, val bytes: Long, val format: AudioFormat, val source: String)

    private sealed interface IndexClassification {
        data object Malformed : IndexClassification
        data object Unsupported : IndexClassification
        data class V1(val storedMaxBytes: Boolean, val root: JsonObject) : IndexClassification
        data class V2(val root: JsonObject) : IndexClassification
    }

    private class InvalidIndexException : Exception("invalid downloads index")

    init {
        io.launch {
            val ok = try {
                lock.withLock { initializeLocked() }
                true
            } catch (t: Throwable) {
                xlog("downloads: initialization failed (${t::class.simpleName})")
                runCatching { state.value = DownloadState() }
                false
            }
            _initState.value = if (ok) DownloadsInitState.READY else DownloadsInitState.FAILED
        }
    }

    // ---- initialization / recovery --------------------------------------------------------------------------

    private fun initializeLocked() {
        if (Files.exists(directory) && !Files.isDirectory(directory)) {
            throw IOException("downloads path is not a directory: $directory")
        }
        Files.createDirectories(directory)

        // Inspect the raw index before deleting or moving anything: a future/unsupported or unreadable valid index
        // must leave the tree untouched (FAILED), while malformed JSON is quarantined with a persistent marker.
        var loaded: DesktopDownloadIndex? = null
        var malformedQuarantined = false
        if (Files.exists(indexFile)) {
            if (!Files.isRegularFile(indexFile)) {
                throw IOException("downloads index is not a regular file")
            }
            val raw = try {
                Files.readString(indexFile)
            } catch (t: Throwable) {
                throw IOException("downloads index unreadable", t)
            }
            when (val kind = classifyIndex(raw)) {
                IndexClassification.Malformed -> {
                    xlog("downloads: index is corrupt; moving it aside")
                    writeRecoveryMarker()
                    quarantineIndex()
                    malformedQuarantined = true
                    loaded = null
                }
                IndexClassification.Unsupported -> {
                    xlog("downloads: index version is unsupported; leaving tree untouched")
                    throw IOException("unsupported downloads index version")
                }
                is IndexClassification.V1 -> {
                    try {
                        loaded = migrateV1Locked(raw, kind)
                    } catch (t: InvalidIndexException) {
                        throw IOException("downloads v1 index is invalid", t)
                    }
                }
                is IndexClassification.V2 -> {
                    try {
                        loaded = decodeValidateV2(raw, kind.root)
                    } catch (t: InvalidIndexException) {
                        throw IOException("downloads v2 index is invalid", t)
                    }
                }
            }
        }
        db = loaded ?: DesktopDownloadIndex()

        // Stale in-flight parts and half-written index temp files are never useful after a crash/restart.
        cleanupTemporaryFilesLocked()

        // Recovery marker is persistent across starts; while it exists no orphaned app-owned media is swept.
        val recoveryMarkerPresent = malformedQuarantined || Files.exists(recoveryMarker)
        if (!recoveryMarkerPresent) {
            restoreAndCleanTransactionFilesLocked()
        }

        var changed = false
        // Drop entries whose file vanished or changed size; delete corrupt leftovers.
        val badIds = db.saved.mapNotNull { (id, item) ->
            val path = fileFor(id)
            val valid = Files.isRegularFile(path) && runCatching { Files.size(path) }.getOrNull() == item.bytes && item.bytes > 0L
            if (valid) null else id
        }
        for (id in badIds) {
            db.saved.remove(id)
            runCatching { Files.deleteIfExists(fileFor(id)) }
            changed = true
        }

        // Orphan audio files (not referenced by the index) are removed only on a healthy tree without a recovery
        // marker. A malformed-index quarantine isolates every media file for recovery across restarts.
        if (!recoveryMarkerPresent) {
            val known = db.saved.keys.mapTo(HashSet()) { keyFor(it) }
            listFiles().filter { it.fileName.toString().endsWith(AUDIO_SUFFIX) }.forEach { file ->
                val key = file.fileName.toString().removeSuffix(AUDIO_SUFFIX)
                if (key !in known) {
                    runCatching { Files.deleteIfExists(file) }
                    changed = true
                }
            }
        }

        // Smart retention: expire old plays and auto-saved tracks that fell below the keep threshold.
        if (db.smart) {
            val now = nowMs()
            db.plays.replaceAll { _, p -> p.copy(times = p.times.filter { it > now - MONTH_MS }) }
            db.plays.entries.removeAll { it.value.times.isEmpty() }
            val stale = db.saved.filterValues { !it.manual }.keys.filter { id ->
                (db.plays[id]?.times?.size ?: 0) < SMART_KEEP_PLAYS
            }
            for (id in stale) {
                if (deleteFileImmediately(id)) {
                    db.saved.remove(id)
                    changed = true
                }
            }
        }

        // Broken groups: drop missing ids, duplicates and empty groups.
        val savedIds = db.saved.keys
        val groupIds = db.groups.keys.toList()
        for (gid in groupIds) {
            val group = db.groups[gid] ?: continue
            val clean = group.ids.filter { it in savedIds }.distinct()
            if (clean.isEmpty()) {
                db.groups.remove(gid)
                changed = true
            } else if (clean != group.ids) {
                db.groups[gid] = group.copy(ids = clean)
                changed = true
            }
        }

        synchronized(handleLock) {
            publishedRows.clear()
            publishedGeneration.clear()
            validatedRows.clear()
            fileGeneration.clear()
            pendingDelete.clear()
            pendingReplace.clear()
            for (id in db.saved.keys) fileGeneration[id] = ++generationCounter
        }
        if (changed) saveIndexLocked()
        publish()
    }

    private fun classifyIndex(raw: String): IndexClassification {
        val element = try {
            json.parseToJsonElement(raw)
        } catch (_: Throwable) {
            return IndexClassification.Malformed
        }
        val root = element as? JsonObject ?: return IndexClassification.Malformed
        val versionElement = root["version"] ?: return IndexClassification.V1(root.containsKey("maxBytes"), root)
        if (versionElement !is JsonPrimitive || versionElement is JsonNull || versionElement.isString) {
            return IndexClassification.Unsupported
        }
        val version = versionElement.content.toIntOrNull() ?: return IndexClassification.Unsupported
        return when (version) {
            1 -> IndexClassification.V1(root.containsKey("maxBytes"), root)
            2 -> IndexClassification.V2(root)
            else -> IndexClassification.Unsupported
        }
    }

    private fun migrateV1Locked(raw: String, kind: IndexClassification.V1): DesktopDownloadIndex {
        val v1 = try {
            json.decodeFromString(V1Index.serializer(), raw)
        } catch (_: Throwable) {
            throw InvalidIndexException()
        }
        if (v1.version != null && v1.version != 1) throw InvalidIndexException()
        if (v1.maxBytes < 0) throw InvalidIndexException()
        val saved = LinkedHashMap<String, Download>()
        for ((id, row) in v1.saved) {
            if (id.isBlank() || row.song.videoId != id || row.bytes <= 0L) throw InvalidIndexException()
            saved[id] = Download(
                song = row.song,
                bytes = row.bytes,
                manual = row.manual,
                format = AudioFormat(codec = "opus", container = "webm", itag = 0),
                source = "network",
            )
        }
        val migrated = DesktopDownloadIndex(
            version = INDEX_VERSION,
            smart = v1.smart,
            maxBytes = v1.maxBytes,
            budgetConfigured = kind.storedMaxBytes,
            saved = saved,
            groups = LinkedHashMap(v1.groups),
            plays = LinkedHashMap(v1.plays),
        )
        // Retain a durable backup of the original v1 index before atomically publishing v2.
        writeRawFileAtomic(indexV1Backup, raw.toByteArray(Charsets.UTF_8))
        writeIndexFile(migrated)
        return migrated
    }

    private fun decodeValidateV2(raw: String, root: JsonObject): DesktopDownloadIndex {
        if (!rawV2FormatsValid(root)) throw InvalidIndexException()
        val decoded = try {
            json.decodeFromString(DesktopDownloadIndex.serializer(), raw)
        } catch (_: Throwable) {
            throw InvalidIndexException()
        }
        if (decoded.version != INDEX_VERSION || decoded.maxBytes < 0) throw InvalidIndexException()
        val saved = LinkedHashMap<String, Download>()
        for ((id, row) in decoded.saved) {
            if (id.isBlank() || row.song.videoId != id) throw InvalidIndexException()
            if (row.bytes <= 0L) throw InvalidIndexException()
            if (row.source != "network" && row.source != "folder") throw InvalidIndexException()
            val format = row.format ?: throw InvalidIndexException()
            val normalized = normalizeStoredAudioFormat(format) ?: throw InvalidIndexException()
            saved[id] = row.copy(format = normalized)
        }
        return DesktopDownloadIndex(
            version = INDEX_VERSION,
            smart = decoded.smart,
            maxBytes = decoded.maxBytes,
            budgetConfigured = decoded.budgetConfigured,
            saved = saved,
            groups = LinkedHashMap(decoded.groups),
            plays = LinkedHashMap(decoded.plays),
        )
    }

    /** Explicit v2 format evidence: reject missing/contradictory objects before defaults can mean Opus/WebM. */
    private fun rawV2FormatsValid(root: JsonObject): Boolean {
        val savedElement = root["saved"] ?: return true
        if (savedElement !is JsonObject) return false
        for ((_, rowElement) in savedElement) {
            if (rowElement !is JsonObject) return false
            val formatElement = rowElement["format"] ?: return false
            if (formatElement !is JsonObject) return false
            val codecElement = formatElement["codec"] as? JsonPrimitive ?: return false
            if (!codecElement.isString || codecElement.content.isBlank()) return false
            val containerElement = formatElement["container"] as? JsonPrimitive ?: return false
            if (!containerElement.isString || containerElement.content.isBlank()) return false
            if (codecElement.content.trim().equals("aac", ignoreCase = true)) {
                val profileElement = formatElement["profile"] as? JsonPrimitive ?: return false
                if (!profileElement.isString || profileElement.content.isBlank()) return false
            }
        }
        return true
    }

    private fun writeRecoveryMarker() {
        try {
            FileChannel.open(
                recoveryMarker,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { ch ->
                ch.write(ByteBuffer.wrap("recovery".toByteArray(Charsets.UTF_8)))
                ch.force(true)
            }
        } catch (t: Throwable) {
            throw IOException("downloads recovery marker could not be written", t)
        }
    }

    private fun quarantineIndex() {
        if (!Files.isRegularFile(indexFile)) return
        val stamp = nowMs()
        var target = indexFile.resolveSibling("$INDEX_FILE_NAME.corrupt-$stamp")
        var n = 1
        while (Files.exists(target)) target = indexFile.resolveSibling("$INDEX_FILE_NAME.corrupt-$stamp-${n++}")
        runCatching { Files.move(indexFile, target, StandardCopyOption.REPLACE_EXISTING) }
            .onFailure { xlog("downloads: could not quarantine corrupt index (${it::class.simpleName})") }
    }

    private fun listFiles(): List<Path> =
        runCatching { Files.list(directory).use { stream -> stream.filter { Files.isRegularFile(it) }.toList() } }
            .getOrDefault(emptyList())

    private fun cleanupTemporaryFilesLocked() {
        listFiles().filter { file ->
            val name = file.fileName.toString()
            name.endsWith(PART_SUFFIX) || (name.startsWith("$INDEX_FILE_NAME.") && name.endsWith(".tmp"))
        }.forEach { part ->
            runCatching { Files.deleteIfExists(part) }
                .onFailure { xlog("downloads: cannot remove stale temp file (${it::class.simpleName})") }
        }
    }

    /** Restore a crashed remove/replace backup or drop its committed leftover (healthy index only). */
    private fun restoreAndCleanTransactionFilesLocked() {
        val savedByKey = db.saved.keys.associateBy { keyFor(it) }
        for (file in listFiles()) {
            val name = file.fileName.toString()
            if (!name.endsWith(ROLLBACK_SUFFIX) && !name.endsWith(REMOVE_SUFFIX)) continue
            val key = name.substringBefore('.')
            if (key.length != 64) {
                runCatching { Files.deleteIfExists(file) }
                continue
            }
            val id = savedByKey[key]
            val dest = directory.resolve("$key$AUDIO_SUFFIX")
            if (id != null) {
                val row = db.saved[id]
                val destOk = Files.isRegularFile(dest) && row != null &&
                    runCatching { Files.size(dest) }.getOrNull() == row.bytes
                if (!destOk) {
                    runCatching { moveReplacingAtomic(file, dest) }
                        .onFailure { xlog("downloads: could not restore transaction file (${it::class.simpleName})") }
                    continue
                }
            }
            runCatching { Files.deleteIfExists(file) }
        }
    }

    // ---- storage helpers ------------------------------------------------------------------------------------

    private fun keyFor(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun fileFor(id: String): Path = directory.resolve("${keyFor(id)}$AUDIO_SUFFIX")

    private fun availableBytes(): Long = freeSpace(directory).coerceAtLeast(0L) + db.saved.values.sumOf { it.bytes }

    private fun rowFingerprint(row: Download): String =
        "${row.bytes}|${row.source}|${row.format?.codec}|${row.format?.container}|" +
            "${row.format?.profile}|${row.format?.itag}|${row.format?.kbps}|${row.format?.sampleRateHz}"

    private fun publish(progress: String? = null) {
        val avail = availableBytes()
        val savedList = db.saved.values.toList()
        val manualList = savedList.filter { it.manual }
        val smartList = savedList.filter { !it.manual }
        val unavailable = savedList.asSequence()
            .filter { isFormatUnavailable(it.format, activeMask) }
            .map { it.song.videoId }
            .toSet()
        val snapshot = DownloadState(
            smart = db.smart,
            saved = savedList,
            groups = db.groups.toMap(),
            progress = progress,
            maxBytes = clampDownloadBudgetBytes(db.maxBytes, avail),
            availableBytes = avail,
            smartBytes = smartList.sumOf { it.bytes },
            manualBytes = manualList.sumOf { it.bytes },
            manualCount = manualList.size,
            folder = FolderState(),
            unavailableIds = unavailable,
        )
        synchronized(handleLock) {
            val ids = HashSet<String>()
            ids.addAll(publishedRows.keys)
            ids.addAll(db.saved.keys)
            for (id in ids) {
                val old = publishedRows[id]
                val new = db.saved[id]
                if (old != new) {
                    publishedGeneration[id] = ++rowGenerationCounter
                    if (new == null) publishedGeneration.remove(id)
                }
                if (new != null && !fileGeneration.containsKey(id)) fileGeneration[id] = ++generationCounter
                if (new == null && !pendingDelete.containsKey(id) && (activeHandles[id] ?: 0) == 0) {
                    fileGeneration.remove(id)
                }
            }
            publishedRows.clear()
            publishedRows.putAll(db.saved)
            val it = validatedRows.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val row = db.saved[entry.key]
                if (row == null || rowFingerprint(row) != entry.value) it.remove()
            }
            state.value = snapshot
        }
    }

    /** Atomic durable index write; throws on failure so callers do not publish unpersisted bookkeeping. */
    private fun saveIndexLocked() {
        writeIndexFile(db)
    }

    private fun writeIndexFile(index: DesktopDownloadIndex) {
        val bytes = json.encodeToString(index).toByteArray(Charsets.UTF_8)
        writeRawFileAtomic(indexFile, bytes)
    }

    private fun writeRawFileAtomic(target: Path, bytes: ByteArray) {
        var tmp: Path? = null
        try {
            tmp = Files.createTempFile(directory, "${target.fileName}.", ".tmp")
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                ch.force(true)
            }
            moveReplacingAtomic(tmp, target)
            tmp = null
        } finally {
            if (tmp != null) runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private fun commit() {
        saveIndexLocked()
        publish()
    }

    /** Same-volume atomic replace only; never silently falls back to a non-atomic copy/move. */
    private fun moveReplacingAtomic(from: Path, to: Path) {
        var lastError: IOException? = null
        for (attempt in 0 until 6) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                throw IOException("atomic move is not supported for $to", e)
            } catch (e: java.nio.file.FileSystemException) {
                lastError = e
                if (attempt == 5) break
                runCatching { Thread.sleep(20L) }
            }
        }
        throw lastError ?: IOException("could not replace $to")
    }

    private fun deleteFileImmediately(id: String): Boolean = try {
        Files.deleteIfExists(fileFor(id))
        true
    } catch (t: Throwable) {
        xlog("downloads: file delete failed (${t::class.simpleName})")
        false
    }

    private fun attemptDeleteNow(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (t: Throwable) {
            xlog("downloads: deferred delete failed (${t::class.simpleName})")
        }
    }

    // ---- handles / deferred deletion / deferred replacement -------------------------------------------------

    private fun releaseHandle(id: String) {
        var deleteFile: Path? = null
        var replacement: PendingReplace? = null
        synchronized(handleLock) {
            val left = (activeHandles[id] ?: 1) - 1
            if (left > 0) {
                activeHandles[id] = left
                return
            }
            activeHandles.remove(id)
            val pr = pendingReplace.remove(id)
            val pd = pendingDelete[id]
            if (pr != null) {
                pendingDelete.remove(id)
                replacement = pr
            } else if (pd != null && pd.generation == fileGeneration[id]) {
                pendingDelete.remove(id)
                deleteFile = fileFor(id)
                fileGeneration.remove(id)
            }
        }
        deleteFile?.let { attemptDeleteNow(it) }
        replacement?.let { scheduleFinalizeReplacement(id, it) }
    }

    private fun scheduleFinalizeReplacement(id: String, pr: PendingReplace) {
        if (closed) {
            runCatching { Files.deleteIfExists(pr.part) }
            return
        }
        io.launch {
            lock.withLock {
                if (closed) {
                    runCatching { Files.deleteIfExists(pr.part) }
                    return@withLock
                }
                val stillPending = synchronized(handleLock) {
                    val current = pendingReplace[id]
                    (activeHandles[id] ?: 0) == 0 && (current == null || current === pr)
                }
                if (!stillPending) {
                    synchronized(handleLock) {
                        if (pendingReplace[id] === pr) pendingReplace.remove(id)
                    }
                    runCatching { Files.deleteIfExists(pr.part) }
                    return@withLock
                }
                try {
                    finalizeReplacementLocked(id, pr)
                } catch (t: Throwable) {
                    xlog("downloads: deferred replacement failed (${t::class.simpleName})")
                }
            }
        }
    }

    private fun cleanupPendingReplace(id: String, pr: PendingReplace) {
        synchronized(handleLock) {
            if (pendingReplace[id] === pr) pendingReplace.remove(id)
        }
        runCatching { Files.deleteIfExists(pr.part) }
    }

    private fun restoreOldPending(id: String, pr: PendingReplace) {
        if (pr.oldPending == null) return
        synchronized(handleLock) {
            if (!pendingDelete.containsKey(id)) pendingDelete[id] = pr.oldPending
        }
    }

    private fun finalizeReplacementLocked(id: String, pr: PendingReplace): TrackOutcome {
        val dest = fileFor(id)
        val maskNow = activeMask
        val check = validateFile(pr.part, pr.bytes, pr.format, maskNow)
        if (check !is CachedInspectResult.Valid) {
            cleanupPendingReplace(id, pr)
            restoreOldPending(id, pr)
            return TrackOutcome.Failed
        }
        val finalFormat = check.format
        var backup: Path? = null
        val hadExisting = Files.isRegularFile(dest)
        try {
            if (hadExisting) {
                backup = Files.createTempFile(directory, "${keyFor(id)}.", ROLLBACK_SUFFIX)
                moveReplacingAtomic(dest, backup)
            }
            moveReplacingAtomic(pr.part, dest)
        } catch (t: Throwable) {
            if (backup != null) runCatching { if (!Files.exists(dest)) moveReplacingAtomic(backup, dest) }
            cleanupPendingReplace(id, pr)
            restoreOldPending(id, pr)
            xlog("downloads: replacement move failed (${t::class.simpleName})")
            return TrackOutcome.Failed
        }
        val previousGroup = if (pr.group.isNotBlank()) db.groups[pr.group] else null
        val oldRow = db.saved[id]
        val newRow = Download(pr.song, pr.bytes, pr.manual, format = finalFormat, source = pr.source)
        db.saved[id] = newRow
        if (pr.group.isNotBlank()) {
            val prevIds = previousGroup?.ids.orEmpty()
            db.groups[pr.group] = OfflineList(pr.title.ifBlank { pr.group }, (prevIds + id).distinct())
        }
        val previousGeneration = synchronized(handleLock) {
            val old = fileGeneration[id]
            fileGeneration[id] = ++generationCounter
            old
        }
        try {
            saveIndexLocked()
        } catch (t: Throwable) {
            if (oldRow == null) db.saved.remove(id) else db.saved[id] = oldRow
            if (pr.group.isNotBlank()) {
                if (previousGroup == null) db.groups.remove(pr.group) else db.groups[pr.group] = previousGroup
            }
            runCatching { Files.deleteIfExists(dest) }
            if (backup != null) {
                runCatching { moveReplacingAtomic(backup, dest) }
                    .onFailure { xlog("downloads: rollback restore failed (${it::class.simpleName})") }
                backup = null
            }
            synchronized(handleLock) {
                if (previousGeneration == null) fileGeneration.remove(id) else fileGeneration[id] = previousGeneration
                if (pendingReplace[id] === pr) pendingReplace.remove(id)
            }
            restoreOldPending(id, pr)
            runCatching { Files.deleteIfExists(pr.part) }
            xlog("downloads: index persist failed after replacement (${t::class.simpleName})")
            throw t
        }
        if (backup != null) runCatching { Files.deleteIfExists(backup) }
        synchronized(handleLock) {
            if (pendingReplace[id] === pr) pendingReplace.remove(id)
            pendingDelete.remove(id)
            validatedRows[id] = rowFingerprint(newRow)
        }
        publish()
        return TrackOutcome.Saved(newRow.bytes)
    }

    // ---- validation -----------------------------------------------------------------------------------------

    private fun validateFile(path: Path, bytes: Long, expected: AudioFormat?, mask: Int): CachedInspectResult {
        val result = if (useLegacyWebmValidation) {
            inspectLegacyWebm(
                path,
                expected ?: AudioFormat(codec = "opus", container = "webm", itag = 0),
                mask,
            )
        } else {
            val probe = cachedProbe ?: cachedProbeFor(directory)
            inspectCachedDetailed(path, bytes, expected, mask, probe)
        }
        if (result is CachedInspectResult.Failed && result.reason == CachedFormatFailure.RUNTIME_MISSING) {
            val fmt = expected ?: AudioFormat(codec = "opus", container = "webm", itag = 0)
            val kind = formatRequiredKind(fmt)
            if (kind != null && (mask and kind) != 0) {
                runCatching { onDecoderRuntimeFailure?.invoke(fmt) }
            }
        }
        return result
    }

    // ---- worker ---------------------------------------------------------------------------------------------

    private fun submit(block: suspend () -> Unit) {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        io.launch {
            lock.withLock {
                if (closed || _initState.value == DownloadsInitState.FAILED) return@withLock
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    xlog("downloads: operation failed (${t::class.simpleName})")
                    // Never publish unpersisted/dirty in-memory changes from the exception path; operations roll
                    // back their own state before rethrowing.
                    runCatching {
                        toast(tr(
                            "Не удалось сохранить - проверьте соединение и свободное место",
                            "Download failed - check connection and free space",
                        ))
                    }
                }
            }
        }
    }

    /** Waits until every operation queued so far (including initialization) has finished. For tests/diagnostics. */
    suspend fun awaitIdle() {
        val job = io.launch { lock.withLock { } }
        job.join()
    }

    /** Waits for initialization to finish and returns its state. */
    suspend fun awaitInitialized(): DownloadsInitState {
        awaitIdle()
        return _initState.value
    }

    // ---- Downloads API --------------------------------------------------------------------------------------

    override fun refreshStorage() = submit { publish() }

    /** Updates the active decoder mask (runtime revocation/restoration) and re-publishes unavailable rows. */
    fun refreshDecoderAvailability(mask: Int) {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        if (activeMask == mask) return
        activeMask = mask
        submit { publish() }
    }

    override fun smart(enabled: Boolean) = submit {
        val old = db.smart
        db.smart = enabled
        try {
            commit()
        } catch (t: Throwable) {
            db.smart = old
            throw t
        }
        if (enabled) refreshLocked()
    }

    override fun setMaxBytes(bytes: Long) = submit {
        val oldMax = db.maxBytes
        val oldConfigured = db.budgetConfigured
        val clean = clampDownloadBudgetBytes(bytes, availableBytes())
        db.maxBytes = clean
        db.budgetConfigured = true
        try {
            commit()
        } catch (t: Throwable) {
            db.maxBytes = oldMax
            db.budgetConfigured = oldConfigured
            throw t
        }
        if (db.smart || db.saved.values.any { !it.manual }) refreshLocked()
    }

    private suspend fun downloadTrackLocked(
        song: Song,
        manual: Boolean,
        budget: Long,
        group: String = "",
        title: String = "",
    ): TrackOutcome {
        val id = song.videoId
        val dest = fileFor(id)

        // Resaving a track whose file is still held by an old reader: verify the intact pending file outside
        // handleLock, then cancel the exact deferred deletion and reuse the original format/source without transfer.
        val pendingSnapshot = synchronized(handleLock) { pendingDelete[id] }
        if (pendingSnapshot != null) {
            val active = synchronized(handleLock) { (activeHandles[id] ?: 0) > 0 }
            if (active) {
                val verified = verifyPendingFile(id, pendingSnapshot)
                if (verified != null) {
                    var canceled = false
                    synchronized(handleLock) {
                        if (pendingDelete[id] === pendingSnapshot) {
                            pendingDelete.remove(id)
                            fileGeneration[id] = ++generationCounter
                            canceled = true
                        }
                    }
                    if (canceled) {
                        val oldRow = db.saved[id]
                        val row = Download(
                            song = song,
                            bytes = pendingSnapshot.row.bytes,
                            manual = manual,
                            format = verified,
                            source = pendingSnapshot.row.source,
                        )
                        db.saved[id] = row
                        try {
                            saveIndexLocked()
                        } catch (t: Throwable) {
                            if (oldRow == null) db.saved.remove(id) else db.saved[id] = oldRow
                            synchronized(handleLock) {
                                if (!pendingDelete.containsKey(id)) pendingDelete[id] = pendingSnapshot
                            }
                            throw t
                        }
                        synchronized(handleLock) { validatedRows[id] = rowFingerprint(row) }
                        return TrackOutcome.Saved(row.bytes)
                    }
                }
                // Not intact (invalid or replacement needed): replacement is deferred until readers drain below.
            }
        }

        val existing = db.saved[id]
        if (existing != null) {
            val size = runCatching { Files.size(dest) }.getOrNull()
            if (Files.isRegularFile(dest) && size == existing.bytes && existing.bytes > 0L) {
                val maskNow = activeMask
                val check = validateFile(dest, existing.bytes, existing.format, maskNow)
                val reusable = check is CachedInspectResult.Valid ||
                    (check is CachedInspectResult.Failed && check.reason.isTemporarilyUnsupported)
                if (reusable) {
                    val promote = manual && !existing.manual
                    if (promote) {
                        val updated = existing.copy(manual = true)
                        db.saved[id] = updated
                        try {
                            saveIndexLocked()
                        } catch (t: Throwable) {
                            db.saved[id] = existing
                            throw t
                        }
                        synchronized(handleLock) { validatedRows[id] = rowFingerprint(updated) }
                    }
                    // Manual saves keep an existing intact copy even outside the remaining budget (old semantics).
                    return if (manual || existing.bytes <= budget) TrackOutcome.Saved(existing.bytes) else TrackOutcome.Failed
                }
            }
        }

        val diskLimit = (freeSpace(directory) - DOWNLOAD_HEADROOM_BYTES).coerceAtLeast(0L)
        val limit = minOf(budget, perTrackMaxBytes, diskLimit)
        if (limit <= 0L) return TrackOutcome.Failed

        val quality = qualityProvider()
        val staged = stageAttemptLocked(id, limit, quality) ?: return TrackOutcome.Failed

        val readersActive = synchronized(handleLock) { (activeHandles[id] ?: 0) > 0 }
        val pendingToRestore = synchronized(handleLock) { pendingDelete.remove(id) }
        val superseded = synchronized(handleLock) { pendingReplace.remove(id) }
        val pr = PendingReplace(
            part = staged.part,
            song = song,
            manual = manual,
            bytes = staged.bytes,
            format = staged.format,
            source = staged.source,
            group = group,
            title = title,
            oldRow = db.saved[id],
            oldPending = pendingToRestore,
        )
        synchronized(handleLock) { pendingReplace[id] = pr }
        superseded?.let { old -> runCatching { Files.deleteIfExists(old.part) } }
        if (readersActive) {
            // Never replace live reader bytes; the replacement commits when the last handle closes.
            return TrackOutcome.Deferred
        }
        return finalizeReplacementLocked(id, pr)
    }

    private fun verifyPendingFile(id: String, pending: PendingDelete): AudioFormat? {
        val dest = fileFor(id)
        if (!Files.isRegularFile(dest)) return null
        val size = runCatching { Files.size(dest) }.getOrNull() ?: return null
        if (size != pending.row.bytes || size <= 0L) return null
        val expected = pending.row.format ?: AudioFormat(codec = "opus", container = "webm", itag = 0)
        val check = validateFile(dest, size, expected, activeMask)
        return when (check) {
            is CachedInspectResult.Valid -> check.format
            is CachedInspectResult.Failed ->
                if (check.reason.isTemporarilyUnsupported) (normalizeStoredAudioFormat(expected) ?: expected) else null
        }
    }

    private suspend fun stageAttemptLocked(id: String, limit: Long, quality: Quality): Staged? =
        if (downloadDetailed != null) stageDetailedLocked(id, limit, quality) else stageLegacyLocked(id, limit)

    private suspend fun stageDetailedLocked(id: String, limit: Long, quality: Quality): Staged? {
        val fn = downloadDetailed ?: return null
        val exclude = HashSet<FileIdentity>()
        var firstExcluded: FileIdentity? = null
        var attempt = 1
        while (attempt <= 2) {
            val tmp = try {
                Files.createTempFile(directory, "${keyFor(id)}.", PART_SUFFIX)
            } catch (_: Throwable) {
                return null
            }
            var owned = true
            try {
                var total = 0L
                var result: DownloadedStream? = null
                var failure: Throwable? = null
                try {
                    FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                        result = fn(id, quality, limit, exclude.toSet()) { buf, count ->
                            if (count < 0 || count > buf.size || total + count > limit) {
                                throw IOException("download exceeded its byte limit")
                            }
                            val bb = ByteBuffer.wrap(buf, 0, count)
                            while (bb.hasRemaining()) ch.write(bb)
                            total += count
                        }
                        ch.force(true)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DownloadRepresentationLost) {
                    failure = e
                } catch (t: Throwable) {
                    failure = t
                }
                if (failure is CancellationException) throw failure
                val lost = failure as? DownloadRepresentationLost
                if (lost != null) {
                    val identity = lost.identity
                    val repeated = firstExcluded == identity || !exclude.add(identity)
                    if (attempt >= 2 || repeated) return null
                    firstExcluded = identity
                    attempt++
                    continue
                }
                if (failure != null) return null
                val stream = result ?: return null
                // A repeated identity (server ignored exclude) must never be accepted.
                if (stream.identity != null && stream.identity in exclude) return null
                // Reported byte count, complete transfer and cap must all agree; partial data is never accepted.
                if (stream.bytes <= 0L || total != stream.bytes || stream.bytes > limit) return null
                if (runCatching { Files.size(tmp) }.getOrNull() != total) return null
                val maskNow = activeMask
                val check = validateFile(tmp, total, stream.format, maskNow)
                if (check is CachedInspectResult.Valid) {
                    owned = false
                    return Staged(tmp, total, check.format, "network")
                }
                val reason = (check as CachedInspectResult.Failed).reason
                if (reason.isTemporarilyUnsupported) return null
                // Failed verification of completed bytes: one fresh resolution excluding the invalid candidate.
                val invalidIdentity = stream.identity ?: return null // identity absent: fail closed
                val repeated = firstExcluded == invalidIdentity || !exclude.add(invalidIdentity)
                if (attempt >= 2 || repeated) return null
                firstExcluded = invalidIdentity
                attempt++
                continue
            } finally {
                if (owned) runCatching { Files.deleteIfExists(tmp) }
            }
        }
        return null
    }

    private suspend fun stageLegacyLocked(id: String, limit: Long): Staged? {
        val tmp = try {
            Files.createTempFile(directory, "${keyFor(id)}.", PART_SUFFIX)
        } catch (_: Throwable) {
            return null
        }
        var owned = true
        try {
            var total = 0L
            val written = try {
                FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                    val reported = downloadAudio(id, qualityProvider(), limit) { buf, count ->
                        if (count < 0 || count > buf.size || total + count > limit) {
                            throw IOException("download exceeded its byte limit")
                        }
                        val bb = ByteBuffer.wrap(buf, 0, count)
                        while (bb.hasRemaining()) ch.write(bb)
                        total += count
                    }
                    ch.force(true)
                    if (reported <= 0L || total != reported) 0L else reported
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                0L
            }
            if (written <= 0L) return null
            if (runCatching { Files.size(tmp) }.getOrNull() != written) return null
            val expected = AudioFormat(codec = "opus", container = "webm", itag = 0)
            val check = validateFile(tmp, written, expected, activeMask)
            if (check !is CachedInspectResult.Valid) return null
            owned = false
            return Staged(tmp, written, check.format, "network")
        } finally {
            if (owned) runCatching { Files.deleteIfExists(tmp) }
        }
    }

    override fun save(songs: List<Song>, group: String, title: String) {
        val requested = songs.size
        submit {
            val tracks = songs.distinctBy { it.videoId }
            if (tracks.isEmpty()) return@submit
            val total = tracks.size
            val maxBudget = clampDownloadBudgetBytes(db.maxBytes, availableBytes())
            var remaining = (maxBudget - db.saved.values.sumOf { it.bytes }).coerceAtLeast(0L)
            runCatching { toast(tr("Сохранение:", "Saving:")) }
            publish("0 / $total")
            val ids = mutableListOf<String>()
            var deferred = 0
            var hitLimit = false
            tracks.forEachIndexed { i, song ->
                when (val outcome = downloadTrackLocked(song, manual = true, budget = remaining, group = group, title = title)) {
                    is TrackOutcome.Saved -> {
                        ids.add(song.videoId)
                        remaining = (remaining - outcome.bytes).coerceAtLeast(0L)
                    }
                    TrackOutcome.Deferred -> deferred++
                    TrackOutcome.Failed -> if (remaining < MIN_LIMIT_HINT_BYTES) hitLimit = true
                }
                if (i % 5 == 0) publish("${i + 1} / $total")
            }
            val n = ids.size
            if (group.isNotBlank() && n > 0) {
                val previous = db.groups[group]
                val updated = OfflineList(title.ifBlank { group }, (previous?.ids.orEmpty() + ids).distinct())
                db.groups[group] = updated
                try {
                    saveIndexLocked()
                } catch (t: Throwable) {
                    if (previous == null) db.groups.remove(group) else db.groups[group] = previous
                    throw t
                }
            }
            commit()
            xlog("downloads: save requested=$requested saved=$n total=$total")
            runCatching {
                toast(
                    when {
                        n > 0 -> tr("Сохранено $n из $total", "Saved $n of $total")
                        deferred > 0 -> tr(
                            "Сохранение ждёт закрытия открытого файла",
                            "Saving waits for the open file to close",
                        )
                        hitLimit -> tr("Достигнут лимит хранилища для загрузок", "Download storage limit reached")
                        else -> tr("Не удалось скачать треки", "Could not download tracks")
                    },
                )
            }
        }
    }

    override fun heard(song: Song) = heard(song, allowNetwork = true)

    override fun heard(song: Song, allowNetwork: Boolean) = submit {
        if (!db.smart) return@submit
        val now = nowMs()
        val oldPlays = db.plays.toMap()
        db.plays.replaceAll { _, p -> p.copy(times = p.times.filter { it > now - MONTH_MS }) }
        db.plays.entries.removeAll { it.value.times.isEmpty() }
        val times = db.plays[song.videoId]?.times.orEmpty() + now
        db.plays[song.videoId] = Plays(song, times)
        try {
            commit()
        } catch (t: Throwable) {
            db.plays.clear()
            db.plays.putAll(oldPlays)
            throw t
        }
        // PC downloads playback records bookkeeping only; never start smart transfers or network work.
        if (!allowNetwork) return@submit
        val hasExpiredSmart = db.saved.filterValues { !it.manual }.keys.any { id ->
            (db.plays[id]?.times?.size ?: 0) < SMART_KEEP_PLAYS
        }
        if (times.size >= SMART_ADD_PLAYS || hasExpiredSmart) refreshLocked()
    }

    private class DroppedEntry(
        val id: String,
        val row: Download,
        val trash: Path?,
        val pending: PendingDelete?,
    )

    private fun dropRowsLocked(ids: List<String>) {
        val dropped = ArrayList<DroppedEntry>()
        try {
            for (id in ids) {
                val row = db.saved[id] ?: continue
                val active = synchronized(handleLock) { (activeHandles[id] ?: 0) > 0 }
                if (active) {
                    val pd = synchronized(handleLock) {
                        val gen = fileGeneration.getOrPut(id) { ++generationCounter }
                        PendingDelete(row, gen).also { pendingDelete[id] = it }
                    }
                    db.saved.remove(id)
                    dropped.add(DroppedEntry(id, row, null, pd))
                } else {
                    val dest = fileFor(id)
                    var trash: Path? = null
                    if (Files.isRegularFile(dest)) {
                        val t = Files.createTempFile(directory, "${keyFor(id)}.", REMOVE_SUFFIX)
                        moveReplacingAtomic(dest, t)
                        trash = t
                    }
                    db.saved.remove(id)
                    dropped.add(DroppedEntry(id, row, trash, null))
                }
            }
            saveIndexLocked()
        } catch (t: Throwable) {
            for (d in dropped.asReversed()) {
                db.saved[d.id] = d.row
                if (d.pending != null) {
                    synchronized(handleLock) {
                        if (pendingDelete[d.id] === d.pending) pendingDelete.remove(d.id)
                    }
                }
                if (d.trash != null) {
                    runCatching {
                        if (!Files.exists(fileFor(d.id))) moveReplacingAtomic(d.trash, fileFor(d.id))
                        else Files.deleteIfExists(d.trash)
                    }
                }
            }
            throw t
        }
        for (d in dropped) {
            d.trash?.let { runCatching { Files.deleteIfExists(it) } }
            if (d.pending == null) synchronized(handleLock) { fileGeneration.remove(d.id) }
        }
    }

    private suspend fun refreshLocked() {
        val maxBudget = clampDownloadBudgetBytes(db.maxBytes, availableBytes())
        val manualBytes = db.saved.values.filter { it.manual }.sumOf { it.bytes }
        var budget = (maxBudget - manualBytes).coerceAtLeast(0L)
        val maxTracks = (maxBudget / (4L * 1024 * 1024)).toInt().coerceIn(25, 10_000)
        val keep = mutableSetOf<String>()
        if (db.smart) {
            val ranked = rankedDownloads(
                plays = db.plays,
                pinned = db.saved.filterValues { it.manual }.keys,
                now = nowMs(),
                existingSmart = db.saved.filterValues { !it.manual }.keys,
            )
            for (song in ranked) {
                if (keep.size >= maxTracks || budget <= 0L) break
                when (val outcome = downloadTrackLocked(song, manual = false, budget = budget)) {
                    is TrackOutcome.Saved -> {
                        keep.add(song.videoId)
                        budget -= outcome.bytes
                    }
                    TrackOutcome.Deferred, TrackOutcome.Failed -> Unit
                }
            }
        } else {
            // Smart mode off: keep existing auto-saved tracks that still fit a lowered budget; drop the rest.
            for ((id, item) in db.saved.filterValues { !it.manual }) {
                if (keep.size >= maxTracks || item.bytes > budget) continue
                keep.add(id)
                budget -= item.bytes
            }
        }
        val drop = db.saved.filterValues { !it.manual }.keys.filterNot { it in keep }
        if (drop.isNotEmpty()) dropRowsLocked(drop)
        commit()
    }

    override fun remove(id: String) = submit {
        val entry = db.saved[id] ?: return@submit
        val active = synchronized(handleLock) { (activeHandles[id] ?: 0) > 0 }
        if (active) {
            // Hide row/group membership at durable index commit; keep the full row for resurrection through the
            // last close and defer physical deletion to the exact pending generation.
            val pd = synchronized(handleLock) {
                val gen = fileGeneration.getOrPut(id) { ++generationCounter }
                PendingDelete(entry, gen).also { pendingDelete[id] = it }
            }
            val oldGroups = db.groups.toMap()
            val oldPlay = db.plays[id]
            db.saved.remove(id)
            db.plays.remove(id)
            db.groups.replaceAll { _, list -> list.copy(ids = list.ids - id) }
            db.groups.entries.removeAll { it.value.ids.isEmpty() }
            try {
                saveIndexLocked()
            } catch (t: Throwable) {
                db.saved[id] = entry
                if (oldPlay != null) db.plays[id] = oldPlay else db.plays.remove(id)
                db.groups.clear()
                db.groups.putAll(oldGroups)
                synchronized(handleLock) {
                    if (pendingDelete[id] === pd) pendingDelete.remove(id)
                }
                throw t
            }
            synchronized(handleLock) { validatedRows.remove(id) }
            publish()
            xlog("downloads: removed ${entry.song.videoId} (deferred)")
            return@submit
        }
        // No active reader: move the file aside atomically, persist the removal, then drop the trash. A persist
        // failure restores both the row and the original file.
        val dest = fileFor(id)
        var trash: Path? = null
        var moved = false
        if (Files.isRegularFile(dest)) {
            try {
                val t = Files.createTempFile(directory, "${keyFor(id)}.", REMOVE_SUFFIX)
                moveReplacingAtomic(dest, t)
                trash = t
                moved = true
            } catch (t: Throwable) {
                xlog("downloads: file delete move failed (${t::class.simpleName})")
                trash?.let { runCatching { Files.deleteIfExists(it) } }
                return@submit
            }
        }
        val oldGroups = db.groups.toMap()
        val oldPlay = db.plays[id]
        db.saved.remove(id)
        db.plays.remove(id)
        db.groups.replaceAll { _, list -> list.copy(ids = list.ids - id) }
        db.groups.entries.removeAll { it.value.ids.isEmpty() }
        try {
            saveIndexLocked()
        } catch (t: Throwable) {
            db.saved[id] = entry
            if (oldPlay != null) db.plays[id] = oldPlay else db.plays.remove(id)
            db.groups.clear()
            db.groups.putAll(oldGroups)
            if (moved && trash != null) runCatching { moveReplacingAtomic(trash, dest) }
            throw t
        }
        if (moved && trash != null) runCatching { Files.deleteIfExists(trash) }
        synchronized(handleLock) {
            fileGeneration.remove(id)
            validatedRows.remove(id)
        }
        publish()
        xlog("downloads: removed ${entry.song.videoId}")
    }

    override fun open(id: String): OfflineFile? {
        val publishedState = state.value
        val saved = publishedState.saved.firstOrNull { it.song.videoId == id } ?: return null
        if (id in publishedState.unavailableIds) return null
        val src = fileFor(id)
        if (!Files.isRegularFile(src)) return null
        val length = runCatching { Files.size(src) }.getOrNull() ?: return null
        if (length != saved.bytes || length <= 0L) return null
        val genBefore = synchronized(handleLock) {
            if (pendingDelete.containsKey(id) || pendingReplace.containsKey(id)) return null
            val current = publishedRows[id] ?: return null
            if (current != saved) return null
            publishedGeneration[id] ?: return null
        }
        val fingerprint = rowFingerprint(saved)
        val alreadyValidated = synchronized(handleLock) { validatedRows[id] == fingerprint }
        if (!alreadyValidated) {
            // Same validation as .part/resurrection; the first open after restart probes once on IO outside handleLock.
            val expected = saved.format
            val maskNow = activeMask
            val validated = try {
                runBlocking(Dispatchers.IO) { validateFile(src, length, expected, maskNow) }
            } catch (_: Throwable) {
                null
            }
            if (validated !is CachedInspectResult.Valid) return null
            synchronized(handleLock) {
                if (publishedRows[id] == saved &&
                    publishedGeneration[id] == genBefore &&
                    validatedRows[id] == null
                ) {
                    validatedRows[id] = fingerprint
                }
            }
        }
        synchronized(handleLock) {
            if (pendingDelete.containsKey(id) || pendingReplace.containsKey(id)) return null
            val current = publishedRows[id] ?: return null
            if (current != saved) return null
            if (publishedGeneration[id] != genBefore) return null
            if (isFormatUnavailable(saved.format, activeMask)) return null
            val channel = try {
                FileChannel.open(src, StandardOpenOption.READ)
            } catch (_: IOException) {
                return null
            }
            activeHandles[id] = (activeHandles[id] ?: 0) + 1
            return DesktopOfflineFile(id, channel, length, saved.format, saved.source)
        }
    }

    private inner class DesktopOfflineFile(
        private val id: String,
        private val channel: FileChannel,
        override val length: Long,
        override val format: AudioFormat?,
        override val source: String,
    ) : OfflineFile {
        private val closedFlag = AtomicBoolean(false)

        override fun read(offset: Long, buffer: ByteArray, count: Int) {
            check(!closedFlag.get()) { "offline file is closed" }
            require(offset >= 0L && count >= 0 && count <= buffer.size) {
                "invalid read range offset=$offset count=$count buffer=${buffer.size}"
            }
            require(offset <= length && count.toLong() <= length - offset) {
                "read past end of offline file"
            }
            if (count == 0) return
            val bb = ByteBuffer.wrap(buffer, 0, count)
            var pos = offset
            while (bb.hasRemaining()) {
                val n = channel.read(bb, pos)
                if (n < 0) throw EOFException("unexpected end of offline file")
                if (n == 0) throw IOException("offline read made no progress")
                pos += n
            }
        }

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            runCatching { channel.close() }
            releaseHandle(id)
        }
    }

    // ---- shutdown -------------------------------------------------------------------------------------------

    /** Cancels queued transfers/operations, waits (bounded) for their cleanup and marks the store closed. */
    suspend fun closeAndJoin(timeoutMs: Long = CLOSE_TIMEOUT_MS) {
        if (closed && ioJob.children.none()) return
        closed = true
        io.cancel()
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
            ioJob.children.toList().joinAll()
        }
        val leftoverParts = synchronized(handleLock) {
            val parts = pendingReplace.values.map { it.part }
            pendingReplace.clear()
            parts
        }
        leftoverParts.forEach { runCatching { Files.deleteIfExists(it) } }
    }

    override fun close() {
        runBlocking { closeAndJoin() }
    }

    companion object {
        const val DOWNLOADS_DIR_NAME = "downloads"
        const val INDEX_FILE_NAME = "index.json"
        const val INDEX_VERSION = 2
        const val RECOVERY_MARKER_NAME = "recovery.required"
        const val INDEX_V1_BACKUP_NAME = "index.json.v1.bak"
        const val AUDIO_SUFFIX = ".audio"
        const val PART_SUFFIX = ".part"
        const val MAX_TRACK_FILE_BYTES = 128L * 1024 * 1024
        const val CLOSE_TIMEOUT_MS = 2_500L
        const val HEADER_SCAN_BYTES = 64 * 1024
        private const val MIN_LIMIT_HINT_BYTES = 1L * 1024 * 1024
        private const val ROLLBACK_SUFFIX = ".rollback"
        private const val REMOVE_SUFFIX = ".remove"

        /** Builds the production store backed by the shared InnerTube/HTTP stack and the xcore playback path. */
        fun create(
            profileDir: Path,
            yt: InnerTube,
            http: io.ktor.client.HttpClient,
            qualityProvider: () -> Quality,
            toast: (String) -> Unit,
            maskProvider: () -> Int = { WEBM_OPUS },
            probe: ((Path, Long) -> CachedAudioProbe)? = null,
            onDecoderRuntimeFailure: ((AudioFormat) -> Unit)? = null,
            legacyWebmOnly: Boolean = false,
        ): DesktopDownloads = DesktopDownloads(
            profileDir = profileDir,
            downloadAudio = { videoId, quality, maxBytes, write ->
                downloadTrackAudio(yt, http, videoId, quality, maxBytes, write)
            },
            qualityProvider = qualityProvider,
            toast = toast,
            // Production create always uses the detailed adapter so identity/format/refusal restart is available.
            downloadDetailed = { videoId, quality, maxBytes, exclude, write ->
                downloadTrackAudioDetailed(yt, http, videoId, quality, maxBytes, exclude, write)
            },
            maskProvider = maskProvider,
            cachedProbe = probe,
            onDecoderRuntimeFailure = onDecoderRuntimeFailure,
            legacyWebmOnly = legacyWebmOnly,
        )
    }
}

/**
 * True when [bytes] start with the EBML/WebM signature and declare an Opus audio track without any video track
 * (`V_VP8`/`V_VP9`/`V_AV1`). The desktop playback path (xcore) decodes WebM/Opus only.
 */
internal fun isOpusWebmHeader(bytes: ByteArray): Boolean {
    if (bytes.size < 4) return false
    if (bytes[0] != 0x1A.toByte() || bytes[1] != 0x45.toByte() || bytes[2] != 0xDF.toByte() || bytes[3] != 0xA3.toByte()) {
        return false
    }
    val text = String(bytes, Charsets.ISO_8859_1)
    return text.contains("A_OPUS") && !text.contains("V_VP") && !text.contains("V_AV1")
}
