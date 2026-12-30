package win.milmanart.xmusic.offload

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Real child-process IPC tests: the fake worker main runs in a separate JVM over inherited stdin/stdout pipes, so
 * [StdioRtcWorkerProcess]'s framing, environment clearing, bounded close (including a stubborn child), malformed
 * worker bytes, crash retry and timeout paths are exercised end to end.
 */
class RtcWorkerProcessTest {
    private fun javaExecutable(): String {
        val home = System.getProperty("java.home") ?: error("java.home missing")
        val name = if (isWindows()) "java.exe" else "java"
        return File(File(home, "bin"), name).absolutePath
    }

    private fun isWindows(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private fun testClasspath(): String {
        val entries = LinkedHashSet<String>()
        System.getProperty("java.class.path").orEmpty()
            .split(File.pathSeparator)
            .filter { it.isNotBlank() }
            .forEach { entries.add(File(it).absolutePath) }
        fun add(clazz: Class<*>) {
            val location = clazz.protectionDomain?.codeSource?.location ?: return
            runCatching { File(location.toURI()).absolutePath }.getOrNull()?.let { entries.add(it) }
        }
        add(RtcWorkerProcessTest::class.java)
        add(RtcWire::class.java)
        add(RtcLink::class.java)
        add(IceCand::class.java)
        add(Unit::class.java)
        add(kotlinx.coroutines.CoroutineScope::class.java)
        var loader: ClassLoader? = Thread.currentThread().contextClassLoader
        while (loader != null) {
            if (loader is URLClassLoader) {
                for (url in loader.getURLs()) {
                    runCatching { entries.add(File(url.toURI()).absolutePath) }
                }
            }
            loader = loader.parent
        }
        return entries.joinToString(File.pathSeparator)
    }

    private fun command(mode: String): List<String> = listOf(
        javaExecutable(),
        "-cp",
        testClasspath(),
        "win.milmanart.xmusic.offload.FakeRtcWorkerProcessMainKt",
        mode,
    )

    private inner class ProcessLauncher(private val mode: String) : RtcWorkerLauncher {
        var attempts = 0
        override fun isAvailable(): Boolean = true
        override fun launch(
            role: RtcRole,
            config: RtcWorkerConfig,
            listener: RtcWorkerListener,
        ): RtcWorkerProcess? {
            attempts++
            return StdioRtcWorkerProcess(command(mode), role, config, listener)
        }
    }

    @Test
    fun realPipeRoundTripOfferAnswerDataAndClose() = runBlocking {
        val launcher = ProcessLauncher("open")
        val link = DesktopRtcLink(
            launcher,
            RtcWorkerConfig(handshakeTimeoutMs = 10_000, sdpTimeoutMs = 10_000, closeTimeoutMs = 1_000),
            {},
            { null },
        )
        val offer = withTimeout(15_000) { link.offer() }
        assertTrue(offer.contains("typ host"))
        assertFalse(offer.contains("srflx"))
        assertFalse(offer.contains("relay"))
        assertEquals(LinkState.CONNECTING, link.state.value)
        assertEquals(1, launcher.attempts)

        link.answer("v=0\r\n")
        withTimeout(10_000) { while (link.state.value != LinkState.OPEN) delay(10) }
        assertTrue(link.sendXa(byteArrayOf(1, 2, 3)))
        assertContentEquals(byteArrayOf(1, 2, 3), withTimeout(10_000) { link.xaIn.first() })
        assertTrue(link.sendXc("ping"))
        assertEquals("echo:ping", withTimeout(10_000) { link.xcIn.first() })

        val started = System.nanoTime()
        link.close()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(LinkState.CLOSED, link.state.value)
        assertTrue(elapsedMs < 5_000, "close took $elapsedMs ms")
        link.close()
    }

    @Test
    fun malformedWorkerFrameFailsOnce() = runBlocking {
        val launcher = ProcessLauncher("malformed")
        val link = DesktopRtcLink(
            launcher,
            RtcWorkerConfig(handshakeTimeoutMs = 5_000, sdpTimeoutMs = 5_000, closeTimeoutMs = 1_000),
            {},
            { null },
        )
        assertFailsWith<IllegalStateException> { withTimeout(15_000) { link.offer() } }
        assertEquals(LinkState.FAILED, link.state.value)
        assertEquals(1, launcher.attempts)
    }

    @Test
    fun workerCrashDuringHandshakeRetriesBounded() = runBlocking {
        val launcher = ProcessLauncher("exit-on-hello")
        val link = DesktopRtcLink(
            launcher,
            RtcWorkerConfig(
                handshakeTimeoutMs = 5_000,
                sdpTimeoutMs = 5_000,
                closeTimeoutMs = 1_000,
                maxLaunchAttempts = 2,
            ),
            {},
            { null },
        )
        assertFailsWith<IllegalStateException> { withTimeout(20_000) { link.offer() } }
        assertEquals(LinkState.FAILED, link.state.value)
        assertEquals(2, launcher.attempts)
    }

    @Test
    fun handshakeTimeoutIsBoundedAndCleansUp() = runBlocking {
        val launcher = ProcessLauncher("ignore-hello")
        val link = DesktopRtcLink(
            launcher,
            RtcWorkerConfig(handshakeTimeoutMs = 300, sdpTimeoutMs = 300, closeTimeoutMs = 300),
            {},
            { null },
        )
        val started = System.nanoTime()
        assertFailsWith<IllegalStateException> { withTimeout(10_000) { link.offer() } }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(LinkState.FAILED, link.state.value)
        assertEquals(1, launcher.attempts)
        assertTrue(elapsedMs < 5_000, "timeout cleanup took $elapsedMs ms")
    }

    @Test
    fun closeDestroysStubbornWorkerWithinBound() = runBlocking {
        val accepted = AtomicBoolean(false)
        val listener = object : RtcWorkerListener {
            override fun onFrame(frame: RtcFrame) {
                if (frame is RtcFrame.Accepted) accepted.set(true)
            }

            override fun onExit() = Unit
            override fun onProtocolError(message: String) = Unit
        }
        val config = RtcWorkerConfig(handshakeTimeoutMs = 2_000, sdpTimeoutMs = 2_000, closeTimeoutMs = 200)
        val proc = StdioRtcWorkerProcess(command("stubborn"), RtcRole.OFFERER, config, listener)
        val hello = RtcFrame.Hello(
            major = RTC_PROTOCOL_MAJOR,
            minor = RTC_PROTOCOL_MINOR,
            role = RtcRole.OFFERER,
            appBuild = "xmusic-desktop",
            platform = "windows",
            arch = "x64",
            runtimeAbi = "rtc-1",
            features = RTC_REQUIRED_FEATURES,
            nonce = "stubborn-test-nonce",
            limits = RtcLimits(),
        )
        assertTrue(proc.send(hello))
        withTimeout(10_000) { while (!accepted.get()) delay(10) }
        val started = System.nanoTime()
        proc.close()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 4_000, "stubborn close took $elapsedMs ms")
        proc.close()
    }
}
