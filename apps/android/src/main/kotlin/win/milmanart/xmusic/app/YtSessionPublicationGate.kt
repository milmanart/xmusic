package win.milmanart.xmusic.app

internal sealed interface YtSessionSaveResult {
    data class Saved(val sanitized: String) : YtSessionSaveResult
    data object Invalid : YtSessionSaveResult
    data class Failed(val recoveryRequired: Boolean) : YtSessionSaveResult
}

internal data class YtCookieSnapshot(val epoch: Long, val cookie: String)

/**
 * Serializes durable YouTube login publication with generation-checked 401 clearing and generation-bound cookie
 * snapshots. A late 401 from an older InnerTube generation can never clear a replacement login, and a QR sender
 * holding an older offer epoch cannot read a replacement login while it is being published.
 */
internal class YtSessionPublicationGate(
    private val catalogGeneration: () -> Long,
    private val currentEpoch: () -> Long,
    private val currentCookie: () -> String?,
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

    /**
     * Atomic epoch+cookie snapshot through the publication lock. Never observes a half-published replacement login:
     * either it returns the cookie owned by [YtCookieSnapshot.epoch], or (during publication) waits for completion.
     */
    fun cookieSnapshot(): YtCookieSnapshot? = synchronized(lock) {
        val cookie = currentCookie() ?: return null
        YtCookieSnapshot(currentEpoch(), cookie)
    }

    /** Reads the persisted cookie only while [expectedEpoch] still owns the published YouTube session. */
    fun cookieForEpoch(expectedEpoch: Long): String? = synchronized(lock) {
        if (currentEpoch() != expectedEpoch) return null
        currentCookie()
    }
}
