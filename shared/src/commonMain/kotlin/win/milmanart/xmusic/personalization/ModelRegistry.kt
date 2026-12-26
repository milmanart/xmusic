package win.milmanart.xmusic.personalization

/** Keeps at most the latest 3 model artifacts with atomic activation, rollback, and data-generation guard. */
interface ModelRegistry {
    fun active(kind: String): ModelArtifact?
    fun history(kind: String): List<ModelArtifact>
    fun saveAndActivate(artifact: ModelArtifact, currentDataGeneration: Long): Boolean
    fun rollback(kind: String): ModelArtifact?
    fun clearAll()
}

class InMemoryModelRegistry : ModelRegistry {
    private val lists = linkedMapOf<String, MutableList<ModelArtifact>>()

    override fun active(kind: String): ModelArtifact? = lists[kind]?.firstOrNull()
    override fun history(kind: String): List<ModelArtifact> = lists[kind]?.toList().orEmpty()

    override fun saveAndActivate(artifact: ModelArtifact, currentDataGeneration: Long): Boolean {
        if (artifact.dataGeneration != currentDataGeneration) return false
        if (!FeatureSchemas.isKnown(artifact.schemaHash)) return false
        val list = lists.getOrPut(artifact.kind) { mutableListOf() }
        list.removeAll { it.version == artifact.version }
        list.add(0, artifact)
        while (list.size > MAX_VERSIONS) list.removeAt(list.lastIndex)
        return true
    }

    override fun rollback(kind: String): ModelArtifact? {
        val list = lists[kind] ?: return null
        if (list.size < 2) return null
        list.removeAt(0)
        return list.firstOrNull()
    }

    override fun clearAll() {
        lists.clear()
    }

    companion object {
        const val MAX_VERSIONS = 3
    }
}
