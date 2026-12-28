package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import win.milmanart.xmusic.tr
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopJsSolverTest {
    /**
     * Test double for the Deno worker process: collects NDJSON requests written to stdin and feeds stdout lines
     * from the test handler. No real process, no Deno required.
     */
    private class FakeWorkerProcess(
        private val handler: (FakeWorkerProcess, String) -> Unit,
    ) : Process() {
        private object Eof
        private val stdoutQueue = LinkedBlockingQueue<Any>()
        private val stdinBytes = ByteArrayOutputStream()
        private val requestLog = Collections.synchronizedList(ArrayList<String>())
        @Volatile var alive = true
        @Volatile var forciblyDestroyed = false
        @Volatile var destroyed = false
        @Volatile var bulkReadCalls = 0

        val requests: List<String> get() = synchronized(requestLog) { requestLog.toList() }

        private val stdout = object : InputStream() {
            private var current: ByteArray? = null
            private var pos = 0

            override fun read(): Int {
                while (true) {
                    val buf = current
                    if (buf != null && pos < buf.size) return buf[pos++].toInt() and 0xFF
                    val item = stdoutQueue.take()
                    if (item === Eof) return -1
                    current = item as ByteArray
                    pos = 0
                }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val first = read()
                if (first < 0) return -1
                bulkReadCalls++
                b[off] = first.toByte()
                return 1
            }

            override fun close() {
                stdoutQueue.offer(Eof)
            }
        }

        private val stdin = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (!alive) throw IOException("broken pipe")
                synchronized(stdinBytes) {
                    for (i in off until off + len) {
                        if (b[i] == '\n'.code.toByte()) {
                            val line = stdinBytes.toString(Charsets.UTF_8.name())
                            stdinBytes.reset()
                            requestLog.add(line)
                            handler(this@FakeWorkerProcess, line)
                        } else {
                            stdinBytes.write(b[i].toInt())
                        }
                    }
                }
            }

            override fun close() {
                // Closing stdin does not immediately kill the process; destroyForcibly() does.
            }
        }

        fun respond(line: String) {
            if (!alive) return
            stdoutQueue.offer((line + "\n").toByteArray(Charsets.UTF_8))
        }

        fun crash() {
            alive = false
            stdoutQueue.offer(Eof)
        }

        override fun getOutputStream(): OutputStream = stdin

        override fun getInputStream(): InputStream = stdout

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            while (alive) Thread.sleep(5)
            return 1
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive

        override fun exitValue(): Int {
            if (alive) throw IllegalThreadStateException("still running")
            return 1
        }

        override fun destroy() {
            destroyed = true
            alive = false
            stdoutQueue.offer(Eof)
        }

        override fun destroyForcibly(): Process {
            forciblyDestroyed = true
            destroy()
            return this
        }

        override fun isAlive(): Boolean = alive
    }

    private fun parse(line: String): JsonObject =
        Json.parseToJsonElement(line) as JsonObject

    private fun idOf(request: JsonObject): Int =
        request["id"]?.jsonPrimitive?.intOrNull ?: 0

    private fun respondEcho(proc: FakeWorkerProcess, line: String) {
        val req = parse(line)
        val n = req["n"] as? JsonArray ?: JsonArray(emptyList())
        val sig = req["sig"] as? JsonArray ?: JsonArray(emptyList())
        val nObj = buildJsonObject {
            for (el in n) {
                val c = (el as? JsonPrimitive)?.contentOrNull ?: continue
                put(c, "N:$c")
            }
        }
        val sigObj = buildJsonObject {
            for (el in sig) {
                val c = (el as? JsonPrimitive)?.contentOrNull ?: continue
                put(c, "S:$c")
            }
        }
        val response = buildJsonObject {
            put("id", idOf(req))
            put("n", nObj)
            put("sig", sigObj)
        }.toString()
        proc.respond(response)
    }

    @Test
    fun missingDenoReportsUnavailableWithoutThrow() {
        val solver = DesktopJsSolver(denoPath = null)
        try {
            assertFalse(solver.isAvailable)
            val reason = assertNotNull(solver.unavailableReason)
            assertEquals(
                tr(
                    "Deno не найден — вход в YouTube Music работает в ограниченном режиме",
                    "Deno was not found — YouTube Music sign-in runs in limited mode",
                ),
                reason,
            )
            assertNull(
                findDenoExecutable(
                    env = emptyMap(),
                    property = null,
                    appDir = null,
                    home = "",
                    osName = "Windows 11",
                ),
            )
            val failure = runBlocking {
                withTimeout(2_000) {
                    runCatching { solver.solve("player", { "js" }, listOf("n1"), emptyList()) }.exceptionOrNull()
                }
            }
            assertTrue(failure is IllegalStateException)
            assertEquals(reason, failure.message)
        } finally {
            solver.close()
        }
        // Default discovery never throws even when no binary exists.
        val defaultSolver = DesktopJsSolver()
        defaultSolver.close()
    }

    @Test
    fun workerProtocolTimeoutAndSingleRestart() = runBlocking {
        // ---- 1) protocol round-trip, player cache and LRU 4 ----
        val commands = Collections.synchronizedList(ArrayList<List<String>>())
        val processesA = Collections.synchronizedList(ArrayList<FakeWorkerProcess>())
        val factoryA: (List<String>) -> Process = { cmd ->
            commands.add(cmd)
            FakeWorkerProcess { proc, line -> respondEcho(proc, line) }.also { processesA.add(it) }
        }
        var jsCalls = 0
        val solverA = DesktopJsSolver(
            denoPath = "fake-deno",
            timeoutMs = 2_000,
            processFactory = factoryA,
            workerScriptOverride = "// fake worker",
        )
        try {
            val first = solverA.solve("playerA", { jsCalls++; "js-A" }, listOf("n1", "n2"), listOf("s1"))
            assertEquals(mapOf("n1" to "N:n1", "n2" to "N:n2"), first.first)
            assertEquals(mapOf("s1" to "S:s1"), first.second)
            assertEquals(1, jsCalls)
            assertEquals(1, processesA.size)
            assertTrue(processesA[0].bulkReadCalls > 0, "stdout reader must use a BufferedInputStream")
            val req1 = parse(processesA[0].requests.single())
            assertEquals("playerA", req1["key"]?.jsonPrimitive?.contentOrNull)
            assertEquals("js-A", req1["js"]?.jsonPrimitive?.contentOrNull)
            assertEquals(listOf("n1", "n2"), (req1["n"] as JsonArray).map { it.jsonPrimitive.content })
            assertEquals(listOf("s1"), (req1["sig"] as JsonArray).map { it.jsonPrimitive.content })

            val command = commands.single()
            assertTrue(command.contains("run"))
            assertTrue(command.contains("--no-prompt"))
            assertTrue(command.contains("--no-remote"))
            assertTrue(command.last().endsWith(".js"))

            // Same playerKey: no second getPlayerJs() call and no player JS resent (worker cache hit).
            val second = solverA.solve("playerA", { jsCalls++; "js-A2" }, listOf("n3"), emptyList())
            assertEquals(mapOf("n3" to "N:n3"), second.first)
            assertTrue(second.second.isEmpty())
            assertEquals(1, jsCalls)
            val req2 = parse(processesA[0].requests[1])
            assertNull(req2["js"], "cached playerKey must not resend the player JS")
            assertEquals(2, processesA[0].requests.size)

            // LRU keeps 4 players: after B, C, D, E, player A must be compiled again.
            for (key in listOf("playerB", "playerC", "playerD", "playerE")) {
                val r = solverA.solve(key, { jsCalls++; "js-$key" }, listOf("n-$key"), emptyList())
                assertEquals(mapOf("n-$key" to "N:n-$key"), r.first)
            }
            assertEquals(1 + 4, jsCalls)
            solverA.solve("playerA", { jsCalls++; "js-A-again" }, listOf("n4"), emptyList())
            assertEquals(1 + 4 + 1, jsCalls, "fifth player must be evicted from the LRU and recompiled")
            assertEquals(1, processesA.size, "a healthy worker must not be restarted")
        } finally {
            solverA.close()
        }
        assertFalse(processesA[0].alive)

        // ---- 2) crashed process is restarted once and the request is retried ----
        val processesB = Collections.synchronizedList(ArrayList<FakeWorkerProcess>())
        val factoryB: (List<String>) -> Process = { _ ->
            val index = synchronized(processesB) { processesB.size }
            val proc = FakeWorkerProcess { p, line ->
                if (index == 0) p.crash() else respondEcho(p, line)
            }
            processesB.add(proc)
            proc
        }
        var crashJsCalls = 0
        val solverB = DesktopJsSolver(
            denoPath = "fake-deno",
            timeoutMs = 1_000,
            processFactory = factoryB,
            workerScriptOverride = "// fake worker",
        )
        try {
            val result = solverB.solve("playerCrash", { crashJsCalls++; "js-crash" }, listOf("x"), emptyList())
            assertEquals(mapOf("x" to "N:x"), result.first)
            assertEquals(2, processesB.size, "a crashed worker must be restarted exactly once")
            assertFalse(processesB[0].alive)
            assertTrue(processesB[1].alive)
            assertEquals(1, crashJsCalls, "player JS stays cached in the solver across a worker restart")
            assertTrue(parse(processesB[1].requests.single())["js"]?.jsonPrimitive?.contentOrNull == "js-crash")
        } finally {
            solverB.close()
        }

        // ---- 3) hung request times out and the process is destroyed forcibly ----
        val processesC = Collections.synchronizedList(ArrayList<FakeWorkerProcess>())
        val factoryC: (List<String>) -> Process = { _ ->
            FakeWorkerProcess { _, _ -> /* never respond */ }.also { processesC.add(it) }
        }
        val solverC = DesktopJsSolver(
            denoPath = "fake-deno",
            timeoutMs = 250,
            processFactory = factoryC,
            workerScriptOverride = "// fake worker",
        )
        try {
            val started = System.nanoTime()
            val failure = runCatching {
                withTimeout(3_000) {
                    solverC.solve("playerHang", { "js-hang" }, listOf("n"), emptyList())
                }
            }.exceptionOrNull()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue(failure is IllegalStateException, "timeout must fail cleanly, got $failure")
            assertTrue(failure.message.orEmpty().contains("timed out"), "unexpected timeout error: ${failure.message}")
            assertTrue(elapsedMs < 2_000, "timeout took too long: $elapsedMs ms")
            assertEquals(1, processesC.size, "timeout must not silently restart within the same request")
            assertTrue(processesC[0].forciblyDestroyed, "hung worker must be destroyed forcibly")
            assertFalse(processesC[0].alive)
            // A later request starts a fresh worker.
            val later = runCatching {
                withTimeout(2_000) { solverC.solve("playerHang", { "js-hang" }, listOf("n"), emptyList()) }
            }
            assertTrue(later.isFailure) // factory C always hangs; just verify a second worker was started and killed
            assertEquals(2, processesC.size)
        } finally {
            solverC.close()
        }

        // ---- 4) real Deno smoke round-trip when a Deno binary is installed ----
        val real = DesktopJsSolver()
        if (real.isAvailable) {
            real.use { solver ->
                val outcome = runCatching {
                    withTimeout(15_000) {
                        solver.solve("invalid-player", { "not a valid youtube player" }, listOf("n"), emptyList())
                    }
                }
                assertTrue(outcome.isFailure)
                val message = outcome.exceptionOrNull()?.message.orEmpty()
                assertTrue(
                    "JS solver:" in message,
                    "expected a real worker protocol error round-trip, got: $message",
                )
            }
        }
    }

    @Test
    fun closeDuringBlockedSolveLeavesNoOrphanProcess() = runBlocking {
        val processes = Collections.synchronizedList(ArrayList<FakeWorkerProcess>())
        val requestSeen = CompletableDeferred<Unit>()
        val factory: (List<String>) -> Process = { _ ->
            FakeWorkerProcess { _, _ -> requestSeen.complete(Unit) }.also { processes.add(it) }
        }
        val solver = DesktopJsSolver(
            denoPath = "fake-deno",
            timeoutMs = 10_000,
            processFactory = factory,
            workerScriptOverride = "// fake worker",
        )
        val pending = async(Dispatchers.Default) {
            runCatching { solver.solve("playerClose", { "js" }, listOf("n"), emptyList()) }
        }
        withTimeout(3_000) { requestSeen.await() }
        assertFalse(pending.isCompleted)
        solver.close()
        val outcome = withTimeout(3_000) { pending.await() }
        assertTrue(outcome.isFailure, "solve interrupted by close must fail")
        val failure = outcome.exceptionOrNull()
        assertTrue(failure is IllegalStateException, "unexpected failure: $failure")
        assertTrue(
            failure.message.orEmpty().contains("closed", ignoreCase = true),
            "unexpected close failure: ${failure.message}",
        )
        assertEquals(1, processes.size, "close must not leave an orphan worker spawn")
        assertFalse(processes[0].alive)
        assertTrue(processes[0].forciblyDestroyed)
        // Give any erroneous restart coroutine time to spawn before re-checking and calling solve again.
        delay(150)
        assertEquals(1, processes.size, "no background restart may spawn after close")
        val after = runCatching { solver.solve("playerClose", { "js" }, listOf("n2"), emptyList()) }
        assertTrue(after.isFailure, "solve after close must fail")
        assertEquals(1, processes.size, "solve after close must not spawn a new worker")
    }

    @Test
    fun mismatchedResponseIdIsRejected() = runBlocking {
        val processes = Collections.synchronizedList(ArrayList<FakeWorkerProcess>())
        val factory: (List<String>) -> Process = { _ ->
            FakeWorkerProcess { p, line ->
                val req = parse(line)
                val wrong = buildJsonObject {
                    put("id", idOf(req) + 1)
                    putJsonObject("n") {}
                    putJsonObject("sig") {}
                }.toString()
                p.respond(wrong)
            }.also { processes.add(it) }
        }
        val solver = DesktopJsSolver(
            denoPath = "fake-deno",
            timeoutMs = 2_000,
            processFactory = factory,
            workerScriptOverride = "// fake worker",
        )
        try {
            val failure = withTimeout(3_000) {
                runCatching { solver.solve("playerIdMismatch", { "js" }, listOf("n1"), emptyList()) }.exceptionOrNull()
            }
            assertTrue(failure is IllegalStateException, "unexpected failure: $failure")
            assertTrue(
                failure.message.orEmpty().contains("different request", ignoreCase = true),
                "unexpected mismatch error: ${failure.message}",
            )
            assertEquals(1, processes.size)
            assertFalse(processes[0].alive, "mismatched response must kill the offending worker")
        } finally {
            solver.close()
        }
    }

    @Test
    fun workerScriptRedirectsConsoleLogToStderr() {
        val stream = DesktopJsSolver::class.java.getResourceAsStream(DesktopJsSolver.WORKER_RESOURCE)
            ?: DesktopJsSolver::class.java.classLoader?.getResourceAsStream(DesktopJsSolver.WORKER_RESOURCE.removePrefix("/"))
        val text = assertNotNull(stream, "bundled worker resource missing").use { it.readBytes().toString(Charsets.UTF_8) }
        val redirect = text.indexOf("console.log = console.error")
        assertTrue(redirect >= 0, "worker must redirect console.log to stderr")
        val send = text.indexOf("function send(obj)")
        assertTrue(send > redirect, "console.log redirect must precede any fallback send() output")
    }
}
