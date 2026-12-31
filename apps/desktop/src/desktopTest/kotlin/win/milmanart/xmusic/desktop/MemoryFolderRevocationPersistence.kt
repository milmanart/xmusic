package win.milmanart.xmusic.desktop

/**
 * Test-only independent revocation store. Keeps every desktop test isolated from the host JVM's real
 * `Preferences.userRoot()` node so temporary profile keys never leak into the developer/CI user profile.
 */
internal class MemoryFolderRevocationPersistence : FolderRevocationPersistence {
    private val lock = Any()
    private val revoked = HashSet<String>()

    override fun read(profileKey: String): FolderRevocationState = synchronized(lock) {
        if (profileKey in revoked) FolderRevocationState.REVOKED else FolderRevocationState.NOT_REVOKED
    }

    override fun markRevoked(profileKey: String): Boolean = synchronized(lock) {
        revoked.add(profileKey)
        true
    }

    override fun clearRevoked(profileKey: String): Boolean = synchronized(lock) {
        revoked.remove(profileKey)
        true
    }

    fun keys(): List<String> = synchronized(lock) { revoked.toList() }
}
