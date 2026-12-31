package win.milmanart.xmusic.connect

/**
 * The device token JSON ({account_id, device_id, device_token}) of one app, kept encrypted by the platform
 * (Android: AndroidKeyStore, docs/ARCHITECTURE.md §6.1). Nothing else ever goes in here.
 */
interface SecretStore {
    fun get(): String?
    fun put(json: String)
    fun clear()
}
