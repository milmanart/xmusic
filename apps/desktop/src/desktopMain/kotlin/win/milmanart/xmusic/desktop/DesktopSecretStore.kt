package win.milmanart.xmusic.desktop

import com.sun.jna.platform.win32.Crypt32Util
import win.milmanart.xmusic.connect.CredentialTransactionLockProvider
import win.milmanart.xmusic.connect.DurableSecretStore
import win.milmanart.xmusic.connect.PersistentSecretStoreCapability
import win.milmanart.xmusic.connect.SECRET_STORE_TOMBSTONE
import win.milmanart.xmusic.connect.SecretReadResult
import win.milmanart.xmusic.connect.StrictSecretStore
import win.milmanart.xmusic.xlog
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/** Non-restorable marker persisted as a last-resort logout fallback when deletion cannot be performed. */
internal const val DESKTOP_SECRET_TOMBSTONE = SECRET_STORE_TOMBSTONE

/**
 * Lifecycle-safe identity registry for desktop credential transaction locks. Stores and locks are held weakly, so
 * discarded stores and clients never stay reachable from a process-wide registry; entries are compared by store
 * reference identity and pruned lazily on lookup.
 */
private val desktopCredentialLockGuard = Any()

private class DesktopCredentialLockEntry(
    val store: WeakReference<Any>,
    val lock: WeakReference<Any>,
)

private val desktopCredentialLockEntries = ArrayList<DesktopCredentialLockEntry>()

private fun desktopCredentialLockFor(store: Any): Any = synchronized(desktopCredentialLockGuard) {
    val iterator = desktopCredentialLockEntries.iterator()
    while (iterator.hasNext()) {
        val entry = iterator.next()
        val owner = entry.store.get()
        if (owner == null) {
            iterator.remove()
            continue
        }
        if (owner !== store) continue
        val existing = entry.lock.get()
        if (existing != null) return existing
        iterator.remove()
        break
    }
    val lock = Any()
    desktopCredentialLockEntries.add(
        DesktopCredentialLockEntry(WeakReference(store), WeakReference(lock)),
    )
    lock
}

private class DesktopCredentialPathKey(val matchKey: String)

private class DesktopCredentialSlot(val key: DesktopCredentialPathKey, val lock: Any)

private class DesktopCredentialPathLockEntry(
    val key: WeakReference<DesktopCredentialPathKey>,
    val lock: WeakReference<Any>,
)

private val desktopCredentialPathLockEntries = ArrayList<DesktopCredentialPathLockEntry>()

/**
 * Windows default volumes are case-insensitive; differently capitalized profile paths name the same credential file
 * and must share one transaction lock. Other filesystems keep exact normalized-path equality.
 */
private fun desktopCredentialDestinationKey(path: Path): String {
    val normalized = path.toString()
    val provider = path.fileSystem.provider()
    val caseInsensitive = DesktopOs.current() == DesktopOs.WINDOWS &&
        provider.scheme.equals("file", ignoreCase = true)
    return if (caseInsensitive) normalized.lowercase() else normalized
}

/**
 * Lifecycle-safe transaction lock keyed by the normalized credential destination. Every [DpapiSecretStore] wrapper
 * addressing the same file receives the same lock object, even when recreated independently. The registry holds
 * only weak references; each wrapper keeps its canonical key and lock alive while it exists, and dead entries are
 * pruned on every lookup.
 */
private fun desktopCredentialSlotForPath(destinationKey: String): DesktopCredentialSlot =
    synchronized(desktopCredentialLockGuard) {
        val iterator = desktopCredentialPathLockEntries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val key = entry.key.get()
            val lock = entry.lock.get()
            if (key == null || lock == null) {
                iterator.remove()
                continue
            }
            if (key.matchKey == destinationKey) return DesktopCredentialSlot(key, lock)
        }
        val key = DesktopCredentialPathKey(destinationKey)
        val lock = Any()
        desktopCredentialPathLockEntries.add(
            DesktopCredentialPathLockEntry(WeakReference(key), WeakReference(lock)),
        )
        DesktopCredentialSlot(key, lock)
    }

/**
 * Desktop-side [SecretStore] with explicit lifetime and persistence semantics.
 *
 * - [isPersistent] is true only when values are encrypted and stored on disk (Windows DPAPI); false for RAM-only
 *   stores. Callers must never assume a login survives a restart unless this is true.
 * - [close] releases the store's session state. For RAM-only stores it wipes the value; for persistent stores it
 *   only drops any in-memory copy and **keeps** the encrypted credential on disk (sign-out calls [clear]).
 * - [credentialTransactionLock] is a lifecycle-safe weak identity lock shared by every ConnectClient addressing
 *   this exact store instance, without a global registry retaining stores or locks.
 */
interface DesktopSecretStore : DurableSecretStore, AutoCloseable, CredentialTransactionLockProvider, PersistentSecretStoreCapability {
    override val isPersistent: Boolean
    override val credentialTransactionLock: Any get() = desktopCredentialLockFor(this)
    override fun close()
}

/**
 * Session-only, thread-safe [SecretStore] for the unified desktop client.
 *
 * Nothing is written to disk: the value lives in memory for the lifetime of the process and is wiped by
 * [close] (called from `DesktopGraph` shutdown) or [clear]. Used on macOS/Linux until Keychain / Secret Service
 * adapters exist, and as the fallback when Windows DPAPI is unavailable.
 */
class InMemorySecretStore : DesktopSecretStore {
    private val lock = Any()
    private var value: String? = null

    /** Always false: this store never persists secrets across process restarts. */
    override val isPersistent: Boolean get() = false

    override fun get(): String? = synchronized(lock) { value }

    override fun put(json: String) {
        synchronized(lock) { value = json }
    }

    override fun clear() {
        synchronized(lock) { value = null }
    }

    override fun tombstone(): Boolean = synchronized(lock) {
        value = DESKTOP_SECRET_TOMBSTONE
        value == DESKTOP_SECRET_TOMBSTONE
    }

    override fun close() = clear()
}

/**
 * Pluggable byte-level protector behind [DpapiSecretStore]. Production uses [DpapiSecretProtector]; tests
 * substitute a deterministic fake to exercise file/atomicity/error paths without touching OS key material.
 */
interface SecretProtector {
    /** Encrypts [plain] for the current OS user. Must return a self-contained blob (no external key file). */
    fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray

    /** Decrypts a blob produced by [protect] with the same user and [entropy]. Throws on tamper/wrong user. */
    fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray
}

/**
 * Windows DPAPI protector for the current Windows user (`CryptProtectData` / `CryptUnprotectData` with
 * `CRYPTPROTECT_UI_FORBIDDEN`). Current-user scope only (never `CRYPTPROTECT_LOCAL_MACHINE`), so a copied file is
 * useless on another Windows account or machine, and no key material is stored next to it.
 * Only load/call on Windows.
 */
object DpapiSecretProtector : SecretProtector {
    private const val CRYPTPROTECT_UI_FORBIDDEN = 0x1

    override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray =
        Crypt32Util.cryptProtectData(plain, entropy, CRYPTPROTECT_UI_FORBIDDEN, description, null)

    override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray =
        Crypt32Util.cryptUnprotectData(blob, entropy, CRYPTPROTECT_UI_FORBIDDEN, null)
}

/**
 * DPAPI-encrypted secret file for the unified desktop profile.
 *
 * Guarantees:
 * - **At rest:** the file holds only the DPAPI blob (binary), never plaintext JSON; a different Windows user or
 *   machine cannot decrypt it. The DPAPI entropy is purpose-specific (and endpoint-specific for Connect), so the
 *   Connect token, another broker's token and the YouTube session cannot be substituted for each other.
 * - **Durability:** writes go to a unique sibling temp file, are fsynced, then atomically renamed over the target
 *   (with short retries for transient Windows sharing violations). If atomic replacement is not supported the
 *   write fails and the previous credential stays intact; a crash leaves either the old or the new complete blob.
 *   `clear()` deletes the persisted blob and surfaces deletion errors.
 * - **Failure handling:** [get] returns null for a missing, empty, redirected (symlink), oversized, truncated,
 *   tampered or foreign blob (the next successful sign-in overwrites it); it never throws. [put] propagates
 *   protection/write errors and encrypts before touching the file, so a protector failure keeps the old value.
 * - **Thread safety:** one lock serialises all operations, so concurrent `put`/`get`/`clear` never interleave the
 *   temp-file rename.
 *
 * Secrets are capped at [MAX_PLAIN_BYTES] to keep a corrupt/hostile caller from writing unbounded files.
 */
class DpapiSecretStore(
    file: Path,
    private val purpose: String,
    private val protector: SecretProtector = DpapiSecretProtector,
    private val description: String = DEFAULT_DESCRIPTION,
) : DesktopSecretStore, StrictSecretStore {
    private val lock = Any()
    private val target: Path = file.toAbsolutePath().normalize()
    private val credentialSlot: DesktopCredentialSlot =
        desktopCredentialSlotForPath(desktopCredentialDestinationKey(target))
    private val entropy: ByteArray = buildEntropy(purpose)

    override val credentialTransactionLock: Any get() = credentialSlot.lock

    /** Test seam used by [clear] to simulate transient Windows sharing violations without real OS races. */
    @Volatile internal var deleteForTest: ((Path) -> Unit)? = null

    override val isPersistent: Boolean get() = true

    /** Persistent values live on disk; closing only forgets any session state (there is none to forget). */
    override fun close() = Unit

    override fun readStrict(): SecretReadResult = synchronized(lock) {
        if (readPathUnsafe()) {
            return SecretReadResult.Unreadable(IOException("secret path is a symbolic link or reparse point"))
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                SecretReadResult.Missing
            } else {
                SecretReadResult.Unreadable(IOException("secret existence could not be determined"))
            }
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return SecretReadResult.Unreadable(IOException("secret target is not a regular file"))
        }
        val blob = try {
            val options: Set<OpenOption> = setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            Files.newByteChannel(target, options).use { channel ->
                val out = ByteArrayOutputStream()
                val buffer = ByteBuffer.allocate(8192)
                while (true) {
                    buffer.clear()
                    val n = channel.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > MAX_BLOB_BYTES) {
                        return SecretReadResult.Unreadable(IOException("secret blob exceeds size limit"))
                    }
                    out.write(buffer.array(), 0, n)
                }
                out.toByteArray()
            }
        } catch (e: IOException) {
            return SecretReadResult.Unreadable(e)
        } catch (e: SecurityException) {
            return SecretReadResult.Unreadable(e)
        }
        if (blob.isEmpty()) return SecretReadResult.Unreadable(IOException("secret blob is empty"))
        val plain = try {
            protector.unprotect(blob, entropy)
        } catch (t: Throwable) {
            return SecretReadResult.Unreadable(t)
        }
        if (plain.isEmpty() || plain.size > MAX_PLAIN_BYTES) {
            plain.fill(0)
            return SecretReadResult.Unreadable(IOException("secret plaintext has invalid size"))
        }
        val text = runCatching { String(plain, Charsets.UTF_8) }.getOrNull()
        plain.fill(0)
        if (text.isNullOrEmpty()) return SecretReadResult.Unreadable(IOException("secret plaintext is invalid UTF-8"))
        SecretReadResult.Present(text)
    }

    override fun get(): String? = when (val result = readStrict()) {
        is SecretReadResult.Present -> result.value
        else -> null
    }

    override fun put(json: String) {
        val plain = json.toByteArray(Charsets.UTF_8)
        try {
            require(plain.isNotEmpty()) { "secret must not be empty" }
            require(plain.size <= MAX_PLAIN_BYTES) { "secret is too large (${plain.size} bytes)" }
            // Encrypt before touching the file: a protection failure must leave the previous credential intact.
            val blob = protector.protect(plain, entropy, description)
            check(blob.isNotEmpty()) { "protector returned an empty blob" }
            synchronized(lock) {
                ensureSafeWritePath()
                val parent = target.parent
                if (parent != null) {
                    createDirectoriesRestricted(parent)
                    if (DesktopPathSafety.isLinkOrReparsePoint(parent) ||
                        !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                    ) {
                        throw IOException("secret directory is not a real directory")
                    }
                }
                val tmp = target.resolveSibling(
                    "${target.fileName}.${ProcessHandle.current().pid()}.${Thread.currentThread().threadId()}.${System.nanoTime()}.tmp",
                )
                try {
                    val posix = target.fileSystem.supportedFileAttributeViews().contains("posix")
                    val options: Set<OpenOption> = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                    val channel = if (posix) {
                        FileChannel.open(
                            tmp,
                            options,
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                        )
                    } else {
                        FileChannel.open(tmp, options)
                    }
                    channel.use { ch ->
                        val buf = ByteBuffer.wrap(blob)
                        while (buf.hasRemaining()) ch.write(buf)
                        ch.force(true)
                    }
                    restrictPermissions(tmp)
                    moveReplacingAtomically(tmp, target)
                } finally {
                    runCatching { Files.deleteIfExists(tmp) }
                }
            }
        } finally {
            plain.fill(0)
        }
    }

    override fun clear() {
        synchronized(lock) {
            if (writePathUnsafe()) throw IOException("refusing to clear secret through a linked path")
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(target) &&
                !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw IOException("secret target is not a regular file")
            }
            var lastError: IOException? = null
            for (attempt in 0 until DELETE_RETRIES) {
                try {
                    val hook = deleteForTest
                    if (hook != null) {
                        hook(target)
                    } else {
                        Files.deleteIfExists(target)
                    }
                    return
                } catch (e: FileSystemException) {
                    lastError = e
                    if (attempt == DELETE_RETRIES - 1) break
                    runCatching { Thread.sleep(20L) }
                }
            }
            throw lastError ?: IOException("could not delete secret")
        }
    }

    /**
     * Atomic tombstone fallback under the same monitor as [put]/[get]/[clear]: a concurrent put cannot interleave
     * between writing and verifying the tombstone.
     */
    override fun tombstone(): Boolean = synchronized(lock) {
        runCatching {
            put(DESKTOP_SECRET_TOMBSTONE)
            get() == DESKTOP_SECRET_TOMBSTONE
        }.getOrDefault(false)
    }

    private fun readPathUnsafe(): Boolean {
        if (DesktopPathSafety.isLinkOrReparsePoint(target)) return true
        val parent = target.parent
        if (parent != null && DesktopPathSafety.isLinkOrReparsePoint(parent)) return true
        val root = parent?.parent
        if (root != null && DesktopPathSafety.isLinkOrReparsePoint(root)) return true
        return false
    }

    private fun writePathUnsafe(): Boolean = readPathUnsafe()

    private fun ensureSafeWritePath() {
        if (readPathUnsafe()) throw IOException("refusing to write secret through a symbolic link or reparse point")
        val parent = target.parent ?: throw IOException("secret path has no parent directory")
        if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) &&
            (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || DesktopPathSafety.isLinkOrReparsePoint(parent))
        ) {
            throw IOException("secret directory is missing or is not a real directory")
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
            (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || DesktopPathSafety.isLinkOrReparsePoint(target))
        ) {
            throw IOException("secret target is not a regular file")
        }
    }

    private fun createDirectoriesRestricted(parent: Path) {
        if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            if (DesktopPathSafety.isLinkOrReparsePoint(parent) ||
                !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw IOException("secret directory is not a real directory")
            }
            return
        }
        val missing = ArrayDeque<Path>()
        var cursor: Path? = parent
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            missing.addFirst(cursor)
            cursor = cursor.parent
        }
        if (cursor != null && DesktopPathSafety.isLinkOrReparsePoint(cursor)) {
            throw IOException("secret directory ancestor is a symbolic link or reparse point")
        }
        val posix = parent.fileSystem.supportedFileAttributeViews().contains("posix")
        for (dir in missing) {
            try {
                if (posix) {
                    Files.createDirectory(
                        dir,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
                    )
                } else {
                    Files.createDirectory(dir)
                }
            } catch (_: FileAlreadyExistsException) {
                // Raced with another creator; validate the resulting entry below.
            }
            if (DesktopPathSafety.isLinkOrReparsePoint(dir) ||
                !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw IOException("secret directory is not a real directory")
            }
            restrictDirectoryPermissions(dir)
        }
    }

    private fun restrictDirectoryPermissions(path: Path) {
        runCatching {
            if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }
    }

    /** True when this store can protect/unprotect with the OS protection (no file is written). */
    fun selfTest(): Boolean = runCatching {
        val probe = "dpapi-self-test".toByteArray(Charsets.UTF_8)
        try {
            val blob = protector.protect(probe, entropy, description)
            blob.isNotEmpty() && protector.unprotect(blob, entropy).contentEquals(probe)
        } finally {
            probe.fill(0)
        }
    }.getOrDefault(false)

    private fun restrictPermissions(path: Path) {
        // Best effort: on POSIX also require owner-only bits; on Windows DPAPI is the protection and ACLs follow
        // the user profile, so this is a no-op when POSIX views are unavailable.
        runCatching {
            if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            }
        }
    }

    private fun moveReplacingAtomically(from: Path, to: Path) {
        var lastError: IOException? = null
        for (attempt in 0 until 10) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (e: AtomicMoveNotSupportedException) {
                // Never fall back to a non-atomic copy: the previous credential must survive any failure.
                throw IOException("atomic replacement is not supported for $to", e)
            } catch (e: FileSystemException) {
                // A Windows reader can hold the destination without FILE_SHARE_DELETE for a few milliseconds.
                lastError = e
                if (attempt == 9) break
                runCatching { Thread.sleep(20L) }
            }
        }
        throw lastError ?: IOException("could not replace $to")
    }

    companion object {
        const val SECRETS_DIR_NAME = "secrets"
        const val CONNECT_PREFIX = "connect-"
        const val YOUTUBE_SECRET_FILE = "youtube.v1.dpapi"
        const val SECRET_SUFFIX = ".v1.dpapi"

        /** File format/entropy version; bump when the secret envelope changes. */
        const val ENTROPY_VERSION = "v1"
        const val ENTROPY_PREFIX = "win.milmanart.xmusic.unified"

        const val MAX_PLAIN_BYTES = 64 * 1024
        const val MAX_BLOB_BYTES = 128 * 1024
        private const val DELETE_RETRIES = 10

        const val DEFAULT_DESCRIPTION = "xMusic Unified secret"
        val ENDPOINT_ID_PATTERN = Regex("""[0-9a-f]{16,64}""")
        private val PURPOSE_PATTERN = Regex("""[a-z0-9/_-]{1,96}""")

        private fun buildEntropy(purpose: String): ByteArray {
            require(PURPOSE_PATTERN.matches(purpose)) { "invalid secret purpose" }
            return "$ENTROPY_PREFIX/$purpose/$ENTROPY_VERSION".toByteArray(Charsets.UTF_8)
        }

        /**
         * Stable endpoint fingerprint used in the Connect credential file name and entropy: a digest of the
         * canonical broker URL ([canonicalBrokerUrl]). A credential obtained from one broker therefore can never be
         * replayed against another even if the URL changes.
         */
        fun endpointId(brokerUrl: String): String {
            val canonical = canonicalBrokerUrl(brokerUrl)
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            return digest.take(16).joinToString("") { "%02x".format(it) }
        }

        /**
         * Canonical form for endpoint identity: trimmed, scheme/host lower-cased, default port removed, no trailing
         * slash or fragment. The caller is responsible for validating the URL before connecting to it.
         */
        fun canonicalBrokerUrl(raw: String): String {
            val noFragment = raw.trim().substringBefore('#')
            val schemeEnd = noFragment.indexOf("://")
            if (schemeEnd <= 0) return noFragment
            val scheme = noFragment.substring(0, schemeEnd).lowercase()
            val rest = noFragment.substring(schemeEnd + 3)
            val cut = rest.indexOfAny(charArrayOf('/', '?')).let { if (it < 0) rest.length else it }
            var authority = rest.substring(0, cut).lowercase()
            val tail = rest.substring(cut)
            val queryIdx = tail.indexOf('?')
            val path = if (queryIdx >= 0) tail.substring(0, queryIdx) else tail
            val query = if (queryIdx >= 0) tail.substring(queryIdx) else ""
            val defaultPort = when (scheme) {
                "wss", "https" -> ":443"
                "ws", "http" -> ":80"
                else -> null
            }
            if (defaultPort != null && authority.endsWith(defaultPort)) {
                authority = authority.removeSuffix(defaultPort)
            }
            val cleanPath = if (path == "/") "" else path.trimEnd('/')
            return "$scheme://$authority$cleanPath$query"
        }
    }
}

/**
 * Platform-honest secret store factory for the desktop profile.
 *
 * Layout under the isolated `xMusic-Unified` profile:
 * ```
 * secrets/connect-<endpoint-id>.v1.dpapi   Connect device token for one broker endpoint
 * secrets/youtube.v1.dpapi                 future YouTube web-session cookie (separate purpose/entropy)
 * ```
 * Windows uses current-user DPAPI after a startup self-test. If DPAPI is unusable, the factory logs the failure and
 * returns a session-only [InMemorySecretStore] (`isPersistent == false`) - never plaintext, and callers can see that
 * persistence is not promised. Other OSes stay session-only until Keychain / Secret Service adapters exist.
 */
object DesktopSecretStores {
    fun connectToken(
        profileDir: Path,
        endpointId: String,
        os: DesktopOs = DesktopOs.current(),
    ): DesktopSecretStore {
        require(DpapiSecretStore.ENDPOINT_ID_PATTERN.matches(endpointId)) { "invalid endpoint id" }
        val file = profileDir.resolve(DpapiSecretStore.SECRETS_DIR_NAME)
            .resolve("${DpapiSecretStore.CONNECT_PREFIX}$endpointId${DpapiSecretStore.SECRET_SUFFIX}")
        return persistentOrSession(os) { DpapiSecretStore(file, purpose = "connect/$endpointId") }
    }

    fun youtubeSession(profileDir: Path, os: DesktopOs = DesktopOs.current()): DesktopSecretStore {
        val file = profileDir.resolve(DpapiSecretStore.SECRETS_DIR_NAME)
            .resolve(DpapiSecretStore.YOUTUBE_SECRET_FILE)
        return persistentOrSession(os) { DpapiSecretStore(file, purpose = "youtube") }
    }

    private fun persistentOrSession(os: DesktopOs, dpapi: () -> DpapiSecretStore): DesktopSecretStore {
        if (os != DesktopOs.WINDOWS) return InMemorySecretStore()
        val store = dpapi()
        if (store.selfTest()) return store
        xlog("desktop: DPAPI self-test failed; Connect/YouTube credentials stay session-only")
        return InMemorySecretStore()
    }
}
