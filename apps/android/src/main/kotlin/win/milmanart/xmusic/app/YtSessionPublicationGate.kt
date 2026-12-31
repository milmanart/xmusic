package win.milmanart.xmusic.app

internal sealed interface YtSessionSaveResult {
    data class Saved(val sanitized: String) : YtSessionSaveResult
    data object Invalid : YtSessionSaveResult
    data class Failed(val recoveryRequired: Boolean) : YtSessionSaveResult
}

/**
 * Serializes durable YouTube login publication with generation-checked 401 clearing. A late 401 from an older
 * InnerTube generation can never clear a replacement login once publication acquires the same lock.
 */
internal class YtSessionPublicationGate(
    private val catalogGeneration: () -> Long,
    private val setCookie: (String?) -> Unit,
    private val persistSave: (String) -> Boolean,
    private val persistClear: () -> Boolean,
    private val recoveryRequired: () -> Boolean,
    private val sanitize: (String) -> String?,
    private val onEpochPublished: () -> Unit,
) {
    private val lock = Any()

    fun save(cookie: String): YtSessionSaveResult = synchronized(lock) {
        val saved = persistSave(cookie)
        if (saved) {
            val sanitized = sanitize(cookie)
            if (sanitized == null) return YtSessionSaveResult.Invalid
            setCookie(sanitized)
            onEpochPublished()
            YtSessionSaveResult.Saved(sanitized)
        } else {
            if (recoveryRequired()) {
                setCookie(null)
                onEpochPublished()
            }
            YtSessionSaveResult.Failed(recoveryRequired())
        }
    }

    fun clearExplicit(): Boolean = synchronized(lock) {
        setCookie(null)
        onEpochPublished()
        persistClear()
    }

    /** Returns null when [generation] is stale (newer login published), else the persisted clear outcome. */
    fun clearForUnauthorized(generation: Long): Boolean? = synchronized(lock) {
        if (catalogGeneration() != generation) return null
        setCookie(null)
        onEpochPublished()
        persistClear()
    }
}
