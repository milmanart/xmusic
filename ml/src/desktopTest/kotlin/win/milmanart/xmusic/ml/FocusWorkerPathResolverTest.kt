package win.milmanart.xmusic.ml

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FocusWorkerPathResolverTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-focus-resolver-test-")

    private fun cleanup(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun writeWorker(dir: Path, name: String = FOCUS_WORKER_EXE_NAME): Path {
        Files.createDirectories(dir)
        val exe = dir.resolve(name).toAbsolutePath().normalize()
        Files.write(exe, byteArrayOf(1, 2, 3))
        return exe
    }

    private fun assertEqualsNormalized(expected: Path, actual: Path?) {
        assertEquals(expected.toAbsolutePath().normalize(), actual)
    }

    @Test
    fun resolvesPackagedWorkerNextToAppWithoutSearchingRepositoryBuildDirs() {
        val root = tempDir()
        try {
            // cwd / user.dir layout (native launcher cwd is versions/<ver>/app).
            val cwd = root.resolve("cwd").also { Files.createDirectories(it) }
            val cwdExe = writeWorker(cwd)
            assertEqualsNormalized(
                cwdExe,
                resolveFocusWorkerExecutable(FocusWorkerPathInputs(userDir = cwd.toString())),
            )

            // Release app/lib jar layout: the jar's parent directory app/ is the app directory.
            val app = root.resolve("release/app").also { Files.createDirectories(it) }
            val appExe = writeWorker(app)
            val codeSourceDir = app.resolve("lib").also { Files.createDirectories(it) }
            assertEqualsNormalized(
                appExe,
                resolveFocusWorkerExecutable(FocusWorkerPathInputs(codeSourceDir = codeSourceDir.toString())),
            )

            // Jpackage layout: jar lives in <image>/app, worker may sit next to the launcher exe in <image>.
            val jpackageImage = root.resolve("jpackage").also { Files.createDirectories(it) }
            val jpackageExe = writeWorker(jpackageImage)
            val jpackageApp = jpackageImage.resolve("app").also { Files.createDirectories(it) }
            assertEqualsNormalized(
                jpackageExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(
                        codeSourceDir = jpackageApp.toString(),
                        jpackageAppPath = jpackageImage.resolve("xmusic.exe").toString(),
                    ),
                ),
            )
            // jpackage.app-path parent candidate also works on its own.
            assertEqualsNormalized(
                jpackageExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(jpackageAppPath = jpackageImage.resolve("xmusic.exe").toString()),
                ),
            )

            // Compose application resources directory candidate.
            val resources = root.resolve("resources").also { Files.createDirectories(it) }
            val resourcesExe = writeWorker(resources)
            assertEqualsNormalized(
                resourcesExe,
                resolveFocusWorkerExecutable(FocusWorkerPathInputs(resourcesDir = resources.toString())),
            )

            // Repository build layout is never searched implicitly; only a matching cwd layout is accepted.
            val fakeRepo = root.resolve("repo").also { Files.createDirectories(it) }
            writeWorker(fakeRepo.resolve("native/win_focus_worker/build/windows-x64"))
            assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(userDir = fakeRepo.toString())))

            // Missing worker stays honestly null.
            val empty = root.resolve("empty").also { Files.createDirectories(it) }
            assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(userDir = empty.toString())))
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun rejectsRelativeMissingWrongNameAndSymlinkCandidates() {
        val root = tempDir()
        try {
            val validDir = root.resolve("valid").also { Files.createDirectories(it) }
            val validExe = writeWorker(validDir)
            val empty = root.resolve("empty").also { Files.createDirectories(it) }

            // Relative explicit worker is rejected (not resolved against user.dir).
            assertNull(
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(explicitWorker = "xmusic-focus-worker.exe", userDir = empty.toString()),
                ),
            )
            // A relative explicit override is skipped, so a packaged candidate can still be used honestly.
            assertEqualsNormalized(
                validExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(explicitWorker = "xmusic-focus-worker.exe", userDir = validDir.toString()),
                ),
            )
            // Missing and malformed explicit paths are rejected without throwing.
            assertNull(
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(explicitWorker = root.resolve("missing/xmusic-focus-worker.exe").toString()),
                ),
            )
            assertNull(
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(explicitWorker = "bad\u0000path"),
                ),
            )

            // Wrong filename is rejected for explicit files, explicit directories and packaged candidates.
            val wrongName = writeWorker(root.resolve("wrong"), "other-worker.exe")
            assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(explicitWorker = wrongName.toString())))
            assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(explicitDir = wrongName.parent.toString())))
            assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(userDir = wrongName.parent.toString())))

            // Symlinked worker files are rejected in both explicit and packaged positions.
            val linkDir = root.resolve("link").also { Files.createDirectories(it) }
            val link = linkDir.resolve(FOCUS_WORKER_EXE_NAME)
            val linked = runCatching { Files.createSymbolicLink(link, validExe) }.isSuccess
            if (linked) {
                assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(explicitWorker = link.toString())))
                assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(userDir = linkDir.toString())))
            }

            // Wrong name passed through the explicit dir property is rejected.
            assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(explicitDir = root.resolve("empty").toString())))
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun explicitPropertiesAndEnvironmentTakePrecedenceOverPackagedDiscovery() {
        val root = tempDir()
        try {
            val explicitDir = root.resolve("explicit").also { Files.createDirectories(it) }
            val explicitExe = writeWorker(explicitDir)
            val envDir = root.resolve("env").also { Files.createDirectories(it) }
            val envExe = writeWorker(envDir)
            val userDir = root.resolve("user").also { Files.createDirectories(it) }
            val userExe = writeWorker(userDir)

            // Explicit file property wins over explicit dir/env/packaged.
            assertEqualsNormalized(
                explicitExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(
                        explicitWorker = explicitExe.toString(),
                        explicitDir = envDir.toString(),
                        envWorker = envExe.toString(),
                        envDir = envDir.toString(),
                        userDir = userDir.toString(),
                    ),
                ),
            )
            // Explicit dir property wins over env and packaged.
            assertEqualsNormalized(
                explicitExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(
                        explicitDir = explicitDir.toString(),
                        envWorker = envExe.toString(),
                        userDir = userDir.toString(),
                    ),
                ),
            )
            // Explicit env wins over packaged candidates.
            assertEqualsNormalized(
                envExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(
                        envWorker = envExe.toString(),
                        userDir = userDir.toString(),
                    ),
                ),
            )
            assertEqualsNormalized(
                envExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(
                        envDir = envDir.toString(),
                        userDir = userDir.toString(),
                    ),
                ),
            )
            // An invalid explicit property falls through to env/packaged.
            assertEqualsNormalized(
                envExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(
                        explicitWorker = root.resolve("missing/xmusic-focus-worker.exe").toString(),
                        envWorker = envExe.toString(),
                        userDir = userDir.toString(),
                    ),
                ),
            )
            assertEqualsNormalized(
                userExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(
                        explicitWorker = root.resolve("missing/xmusic-focus-worker.exe").toString(),
                        userDir = userDir.toString(),
                    ),
                ),
            )
            // Release jvmArgs contract: -Dxmusic.focus.worker.dir=. resolves against user.dir.
            assertEqualsNormalized(
                userExe,
                resolveFocusWorkerExecutable(
                    FocusWorkerPathInputs(explicitDir = ".", userDir = userDir.toString()),
                ),
            )
            // A relative directory without an absolute user.dir is not guessed from the test cwd.
            assertNull(resolveFocusWorkerExecutable(FocusWorkerPathInputs(explicitDir = ".")))
            assertTrue(userExe.isAbsolute)
        } finally {
            cleanup(root)
        }
    }
}
