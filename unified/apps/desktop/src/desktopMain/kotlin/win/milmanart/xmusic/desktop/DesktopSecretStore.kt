package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.connect.SecretStore

/**
 * Session-only, thread-safe [SecretStore] for the unified desktop slice.
 *
 * Nothing is written to disk: the secret lives in memory for the lifetime of the process and is cleared
 * by [clear] (called from `DesktopGraph.shutdown`) or when the process exits. The desktop slice never
 * signs in and never starts the Connect broker (`connect = null`), so no production token is ever stored.
 *
 * **Deferred:** OS-backed encryption (Windows DPAPI / macOS Keychain) is intentionally not implemented in
 * this slice — adding JNA/DPAPI or Keychain bindings is a separate change. Callers must not assume the
 * secret survives a restart.
 */
class DesktopSecretStore : SecretStore {
    private val lock = Any()
    private var value: String? = null

    /** Always false: this store never persists secrets across process restarts. */
    val isPersistent: Boolean get() = false

    override fun get(): String? = synchronized(lock) { value }

    override fun put(json: String) {
        synchronized(lock) { value = json }
    }

    override fun clear() {
        synchronized(lock) { value = null }
    }
}

/** Alias matching the architecture documents: the desktop secret store is currently an in-memory store. */
typealias InMemorySecretStore = DesktopSecretStore
