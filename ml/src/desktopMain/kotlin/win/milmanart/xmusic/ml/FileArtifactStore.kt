package win.milmanart.xmusic.ml

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.platformLocked
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * Durable filesystem-backed [ArtifactStore] for the desktop runtime.
 *
 * Layout: `<root>/installed/<model>/<version>/` holds the installed files plus the durable
 * `.receipt` file. A commit writes the receipt inside the staging directory and then moves the
 * whole directory into place (atomic rename on the same volume, with backup/restore fallback), so
 * files and their receipt are published together and survive a process restart.
 *
 * Model/version/file names are validated as single safe path segments; nothing can escape [root].
 */
class FileArtifactStore(root: Path) : ArtifactStore {
    private val root: Path = root.toAbsolutePath().normalize()
    private val lock = Any()
    private val installedRoot: Path = this.root.resolve("installed")
    private val stagingRoot: Path = this.root.resolve("staging")

    override suspend fun writeStaged(
        modelId: String,
        version: String,
        stagingId: String,
        name: String,
        bytes: ByteArray,
    ) = withContext(Dispatchers.IO) {
        platformLocked(lock) {
            Files.createDirectories(stagingRoot)
            val dir = stagingDir(modelId, version, stagingId)
            Files.createDirectories(dir)
            val target = safeChild(dir, name)
            writeDurably(target, bytes)
            Unit
        }
    }

    override suspend fun commitStaged(modelId: String, version: String, stagingId: String) =
        withContext(Dispatchers.IO) {
            platformLocked(lock) {
                val dir = stagingDir(modelId, version, stagingId)
                if (!dir.isDirectory()) throw MlArtifactException("nothing staged for $modelId@$version staging=$stagingId")
                publish(dir, installedDir(modelId, version))
                Unit
            }
        }

    override suspend fun commitStagedWithReceipt(
        modelId: String,
        version: String,
        stagingId: String,
        receipt: String,
    ) = withContext(Dispatchers.IO) {
        platformLocked(lock) {
            val dir = stagingDir(modelId, version, stagingId)
            if (!dir.isDirectory()) throw MlArtifactException("nothing staged for $modelId@$version staging=$stagingId")
            writeDurably(dir.resolve(RECEIPT_FILE), receipt.toByteArray(Charsets.UTF_8))
            publish(dir, installedDir(modelId, version))
            Unit
        }
    }

    override suspend fun abortStaged(modelId: String, version: String, stagingId: String) =
        withContext(Dispatchers.IO) {
            platformLocked(lock) {
                deleteTree(stagingDir(modelId, version, stagingId))
                Unit
            }
        }

    override suspend fun listInstalled(modelId: String, version: String): List<String> =
        withContext(Dispatchers.IO) {
            platformLocked(lock) {
                val dir = installedDir(modelId, version)
                if (!dir.isDirectory()) return@platformLocked emptyList()
                Files.list(dir).use { stream ->
                    stream.filter { it.isRegularFile() && it.name != RECEIPT_FILE }
                        .map { it.name }
                        .sorted()
                        .toList()
                }
            }
        }

    override suspend fun readInstalled(modelId: String, version: String, name: String): ByteArray? =
        withContext(Dispatchers.IO) {
            platformLocked(lock) {
                val dir = installedDir(modelId, version)
                if (!dir.isDirectory()) return@platformLocked null
                val file = safeChild(dir, name)
                if (file.isRegularFile()) Files.readAllBytes(file) else null
            }
        }

    override suspend fun deleteInstalled(modelId: String, version: String) =
        withContext(Dispatchers.IO) {
            platformLocked(lock) {
                deleteTree(installedDir(modelId, version))
                Unit
            }
        }

    override suspend fun writeReceipt(modelId: String, version: String, receipt: String) =
        withContext(Dispatchers.IO) {
            platformLocked(lock) {
                val dir = installedDir(modelId, version)
                if (!dir.isDirectory()) throw MlArtifactException("model $modelId@$version is not installed")
                writeDurably(dir.resolve(RECEIPT_FILE), receipt.toByteArray(Charsets.UTF_8))
                Unit
            }
        }

    override suspend fun readReceipt(modelId: String, version: String): String? =
        withContext(Dispatchers.IO) {
            platformLocked(lock) {
                val dir = installedDir(modelId, version)
                if (!dir.isDirectory()) return@platformLocked null
                val file = dir.resolve(RECEIPT_FILE)
                if (file.isRegularFile()) String(Files.readAllBytes(file), Charsets.UTF_8) else null
            }
        }

    private fun writeDurably(path: Path, bytes: ByteArray) {
        FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
            var offset = 0
            while (offset < bytes.size) {
                offset += channel.write(java.nio.ByteBuffer.wrap(bytes, offset, bytes.size - offset))
            }
            channel.force(true)
        }
    }

    private fun stagingDir(modelId: String, version: String, stagingId: String): Path {
        requireSegment(stagingId, "stagingId")
        // Include model/version in the key so two models never share a staging namespace.
        val key = sha256Hex("$modelId/$version/$stagingId")
        return stagingRoot.resolve(key)
    }

    private fun installedDir(modelId: String, version: String): Path {
        requireSegment(modelId, "modelId")
        requireSegment(version, "version")
        return installedRoot.resolve(modelId).resolve(version)
    }

    private fun safeChild(dir: Path, name: String): Path {
        requireSegment(name, "file name")
        val full = dir.resolve(name).normalize()
        if (!full.startsWith(dir.normalize())) throw MlArtifactException("unsafe artifact path: $name")
        return full
    }

    private fun requireSegment(value: String, label: String) {
        if (value.isEmpty() || value == "." || value == ".." || value.any { it == '/' || it == '\\' || it == ':' || it.code < 32 }) {
            throw MlArtifactException("unsafe $label: '$value'")
        }
    }

    private fun publish(staging: Path, target: Path) {
        Files.createDirectories(target.parent)
        val backup = target.parent.resolve("." + target.name + ".backup-" + UUID.randomUUID().toString().substring(0, 8))
        val hadTarget = target.exists()
        if (hadTarget) Files.move(target, backup)
        try {
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging, target)
            }
        } catch (t: Throwable) {
            // Restore the previous installation if publishing the new directory failed.
            if (hadTarget && backup.exists() && !target.exists()) {
                runCatching { Files.move(backup, target) }
            }
            throw t
        }
        deleteTree(backup)
    }

    private fun deleteTree(path: Path) {
        if (!path.exists()) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { p ->
                runCatching { Files.deleteIfExists(p) }
            }
        }
    }

    private fun sha256Hex(text: String): String = Sha256.hex(text.toByteArray(Charsets.UTF_8))

    private companion object {
        const val RECEIPT_FILE = ".receipt"
    }
}
