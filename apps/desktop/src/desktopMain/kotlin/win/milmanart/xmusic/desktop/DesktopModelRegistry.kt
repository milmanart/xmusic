package win.milmanart.xmusic.desktop

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.personalization.FeatureSchemas
import win.milmanart.xmusic.personalization.ModelArtifact
import win.milmanart.xmusic.personalization.ModelRegistry
import win.milmanart.xmusic.xlog
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Atomic file-backed [ModelRegistry] for the desktop profile, identical in layout to the Android host's
 * `FileModelRegistry`: `<baseDir>/models/personalization/<kind>.json`, latest [MAX_VERSIONS] artifacts per kind.
 * Writes use temp + atomic move; activation rejects stale data generations or unknown schema hashes.
 */
class DesktopModelRegistry(baseDir: Path) : ModelRegistry {
    private val dir: Path = baseDir.resolve("models").resolve("personalization").also { runCatching { Files.createDirectories(it) } }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val lists = linkedMapOf<String, MutableList<ModelArtifact>>()

    @Synchronized
    private fun load(kind: String): MutableList<ModelArtifact> {
        lists[kind]?.let { return it }
        val f = fileFor(kind)
        val loaded = if (Files.isRegularFile(f)) {
            runCatching {
                json.decodeFromString(ListSerializer(ModelArtifact.serializer()), Files.readString(f))
                    .filter { FeatureSchemas.isKnown(it.schemaHash) }
                    .toMutableList()
            }.getOrElse { mutableListOf() }
        } else mutableListOf()
        lists[kind] = loaded
        return loaded
    }

    @Synchronized
    private fun persist(kind: String, list: List<ModelArtifact>) {
        runCatching { Files.createDirectories(dir) }
        val target = fileFor(kind)
        val tmp = dir.resolve("${target.fileName}.tmp")
        Files.writeString(tmp, json.encodeToString(ListSerializer(ModelArtifact.serializer()), list))
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun fileFor(kind: String): Path {
        val safe = kind.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return dir.resolve("$safe.json")
    }

    @Synchronized
    override fun active(kind: String): ModelArtifact? = load(kind).firstOrNull()

    @Synchronized
    override fun history(kind: String): List<ModelArtifact> = load(kind).toList()

    @Synchronized
    override fun saveAndActivate(artifact: ModelArtifact, currentDataGeneration: Long): Boolean {
        if (artifact.dataGeneration != currentDataGeneration) return false
        if (!FeatureSchemas.isKnown(artifact.schemaHash)) return false
        val current = load(artifact.kind)
        val next = current.filter { it.version != artifact.version }.toMutableList()
        next.add(0, artifact)
        while (next.size > MAX_VERSIONS) next.removeAt(next.lastIndex)
        return try {
            persist(artifact.kind, next)
            current.clear()
            current.addAll(next)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    override fun rollback(kind: String): ModelArtifact? {
        val list = load(kind)
        if (list.size < 2) return null
        val next = list.drop(1)
        return try {
            persist(kind, next)
            list.clear()
            list.addAll(next)
            next.firstOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    override fun clearAll() {
        lists.clear()
        runCatching { deleteAllFilesLocked() }
    }

    /**
     * Clears in-memory and persisted model artifacts and reports whether every persisted artifact could be
     * removed. In-memory state is cleared even on failure so stale artifacts are not served; the caller keeps
     * its cleanup marker until this returns true.
     */
    @Synchronized
    fun clearAllChecked(): Boolean {
        lists.clear()
        return try {
            deleteAllFilesLocked()
            true
        } catch (t: Throwable) {
            xlog("desktop: model registry clear failed (${t::class.simpleName})")
            false
        }
    }

    private fun deleteAllFilesLocked() {
        if (!Files.exists(dir)) return
        if (!Files.isDirectory(dir)) throw java.io.IOException("model registry path is not a directory")
        val files = Files.list(dir).use { stream -> stream.toList() }
        for (file in files) {
            Files.deleteIfExists(file)
        }
    }

    companion object {
        const val MAX_VERSIONS = 3
    }
}
