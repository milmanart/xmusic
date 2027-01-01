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

    /**
     * Immutable successfully published cookie+epoch. Reads never re-read persistence after a failed/ambiguous write,
     * because Android SharedPreferences may expose the rejected replacement in memory while disk retains the old one.
     */
    private var published: YtCookieSnapshot? = runCatching { currentCookie() }.getOrNull()?.let {
        YtCookieSnapshot(currentEpoch(), it)
    }

    fun save(cookie: String): YtSessionSaveResult = synchronized(lock) { saveLocked(cookie) }

    /**
     * Saves only while [expectedEpoch] still owns the published YouTube session. A concurrent login/logout that
     * bumped the epoch while a QR receiver awaited the encrypted session makes this return null without touching
     * RAM, disk or the generation.
     */
    fun saveAtEpoch(cookie: String, expectedEpoch: Long): YtSessionSaveResult? = synchronized(lock) {
        if (currentEpoch() != expectedEpoch) null else saveLocked(cookie)
    }

    private fun saveLocked(cookie: String): YtSessionSaveResult {
        val saved = runCatching { persistSave(cookie) }.getOrDefault(false)
        return if (saved) {
            val sanitized = sanitize(cookie)
            if (sanitized == null) return YtSessionSaveResult.Invalid
            setCookie(sanitized)
            onEpochPublished()
            published = YtCookieSnapshot(currentEpoch(), sanitized)
            YtSessionSaveResult.Saved(sanitized)
        } else {
            if (recoveryRequired()) {
                setCookie(null)
                onEpochPublished()
                published = null
            }
            YtSessionSaveResult.Failed(recoveryRequired())
        }
    }

    fun clearExplicit(): Boolean = synchronized(lock) {
        setCookie(null)
        onEpochPublished()
        published = null
        persistClear()
    }

    /** Returns null when [generation] is stale (newer login published), else the persisted clear outcome. */
    fun clearForUnauthorized(generation: Long): Boolean? = synchronized(lock) {
        if (catalogGeneration() != generation) return null
        setCookie(null)
        onEpochPublished()
        published = null
        persistClear()
    }

    /**
     * Atomic epoch+cookie snapshot through the publication lock. Never observes a half-published replacement login:
     * either it returns the cookie owned by [YtCookieSnapshot.epoch], or (during publication) waits for completion.
     */
    fun cookieSnapshot(): YtCookieSnapshot? = synchronized(lock) {
        val snapshot = published ?: return null
        if (snapshot.epoch != currentEpoch()) return null
        snapshot
    }

    /** Reads the published cookie only while [expectedEpoch] still owns the published YouTube session. */
    fun cookieForEpoch(expectedEpoch: Long): String? = synchronized(lock) {
        if (currentEpoch() != expectedEpoch) return null
        val snapshot = published ?: return null
        if (snapshot.epoch != expectedEpoch) return null
        snapshot.cookie
    }
}
