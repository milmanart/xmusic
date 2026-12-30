package win.milmanart.xmusic.connect

/** Non-restorable marker persisted as a last-resort logout fallback when secret deletion fails. */
const val SECRET_STORE_TOMBSTONE = "xmusic-desktop-secret-tombstone-v1"

/**
 * Optional capability for secret stores that can atomically overwrite a credential with [SECRET_STORE_TOMBSTONE]
 * when [clear] cannot delete it. Stores that do not implement it still get the checked put/read fallback below.
 */
interface DurableSecretStore : SecretStore {
    /**
     * Best-effort invalidation fallback for when [clear] fails: atomically overwrites the stored value with a
     * non-restorable tombstone so a fresh process cannot restore the previous credential. Returns true only when
     * the tombstone was written and read back.
     */
    fun tombstone(): Boolean = runCatching {
        put(SECRET_STORE_TOMBSTONE)
        get() == SECRET_STORE_TOMBSTONE
    }.getOrDefault(false)
}

/** True when the persisted secret value is the non-restorable logout tombstone. */
fun isSecretStoreTombstone(value: String?): Boolean = value == SECRET_STORE_TOMBSTONE

/** Best-effort tombstone write for any [SecretStore] (prefers the store's own atomic implementation). */
fun SecretStore.writeTombstone(): Boolean = when (this) {
    is DurableSecretStore -> tombstone()
    else -> runCatching {
        put(SECRET_STORE_TOMBSTONE)
        get() == SECRET_STORE_TOMBSTONE
    }.getOrDefault(false)
}
