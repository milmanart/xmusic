package win.milmanart.xmusic.connect

/**
 * The device token JSON ({account_id, device_id, device_token}) of one app, kept encrypted by the platform
 * (Android: AndroidKeyStore, docs/ARCHITECTURE.md §6.1). Nothing else ever goes in here.
 */
interface SecretStore {
    fun get(): String?
    fun put(json: String)
    fun clear()

    /**
     * Explicit read outcome so callers can distinguish genuine absence from unreadable/decrypt/I/O failure.
     * Stores whose [get] returns null for internal failures must override this.
     */
    fun readStrict(): SecretReadResult = try {
        val value = get()
        if (value == null) SecretReadResult.Missing else SecretReadResult.Present(value)
    } catch (t: Throwable) {
        SecretReadResult.Unreadable(t)
    }
}

sealed interface SecretReadResult {
    data class Present(val value: String) : SecretReadResult
    data object Missing : SecretReadResult
    class Unreadable(val error: Throwable? = null) : SecretReadResult
}
