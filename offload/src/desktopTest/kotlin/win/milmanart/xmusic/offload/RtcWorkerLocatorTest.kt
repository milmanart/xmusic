package win.milmanart.xmusic.offload

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RtcWorkerLocatorTest {
    private val exeName = "xmusic-rtc-worker.exe"

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-rtc-locator-test-")

    private fun cleanup(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun writeWorker(dir: Path, name: String = exeName): Path {
        Files.createDirectories(dir)
        val exe = dir.resolve(name).toAbsolutePath().normalize()
        Files.write(exe, byteArrayOf(1, 2, 3))
        return exe
    }

    private fun resolve(inputs: RtcWorkerPathInputs): File? = resolveRtcWorkerExecutable(inputs, isWindows = true)

    @Test
    fun resolvesPackagedWorkerNextToApp() {
        val root = tempDir()
        try {
            // cwd / user.dir layout (release launcher cwd is versions/<ver>/app).
            val cwd = root.resolve("cwd").also { Files.createDirectories(it) }
            val cwdExe = writeWorker(cwd).toFile()
            assertEquals(cwdExe, resolve(RtcWorkerPathInputs(userDir = cwd.toString())))

            // Release app/lib jar layout: jar's parent app directory contains the worker.
            val app = root.resolve("release/app").also { Files.createDirectories(it) }
            val appExe = writeWorker(app).toFile()
            val codeSourceDir = app.resolve("lib").also { Files.createDirectories(it) }
            assertEquals(appExe, resolve(RtcWorkerPathInputs(codeSourceDir = codeSourceDir.toString())))

            // CodeSource directory itself contains the worker (flat jpackage app dir).
            assertEquals(appExe, resolve(RtcWorkerPathInputs(codeSourceDir = app.toString())))

            // Jpackage image: launcher lives in <image>, jar under <image>/app.
            val jpackageImage = root.resolve("jpackage").also { Files.createDirectories(it) }
            val jpackageExe = writeWorker(jpackageImage).toFile()
            val jpackageApp = jpackageImage.resolve("app").also { Files.createDirectories(it) }
            assertEquals(
                jpackageExe,
                resolve(
                    RtcWorkerPathInputs(
                        codeSourceDir = jpackageApp.toString(),
                        jpackageAppPath = jpackageImage.resolve("xmusic.exe").toString(),
                    ),
                ),
            )
            assertEquals(
                jpackageExe,
                resolve(RtcWorkerPathInputs(jpackageAppPath = jpackageImage.resolve("xmusic.exe").toString())),
            )

            // Compose resources directory candidate.
            val resources = root.resolve("resources").also { Files.createDirectories(it) }
            val resourcesExe = writeWorker(resources).toFile()
            assertEquals(resourcesExe, resolve(RtcWorkerPathInputs(resourcesDir = resources.toString())))

            // Existing dev layout candidate is resolved relative to an isolated userDir, never a real repo build.
            val repoRoot = root.resolve("repo").also { Files.createDirectories(it) }
            val repoExe = writeWorker(repoRoot.resolve("native/win_rtc/build/windows-x64")).toFile()
            assertEquals(repoExe, resolve(RtcWorkerPathInputs(userDir = repoRoot.toString())))

            // Missing worker stays honestly null.
            val empty = root.resolve("empty").also { Files.createDirectories(it) }
            assertNull(resolve(RtcWorkerPathInputs(userDir = empty.toString())))
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun explicitOverridesAreAbsoluteNonSymlinkAndTakePrecedence() {
        val root = tempDir()
        try {
            val explicitDir = root.resolve("explicit").also { Files.createDirectories(it) }
            val explicitExe = writeWorker(explicitDir).toFile()
            val envDir = root.resolve("env").also { Files.createDirectories(it) }
            val envExe = writeWorker(envDir).toFile()
            val userDir = root.resolve("user").also { Files.createDirectories(it) }
            val userExe = writeWorker(userDir).toFile()
            val empty = root.resolve("empty").also { Files.createDirectories(it) }

            // Explicit property wins over env and packaged.
            assertEquals(
                explicitExe,
                resolve(
                    RtcWorkerPathInputs(
                        explicitWorker = explicitExe.absolutePath,
                        envWorker = envExe.absolutePath,
                        userDir = userDir.toString(),
                    ),
                ),
            )
            // Env wins over packaged.
            assertEquals(
                envExe,
                resolve(RtcWorkerPathInputs(envWorker = envExe.absolutePath, userDir = userDir.toString())),
            )
            // Release jvmArgs contract: -Dxmusic.rtc.worker.dir=. resolves against user.dir.
            assertEquals(
                userExe,
                resolve(RtcWorkerPathInputs(explicitDir = ".", userDir = userDir.toString())),
            )
            assertEquals(
                explicitExe,
                resolve(RtcWorkerPathInputs(explicitDir = explicitDir.toString(), userDir = userDir.toString())),
            )

            // Relative explicit worker override is rejected (not resolved against userDir), fail-closed.
            assertNull(
                resolve(
                    RtcWorkerPathInputs(
                        explicitWorker = exeName,
                        userDir = userDir.toString(),
                    ),
                ),
            )
            assertNull(
                resolve(
                    RtcWorkerPathInputs(
                        explicitDir = ".",
                        userDir = null,
                    ),
                ),
            )
            // Missing explicit override is rejected fail-closed without falling through to a packaged worker.
            assertNull(
                resolve(
                    RtcWorkerPathInputs(
                        explicitWorker = root.resolve("missing/$exeName").toString(),
                        userDir = userDir.toString(),
                    ),
                ),
            )
            assertNull(resolve(RtcWorkerPathInputs(explicitWorker = "bad\u0000path", userDir = userDir.toString())))

            // Wrong filename is rejected for explicit and packaged candidates.
            val wrongName = writeWorker(root.resolve("wrong"), "other-worker.exe").toFile()
            assertNull(resolve(RtcWorkerPathInputs(explicitWorker = wrongName.absolutePath)))
            assertNull(resolve(RtcWorkerPathInputs(userDir = wrongName.parentFile.absolutePath)))
            assertNull(resolve(RtcWorkerPathInputs(explicitDir = root.resolve("empty").toString())))

            // Symlinked worker files are rejected in both explicit and packaged positions.
            val linkDir = root.resolve("link").also { Files.createDirectories(it) }
            val link = linkDir.resolve(exeName)
            val linked = runCatching { Files.createSymbolicLink(link, explicitExe.toPath()) }.isSuccess
            if (linked) {
                assertNull(resolve(RtcWorkerPathInputs(explicitWorker = link.toString(), userDir = empty.toString())))
                assertNull(resolve(RtcWorkerPathInputs(userDir = linkDir.toString())))
            }
            assertTrue(explicitExe.isFile)
        } finally {
            cleanup(root)
        }
    }
}
