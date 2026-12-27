package win.milmanart.xmusic.app.personalization

import java.io.File
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.personalization.FeatureSchemas
import win.milmanart.xmusic.personalization.ModelArtifact
import win.milmanart.xmusic.personalization.ModelRegistry

/**
 * Atomic file-backed ModelRegistry keeping the latest 3 artifacts per kind in `filesDir/models/personalization/`.
 * Writes use temp + rename; activation rejects stale data generations or mismatched schema hashes.
 */
class FileModelRegistry(baseDir: File) : ModelRegistry {
    private val dir = File(baseDir, "models/personalization").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val lists = linkedMapOf<String, MutableList<ModelArtifact>>()

    @Synchronized
    private fun load(kind: String): MutableList<ModelArtifact> {
        lists[kind]?.let { return it }
        val f = fileFor(kind)
        val loaded = if (f.isFile) {
            runCatching {
                json.decodeFromString(ListSerializer(ModelArtifact.serializer()), f.readText())
                    .filter { FeatureSchemas.isKnown(it.schemaHash) }
                    .toMutableList()
            }.getOrElse { mutableListOf() }
        } else mutableListOf()
        lists[kind] = loaded
        return loaded
    }

    @Synchronized
    private fun persist(kind: String, list: List<ModelArtifact>) {
        dir.mkdirs()
        val target = fileFor(kind)
        val tmp = File(dir, "${target.name}.tmp")
        tmp.writeText(json.encodeToString(ListSerializer(ModelArtifact.serializer()), list))
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "could not rename model registry file ${target.name}" }
        }
    }

    private fun fileFor(kind: String): File {
        val safe = kind.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(dir, "$safe.json")
    }

    @Synchronized
    override fun active(kind: String): ModelArtifact? = load(kind).firstOrNull()

    @Synchronized
    override fun history(kind: String): List<ModelArtifact> = load(kind).toList()

    @Synchronized
    override fun saveAndActivate(artifact: ModelArtifact, currentDataGeneration: Long): Boolean {
        if (artifact.dataGeneration != currentDataGeneration) return false
        if (!FeatureSchemas.isKnown(artifact.schemaHash)) return false
        val list = load(artifact.kind)
        list.removeAll { it.version == artifact.version }
        list.add(0, artifact)
        while (list.size > MAX_VERSIONS) list.removeAt(list.lastIndex)
        persist(artifact.kind, list)
        return true
    }

    @Synchronized
    override fun rollback(kind: String): ModelArtifact? {
        val list = load(kind)
        if (list.size < 2) return null
        list.removeAt(0)
        persist(kind, list)
        return list.firstOrNull()
    }

    @Synchronized
    override fun clearAll() {
        lists.clear()
        dir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        const val MAX_VERSIONS = 3
    }
}
