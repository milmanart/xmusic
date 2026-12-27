package win.milmanart.xmusic.app.update

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.app.PlaybackService
import win.milmanart.xmusic.app.XMusicApp
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.ResumePoint
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.update.State as UpdateState
import win.milmanart.xmusic.update.UpdateControl
import win.milmanart.xmusic.update.UpdateUi
import win.milmanart.xmusic.xlog
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.security.MessageDigest

/** The APK feed of the Android app. Nothing there is trusted before [parseVerified]. */
private const val FEED = "https://xmusic.milmanart.win/updates/android/"
/** The pinned Ed25519 key of the feed (hex, 32 bytes). */
internal const val FEED_PUBLIC_KEY_HEX = "937a2a4a0086e3065dd197e9a7e91f88c8e116217147328d9abaf5c6306263dd"
private const val PUBLIC_KEY_HEX = FEED_PUBLIC_KEY_HEX
/** SHA-256 of the release signing certificate: only an APK signed with it may update itself. */
private const val RELEASE_CERT_SHA256 = "803ed5af8d5442ace1084252e6a8725198a3a3cd6afada559786ddafa1971ff8"

private const val START_DELAY_MS = 3_000L
private const val CHECK_EVERY_MS = 4 * 60 * 60 * 1000L
private const val FOREGROUND_GAP_MS = 60_000L
private const val AUTO_CHECK_GAP_MS = 15_000L
private const val MANIFEST_TIMEOUT_MS = 15_000L
private const val APK_SOCKET_TIMEOUT_MS = 30_000L
private const val INSTALL_STATUS_TIMEOUT_MS = 180_000L
private const val MAX_MANIFEST_BYTES = 64 * 1024
private const val MAX_SIG_BYTES = 4 * 1024
private const val DIR = "updates"

private val ERR_DOWNLOAD: String get() = tr("Не удалось скачать обновление", "Could not download the update")
private val ERR_DAMAGED: String get() = tr("Файл обновления повреждён", "The update file is damaged")
private val ERR_FOREIGN: String get() = tr(
    "Обновление не подходит для этого устройства",
    "This update isn't for this device",
)
private val ERR_INSTALL: String get() = tr("Не удалось установить обновление", "Could not install the update")

internal const val ACTION_INSTALL_STATUS = "win.milmanart.xmusic.app.update.INSTALL_STATUS"
private const val EXTRA_UPDATE_VERSION = "win.milmanart.xmusic.app.update.VERSION"

/** A failure whose message is short, Russian and safe to show in the card. */
private class UpdateError(message: String) : Exception(message)

/**
 * In-app updates (U1), the Android side: the check loop, the download and its checks, the install session and the
 * playback point that survives the APK being replaced. One instance lives in [XMusicApp]; the UI only reads [ui].
 *
 * Nothing is offered unless the running APK is signed with the release key, so a debug build never talks to the feed.
 */
class Updater(context: Context) : UpdateControl {
    private val app: Context = context.applicationContext
    private val pm: PackageManager = app.packageManager
    private val pkg: String = app.packageName
    private val versionName: String = runCatching { pm.getPackageInfo(pkg, 0).versionName }.getOrNull().orEmpty()
    private val userAgent = "xMusic/$versionName (android)"

    private val _ui = MutableStateFlow(UpdateUi())
    override val ui: StateFlow<UpdateUi> = _ui.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashLogger("updates"))
    // Dedicated client for the feed: no cache, nothing on disk, and it is only built when a check really runs (a
    // debug build never gets here). The engine is the one on the classpath — the OkHttp engine that :shared ships.
    private val http by lazy {
        HttpClient {
            install(HttpTimeout) {
                connectTimeoutMillis = MANIFEST_TIMEOUT_MS
                requestTimeoutMillis = MANIFEST_TIMEOUT_MS
                socketTimeoutMillis = MANIFEST_TIMEOUT_MS
            }
            expectSuccess = false
        }
    }

    /** Rule 4: only our release-signed APK updates itself (a debug build is signed with the debug key). */
    val releaseSigned: Boolean = runCatching { isReleaseSigned(pm.getPackageInfo(pkg, signatureFlags)) }
        .getOrDefault(false)

    // UI transitions and installer callbacks run on Main. Network and file work stay on IO.
    private var foreground: WeakReference<Activity>? = null
    private var manifest: UpdateManifest? = null
    private var verified: File? = null
    private var busy = false
    private var awaitingPermission = false
    private var started = false
    private var lastCheckAt = 0L
    private var checkingInProgress = false
    private var installGeneration = 0L
    private var activeSessionId: Int? = null
    private var pendingConfirmation: Intent? = null

    /** Called once from [XMusicApp.onCreate]. */
    fun start() {
        if (started) return
        started = true
        if (!releaseSigned) {
            xlog("update: disabled (not release-signed)")
            return
        }
        cleanCache()
        // The app-start check is the delayed one below; the first onResume must not pull it forward.
        lastCheckAt = Platform.nowMs()
        scope.launch {
            delay(START_DELAY_MS)
            while (isActive) {
                check(userInitiated = false)
                delay(CHECK_EVERY_MS)
            }
        }
    }

    override fun checkNow(userInitiated: Boolean) {
        if (!releaseSigned) {
            if (userInitiated) {
                val msg = tr("Доступно только в релизной сборке", "Only available in the release build")
                _ui.update { it.copy(checkMessage = msg) }
            }
            return
        }
        if (!userInitiated && Platform.nowMs() - lastCheckAt < AUTO_CHECK_GAP_MS) return
        if (checkingInProgress && userInitiated) {
            _ui.update { it.copy(checking = true) }
            return
        }
        scope.launch { check(userInitiated) }
    }

    fun onForeground(activity: Activity) {
        foreground = WeakReference(activity)
        if (!releaseSigned) return
        val m = manifest
        if (!busy && awaitingPermission && canInstall() && m != null) {
            beginInstall(m)
        }
        if (Platform.nowMs() - lastCheckAt >= FOREGROUND_GAP_MS) scope.launch { check(userInitiated = false) }
    }

    fun onBackground(activity: Activity) {
        if (foreground?.get() === activity) foreground = null
    }

    override fun install() {
        val confirmation = pendingConfirmation
        if (confirmation != null) {
            launchConfirmation(confirmation)
            return
        }
        if (busy) return
        val m = manifest ?: return
        if (!canInstall()) {
            requestPermission(m)
            return
        }
        beginInstall(m)
    }

    private fun beginInstall(m: UpdateManifest) {
        installGeneration++
        awaitingPermission = false
        busy = true
        _ui.value = UpdateUi(UpdateState.DOWNLOADING, m.version, m.notes, notesEn = m.notesEn)
        xlog("update: ${m.version} install requested")
        scope.launch {
            try {
                val apk = prepared(m)
                verified = apk
                if (!canInstall()) {
                    busy = false
                    requestPermission(m)
                    return@launch
                }
                commit(apk, m)
            } catch (e: CancellationException) {
                busy = false
                throw e
            } catch (e: Throwable) {
                busy = false
                fail(m, e)
            }
        }
    }

    // ---- checking ----

    private suspend fun check(userInitiated: Boolean = false) {
        if (busy || awaitingPermission || checkingInProgress) return
        val generation = installGeneration
        checkingInProgress = true
        lastCheckAt = Platform.nowMs()
        _ui.update { it.copy(checking = true, checkMessage = if (userInitiated) null else it.checkMessage) }
        try {
            val (m, installed) = withContext(Dispatchers.IO) {
                fetch() to longVersionCode(pm.getPackageInfo(pkg, 0))
            }
            if (busy || awaitingPermission || generation != installGeneration) return
            val next = m.takeIf { offer(it, installed, Build.VERSION.SDK_INT) }
            manifest = next
            _ui.value = if (next == null) {
                UpdateUi(
                    checkMessage = if (userInitiated) {
                        tr("Установлена последняя версия", "The latest version is installed")
                    } else {
                        null
                    },
                )
            } else {
                val cur = _ui.value
                if (cur.state == UpdateState.ERROR && cur.version == next.version && !userInitiated) {
                    cur.copy(notes = next.notes, notesEn = next.notesEn)
                } else {
                    UpdateUi(UpdateState.AVAILABLE, next.version, next.notes, notesEn = next.notesEn)
                }
            }
            if (next != null) xlog("update: ${next.version} available ($installed -> ${next.versionCode})")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            xlog("update: check failed (${e.javaClass.simpleName})")
            if (!busy && !awaitingPermission && generation == installGeneration && userInitiated) {
                _ui.update {
                    val msg = (e as? UpdateError)?.message
                        ?: tr("Не удалось проверить обновление", "Could not check for updates")
                    it.copy(checkMessage = msg)
                }
            }
        } finally {
            checkingInProgress = false
            _ui.update { it.copy(checking = false) }
        }
    }

    private suspend fun fetch(): UpdateManifest {
        val raw = getBytes(FEED + "latest.json", MAX_MANIFEST_BYTES)
        val sig = String(getBytes(FEED + "latest.json.sig", MAX_SIG_BYTES), Charsets.UTF_8)
        return parseVerified(raw, sig, PUBLIC_KEY_HEX)
            ?: throw UpdateError(
                tr(
                    "Подпись описания обновления не прошла проверку",
                    "The update manifest signature did not verify",
                ),
            )
    }

    /** A small feed file: streamed so a wrong server can never hand us more than [limit] bytes (or a huge header). */
    private suspend fun getBytes(url: String, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        http.prepareGet(url) {
            header(HttpHeaders.UserAgent, userAgent)
            timeout {
                connectTimeoutMillis = MANIFEST_TIMEOUT_MS
                requestTimeoutMillis = MANIFEST_TIMEOUT_MS
                socketTimeoutMillis = MANIFEST_TIMEOUT_MS
            }
        }.execute { response ->
            if (response.status.value !in 200..299) throw UpdateError(ERR_DOWNLOAD)
            val length = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (length != null && length > limit) throw UpdateError(ERR_DOWNLOAD)
            val body = response.bodyAsChannel()
            val buf = ByteArray(8 * 1024)
            while (true) {
                val n = body.readAvailable(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                // Stop reading one byte past the limit instead of trusting the header.
                if (out.size() + n > limit) throw UpdateError(ERR_DOWNLOAD)
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    // ---- download and checks ----

    /** The verified APK: one downloaded a moment ago, or a fresh one. */
    private suspend fun prepared(m: UpdateManifest): File = withContext(Dispatchers.IO) {
        verified?.let { if (it.isFile && checkFile(it, m.size, m.sha256)) return@withContext it }
        download(m)
    }

    /** Rule 7: into `cacheDir/updates/<file>.part`, then size, SHA-256 and the archive's own signature. */
    private suspend fun download(m: UpdateManifest): File {
        val dir = File(app.cacheDir, DIR).apply { mkdirs() }
        val part = File(dir, m.file + ".part")
        part.delete()
        try {
            http.prepareGet(FEED + m.file) {
                header(HttpHeaders.UserAgent, userAgent)
                timeout {
                    connectTimeoutMillis = MANIFEST_TIMEOUT_MS
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS  // a large APK may take as long as it takes
                    socketTimeoutMillis = APK_SOCKET_TIMEOUT_MS
                }
            }.execute { response ->
                if (response.status.value !in 200..299) throw UpdateError(ERR_DOWNLOAD)
                val body = response.bodyAsChannel()
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    var pct = -1
                    while (true) {
                        val n = body.readAvailable(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        got += n
                        if (got > m.size) throw UpdateError(ERR_DAMAGED)
                        val p = (got * 100 / m.size).toInt()
                        if (p != pct) {
                            pct = p
                            _ui.update { it.copy(progress = p / 100f) }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
        if (!checkFile(part, m.size, m.sha256)) {
            part.delete()
            throw UpdateError(ERR_DAMAGED)
        }
        val apk = File(dir, m.file)
        apk.delete()
        if (!part.renameTo(apk)) {
            part.delete()
            throw UpdateError(ERR_DAMAGED)
        }
        if (!archiveMatches(apk, m)) {
            apk.delete()
            throw UpdateError(ERR_FOREIGN)
        }
        xlog("update: ${m.version} downloaded and verified (${m.size} bytes)")
        return apk
    }

    /** Same package, same version code and the release certificate inside the file itself. */
    private fun archiveMatches(apk: File, m: UpdateManifest): Boolean {
        val info = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, signatureFlags) }.getOrNull() ?: return false
        return info.packageName == pkg && longVersionCode(info) == m.versionCode && isReleaseSigned(info)
    }

    // ---- install ----

    private suspend fun commit(apk: File, m: UpdateManifest) {
        _ui.value = UpdateUi(UpdateState.INSTALLING, m.version, m.notes, notesEn = m.notesEn)
        saveResume()
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(m.size)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = withContext(Dispatchers.IO) { installer.createSession(params) }
        activeSessionId = id
        try {
            withContext(Dispatchers.IO) {
                installer.openSession(id).use { session ->
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    var copied = 0L
                    apk.inputStream().use { input ->
                        session.openWrite("base.apk", 0, m.size).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                copied += n
                                if (copied > m.size) throw UpdateError(ERR_DAMAGED)
                                out.write(buf, 0, n)
                                digest.update(buf, 0, n)
                            }
                            if (copied != m.size || digest.digest().toHex() != m.sha256) {
                                throw UpdateError(ERR_DAMAGED)
                            }
                            session.fsync(out)
                        }
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val callback = PendingIntent.getBroadcast(
                        app, id,
                        Intent(app, InstallReceiver::class.java).setAction(ACTION_INSTALL_STATUS)
                            .putExtra(EXTRA_UPDATE_VERSION, m.version),
                        flags,
                    )
                    session.commit(callback.intentSender)
                }
            }
        } catch (e: Exception) {
            activeSessionId = null
            runCatching { installer.abandonSession(id) }
            throw e
        }
        xlog("update: ${m.version} handed to PackageInstaller (session $id)")
        scope.launch {
            delay(INSTALL_STATUS_TIMEOUT_MS)
            if (activeSessionId == id && _ui.value.state == UpdateState.INSTALLING && pendingConfirmation == null) {
                val msg = tr(
                    "Android не ответил на запрос установки. Попробуй ещё раз.",
                    "Android did not answer the install request. Try again.",
                )
                finishInstall(UpdateState.ERROR, msg)
                runCatching { installer.abandonSession(id) }
            }
        }
    }

    private fun canInstall(): Boolean = pm.canRequestPackageInstalls()

    private fun requestPermission(m: UpdateManifest) {
        installGeneration++
        awaitingPermission = true
        _ui.value = UpdateUi(UpdateState.PERMISSION, m.version, m.notes, notesEn = m.notesEn)
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$pkg"))
        if (!launchFromActivity(intent)) {
            val msg = tr("Открой разрешение для xMusic в настройках Android.", "Allow xMusic in the Android settings.")
            _ui.update { it.copy(error = msg) }
        }
    }

    private fun launchFromActivity(intent: Intent): Boolean {
        val host = foreground?.get() ?: return false
        return runCatching { host.startActivity(intent) }
            .onFailure { xlog("update: system screen unavailable (${it.javaClass.simpleName})") }
            .isSuccess
    }

    private fun launchConfirmation(intent: Intent) {
        val opened = launchFromActivity(intent)
        val msg = if (opened) {
            null
        } else {
            tr("Не удалось открыть окно Android. Попробуй ещё раз.", "Could not open the Android window. Try again.")
        }
        _ui.update { it.copy(error = msg) }
    }

    private fun fail(m: UpdateManifest, e: Throwable) {
        awaitingPermission = false
        pendingConfirmation = null
        _ui.value = UpdateUi(UpdateState.ERROR, m.version, m.notes, notesEn = m.notesEn, error = (e as? UpdateError)?.message ?: ERR_INSTALL)
        xlog("update: install failed (${e.javaClass.simpleName})")
    }

    internal fun onInstallerStatus(id: Int, status: Int, version: String, confirm: Intent?) {
        val owned = activeSessionId
        if (id < 0 || (owned != null && id != owned)) return
        if (owned == null && (status != PackageInstaller.STATUS_PENDING_USER_ACTION || busy)) return
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirm == null) {
                    finishInstall(UpdateState.ERROR, ERR_INSTALL)
                    return
                }
                activeSessionId = id
                busy = true
                pendingConfirmation = confirm
                val m = manifest
                _ui.value = UpdateUi(UpdateState.CONFIRMATION, m?.version ?: version, m?.notes.orEmpty(), notesEn = m?.notesEn.orEmpty())
                if (foreground?.get() != null) launchConfirmation(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> finishInstall(UpdateState.IDLE)
            PackageInstaller.STATUS_FAILURE_ABORTED -> finishInstall(UpdateState.AVAILABLE)
            PackageInstaller.STATUS_FAILURE_BLOCKED -> finishInstall(
                UpdateState.ERROR,
                tr("Android заблокировал установку обновления", "Android blocked the update install"),
            )
            PackageInstaller.STATUS_FAILURE_STORAGE -> finishInstall(
                UpdateState.ERROR,
                tr("Недостаточно места для установки обновления", "Not enough space to install the update"),
            )
            else -> finishInstall(UpdateState.ERROR, ERR_INSTALL)
        }
    }

    private fun finishInstall(state: UpdateState, error: String? = null) {
        // The save made before the commit (or the new process) is settled: the auto-save loop may write again.
        Resume.updatePending = false
        activeSessionId = null
        pendingConfirmation = null
        busy = false
        awaitingPermission = false
        if (state == UpdateState.IDLE) verified = null
        val m = manifest
        _ui.value = if (state == UpdateState.IDLE || m == null) {
            UpdateUi(checkMessage = error)
        } else {
            UpdateUi(state, m.version, m.notes, notesEn = m.notesEn, error = error)
        }
    }

    // ---- playback point (rule 9) and leftovers (rule 10) ----

    /** Saved right before the session is committed; the new process restores it. */
    private fun saveResume() {
        val x = app as? XMusicApp ?: return
        runCatching {
            val point = x.player.resumePoint()
            if (point != null) {
                Resume.save(x.prefs, point)
                // Until the install is settled, nothing may overwrite the point the new process restores.
                Resume.updatePending = true
                xlog("update: resume point saved (${point.queue.size} tracks, ${point.positionMs} ms)")
            }
        }.onFailure { xlog("update: resume point not saved (${it.javaClass.simpleName})") }
    }

    private fun cleanCache() {
        val dir = File(app.cacheDir, DIR)
        if (!dir.isDirectory) return
        var removed = 0
        for (f in dir.listFiles().orEmpty()) if (f.delete()) removed++
        if (removed > 0) xlog("update: cache cleaned ($removed files)")
    }
}

/** PackageInstaller status and the system's confirmation dialog. Not exported; only our PendingIntent reaches it. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_STATUS) return
        val updater = (context.applicationContext as? XMusicApp)?.updates ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val confirm = if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
            null
        } else if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        updater.onInstallerStatus(id, status, intent.getStringExtra(EXTRA_UPDATE_VERSION).orEmpty(), confirm)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        xlog("update: installer status $status${if (msg.isNotEmpty()) " ($msg)" else ""}")
    }
}

/** The APK was replaced: the queue, the track and the position come back (rule 9). */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? XMusicApp ?: return
        Resume.restore(app, afterUpdate = true)
    }
}

/**
 * The playback point written before the updater commits an install, in `Prefs` under `resume.*`: the queue as JSON,
 * the index, the position, whether it was playing and when it was saved. Written once, read once, then cleared.
 */
internal object Resume {
    private const val K_QUEUE = "resume.queue"
    private const val K_INDEX = "resume.index"
    private const val K_POSITION = "resume.position"
    private const val K_PLAYING = "resume.playing"
    private const val K_AT = "resume.at"
    /** "auto" for the periodic save; absent (older builds) or "update" for the save made right before an install. */
    private const val K_KIND = "resume.kind"
    private const val KIND_AUTO = "auto"
    private const val KIND_UPDATE = "update"

    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private const val FRESH_MS = 30 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    /** Set while an install is between the pre-commit save and the new process: the auto-save must not overwrite it. */
    @Volatile
    var updatePending = false

    /** Written by the periodic loop and on service teardown: the queue comes back, but paused. */
    fun saveAuto(prefs: Prefs, point: ResumePoint) {
        if (updatePending) return
        save(prefs, point.copy(playing = false), KIND_AUTO)
    }

    /** The position of the queue [saveAuto] wrote last (only while that save is an auto one). */
    fun saveAutoPosition(prefs: Prefs, positionMs: Long) {
        if (updatePending || prefs.get(K_KIND) != KIND_AUTO) return
        prefs.put(K_POSITION, positionMs.coerceAtLeast(0).toString())
        prefs.put(K_AT, Platform.nowMs().toString())
    }

    /** True while the save made before an in-app update waits: it wins over the account's place on the server. */
    fun hasUpdateSave(prefs: Prefs): Boolean = prefs.get(K_QUEUE) != null && prefs.get(K_KIND) != KIND_AUTO

    fun save(prefs: Prefs, point: ResumePoint, kind: String = KIND_UPDATE) {
        if (point.queue.isEmpty()) return
        prefs.put(K_KIND, kind)
        prefs.put(K_QUEUE, json.encodeToString(ListSerializer(Song.serializer()), point.queue))
        prefs.put(K_INDEX, point.index.toString())
        prefs.put(K_POSITION, point.positionMs.toString())
        prefs.put(K_PLAYING, if (point.playing) "1" else "0")
        prefs.put(K_AT, Platform.nowMs().toString())
    }

    /** Reads the save and clears the keys; null when there is nothing (or nothing usable) to restore. */
    fun take(prefs: Prefs): Pair<ResumePoint, Long>? {
        val raw = prefs.get(K_QUEUE) ?: return null
        val index = prefs.get(K_INDEX)?.toIntOrNull()
        val position = prefs.get(K_POSITION)?.toLongOrNull()
        val playing = prefs.get(K_PLAYING) == "1"
        val at = prefs.get(K_AT)?.toLongOrNull()
        for (key in listOf(K_QUEUE, K_INDEX, K_POSITION, K_PLAYING, K_AT, K_KIND)) prefs.put(key, null)
        if (index == null || position == null || at == null) return null
        val queue = runCatching { json.decodeFromString(ListSerializer(Song.serializer()), raw) }.getOrNull()
        if (queue.isNullOrEmpty()) return null
        return ResumePoint(queue, index, position, playing) to at
    }

    /**
     * [afterUpdate] is the MY_PACKAGE_REPLACED receiver: the save is fresh and playback starts again (or stays paused
     * if the system refuses the foreground service). On a plain app start a save older than 30 minutes comes back
     * paused. A save older than 24 hours is dropped.
     *
     * A periodic ("auto") save of a phone linked to Connect waits instead: the account's place on the server is newer
     * whenever another device played since. [fallback] is the app's later call when the broker never answered.
     */
    fun restore(app: XMusicApp, afterUpdate: Boolean, fallback: Boolean = false) {
        // The process is alive and already plays: an activity re-create must not replace the queue with an old save.
        if (app.player.ui.value.current != null) return
        if (!afterUpdate && !fallback && app.prefs.get(K_KIND) == KIND_AUTO && app.connect.ui.value.linked) return
        val (point, at) = take(app.prefs) ?: return
        if (Platform.nowMs() - at > MAX_AGE_MS) return
        val playing = point.playing && (afterUpdate || Platform.nowMs() - at < FRESH_MS)
        app.player.restore(point.copy(playing = playing))
        if (!playing || !afterUpdate) return  // on a plain start the page's own collector starts the service
        if (!PlaybackService.start(app)) {
            xlog("update: resumed without the foreground service")
            app.player.pause()
        }
    }
}

// ---- signatures ----

internal val signatureFlags: Int
    @Suppress("DEPRECATION")
    get() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

/** SHA-256 (lowercase hex) of every signer of [info]; empty when the platform hands us nothing. */
internal fun signerSha256(info: PackageInfo): List<String> {
    val sigs = if (Build.VERSION.SDK_INT >= 28) {
        val signing = info.signingInfo ?: return emptyList()
        if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
    } else {
        @Suppress("DEPRECATION")
        val legacy = info.signatures
        legacy ?: return emptyList()
    }
    return sigs.orEmpty().map { bytes -> MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).toHex() }
}

/** Rule 4 / rule 7: every signer is the release key. */
internal fun isReleaseSigned(info: PackageInfo): Boolean {
    val shas = signerSha256(info)
    return shas.isNotEmpty() && shas.all { it == RELEASE_CERT_SHA256 }
}

internal fun longVersionCode(info: PackageInfo): Long {
    if (Build.VERSION.SDK_INT >= 28) return info.longVersionCode
    @Suppress("DEPRECATION")
    return info.versionCode.toLong()
}
