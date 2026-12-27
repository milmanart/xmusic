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
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DOWNLOAD_DEFAULT_MAX_BYTES
import win.milmanart.xmusic.player.DOWNLOAD_HEADROOM_BYTES
import win.milmanart.xmusic.player.Download
import win.milmanart.xmusic.player.DownloadState
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.MONTH_MS
import win.milmanart.xmusic.player.OfflineFile
import win.milmanart.xmusic.player.OfflineList
import win.milmanart.xmusic.player.Plays
import win.milmanart.xmusic.player.SMART_ADD_PLAYS
import win.milmanart.xmusic.player.SMART_KEEP_PLAYS
import win.milmanart.xmusic.player.clampDownloadBudgetBytes
import win.milmanart.xmusic.player.downloadTrackAudio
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
    val saved: MutableMap<String, Download> = linkedMapOf(),
    val groups: MutableMap<String, OfflineList> = linkedMapOf(),
    val plays: MutableMap<String, Plays> = mutableMapOf(),
)

/**
 * Desktop [Downloads] backed by the isolated profile directory:
 *
 * ```
 * <profile>/downloads/
 *   index.json                 versioned saved tracks, groups, smart plays and budget (atomic replace)
 *   <sha256(videoId)>.audio    complete, validated WebM/Opus files (atomic rename after fsync)
 *   <sha256(videoId)>.*.part   in-flight downloads (removed on failure/cancel and on startup)
 * ```
 *
 * Behaviour matches the Android host semantics: manual saves are pinned; smart mode keeps tracks heard 4+ times
 * in 30 days (1 play keeps an existing smart track); the storage budget is clamped to 1 GB steps with 256 MiB
 * headroom; a file's size and WebM/Opus audio-only header are validated before it is published to the index.
 *
 * One serialized mutation worker on [Dispatchers.IO] performs index changes and network downloads; [open] never
 * waits behind a transfer and returns a positional [OfflineFile] reader. Deleting a track that is currently open
 * is deferred until the last reader closes (important on Windows where open files resist deletion).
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
) : Downloads, AutoCloseable {
    val directory: Path = profileDir.toAbsolutePath().normalize().resolve(DOWNLOADS_DIR_NAME)
    private val indexFile: Path = directory.resolve(INDEX_FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val ioJob = SupervisorJob()
    // A single-lane IO dispatcher gives strict FIFO ordering: init -> submit(block) -> awaitIdle() barrier.
    private val io = CoroutineScope(ioJob + Dispatchers.IO.limitedParallelism(1))
    private val lock = Mutex()
    private val handleLock = Any()
    private val activeHandles = HashMap<String, Int>()
    private val pendingDelete = HashSet<String>()
    @Volatile private var closed = false
    private var db = DesktopDownloadIndex()

    override val state = MutableStateFlow(DownloadState())
    private val _initState = MutableStateFlow(DownloadsInitState.LOADING)
    val initState: StateFlow<DownloadsInitState> = _initState.asStateFlow()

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

        // Stale partial downloads and half-written index temp files are never useful after a crash/restart.
        listFiles().filter { file ->
            val name = file.fileName.toString()
            name.endsWith(PART_SUFFIX) || (name.startsWith("$INDEX_FILE_NAME.") && name.endsWith(".tmp"))
        }.forEach { part ->
            runCatching { Files.deleteIfExists(part) }
                .onFailure { xlog("downloads: cannot remove stale temp file (${it::class.simpleName})") }
        }

        var changed = false
        var loaded: DesktopDownloadIndex? = null
        if (Files.exists(indexFile)) {
            if (!Files.isRegularFile(indexFile)) {
                throw IOException("downloads index is not a regular file")
            }
            val text = runCatching { Files.readString(indexFile) }.getOrNull()
            loaded = text?.let { raw -> runCatching { json.decodeFromString<DesktopDownloadIndex>(raw) }.getOrNull() }
            if (loaded == null || loaded.version != INDEX_VERSION) {
                xlog("downloads: index is corrupt or from an unsupported version; moving it aside")
                quarantineIndex()
                loaded = null
                changed = true
            }
        }
        db = loaded ?: DesktopDownloadIndex()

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

        // Orphan audio files (not referenced by the index) are removed so storage accounting stays truthful.
        val known = db.saved.keys.mapTo(HashSet()) { keyFor(it) }
        listFiles().filter { it.fileName.toString().endsWith(AUDIO_SUFFIX) }.forEach { file ->
            val key = file.fileName.toString().removeSuffix(AUDIO_SUFFIX)
            if (key !in known) {
                runCatching { Files.deleteIfExists(file) }
                changed = true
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

        if (changed) saveIndexLocked()
        publish()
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

    // ---- storage helpers ------------------------------------------------------------------------------------

    private fun keyFor(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun fileFor(id: String): Path = directory.resolve("${keyFor(id)}$AUDIO_SUFFIX")

    private fun availableBytes(): Long = freeSpace(directory).coerceAtLeast(0L) + db.saved.values.sumOf { it.bytes }

    private fun publish(progress: String? = null) {
        val avail = availableBytes()
        state.value = DownloadState(
            smart = db.smart,
            saved = db.saved.values.toList(),
            groups = db.groups.toMap(),
            progress = progress,
            maxBytes = clampDownloadBudgetBytes(db.maxBytes, avail),
            availableBytes = avail,
        )
    }

    /** Atomic durable index write; throws on failure so callers do not publish unpersisted bookkeeping. */
    private fun saveIndexLocked() {
        val bytes = json.encodeToString(db).toByteArray(Charsets.UTF_8)
        var tmp: Path? = null
        try {
            tmp = Files.createTempFile(directory, "$INDEX_FILE_NAME.", ".tmp")
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                ch.force(true)
            }
            moveReplacing(tmp, indexFile, atomic = true)
            tmp = null
        } finally {
            if (tmp != null) runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private fun commit() {
        saveIndexLocked()
        publish()
    }

    private fun moveReplacing(from: Path, to: Path, atomic: Boolean) {
        var lastError: IOException? = null
        for (attempt in 0 until 6) {
            try {
                if (atomic) {
                    try {
                        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
                    }
                } else {
                    Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (e: java.nio.file.FileSystemException) {
                lastError = e
                if (attempt == 5) break
                runCatching { Thread.sleep(20L) }
            }
        }
        throw lastError ?: IOException("could not replace $to")
    }

    private enum class DeleteResult { DELETED, DEFERRED, FAILED }

    /**
     * Deletes a saved file now if no reader is active; otherwise marks it for deferred deletion until the last
     * reader closes. [DeleteResult.FAILED] means the file is still present and the index entry must stay.
     */
    private fun requestDelete(id: String): DeleteResult {
        val deferred = synchronized(handleLock) {
            if ((activeHandles[id] ?: 0) > 0) {
                pendingDelete.add(id)
                true
            } else false
        }
        if (deferred) return DeleteResult.DEFERRED
        return if (deleteFileImmediately(id)) DeleteResult.DELETED else DeleteResult.FAILED
    }

    private fun deleteFileImmediately(id: String): Boolean = try {
        Files.deleteIfExists(fileFor(id))
        true
    } catch (t: Throwable) {
        xlog("downloads: file delete failed (${t::class.simpleName})")
        false
    }

    private fun releaseHandle(id: String) {
        synchronized(handleLock) {
            val left = (activeHandles[id] ?: 1) - 1
            if (left > 0) {
                activeHandles[id] = left
                return
            }
            activeHandles.remove(id)
            if (pendingDelete.remove(id)) {
                runCatching { Files.deleteIfExists(fileFor(id)) }
                    .onFailure { xlog("downloads: deferred delete failed (${it::class.simpleName})") }
            }
        }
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
                    runCatching { publish() }
                    runCatching {
                        toast(tr("Не удалось сохранить - проверьте соединение и свободное место",
                            "Download failed - check connection and free space"))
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

    override fun smart(enabled: Boolean) = submit {
        db.smart = enabled
        commit()
        if (enabled) refreshLocked()
    }

    override fun setMaxBytes(bytes: Long) = submit {
        val clean = clampDownloadBudgetBytes(bytes, availableBytes())
        db.maxBytes = clean
        commit()
        if (db.smart || db.saved.values.any { !it.manual }) refreshLocked()
    }

    private suspend fun downloadTrackLocked(song: Song, manual: Boolean, budget: Long): Long {
        val id = song.videoId
        val dest = fileFor(id)
        // Re-downloading a track whose file is still open by a removed reader: instead of overwriting a file that
        // Windows may keep locked (and later deleting the new file when the old reader closes), resurrect the intact
        // pending-delete file and cancel the deferred deletion. The old reader keeps reading valid bytes.
        var pendingOpen = false
        val resurrectedBytes = synchronized(handleLock) {
            if (pendingDelete.contains(id) && (activeHandles[id] ?: 0) > 0) {
                pendingOpen = true
                val size = runCatching { Files.size(dest) }.getOrNull()
                if (size != null && size > 0L && size <= budget && looksLikeOpusWebm(dest)) {
                    pendingDelete.remove(id)
                    size
                } else null
            } else null
        }
        if (pendingOpen) {
            // Never overwrite a file that an old reader still holds open; only a valid, affordable file is resurrected.
            if (resurrectedBytes == null) return 0L
            db.saved[id] = Download(song, resurrectedBytes, manual)
            return resurrectedBytes
        }
        val existing = db.saved[id]
        if (existing != null) {
            val size = runCatching { Files.size(dest) }.getOrNull()
            if (size == existing.bytes && existing.bytes > 0L) {
                if (manual && !existing.manual) db.saved[id] = existing.copy(manual = true)
                return if (existing.bytes <= budget) existing.bytes else 0L
            }
            db.saved.remove(id)
            runCatching { Files.deleteIfExists(dest) }
        }
        val diskLimit = (freeSpace(directory) - DOWNLOAD_HEADROOM_BYTES).coerceAtLeast(0L)
        val limit = minOf(budget, perTrackMaxBytes, diskLimit)
        if (limit <= 0L) return 0L
        val tmp = Files.createTempFile(directory, "${keyFor(id)}.", PART_SUFFIX)
        try {
            val written = try {
                var total = 0L
                FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                    try {
                        val reported = downloadAudio(id, qualityProvider(), limit) { buf, count ->
                            if (count < 0 || count > buf.size || total + count > limit) {
                                throw IOException("download exceeded its byte limit")
                            }
                            val bb = ByteBuffer.wrap(buf, 0, count)
                            while (bb.hasRemaining()) ch.write(bb)
                            total += count
                        }
                        if (reported <= 0L || total != reported) 0L else reported
                    } finally {
                        runCatching { ch.force(true) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                0L
            }
            if (written <= 0L) return 0L
            if (runCatching { Files.size(tmp) }.getOrNull() != written) return 0L
            if (!looksLikeOpusWebm(tmp)) return 0L
            moveReplacing(tmp, dest, atomic = true)
            db.saved[id] = Download(song, written, manual)
            return written
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private fun looksLikeOpusWebm(path: Path): Boolean {
        val header = runCatching {
            Files.newInputStream(path).use { input -> input.readNBytes(HEADER_SCAN_BYTES) }
        }.getOrNull() ?: return false
        return isOpusWebmHeader(header)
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
            var hitLimit = false
            tracks.forEachIndexed { i, song ->
                val dest = fileFor(song.videoId)
                val existing = db.saved[song.videoId]?.takeIf {
                    it.bytes > 0L && runCatching { Files.size(dest) }.getOrNull() == it.bytes
                }
                var indexDirty = false
                if (existing != null) {
                    if (!existing.manual) {
                        db.saved[song.videoId] = existing.copy(manual = true)
                        indexDirty = true
                    }
                    ids.add(song.videoId)
                } else if (remaining <= 0L) {
                    hitLimit = true
                } else {
                    val size = downloadTrackLocked(song, manual = true, budget = remaining)
                    if (size > 0L) {
                        ids.add(song.videoId)
                        remaining = (remaining - size).coerceAtLeast(0L)
                        indexDirty = true
                    } else if (remaining < MIN_LIMIT_HINT_BYTES) {
                        hitLimit = true
                    }
                }
                // Persist each successful track immediately so a later failure/crash never loses earlier saves.
                if (indexDirty) saveIndexLocked()
                if (i % 5 == 0) publish("${i + 1} / $total")
            }
            val n = ids.size
            if (group.isNotBlank() && n > 0) {
                val previous = db.groups[group]?.ids.orEmpty()
                db.groups[group] = OfflineList(title.ifBlank { group }, (previous + ids).distinct())
            }
            commit()
            xlog("downloads: save requested=$requested saved=$n total=$total")
            runCatching {
                toast(
                    when {
                        n > 0 -> tr("Сохранено $n из $total", "Saved $n of $total")
                        hitLimit -> tr("Достигнут лимит хранилища для загрузок", "Download storage limit reached")
                        else -> tr("Не удалось скачать треки", "Could not download tracks")
                    },
                )
            }
        }
    }

    override fun heard(song: Song) = submit {
        if (!db.smart) return@submit
        val now = nowMs()
        db.plays.replaceAll { _, p -> p.copy(times = p.times.filter { it > now - MONTH_MS }) }
        db.plays.entries.removeAll { it.value.times.isEmpty() }
        val times = db.plays[song.videoId]?.times.orEmpty() + now
        db.plays[song.videoId] = Plays(song, times)
        commit()
        val hasExpiredSmart = db.saved.filterValues { !it.manual }.keys.any { id ->
            (db.plays[id]?.times?.size ?: 0) < SMART_KEEP_PLAYS
        }
        if (times.size >= SMART_ADD_PLAYS || hasExpiredSmart) refreshLocked()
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
                val size = downloadTrackLocked(song, manual = false, budget = budget)
                if (size > 0L) {
                    keep.add(song.videoId)
                    budget -= size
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
        for (id in drop) {
            if (requestDelete(id) != DeleteResult.FAILED) db.saved.remove(id)
        }
        commit()
    }

    override fun remove(id: String) = submit {
        val entry = db.saved[id] ?: return@submit
        // With active readers the file is deleted when the last reader closes; the index entry can still go now.
        if (requestDelete(id) == DeleteResult.FAILED) return@submit
        db.saved.remove(id)
        db.plays.remove(id)
        db.groups.replaceAll { _, list -> list.copy(ids = list.ids - id) }
        db.groups.entries.removeAll { it.value.ids.isEmpty() }
        commit()
        xlog("downloads: removed ${entry.song.videoId}")
    }

    override fun open(id: String): OfflineFile? {
        val saved = state.value.saved.firstOrNull { it.song.videoId == id } ?: return null
        val src = fileFor(id)
        if (!Files.isRegularFile(src)) return null
        val length = runCatching { Files.size(src) }.getOrNull() ?: return null
        if (length != saved.bytes) return null
        synchronized(handleLock) {
            if (pendingDelete.contains(id)) return null
            val channel = try {
                FileChannel.open(src, StandardOpenOption.READ)
            } catch (_: IOException) {
                return null
            }
            activeHandles[id] = (activeHandles[id] ?: 0) + 1
            return DesktopOfflineFile(id, channel, length)
        }
    }

    private inner class DesktopOfflineFile(
        private val id: String,
        private val channel: FileChannel,
        override val length: Long,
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
    }

    override fun close() {
        runBlocking { closeAndJoin() }
    }

    companion object {
        const val DOWNLOADS_DIR_NAME = "downloads"
        const val INDEX_FILE_NAME = "index.json"
        const val INDEX_VERSION = 1
        const val AUDIO_SUFFIX = ".audio"
        const val PART_SUFFIX = ".part"
        const val MAX_TRACK_FILE_BYTES = 128L * 1024 * 1024
        const val CLOSE_TIMEOUT_MS = 2_500L
        const val HEADER_SCAN_BYTES = 64 * 1024
        private const val MIN_LIMIT_HINT_BYTES = 1L * 1024 * 1024

        /** Builds the production store backed by the shared InnerTube/HTTP stack and the xcore playback path. */
        fun create(
            profileDir: Path,
            yt: InnerTube,
            http: io.ktor.client.HttpClient,
            qualityProvider: () -> Quality,
            toast: (String) -> Unit,
        ): DesktopDownloads = DesktopDownloads(
            profileDir = profileDir,
            downloadAudio = { videoId, quality, maxBytes, write ->
                downloadTrackAudio(yt, http, videoId, quality, maxBytes, write)
            },
            qualityProvider = qualityProvider,
            toast = toast,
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
