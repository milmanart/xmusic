package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import win.milmanart.xmusic.audio.ADTS_LC
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.FLAC
import win.milmanart.xmusic.audio.LocalDecoderException
import win.milmanart.xmusic.audio.MP3
import win.milmanart.xmusic.audio.OGG_OPUS
import win.milmanart.xmusic.audio.OGG_VORBIS
import win.milmanart.xmusic.audio.WAV
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.audio.createCachedAudioTrack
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
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.MONTH_MS
import win.milmanart.xmusic.player.OfflineFile
import win.milmanart.xmusic.player.OfflineList
import win.milmanart.xmusic.player.Plays
import win.milmanart.xmusic.player.SMART_ADD_PLAYS
import win.milmanart.xmusic.player.SMART_KEEP_PLAYS
import win.milmanart.xmusic.player.SaveIssue
import win.milmanart.xmusic.player.downloadTrackAudio
import win.milmanart.xmusic.player.downloadTrackAudioDetailed
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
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

/** Atomically published folder state + root generation pair (never sampled separately by observers). */
internal data class FolderPublication(
    val folder: FolderState,
    val generation: Long,
)

@Serializable
private data class DesktopDownloadIndex(
    val version: Int = DesktopDownloads.INDEX_VERSION,
    var smart: Boolean = false,
    var maxBytes: Long = DEFAULT_SMART_BYTES,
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

private fun legacyWebmFormat(): AudioFormat = AudioFormat(codec = "opus", container = "webm", itag = 0)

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
 * One mutation owner serializes index writes under a short-lived mutex; folder scans, source copies, network
 * transfers and probes run outside that mutex and outside the handle lock. Every staged part is revalidated
 * (generation, source policy, smart state, id/target limits, manual promotion, length/probe) immediately before
 * commit. A folder match is preferred; the network is used without a folder or only with explicit hybrid consent.
 * Manual copies are never evicted by smart retention; unavailable-but-valid rows stay pinned/visible until an
 * explicit replacement or removal succeeds.
 */
class DesktopDownloads internal constructor(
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
    // ---- W3-I folder worker, settings, IO and clock seams (appended with defaults; old call sites unchanged) ----
    private val folderSettings: DesktopFolderSettings? = null,
    private val scanner: DesktopMusicFolderScanner = DesktopMusicFolderScanner(),
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val monoNowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val localTrackCreator: (AudioEngine, Path, Long, Int) -> AudioTrack = { engine, file, bytes, kind ->
        createCachedAudioTrack(engine, file, bytes, kind)
    },
    cacheAccess: DesktopCacheAccess? = null,
    /**
     * Production detailed-download adapter with an authorization callback checked immediately before every
     * resolution, refresh and HTTP range request. Test doubles keep using [downloadDetailed] unchanged.
     */
    private val downloadDetailedAuthorized: (suspend (
        videoId: String,
        quality: Quality,
        maxBytes: Long,
        exclude: Set<FileIdentity>,
        authorize: () -> Boolean,
        write: (ByteArray, Int) -> Unit,
    ) -> DownloadedStream?)? = null,
) : Downloads, AutoCloseable {
    val directory: Path = profileDir.toAbsolutePath().normalize().resolve(DOWNLOADS_DIR_NAME)
    private val cache: DesktopCacheAccess = cacheAccess ?: DesktopCacheAccess(directory)
    /** Test seam invoked after the staged-part identity check and before the final atomic commit move. */
    @Volatile internal var beforeCommitMove: (() -> Unit)? = null
    /** Test seam invoked before durably writing the index (inside the mutation owner). */
    @Volatile internal var beforeIndexPersist: (() -> Unit)? = null
    private val indexFile: Path = directory.resolve(INDEX_FILE_NAME)
    private val recoveryMarker: Path = directory.resolve(RECOVERY_MARKER_NAME)
    private val indexV1Backup: Path = directory.resolve(INDEX_V1_BACKUP_NAME)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val ioJob = SupervisorJob()
    private val ioScope = CoroutineScope(ioJob + ioDispatcher)
    // Folder commands/persistence must never queue behind a blocked transfer on the serialized download worker;
    // stale folder work is cancelled/ignored by rootGeneration checks instead.
    private val folderScope = CoroutineScope(ioJob + Dispatchers.IO)
    // Accepted consent withdrawals are never cancelled by folder replacement or shutdown; they outlive ioJob.
    private val revocationJob = SupervisorJob()
    private val revocationScope = CoroutineScope(revocationJob + Dispatchers.IO)
    /** Single mutation owner for db/index transitions and publishing. Never held across scans/reads/transfers. */
    private val lock = Mutex()
    private val handleLock = Any()
    private val jobLock = Any()

    // ---- handle/publish/generation state (handleLock) ----
    private val activeHandles = HashMap<String, Int>()
    private val pendingDelete = HashMap<String, PendingDelete>()
    private val pendingDeleteReservations = HashMap<String, PendingDelete>()
    private val pendingReplace = HashMap<String, PendingReplace>()
    private val removingIds = HashSet<String>()
    private val pendingTrash = ArrayList<PendingTrash>()
    private val ownedParts = LinkedHashSet<Path>()
    private val fileGeneration = HashMap<String, Long>()
    private var generationCounter = 0L
    private val publishedRows = HashMap<String, Download>()
    private val publishedGeneration = HashMap<String, Long>()
    private data class ValidatedRow(
        val fingerprint: String,
        val generation: Long,
        val identity: CacheFileIdentity,
    )
    private val validatedRows = HashMap<String, ValidatedRow>()
    private var rowGenerationCounter = 0L
    private val idMutexes = HashMap<String, Mutex>()

    // Generation stamps: synchronous invalidation before work is queued; re-checked at commit.
    private var rootGeneration = 0L
    private val idGenerations = HashMap<String, Long>()
    private var idGenerationCounter = 0L
    private var smartGeneration = 0L
    private var rankGeneration = 0L

    // Folder policy/index state (handleLock)
    private var folderRoot: Path? = null
    private var folderBlockedNoNetwork: Boolean = false
    /** Effective hybrid consent: only true after a committed durable grant (or session-only explicit consent). */
    private var folderNetworkFallback: Boolean = false
    /** Last requested consent (may be pending persistence and is never itself treated as effective). */
    private var folderFallbackRequested: Boolean = false
    /** Monotonic consent command revision; every network attempt rechecks it immediately before network IO. */
    private var folderFallbackRevision: Long = 0L
    /** Accepted withdrawal jobs not yet completed; shutdown waits for them even if created around close(). */
    private var pendingRevocationJobs: Int = 0
    private var folderDisplayName: String? = null
    private var folderStatus: FolderStatus = FolderStatus.NONE
    private var folderIssue: SaveIssue? = null
    private var folderIndex: FolderIndex? = null
    private var folderIndexAtMono: Long = 0L
    private var folderIndexRootGeneration: Long = -1L
    private var folderScanJob: Job? = null
    private var folderScanRootGeneration: Long = -1L
    private var folderScanGenerationCounter: Long = 0L
    private var folderActiveScanGeneration: Long = -1L
    /** Strict FIFO settings-persistence chain; independent of scans, copies and network transfers. */
    private var folderSettingsTail: CompletableDeferred<Unit> = CompletableDeferred(Unit)
    private val _folderPublication = MutableStateFlow(FolderPublication(FolderState(), 0L))
    internal val folderPublication: StateFlow<FolderPublication> = _folderPublication.asStateFlow()

    // ---- job tracking (jobLock) ----
    private val tracked = LinkedHashSet<TrackedJob>()
    private var initJobRef: Job? = null
    private val initialized = CompletableDeferred<Boolean>()

    @Volatile private var activeMask: Int = runCatching { maskProvider() }.getOrDefault(WEBM_OPUS)
    private val useLegacyWebmValidation: Boolean =
        legacyWebmOnly ||
            (downloadDetailed == null && downloadDetailedAuthorized == null && cachedProbe == null)
    @Volatile private var closed = false
    private var db = DesktopDownloadIndex()

    override val state = MutableStateFlow(DownloadState())
    private val _initState = MutableStateFlow(DownloadsInitState.LOADING)
    val initState: StateFlow<DownloadsInitState> = _initState.asStateFlow()

    private enum class JobKind {
        INIT,
        FOLDER_SCAN,
        FOLDER_FALLBACK,
        FOLDER_REVOCATION,
        FOLDER_CLEAR,
        SAVE_BATCH,
        SAVE_TRACK,
        REFRESH_SMART,
        FINALIZE_REPLACE,
        REMOVE,
        SMART_TOGGLE,
        SET_MAX,
        HEARD,
        MAINTENANCE,
    }

    private class TrackedJob(
        val kind: JobKind,
        val id: String?,
        val rootGen: Long,
        val smart: Boolean,
        val smartGen: Long,
    ) {
        lateinit var job: Job
    }

    private class PendingDelete(
        val row: Download,
        val generation: Long,
        var attempts: Int = 0,
    )

    private class PendingVerification(
        val format: AudioFormat,
        val identity: CacheFileIdentity,
        val validated: Boolean,
    )

    private sealed interface PendingFileCheck {
        data class Intact(val verification: PendingVerification) : PendingFileCheck
        data object NonIntact : PendingFileCheck
        data object Indeterminate : PendingFileCheck
    }

    private sealed interface PinnedIdentity {
        data class Present(val identity: CacheFileIdentity) : PinnedIdentity
        data object Missing : PinnedIdentity
        data object Invalid : PinnedIdentity
        data object Unsafe : PinnedIdentity
        data object Indeterminate : PinnedIdentity
    }

    private sealed interface PinnedInspection {
        data class Inspected(val check: CachedInspectResult, val identity: CacheFileIdentity) : PinnedInspection
        data object Missing : PinnedInspection
        data object Invalid : PinnedInspection
        data object Unsafe : PinnedInspection
        data object Indeterminate : PinnedInspection
    }

    private class PendingTrash(
        val path: Path,
        var attempts: Int = 0,
    )

    private class StagedPlan(
        val part: Path,
        val id: String,
        val song: Song,
        val bytes: Long,
        val format: AudioFormat,
        val source: String,
        val manual: Boolean,
        val idGen: Long,
        val smartGen: Long,
        val rootGen: Long,
        val folderRoot: Path?,
        val folderIndexGeneration: Long?,
        val networkRoute: Boolean,
        val expectedKind: Int = 0,
        val expectedRate: Int = 0,
        val expectedFrames48: Long = 0L,
        val smartBudgetLimit: Long = Long.MAX_VALUE,
        val partIdentity: CacheFileIdentity? = null,
    )

    private class PendingReplace(
        val plan: StagedPlan,
        val oldRow: Download? = null,
    )

    private sealed interface TrackOutcome {
        data class Saved(val bytes: Long) : TrackOutcome
        data object Deferred : TrackOutcome
        data object Failed : TrackOutcome
    }

    private class Staged(
        val part: Path,
        val bytes: Long,
        val format: AudioFormat,
        val source: String,
        val evidence: CachedProbeEvidence? = null,
        val partIdentity: CacheFileIdentity? = null,
    )

    private sealed interface IndexClassification {
        data object Malformed : IndexClassification
        data object Unsupported : IndexClassification
        data class V1(val storedMaxBytes: Boolean, val root: JsonObject) : IndexClassification
        data class V2(val root: JsonObject) : IndexClassification
    }

    private class InvalidIndexException : Exception("invalid downloads index")

    private sealed interface FolderScanOutcome {
        data class Success(val index: FolderIndex) : FolderScanOutcome
        data class Failure(val issue: SaveIssue) : FolderScanOutcome
    }

    private sealed interface FolderIndexLookup {
        data object NoFolder : FolderIndexLookup
        data object Blocked : FolderIndexLookup
        data object Stale : FolderIndexLookup
        data class Index(
            val index: FolderIndex,
            val root: Path,
            val networkFallback: Boolean,
            val fallbackRevision: Long,
        ) : FolderIndexLookup

        data class Unavailable(val issue: SaveIssue, val status: FolderStatus) : FolderIndexLookup
    }

    private data class FolderPolicySnapshot(
        val rootGen: Long,
        val blockedNoNetwork: Boolean,
        val root: Path?,
        val networkFallback: Boolean,
        val fallbackRevision: Long,
        val status: FolderStatus,
        val issue: SaveIssue?,
        val index: FolderIndex?,
        val indexRootGen: Long,
        val indexAtMono: Long,
    )

    private class FolderNetworkAuthorization(
        val rootGen: Long,
        val root: Path?,
        val fallbackRevision: Long,
        val indexGeneration: Long?,
    )

    private class FolderSettingsTicket(
        val prior: CompletableDeferred<Unit>,
        val completion: CompletableDeferred<Unit>,
    )

    private sealed interface FolderAttempt {
        data class Done(val outcome: TrackOutcome) : FolderAttempt
        data class Fallback(val issue: SaveIssue) : FolderAttempt
    }

    init {
        val job = newTrackedJob(JobKind.INIT, rootGen = 0L) {
            var ok = false
            try {
                lock.withLock { initializeLocked() }
                ok = true
            } catch (t: Throwable) {
                xlog("downloads: initialization failed (${t::class.simpleName})")
                synchronized(handleLock) { state.value = DownloadState() }
            }
            _initState.value = if (ok) DownloadsInitState.READY else DownloadsInitState.FAILED
            if (ok) restoreFolderOnInit()
            initialized.complete(ok)
        }
        initJobRef = job
        job.start()
    }

    // ---- job tracking / bounded shutdown ----------------------------------------------------------------

    private fun newTrackedJob(
        kind: JobKind,
        id: String? = null,
        rootGen: Long = synchronized(handleLock) { rootGeneration },
        smart: Boolean = false,
        smartGen: Long = synchronized(handleLock) { smartGeneration },
        block: suspend () -> Unit,
    ): Job {
        val handle = TrackedJob(kind, id, rootGen, smart, smartGen)
        val scope = when (kind) {
            JobKind.FOLDER_SCAN, JobKind.FOLDER_CLEAR, JobKind.FOLDER_FALLBACK -> folderScope
            JobKind.FOLDER_REVOCATION -> revocationScope
            else -> ioScope
        }
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        handle.job = job
        job.invokeOnCompletion { synchronized(jobLock) { tracked.remove(handle) } }
        synchronized(jobLock) {
            if (closed && kind != JobKind.FOLDER_REVOCATION) {
                job.cancel()
            } else {
                tracked.add(handle)
            }
        }
        return job
    }

    private fun launchTracked(
        kind: JobKind,
        id: String? = null,
        rootGen: Long = synchronized(handleLock) { rootGeneration },
        smart: Boolean = false,
        smartGen: Long = synchronized(handleLock) { smartGeneration },
        block: suspend () -> Unit,
    ): Job {
        val job = newTrackedJob(kind, id, rootGen, smart, smartGen, block)
        job.start()
        return job
    }

    private fun cancelTracked(predicate: (TrackedJob) -> Boolean) {
        val jobs = synchronized(jobLock) {
            if (closed && tracked.isEmpty()) emptyList() else tracked.filter(predicate).map { it.job }
        }
        jobs.forEach { runCatching { it.cancel() } }
    }

    private suspend fun awaitReady(): Boolean {
        if (!initialized.await()) return false
        return !closed && _initState.value != DownloadsInitState.FAILED
    }

    private fun reportIo() {
        runCatching { toast(tr("Ошибка чтения или записи", "Read or write failed")) }
    }

    private fun reportGenericFailure() {
        runCatching {
            toast(tr(
                "Не удалось сохранить - проверьте соединение и свободное место",
                "Download failed - check connection and free space",
            ))
        }
    }

    /** Waits until every operation queued so far (including initialization, scans and final commits) has finished. */
    suspend fun awaitIdle() {
        while (true) {
            val jobs = synchronized(jobLock) { tracked.map { it.job } }
            if (jobs.isEmpty()) break
            for (job in jobs) job.join()
            if (synchronized(jobLock) { tracked.isEmpty() }) break
        }
        lock.withLock { }
    }

    /** Waits for initialization to finish and returns its state. */
    suspend fun awaitInitialized(): DownloadsInitState {
        initJobRef?.join()
        return _initState.value
    }

    /** Monotonic root generation for binding folder commands to the UI-displayed root. */
    internal val folderGeneration: Long get() = synchronized(handleLock) { rootGeneration }

    // ---- folder state / public folder API ---------------------------------------------------------------

    /** Selects a new music folder (session-only if [folderSettings] is null). Choosing a folder starts fallback off. */
    fun selectMusicFolder(root: Path, expectedGeneration: Long? = null): Job? {
        val normalized: Path = try {
            root.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            return null
        }
        val gen: Long
        val scanGen: Long
        val ticket: FolderSettingsTicket
        val fallbackRev: Long
        val leftoverParts = ArrayList<Path>()
        synchronized(handleLock) {
            if (closed || _initState.value == DownloadsInitState.FAILED) return null
            if (expectedGeneration != null && rootGeneration != expectedGeneration) return null
            rootGeneration++
            gen = rootGeneration
            folderFallbackRevision++
            fallbackRev = folderFallbackRevision
            folderFallbackRequested = false
            folderScanJob = null
            folderScanRootGeneration = -1L
            folderActiveScanGeneration = -1L
            scanGen = ++folderScanGenerationCounter
            folderActiveScanGeneration = scanGen
            folderRoot = normalized
            folderBlockedNoNetwork = false
            folderNetworkFallback = false
            folderDisplayName = sanitizeFolderDisplayName(normalized)
            folderStatus = FolderStatus.SCANNING
            folderIssue = null
            folderIndex = null
            folderIndexAtMono = 0L
            folderIndexRootGeneration = -1L
            ticket = reserveFolderSettingsTicketLocked()
            collectPendingReplacesLocked(leftoverParts)
            publishFolderStateLocked()
        }
        cancelTracked {
            it.kind == JobKind.FOLDER_SCAN || it.kind == JobKind.FOLDER_FALLBACK || it.kind == JobKind.FOLDER_CLEAR ||
                it.kind == JobKind.SAVE_BATCH || it.kind == JobKind.SAVE_TRACK ||
                it.kind == JobKind.REFRESH_SMART || it.kind == JobKind.FINALIZE_REPLACE
        }
        leftoverParts.forEach { deleteOwnedPart(it) }
        val job = newTrackedJob(JobKind.FOLDER_SCAN, rootGen = gen) {
            runSelectAndScanJob(gen, normalized, scanGen, ticket, fallbackRev)
        }
        job.invokeOnCompletion { chainAbandonedFolderSettingsTicket(ticket) }
        synchronized(handleLock) {
            if (closed || rootGeneration != gen || folderActiveScanGeneration != scanGen) {
                job.cancel()
            } else {
                folderScanJob = job
                folderScanRootGeneration = gen
            }
        }
        job.start()
        return job
    }

    /** Clears the music folder; cached copies stay. A failed settings clear disables scans and surfaces BLOCKED. */
    fun clearMusicFolder(expectedGeneration: Long? = null): Job? {
        val gen: Long
        val ticket: FolderSettingsTicket
        val leftoverParts = ArrayList<Path>()
        synchronized(handleLock) {
            if (closed || _initState.value == DownloadsInitState.FAILED) return null
            if (expectedGeneration != null && rootGeneration != expectedGeneration) return null
            rootGeneration++
            gen = rootGeneration
            folderFallbackRevision++
            folderFallbackRequested = false
            folderScanJob = null
            folderScanRootGeneration = -1L
            folderActiveScanGeneration = -1L
            folderRoot = null
            // Keep network routing blocked while clear persistence is pending; unlock only after commit succeeds.
            folderBlockedNoNetwork = folderSettings != null
            folderNetworkFallback = false
            folderFallbackRequested = false
            folderDisplayName = null
            folderStatus = FolderStatus.NONE
            folderIssue = null
            folderIndex = null
            folderIndexAtMono = 0L
            folderIndexRootGeneration = -1L
            ticket = reserveFolderSettingsTicketLocked()
            collectPendingReplacesLocked(leftoverParts)
            publishFolderStateLocked()
        }
        cancelTracked {
            it.kind == JobKind.FOLDER_SCAN || it.kind == JobKind.FOLDER_FALLBACK || it.kind == JobKind.FOLDER_CLEAR ||
                it.kind == JobKind.SAVE_BATCH || it.kind == JobKind.SAVE_TRACK ||
                it.kind == JobKind.REFRESH_SMART || it.kind == JobKind.FINALIZE_REPLACE
        }
        leftoverParts.forEach { deleteOwnedPart(it) }
        val settings = folderSettings ?: run {
            chainAbandonedFolderSettingsTicket(ticket)
            return null
        }
        val job = newTrackedJob(JobKind.FOLDER_CLEAR, rootGen = gen) {
            withFolderSettingsTurn(ticket) {
                val stillClear = synchronized(handleLock) {
                    !closed && rootGeneration == gen && folderRoot == null
                }
                // An obsolete clear job must never erase a subsequently selected folder's persisted configuration.
                if (!stillClear) return@withFolderSettingsTurn
                val ok = try { settings.clear() } catch (_: Throwable) { false }
                synchronized(handleLock) {
                    if (rootGeneration == gen && !closed && folderRoot == null) {
                        if (ok && !settings.blocked) {
                            folderBlockedNoNetwork = false
                            folderStatus = FolderStatus.NONE
                            folderIssue = null
                        } else {
                            folderBlockedNoNetwork = true
                            folderStatus = FolderStatus.BLOCKED
                            folderIssue = null
                        }
                        publishFolderStateLocked()
                    }
                }
            }
        }
        job.invokeOnCompletion { chainAbandonedFolderSettingsTicket(ticket) }
        job.start()
        return job
    }

    /** Deliberate rescan; concurrent scan requests for the same root coalesce into the active scan. */
    fun rescanMusicFolder(expectedGeneration: Long? = null): Job? {
        var gen = 0L
        var root: Path? = null
        synchronized(handleLock) {
            if (closed || _initState.value == DownloadsInitState.FAILED) return null
            if (expectedGeneration != null && rootGeneration != expectedGeneration) return null
            val current = folderRoot ?: return null
            if (folderBlockedNoNetwork || folderStatus == FolderStatus.BLOCKED) return null
            val active = folderScanJob
            if (active != null && active.isActive && folderScanRootGeneration == rootGeneration) return active
            gen = rootGeneration
            root = current
        }
        return launchPlainScan(gen, root ?: return null)
    }

    /**
     * Explicit hybrid consent for the configured folder (new folders always start disabled). Requested and effective
     * consent stay distinct: a grant becomes effective only after the serialized settings write actually commits it,
     * while a withdrawal fails closed immediately and supersedes any pending/in-flight grant by revision.
     */
    fun setFolderNetworkFallback(enabled: Boolean, expectedGeneration: Long? = null): Job? {
        val gen: Long
        val root: Path
        val rev: Long
        val ticket: FolderSettingsTicket
        synchronized(handleLock) {
            if (closed || _initState.value == DownloadsInitState.FAILED) return null
            if (expectedGeneration != null && rootGeneration != expectedGeneration) return null
            val current = folderRoot ?: return null
            if (folderBlockedNoNetwork || folderStatus == FolderStatus.BLOCKED) return null
            if (enabled && folderStatus == FolderStatus.UNAVAILABLE) return null
            // Coalesce redundant explicit On clicks at the ordered owner: re-granting an already requested/
            // effective consent must not advance the revision and invalidate an authorized in-flight download.
            if (enabled && (folderFallbackRequested || folderNetworkFallback)) return null
            root = current
            gen = rootGeneration
            rev = ++folderFallbackRevision
            folderFallbackRequested = enabled
            if (!enabled) folderNetworkFallback = false
            ticket = reserveFolderSettingsTicketLocked()
            if (!enabled && folderSettings != null) pendingRevocationJobs++
            publishFolderStateLocked()
        }
        val settings = folderSettings
        if (settings == null) {
            // No persistence owner: explicit consent for this in-memory session is the committed result.
            synchronized(handleLock) {
                val current = folderRoot
                if (!closed && rootGeneration == gen && folderFallbackRevision == rev &&
                    current != null && !folderBlockedNoNetwork && folderStatus != FolderStatus.BLOCKED &&
                    FolderPathPolicy.samePath(current, root)
                ) {
                    folderNetworkFallback = enabled
                    folderFallbackRequested = enabled
                    publishFolderStateLocked()
                }
            }
            chainAbandonedFolderSettingsTicket(ticket)
            return null
        }
        if (!enabled) {
            val job = newTrackedJob(JobKind.FOLDER_REVOCATION, rootGen = gen) {
                try {
                    // Establish durable fail-closed recovery BEFORE waiting behind slow grants or decrypting the
                    // persisted folder merely to bind the toggle; shutdown budget cannot erase accepted withdrawal.
                    try {
                        settings.recordAcceptedWithdrawal(root)
                    } catch (t: Throwable) {
                        xlog("downloads: early folder withdrawal recovery failed (${t::class.simpleName})")
                    }
                    withFolderSettingsTurn(ticket) {
                        val withdrew = try {
                            settings.withdrawNetworkConsent(root)
                        } catch (t: Throwable) {
                            xlog("downloads: folder fallback withdrawal failed (${t::class.simpleName})")
                            false
                        }
                        if (!withdrew) {
                            // Settings already failed closed in memory and queued/durably recorded revocation.
                        }
                        synchronized(handleLock) {
                            val current = folderRoot
                            val stillSameRoot = !closed && rootGeneration == gen && current != null &&
                                !folderBlockedNoNetwork && folderStatus != FolderStatus.BLOCKED &&
                                FolderPathPolicy.samePath(current, root)
                            if (stillSameRoot) {
                                folderNetworkFallback = false
                                if (folderFallbackRevision == rev) folderFallbackRequested = false
                                publishFolderStateLocked()
                            }
                        }
                    }
                } finally {
                    synchronized(handleLock) {
                        if (pendingRevocationJobs > 0) pendingRevocationJobs--
                    }
                }
            }
            job.invokeOnCompletion { chainAbandonedFolderSettingsTicket(ticket) }
            job.start()
            return job
        }
        val job = newTrackedJob(JobKind.FOLDER_FALLBACK, rootGen = gen) {
            withFolderSettingsTurn(ticket) {
                val stillTarget = synchronized(handleLock) {
                    val current = folderRoot
                    if (closed || rootGeneration != gen || current == null || folderBlockedNoNetwork ||
                        folderStatus == FolderStatus.BLOCKED || !FolderPathPolicy.samePath(current, root)
                    ) {
                        false
                    } else {
                        folderFallbackRevision == rev && folderFallbackRequested
                    }
                }
                if (!stillTarget) return@withFolderSettingsTurn
                val saved = try {
                    settings.save(
                        FolderConfig(root = root, allowNetwork = true),
                        stillDesired = {
                            // Last-moment gate inside the prefs write lock: if the user withdrew while this
                            // grant was blocked behind DPAPI/disk I/O, never let stale "1" reach disk.
                            synchronized(handleLock) {
                                val current = folderRoot
                                !closed && rootGeneration == gen && folderFallbackRevision == rev &&
                                    folderFallbackRequested && !folderBlockedNoNetwork &&
                                    folderStatus != FolderStatus.BLOCKED && current != null &&
                                    FolderPathPolicy.samePath(current, root)
                            }
                        },
                    )
                } catch (t: Throwable) {
                    xlog("downloads: folder fallback grant failed (${t::class.simpleName})")
                    false
                }
                var committed = false
                if (saved) {
                    val loaded = try {
                        settings.load()
                    } catch (_: Throwable) {
                        FolderConfig(root = null, allowNetwork = false, blocked = true)
                    }
                    val loadedRoot = loaded.root
                    committed = !loaded.blocked && !settings.blocked && loaded.allowNetwork &&
                        loadedRoot != null && FolderPathPolicy.samePath(loadedRoot, root)
                }
                synchronized(handleLock) {
                    val current = folderRoot
                    val stillSameRoot = !closed && rootGeneration == gen && current != null &&
                        !folderBlockedNoNetwork && folderStatus != FolderStatus.BLOCKED &&
                        FolderPathPolicy.samePath(current, root)
                    if (stillSameRoot && folderFallbackRevision == rev && folderFallbackRequested) {
                        folderNetworkFallback = committed
                        folderFallbackRequested = committed
                        publishFolderStateLocked()
                    }
                }
            }
        }
        job.invokeOnCompletion { chainAbandonedFolderSettingsTicket(ticket) }
        job.start()
        return job
    }

    /** Updates the active decoder mask (runtime revocation/restoration) and re-publishes unavailable rows. */
    fun refreshDecoderAvailability(mask: Int) {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        if (activeMask == mask) return
        activeMask = mask
        launchTracked(JobKind.MAINTENANCE) {
            if (!awaitReady()) return@launchTracked
            lock.withLock { if (!closed) publishLocked() }
        }
    }

    private fun collectPendingReplacesLocked(parts: MutableList<Path>) {
        if (pendingReplace.isEmpty()) return
        for (pr in pendingReplace.values) parts.add(pr.plan.part)
        pendingReplace.clear()
    }

    private fun reserveFolderSettingsTicketLocked(): FolderSettingsTicket {
        val ticket = FolderSettingsTicket(folderSettingsTail, CompletableDeferred())
        folderSettingsTail = ticket.completion
        return ticket
    }

    private fun chainAbandonedFolderSettingsTicket(ticket: FolderSettingsTicket) {
        if (ticket.completion.isCompleted) return
        if (ticket.prior.isCompleted) {
            ticket.completion.complete(Unit)
        } else {
            ticket.prior.invokeOnCompletion { ticket.completion.complete(Unit) }
        }
    }

    /** Runs [block] strictly in command submission order; releases the chain even on cancellation. */
    private suspend fun withFolderSettingsTurn(ticket: FolderSettingsTicket, block: suspend () -> Unit) {
        var turnStarted = false
        try {
            ticket.prior.await()
            turnStarted = true
            block()
        } finally {
            if (turnStarted) ticket.completion.complete(Unit)
            else chainAbandonedFolderSettingsTicket(ticket)
        }
    }

    private fun launchPlainScan(gen: Long, root: Path): Job? {
        val scanGen: Long
        val job: Job
        synchronized(handleLock) {
            if (closed || rootGeneration != gen || folderRoot == null || folderBlockedNoNetwork) return null
            val active = folderScanJob
            if (active != null && active.isActive && folderScanRootGeneration == gen) return active
            scanGen = ++folderScanGenerationCounter
            folderActiveScanGeneration = scanGen
            folderIndex = null
            folderIndexAtMono = 0L
            folderIndexRootGeneration = -1L
            folderStatus = FolderStatus.SCANNING
            folderIssue = null
            publishFolderStateLocked()
            job = newTrackedJob(JobKind.FOLDER_SCAN, rootGen = gen) { scanFolderBody(gen, root, scanGen) }
            folderScanJob = job
            folderScanRootGeneration = gen
        }
        job.start()
        return job
    }

    private fun restoreFolderOnInit() {
        if (closed) return
        val settings = folderSettings ?: return
        val cfg = try {
            settings.load()
        } catch (_: Throwable) {
            FolderConfig(root = null, allowNetwork = false, blocked = true)
        }
        if (closed) return
        if (synchronized(handleLock) { rootGeneration != 0L }) return
        if (cfg.blocked || settings.blocked) {
            synchronized(handleLock) {
                if (rootGeneration != 0L) return
                folderRoot = null
                folderBlockedNoNetwork = true
                folderNetworkFallback = false
                folderFallbackRequested = false
                folderDisplayName = null
                folderStatus = FolderStatus.BLOCKED
                folderIssue = null
                folderIndex = null
                folderIndexAtMono = 0L
                folderIndexRootGeneration = -1L
                publishFolderStateLocked()
            }
            return
        }
        val configuredRoot = cfg.root
        if (configuredRoot == null) {
            synchronized(handleLock) {
                if (rootGeneration != 0L) return
                folderRoot = null
                folderBlockedNoNetwork = false
                folderNetworkFallback = false
                folderFallbackRequested = false
                folderDisplayName = null
                folderStatus = FolderStatus.NONE
                folderIssue = null
                folderIndex = null
                folderIndexAtMono = 0L
                folderIndexRootGeneration = -1L
                publishFolderStateLocked()
            }
            return
        }
        val gen: Long
        synchronized(handleLock) {
            if (rootGeneration != 0L || closed) return
            folderRoot = configuredRoot
            folderBlockedNoNetwork = false
            folderNetworkFallback = cfg.allowNetwork
            folderFallbackRequested = cfg.allowNetwork
            folderDisplayName = sanitizeFolderDisplayName(configuredRoot)
            folderStatus = FolderStatus.SCANNING
            folderIssue = null
            folderIndex = null
            folderIndexAtMono = 0L
            folderIndexRootGeneration = -1L
            gen = rootGeneration
            publishFolderStateLocked()
        }
        launchPlainScan(gen, configuredRoot)
    }

    private suspend fun runSelectAndScanJob(
        gen: Long,
        requested: Path,
        scanGen: Long,
        ticket: FolderSettingsTicket,
        fallbackRev: Long,
    ) {
        val settings = folderSettings
        var effectiveRoot = requested
        var effectiveFallback = false
        var setupOk = false
        withFolderSettingsTurn(ticket) {
            if (settings == null) {
                setupOk = true
                return@withFolderSettingsTurn
            }
            val stillSelecting = synchronized(handleLock) {
                val current = folderRoot
                !closed && rootGeneration == gen && folderActiveScanGeneration == scanGen &&
                    current != null && FolderPathPolicy.samePath(current, requested)
            }
            // Reject obsolete selections before touching settings.
            if (!stillSelecting) return@withFolderSettingsTurn
            val desiredFallback = synchronized(handleLock) {
                if (closed || rootGeneration != gen || folderActiveScanGeneration != scanGen) null
                else folderNetworkFallback
            } ?: return@withFolderSettingsTurn
            val saved = try {
                settings.save(FolderConfig(root = requested, allowNetwork = desiredFallback))
            } catch (_: Throwable) {
                false
            }
            val loaded = try {
                settings.load()
            } catch (_: Throwable) {
                FolderConfig(root = null, allowNetwork = false, blocked = true)
            }
            val selectionObsolete = synchronized(handleLock) {
                closed || rootGeneration != gen || folderActiveScanGeneration != scanGen
            }
            if (selectionObsolete) return@withFolderSettingsTurn
            if (loaded.blocked || settings.blocked) {
                failFolderSetup(gen, scanGen, blocked = true, issue = null, rootOverride = null)
                return@withFolderSettingsTurn
            }
            val cfgRoot = loaded.root
            val cfgMatchesRequested = cfgRoot != null && FolderPathPolicy.samePath(cfgRoot, requested)
            if (saved) {
                if (!cfgMatchesRequested) {
                    failFolderSetup(gen, scanGen, blocked = false, issue = SaveIssue.INVALID, rootOverride = requested)
                    return@withFolderSettingsTurn
                }
                effectiveRoot = cfgRoot
                effectiveFallback = desiredFallback && loaded.allowNetwork
                setupOk = true
            } else if (settings.sessionOnly && cfgMatchesRequested) {
                // Protect/write failure permits session-only use; the chosen folder stays active for this process.
                // Hybrid consent is never enabled from an uncommitted (session-only) write.
                effectiveRoot = cfgRoot
                effectiveFallback = false
                setupOk = true
            } else if (cfgMatchesRequested) {
                effectiveRoot = cfgRoot
                effectiveFallback = false
                setupOk = true
            } else {
                // A failed replacement must never reactivate a previous session-only folder under the new generation.
                failFolderSetup(gen, scanGen, blocked = false, issue = SaveIssue.INVALID, rootOverride = requested)
                return@withFolderSettingsTurn
            }
        }
        if (!setupOk) return
        synchronized(handleLock) {
            if (closed || rootGeneration != gen || folderActiveScanGeneration != scanGen) return
            folderRoot = effectiveRoot
            folderBlockedNoNetwork = false
            // A consent command submitted after this selection owns the consent fields; never clobber it here.
            if (folderFallbackRevision == fallbackRev) {
                folderNetworkFallback = effectiveFallback
                folderFallbackRequested = effectiveFallback
            }
            folderDisplayName = sanitizeFolderDisplayName(effectiveRoot)
            folderStatus = FolderStatus.SCANNING
            folderIssue = null
            publishFolderStateLocked()
        }
        scanFolderBody(gen, effectiveRoot, scanGen)
    }

    private fun failFolderSetup(gen: Long, scanGen: Long, blocked: Boolean, issue: SaveIssue?, rootOverride: Path?) {
        synchronized(handleLock) {
            if (closed || rootGeneration != gen || folderActiveScanGeneration != scanGen) return
            if (blocked) {
                folderRoot = null
                folderBlockedNoNetwork = true
                folderDisplayName = null
                folderStatus = FolderStatus.BLOCKED
                folderIssue = null
            } else {
                if (rootOverride != null) {
                    folderRoot = rootOverride
                    folderDisplayName = sanitizeFolderDisplayName(rootOverride)
                }
                folderStatus = FolderStatus.UNAVAILABLE
                folderIssue = issue ?: SaveIssue.INVALID
            }
            folderNetworkFallback = false
            folderFallbackRequested = false
            folderFallbackRevision++
            folderIndex = null
            folderIndexAtMono = 0L
            folderIndexRootGeneration = -1L
            publishFolderStateLocked()
        }
    }

    private suspend fun scanFolderBody(gen: Long, root: Path, scanGen: Long) {
        val outcome: FolderScanOutcome = try {
            FolderScanOutcome.Success(scanner.indexFolder(root, scanGen))
        } catch (e: CancellationException) {
            throw e
        } catch (e: FolderException) {
            FolderScanOutcome.Failure(e.issue)
        } catch (_: Throwable) {
            FolderScanOutcome.Failure(SaveIssue.IO)
        }
        synchronized(handleLock) {
            if (closed || rootGeneration != gen || folderActiveScanGeneration != scanGen) return
            val configured = folderRoot ?: return
            if (!FolderPathPolicy.samePath(configured, root)) return
            when (outcome) {
                is FolderScanOutcome.Success -> {
                    val index = outcome.index
                    folderIndex = index
                    folderIndexAtMono = monoNowMs()
                    folderIndexRootGeneration = gen
                    folderStatus = if (index.complete) FolderStatus.READY else FolderStatus.PARTIAL
                    folderIssue = null
                }
                is FolderScanOutcome.Failure -> {
                    folderIndex = null
                    folderIndexAtMono = 0L
                    folderIndexRootGeneration = -1L
                    folderStatus = FolderStatus.UNAVAILABLE
                    folderIssue = outcome.issue
                }
            }
            publishFolderStateLocked()
        }
    }

    private fun snapshotFolderPolicyLocked(): FolderPolicySnapshot = FolderPolicySnapshot(
        rootGen = rootGeneration,
        blockedNoNetwork = folderBlockedNoNetwork,
        root = folderRoot,
        networkFallback = folderNetworkFallback,
        fallbackRevision = folderFallbackRevision,
        status = folderStatus,
        issue = folderIssue,
        index = folderIndex,
        indexRootGen = folderIndexRootGeneration,
        indexAtMono = folderIndexAtMono,
    )

    private fun buildFolderStateLocked(): FolderState = buildFolderState(
        name = folderDisplayName,
        status = folderStatus,
        networkFallback = folderNetworkFallback,
        issue = folderIssue,
        networkFallbackRequested = folderFallbackRequested,
    )

    private fun publishFolderStateLocked() {
        val folder = buildFolderStateLocked()
        val generation = rootGeneration
        state.value = state.value.copy(folder = folder)
        _folderPublication.value = FolderPublication(folder, generation)
    }

    private fun setFolderIssue(rootGen: Long, issue: SaveIssue) {
        synchronized(handleLock) {
            if (closed || rootGeneration != rootGen) return
            folderIssue = issue
            publishFolderStateLocked()
        }
    }

    private fun requestScanForSave(gen: Long, root: Path): Job? {
        synchronized(handleLock) {
            if (closed || rootGeneration != gen || folderRoot == null || folderBlockedNoNetwork) return null
            val existing = folderScanJob
            if (existing != null && existing.isActive && folderScanRootGeneration == gen) return existing
        }
        return launchPlainScan(gen, root)
    }

    private suspend fun ensureFolderIndex(genAtStart: Long): FolderIndexLookup {
        var job: Job? = null
        var startRoot: Path? = null
        synchronized(handleLock) {
            if (closed || rootGeneration != genAtStart) return FolderIndexLookup.Stale
            if (folderBlockedNoNetwork) return FolderIndexLookup.Blocked
            val root = folderRoot ?: return FolderIndexLookup.NoFolder
            val active = folderScanJob
            if (active != null && active.isActive && folderScanRootGeneration == genAtStart) {
                job = active
            } else {
                val idx = folderIndex
                val fresh = idx != null && folderIndexRootGeneration == genAtStart &&
                    monoNowMs() - folderIndexAtMono <= FOLDER_INDEX_FRESHNESS_MS
                if (!fresh) startRoot = root
            }
        }
        val rootToScan = startRoot
        if (rootToScan != null) {
            job = requestScanForSave(genAtStart, rootToScan)
        }
        val pending = job
        if (pending != null) {
            pending.join()
        }
        var indexCandidate: Pair<FolderIndex, Path>? = null
        synchronized(handleLock) {
            if (closed) return FolderIndexLookup.Stale
            if (rootGeneration != genAtStart) return FolderIndexLookup.Stale
            if (folderBlockedNoNetwork) return FolderIndexLookup.Blocked
            val root = folderRoot ?: return FolderIndexLookup.NoFolder
            val idx = folderIndex
            if (idx != null && folderIndexRootGeneration == genAtStart) {
                indexCandidate = idx to root
            } else {
                return FolderIndexLookup.Unavailable(folderIssue ?: SaveIssue.INVALID, folderStatus)
            }
        }
        val candidate = indexCandidate ?: return FolderIndexLookup.Unavailable(SaveIssue.INVALID, FolderStatus.UNAVAILABLE)
        // A fresh cached index may outlive an unplugged/denied root; revalidate enumeration permission and identity.
        if (!scanner.validateRootAvailability(candidate.second, candidate.first.generation)) {
            markFolderUnavailable(genAtStart, SaveIssue.IO)
            return FolderIndexLookup.Unavailable(SaveIssue.IO, FolderStatus.UNAVAILABLE)
        }
        synchronized(handleLock) {
            if (closed) return FolderIndexLookup.Stale
            if (rootGeneration != genAtStart) return FolderIndexLookup.Stale
            if (folderBlockedNoNetwork) return FolderIndexLookup.Blocked
            val root = folderRoot ?: return FolderIndexLookup.NoFolder
            val idx = folderIndex
            if (idx === candidate.first && folderIndexRootGeneration == genAtStart) {
                return FolderIndexLookup.Index(idx, root, folderNetworkFallback, folderFallbackRevision)
            }
            return FolderIndexLookup.Unavailable(folderIssue ?: SaveIssue.INVALID, folderStatus)
        }
    }

    private fun markFolderUnavailable(rootGen: Long, issue: SaveIssue) {
        synchronized(handleLock) {
            if (closed || rootGeneration != rootGen) return
            folderStatus = FolderStatus.UNAVAILABLE
            folderIssue = issue
            folderIndex = null
            folderIndexAtMono = 0L
            folderIndexRootGeneration = -1L
            publishFolderStateLocked()
        }
    }

    private suspend fun revalidateFolderForFallback(rootGen: Long, root: Path, indexGeneration: Long): Boolean {
        val available = scanner.validateRootAvailability(root, indexGeneration)
        if (!available) markFolderUnavailable(rootGen, SaveIssue.IO)
        return available
    }

    private fun networkAuthorized(auth: FolderNetworkAuthorization): Boolean = synchronized(handleLock) {
        if (closed || rootGeneration != auth.rootGen || folderBlockedNoNetwork) return false
        val currentRoot = folderRoot
        if (auth.root == null) {
            currentRoot == null
        } else {
            val expectedIndexGeneration = auth.indexGeneration ?: return false
            val idx = folderIndex
            currentRoot != null &&
                FolderPathPolicy.samePath(currentRoot, auth.root) &&
                folderNetworkFallback &&
                folderFallbackRequested &&
                folderFallbackRevision == auth.fallbackRevision &&
                folderStatus == FolderStatus.READY &&
                folderIndexRootGeneration == auth.rootGen &&
                idx != null &&
                idx.complete &&
                idx.generation == expectedIndexGeneration &&
                FolderPathPolicy.samePath(idx.root, auth.root)
        }
    }

    /** Revalidates root access and current consent/index state before a representation retry. */
    private suspend fun revalidateNetworkAuthorization(auth: FolderNetworkAuthorization): Boolean {
        if (!networkAuthorized(auth)) return false
        val root = auth.root ?: return true
        val indexGeneration = auth.indexGeneration ?: return false
        if (!revalidateFolderForFallback(auth.rootGen, root, indexGeneration)) return false
        return networkAuthorized(auth)
    }

    // ---- initialization / recovery --------------------------------------------------------------------------

    private fun initializeLocked() {
        // Verify ancestors component-by-component and create missing components while Windows verified
        // ancestors are held open; never query the complete downloads path before that verification.
        if (!cache.ensureRootDirectory()) {
            throw IOException("downloads root is not a trusted private directory")
        }

        // Inspect the raw index before deleting or moving anything: a future/unsupported or unreadable valid index
        // must leave the tree untouched (FAILED), while malformed JSON is quarantined with a persistent marker.
        var loaded: DesktopDownloadIndex? = null
        var malformedQuarantined = false
        when (cache.inspectPathState(indexFile)) {
            CachePathState.MISSING -> Unit
            CachePathState.INDETERMINATE -> throw IOException("downloads index presence is indeterminate")
            CachePathState.PRESENT -> {
                val raw = try {
                    val bytes = cache.readOwnedFile(indexFile, MAX_INDEX_READ_BYTES)
                        ?: throw IOException("downloads index is not a safe regular file")
                    String(bytes, Charsets.UTF_8)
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
        }
        db = loaded ?: DesktopDownloadIndex()

        var changed = false
        if (db.budgetConfigured) {
            val clamped = clampSmartBytes(db.maxBytes)
            if (clamped != db.maxBytes) {
                db.maxBytes = clamped
                changed = true
            }
        }

        // Recovery marker is persistent across starts; only confirmed absence permits transactional cleanup and
        // orphan sweeping. An indeterminate marker lookup aborts initialization before touching the tree.
        val recoveryMarkerState = if (malformedQuarantined) {
            CachePathState.PRESENT
        } else {
            cache.inspectPathState(recoveryMarker)
        }
        if (recoveryMarkerState == CachePathState.INDETERMINATE) {
            throw IOException("downloads recovery marker presence is indeterminate")
        }
        val recoveryMarkerPresent = recoveryMarkerState == CachePathState.PRESENT

        // Stale in-flight parts and half-written index temp files are never useful after a crash/restart.
        cleanupTemporaryFilesLocked()

        // Enumerate transaction names before filtering by accessibility: an inaccessible sole rollback/remove
        // backup must preserve its index row rather than letting startup drop the row and later sweep the backup.
        val preservedTransactionKeys = if (recoveryMarkerPresent) {
            transactionBackupKeysOrThrow()
        } else {
            restoreAndCleanTransactionFilesLocked()
        }

        // Drop entries whose file is confirmed missing, invalid, or unsafe; preserve indexed media when
        // verification fails transiently (sharing violation, denied access, reader-channel acquisition failure)
        // or when a transaction backup for the row is still pending recovery.
        val badIds = db.saved.mapNotNull { (id, item) ->
            val key = keyFor(id)
            if (key in preservedTransactionKeys) {
                xlog("downloads: preserving saved row with pending transaction backup")
                return@mapNotNull null
            }
            val path = fileFor(id)
            if (item.bytes <= 0L) return@mapNotNull id
            when (cache.inspectRegularFile(path, item.bytes)) {
                CacheFileState.OK -> null
                CacheFileState.INDETERMINATE -> {
                    xlog("downloads: preserving saved file after transient cache verification failure")
                    null
                }
                CacheFileState.MISSING, CacheFileState.INVALID, CacheFileState.UNSAFE -> id
            }
        }
        for (id in badIds) {
            db.saved.remove(id)
            cache.safeDeleteFile(fileFor(id))
            changed = true
        }

        // Orphan audio files (not referenced by the index) are removed only on a healthy tree without a recovery
        // marker. A malformed-index quarantine isolates every media file for recovery across restarts.
        if (!recoveryMarkerPresent) {
            val known = db.saved.keys.mapTo(HashSet()) { keyFor(it) }
            listFiles().filter { it.fileName.toString().endsWith(AUDIO_SUFFIX) }.forEach { file ->
                val key = file.fileName.toString().removeSuffix(AUDIO_SUFFIX)
                if (key !in known) {
                    if (cache.safeDeleteFile(file)) changed = true
                }
            }
        }

        // Prune expired plays on every startup with the strict rolling 30-day boundary.
        val now = nowMs()
        val cutoff = now - MONTH_MS
        val playIds = db.plays.keys.toList()
        for (id in playIds) {
            val entry = db.plays[id] ?: continue
            val fresh = entry.times.filter { it > cutoff }
            if (fresh.isEmpty()) {
                db.plays.remove(id)
                changed = true
            } else if (fresh.size != entry.times.size) {
                db.plays[id] = entry.copy(times = fresh)
                changed = true
            }
        }

        // Smart retention while smart mode is on: expire auto-saved tracks that fell below the keep threshold.
        if (db.smart) {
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
            pendingDeleteReservations.clear()
            pendingReplace.clear()
            ownedParts.clear()
            for (id in db.saved.keys) fileGeneration[id] = ++generationCounter
        }
        if (changed) saveIndexLocked()
        publishLocked()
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
                format = legacyWebmFormat(),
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
        when (cache.inspectPathState(recoveryMarker)) {
            CachePathState.INDETERMINATE -> throw IOException("downloads recovery marker presence is indeterminate")
            CachePathState.PRESENT -> if (cache.safeFileIdentity(recoveryMarker) == null) {
                throw IOException("downloads recovery marker is not a safe private file")
            }
            CachePathState.MISSING -> Unit
        }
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
        if (cache.safeFileIdentity(indexFile) == null) return
        val stamp = nowMs()
        var target = indexFile.resolveSibling("$INDEX_FILE_NAME.corrupt-$stamp")
        var n = 1
        while (true) {
            when (cache.inspectPathState(target)) {
                CachePathState.MISSING -> break
                CachePathState.PRESENT -> target = indexFile.resolveSibling("$INDEX_FILE_NAME.corrupt-$stamp-${n++}")
                CachePathState.INDETERMINATE -> throw IOException("downloads quarantine target presence is indeterminate")
            }
        }
        if (!cache.safeMoveReplacing(indexFile, target)) {
            xlog("downloads: could not quarantine corrupt index safely")
        }
    }

    /** Safe regular children under the bound private root; links/junctions are never followed or listed here. */
    private fun listFiles(): List<Path> =
        cache.listChildPaths().filter { cache.isSafeRegularFile(it) }

    private fun cleanupTemporaryFilesLocked() {
        listFiles().filter { file ->
            val name = file.fileName.toString()
            name.endsWith(PART_SUFFIX) || (name.startsWith("$INDEX_FILE_NAME.") && name.endsWith(".tmp"))
        }.forEach { part ->
            if (!cache.safeDeleteFile(part)) {
                xlog("downloads: cannot remove stale temp file safely (${part.fileName})")
            }
        }
    }

    /** Enumerates transaction backup keys before any accessibility filter. */
    private fun transactionBackupKeysOrThrow(): Set<String> {
        val children = cache.listChildPathsOrNull()
            ?: throw IOException("downloads directory listing is indeterminate")
        val keys = HashSet<String>()
        for (file in children) {
            val name = file.fileName.toString()
            if (!name.endsWith(ROLLBACK_SUFFIX) && !name.endsWith(REMOVE_SUFFIX)) continue
            val key = name.substringBefore('.')
            if (key.length == 64) keys.add(key)
        }
        return keys
    }

    /** Restore a crashed remove/replace backup or drop its committed leftover (healthy index only). */
    private fun restoreAndCleanTransactionFilesLocked(): Set<String> {
        val savedByKey = db.saved.keys.associateBy { keyFor(it) }
        val children = cache.listChildPathsOrNull()
            ?: throw IOException("downloads directory listing is indeterminate")
        val protectedKeys = HashSet<String>()
        for (file in children) {
            val name = file.fileName.toString()
            if (!name.endsWith(ROLLBACK_SUFFIX) && !name.endsWith(REMOVE_SUFFIX)) continue
            val key = name.substringBefore('.')
            if (key.length != 64) {
                cache.safeDeleteFile(file)
                continue
            }
            val id = savedByKey[key]
            val dest = directory.resolve("$key$AUDIO_SUFFIX")
            if (id != null) {
                val row = db.saved[id]
                if (row != null) {
                    when (cache.inspectRegularFile(dest, row.bytes)) {
                        CacheFileState.OK -> Unit // healthy destination: drop the transaction file
                        CacheFileState.INDETERMINATE -> {
                            protectedKeys.add(key)
                            continue // leave both untouched until access recovers
                        }
                        CacheFileState.MISSING, CacheFileState.INVALID, CacheFileState.UNSAFE -> {
                            if (!cache.safeMoveReplacing(file, dest)) {
                                xlog("downloads: could not restore transaction file safely")
                                protectedKeys.add(key)
                            }
                            continue
                        }
                    }
                }
            }
            cache.safeDeleteFile(file)
        }
        return protectedKeys
    }

    // ---- storage helpers ------------------------------------------------------------------------------------

    private fun keyFor(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun fileFor(id: String): Path = directory.resolve("${keyFor(id)}$AUDIO_SUFFIX")

    private fun effectiveBudgetLocked(): Long = effectiveSmartTarget(db.maxBytes, db.budgetConfigured)

    private fun rowFingerprint(row: Download): String =
        "${row.bytes}|${row.source}|${row.format?.codec}|${row.format?.container}|" +
            "${row.format?.profile}|${row.format?.itag}|${row.format?.kbps}|${row.format?.sampleRateHz}"

    private fun publishLocked(progress: String? = null) {
        val avail = freeSpace(directory).coerceAtLeast(0L)
        val savedList = db.saved.values.toList()
        val manualList = savedList.filter { it.manual }
        val smartList = savedList.filter { !it.manual }
        val unavailable = savedList.asSequence()
            .filter { isFormatUnavailable(it.format, activeMask) }
            .map { it.song.videoId }
            .toSet()
        val maxBytes = effectiveBudgetLocked()
        val smartBytes = smartList.sumOf { it.bytes }
        val manualBytes = manualList.sumOf { it.bytes }
        val manualCount = manualList.size
        val smart = db.smart
        val groups = db.groups.toMap()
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
                if (row == null || rowFingerprint(row) != entry.value.fingerprint ||
                    fileGeneration[entry.key] != entry.value.generation
                ) {
                    it.remove()
                }
            }
            val folderState = synchronized(handleLock) {
                val built = buildFolderStateLocked()
                _folderPublication.value = FolderPublication(built, rootGeneration)
                built
            }
            state.value = DownloadState(
                smart = smart,
                saved = savedList,
                groups = groups,
                progress = progress,
                maxBytes = maxBytes,
                availableBytes = avail,
                smartBytes = smartBytes,
                manualBytes = manualBytes,
                manualCount = manualCount,
                folder = folderState,
                unavailableIds = unavailable,
            )
        }
    }

    /** Atomic durable index write; throws on failure so callers do not publish unpersisted bookkeeping. */
    private fun saveIndexLocked() {
        beforeIndexPersist?.invoke()
        writeIndexFile(db)
    }

    private fun writeIndexFile(index: DesktopDownloadIndex) {
        val bytes = json.encodeToString(index).toByteArray(Charsets.UTF_8)
        writeRawFileAtomic(indexFile, bytes)
    }

    private fun writeRawFileAtomic(target: Path, bytes: ByteArray) {
        var tmp: Path? = null
        try {
            if (!cache.rootStillBound()) throw IOException("downloads root is not current")
            tmp = Files.createTempFile(directory, "${target.fileName}.", ".tmp")
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                ch.force(true)
            }
            if (!cache.safeMoveReplacing(tmp, target)) throw IOException("could not atomically publish $target")
            tmp = null
        } finally {
            if (tmp != null) cache.safeDeleteFile(tmp)
        }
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

    private fun deleteFileRaw(path: Path): Boolean {
        val ok = cache.safeDeleteFile(path)
        if (!ok) xlog("downloads: file delete refused (unsafe or failed)")
        return ok
    }

    private fun deleteFileImmediately(id: String): Boolean = deleteFileRaw(fileFor(id))

    private fun ownPart(path: Path) {
        synchronized(handleLock) { ownedParts.add(path) }
    }

    private fun disownPart(path: Path) {
        synchronized(handleLock) { ownedParts.remove(path) }
    }

    private fun deleteOwnedPart(path: Path) {
        disownPart(path)
        cache.safeDeleteFile(path)
    }

    /** The scanner creates the destination with CREATE_NEW, so reserve a unique name without keeping the file. */
    private fun reserveUniquePartPath(id: String): Path {
        if (!cache.rootStillBound()) throw IOException("downloads root is not current")
        var last: Throwable? = null
        for (attempt in 0 until 8) {
            try {
                val candidate = Files.createTempFile(directory, "${keyFor(id)}.", PART_SUFFIX)
                if (!cache.safeDeleteFile(candidate)) throw IOException("could not reserve part path safely")
                return candidate
            } catch (t: Throwable) {
                last = t
            }
        }
        throw last ?: IOException("could not reserve part path")
    }

    private fun idMutexFor(id: String): Mutex = synchronized(handleLock) {
        idMutexes.getOrPut(id) { Mutex() }
    }

    // ---- handles / deferred deletion / deferred replacement -------------------------------------------------

    private fun reservePendingDelete(id: String, pending: PendingDelete): Boolean = synchronized(handleLock) {
        if (pendingDelete[id] !== pending) return false
        if (pendingDeleteReservations.containsKey(id)) return false
        pendingDeleteReservations[id] = pending
        true
    }

    private fun releasePendingDeleteReservation(id: String, pending: PendingDelete, deleteIfIdle: Boolean) {
        var pendingToDelete: PendingDelete? = null
        synchronized(handleLock) {
            if (pendingDeleteReservations[id] === pending) pendingDeleteReservations.remove(id)
            if (deleteIfIdle &&
                !pendingDeleteReservations.containsKey(id) &&
                pendingDelete[id] === pending &&
                (activeHandles[id] ?: 0) == 0 &&
                !removingIds.contains(id) &&
                pending.generation == fileGeneration[id]
            ) {
                pendingToDelete = pending
            }
        }
        val target = pendingToDelete
        if (target == null) return
        attemptPendingDelete(id, target)
    }

    private fun releaseHandle(id: String) {
        var finalizePr: PendingReplace? = null
        var finalizeId: String? = null
        var retryDelete: PendingDelete? = null
        var deleteFailedToast = false
        synchronized(handleLock) {
            val left = (activeHandles[id] ?: 1) - 1
            if (left > 0) {
                activeHandles[id] = left
                return
            }
            activeHandles.remove(id)
            val pd = pendingDelete[id]
            val pr = pendingReplace[id]
            if (pd != null) {
                if (pendingDeleteReservations.containsKey(id)) {
                    // An in-progress resurrection owns deletion eligibility for this pending generation.
                } else if (pd.generation == fileGeneration[id]) {
                    val ok = deleteFileRaw(fileFor(id))
                    if (ok) {
                        pendingDelete.remove(id)
                        fileGeneration.remove(id)
                        validatedRows.remove(id)
                        if (pr != null) {
                            finalizePr = pr
                            finalizeId = id
                        }
                    } else {
                        pd.attempts++
                        retryDelete = pd
                        deleteFailedToast = true
                    }
                }
            } else if (pr != null) {
                finalizePr = pr
                finalizeId = id
            }
        }
        if (deleteFailedToast) reportIo()
        retryDelete?.let { schedulePendingDeleteRetry(id, it) }
        if (finalizePr != null && finalizeId != null) scheduleFinalizeReplacement(finalizeId!!, finalizePr!!)
    }

    private fun schedulePendingDeleteRetry(id: String, record: PendingDelete) {
        if (closed) return
        val attempt: Int
        synchronized(handleLock) {
            if (closed || pendingDelete[id] !== record) return
            attempt = record.attempts
        }
        if (attempt > MAX_DELETE_RETRIES) {
            xlog("downloads: deferred delete gave up after $attempt attempts")
            return
        }
        val delayMs = deleteRetryDelayMs(attempt)
        ioScope.launch {
            try {
                delay(delayMs)
            } catch (_: CancellationException) {
                return@launch
            }
            attemptPendingDelete(id, record)
        }
    }

    private fun deleteRetryDelayMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 5)
        return DELETE_RETRY_BASE_MS shl shift
    }

    private fun attemptPendingDelete(id: String, expected: PendingDelete) {
        var finalizePr: PendingReplace? = null
        var scheduleAgain: PendingDelete? = null
        var toastIo = false
        synchronized(handleLock) {
            if (closed) return
            val current = pendingDelete[id]
            if (current !== expected) return
            if (pendingDeleteReservations.containsKey(id)) return
            if ((activeHandles[id] ?: 0) > 0) return
            if (current.generation != fileGeneration[id]) return
            if (removingIds.contains(id)) return
            val ok = deleteFileRaw(fileFor(id))
            if (ok) {
                pendingDelete.remove(id)
                fileGeneration.remove(id)
                validatedRows.remove(id)
                val pr = pendingReplace[id]
                if (pr != null) finalizePr = pr
            } else {
                current.attempts++
                scheduleAgain = current
            }
        }
        if (toastIo) reportIo()
        scheduleAgain?.let { schedulePendingDeleteRetry(id, it) }
        if (finalizePr != null) scheduleFinalizeReplacement(id, finalizePr!!)
    }

    private fun retryPendingDeletesNow() {
        val deleteIds: List<Pair<String, PendingDelete>>
        val trash: List<PendingTrash>
        synchronized(handleLock) {
            if (closed) return
            deleteIds = pendingDelete.entries.map { it.key to it.value }
            trash = pendingTrash.toList()
        }
        for ((id, record) in deleteIds) {
            val eligible = synchronized(handleLock) {
                pendingDelete[id] === record && !pendingDeleteReservations.containsKey(id) &&
                    (activeHandles[id] ?: 0) == 0 && record.generation == fileGeneration[id]
            }
            if (eligible) attemptPendingDelete(id, record)
        }
        retryPendingTrashNow(trash)
    }

    private fun registerPendingTrash(path: Path) {
        val record = synchronized(handleLock) {
            val existing = pendingTrash.firstOrNull { it.path == path }
            if (existing != null) existing else PendingTrash(path).also { pendingTrash.add(it) }
        }
        schedulePendingTrashRetry(record)
    }

    private fun schedulePendingTrashRetry(record: PendingTrash) {
        if (closed) return
        val attempt = synchronized(handleLock) {
            if (closed || pendingTrash.none { it === record }) return
            record.attempts
        }
        if (attempt > MAX_DELETE_RETRIES) {
            xlog("downloads: trash cleanup gave up after $attempt attempts")
            return
        }
        val delayMs = deleteRetryDelayMs(attempt.coerceAtLeast(1))
        ioScope.launch {
            try {
                delay(delayMs)
            } catch (_: CancellationException) {
                return@launch
            }
            attemptPendingTrash(record)
        }
    }

    private fun attemptPendingTrash(record: PendingTrash) {
        if (closed) return
        synchronized(handleLock) {
            if (pendingTrash.none { it === record }) return
        }
        if (deleteFileRaw(record.path)) {
            synchronized(handleLock) {
                pendingTrash.removeAll { it === record }
                ownedParts.remove(record.path)
            }
        } else {
            synchronized(handleLock) { record.attempts++ }
            schedulePendingTrashRetry(record)
        }
    }

    private fun retryPendingTrashNow(list: List<PendingTrash>) {
        for (record in list) {
            if (synchronized(handleLock) { pendingTrash.none { it === record } }) continue
            if (deleteFileRaw(record.path)) {
                synchronized(handleLock) {
                    pendingTrash.removeAll { it === record }
                    ownedParts.remove(record.path)
                }
            } else {
                synchronized(handleLock) { record.attempts++ }
                schedulePendingTrashRetry(record)
            }
        }
    }

    private fun scheduleFinalizeReplacement(id: String, pr: PendingReplace) {
        if (closed) {
            deleteOwnedPart(pr.plan.part)
            synchronized(handleLock) { if (pendingReplace[id] === pr) pendingReplace.remove(id) }
            return
        }
        val smart = !pr.plan.manual
        launchTracked(
            JobKind.FINALIZE_REPLACE,
            id = id,
            rootGen = pr.plan.rootGen,
            smart = smart,
            smartGen = pr.plan.smartGen,
        ) {
            if (!awaitReady()) return@launchTracked
            finalizeReplacement(id, pr)
        }
    }

    private suspend fun finalizeReplacement(id: String, pr: PendingReplace) {
        val idMutex = idMutexFor(id)
        idMutex.withLock {
            if (closed) {
                cleanupPendingReplace(id, pr)
                return@withLock
            }
            val stillPending = synchronized(handleLock) {
                pendingReplace[id] === pr && (activeHandles[id] ?: 0) == 0 && !pendingDelete.containsKey(id)
            }
            if (!stillPending) {
                cleanupPendingReplace(id, pr)
                return@withLock
            }
            // Revalidate the staged part outside all mutation/handle locks before moving it.
            val plan = pr.plan
            val partOk = validateStagedPartBeforeMove(plan, requireProbe = true)
            if (!partOk) {
                cleanupPendingReplace(id, pr)
                setFolderIssue(plan.rootGen, SaveIssue.INVALID)
                return@withLock
            }
            val outcome = commitStaged(plan, fromPending = true, existingPr = pr)
            if (outcome is TrackOutcome.Failed) {
                cleanupPendingReplace(id, pr)
            }
        }
    }

    private fun cleanupPendingReplace(id: String, pr: PendingReplace) {
        synchronized(handleLock) {
            if (pendingReplace[id] === pr) pendingReplace.remove(id)
        }
        deleteOwnedPart(pr.plan.part)
    }

    private fun validateStagedPartBeforeMove(plan: StagedPlan, requireProbe: Boolean): Boolean {
        val part = plan.part
        val lease = cache.pinVerified(part, plan.bytes) ?: return false
        return try {
            val size = lease.identity.size
            if (size <= 0L || size != plan.bytes || size > perTrackMaxBytes) return false
            if (!requireProbe) return true
            val check = validateLease(lease, size, plan.format.takeIf { plan.source == "network" }, activeMask)
            when (check) {
                is CachedInspectResult.Valid -> formatEvidenceMatches(check, plan)
                is CachedInspectResult.Failed -> false
            }
        } finally {
            lease.close()
        }
    }

    private fun formatEvidenceMatches(check: CachedInspectResult.Valid, plan: StagedPlan): Boolean {
        val evidence = check.evidence
        if (plan.source == "network") {
            if (evidence == null) return true
            if (plan.expectedKind == 0) return true
            return evidence.kind == plan.expectedKind &&
                evidence.rate == plan.expectedRate &&
                evidence.frames48 == plan.expectedFrames48
        }
        if (useLegacyWebmValidation || check.legacy) {
            return check.format == plan.format || cachedKindForFormat(check.format) == cachedKindForFormat(plan.format)
        }
        if (evidence == null) return false
        if (evidence.kind <= 0 || (evidence.kind and (evidence.kind - 1)) != 0) return false
        if (cachedFormatForKind(evidence.kind) == null) return false
        if ((activeMask and evidence.kind) == 0) return false
        if (evidence.rate <= 0 || evidence.channels !in 1..2 || evidence.frames48 <= 0L) return false
        if (cachedKindForFormat(plan.format) != evidence.kind) return false
        if (plan.expectedKind != 0 &&
            (evidence.kind != plan.expectedKind || evidence.rate != plan.expectedRate || evidence.frames48 != plan.expectedFrames48)
        ) {
            return false
        }
        return true
    }

    // ---- validation -----------------------------------------------------------------------------------------

    /**
     * Validates one private file while its handle/stamp lease is pinned (Windows handles deny write/delete and
     * keep the ancestor chain stable through probe and reader acquisition). Structural legacy validation uses
     * bytes read through the same lease and only the confirmed missing-symbol path inside probeCachedAudio.
     */
    private fun validateLease(
        lease: CacheFileLease,
        bytes: Long,
        expected: AudioFormat?,
        mask: Int,
    ): CachedInspectResult {
        if (lease.identity.size != bytes) return CachedInspectResult.Failed(CachedFormatFailure.INVALID)
        val result: CachedInspectResult = if (useLegacyWebmValidation) {
            val headerLen = minOf(bytes, HEADER_SCAN_BYTES.toLong()).toInt()
            val header = lease.readBytes(0, headerLen)
                ?: return CachedInspectResult.Failed(CachedFormatFailure.IO)
            inspectLegacyWebmHeader(header, expected ?: legacyWebmFormat(), mask)
        } else {
            val root = cache.canonicalRootPath()
            val managed = cache.canonicalManagedPath(lease.path) ?: lease.path
            val probe: (Path, Long) -> CachedAudioProbe = cachedProbe?.let { custom ->
                { file, length -> custom(canonicalProbePath(file, root), length) }
            } ?: { file, length ->
                probeCachedAudio(managed, length, root)
            }
            inspectCachedDetailed(managed, bytes, expected, mask, probe)
        }
        if (!lease.stillCurrent()) return CachedInspectResult.Failed(CachedFormatFailure.INVALID)
        if (result is CachedInspectResult.Failed && result.reason == CachedFormatFailure.RUNTIME_MISSING) {
            val fmt = expected ?: legacyWebmFormat()
            val kind = formatRequiredKind(fmt)
            if (kind != null && (mask and kind) != 0) {
                runCatching { onDecoderRuntimeFailure?.invoke(fmt) }
            }
        }
        return result
    }

    private fun pinIdentityResult(path: Path): PinnedIdentity =
        when (val pin = cache.pinVerifiedResult(path, null)) {
            is CachePinResult.Pinned -> try {
                PinnedIdentity.Present(pin.lease.identity)
            } finally {
                pin.lease.close()
            }
            CachePinResult.Missing -> PinnedIdentity.Missing
            CachePinResult.Invalid -> PinnedIdentity.Invalid
            CachePinResult.Unsafe -> PinnedIdentity.Unsafe
            CachePinResult.Indeterminate -> PinnedIdentity.Indeterminate
        }

    private fun validatePinned(
        path: Path,
        bytes: Long,
        expected: AudioFormat?,
        mask: Int,
    ): PinnedInspection =
        when (val pin = cache.pinVerifiedResult(path, bytes)) {
            is CachePinResult.Pinned -> try {
                PinnedInspection.Inspected(validateLease(pin.lease, bytes, expected, mask), pin.lease.identity)
            } finally {
                pin.lease.close()
            }
            CachePinResult.Missing -> PinnedInspection.Missing
            CachePinResult.Invalid -> PinnedInspection.Invalid
            CachePinResult.Unsafe -> PinnedInspection.Unsafe
            CachePinResult.Indeterminate -> PinnedInspection.Indeterminate
        }

    /** Keeps an eligible smart row visible without replacement when its existing file is temporarily inaccessible. */
    private suspend fun preserveInaccessibleExisting(
        existing: Download,
        manual: Boolean,
        budget: Long,
        smartGen: Long,
        rootGen: Long,
    ): TrackOutcome {
        if (manual || existing.manual) return TrackOutcome.Failed
        if (existing.bytes <= 0L || existing.bytes > budget) return TrackOutcome.Failed
        val genOk = synchronized(handleLock) { smartGeneration == smartGen }
        val smartOk = lock.withLock { db.smart && db.saved[existing.song.videoId] == existing }
        if (!genOk || !smartOk) return TrackOutcome.Failed
        clearFolderIssueOnReuse(rootGen)
        return TrackOutcome.Saved(existing.bytes)
    }

    /** Clears cached validation only when the entry still belongs to the current stored generation. */
    private fun invalidateGenerationMatchedValidation(
        id: String,
        fileGen: Long? = null,
        expectedRow: Download? = null,
        expectedPubGen: Long? = null,
    ) {
        synchronized(handleLock) {
            if (expectedRow != null && publishedRows[id] != expectedRow) return
            if (expectedPubGen != null && publishedGeneration[id] != expectedPubGen) return
            val cached = validatedRows[id] ?: return
            val currentGen = fileGeneration[id] ?: return
            if (cached.generation != currentGen) return
            if (fileGen != null && cached.generation != fileGen) return
            validatedRows.remove(id)
        }
    }

    // ---- shutdown -------------------------------------------------------------------------------------------

    /**
     * Cancels queued scans/transfers/final commits, waits boundedly and removes all owned staged parts.
     * Returns true only when all cleanup including accepted consent revocations completed within [timeoutMs].
     */
    suspend fun closeAndJoin(timeoutMs: Long = CLOSE_TIMEOUT_MS): Boolean {
        if (!closed) {
            val partsToCancel = ArrayList<Path>()
            synchronized(handleLock) {
                closed = true
                rootGeneration++
                smartGeneration++
                rankGeneration++
                idGenerationCounter++
                folderIndex = null
                folderIndexAtMono = 0L
                folderIndexRootGeneration = -1L
                folderScanJob = null
                collectPendingReplacesLocked(partsToCancel)
            }
            // Accepted consent withdrawals must complete even during shutdown; cancel everything else.
            cancelTracked { it.kind != JobKind.FOLDER_REVOCATION }
            // Cancel untracked retry timers too; all normal work is a child of ioJob. Revocations live in their
            // own scope and are awaited explicitly below.
            ioScope.cancel()
            for (id in synchronized(handleLock) { idGenerations.keys.toList() }) {
                synchronized(handleLock) { idGenerations[id] = ++idGenerationCounter }
            }
        }
        val joined = withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
            ioJob.children.toList().joinAll()
            while (true) {
                val pending = synchronized(handleLock) { pendingRevocationJobs }
                val revocations = synchronized(jobLock) {
                    tracked.filter { it.kind == JobKind.FOLDER_REVOCATION }.map { it.job }
                }
                if (pending <= 0 && revocations.isEmpty()) break
                if (revocations.isNotEmpty()) {
                    revocations.joinAll()
                } else {
                    // A revocation was accepted under handleLock and its job is about to be registered.
                    delay(5)
                }
            }
        }
        val revocationsComplete = joined != null
        if (!revocationsComplete) {
            xlog("downloads: shutdown timed out after ${timeoutMs} ms; accepted revocation remains active")
        } else {
            // All accepted revocations completed; release the otherwise independent revocation scope.
            revocationJob.cancel()
        }
        val leftovers: List<Path>
        synchronized(handleLock) {
            leftovers = ownedParts.toList()
            ownedParts.clear()
        }
        leftovers.forEach { cache.safeDeleteFile(it) }
        return revocationsComplete
    }

    override fun close() {
        runBlocking { closeAndJoin() }
    }

    // ---- Downloads API --------------------------------------------------------------------------------------

    override fun refreshStorage() {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        launchTracked(JobKind.MAINTENANCE) {
            if (!awaitReady()) return@launchTracked
            retryPendingDeletesNow()
            lock.withLock { if (!closed) publishLocked() }
        }
    }

    override fun smart(enabled: Boolean) {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        val smartGen: Long
        val rootGen: Long
        synchronized(handleLock) {
            if (closed) return
            smartGeneration++
            rankGeneration++
            smartGen = smartGeneration
            rootGen = rootGeneration
        }
        cancelTracked { it.kind == JobKind.REFRESH_SMART }
        if (!enabled) {
            cancelTracked {
                (it.kind == JobKind.SAVE_TRACK || it.kind == JobKind.FINALIZE_REPLACE) && it.smart
            }
            val parts = ArrayList<Path>()
            synchronized(handleLock) {
                val it = pendingReplace.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    if (!entry.value.plan.manual) {
                        parts.add(entry.value.plan.part)
                        it.remove()
                    }
                }
            }
            parts.forEach { deleteOwnedPart(it) }
        }
        launchTracked(JobKind.SMART_TOGGLE, rootGen = rootGen, smartGen = smartGen) {
            if (!awaitReady()) return@launchTracked
            val committed = lock.withLock {
                if (closed) return@withLock false
                val old = db.smart
                if (old != enabled) {
                    db.smart = enabled
                    try {
                        saveIndexLocked()
                        publishLocked()
                    } catch (t: Throwable) {
                        db.smart = old
                        xlog("downloads: smart state persist failed (${t::class.simpleName})")
                        return@withLock false
                    }
                }
                true
            }
            if (committed && enabled) startSmartRefresh()
        }
    }

    override fun setMaxBytes(bytes: Long) {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        val smartGen: Long
        val rootGen: Long
        synchronized(handleLock) {
            if (closed) return
            smartGeneration++
            rankGeneration++
            smartGen = smartGeneration
            rootGen = rootGeneration
        }
        cancelTracked { it.kind == JobKind.REFRESH_SMART }
        cancelTracked { (it.kind == JobKind.SAVE_TRACK || it.kind == JobKind.FINALIZE_REPLACE) && it.smart }
        launchTracked(JobKind.SET_MAX, rootGen = rootGen, smartGen = smartGen) {
            if (!awaitReady()) return@launchTracked
            val committed = lock.withLock {
                if (closed) return@withLock false
                val oldMax = db.maxBytes
                val oldConfigured = db.budgetConfigured
                db.maxBytes = clampSmartBytes(bytes)
                db.budgetConfigured = true
                try {
                    saveIndexLocked()
                    publishLocked()
                } catch (t: Throwable) {
                    db.maxBytes = oldMax
                    db.budgetConfigured = oldConfigured
                    xlog("downloads: budget persist failed (${t::class.simpleName})")
                    return@withLock false
                }
                true
            }
            if (committed) {
                val needsRefresh = lock.withLock {
                    db.smart || db.saved.values.any { !it.manual }
                }
                if (needsRefresh) startSmartRefresh()
            }
        }
    }

    override fun save(songs: List<Song>, group: String, title: String) {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        val tracks = songs.filter { it.videoId.isNotBlank() }.distinctBy { it.videoId }
        val requested = songs.size
        if (tracks.isEmpty()) return
        launchTracked(JobKind.SAVE_BATCH) {
            if (!awaitReady()) return@launchTracked
            val total = tracks.size
            runCatching { toast(tr("Сохранение:", "Saving:")) }
            lock.withLock { if (!closed) publishLocked("0 / $total") }
            val successfulIds = ArrayList<String>()
            var deferred = 0
            var hitLimit = false
            try {
                for ((i, song) in tracks.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (closed) return@launchTracked
                    val rootGen = synchronized(handleLock) { rootGeneration }
                    val outcome = runSaveTrackJob(song, manual = true, budget = Long.MAX_VALUE, rootGen = rootGen, smartGen = 0L)
                    when (outcome) {
                        is TrackOutcome.Saved -> successfulIds.add(song.videoId)
                        TrackOutcome.Deferred -> deferred++
                        TrackOutcome.Failed -> {
                            val free = freeSpace(directory)
                            val folderSpace = synchronized(handleLock) { folderIssue == SaveIssue.SPACE && rootGeneration == rootGen }
                            if (free < DOWNLOAD_HEADROOM_BYTES + MIN_LIMIT_HINT_BYTES || folderSpace) hitLimit = true
                        }
                    }
                    if (i % 5 == 0) {
                        lock.withLock { if (!closed) publishLocked("${i + 1} / $total") }
                    }
                }
                currentCoroutineContext().ensureActive()
                val n = successfulIds.size
                if (!closed && group.isNotBlank() && n > 0) {
                    var rollbackGroup = false
                    lock.withLock {
                        if (closed) return@withLock
                        val previous = db.groups[group]
                        val updated = OfflineList(title.ifBlank { group }, successfulIds.distinct())
                        db.groups[group] = updated
                        try {
                            saveIndexLocked()
                        } catch (t: Throwable) {
                            if (previous == null) db.groups.remove(group) else db.groups[group] = previous
                            rollbackGroup = true
                            xlog("downloads: group persist failed (${t::class.simpleName})")
                        }
                    }
                    if (rollbackGroup) {
                        reportGenericFailure()
                        return@launchTracked
                    }
                }
                currentCoroutineContext().ensureActive()
                lock.withLock { if (!closed) publishLocked() }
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
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                xlog("downloads: save failed (${t::class.simpleName})")
                reportGenericFailure()
            }
        }
    }

    override fun heard(song: Song) = heard(song, allowNetwork = true)

    override fun heard(song: Song, allowNetwork: Boolean) {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        val id = song.videoId
        if (id.isBlank()) return
        launchTracked(JobKind.HEARD) {
            if (!awaitReady()) return@launchTracked
            var timesSize = 0
            var shouldRefresh = false
            val recorded = lock.withLock {
                if (closed || !db.smart) return@withLock false
                val now = nowMs()
                val oldPlays = LinkedHashMap(db.plays)
                val pruned = pruneExpiredPlays(db.plays, now)
                db.plays.clear()
                db.plays.putAll(pruned)
                val existingTimes = db.plays[id]?.times.orEmpty()
                val newTimes = existingTimes + now
                db.plays[id] = Plays(song, newTimes)
                try {
                    saveIndexLocked()
                } catch (t: Throwable) {
                    db.plays.clear()
                    db.plays.putAll(oldPlays)
                    xlog("downloads: heard persist failed (${t::class.simpleName})")
                    return@withLock false
                }
                timesSize = newTimes.size
                if (allowNetwork) {
                    val smartIds = db.saved.filterValues { !it.manual }.keys
                    val hasExpiredSmart = smartIds.any { savedId ->
                        (db.plays[savedId]?.times?.size ?: 0) < SMART_KEEP_PLAYS
                    }
                    shouldRefresh = newTimes.size >= SMART_ADD_PLAYS || hasExpiredSmart
                }
                true
            }
            if (!recorded) return@launchTracked
            lock.withLock { if (!closed) publishLocked() }
            if (allowNetwork && shouldRefresh) startSmartRefresh()
        }
    }

    override fun remove(id: String) {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        val partsToCancel = ArrayList<Path>()
        synchronized(handleLock) {
            if (closed) return
            idGenerations[id] = ++idGenerationCounter
            rankGeneration++
            val pr = pendingReplace.remove(id)
            if (pr != null) partsToCancel.add(pr.plan.part)
        }
        cancelTracked {
            (it.id == id && (it.kind == JobKind.SAVE_TRACK || it.kind == JobKind.FINALIZE_REPLACE)) ||
                it.kind == JobKind.REFRESH_SMART
        }
        partsToCancel.forEach { deleteOwnedPart(it) }
        launchTracked(JobKind.REMOVE, id = id) {
            if (!awaitReady()) return@launchTracked
            val result = performRemove(id)
            if (result != RemoveResult.Ok) {
                val gen = synchronized(handleLock) { rootGeneration }
                setFolderIssue(gen, SaveIssue.IO)
                reportIo()
            }
        }
    }

    override fun open(id: String): OfflineFile? {
        val publishedState = state.value
        val saved = publishedState.saved.firstOrNull { it.song.videoId == id } ?: return null
        if (id in publishedState.unavailableIds) return null
        val src = fileFor(id)
        // Pin the file through handle/stamp identity before trusting any cached validation or opening the reader.
        val lease = when (val pin = cache.pinVerifiedResult(src, saved.bytes)) {
            is CachePinResult.Pinned -> pin.lease
            else -> {
                // Failed pin (e.g. confirmed wrong size): drop stale generation-matched trust for this row.
                invalidateGenerationMatchedValidation(id, expectedRow = saved)
                return null
            }
        }
        var handedOff = false
        try {
            val generationSnapshot = synchronized(handleLock) {
                if (pendingDelete.containsKey(id) || pendingReplace.containsKey(id) || removingIds.contains(id)) {
                    return null
                }
                val current = publishedRows[id] ?: return null
                if (current != saved) return null
                val pubGen = publishedGeneration[id] ?: return null
                val fileGen = fileGeneration[id] ?: return null
                pubGen to fileGen
            }
            val pubGen = generationSnapshot.first
            val fileGen = generationSnapshot.second
            val requiredKind = formatRequiredKind(saved.format)
            val keepPathPin = requiredKind != null && requiredKind in LOCAL_CACHED_KINDS
            if (isFormatUnavailable(saved.format, activeMask)) return null
            val fingerprint = rowFingerprint(saved)
            val alreadyValidated = synchronized(handleLock) {
                val cached = validatedRows[id] ?: return@synchronized false
                cached.fingerprint == fingerprint && cached.generation == fileGen &&
                    cached.identity.matches(lease.identity) &&
                    publishedRows[id] == saved && publishedGeneration[id] == pubGen &&
                    fileGeneration[id] == fileGen &&
                    !pendingDelete.containsKey(id) && !pendingReplace.containsKey(id) &&
                    !removingIds.contains(id)
            }
            if (!alreadyValidated) {
                // First open after restart or a verified identity/generation change probes on IO under the pin.
                val validated = try {
                    runBlocking(Dispatchers.IO) {
                        validateLease(lease, saved.bytes, saved.format, activeMask)
                    }
                } catch (_: Throwable) {
                    null
                }
                if (validated !is CachedInspectResult.Valid) {
                    invalidateGenerationMatchedValidation(
                        id, fileGen, expectedRow = saved, expectedPubGen = pubGen,
                    )
                    return null
                }
                if (!lease.stillCurrent()) {
                    invalidateGenerationMatchedValidation(
                        id, fileGen, expectedRow = saved, expectedPubGen = pubGen,
                    )
                    return null
                }
                synchronized(handleLock) {
                    if (publishedRows[id] == saved && publishedGeneration[id] == pubGen &&
                        fileGeneration[id] == fileGen &&
                        !pendingDelete.containsKey(id) && !pendingReplace.containsKey(id) &&
                        !removingIds.contains(id)
                    ) {
                        validatedRows[id] = ValidatedRow(fingerprint, fileGen, lease.identity)
                    }
                }
            }
            if (!lease.stillCurrent()) {
                invalidateGenerationMatchedValidation(
                    id, fileGen, expectedRow = saved, expectedPubGen = pubGen,
                )
                return null
            }
            synchronized(handleLock) {
                if (pendingDelete.containsKey(id) || pendingReplace.containsKey(id) || removingIds.contains(id)) {
                    return null
                }
                val current = publishedRows[id] ?: return null
                if (current != saved || publishedGeneration[id] != pubGen || fileGeneration[id] != fileGen) return null
                if (isFormatUnavailable(saved.format, activeMask)) return null
                activeHandles[id] = (activeHandles[id] ?: 0) + 1
                // Sparse WebM/MP4 readers only need the open channel (already acquired under the pin); local
                // cached formats keep the handle pin through the asynchronous native open handoff.
                if (!keepPathPin) lease.releasePinHandles()
                handedOff = true
                return DesktopOfflineFile(id, lease, saved.bytes, saved.format, saved.source, src)
            }
        } finally {
            if (!handedOff) runCatching { lease.close() }
        }
    }

    private inner class DesktopOfflineFile(
        private val id: String,
        private val lease: CacheFileLease,
        override val length: Long,
        private val storedFormat: AudioFormat?,
        override val source: String,
        private val privateFile: Path,
    ) : OfflineFile {
        private val closedFlag = AtomicBoolean(false)

        override val format: AudioFormat? get() = storedFormat

        override fun read(offset: Long, buffer: ByteArray, count: Int) {
            check(!closedFlag.get()) { "offline file is closed" }
            require(offset >= 0L && count >= 0 && count <= buffer.size) {
                "invalid read range offset=$offset count=$count buffer=${buffer.size}"
            }
            require(offset <= length && count.toLong() <= length - offset) {
                "read past end of offline file"
            }
            if (count == 0) return
            lease.read(offset, buffer, 0, count)
        }

        override fun createLocalTrack(engine: AudioEngine): AudioTrack? {
            if (closedFlag.get()) throw LocalDecoderException("offline file is closed")
            val kind = formatRequiredKind(storedFormat) ?: throw LocalDecoderException("unsupported local audio format")
            if (kind !in LOCAL_CACHED_KINDS) {
                // WebM and MP4 use the existing sparse range-fed path; never wake a resolver or decoder here.
                return null
            }
            if ((activeMask and kind) == 0) throw LocalDecoderException("local decoder unavailable")
            // Keep the OfflineFile pin (handles + channel + activeHandles count) alive for the caller's slot lifetime;
            // the native local-track worker opens the path while this lease still denies replacement/write.
            return try {
                if (!lease.stillCurrent()) throw LocalDecoderException("offline file changed")
                localTrackCreator(engine, privateFile, length, kind)
            } catch (e: LocalDecoderException) {
                // A mandatory local decoder failure asks for a coalesced off-UI re-probe; the pinned row is kept and
                // becomes unavailable/removable instead of being deleted or invalidated by a Boolean error flag.
                storedFormat?.let { fmt -> runCatching { onDecoderRuntimeFailure?.invoke(fmt) } }
                throw e
            }
        }

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            runCatching { lease.close() }
            releaseHandle(id)
        }
    }

    // ---- shared save path -----------------------------------------------------------------------------------

    private suspend fun runSaveTrackJob(
        song: Song,
        manual: Boolean,
        budget: Long,
        rootGen: Long,
        smartGen: Long,
    ): TrackOutcome {
        val result = CompletableDeferred<TrackOutcome>()
        val job = launchTracked(
            JobKind.SAVE_TRACK,
            id = song.videoId,
            rootGen = rootGen,
            smart = !manual,
            smartGen = smartGen,
        ) {
            if (!awaitReady()) {
                result.complete(TrackOutcome.Failed)
                return@launchTracked
            }
            var outcome: TrackOutcome = TrackOutcome.Failed
            try {
                outcome = saveTrack(song, manual, budget, rootGen, smartGen)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                xlog("downloads: track save failed (${t::class.simpleName})")
                outcome = TrackOutcome.Failed
            } finally {
                result.complete(outcome)
            }
        }
        job.invokeOnCompletion { result.complete(TrackOutcome.Failed) }
        return result.await()
    }

    private suspend fun saveTrack(
        song: Song,
        manual: Boolean,
        budget: Long,
        rootGenForCheck: Long,
        smartGen: Long,
    ): TrackOutcome {
        val id = song.videoId
        if (id.isBlank()) return TrackOutcome.Failed
        if (closed || _initState.value == DownloadsInitState.FAILED) return TrackOutcome.Failed
        val idMutex = idMutexFor(id)
        return idMutex.withLock {
            if (closed) return@withLock TrackOutcome.Failed
            val idGen = synchronized(handleLock) {
                if (rootGeneration != rootGenForCheck) return@withLock TrackOutcome.Failed
                idGenerations.getOrPut(id) { ++idGenerationCounter }
            }
            if (!manual) {
                val ok = lock.withLock { db.smart }
                if (!ok) return@withLock TrackOutcome.Failed
                val genNow = synchronized(handleLock) { smartGeneration }
                if (genNow != smartGen) return@withLock TrackOutcome.Failed
            }
            // A newer explicit save supersedes any deferred replacement for this id.
            val supersededParts = ArrayList<Path>()
            synchronized(handleLock) {
                pendingReplace.remove(id)?.let { supersededParts.add(it.plan.part) }
            }
            supersededParts.forEach { deleteOwnedPart(it) }

            // 1. Existing row with a validated (or temporarily unsupported but valid) file: reuse / promote.
            val existingSnapshot = lock.withLock { if (closed) null else db.saved[id] }
            if (existingSnapshot != null) {
                val dest = fileFor(id)
                when (val firstPin = pinIdentityResult(dest)) {
                    is PinnedIdentity.Present -> {
                        val safeInfo = firstPin.identity
                        if (safeInfo.size == existingSnapshot.bytes && existingSnapshot.bytes > 0L) {
                            when (val validation = validatePinned(
                                dest, existingSnapshot.bytes, existingSnapshot.format, activeMask,
                            )) {
                                is PinnedInspection.Inspected -> {
                                    val check = validation.check
                                    val verifiedIdentity = validation.identity
                                    val reusable = check is CachedInspectResult.Valid ||
                                        (check is CachedInspectResult.Failed && check.reason.isTemporarilyUnsupported)
                                    if (reusable) {
                                        if (check !is CachedInspectResult.Valid) {
                                            // Unprobed/temporarily unsupported copy: never reuse prior validation cache.
                                            synchronized(handleLock) { validatedRows.remove(id) }
                                        }
                                        if (!manual) {
                                            if (existingSnapshot.manual) return@withLock TrackOutcome.Failed
                                            if (existingSnapshot.bytes > budget) return@withLock TrackOutcome.Failed
                                            val genOk = synchronized(handleLock) { smartGeneration == smartGen }
                                            val smartOk = lock.withLock { db.smart }
                                            if (!genOk || !smartOk) return@withLock TrackOutcome.Failed
                                            // Healthy smart copy needs no scan/network; nothing to persist.
                                            clearFolderIssueOnReuse(rootGenForCheck)
                                            return@withLock TrackOutcome.Saved(existingSnapshot.bytes)
                                        }
                                        if (!existingSnapshot.manual) {
                                            val updated = existingSnapshot.copy(manual = true)
                                            val promoted = lock.withLock {
                                                if (closed) return@withLock false
                                                val genOk = synchronized(handleLock) {
                                                    idGenerations[id] == idGen && rootGeneration == rootGenForCheck &&
                                                        !removingIds.contains(id)
                                                }
                                                if (!genOk) return@withLock false
                                                val current = db.saved[id]
                                                if (current == null || current.manual) {
                                                    // Already promoted/gone; do not write unpersisted state.
                                                    if (current != null && !current.manual) return@withLock false
                                                    return@withLock current != null
                                                }
                                                db.saved[id] = updated
                                                try {
                                                    saveIndexLocked()
                                                } catch (t: Throwable) {
                                                    db.saved[id] = existingSnapshot
                                                    xlog("downloads: promotion persist failed (${t::class.simpleName})")
                                                    return@withLock false
                                                }
                                                synchronized(handleLock) {
                                                    val gen = fileGeneration[id]
                                                        ?: (++generationCounter).also { fileGeneration[id] = it }
                                                    if (check is CachedInspectResult.Valid) {
                                                        validatedRows[id] =
                                                            ValidatedRow(rowFingerprint(updated), gen, verifiedIdentity)
                                                    } else {
                                                        // Promoted without a completed probe: the first open after
                                                        // capability restoration must re-probe under the pinned lease.
                                                        validatedRows.remove(id)
                                                    }
                                                    if (rootGeneration == rootGenForCheck) folderIssue = null
                                                }
                                                publishLocked()
                                                true
                                            }
                                            return@withLock if (promoted) TrackOutcome.Saved(existingSnapshot.bytes) else TrackOutcome.Failed
                                        }
                                        // Manual save of an already-manual intact copy.
                                        if (check !is CachedInspectResult.Valid) {
                                            synchronized(handleLock) { validatedRows.remove(id) }
                                        }
                                        clearFolderIssueOnReuse(rootGenForCheck)
                                        return@withLock TrackOutcome.Saved(existingSnapshot.bytes)
                                    }
                                    // Revalidation failed (INVALID/KIND_MISMATCH/etc.): never keep prior validation.
                                    synchronized(handleLock) { validatedRows.remove(id) }
                                }
                                PinnedInspection.Indeterminate -> {
                                    synchronized(handleLock) { validatedRows.remove(id) }
                                    return@withLock preserveInaccessibleExisting(
                                        existingSnapshot, manual, budget, smartGen, rootGenForCheck,
                                    )
                                }
                                PinnedInspection.Unsafe -> {
                                    synchronized(handleLock) { validatedRows.remove(id) }
                                    return@withLock TrackOutcome.Failed
                                }
                                PinnedInspection.Missing, PinnedInspection.Invalid -> {
                                    synchronized(handleLock) { validatedRows.remove(id) }
                                }
                            }
                        } else {
                            synchronized(handleLock) { validatedRows.remove(id) }
                        }
                    }
                    PinnedIdentity.Missing -> {
                        // Confirmed absent: a replacement transfer/import may proceed below.
                        synchronized(handleLock) { validatedRows.remove(id) }
                    }
                    PinnedIdentity.Indeterminate -> {
                        synchronized(handleLock) { validatedRows.remove(id) }
                        return@withLock preserveInaccessibleExisting(
                            existingSnapshot, manual, budget, smartGen, rootGenForCheck,
                        )
                    }
                    // Unsafe/confirmed-invalid existing path: never follow, replace or delete it blindly.
                    PinnedIdentity.Invalid, PinnedIdentity.Unsafe -> {
                        synchronized(handleLock) { validatedRows.remove(id) }
                        return@withLock TrackOutcome.Failed
                    }
                }
            }

            // 2. Removed row whose pending-delete file is still intact: resurrect format/source without transfer.
            val pendingSnapshot = synchronized(handleLock) { pendingDelete[id] }
            if (existingSnapshot == null && pendingSnapshot != null && reservePendingDelete(id, pendingSnapshot)) {
                var committed = false
                var noFallback = false
                try {
                    when (val pendingCheck = verifyPendingFile(id, pendingSnapshot)) {
                        is PendingFileCheck.Intact -> {
                            noFallback = true
                            val verified = pendingCheck.verification
                            val verifiedFormat = verified.format
                            val verifiedIdentity = verified.identity
                            val verifiedValid = verified.validated
                            val committedRow = lock.withLock {
                                if (closed) return@withLock null
                                val stillSame = synchronized(handleLock) {
                                    pendingDelete[id] === pendingSnapshot &&
                                        pendingDeleteReservations[id] === pendingSnapshot &&
                                        idGenerations[id] == idGen &&
                                        rootGeneration == rootGenForCheck &&
                                        !removingIds.contains(id) &&
                                        (manual || smartGeneration == smartGen)
                                }
                                if (!stillSame) return@withLock null
                                if (!manual) {
                                    if (!db.smart) return@withLock null
                                    val target = effectiveBudgetLocked()
                                    val bytes = pendingSnapshot.row.bytes
                                    if (bytes <= 0L || bytes > perTrackMaxBytes || bytes > budget) return@withLock null
                                    val others = db.saved.entries.filter { it.key != id && !it.value.manual }
                                    if (others.sumOf { it.value.bytes } + bytes > target) return@withLock null
                                    if (others.size + 1 > smartTrackCap(target)) return@withLock null
                                }
                                val row = Download(
                                    song = song,
                                    bytes = pendingSnapshot.row.bytes,
                                    manual = manual,
                                    format = verifiedFormat,
                                    source = pendingSnapshot.row.source,
                                )
                                val oldRow = db.saved[id]
                                db.saved[id] = row
                                try {
                                    saveIndexLocked()
                                } catch (t: Throwable) {
                                    if (oldRow == null) db.saved.remove(id) else db.saved[id] = oldRow
                                    xlog("downloads: resurrection persist failed (${t::class.simpleName})")
                                    return@withLock null
                                }
                                synchronized(handleLock) {
                                    if (pendingDelete[id] === pendingSnapshot) pendingDelete.remove(id)
                                    if (pendingDeleteReservations[id] === pendingSnapshot) {
                                        pendingDeleteReservations.remove(id)
                                    }
                                    val gen = ++generationCounter
                                    fileGeneration[id] = gen
                                    if (verifiedValid) {
                                        validatedRows[id] = ValidatedRow(rowFingerprint(row), gen, verifiedIdentity)
                                    } else {
                                        // Resurrected without a completed probe: the first open after capability
                                        // restoration must re-probe under the pinned lease.
                                        validatedRows.remove(id)
                                    }
                                    if (rootGeneration == rootGenForCheck) folderIssue = null
                                }
                                publishLocked()
                                row
                            }
                            if (committedRow != null) {
                                committed = true
                                return@withLock TrackOutcome.Saved(committedRow.bytes)
                            }
                        }
                        PendingFileCheck.Indeterminate -> {
                            // Transient verification failure: do not replace or transfer over an intact candidate.
                            noFallback = true
                        }
                        PendingFileCheck.NonIntact -> Unit
                    }
                } finally {
                    if (!committed) releasePendingDeleteReservation(id, pendingSnapshot, deleteIfIdle = true)
                }
                if (noFallback) return@withLock TrackOutcome.Failed
            }

            // 3/4. Plan the source route from the current folder policy.
            val policy = synchronized(handleLock) {
                if (closed || rootGeneration != rootGenForCheck) null else snapshotFolderPolicyLocked()
            } ?: return@withLock TrackOutcome.Failed
            if (policy.blockedNoNetwork) {
                setFolderIssue(policy.rootGen, SaveIssue.INVALID)
                return@withLock TrackOutcome.Failed
            }
            if (policy.root == null) {
                return@withLock routeNetwork(
                    song = song,
                    manual = manual,
                    budget = budget,
                    idGen = idGen,
                    smartGen = smartGen,
                    rootGen = policy.rootGen,
                    reportFolderIssue = false,
                    authorization = FolderNetworkAuthorization(policy.rootGen, null, policy.fallbackRevision, null),
                )
            }
            val configuredRoot = policy.root
            when (val lookup = ensureFolderIndex(policy.rootGen)) {
                FolderIndexLookup.Stale -> return@withLock TrackOutcome.Failed
                FolderIndexLookup.Blocked -> {
                    setFolderIssue(policy.rootGen, SaveIssue.INVALID)
                    return@withLock TrackOutcome.Failed
                }
                FolderIndexLookup.NoFolder -> {
                    val stillCleared = synchronized(handleLock) {
                        rootGeneration == policy.rootGen && folderRoot == null && !folderBlockedNoNetwork
                    }
                    if (!stillCleared) return@withLock TrackOutcome.Failed
                    return@withLock routeNetwork(
                        song = song,
                        manual = manual,
                        budget = budget,
                        idGen = idGen,
                        smartGen = smartGen,
                        rootGen = policy.rootGen,
                        reportFolderIssue = false,
                        authorization = FolderNetworkAuthorization(policy.rootGen, null, policy.fallbackRevision, null),
                    )
                }
                is FolderIndexLookup.Unavailable -> {
                    setFolderIssue(policy.rootGen, lookup.issue)
                    return@withLock TrackOutcome.Failed
                }
                is FolderIndexLookup.Index -> {
                    val index = lookup.index
                    val root = lookup.root
                    if (!FolderPathPolicy.samePath(index.root, root)) {
                        setFolderIssue(policy.rootGen, SaveIssue.INVALID)
                        return@withLock TrackOutcome.Failed
                    }
                    if (!index.complete) {
                        // Incomplete scans never fall back implicitly, even with hybrid consent.
                        setFolderIssue(policy.rootGen, SaveIssue.INVALID)
                        return@withLock TrackOutcome.Failed
                    }
                    when (val match = scanner.match(index, song)) {
                        is FolderMatch.Unique -> {
                            val attempt = routeFolder(
                                song = song,
                                manual = manual,
                                budget = budget,
                                idGen = idGen,
                                smartGen = smartGen,
                                rootGen = policy.rootGen,
                                root = root,
                                index = index,
                                match = match,
                                networkFallback = lookup.networkFallback,
                            )
                            when (attempt) {
                                is FolderAttempt.Done -> return@withLock attempt.outcome
                                is FolderAttempt.Fallback -> {
                                    // Explicit hybrid consent must still be current; changed root/fallback never downloads.
                                    val nowPolicy = synchronized(handleLock) { snapshotFolderPolicyLocked() }
                                    val stillAllowed = !closed && nowPolicy.rootGen == policy.rootGen &&
                                        nowPolicy.root == root && !nowPolicy.blockedNoNetwork &&
                                        nowPolicy.networkFallback && FolderPathPolicy.samePath(configuredRoot, root)
                                    if (!stillAllowed) {
                                        setFolderIssue(policy.rootGen, attempt.issue)
                                        return@withLock TrackOutcome.Failed
                                    }
                                    val auth = FolderNetworkAuthorization(
                                        nowPolicy.rootGen, root, nowPolicy.fallbackRevision, index.generation,
                                    )
                                    if (!revalidateFolderForFallback(policy.rootGen, root, index.generation)) {
                                        return@withLock TrackOutcome.Failed
                                    }
                                    setFolderIssue(policy.rootGen, attempt.issue)
                                    val net = routeNetwork(
                                        song = song,
                                        manual = manual,
                                        budget = budget,
                                        idGen = idGen,
                                        smartGen = smartGen,
                                        rootGen = policy.rootGen,
                                        reportFolderIssue = true,
                                        authorization = auth,
                                    )
                                    return@withLock net
                                }
                            }
                        }
                        FolderMatch.Missing -> {
                            if (lookup.networkFallback) {
                                val nowPolicy = synchronized(handleLock) { snapshotFolderPolicyLocked() }
                                if (closed || nowPolicy.rootGen != policy.rootGen || nowPolicy.root == null ||
                                    nowPolicy.blockedNoNetwork || !nowPolicy.networkFallback ||
                                    nowPolicy.fallbackRevision != lookup.fallbackRevision ||
                                    !FolderPathPolicy.samePath(configuredRoot, root)
                                ) {
                                    return@withLock TrackOutcome.Failed
                                }
                                val auth = FolderNetworkAuthorization(
                                    nowPolicy.rootGen, root, nowPolicy.fallbackRevision, index.generation,
                                )
                                if (!revalidateFolderForFallback(policy.rootGen, root, index.generation)) {
                                    return@withLock TrackOutcome.Failed
                                }
                                return@withLock routeNetwork(
                                    song = song,
                                    manual = manual,
                                    budget = budget,
                                    idGen = idGen,
                                    smartGen = smartGen,
                                    rootGen = policy.rootGen,
                                    reportFolderIssue = true,
                                    authorization = auth,
                                )
                            }
                            setFolderIssue(policy.rootGen, SaveIssue.NO_MATCH)
                            return@withLock TrackOutcome.Failed
                        }
                        FolderMatch.Ambiguous -> {
                            if (lookup.networkFallback) {
                                val nowPolicy = synchronized(handleLock) { snapshotFolderPolicyLocked() }
                                if (closed || nowPolicy.rootGen != policy.rootGen || nowPolicy.root == null ||
                                    nowPolicy.blockedNoNetwork || !nowPolicy.networkFallback ||
                                    nowPolicy.fallbackRevision != lookup.fallbackRevision ||
                                    !FolderPathPolicy.samePath(configuredRoot, root)
                                ) {
                                    return@withLock TrackOutcome.Failed
                                }
                                val auth = FolderNetworkAuthorization(
                                    nowPolicy.rootGen, root, nowPolicy.fallbackRevision, index.generation,
                                )
                                if (!revalidateFolderForFallback(policy.rootGen, root, index.generation)) {
                                    return@withLock TrackOutcome.Failed
                                }
                                return@withLock routeNetwork(
                                    song = song,
                                    manual = manual,
                                    budget = budget,
                                    idGen = idGen,
                                    smartGen = smartGen,
                                    rootGen = policy.rootGen,
                                    reportFolderIssue = true,
                                    authorization = auth,
                                )
                            }
                            setFolderIssue(policy.rootGen, SaveIssue.AMBIGUOUS)
                            return@withLock TrackOutcome.Failed
                        }
                        FolderMatch.Incomplete -> {
                            setFolderIssue(policy.rootGen, SaveIssue.INVALID)
                            return@withLock TrackOutcome.Failed
                        }
                    }
                }
            }
        }
    }

    private suspend fun routeFolder(
        song: Song,
        manual: Boolean,
        budget: Long,
        idGen: Long,
        smartGen: Long,
        rootGen: Long,
        root: Path,
        index: FolderIndex,
        match: FolderMatch.Unique,
        networkFallback: Boolean,
    ): FolderAttempt {
        val id = song.videoId
        if (freeSpace(directory) < LOCAL_IMPORT_HEADROOM_BYTES) {
            setFolderIssue(rootGen, SaveIssue.SPACE)
            return FolderAttempt.Done(TrackOutcome.Failed)
        }
        val diskLimit = (freeSpace(directory) - LOCAL_IMPORT_HEADROOM_BYTES).coerceAtLeast(0L)
        val maxByBudget = if (manual) perTrackMaxBytes else minOf(perTrackMaxBytes, budget)
        val limit = minOf(maxByBudget, diskLimit, perTrackMaxBytes)
        if (limit <= 0L) {
            if (diskLimit <= 0L) {
                setFolderIssue(rootGen, SaveIssue.SPACE)
            }
            return FolderAttempt.Done(TrackOutcome.Failed)
        }
        val part = try {
            reserveUniquePartPath(id)
        } catch (_: Throwable) {
            setFolderIssue(rootGen, SaveIssue.IO)
            return FolderAttempt.Done(TrackOutcome.Failed)
        }
        ownPart(part)
        var transferred = false
        try {
            val bytes = try {
                scanner.copyMatch(index, match, part, limit) {
                    if (closed) return@copyMatch false
                    synchronized(handleLock) {
                        val currentRoot = folderRoot
                        !closed &&
                            rootGeneration == rootGen &&
                            currentRoot != null &&
                            !folderBlockedNoNetwork &&
                            FolderPathPolicy.samePath(currentRoot, root) &&
                            folderIndex === index &&
                            folderIndex?.generation == index.generation
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FolderException) {
                setFolderIssue(rootGen, e.issue)
                return FolderAttempt.Done(TrackOutcome.Failed)
            } catch (t: Throwable) {
                setFolderIssue(rootGen, SaveIssue.IO)
                return FolderAttempt.Done(TrackOutcome.Failed)
            }
            if (bytes <= 0L || bytes > limit) {
                setFolderIssue(rootGen, SaveIssue.IO)
                return FolderAttempt.Done(TrackOutcome.Failed)
            }
            val partLease = cache.pinVerified(part, bytes)
            if (partLease == null) {
                setFolderIssue(rootGen, SaveIssue.IO)
                return FolderAttempt.Done(TrackOutcome.Failed)
            }
            val partIdentity = partLease.identity
            val check = try {
                validateLease(partLease, bytes, expected = null, mask = activeMask)
            } finally {
                partLease.close()
            }
            when (check) {
                is CachedInspectResult.Failed -> {
                    val issue = saveIssueForCachedFailure(check.reason)
                    if (folderIssueAllowsHybridFallback(issue) && networkFallback) {
                        return FolderAttempt.Fallback(issue)
                    }
                    setFolderIssue(rootGen, issue)
                    return FolderAttempt.Done(TrackOutcome.Failed)
                }
                is CachedInspectResult.Valid -> {
                    val evidence = check.evidence
                    val legacyAccepted = useLegacyWebmValidation || check.legacy
                    if (!legacyAccepted) {
                        val evidenceOk = evidence != null &&
                            evidence.kind > 0 && (evidence.kind and (evidence.kind - 1)) == 0 &&
                            cachedFormatForKind(evidence.kind) != null &&
                            (activeMask and evidence.kind) != 0 &&
                            evidence.rate > 0 &&
                            evidence.channels in 1..2 &&
                            evidence.frames48 > 0L
                        if (!evidenceOk) {
                            if (networkFallback) return FolderAttempt.Fallback(SaveIssue.INVALID)
                            setFolderIssue(rootGen, SaveIssue.INVALID)
                            return FolderAttempt.Done(TrackOutcome.Failed)
                        }
                    }
                    val rowFormat = folderRowFormat(check.format)
                    if (rowFormat.itag != 0 || rowFormat.kbps != 0) {
                        if (networkFallback) return FolderAttempt.Fallback(SaveIssue.INVALID)
                        setFolderIssue(rootGen, SaveIssue.INVALID)
                        return FolderAttempt.Done(TrackOutcome.Failed)
                    }
                    val formatKind = cachedKindForFormat(rowFormat)
                    if (formatKind == null || (evidence != null && formatKind != evidence.kind) ||
                        (evidence == null && !legacyAccepted)
                    ) {
                        if (networkFallback) return FolderAttempt.Fallback(SaveIssue.INVALID)
                        setFolderIssue(rootGen, SaveIssue.INVALID)
                        return FolderAttempt.Done(TrackOutcome.Failed)
                    }
                    val filledSong = fillCatalogSongDuration(song, evidence?.frames48 ?: 0L)
                    val plan = StagedPlan(
                        part = part,
                        id = id,
                        song = filledSong,
                        bytes = bytes,
                        format = rowFormat,
                        source = "folder",
                        manual = manual,
                        idGen = idGen,
                        smartGen = smartGen,
                        rootGen = rootGen,
                        folderRoot = root,
                        folderIndexGeneration = index.generation,
                        networkRoute = false,
                        expectedKind = evidence?.kind ?: 0,
                        expectedRate = evidence?.rate ?: 0,
                        expectedFrames48 = evidence?.frames48 ?: 0L,
                        smartBudgetLimit = budget,
                        partIdentity = partIdentity,
                    )
                    transferred = true
                    return FolderAttempt.Done(commitStaged(plan, fromPending = false, existingPr = null))
                }
            }
        } finally {
            if (!transferred) deleteOwnedPart(part)
        }
    }

    private suspend fun routeNetwork(
        song: Song,
        manual: Boolean,
        budget: Long,
        idGen: Long,
        smartGen: Long,
        rootGen: Long,
        reportFolderIssue: Boolean,
        authorization: FolderNetworkAuthorization,
    ): TrackOutcome {
        val id = song.videoId
        val diskLimit = (freeSpace(directory) - DOWNLOAD_HEADROOM_BYTES).coerceAtLeast(0L)
        val maxByBudget = if (manual) perTrackMaxBytes else minOf(perTrackMaxBytes, budget)
        val limit = minOf(maxByBudget, diskLimit, perTrackMaxBytes)
        if (limit <= 0L) {
            if (diskLimit <= 0L) setFolderIssue(rootGen, SaveIssue.SPACE)
            return TrackOutcome.Failed
        }
        // Immediate consent/root revision check right before the network attempt (after any suspending
        // revalidation) and again before every representation retry inside staging.
        val authorize = {
            if (!networkAuthorized(authorization)) {
                if (reportFolderIssue) setFolderIssue(rootGen, SaveIssue.INVALID)
                false
            } else {
                true
            }
        }
        val revalidateAttempt: suspend () -> Boolean = {
            val ok = revalidateNetworkAuthorization(authorization)
            if (!ok && reportFolderIssue) setFolderIssue(rootGen, SaveIssue.INVALID)
            ok
        }
        if (!authorize()) return TrackOutcome.Failed
        val staged = stageAttempt(id, limit, qualityProvider(), authorize, revalidateAttempt) ?: run {
            if (!networkAuthorized(authorization)) {
                if (reportFolderIssue) setFolderIssue(rootGen, SaveIssue.INVALID)
                return TrackOutcome.Failed
            }
            val issue = if (freeSpace(directory) < DOWNLOAD_HEADROOM_BYTES) SaveIssue.SPACE else SaveIssue.NETWORK
            setFolderIssue(rootGen, issue)
            return TrackOutcome.Failed
        }
        val filledSong = fillCatalogSongDuration(song, staged.evidence?.frames48 ?: 0L)
        val plan = StagedPlan(
            part = staged.part,
            id = id,
            song = filledSong,
            bytes = staged.bytes,
            format = staged.format,
            source = "network",
            manual = manual,
            idGen = idGen,
            smartGen = smartGen,
            rootGen = rootGen,
            folderRoot = null,
            folderIndexGeneration = null,
            networkRoute = true,
            expectedKind = staged.evidence?.kind ?: 0,
            expectedRate = staged.evidence?.rate ?: 0,
            expectedFrames48 = staged.evidence?.frames48 ?: 0L,
            smartBudgetLimit = budget,
            partIdentity = staged.partIdentity,
        )
        val outcome = commitStaged(plan, fromPending = false, existingPr = null)
        return outcome
    }

    private suspend fun commitStaged(plan: StagedPlan, fromPending: Boolean, existingPr: PendingReplace?): TrackOutcome {
        val id = plan.id
        var deferredWithPendingDelete = false
        val outcome: TrackOutcome = lock.withLock {
            if (closed) {
                cleanupPlanPart(plan.part, id, fromPending, existingPr)
                return@withLock TrackOutcome.Failed
            }
            // Revalidate id, root, source policy and folder index generation immediately before commit.
            val stale = synchronized(handleLock) {
                when {
                    idGenerations[id] != plan.idGen -> true
                    rootGeneration != plan.rootGen -> true
                    removingIds.contains(id) -> true
                    plan.source == "folder" -> {
                        val idx = folderIndex
                        val currentRoot = folderRoot
                        folderBlockedNoNetwork ||
                            currentRoot == null ||
                            plan.folderRoot == null ||
                            !FolderPathPolicy.samePath(currentRoot, plan.folderRoot) ||
                            idx == null ||
                            idx.generation != plan.folderIndexGeneration ||
                            folderIndexRootGeneration != plan.rootGen
                    }
                    else -> {
                        folderBlockedNoNetwork || (folderRoot != null && !folderNetworkFallback)
                    }
                }
            }
            if (stale) {
                cleanupPlanPart(plan.part, id, fromPending, existingPr)
                return@withLock TrackOutcome.Failed
            }
            if (fromPending) {
                val stillSame = synchronized(handleLock) {
                    existingPr != null && pendingReplace[id] === existingPr &&
                        (activeHandles[id] ?: 0) == 0 && !pendingDelete.containsKey(id)
                }
                if (!stillSame) {
                    cleanupPlanPart(plan.part, id, fromPending, existingPr)
                    return@withLock TrackOutcome.Failed
                }
            }
            val currentRow = db.saved[id]
            if (!plan.manual) {
                val genOk = synchronized(handleLock) { smartGeneration == plan.smartGen }
                if (!genOk || !db.smart || currentRow?.manual == true) {
                    cleanupPlanPart(plan.part, id, fromPending, existingPr)
                    return@withLock TrackOutcome.Failed
                }
                val target = effectiveBudgetLocked()
                if (plan.bytes <= 0L || plan.bytes > perTrackMaxBytes ||
                    plan.bytes > plan.smartBudgetLimit || plan.bytes > target
                ) {
                    cleanupPlanPart(plan.part, id, fromPending, existingPr)
                    return@withLock TrackOutcome.Failed
                }
            } else {
                if (plan.bytes <= 0L || plan.bytes > perTrackMaxBytes) {
                    cleanupPlanPart(plan.part, id, fromPending, existingPr)
                    return@withLock TrackOutcome.Failed
                }
            }
            val partInfo = cache.safeFileIdentity(plan.part, plan.bytes)
            if (partInfo == null || (plan.partIdentity != null && !partInfo.matches(plan.partIdentity))) {
                cleanupPlanPart(plan.part, id, fromPending, existingPr)
                return@withLock TrackOutcome.Failed
            }
            val headroom = if (plan.source == "folder") LOCAL_IMPORT_HEADROOM_BYTES else DOWNLOAD_HEADROOM_BYTES
            if (freeSpace(directory) < headroom) {
                if (plan.source == "folder") setFolderIssueLockedNoPublish(plan.rootGen, SaveIssue.SPACE)
                cleanupPlanPart(plan.part, id, fromPending, existingPr)
                publishLocked()
                return@withLock TrackOutcome.Failed
            }
            if (!fromPending) {
                val pr = PendingReplace(plan, oldRow = currentRow)
                var needsDeferred = false
                var registered = false
                var deferredPendingDelete = false
                // The active-reader snapshot and pendingReplace registration share one critical section so a last
                // close can never slip between them and leave the staged replacement unfinalized.
                synchronized(handleLock) {
                    val active = (activeHandles[id] ?: 0) > 0
                    val pendingDel = pendingDelete[id]
                    if (active || (currentRow == null && pendingDel != null)) {
                        needsDeferred = true
                        val policyStillOk = idGenerations[id] == plan.idGen && rootGeneration == plan.rootGen &&
                            when (plan.source) {
                                "folder" -> {
                                    val idx = folderIndex
                                    val currentRoot = folderRoot
                                    !folderBlockedNoNetwork && currentRoot != null && plan.folderRoot != null &&
                                        FolderPathPolicy.samePath(currentRoot, plan.folderRoot) &&
                                        idx != null && idx.generation == plan.folderIndexGeneration &&
                                        folderIndexRootGeneration == plan.rootGen
                                }
                                else -> !folderBlockedNoNetwork && (folderRoot == null || folderNetworkFallback)
                            }
                        if (policyStillOk) {
                            pendingReplace[id] = pr
                            registered = true
                            if (pendingDel != null) deferredPendingDelete = true
                        }
                    }
                }
                if (needsDeferred) {
                    if (!registered) {
                        cleanupPlanPart(plan.part, id, false, null)
                        return@withLock TrackOutcome.Failed
                    }
                    if (deferredPendingDelete) deferredWithPendingDelete = true
                    return@withLock TrackOutcome.Deferred
                }
            }
            val moved = moveAndCommitLocked(plan, currentRow, fromPending, existingPr)
            if (moved is TrackOutcome.Failed) {
                if (fromPending) cleanupPendingReplace(id, existingPr!!)
                return@withLock moved
            }
            if (fromPending) {
                synchronized(handleLock) {
                    if (existingPr != null && pendingReplace[id] === existingPr) pendingReplace.remove(id)
                }
            }
            synchronized(handleLock) {
                if (rootGeneration == plan.rootGen) folderIssue = null
            }
            publishLocked()
            moved
        }
        if (deferredWithPendingDelete) {
            val pendingDel = synchronized(handleLock) { pendingDelete[id] }
            if (pendingDel != null) {
                // A lingering native reader blocked physical delete; retry now so the deferred swap can finish.
                launchTracked(JobKind.MAINTENANCE, id = id) {
                    attemptPendingDelete(id, pendingDel)
                }
            }
        }
        return outcome
    }

    private fun clearFolderIssueOnReuse(rootGen: Long) {
        synchronized(handleLock) {
            if (!closed && rootGeneration == rootGen && folderIssue != null) {
                folderIssue = null
                publishFolderStateLocked()
            }
        }
    }

    private fun setFolderIssueLockedNoPublish(rootGen: Long, issue: SaveIssue) {
        synchronized(handleLock) {
            if (rootGeneration == rootGen && !closed) folderIssue = issue
        }
    }

    private fun cleanupPlanPart(part: Path, id: String, fromPending: Boolean, pr: PendingReplace?) {
        if (fromPending && pr != null) {
            synchronized(handleLock) {
                if (pendingReplace[id] === pr) pendingReplace.remove(id)
            }
        }
        deleteOwnedPart(part)
    }

    private fun moveAndCommitLocked(
        plan: StagedPlan,
        existingRow: Download?,
        fromPending: Boolean,
        pr: PendingReplace?,
    ): TrackOutcome {
        val id = plan.id
        val dest = fileFor(id)
        val part = plan.part
        var backup: Path? = null
        var backupHoldsPrevious = false
        var destInstalled = false
        var committedIdentity: CacheFileIdentity? = null
        try {
            if (!cache.rootStillBound()) throw IOException("downloads root is not current")
            when (cache.inspectRegularFile(dest)) {
                CacheFileState.MISSING -> Unit
                CacheFileState.OK -> {
                    val b = Files.createTempFile(directory, "${keyFor(id)}.", ROLLBACK_SUFFIX)
                    backup = b
                    if (!cache.safeMoveReplacing(dest, b)) {
                        throw IOException("could not stage previous cache file for rollback")
                    }
                    backupHoldsPrevious = true
                }
                else -> throw IOException("existing destination is not a safe private file")
            }
            val partInfo = cache.safeFileIdentity(part, plan.bytes)
                ?: throw IOException("staged part changed before move")
            if (plan.partIdentity != null && !partInfo.matches(plan.partIdentity)) {
                throw IOException("staged part identity changed before move")
            }
            beforeCommitMove?.invoke()
            if (!cache.safeMoveReplacing(part, dest)) {
                throw IOException("could not atomically commit staged part")
            }
            destInstalled = true
            val installedInfo = cache.safeFileIdentity(dest, plan.bytes)
                ?: throw IOException("committed cache file identity unavailable")
            if (!installedInfo.matches(partInfo) ||
                (plan.partIdentity != null && !installedInfo.matches(plan.partIdentity))
            ) {
                throw IOException("committed cache file identity changed during move")
            }
            committedIdentity = installedInfo
            disownPart(part)
        } catch (t: Throwable) {
            if (destInstalled) cache.safeDeleteFile(dest)
            if (backup != null) {
                val backupPath = backup!!
                if (backupHoldsPrevious) {
                    val restored = runCatching { cache.safeMoveReplacing(backupPath, dest) }.getOrDefault(false)
                    if (!restored) {
                        xlog("downloads: move rollback failed (${t::class.simpleName})")
                    } else if (cache.inspectPathState(backupPath) == CachePathState.PRESENT &&
                        cache.inspectPathState(dest) == CachePathState.PRESENT
                    ) {
                        cache.safeDeleteFile(backupPath)
                    }
                } else {
                    cache.safeDeleteFile(backupPath)
                }
            }
            deleteOwnedPart(part)
            xlog("downloads: staged move failed (${t::class.simpleName})")
            synchronized(handleLock) { validatedRows.remove(id) }
            setFolderIssueLockedNoPublish(plan.rootGen, SaveIssue.IO)
            publishLocked()
            return TrackOutcome.Failed
        }
        val newRow = Download(
            song = plan.song,
            bytes = plan.bytes,
            manual = plan.manual,
            format = plan.format,
            source = plan.source,
        )
        db.saved[id] = newRow
        val generationChange = synchronized(handleLock) {
            val old = fileGeneration[id]
            val next = ++generationCounter
            fileGeneration[id] = next
            old to next
        }
        val previousGeneration = generationChange.first
        val newGeneration = generationChange.second
        try {
            saveIndexLocked()
        } catch (t: Throwable) {
            if (existingRow == null) db.saved.remove(id) else db.saved[id] = existingRow
            var restored = false
            if (backup != null && backupHoldsPrevious) {
                val backupPath = backup!!
                val moved = runCatching { cache.safeMoveReplacing(backupPath, dest) }.getOrDefault(false)
                if (moved || (cache.inspectPathState(backupPath) == CachePathState.MISSING &&
                        cache.isSafeRegularFile(dest))
                ) {
                    restored = true
                }
                if (!restored) {
                    // Keep the rollback file for startup recovery, never delete the only good manual copy.
                    xlog("downloads: rollback backup left for recovery")
                }
            } else {
                cache.safeDeleteFile(dest)
                if (backup != null) cache.safeDeleteFile(backup!!)
            }
            synchronized(handleLock) {
                if (previousGeneration == null) fileGeneration.remove(id) else fileGeneration[id] = previousGeneration
                if (fromPending && pr != null && pendingReplace[id] === pr) pendingReplace.remove(id)
                validatedRows.remove(id)
                if (rootGeneration == plan.rootGen && !closed) folderIssue = SaveIssue.IO
            }
            publishLocked()
            xlog("downloads: index persist failed after replacement (${t::class.simpleName})")
            return TrackOutcome.Failed
        }
        if (backup != null) {
            val backupPath = backup!!
            if (cache.safeDeleteFile(backupPath)) {
                // deleted committed old copy
            } else if (backupHoldsPrevious) {
                registerPendingTrash(backupPath)
            }
        }
        val finalIdentity = committedIdentity
        if (finalIdentity != null) {
            synchronized(handleLock) {
                validatedRows[id] = ValidatedRow(rowFingerprint(newRow), newGeneration, finalIdentity)
            }
        }
        return TrackOutcome.Saved(newRow.bytes)
    }

    private fun verifyPendingFile(id: String, pending: PendingDelete): PendingFileCheck {
        val dest = fileFor(id)
        val lease = when (val pin = cache.pinVerifiedResult(dest, pending.row.bytes)) {
            is CachePinResult.Pinned -> pin.lease
            CachePinResult.Missing, CachePinResult.Invalid, CachePinResult.Unsafe -> return PendingFileCheck.NonIntact
            CachePinResult.Indeterminate -> return PendingFileCheck.Indeterminate
        }
        return try {
            val expected = pending.row.format ?: legacyWebmFormat()
            val check = validateLease(lease, pending.row.bytes, expected, activeMask)
            if (!lease.stillCurrent()) return PendingFileCheck.NonIntact
            val format = when (check) {
                is CachedInspectResult.Valid -> check.format
                is CachedInspectResult.Failed ->
                    if (check.reason.isTemporarilyUnsupported) normalizeStoredAudioFormat(expected) ?: expected else null
            } ?: return PendingFileCheck.NonIntact
            PendingFileCheck.Intact(
                PendingVerification(
                    format = format,
                    identity = lease.identity,
                    validated = check is CachedInspectResult.Valid,
                ),
            )
        } finally {
            lease.close()
        }
    }

    // ---- staging transfers ----------------------------------------------------------------------------------

    private suspend fun stageAttempt(
        id: String,
        limit: Long,
        quality: Quality,
        authorize: () -> Boolean,
        revalidateAttempt: suspend () -> Boolean,
    ): Staged? =
        if (downloadDetailedAuthorized != null || downloadDetailed != null) {
            stageDetailed(id, limit, quality, authorize, revalidateAttempt)
        } else {
            stageLegacy(id, limit, authorize)
        }

    private suspend fun stageDetailed(
        id: String,
        limit: Long,
        quality: Quality,
        authorize: () -> Boolean,
        revalidateAttempt: suspend () -> Boolean,
    ): Staged? {
        val guarded = downloadDetailedAuthorized
        val legacy = downloadDetailed
        if (guarded == null && legacy == null) return null
        val exclude = HashSet<FileIdentity>()
        var firstExcluded: FileIdentity? = null
        var attempt = 1
        while (attempt <= 2) {
            // Before a representation retry, revalidate current consent, root access and validated index generation.
            if (attempt > 1) {
                if (!revalidateAttempt()) return null
            } else if (!authorize()) {
                return null
            }
            val tmp = try {
                if (!cache.rootStillBound()) return null
                Files.createTempFile(directory, "${keyFor(id)}.", PART_SUFFIX)
            } catch (_: Throwable) {
                return null
            }
            ownPart(tmp)
            var owned = true
            try {
                var total = 0L
                var result: DownloadedStream? = null
                var failure: Throwable? = null
                try {
                    FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                        if (!authorize()) return null
                        val writeChunk: (ByteArray, Int) -> Unit = { buf, count ->
                            if (count < 0 || count > buf.size || total + count > limit) {
                                throw IOException("download exceeded its byte limit")
                            }
                            val bb = ByteBuffer.wrap(buf, 0, count)
                            while (bb.hasRemaining()) ch.write(bb)
                            total += count
                        }
                        result = if (guarded != null) {
                            guarded(id, quality, limit, exclude.toSet(), authorize, writeChunk)
                        } else {
                            legacy!!.invoke(id, quality, limit, exclude.toSet(), writeChunk)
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
                val maskNow = activeMask
                val validation = validatePinned(tmp, total, stream.format, maskNow)
                if (validation !is PinnedInspection.Inspected) return null
                val check = validation.check
                val verifiedIdentity = validation.identity
                if (check is CachedInspectResult.Valid) {
                    if (cache.safeFileIdentity(tmp, total)?.matches(verifiedIdentity) != true) return null
                    owned = false
                    return Staged(tmp, total, check.format, "network", check.evidence, verifiedIdentity)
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
                if (owned) deleteOwnedPart(tmp)
            }
        }
        return null
    }

    private suspend fun stageLegacy(id: String, limit: Long, authorize: () -> Boolean): Staged? {
        if (!authorize()) return null
        val tmp = try {
            if (!cache.rootStillBound()) return null
            Files.createTempFile(directory, "${keyFor(id)}.", PART_SUFFIX)
        } catch (_: Throwable) {
            return null
        }
        ownPart(tmp)
        var owned = true
        try {
            var total = 0L
            val written = try {
                FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                    if (!authorize()) return null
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
            val expected = legacyWebmFormat()
            val validation = validatePinned(tmp, written, expected, activeMask)
            if (validation !is PinnedInspection.Inspected) return null
            val check = validation.check as? CachedInspectResult.Valid ?: return null
            val verifiedIdentity = validation.identity
            if (cache.safeFileIdentity(tmp, written)?.matches(verifiedIdentity) != true) return null
            owned = false
            return Staged(tmp, written, check.format, "network", check.evidence, verifiedIdentity)
        } finally {
            if (owned) deleteOwnedPart(tmp)
        }
    }

    // ---- smart refresh / retention --------------------------------------------------------------------------

    private fun startSmartRefresh() {
        if (closed || _initState.value == DownloadsInitState.FAILED) return
        val smartGen: Long
        val rootGen: Long
        val rankGen: Long
        synchronized(handleLock) {
            if (closed) return
            smartGen = smartGeneration
            rootGen = rootGeneration
            rankGen = rankGeneration
        }
        cancelTracked { it.kind == JobKind.REFRESH_SMART }
        launchTracked(
            JobKind.REFRESH_SMART,
            rootGen = rootGen,
            smart = true,
            smartGen = smartGen,
        ) {
            if (!awaitReady()) return@launchTracked
            try {
                runSmartRefresh(smartGen, rootGen, rankGen)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                xlog("downloads: smart refresh failed (${t::class.simpleName})")
            }
        }
    }

    private suspend fun runSmartRefresh(smartGen: Long, rootGen: Long, rankGen: Long) {
        val now = nowMs()
        data class Snapshot(
            val smartOn: Boolean,
            val target: Long,
            val ranked: List<SmartRankedSong>,
            val smartIds: Set<String>,
            val trimmedOrder: List<String>,
        )
        val snapshot = lock.withLock {
            if (closed) return@withLock null
            val oldPlays = LinkedHashMap(db.plays)
            val pruned = pruneExpiredPlays(db.plays, now)
            if (pruned != db.plays) {
                db.plays.clear()
                db.plays.putAll(pruned)
                try {
                    saveIndexLocked()
                } catch (t: Throwable) {
                    db.plays.clear()
                    db.plays.putAll(oldPlays)
                    xlog("downloads: plays prune persist failed (${t::class.simpleName})")
                }
            }
            val pinned = db.saved.filterValues { it.manual }.keys
            val smartIds = db.saved.filterValues { !it.manual }.keys
            val ranked = rankSmartSongs(db.plays, pinned, now, smartIds)
            Snapshot(
                smartOn = db.smart,
                target = effectiveBudgetLocked(),
                ranked = ranked,
                smartIds = smartIds,
                trimmedOrder = orderExistingSmartForTrim(db.plays, smartIds, now),
            )
        } ?: return
        if (snapshot.smartOn) {
            runSmartOn(snapshot.target, snapshot.ranked, smartGen, rootGen, rankGen)
        } else {
            runSmartOffTrim(snapshot.target, snapshot.trimmedOrder, snapshot.smartIds, smartGen, rootGen, rankGen)
        }
    }

    private suspend fun runSmartOn(
        target: Long,
        ranked: List<SmartRankedSong>,
        smartGen: Long,
        rootGen: Long,
        rankGen: Long,
    ) {
        val cap = smartTrackCap(target)
        var remaining = target
        val keep = LinkedHashSet<String>()
        for (entry in ranked) {
            currentCoroutineContext().ensureActive()
            val song = entry.song
            val id = song.videoId
            val stale = synchronized(handleLock) {
                closed || smartGeneration != smartGen || rankGeneration != rankGen || rootGeneration != rootGen
            }
            if (stale) return
            if (keep.size >= cap) break
            if (remaining <= 0L) break
            val existing = lock.withLock { if (closed) null else db.saved[id] }
            if (existing != null && existing.manual) continue
            if (existing != null && !existing.manual && existing.bytes > remaining) {
                // Existing smart copy no longer fits the reduced target; skip without a scan/network attempt.
                continue
            }
            val outcome = saveTrack(song, manual = false, budget = remaining, rootGenForCheck = rootGen, smartGen = smartGen)
            val staleAfter = synchronized(handleLock) {
                closed || smartGeneration != smartGen || rankGeneration != rankGen || rootGeneration != rootGen
            }
            if (staleAfter) return
            if (outcome is TrackOutcome.Saved) {
                keep.add(id)
                remaining = (remaining - outcome.bytes).coerceAtLeast(0L)
            }
            // Failed/Deferred: remaining bytes unchanged; continue so smaller later candidates may still fit.
        }
        val finalStale = synchronized(handleLock) {
            closed || smartGeneration != smartGen || rankGeneration != rankGen || rootGeneration != rootGen
        }
        if (finalStale) return
        lock.withLock {
            if (closed || smartGeneration != smartGen || rankGeneration != rankGen || !db.smart) return@withLock
            val drop = db.saved.filterValues { !it.manual }.keys.filterNot { it in keep }
            if (drop.isNotEmpty()) {
                dropSmartRowsLocked(drop)
            }
            publishLocked()
        }
    }

    private suspend fun runSmartOffTrim(
        target: Long,
        trimmedOrder: List<String>,
        smartIds: Set<String>,
        smartGen: Long,
        rootGen: Long,
        rankGen: Long,
    ) {
        val stale = synchronized(handleLock) {
            closed || smartGeneration != smartGen || rankGeneration != rankGen || rootGeneration != rootGen
        }
        if (stale) return
        val rows = lock.withLock { if (closed) emptyMap() else db.saved.filterValues { !it.manual }.toMap() }
        val cap = smartTrackCap(target)
        var remaining = target
        val keep = LinkedHashSet<String>()
        for (id in trimmedOrder) {
            if (keep.size >= cap) break
            val row = rows[id] ?: continue
            if (row.bytes <= remaining) {
                keep.add(id)
                remaining -= row.bytes
            }
        }
        for (id in smartIds) {
            if (id in rows && id !in trimmedOrder) {
                val row = rows[id] ?: continue
                if (keep.size < cap && row.bytes <= remaining) {
                    keep.add(id)
                    remaining -= row.bytes
                }
            }
        }
        val drop = rows.keys.filterNot { it in keep }
        if (drop.isEmpty()) return
        lock.withLock {
            if (closed || smartGeneration != smartGen || rankGeneration != rankGen || rootGeneration != rootGen || db.smart) {
                return@withLock
            }
            dropSmartRowsLocked(drop)
            publishLocked()
        }
    }

    private fun dropSmartRowsLocked(ids: List<String>) {
        val dropped = ArrayList<DroppedRow>()
        val oldGroups = db.groups.toMap()
        val markedRemoving = ArrayList<String>()
        var mutated = false
        try {
            for (id in ids) {
                val row = db.saved[id] ?: continue
                if (row.manual) continue
                synchronized(handleLock) { idGenerations[id] = ++idGenerationCounter }
                // Cancel any superseded deferred replacement for a dropped smart id.
                val pr = synchronized(handleLock) { pendingReplace.remove(id) }
                if (pr != null) deleteOwnedPart(pr.plan.part)
                // Register and reserve pending deletion atomically with the active-reader check: a last close
                // during persistence must neither delete early nor miss the newly installed pending record.
                val pd = synchronized(handleLock) {
                    if ((activeHandles[id] ?: 0) > 0) {
                        val gen = fileGeneration.getOrPut(id) { ++generationCounter }
                        PendingDelete(row, gen).also {
                            pendingDelete[id] = it
                            pendingDeleteReservations[id] = it
                        }
                    } else {
                        removingIds.add(id)
                        markedRemoving.add(id)
                        null
                    }
                }
                if (pd != null) {
                    db.saved.remove(id)
                    dropped.add(DroppedRow(id, row, null, pd))
                    mutated = true
                } else {
                    val dest = fileFor(id)
                    var trash: Path? = null
                    when (cache.inspectPathState(dest)) {
                        CachePathState.MISSING -> Unit
                        CachePathState.INDETERMINATE -> {
                            xlog("downloads: smart drop refused indeterminate file presence")
                            continue
                        }
                        CachePathState.PRESENT -> {
                            if (!cache.isSafeRegularFile(dest)) {
                                xlog("downloads: smart drop refused unsafe file")
                                continue
                            }
                            if (!cache.rootStillBound()) {
                                xlog("downloads: smart drop root is not current")
                                continue
                            }
                            val t = Files.createTempFile(directory, "${keyFor(id)}.", REMOVE_SUFFIX)
                            try {
                                moveReplacingAtomic(dest, t)
                            } catch (t2: Throwable) {
                                cache.safeDeleteFile(t)
                                xlog("downloads: smart drop file move failed (${t2::class.simpleName})")
                                continue
                            }
                            trash = t
                        }
                    }
                    db.saved.remove(id)
                    dropped.add(DroppedRow(id, row, trash, null))
                    mutated = true
                }
            }
            if (!mutated) return
            db.groups.replaceAll { _, list -> list.copy(ids = list.ids.filter { it in db.saved }.distinct()) }
            db.groups.entries.removeAll { it.value.ids.isEmpty() }
            saveIndexLocked()
        } catch (t: Throwable) {
            for (d in dropped.asReversed()) {
                db.saved[d.id] = d.row
                if (d.pending != null) {
                    synchronized(handleLock) {
                        if (pendingDelete[d.id] === d.pending) pendingDelete.remove(d.id)
                        if (pendingDeleteReservations[d.id] === d.pending) pendingDeleteReservations.remove(d.id)
                    }
                }
                if (d.trash != null) {
                    runCatching {
                        val dest = fileFor(d.id)
                        if (cache.inspectPathState(dest) == CachePathState.MISSING) {
                            cache.safeMoveReplacing(d.trash, dest)
                        }
                    }
                }
            }
            db.groups.clear()
            db.groups.putAll(oldGroups)
            xlog("downloads: smart drop persist failed (${t::class.simpleName})")
            return
        } finally {
            if (markedRemoving.isNotEmpty()) {
                synchronized(handleLock) { removingIds.removeAll(markedRemoving.toSet()) }
            }
        }
        // Persistence succeeded: only now release deletion eligibility for deferred evictions.
        for (d in dropped) {
            val pending = d.pending ?: continue
            releasePendingDeleteReservation(d.id, pending, deleteIfIdle = true)
        }
        for (d in dropped) {
            if (d.trash != null) {
                if (deleteFileRaw(d.trash)) Unit else registerPendingTrash(d.trash)
            }
            synchronized(handleLock) {
                validatedRows.remove(d.id)
                if (d.pending == null) fileGeneration.remove(d.id)
            }
        }
    }

    private class DroppedRow(
        val id: String,
        val row: Download,
        val trash: Path?,
        val pending: PendingDelete?,
    )

    // ---- removal --------------------------------------------------------------------------------------------

    private enum class RemoveResult { Ok, IoError }

    private suspend fun performRemove(id: String): RemoveResult {
        var result = RemoveResult.Ok
        var markedRemoving = false
        try {
            lock.withLock {
                if (closed) return@withLock
                val entry = db.saved[id]
                if (entry == null) {
                    // Idempotent cleanup of stale plays and group membership for an already missing id.
                    val oldGroups = LinkedHashMap(db.groups)
                    val oldPlay = db.plays[id]
                    db.plays.remove(id)
                    val bid = id
                    db.groups.replaceAll { _, list -> list.copy(ids = list.ids.filter { it != bid }) }
                    db.groups.entries.removeAll { it.value.ids.isEmpty() }
                    val changed = oldPlay != null || db.groups != oldGroups
                    if (changed) {
                        try {
                            saveIndexLocked()
                        } catch (t: Throwable) {
                            if (oldPlay != null) db.plays[id] = oldPlay
                            db.groups.clear()
                            db.groups.putAll(oldGroups)
                            xlog("downloads: stale remove cleanup persist failed (${t::class.simpleName})")
                            result = RemoveResult.IoError
                            return@withLock
                        }
                        publishLocked()
                    }
                    return@withLock
                }
                // Register and reserve pending deletion atomically with the active-reader check: a last close
                // during persistence must neither delete early nor miss the newly installed pending record.
                val pd = synchronized(handleLock) {
                    if ((activeHandles[id] ?: 0) > 0) {
                        val gen = fileGeneration.getOrPut(id) { ++generationCounter }
                        PendingDelete(entry, gen).also {
                            pendingDelete[id] = it
                            pendingDeleteReservations[id] = it
                        }
                    } else {
                        removingIds.add(id)
                        markedRemoving = true
                        null
                    }
                }
                if (pd != null) {
                    // Hide row/group membership at durable index commit; keep the full row for resurrection through
                    // the last close and defer physical deletion to the exact pending generation.
                    val oldGroups = LinkedHashMap(db.groups)
                    val oldPlay = db.plays[id]
                    db.saved.remove(id)
                    db.plays.remove(id)
                    val bid = id
                    db.groups.replaceAll { _, list -> list.copy(ids = list.ids.filter { it != bid }) }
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
                            if (pendingDeleteReservations[id] === pd) pendingDeleteReservations.remove(id)
                        }
                        xlog("downloads: deferred remove persist failed (${t::class.simpleName})")
                        result = RemoveResult.IoError
                        return@withLock
                    }
                    synchronized(handleLock) { validatedRows.remove(id) }
                    // Persistence succeeded: release deletion eligibility (and delete now if already drained).
                    releasePendingDeleteReservation(id, pd, deleteIfIdle = true)
                    publishLocked()
                    xlog("downloads: removed ${entry.song.videoId} (deferred)")
                    return@withLock
                }
                // No active reader: move the file aside atomically, persist the removal, then drop the trash. A
                // persist failure restores both the row and the original file; a move failure keeps the row reachable.
                val dest = fileFor(id)
                var trash: Path? = null
                when (cache.inspectPathState(dest)) {
                    CachePathState.MISSING -> Unit
                    CachePathState.INDETERMINATE -> {
                        xlog("downloads: removal refused indeterminate file presence")
                        result = RemoveResult.IoError
                        return@withLock
                    }
                    CachePathState.PRESENT -> {
                        if (!cache.isSafeRegularFile(dest)) {
                            xlog("downloads: removal refused unsafe file")
                            result = RemoveResult.IoError
                            return@withLock
                        }
                        if (!cache.rootStillBound()) {
                            xlog("downloads: removal root is not current")
                            result = RemoveResult.IoError
                            return@withLock
                        }
                        try {
                            val t = Files.createTempFile(directory, "${keyFor(id)}.", REMOVE_SUFFIX)
                            trash = t
                            moveReplacingAtomic(dest, t)
                        } catch (t: Throwable) {
                            trash?.let { cache.safeDeleteFile(it) }
                            xlog("downloads: file delete move failed (${t::class.simpleName})")
                            result = RemoveResult.IoError
                            return@withLock
                        }
                    }
                }
                val oldGroups = LinkedHashMap(db.groups)
                val oldPlay = db.plays[id]
                db.saved.remove(id)
                db.plays.remove(id)
                val bid = id
                db.groups.replaceAll { _, list -> list.copy(ids = list.ids.filter { it != bid }) }
                db.groups.entries.removeAll { it.value.ids.isEmpty() }
                try {
                    saveIndexLocked()
                } catch (t: Throwable) {
                    db.saved[id] = entry
                    if (oldPlay != null) db.plays[id] = oldPlay else db.plays.remove(id)
                    db.groups.clear()
                    db.groups.putAll(oldGroups)
                    if (trash != null) {
                        runCatching {
                            if (cache.inspectPathState(dest) == CachePathState.MISSING) {
                                cache.safeMoveReplacing(trash, dest)
                            }
                        }
                    }
                    xlog("downloads: remove persist failed (${t::class.simpleName})")
                    result = RemoveResult.IoError
                    return@withLock
                }
                if (trash != null) {
                    if (deleteFileRaw(trash)) Unit else registerPendingTrash(trash)
                }
                synchronized(handleLock) {
                    if (!pendingDelete.containsKey(id)) fileGeneration.remove(id)
                    validatedRows.remove(id)
                }
                publishLocked()
                xlog("downloads: removed ${entry.song.videoId}")
            }
        } finally {
            if (markedRemoving) synchronized(handleLock) { removingIds.remove(id) }
        }
        if (result != RemoveResult.Ok) reportIo()
        return result
    }

    // ---- companion ------------------------------------------------------------------------------------------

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
        private const val MAX_INDEX_READ_BYTES = 64L * 1024 * 1024
        private const val MIN_LIMIT_HINT_BYTES = 1L * 1024 * 1024
        private const val ROLLBACK_SUFFIX = ".rollback"
        private const val REMOVE_SUFFIX = ".remove"
        private const val MAX_DELETE_RETRIES = 7
        private const val DELETE_RETRY_BASE_MS = 50L

        private val LOCAL_CACHED_KINDS = setOf(WAV, FLAC, MP3, ADTS_LC, OGG_OPUS, OGG_VORBIS)

        /** Builds the production store backed by the shared InnerTube/HTTP stack and the xcore playback path. */
        internal fun create(
            profileDir: Path,
            yt: InnerTube,
            http: io.ktor.client.HttpClient,
            qualityProvider: () -> Quality,
            toast: (String) -> Unit,
            maskProvider: () -> Int = { WEBM_OPUS },
            probe: ((Path, Long) -> CachedAudioProbe)? = null,
            onDecoderRuntimeFailure: ((AudioFormat) -> Unit)? = null,
            legacyWebmOnly: Boolean = false,
            folderSettings: DesktopFolderSettings? = null,
            scanner: DesktopMusicFolderScanner = DesktopMusicFolderScanner(),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
            monoNowMs: () -> Long = { System.nanoTime() / 1_000_000L },
            localTrackCreator: (AudioEngine, Path, Long, Int) -> AudioTrack = { engine, file, bytes, kind ->
                createCachedAudioTrack(engine, file, bytes, kind)
            },
            /** Non-redirecting/no-retry transport for consent-bound CDN GETs; ordinary playback keeps [http]. */
            consentHttp: io.ktor.client.HttpClient = http,
        ): DesktopDownloads = DesktopDownloads(
            profileDir = profileDir,
            downloadAudio = { videoId, quality, maxBytes, write ->
                downloadTrackAudio(
                    yt, http, videoId, quality, maxBytes,
                    writeChunk = write, transferHttp = consentHttp,
                )
            },
            qualityProvider = qualityProvider,
            toast = toast,
            // Production create always uses the detailed adapter so identity/format/refusal restart is available.
            downloadDetailed = { videoId, quality, maxBytes, exclude, write ->
                downloadTrackAudioDetailed(
                    yt, http, videoId, quality, maxBytes, exclude,
                    transferHttp = consentHttp, writeChunk = write,
                )
            },
            downloadDetailedAuthorized = { videoId, quality, maxBytes, exclude, authorize, write ->
                downloadTrackAudioDetailed(
                    yt, http, videoId, quality, maxBytes, exclude,
                    transferHttp = consentHttp, authorize = authorize, writeChunk = write,
                )
            },
            maskProvider = maskProvider,
            cachedProbe = probe,
            onDecoderRuntimeFailure = onDecoderRuntimeFailure,
            legacyWebmOnly = legacyWebmOnly,
            folderSettings = folderSettings,
            scanner = scanner,
            ioDispatcher = ioDispatcher,
            monoNowMs = monoNowMs,
            localTrackCreator = localTrackCreator,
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
