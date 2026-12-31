package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FilePrefsTest {
    @AfterTest
    fun reportFilesystemFixtureCounts() {
        println(FilesystemTestFixtures.summaryLine())
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-fileprefs-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    @Test
    fun putGetDeleteAndPersistenceAcrossInstances() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            assertNull(prefs.get("ui.theme"))
            assertNull(prefs.get("audio.volume"))

            prefs.put("ui.theme", "dark")
            prefs.put("audio.volume", "0.8")
            prefs.put("yt.visitorData", "Cgt2aXNpdG9y")
            assertEquals("dark", prefs.get("ui.theme"))
            assertEquals("0.8", prefs.get("audio.volume"))
            assertTrue(Files.isRegularFile(file))

            // A fresh instance reads the same values back from disk.
            val reloaded = FilePrefs(file)
            assertEquals("dark", reloaded.get("ui.theme"))
            assertEquals("0.8", reloaded.get("audio.volume"))
            assertEquals("Cgt2aXNpdG9y", reloaded.get("yt.visitorData"))

            // null deletes the key in memory and on disk.
            reloaded.put("audio.volume", null)
            assertNull(reloaded.get("audio.volume"))
            assertEquals("dark", reloaded.get("ui.theme"))
            assertNull(FilePrefs(file).get("audio.volume"))

            // Deleting a missing key and writing an equal value are harmless no-ops.
            reloaded.put("missing.key", null)
            reloaded.put("ui.theme", "dark")
            assertEquals(mapOf("ui.theme" to "dark", "yt.visitorData" to "Cgt2aXNpdG9y"), FilePrefs(file).snapshot())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun fileIsStableJsonObjectAndAtomicReplaceLeavesNoTempFiles() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            prefs.put("b.key", "2")
            prefs.put("a.key", "1")
            prefs.put("c.key", "three")

            val parsed = Json.parseToJsonElement(Files.readString(file)) as JsonObject
            assertEquals("1", parsed.getValue("a.key").jsonPrimitive.content)
            assertEquals("2", parsed.getValue("b.key").jsonPrimitive.content)
            assertEquals("three", parsed.getValue("c.key").jsonPrimitive.content)
            assertEquals(setOf("a.key", "b.key", "c.key"), parsed.keys)

            repeat(50) { i -> prefs.put("counter", i.toString()) }
            val files = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }
            assertEquals(listOf("prefs.json"), files, "failed/partial temp files must not be left behind")
            assertEquals("49", FilePrefs(file).get("counter"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun corruptFileIsQuarantinedAndStoreStartsEmpty() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            Files.writeString(file, "{ this is not valid json ]]]")
            val prefs = FilePrefs(file)
            assertNull(prefs.get("ui.theme"))
            assertTrue(prefs.snapshot().isEmpty())
            assertFalse(Files.exists(file), "the corrupt original should have been moved aside")

            val quarantined = Files.list(dir).use { s ->
                s.map { it.fileName.toString() }.filter { it.startsWith("prefs.json.corrupt-") }.toList()
            }
            assertEquals(1, quarantined.size, "expected one prefs.json.corrupt-<ts> file, got $quarantined")
            assertTrue(Files.readString(dir.resolve(quarantined.single())).contains("not valid json"))

            // The store still works and writes a fresh valid file.
            prefs.put("ui.theme", "light")
            assertEquals("light", prefs.get("ui.theme"))
            assertNotNull(Json.parseToJsonElement(Files.readString(file)) as? JsonObject)
            assertEquals("light", FilePrefs(file).get("ui.theme"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun nonObjectJsonAndNonStringValuesAreHandledSafely() {
        val dir = tempDir()
        try {
            val arrayFile = dir.resolve("array.json")
            Files.writeString(arrayFile, "[1, 2, 3]")
            val fromArray = FilePrefs(arrayFile)
            assertTrue(fromArray.snapshot().isEmpty())
            assertTrue(
                Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }
                    .any { it.startsWith("array.json.corrupt-") },
            )

            val mixedFile = dir.resolve("prefs.json")
            Files.writeString(mixedFile, """{"ok":"yes","number":5,"flag":true,"nested":{"a":1},"nothing":null}""")
            val mixed = FilePrefs(mixedFile)
            assertEquals("yes", mixed.get("ok"))
            assertNull(mixed.get("number"))
            assertNull(mixed.get("flag"))
            assertNull(mixed.get("nested"))
            assertNull(mixed.get("nothing"))
            assertEquals(mapOf("ok" to "yes"), mixed.snapshot())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun flushCreatesOrRecreatesTheFileAndRetriesAfterWriteFailure() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val empty = FilePrefs(file)
            assertFalse(Files.exists(file))
            assertTrue(empty.flush())
            assertEquals("{}", Files.readString(file))

            // Block the target path with a non-empty directory so the atomic move fails.
            val blockedDir = dir.resolve("blocked")
            Files.createDirectories(blockedDir.resolve("child"))
            Files.writeString(blockedDir.resolve("child").resolve("x.txt"), "x")
            val blocked = FilePrefs(blockedDir)
            blocked.put("ui.theme", "dark")
            assertEquals("dark", blocked.get("ui.theme"), "in-memory value still applies when disk write fails")
            assertTrue(Files.isDirectory(blockedDir), "failed write must not corrupt/replace an existing directory")

            // Once the obstacle is removed, an explicit flush writes the pending value.
            deleteRecursively(blockedDir)
            assertTrue(blocked.flush())
            assertEquals("dark", FilePrefs(blockedDir).get("ui.theme"))

            // Deleting the file behind a clean instance is repaired by flush().
            Files.delete(blockedDir)
            assertTrue(blocked.flush())
            assertEquals("dark", FilePrefs(blockedDir).get("ui.theme"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun concurrentPutsAndGetsAreThreadSafe() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            val threads = 8
            val perThread = 40
            val start = CountDownLatch(1)
            val done = CountDownLatch(threads)
            val failures = AtomicInteger()
            repeat(threads) { t ->
                Thread({
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        for (i in 0 until perThread) {
                            val key = "k.$t.$i"
                            prefs.put(key, "v-$t-$i")
                            if (prefs.get(key) != "v-$t-$i") failures.incrementAndGet()
                            // Also hammer one shared key to exercise replacement under contention.
                            prefs.put("shared", "$t-$i")
                            prefs.get("shared")
                        }
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }, "prefs-worker-$t").start()
            }
            start.countDown()
            assertTrue(done.await(30, TimeUnit.SECONDS), "worker threads did not finish in time")
            assertEquals(0, failures.get())

            val reloaded = FilePrefs(file)
            for (t in 0 until threads) {
                for (i in 0 until perThread) {
                    assertEquals("v-$t-$i", prefs.get("k.$t.$i"))
                    assertEquals("v-$t-$i", reloaded.get("k.$t.$i"))
                }
            }
            assertEquals(prefs.get("shared"), reloaded.get("shared"))
            assertEquals(threads * perThread + 1, reloaded.snapshot().size)
            // The final file is a valid JSON object with no leftovers.
            assertNotNull(Json.parseToJsonElement(Files.readString(file)) as? JsonObject)
            val siblings = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }
            assertEquals(listOf("prefs.json"), siblings)
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun profilePathOverrideStaysInTempDirAndNeverUsesLegacyPythonProfile() {
        val dir = tempDir()
        try {
            val resolved = DesktopProfile.resolveProfileDir(
                override = dir.toString(),
                os = DesktopOs.WINDOWS,
                env = mapOf(
                    "APPDATA" to "C:\\Users\\tester\\AppData\\Roaming",
                    "LOCALAPPDATA" to "C:\\Users\\tester\\AppData\\Local",
                ),
                home = "C:\\Users\\tester",
            )
            assertEquals(dir.toAbsolutePath().normalize(), resolved)
            val prefsFile = DesktopProfile.prefsFile(resolved)
            assertEquals(resolved.resolve("prefs.json"), prefsFile)
            assertTrue(prefsFile.startsWith(resolved))

            val prefs = FilePrefs(prefsFile)
            prefs.put("ui.theme", "system")
            assertTrue(Files.isRegularFile(dir.resolve("prefs.json")))

            // Pointing the override at the legacy Python profile is rejected.
            assertFailsWith<IllegalArgumentException> {
                DesktopProfile.resolveProfileDir(
                    override = "C:\\Users\\tester\\AppData\\Roaming\\xMusic",
                    os = DesktopOs.WINDOWS,
                    env = mapOf("APPDATA" to "C:\\Users\\tester\\AppData\\Roaming"),
                    home = "C:\\Users\\tester",
                )
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun putBatchIsTransactionalOnFailedWriteAndPendingFailClosedSurvivesNextFlush() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            prefs.put("consent", "0")
            prefs.put("other", "keep")
            var fail = true
            prefs.writeFailureForTest = { fail }

            // A failed batch never mutates the in-memory map and is not resurrected by a later write/flush.
            assertFalse(prefs.putBatch(mapOf("consent" to "1", "added" to "x")))
            assertEquals("0", prefs.get("consent"))
            assertNull(prefs.get("added"))
            assertEquals("0", FilePrefs(file).get("consent"))
            fail = false
            assertTrue(prefs.flush())
            assertEquals("0", FilePrefs(file).get("consent"))
            assertNull(FilePrefs(file).get("added"))

            // Failed withdrawal keeps the durable value visible while queuing a fail-closed revocation.
            prefs.put("consent", "1")
            fail = true
            assertFalse(prefs.putBatch(mapOf("consent" to "0")))
            assertEquals("1", prefs.get("consent"))
            prefs.stageFailClosed("consent", "0")
            assertTrue(prefs.hasPendingFailClosed("consent"))
            // Even an unrelated failed write leaves both durable view and pending revocation intact.
            assertFalse(prefs.putBatch(mapOf("other" to "later")))
            assertEquals("1", prefs.get("consent"))
            assertEquals("keep", prefs.get("other"))
            assertTrue(prefs.hasPendingFailClosed("consent"))
            // Once writes recover, the next flush persists the revocation and never the stale grant.
            fail = false
            assertTrue(prefs.flush())
            assertFalse(prefs.hasPendingFailClosed("consent"))
            assertEquals("0", prefs.get("consent"))
            assertEquals("0", FilePrefs(file).get("consent"))
            assertEquals("keep", FilePrefs(file).get("other"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun secretLikeKeysAreRejectedAndNeverWritten() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            prefs.put("yt.visitorData", "public-service-data")
            prefs.put("connect.name", "My PC")
            for (key in listOf("yt.cookie", "auth.password", "connect.device.token", "app.secret", "oauth.credential")) {
                assertFailsWith<IllegalArgumentException>("key $key must be rejected") {
                    prefs.put(key, "super-secret-value")
                }
            }
            val text = Files.readString(file)
            assertFalse(text.contains("super-secret-value"))
            assertFalse(text.contains("cookie"))
            assertTrue(text.contains("yt.visitorData"))
            assertEquals("My PC", prefs.get("connect.name"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun failedWriteDiagnosticsRedactRawPathsAndMessages() {
        val dir = tempDir()
        try {
            val blocked = dir.resolve("blocked-prefs")
            Files.createDirectories(blocked.resolve("child"))
            Files.writeString(blocked.resolve("child").resolve("x.txt"), "x")
            val err = java.io.ByteArrayOutputStream()
            val original = System.err
            System.setErr(java.io.PrintStream(err, true, "UTF-8"))
            try {
                val prefs = FilePrefs(blocked)
                prefs.put("ui.theme", "dark")
                assertFalse(prefs.flush())
            } finally {
                System.setErr(original)
            }
            val logged = err.toString("UTF-8")
            assertTrue(logged.contains("prefs: failed to save"))
            assertFalse(logged.contains(dir.toString()), "failed write log must not leak the profile path")
            assertFalse(logged.contains(blocked.toString()), "failed write log must not leak temp/target path details")
            assertFalse(logged.contains(".tmp"), "failed write log must not leak temp file names")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun durablePutNeverReportsCachedSuccessOnDiskFailure() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            assertTrue(prefs.putDurable("ui.theme", "dark"))
            prefs.writeFailureForTest = { true }
            assertFalse(prefs.putDurable("ui.theme", "light"))
            assertEquals("dark", prefs.get("ui.theme"), "failed durable write must not mutate cached value")
            assertEquals("dark", FilePrefs(file).get("ui.theme"))
            assertFalse(prefs.putDurable("new.marker", "1"))
            assertNull(prefs.get("new.marker"))
            prefs.writeFailureForTest = { false }
            assertTrue(prefs.putDurable("ui.theme", "light"))
            assertEquals("light", FilePrefs(file).get("ui.theme"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun rejectsSymlinkedPrefsTarget() {
        val dir = tempDir()
        try {
            val outsideDir = tempDir()
            try {
                val outside = outsideDir.resolve("real.json")
                Files.writeString(outside, """{"ui.theme":"external"}""")
                val link = dir.resolve("prefs-link.json")
                FilesystemTestFixtures.createSymlinkOrSkip(link, outside, "fileprefs-target")
                val prefs = FilePrefs(link)
                assertNull(prefs.get("ui.theme"), "linked prefs target must not be read")
                prefs.put("ui.theme", "dark")
                assertFalse(prefs.flush(), "linked prefs target must not be written")
                assertEquals("""{"ui.theme":"external"}""", Files.readString(outside))
                assertTrue(Files.isSymbolicLink(link), "failed write must not replace the symlink")
            } finally {
                deleteRecursively(outsideDir)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun rejectsSymlinkedPrefsParentDirectory() {
        val dir = tempDir()
        try {
            val realParent = dir.resolve("real-parent")
            Files.createDirectories(realParent)
            val parentLink = dir.resolve("linked-parent")
            FilesystemTestFixtures.createSymlinkOrSkip(parentLink, realParent, "fileprefs-parent")
            val prefs = FilePrefs(parentLink.resolve("prefs.json"))
            prefs.put("ui.theme", "dark")
            assertFalse(prefs.flush(), "prefs under linked parent must refuse to write")
            assertFalse(Files.exists(realParent.resolve("prefs.json")), "must not write through parent link")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun windowsJunctionPrefsPathIsRejected() {
        FilesystemTestFixtures.skipUnlessWindows("fileprefs-junction", kind = "windows-junction")
        val dir = tempDir()
        val target = dir.resolve("real")
        val link = dir.resolve("junc")
        try {
            Files.createDirectories(target)
            assertTrue(
                FilesystemTestFixtures.createJunctionOrFail(link, target),
                "Windows junction fixture creation must succeed in Windows CI",
            )
            assertTrue(DesktopPathSafety.isLinkOrReparsePoint(link))
            val prefs = FilePrefs(link.resolve("prefs.json"))
            prefs.put("ui.theme", "dark")
            assertFalse(prefs.flush(), "prefs under a Windows junction must refuse to write")
            assertFalse(Files.exists(target.resolve("prefs.json")))
        } finally {
            runCatching {
                val p = ProcessBuilder("cmd", "/c", "rmdir", link.toString()).start()
                p.waitFor()
            }
            deleteRecursively(dir)
        }
    }

    @Test
    fun transactionalBatchRestoresPreviousInMemoryValuesAfterFailure() {
        val dir = tempDir()
        try {
            val file = dir.resolve("prefs.json")
            val prefs = FilePrefs(file)
            prefs.put("discord.vencord.checkout.v1", "old-value")
            Files.delete(file)
            Files.createDirectories(file.resolve("blocker"))
            Files.writeString(file.resolve("blocker").resolve("x"), "x")

            assertFalse(prefs.putBatchTransactional(mapOf("discord.vencord.checkout.v1" to "session-only-new")))
            assertEquals("old-value", prefs.get("discord.vencord.checkout.v1"))

            deleteRecursively(file)
            // An unrelated successful write must not flush the rejected session-only value.
            assertTrue(prefs.putChecked("ui.theme", "dark"))
            val reloaded = FilePrefs(file)
            assertEquals("old-value", reloaded.get("discord.vencord.checkout.v1"))
            assertEquals("dark", reloaded.get("ui.theme"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun testHookAssertionFailuresAreNeverSwallowed() {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            prefs.beforeWriteSnapshotForTest = { throw AssertionError("before-write hook assertion") }
            val first = assertFailsWith<AssertionError> { prefs.put("ui.theme", "dark") }
            assertEquals("before-write hook assertion", first.message)
            prefs.beforeWriteSnapshotForTest = null

            prefs.afterTempFileSyncForTest = { throw AssertionError("after-temp-sync hook assertion") }
            val second = assertFailsWith<AssertionError> { prefs.put("ui.theme", "light") }
            assertEquals("after-temp-sync hook assertion", second.message)
        } finally {
            deleteRecursively(dir)
        }
    }
}
