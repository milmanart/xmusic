package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.innertube.JsChallengeSolver
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal fun denoSolverUnavailableMessage(): String =
    tr(
        "Deno не найден — вход в YouTube Music работает в ограниченном режиме",
        "Deno was not found — YouTube Music sign-in runs in limited mode",
    )

/**
 * Locates `deno.exe` (or `deno` on POSIX): explicit `-Dxmusic.deno.path`, bundled `runtime/deno` next to the app,
 * profile/tools locations, `%LOCALAPPDATA%\xMusic\deno`, WinGet Links, `%USERPROFILE%\.deno\bin` and `PATH`.
 */
internal fun findDenoExecutable(
    env: Map<String, String> = System.getenv(),
    property: String? = System.getProperty("xmusic.deno.path"),
    appDir: Path? = null,
    home: String = System.getProperty("user.home").orEmpty(),
    osName: String = System.getProperty("os.name").orEmpty(),
): String? {
    val exe = if (osName.contains("win", ignoreCase = true)) "deno.exe" else "deno"
    val candidates = mutableListOf<String>()

    property?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates += it }

    val installDir = appDir ?: runCatching {
        val location = DesktopJsSolver::class.java.protectionDomain?.codeSource?.location ?: return@runCatching null
        val path = Paths.get(location.toURI())
        if (Files.isDirectory(path)) path else path.parent
    }.getOrNull()
    if (installDir != null) {
        candidates += installDir.resolve("runtime/deno/$exe").toString()
        candidates += installDir.resolve("tools/$exe").toString()
        candidates += installDir.resolve("deno/$exe").toString()
    }

    val localAppData = env["LOCALAPPDATA"]?.trim().orEmpty()
    if (localAppData.isNotEmpty()) {
        candidates += Paths.get(localAppData, "xMusic", "deno", exe).toString()
        candidates += Paths.get(localAppData, "xMusic-Unified", "tools", exe).toString()
        candidates += Paths.get(localAppData, "xMusic", "tools", exe).toString()
        candidates += Paths.get(localAppData, "Microsoft", "WinGet", "Links", exe).toString()
    }

    val profile = env["USERPROFILE"]?.trim()?.takeIf { it.isNotEmpty() } ?: home.trim()
    if (profile.isNotEmpty()) {
        candidates += Paths.get(profile, ".deno", "bin", exe).toString()
        candidates += Paths.get(profile, ".xmusic-unified", "tools", exe).toString()
    }

    val pathVar = env["PATH"] ?: env["Path"] ?: env["path"] ?: ""
    for (part in pathVar.split(File.pathSeparator)) {
        val dir = part.trim().trim('"')
        if (dir.isNotEmpty()) candidates += Paths.get(dir, exe).toString()
    }
    return candidates.firstOrNull { candidate ->
        runCatching { File(candidate).isFile }.getOrDefault(false)
    }
}

/**
 * Desktop [JsChallengeSolver] backed by one persistent, permission-less Deno process running the bundled
 * `yt_solver_worker.js` (yt_dlp_ejs + NDJSON protocol).
 *
 * - Serialized requests via [Mutex]; one player compile per `playerKey` (LRU 4 in the solver and in the worker).
 * - Per-request timeout (20 s) destroys a hung process with `destroyForcibly()`; a crashed process is restarted once.
 * - Request and response sizes are bounded (16 MiB / 1 MiB).
 * - Missing Deno degrades cleanly: [isAvailable] is false and [solve] fails with a clear error instead of crashing.
 */
class DesktopJsSolver(
    private val denoPath: String? = findDenoExecutable(),
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    internal val processFactory: ((List<String>) -> Process)? = null,
    internal val workerScriptOverride: String? = null,
    internal val maxRequestBytes: Int = MAX_REQUEST_BYTES,
    internal val maxResponseLineBytes: Int = MAX_RESPONSE_LINE_BYTES,
) : JsChallengeSolver, AutoCloseable {
    private class SolverTimeoutException(message: String) : Exception(message)

    private class Worker(val process: Process) {
        val pending = AtomicReference<CompletableDeferred<String>?>(null)
        val closed = AtomicBoolean(false)
        @Volatile var stderrTail: String = ""

        suspend fun request(line: String, timeoutMs: Long): String {
            if (closed.get() || !process.isAlive) throw IOException("worker not running")
            val deferred = CompletableDeferred<String>()
            pending.set(deferred)
            try {
                val stdin = process.outputStream
                stdin.write((line + "\n").toByteArray(Charsets.UTF_8))
                stdin.flush()
            } catch (e: IOException) {
                pending.compareAndSet(deferred, null)
                throw e
            }
            val response = try {
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } catch (e: CancellationException) {
                pending.compareAndSet(deferred, null)
                throw e
            }
            if (response == null) {
                pending.compareAndSet(deferred, null)
                throw SolverTimeoutException("JS solver timed out after $timeoutMs ms")
            }
            return response
        }

        fun failPending(error: Throwable) {
            pending.getAndSet(null)?.let { if (!it.isCompleted) it.completeExceptionally(error) }
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    /** Serializes worker spawning/killing/file lifecycle between [solve] and [close]; never held across requests. */
    private val workerLock = Any()
    private val playerJsCache = LinkedHashMap<String, String>()
    /** Only accessed while [mutex] is held (inside solve); never cleared from [close] without it. */
    private val workerKeys = LinkedHashSet<String>()
    private var nextRequestId = 1
    private var worker: Worker? = null
    private var workerFile: Path? = null
    @Volatile private var closed = false

    /** True when a usable Deno binary (or injected test process factory) is present. */
    val isAvailable: Boolean
        get() = processFactory != null || (!denoPath.isNullOrBlank() && File(denoPath).isFile)

    /** Localized reason why the solver is degraded, or null when available. */
    val unavailableReason: String?
        get() = if (isAvailable) null else denoSolverUnavailableMessage()

    override suspend fun solve(
        playerKey: String,
        getPlayerJs: suspend () -> String,
        nChallenges: List<String>,
        sigChallenges: List<String>,
    ): Pair<Map<String, String>, Map<String, String>> {
        if (nChallenges.isEmpty() && sigChallenges.isEmpty()) return emptyMap<String, String>() to emptyMap()
        if (!isAvailable) throw IllegalStateException(unavailableReason ?: denoSolverUnavailableMessage())
        return mutex.withLock {
            if (closed) throw IllegalStateException("JS solver is closed")
            var restarts = 0
            var jsRetries = 0
            while (true) {
                if (closed) throw IllegalStateException("JS solver is closed")
                val w = ensureWorker()
                val jsToSend: String? = if (playerKey in workerKeys) {
                    null
                } else {
                    getPlayerJsCached(playerKey, getPlayerJs)
                }
                val requestId = nextRequestId++
                val request = buildJsonObject {
                    put("id", requestId)
                    put("key", playerKey)
                    if (jsToSend != null) put("js", jsToSend)
                    put("n", JsonArray(nChallenges.map { JsonPrimitive(it) }))
                    put("sig", JsonArray(sigChallenges.map { JsonPrimitive(it) }))
                }.toString()
                if (request.toByteArray(Charsets.UTF_8).size > maxRequestBytes) {
                    throw IllegalStateException("JS solver request is too large")
                }

                val line = try {
                    w.request(request, timeoutMs)
                } catch (e: SolverTimeoutException) {
                    killWorker(w)
                    xlog("yt_solver: ${e.message}; process killed")
                    throw IllegalStateException(e.message ?: "JS solver timed out")
                } catch (e: CancellationException) {
                    killWorker(w)
                    throw e
                } catch (e: Exception) {
                    killWorker(w)
                    if (closed) throw IllegalStateException("JS solver is closed")
                    if (restarts < MAX_RESTARTS) {
                        restarts++
                        xlog("yt_solver: worker failed (${e::class.simpleName}); restarting once")
                        continue
                    }
                    throw IllegalStateException("JS solver worker failed: ${e.message ?: e::class.simpleName}")
                }

                val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull()
                if (obj == null) {
                    killWorker(w)
                    throw IllegalStateException("JS solver returned a malformed response")
                }
                val responseId = (obj["id"] as? JsonPrimitive)?.intOrNull
                if (responseId != requestId) {
                    killWorker(w)
                    throw IllegalStateException("JS solver returned a response for a different request")
                }
                val error = (obj["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                if (error != null) {
                    if (error.contains("player_js_required") && jsToSend == null && jsRetries < 1) {
                        workerKeys.remove(playerKey)
                        jsRetries++
                        continue
                    }
                    throw IllegalStateException("JS solver: ${error.take(300)}")
                }
                val nMap = readStringMap(obj["n"])
                val sigMap = readStringMap(obj["sig"])
                rememberWorkerKey(playerKey)
                return@withLock nMap to sigMap
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    override fun close() {
        synchronized(workerLock) {
            closed = true
            val w = worker
            worker = null
            killWorkerLocked(w)
            val file = workerFile
            workerFile = null
            file?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun readStringMap(element: Any?): Map<String, String> {
        val obj = element as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in obj) {
            val s = (v as? JsonPrimitive)?.contentOrNull ?: continue
            out[k] = s
        }
        return out
    }

    private suspend fun getPlayerJsCached(playerKey: String, getPlayerJs: suspend () -> String): String {
        playerJsCache.remove(playerKey)?.let {
            playerJsCache[playerKey] = it
            return it
        }
        val js = getPlayerJs()
        playerJsCache.remove(playerKey)
        playerJsCache[playerKey] = js
        while (playerJsCache.size > MAX_PLAYER_CACHE) {
            val oldest = playerJsCache.entries.iterator().next()
            playerJsCache.remove(oldest.key)
        }
        return js
    }

    private fun rememberWorkerKey(playerKey: String) {
        workerKeys.remove(playerKey)
        workerKeys.add(playerKey)
        while (workerKeys.size > MAX_PLAYER_CACHE) workerKeys.remove(workerKeys.first())
        playerJsCache.remove(playerKey)?.let { playerJsCache[playerKey] = it }
    }

    private fun ensureWorker(): Worker {
        synchronized(workerLock) {
            if (closed) throw IllegalStateException("JS solver is closed")
            val current = worker
            if (current != null && !current.closed.get() && current.process.isAlive) return current
            killWorkerLocked(current)
            val script = workerScriptFile()
            val command = buildList {
                add(denoPath ?: "deno")
                // Deno defaults to denying all permissions; no --allow-* flags on purpose. The worker is self-contained.
                addAll(listOf("run", "--no-prompt", "--no-remote", "--no-lock", "--node-modules-dir=none", "--no-config", "--no-npm"))
                add(script.toString())
            }
            val process = try {
                processFactory?.invoke(command) ?: ProcessBuilder(command).redirectErrorStream(false).start()
            } catch (e: IOException) {
                throw IllegalStateException("Could not start Deno JS solver: ${e.message}", e)
            }
            // Re-check after the process was created while still under the worker lock: close() cannot slip in between.
            if (closed) {
                runCatching { process.outputStream.close() }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.destroy() }
                runCatching { process.destroyForcibly() }
                throw IllegalStateException("JS solver is closed")
            }
            val fresh = Worker(process)
            worker = fresh
            // Safe: ensureWorker is only called from solve(), which holds the coroutine mutex.
            workerKeys.clear()
            startReader(fresh)
            startStderrDrain(fresh)
            return fresh
        }
    }

    private fun startReader(w: Worker) {
        val thread = Thread({
            val input = BufferedInputStream(w.process.inputStream)
            try {
                val buffer = ByteArrayOutputStream()
                while (true) {
                    val b = input.read()
                    if (b < 0) break
                    if (b == '\n'.code) {
                        val line = buffer.toString(Charsets.UTF_8.name()).trimEnd('\r')
                        buffer.reset()
                        if (line.isNotEmpty()) {
                            w.pending.getAndSet(null)?.let { if (!it.isCompleted) it.complete(line) }
                        }
                        if (w.closed.get()) break
                    } else {
                        if (buffer.size() >= maxResponseLineBytes) {
                            w.failPending(IOException("JS solver response exceeds $maxResponseLineBytes bytes"))
                            break
                        }
                        buffer.write(b)
                    }
                }
                w.failPending(IOException("JS solver worker exited"))
            } catch (e: IOException) {
                w.failPending(IOException("JS solver worker exited: ${e.message}", e))
            } finally {
                runCatching { input.close() }
            }
        }, "xmusic-js-solver-out")
        thread.isDaemon = true
        thread.start()
    }

    private fun startStderrDrain(w: Worker) {
        val thread = Thread({
            try {
                val input = w.process.errorStream
                val chunk = ByteArray(4096)
                var tail = ""
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    if (n > 0) tail = (tail + String(chunk, 0, n, Charsets.UTF_8)).takeLast(STDERR_TAIL_BYTES)
                }
                w.stderrTail = tail
            } catch (_: IOException) {
            }
        }, "xmusic-js-solver-err")
        thread.isDaemon = true
        thread.start()
    }

    private fun killWorker(w: Worker?) {
        synchronized(workerLock) { killWorkerLocked(w) }
    }

    private fun killWorkerLocked(w: Worker?) {
        if (w == null) return
        w.closed.set(true)
        w.failPending(IOException("JS solver worker stopped"))
        runCatching { w.process.outputStream.close() }
        runCatching { w.process.inputStream.close() }
        runCatching { w.process.errorStream.close() }
        runCatching { w.process.destroy() }
        runCatching { w.process.destroyForcibly() }
        if (worker === w) worker = null
    }

    /** Caller must hold [workerLock]. */
    private fun workerScriptFile(): Path {
        workerFile?.takeIf { Files.isRegularFile(it) }?.let { return it }
        val script = workerScriptOverride ?: readWorkerResource()
        check(script.isNotBlank()) { "JS solver worker script is empty" }
        val file = Files.createTempFile("xmusic-yt-solver-", ".js")
        Files.writeString(file, script, Charsets.UTF_8)
        file.toFile().deleteOnExit()
        workerFile = file
        return file
    }

    private fun readWorkerResource(): String {
        val stream = DesktopJsSolver::class.java.getResourceAsStream(WORKER_RESOURCE)
            ?: DesktopJsSolver::class.java.classLoader?.getResourceAsStream(WORKER_RESOURCE.removePrefix("/"))
            ?: throw IllegalStateException("Bundled $WORKER_RESOURCE is missing")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 20_000L
        const val WORKER_RESOURCE = "/yt_solver_worker.js"
        private const val MAX_RESTARTS = 1
        private const val MAX_PLAYER_CACHE = 4
        internal const val MAX_REQUEST_BYTES = 16 * 1024 * 1024
        internal const val MAX_RESPONSE_LINE_BYTES = 1024 * 1024
        private const val STDERR_TAIL_BYTES = 4096
    }
}
