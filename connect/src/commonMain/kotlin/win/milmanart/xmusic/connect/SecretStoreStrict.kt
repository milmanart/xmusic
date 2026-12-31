package win.milmanart.xmusic.connect

/**
 * Explicit read outcome so callers can distinguish genuine absence from unreadable/decrypt/I/O failure.
 * Stores whose [SecretStore.get] returns null for internal failures implement [StrictSecretStore].
 */
sealed interface SecretReadResult {
    data class Present(val value: String) : SecretReadResult
    data object Missing : SecretReadResult
    class Unreadable(val error: Throwable? = null) : SecretReadResult
}

/** Optional capability for secret stores that can report read failures instead of returning null. */
interface StrictSecretStore : SecretStore {
    fun readStrict(): SecretReadResult
}

/**
 * Reads with an explicit outcome when supported; otherwise falls back to the legacy [SecretStore.get]
 * contract (null = missing, exception = unreadable). This file lives outside the upstream copy-mode
 * `SecretStore.kt` so the copy-mode file stays byte-identical to upstream.
 */
fun SecretStore.readStrict(): SecretReadResult {
    (this as? StrictSecretStore)?.let { return it.readStrict() }
    return try {
        val value = get()
        if (value == null) SecretReadResult.Missing else SecretReadResult.Present(value)
    } catch (t: Throwable) {
        SecretReadResult.Unreadable(t)
    }
}
