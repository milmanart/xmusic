package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopLegacyMigrationTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-legacy-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (!DesktopPathSafety.isLinkOrReparsePoint(path)) {
            val attrs = runCatching {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull()
            if (attrs?.isDirectory == true) {
                runCatching { Files.newDirectoryStream(path).use { it.toList() } }
                    .getOrDefault(emptyList()).forEach { deleteTree(it) }
            }
        }
        runCatching { Files.deleteIfExists(path) }
    }

    private fun writeFile(path: Path, text: String) {
        path.parent?.let { Files.createDirectories(it) }
        Files.writeString(path, text, Charsets.UTF_8)
    }

    private fun snapshot(root: Path): Map<String, List<Byte>> {
        val result = LinkedHashMap<String, List<Byte>>()
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.forEach { file ->
                result[root.relativize(file).toString().replace('\\', '/')] = Files.readAllBytes(file).toList()
            }
        }
        return result
    }

    private fun makeLegacySource(base: Path): Path {
        val source = base.resolve("legacy-xMusic")
        writeFile(source.resolve("prefs.json"), "{\"theme\":\"dark\"}")
        writeFile(source.resolve("history").resolve("personalization.db"), "legacy-db")
        writeFile(source.resolve("history").resolve("notes.txt"), "notes")
        return source
    }

    @Test
    fun detectionFindsExistingLegacyLocationsReadOnly() {
        val base = tempDir()
        try {
            val local = base.resolve("LocalAppData")
            val roaming = base.resolve("Roaming")
            val localProfile = local.resolve("xMusic")
            val localInstall = local.resolve("Programs").resolve("xMusic")
            val roamingProfile = roaming.resolve("xMusic")
            writeFile(localProfile.resolve("prefs.json"), "p")
            writeFile(localInstall.resolve("xMusic.exe"), "MZ")
            writeFile(roamingProfile.resolve("settings.json"), "{}")
            val env = mapOf("LOCALAPPDATA" to local.toString(), "APPDATA" to roaming.toString())

            val detected = DesktopLegacyMigration.detectLegacyLocations(
                os = DesktopOs.WINDOWS,
                env = env,
                home = base.resolve("home").toString(),
            )
            assertEquals(setOf("legacy-local-profile", "legacy-install", "legacy-roaming-profile"), detected.map { it.kind }.toSet())
            for (location in detected) {
                assertTrue(Files.isDirectory(location.path))
                assertTrue(location.fileCount >= 1)
            }
            assertTrue(DesktopLegacyMigration.detectLegacyLocations(os = DesktopOs.OTHER, env = env).isEmpty())

            // Missing locations appear only with includeMissing=true, and detection never creates them.
            val emptyEnv = mapOf("LOCALAPPDATA" to base.resolve("none").toString())
            val missing = DesktopLegacyMigration.detectLegacyLocations(
                os = DesktopOs.WINDOWS,
                env = emptyEnv,
                home = base.resolve("home2").toString(),
                includeMissing = true,
            )
            assertEquals(2, missing.size)
            assertTrue(missing.all { it.fileCount == 0 })
            assertTrue(missing.none { Files.exists(it.path) })
            val missingWithHome = DesktopLegacyMigration.detectLegacyLocations(
                os = DesktopOs.WINDOWS,
                env = mapOf(),
                home = base.resolve("home3").toString(),
                includeMissing = true,
            )
            assertEquals(1, missingWithHome.size)
            assertFalse(Files.exists(missingWithHome.first().path))

            // A link at a legacy location is not reported/followed.
            val linkBase = base.resolve("links")
            Files.createDirectories(linkBase)
            val real = base.resolve("real-legacy")
            writeFile(real.resolve("secret.txt"), "outside")
            val link = linkBase.resolve("xMusic")
            val linked = runCatching { Files.createSymbolicLink(link, real) }.isSuccess
            if (linked) {
                val viaLink = DesktopLegacyMigration.detectLegacyLocations(
                    os = DesktopOs.WINDOWS,
                    env = mapOf("LOCALAPPDATA" to linkBase.toString()),
                    home = base.resolve("home4").toString(),
                )
                assertTrue(viaLink.none { it.path == link.toAbsolutePath().normalize() })
            }

            val inspected = assertNotNull(DesktopLegacyMigration.inspectLegacyTree(real))
            assertEquals(1, inspected.fileCount)
            assertTrue(inspected.totalBytes > 0)
            assertNull(DesktopLegacyMigration.inspectLegacyTree(base.resolve("missing")))
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun backupRequiresConsentAndPreservesSourceAndExistingProfile() {
        val base = tempDir()
        try {
            val source = makeLegacySource(base)
            val destination = base.resolve("xMusic-Unified")
            writeFile(destination.resolve("prefs.json"), "{\"unified\":true}")
            val before = snapshot(source)

            val refused = DesktopLegacyMigration.backupLegacyData(
                source = source,
                destinationProfile = destination,
                consent = false,
                hooks = LegacyMigrationHooks(backupId = "b0", nowMillis = { 1000L }),
            )
            assertFalse(refused.ok)
            assertTrue(refused.error.orEmpty().contains("consent"))
            assertFalse(Files.exists(destination.resolve("legacy-backup")))

            val hooks = LegacyMigrationHooks(
                backupId = "backup-1",
                nowMillis = { 1_700_000_000_000L },
                afterCopyFile = { relative, staged ->
                    if (relative == "prefs.json") {
                        assertTrue(relative.isNotEmpty() && staged.fileName.toString() == "prefs.json")
                    }
                },
            )
            val result = DesktopLegacyMigration.backupLegacyData(source, destination, consent = true, hooks = hooks)
            assertTrue(result.ok, result.error)
            assertFalse(result.rolledBack)
            assertEquals(3, result.fileCount)
            assertTrue(result.totalBytes > 0)
            val backup = assertNotNull(result.backupDir)
            assertEquals(destination.resolve("legacy-backup").resolve("backup-1"), backup)
            assertTrue(Files.isRegularFile(backup.resolve(DesktopLegacyMigration.MANIFEST_FILE_NAME)))
            assertEquals("legacy-db", Files.readString(backup.resolve("history").resolve("personalization.db")))
            assertEquals("notes", Files.readString(backup.resolve("history").resolve("notes.txt")))
            assertEquals("{\"theme\":\"dark\"}", Files.readString(backup.resolve("prefs.json")))
            assertEquals(before, snapshot(source), "source legacy tree must remain byte-identical")
            assertEquals("{\"unified\":true}", Files.readString(destination.resolve("prefs.json")))
            assertFalse(Files.exists(destination.resolve("legacy-backup").resolve(".backup-1.tmp")))

            // Repeating the same backup id refuses to overwrite an existing validated backup.
            val duplicate = DesktopLegacyMigration.backupLegacyData(
                source, destination, consent = true, hooks = LegacyMigrationHooks(backupId = "backup-1"),
            )
            assertFalse(duplicate.ok)
            assertTrue(Files.isDirectory(backup))

            // Overlapping source/destination and missing source are rejected.
            assertFalse(DesktopLegacyMigration.backupLegacyData(source, source.resolve("nested"), true).ok)
            assertFalse(DesktopLegacyMigration.backupLegacyData(base.resolve("missing"), destination, true).ok)
            assertFalse(
                DesktopLegacyMigration.backupLegacyData(
                    source, destination, true, LegacyMigrationHooks(backupId = "../escape"),
                ).ok,
            )
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun backupRollsBackOnCopyFailureCorruptionAndLinks() {
        val base = tempDir()
        try {
            val source = makeLegacySource(base)
            val before = snapshot(source)

            // Copy failure leaves no staging or final backup and the source untouched.
            val destination = base.resolve("profile")
            val failed = DesktopLegacyMigration.backupLegacyData(
                source,
                destination,
                consent = true,
                hooks = LegacyMigrationHooks(backupId = "fail-copy", failCopyFor = "prefs.json"),
            )
            assertFalse(failed.ok)
            assertTrue(failed.rolledBack)
            assertNull(failed.backupDir)
            assertEquals(before, snapshot(source))
            val backupRoot = destination.resolve("legacy-backup")
            if (Files.isDirectory(backupRoot)) {
                val leftovers = Files.list(backupRoot).use { it.toList() }
                assertTrue(leftovers.isEmpty(), "failed flat copy left files: $leftovers")
            }

            // Staged corruption is detected during validation and rolled back.
            val corrupted = DesktopLegacyMigration.backupLegacyData(
                source,
                destination,
                consent = true,
                hooks = LegacyMigrationHooks(
                    backupId = "corrupt-stage",
                    afterCopyFile = { relative, staged ->
                        if (relative == "prefs.json") Files.writeString(staged, "{\"tampered\":true}")
                    },
                ),
            )
            assertFalse(corrupted.ok)
            assertTrue(corrupted.rolledBack)
            assertNull(corrupted.backupDir)
            assertEquals(before, snapshot(source))
            assertFalse(Files.exists(backupRoot.resolve("corrupt-stage")))
            assertFalse(Files.exists(backupRoot.resolve(".corrupt-stage.tmp")))

            // Source with a link/reparse point is refused and never followed.
            val outside = base.resolve("outside-secret.txt")
            writeFile(outside, "secret")
            val link = source.resolve("evil-link")
            val linked = runCatching { Files.createSymbolicLink(link, outside) }.isSuccess
            if (linked) {
                val refused = DesktopLegacyMigration.backupLegacyData(
                    source, destination, consent = true, hooks = LegacyMigrationHooks(backupId = "link-source"),
                )
                assertFalse(refused.ok)
                assertTrue(Files.exists(outside))
                assertTrue(Files.exists(source.resolve("prefs.json")))
                assertFalse(Files.exists(backupRoot.resolve("link-source")))
            }
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun wipeRequiresDoubleConsentAndValidatedBackup() {
        val base = tempDir()
        try {
            val source = makeLegacySource(base)
            val destination = base.resolve("profile")
            val backup = assertNotNull(
                DesktopLegacyMigration.backupLegacyData(
                    source, destination, consent = true, hooks = LegacyMigrationHooks(backupId = "valid"),
                ).backupDir,
            )
            val sibling = base.resolve("unrelated-sibling")
            writeFile(sibling.resolve("keep.txt"), "keep")
            val before = snapshot(source)

            // Either confirmation flag missing -> no deletion.
            assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, explicitConsent = false, confirmWipe = false).ok)
            assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, explicitConsent = true, confirmWipe = false).ok)
            assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, explicitConsent = false, confirmWipe = true).ok)
            assertEquals(before, snapshot(source))

            // Corrupted backup is re-validated before any wipe.
            val backupFile = backup.resolve("prefs.json")
            val originalBackup = Files.readAllBytes(backupFile).toList()
            Files.writeString(backupFile, "corrupted")
            val refusedCorrupt = DesktopLegacyMigration.wipeLegacyData(source, backup, explicitConsent = true, confirmWipe = true)
            assertFalse(refusedCorrupt.ok)
            assertEquals(before, snapshot(source))
            Files.write(backupFile, originalBackup.toByteArray())

            // Backup from another source path cannot authorize wiping a different tree.
            val otherSource = makeLegacySource(base.resolve("other"))
            val refusedMismatch = DesktopLegacyMigration.wipeLegacyData(otherSource, backup, explicitConsent = true, confirmWipe = true)
            assertFalse(refusedMismatch.ok)
            assertTrue(Files.exists(otherSource.resolve("prefs.json")))

            // A link appearing in the source after backup blocks the wipe without deleting anything.
            val outside = base.resolve("outside.txt")
            writeFile(outside, "outside")
            val link = source.resolve("later-link")
            val linked = runCatching { Files.createSymbolicLink(link, outside) }.isSuccess
            if (linked) {
                val refusedLink = DesktopLegacyMigration.wipeLegacyData(source, backup, explicitConsent = true, confirmWipe = true)
                assertFalse(refusedLink.ok)
                assertTrue(Files.exists(outside))
                assertTrue(Files.exists(source.resolve("prefs.json")))
                Files.deleteIfExists(link)
            }

            // Wipe target overlapping backup/source root is rejected.
            assertFalse(
                DesktopLegacyMigration.wipeLegacyData(
                    base, backup, explicitConsent = true, confirmWipe = true,
                ).ok,
            )

            // Valid backup + both consents removes the legacy tree only; backup and sibling remain untouched.
            val wiped = DesktopLegacyMigration.wipeLegacyData(source, backup, explicitConsent = true, confirmWipe = true)
            assertTrue(wiped.ok, wiped.error)
            assertTrue(wiped.removed)
            assertEquals(3, wiped.removedFiles)
            assertFalse(Files.exists(source))
            assertTrue(Files.isRegularFile(backup.resolve("prefs.json")))
            assertTrue(Files.isRegularFile(backup.resolve(DesktopLegacyMigration.MANIFEST_FILE_NAME)))
            assertEquals("keep", Files.readString(sibling.resolve("keep.txt")))
            assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, explicitConsent = true, confirmWipe = true).ok)
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun wipeRejectsSourceChangesOmittedFilesConcurrentMutationAndLocks() {
        val base = tempDir()
        try {
            fun freshFixture(name: String): Triple<Path, Path, Path> {
                val fixtureBase = base.resolve(name)
                val source = makeLegacySource(fixtureBase)
                val destination = fixtureBase.resolve("profile")
                val backup = assertNotNull(
                    DesktopLegacyMigration.backupLegacyData(
                        source, destination, consent = true, hooks = LegacyMigrationHooks(backupId = "valid"),
                    ).backupDir,
                )
                return Triple(fixtureBase, source, backup)
            }

            // Added file after backup.
            run {
                val (_, source, backup) = freshFixture("added")
                writeFile(source.resolve("new-history.db"), "unbacked")
                assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, true, true).ok)
                assertTrue(Files.exists(source.resolve("new-history.db")))
                assertTrue(Files.exists(source.resolve("prefs.json")))
            }
            // Changed file after backup.
            run {
                val (_, source, backup) = freshFixture("changed")
                writeFile(source.resolve("prefs.json"), "{\"theme\":\"changed\"}")
                assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, true, true).ok)
                assertTrue(Files.exists(source.resolve("prefs.json")))
            }
            // Removed file after backup.
            run {
                val (_, source, backup) = freshFixture("removed")
                Files.delete(source.resolve("history").resolve("notes.txt"))
                assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, true, true).ok)
                assertTrue(Files.exists(source.resolve("prefs.json")))
            }
            // Omitted manifest entry (backup independently scanned) and extra backup file.
            run {
                val (_, source, backup) = freshFixture("omitted")
                val manifestPath = backup.resolve(DesktopLegacyMigration.MANIFEST_FILE_NAME)
                val obj = Json.parseToJsonElement(Files.readString(manifestPath)) as JsonObject
                val files = (obj["files"] as JsonArray).filter { element ->
                    ((element as JsonObject)["path"] as JsonPrimitive).content != "history/notes.txt"
                }
                val modified = JsonObject(obj.toMutableMap().also { it["files"] = JsonArray(files) })
                Files.writeString(manifestPath, modified.toString() + "\n", Charsets.UTF_8)
                // Backup still has notes.txt which manifest omits -> independent backup scan mismatch.
                assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, true, true).ok)
                assertTrue(Files.exists(source.resolve("history").resolve("notes.txt")))
                // Remove the unlisted backup file too: manifest/backup agree but source has an extra file.
                Files.delete(backup.resolve("history").resolve("notes.txt"))
                assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, true, true).ok)
                assertTrue(Files.exists(source.resolve("history").resolve("notes.txt")))
                assertTrue(Files.exists(source.resolve("prefs.json")))
            }
            // Concurrent mutation injected after validation before deletion is detected and nothing is deleted.
            run {
                val (_, source, backup) = freshFixture("concurrent")
                val refused = DesktopLegacyMigration.wipeLegacyData(
                    source,
                    backup,
                    explicitConsent = true,
                    confirmWipe = true,
                    hooks = LegacyWipeHooks(afterValidation = {
                        Files.writeString(source.resolve("prefs.json"), "{\"theme\":\"raced\"}")
                    }),
                )
                assertFalse(refused.ok)
                assertTrue(Files.exists(source.resolve("prefs.json")))
                assertTrue(Files.exists(source.resolve("history").resolve("notes.txt")))
            }
            // Locked file fails before deleting anything.
            run {
                val (_, source, backup) = freshFixture("locked")
                val lockedPath = source.resolve("prefs.json")
                FileChannel.open(lockedPath, StandardOpenOption.WRITE).use { channel ->
                    val heldLock = channel.lock()
                    try {
                        val refused = DesktopLegacyMigration.wipeLegacyData(source, backup, true, true)
                        assertFalse(refused.ok)
                        assertTrue(refused.error.orEmpty().contains("locked"))
                        assertTrue(Files.exists(lockedPath))
                        assertTrue(Files.exists(source.resolve("history").resolve("notes.txt")))
                    } finally {
                        heldLock.release()
                    }
                }
            }
            // Extra file added into committed backup after backup is caught by independent scan.
            run {
                val (_, source, backup) = freshFixture("extra-backup")
                writeFile(backup.resolve("extra.txt"), "extra")
                assertFalse(DesktopLegacyMigration.wipeLegacyData(source, backup, true, true).ok)
                assertTrue(Files.exists(source.resolve("prefs.json")))
            }
        } finally {
            deleteTree(base)
        }
    }
}
