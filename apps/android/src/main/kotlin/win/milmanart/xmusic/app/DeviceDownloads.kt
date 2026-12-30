package win.milmanart.xmusic.app

import android.content.Context
import android.util.AtomicFile
import io.ktor.client.HttpClient
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.personalization.Telemetry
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

@Serializable
private data class DownloadIndex(
    var smart: Boolean = false,
    var maxBytes: Long = DOWNLOAD_DEFAULT_MAX_BYTES,
    val saved: MutableMap<String, Download> = linkedMapOf(),
    val groups: MutableMap<String, OfflineList> = linkedMapOf(),
    val plays: MutableMap<String, Plays> = mutableMapOf(),
)

/** Stores offline tracks directly in app-private storage (`noBackupFilesDir/downloads`) without folder prompts. */
class DeviceDownloads(
    context: Context,
    private val yt: InnerTube,
    private val http: HttpClient,
    private val qualityProvider: () -> Quality,
    private val toast: (String) -> Unit,
) : Downloads {
    private val dir = File(context.noBackupFilesDir, "downloads").apply { mkdirs() }
    private val manifest = AtomicFile(File(dir, "index.json"))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var db = DownloadIndex()
    override val state = MutableStateFlow(DownloadState())

    init {
        lock.tryLock()
        io.launch {
            try {
                db = runCatching { json.decodeFromString<DownloadIndex>(manifest.readFully().decodeToString()) }
                    .getOrDefault(DownloadIndex())
                db.saved.entries.removeAll { (id, item) -> file(id).length() != item.bytes }
                if (db.smart) {
                    val now = System.currentTimeMillis()
                    db.plays.replaceAll { _, p -> p.copy(times = p.times.filter { it > now - MONTH_MS }) }
                    db.plays.entries.removeAll { it.value.times.isEmpty() }
                    val stale = db.saved.filterValues { !it.manual }.keys.filter { id ->
                        (db.plays[id]?.times?.size ?: 0) < SMART_KEEP_PLAYS
                    }
                    var changed = false
                    for (id in stale) {
                        if (file(id).delete() || !file(id).exists()) {
                            db.saved.remove(id)
                            changed = true
                        }
                    }
                    if (changed) commit()
                }
                publish()
            } finally { lock.unlock() }
        }
    }

    private fun file(id: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$key.audio")
    }

    /** Free space available for downloads plus bytes already used by saved tracks (= 100% of the slider). */
    private fun availableBytes(): Long = dir.usableSpace.coerceAtLeast(0L) + db.saved.values.sumOf { it.bytes }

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

    private fun commit() {
        val bytes = json.encodeToString(db).encodeToByteArray()
        val out = manifest.startWrite()
        try {
            out.write(bytes)
            manifest.finishWrite(out)
        } catch (e: Exception) {
            manifest.failWrite(out)
            throw e
        }
        publish()
    }

    private fun submit(block: suspend () -> Unit) {
        io.launch {
            lock.withLock {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    publish()
                    toast(tr("Не удалось скачать — проверьте интернет и свободное место",
                        "Download failed — check connection and free space"))
                }
            }
        }
    }

    override fun refreshStorage() = submit { publish() }

    override fun smart(enabled: Boolean) {
        Telemetry.log(
            "download_smart_apply",
            source = "DOWNLOADS",
            label = if (enabled) "on" else "off",
            payload = buildJsonObject { put("enabled", enabled) },
        )
        submit {
            db.smart = enabled
            commit()
            if (enabled) refresh()
        }
    }

    override fun setMaxBytes(bytes: Long) {
        submit {
            val previous = db.maxBytes
            val clean = clampDownloadBudgetBytes(bytes, availableBytes())
            db.maxBytes = clean
            commit()
            Telemetry.log(
                "download_limit_set",
                source = "DOWNLOADS",
                payload = buildJsonObject {
                    put("fromBytes", previous)
                    put("toBytes", clean)
                    put("smart", db.smart)
                },
            )
            if (db.smart || db.saved.values.any { !it.manual }) refresh()
        }
    }

    private suspend fun downloadTrack(song: Song, manual: Boolean, budget: Long): Long {
        val id = song.videoId
        val dest = file(id)
        db.saved[id]?.let {
            if (dest.length() == it.bytes) {
                if (manual) db.saved[id] = it.copy(manual = true)
                return if (it.bytes <= budget) it.bytes else 0L
            }
        }
        val diskLimit = (dir.usableSpace - DOWNLOAD_HEADROOM_BYTES).coerceAtLeast(0L)
        val limit = minOf(budget, 128L * 1024 * 1024, diskLimit)
        if (limit <= 0L) return 0L
        val tmp = File(dir, "incoming.part")
        try {
            val written = tmp.outputStream().use { out ->
                downloadTrackAudio(
                    yt, http, id, qualityProvider(), limit,
                    writeChunk = { buf, count -> out.write(buf, 0, count) },
                )
            }
            if (written <= 0L || tmp.length() != written) return 0L
            val header = tmp.inputStream().use { it.readBytesLimited() }
            if (!header.contains("A_OPUS") || header.contains("V_VP") || header.contains("V_AV1")) return 0L
            if (!tmp.renameTo(dest)) return 0L
            db.saved[id] = Download(song, written, manual)
            return written
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return 0L
        } finally {
            tmp.delete()
        }
    }

    private fun java.io.InputStream.readBytesLimited(): String {
        val bytes = ByteArray(65536)
        val count = read(bytes)
        return if (count < 0) "" else String(bytes, 0, count, Charsets.ISO_8859_1)
    }

    override fun save(songs: List<Song>, group: String, title: String) {
        Telemetry.log(
            "download_request",
            source = "DOWNLOADS",
            label = group.ifBlank { "tracks" },
            payload = buildJsonObject {
                put("count", songs.size)
                put("group", group)
                put("title", title)
                if (Telemetry.isDetailed()) {
                    put("tracks", buildJsonArray {
                        songs.forEach { song ->
                            add(buildJsonObject {
                                put("videoId", song.videoId)
                                put("title", song.title)
                                put("artists", song.artists.joinToString(", "))
                                put("album", song.album)
                                put("durationMs", song.durationMs)
                            })
                        }
                    })
                }
            },
        )
        submit {
            val tracks = songs.distinctBy { it.videoId }
            val total = tracks.size
            val maxBudget = clampDownloadBudgetBytes(db.maxBytes, availableBytes())
            var remaining = (maxBudget - db.saved.values.sumOf { it.bytes }).coerceAtLeast(0L)
            toast(tr("Сохраняю…", "Saving…"))
            publish("0 / $total")
            val ids = mutableListOf<String>()
            var hitLimit = false
            tracks.forEachIndexed { i, song ->
                val existing = db.saved[song.videoId]?.takeIf { file(song.videoId).length() == it.bytes }
                if (existing != null) {
                    db.saved[song.videoId] = existing.copy(manual = true)
                    ids.add(song.videoId)
                } else if (remaining <= 0L) {
                    hitLimit = true
                } else {
                    val size = downloadTrack(song, manual = true, budget = remaining)
                    if (size > 0L) {
                        ids.add(song.videoId)
                        remaining = (remaining - size).coerceAtLeast(0L)
                    } else if (remaining < 1024L * 1024L) {
                        hitLimit = true
                    }
                }
                if (i % 5 == 0) publish("${i + 1} / $total")
            }
            val n = ids.size
            if (group.isNotBlank() && n > 0) db.groups[group] = OfflineList(title, ids)
            commit()
            Telemetry.log(
                "download_result",
                source = "DOWNLOADS",
                label = if (n > 0) "ok" else if (hitLimit) "limit" else "failed",
                payload = buildJsonObject {
                    put("saved", n)
                    put("total", total)
                    put("group", group)
                    put("title", title)
                    if (Telemetry.isDetailed()) {
                        put("savedIds", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
                    }
                },
            )
            toast(
                when {
                    n > 0 -> tr("Сохранено $n из $total", "Saved $n of $total")
                    hitLimit -> tr("Достигнут лимит памяти для загрузок", "Download storage limit reached")
                    else -> tr("Не удалось скачать треки", "Could not download tracks")
                },
            )
        }
    }

    override fun heard(song: Song) = submit {
        if (!db.smart) return@submit
        val now = System.currentTimeMillis()
        db.plays.replaceAll { _, p -> p.copy(times = p.times.filter { it > now - MONTH_MS }) }
        db.plays.entries.removeAll { it.value.times.isEmpty() }
        val times = db.plays[song.videoId]?.times.orEmpty() + now
        db.plays[song.videoId] = Plays(song, times)
        commit()
        val hasExpiredSmart = db.saved.filterValues { !it.manual }.keys.any { id ->
            (db.plays[id]?.times?.size ?: 0) < SMART_KEEP_PLAYS
        }
        if (times.size >= SMART_ADD_PLAYS || hasExpiredSmart) refresh()
    }

    private suspend fun refresh() {
        val maxBudget = clampDownloadBudgetBytes(db.maxBytes, availableBytes())
        val manualBytes = db.saved.values.filter { it.manual }.sumOf { it.bytes }
        var budget = (maxBudget - manualBytes).coerceAtLeast(0L)
        val maxTracks = (maxBudget / (4L * 1024 * 1024)).toInt().coerceIn(25, 10_000)
        val keep = mutableSetOf<String>()
        if (db.smart) {
            val ranked = rankedDownloads(
                plays = db.plays,
                pinned = db.saved.filterValues { it.manual }.keys,
                now = System.currentTimeMillis(),
                existingSmart = db.saved.filterValues { !it.manual }.keys,
            )
            for (song in ranked) {
                if (keep.size >= maxTracks || budget <= 0L) break
                val size = downloadTrack(song, manual = false, budget = budget)
                if (size > 0L) {
                    keep.add(song.videoId)
                    budget -= size
                }
            }
        } else {
            // When smart mode is off, only trim existing smart downloads above a lowered storage limit.
            for ((id, item) in db.saved.filterValues { !it.manual }) {
                if (keep.size >= maxTracks || item.bytes > budget) continue
                keep.add(id)
                budget -= item.bytes
            }
        }
        db.saved.filterValues { !it.manual }.keys.filterNot { it in keep }.forEach { id ->
            if (file(id).delete() || !file(id).exists()) db.saved.remove(id)
        }
        commit()
    }

    override fun remove(id: String) = submit {
        Telemetry.log(
            "download_remove",
            source = "DOWNLOADS",
            payload = buildJsonObject {
                put("videoId", id)
                put("title", db.saved[id]?.song?.title)
            },
        )
        check(file(id).delete() || !file(id).exists())
        db.saved.remove(id)
        db.plays.remove(id)
        db.groups.replaceAll { _, list -> list.copy(ids = list.ids - id) }
        db.groups.entries.removeAll { it.value.ids.isEmpty() }
        commit()
    }

    override fun open(id: String): OfflineFile? {
        val saved = state.value.saved.find { it.song.videoId == id } ?: return null
        val src = file(id)
        if (src.length() != saved.bytes) return null
        val handle = runCatching { RandomAccessFile(src, "r") }.getOrNull() ?: return null
        return object : OfflineFile {
            override val length = saved.bytes
            override fun read(offset: Long, buffer: ByteArray, count: Int) {
                handle.seek(offset)
                handle.readFully(buffer, 0, count)
            }
            override fun close() = handle.close()
        }
    }
}
