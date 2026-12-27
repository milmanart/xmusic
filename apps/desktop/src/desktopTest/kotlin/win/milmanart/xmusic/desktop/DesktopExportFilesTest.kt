package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.tr
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopExportFilesTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-export-files-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (!DesktopPathSafety.isLinkOrReparsePoint(path)) {
            val attrs = runCatching {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull()
            if (attrs?.isDirectory == true) {
                runCatching {
                    Files.newDirectoryStream(path).use { stream -> stream.toList() }
                }.getOrDefault(emptyList()).forEach { deleteTree(it) }
            }
        }
        runCatching { Files.deleteIfExists(path) }
    }

    private fun profileDir(base: Path): Path =
        base.resolve("profile").also { Files.createDirectories(it) }

    private fun tempNames(directory: Path): List<String> =
        Files.list(directory).use { stream ->
            stream.map { it.fileName.toString() }
                .filter { it.startsWith(".xmusic-export-") || it.endsWith(".tmp") }
                .toList()
        }

    private fun assertNoTempFiles(directory: Path) {
        assertTrue(tempNames(directory).isEmpty(), "temporary export files must be cleaned: ${tempNames(directory)}")
    }

    @Test
    fun rejectsProfileDbWalAndOutsideHardLinkBeforeEmit() {
        val base = tempDir()
        val profile = profileDir(base)
        val db = profile.resolve("personalization.db")
        val wal = profile.resolve("personalization.db-wal")
        val shm = profile.resolve("personalization.db-shm")
        val prefs = DesktopProfile.prefsFile(profile)
        val downloads = profile.resolve("downloads").also { Files.createDirectories(it) }
        val downloadFile = downloads.resolve("index.json")
        Files.writeString(db, "db-bytes", Charsets.UTF_8)
        Files.writeString(wal, "wal-bytes", Charsets.UTF_8)
        Files.writeString(shm, "shm-bytes", Charsets.UTF_8)
        Files.writeString(prefs, "{\"ui.theme\":\"dark\"}", Charsets.UTF_8)
        Files.writeString(downloadFile, "{\"version\":1}", Charsets.UTF_8)

        fun reject(destination: Path, parentForTempCheck: Path) {
            var emitCalls = 0
            var confirmCalls = 0
            assertFailsWith<IOException>("destination must be rejected: $destination") {
                DesktopExportFiles.write<Int>(
                    profile = profile,
                    destination = destination,
                    confirm = { confirmCalls++; true },
                    emit = { out -> emitCalls++; out.write(1); 1 },
                )
            }
            assertEquals(0, emitCalls, "rejected destination must not invoke emit")
            assertEquals(0, confirmCalls, "rejected destination must not prompt")
            assertNoTempFiles(parentForTempCheck)
        }

        try {
            assertEquals("db-bytes", Files.readString(db))
            reject(profile, base)
            reject(db, profile)
            reject(wal, profile)
            reject(shm, profile)
            reject(prefs, profile)
            reject(downloadFile, downloads)
            reject(downloads.resolve("export.jsonl"), downloads)

            // An outside hard link to a profile DB file is the same file and must be rejected before prompting/emit.
            val outside = base.resolve("outside").also { Files.createDirectories(it) }
            val hardLink = outside.resolve("alias.bin")
            Files.createLink(hardLink, db)
            reject(hardLink, outside)
            assertEquals("db-bytes", Files.readString(hardLink), "hard-linked profile file must remain unchanged")
            assertEquals("db-bytes", Files.readString(db))
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun rejectsSymlinkAndJunctionBackIntoProfile() {
        val base = tempDir()
        val profile = profileDir(base)
        val db = profile.resolve("personalization.db")
        Files.writeString(db, "db-bytes", Charsets.UTF_8)
        val outside = base.resolve("outside").also { Files.createDirectories(it) }
        val junction = outside.resolve("alias-to-profile")
        val symlinkFile = outside.resolve("link-to-db.jsonl")
        val danglingLink = outside.resolve("dangling.jsonl")
        var junctionCreated = false
        try {
            fun reject(destination: Path, label: String) {
                var emitCalls = 0
                var confirmCalls = 0
                assertFailsWith<IOException>(label) {
                    DesktopExportFiles.write<Int>(
                        profile = profile,
                        destination = destination,
                        confirm = { confirmCalls++; true },
                        emit = { out -> emitCalls++; out.write(1); 1 },
                    )
                }
                assertEquals(0, emitCalls, "$label: emit must not run")
                assertEquals(0, confirmCalls, "$label: confirm must not run")
                assertNoTempFiles(outside)
                assertNoTempFiles(profile)
            }

            if (DesktopOs.current() == DesktopOs.WINDOWS) {
                val process = ProcessBuilder(
                    "cmd.exe",
                    "/c",
                    "mklink",
                    "/J",
                    junction.toString(),
                    profile.toString(),
                ).redirectErrorStream(true).start()
                val output = process.inputStream.readAllBytes()
                val code = process.waitFor()
                junctionCreated = code == 0 && Files.exists(junction, LinkOption.NOFOLLOW_LINKS)
                assertTrue(
                    junctionCreated,
                    "real Windows junction fixture must be created (exit=$code, output=${String(output)})",
                )
                assertTrue(DesktopPathSafety.isLinkOrReparsePoint(junction), "junction must be detected as a reparse point")
                reject(junction.resolve("export.jsonl"), "junction parent back into profile")
                reject(junction, "junction itself as destination")
            }

            val symlinkCreated = runCatching {
                Files.createSymbolicLink(symlinkFile, db)
                Files.isSymbolicLink(symlinkFile)
            }.getOrDefault(false)
            if (symlinkCreated) {
                reject(symlinkFile, "final symlink to profile db")
                assertTrue(Files.exists(symlinkFile, LinkOption.NOFOLLOW_LINKS))
            }
            val danglingCreated = runCatching {
                Files.createSymbolicLink(danglingLink, outside.resolve("missing-target.jsonl"))
                Files.isSymbolicLink(danglingLink)
            }.getOrDefault(false)
            if (danglingCreated) {
                reject(danglingLink, "dangling final symlink")
                assertTrue(Files.isSymbolicLink(danglingLink), "dangling symlink must be preserved")
            }
            assertEquals("db-bytes", Files.readString(db))
        } finally {
            if (junctionCreated) runCatching { Files.deleteIfExists(junction) }
            deleteTree(outside)
            deleteTree(profile)
            deleteTree(base)
        }
    }

    @Test
    fun declineAndInterruptedExportPreserveExistingBytes() {
        val base = tempDir()
        val profile = profileDir(base)
        val destination = base.resolve("action-log.jsonl")
        Files.writeString(destination, "old-action-log", Charsets.UTF_8)
        try {
            var confirmCalls = 0
            var emitCalls = 0
            val cancelled = DesktopExportFiles.write<Int>(
                profile = profile,
                destination = destination,
                confirm = { path ->
                    confirmCalls++
                    assertEquals(destination.toAbsolutePath().normalize(), path)
                    false
                },
                emit = { out ->
                    emitCalls++
                    out.write("new".toByteArray(Charsets.UTF_8))
                    1
                },
            )
            assertNull(cancelled, "declining replacement must cancel")
            assertEquals(1, confirmCalls)
            assertEquals(0, emitCalls, "decline must not create temp or invoke emit")
            assertEquals("old-action-log", Files.readString(destination))
            assertNoTempFiles(base)

            // Interrupted JSONL export.
            confirmCalls = 0
            emitCalls = 0
            assertFailsWith<IOException> {
                DesktopExportFiles.write<Int>(
                    profile = profile,
                    destination = destination,
                    confirm = { confirmCalls++; true },
                    emit = { out ->
                        emitCalls++
                        out.write("partial".toByteArray(Charsets.UTF_8))
                        out.flush()
                        throw IOException("simulated interruption")
                    },
                )
            }
            assertEquals(1, confirmCalls)
            assertEquals(1, emitCalls)
            assertEquals("old-action-log", Files.readString(destination), "interrupted export must preserve old bytes")
            assertNoTempFiles(base)

            // Interrupted backup export.
            val backup = base.resolve("analytics.xmbk")
            Files.write(backup, byteArrayOf(9, 8, 7))
            var backupEmits = 0
            assertFailsWith<IOException> {
                DesktopExportFiles.write<Unit>(
                    profile = profile,
                    destination = backup,
                    confirm = { true },
                    emit = { out ->
                        backupEmits++
                        out.write(byteArrayOf(1, 2, 3, 4))
                        throw IOException("simulated backup interruption")
                    },
                )
            }
            assertEquals(1, backupEmits)
            assertTrue(Files.readAllBytes(backup).contentEquals(byteArrayOf(9, 8, 7)))
            assertNoTempFiles(base)
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun confirmedReplacePublishesOnlyAfterClose() {
        val base = tempDir()
        val profile = profileDir(base)
        val destination = base.resolve("action-log.jsonl")
        Files.writeString(destination, "old-jsonl", Charsets.UTF_8)
        try {
            var confirmCalls = 0
            var confirmPath: Path? = null
            var targetDuringEmit: String? = null
            var publishCalls = 0
            val result = DesktopExportFiles.writeWith<Int>(
                profile = profile,
                destination = destination,
                confirm = { path ->
                    confirmCalls++
                    confirmPath = path
                    true
                },
                emit = { out ->
                    targetDuringEmit = Files.readString(destination)
                    out.write("line1\n".toByteArray(Charsets.UTF_8))
                    out.write("line2\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                    2
                },
                moveExisting = { source, target ->
                    publishCalls++
                    assertEquals("old-jsonl", Files.readString(target), "old target must survive until publication")
                    assertEquals(
                        "line1\nline2\n",
                        Files.readString(source),
                        "temp file must be flushed, forced and complete before publication",
                    )
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                },
                linkNew = { _, _ -> error("new-destination publisher must not run for an existing file") },
            )
            assertEquals(2, result)
            assertEquals(1, confirmCalls)
            assertEquals(destination.toAbsolutePath().normalize(), confirmPath)
            assertEquals("old-jsonl", targetDuringEmit)
            assertEquals(1, publishCalls)
            assertEquals("line1\nline2\n", Files.readString(destination))
            assertNoTempFiles(base)

            // Backup emitter also publishes only after the stream is closed and complete.
            val backup = base.resolve("analytics.xmbk")
            Files.write(backup, byteArrayOf(1, 2, 3))
            val payload = ByteArray(512) { (it % 251).toByte() }
            var backupConfirm = 0
            var backupPublish = 0
            val backupResult = DesktopExportFiles.writeWith<Unit>(
                profile = profile,
                destination = backup,
                confirm = { backupConfirm++; true },
                emit = { out ->
                    out.write(payload)
                    out.flush()
                },
                moveExisting = { source, target ->
                    backupPublish++
                    assertTrue(Files.readAllBytes(target).contentEquals(byteArrayOf(1, 2, 3)))
                    assertTrue(Files.readAllBytes(source).contentEquals(payload))
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                },
                linkNew = { _, _ -> error("new-destination publisher must not run for an existing file") },
            )
            assertEquals(Unit, backupResult)
            assertEquals(1, backupConfirm)
            assertEquals(1, backupPublish)
            assertTrue(Files.readAllBytes(backup).contentEquals(payload))
            assertNoTempFiles(base)
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun newDestinationAppearingDuringWriteIsPreserved() {
        val base = tempDir()
        val profile = profileDir(base)
        val destination = base.resolve("action-log.jsonl")
        try {
            var confirmCalls = 0
            var emitCalls = 0
            assertFailsWith<IOException> {
                DesktopExportFiles.write<Int>(
                    profile = profile,
                    destination = destination,
                    confirm = { confirmCalls++; true },
                    emit = { out ->
                        emitCalls++
                        out.write("partial".toByteArray(Charsets.UTF_8))
                        // A new destination appears while the temporary export is being written.
                        Files.writeString(destination, "appeared", Charsets.UTF_8)
                        1
                    },
                )
            }
            assertEquals(0, confirmCalls, "an initially absent destination never prompts")
            assertEquals(1, emitCalls)
            assertEquals("appeared", Files.readString(destination), "unexpectedly present target must be preserved")
            assertNoTempFiles(base)

            // Also cover a no-clobber publication collision at link time.
            val raced = base.resolve("raced.jsonl")
            assertFailsWith<IOException> {
                DesktopExportFiles.writeWith<Int>(
                    profile = profile,
                    destination = raced,
                    confirm = { true },
                    emit = { out -> out.write("data".toByteArray(Charsets.UTF_8)); 1 },
                    moveExisting = { _, _ -> error("existing-file publisher must not run for a new file") },
                    linkNew = { target, source ->
                        Files.writeString(target, "race-winner", Charsets.UTF_8)
                        Files.createLink(target, source)
                    },
                )
            }
            assertEquals("race-winner", Files.readString(raced), "concurrently appearing target must be preserved")
            assertNoTempFiles(base)
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun atomicMoveFailureLeavesNoTemp() {
        val base = tempDir()
        val profile = profileDir(base)
        val expectedLocalized = tr(
            "Не удалось атомарно сохранить файл",
            "Could not save the file atomically",
        )
        try {
            // Existing destination replacement uses atomic move; lacking ATOMIC_MOVE fails with localized error.
            val existing = base.resolve("action-log.jsonl")
            Files.writeString(existing, "old-jsonl", Charsets.UTF_8)
            val moveError = assertFailsWith<IOException> {
                DesktopExportFiles.writeWith<Int>(
                    profile = profile,
                    destination = existing,
                    confirm = { true },
                    emit = { out -> out.write("line\n".toByteArray(Charsets.UTF_8)); 1 },
                    moveExisting = { source, target ->
                        throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "simulated")
                    },
                    linkNew = { _, _ -> error("unexpected new-target publisher") },
                )
            }
            assertEquals(expectedLocalized, moveError.message)
            assertTrue(moveError.cause is AtomicMoveNotSupportedException)
            assertEquals("old-jsonl", Files.readString(existing), "failed atomic replace must preserve existing bytes")
            assertNoTempFiles(base)

            // New destination uses atomic no-clobber link; unsupported primitive fails with localized save error.
            val backup = base.resolve("analytics.xmbk")
            val linkError = assertFailsWith<IOException> {
                DesktopExportFiles.writeWith<Unit>(
                    profile = profile,
                    destination = backup,
                    confirm = { true },
                    emit = { out -> out.write(byteArrayOf(4, 5, 6)) },
                    moveExisting = { _, _ -> error("unexpected existing-target publisher") },
                    linkNew = { _, _ -> throw UnsupportedOperationException("simulated no hard links") },
                )
            }
            assertEquals(expectedLocalized, linkError.message)
            assertTrue(linkError.cause is UnsupportedOperationException)
            assertFalse(Files.exists(backup), "failed atomic publication must not leave a destination file")
            assertNoTempFiles(base)
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun readBackupAcceptsLimitAndRejectsLimitPlusOne() {
        val base = tempDir()
        try {
            val cap = DesktopBackupCrypto.MAX_BLOB_BYTES
            val exact = base.resolve("exact.xmbk")
            java.io.RandomAccessFile(exact.toFile(), "rw").use { it.setLength(cap.toLong()) }
            assertEquals(cap.toLong(), Files.size(exact))
            assertEquals(cap, DesktopExportFiles.readBackup(exact).size, "exact blob limit must be accepted")

            // Sparse oversized file is rejected by stat before any unbounded allocation.
            val oversized = base.resolve("oversized.xmbk")
            java.io.RandomAccessFile(oversized.toFile(), "rw").use { it.setLength(cap.toLong() * 2L) }
            assertTrue(Files.size(oversized) > cap.toLong())
            assertFailsWith<BackupTooLargeException> { DesktopExportFiles.readBackup(oversized) }

            // Growing synthetic stream through the internal bounded reader: overflow detected with <= cap+1 bytes read.
            var served = 0L
            val growing = object : InputStream() {
                override fun read(): Int {
                    served++
                    return 0
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = minOf(len, 8192)
                    b.fill(0, off, off + n)
                    served += n
                    return n
                }
            }
            assertFailsWith<BackupTooLargeException> { DesktopExportFiles.readBoundedBackup(growing) }
            assertEquals(cap.toLong() + 1L, served, "bounded reader must read exactly cap+1 bytes before rejecting")
            assertTrue(served <= cap.toLong() + 1L, "bounded reader must read at most cap+1 bytes")

            // Stat-stale style growth is also rejected by the bounded reader even if the stream exceeds the limit.
            var staleServed = 0L
            val justOver = object : InputStream() {
                private var remaining = cap.toLong() + 1L

                override fun read(): Int {
                    if (remaining <= 0L) return -1
                    remaining--
                    staleServed++
                    return 0
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0L) return -1
                    val n = minOf(len.toLong(), remaining).toInt()
                    b.fill(0, off, off + n)
                    remaining -= n
                    staleServed += n
                    return n
                }
            }
            assertFailsWith<BackupTooLargeException> { DesktopExportFiles.readBoundedBackup(justOver) }
            assertEquals(cap.toLong() + 1L, staleServed)

            val nonRegular = base.resolve("directory.xmbk").also { Files.createDirectories(it) }
            assertFailsWith<IOException> { DesktopExportFiles.readBackup(nonRegular) }
        } finally {
            deleteTree(base)
        }
    }
}
