package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.prefs.Preferences

internal enum class FolderSettingsError {
    SAVED_BLOB_UNREADABLE,
    INVALID_ROOT,
    PROTECT_FAILED,
    WRITE_FAILED,
    CLEAR_FAILED,
}

/** Result of reading the independent revocation store; UNAVAILABLE must fail closed, never like NOT_REVOKED. */
internal enum class FolderRevocationState {
    REVOKED,
    NOT_REVOKED,
    UNAVAILABLE,
}

/**
 * Independent persistence seam for consent revocation (outside the profile directory). The default uses the
 * JVM user-preferences store (Windows registry / user home), so a read-only or full profile directory cannot
 * make both the prefs write and the profile-local tombstone vanish without a durable revocation.
 */
internal interface FolderRevocationPersistence {
    /** Reads the durable state, explicitly distinguishing an inaccessible backing store from a verified absence. */
    fun read(profileKey: String): FolderRevocationState
    fun markRevoked(profileKey: String): Boolean
    fun clearRevoked(profileKey: String): Boolean
}

private const val PREF_FOLDER_REVOCATION_NODE = "xmusic-folder-consent-revoked"

internal class PreferencesFolderRevocationPersistence(
    private val preferences: () -> Preferences = { Preferences.userRoot().node(PREF_FOLDER_REVOCATION_NODE) },
) : FolderRevocationPersistence {
    override fun read(profileKey: String): FolderRevocationState = try {
        val n = preferences()
        // Successful sync() is not sufficient on its own: get() still has a default-returning failure mode, so
        // only an explicit affirmative "0"/"1" persisted state is accepted; missing/indeterminate fails closed.
        n.sync()
        when (n.get(profileKey, MISSING_VALUE)) {
            "1" -> FolderRevocationState.REVOKED
            "0" -> FolderRevocationState.NOT_REVOKED
            else -> FolderRevocationState.UNAVAILABLE
        }
    } catch (_: Throwable) {
        FolderRevocationState.UNAVAILABLE
    }

    override fun markRevoked(profileKey: String): Boolean = runCatching {
        val n = preferences()
        n.put(profileKey, "1")
        // A flush failure means the backing store may still hold the old value; report false durability.
        n.flush()
        n.get(profileKey, MISSING_VALUE) == "1"
    }.getOrDefault(false)

    override fun clearRevoked(profileKey: String): Boolean = runCatching {
        val n = preferences()
        // Persist an explicit affirmative "not revoked" state instead of deleting the key; a missing key is
        // indistinguishable from an unavailable/defaulted read on the next restore.
        n.put(profileKey, "0")
        n.flush()
        n.get(profileKey, MISSING_VALUE) == "0"
    }.getOrDefault(false)

    private companion object {
        const val MISSING_VALUE = "__xmusic_revocation_missing__"
    }
}

/** Immutable status snapshot published under [DesktopFolderSettings]'s lock for lock-free readers. */
internal data class FolderSettingsStatus(
    val sessionOnly: Boolean,
    val blocked: Boolean,
    val lastError: FolderSettingsError?,
    val notice: String?,
)

/** Session-lifetime durable invalidation: survives recreating settings/prefs objects in this process even if all disk writes fail. */
internal object FolderConsentSessionRevocations {
    private val revoked = ConcurrentHashMap.newKeySet<String>()
    fun mark(profileKey: String) { revoked.add(profileKey) }
    fun clear(profileKey: String) { revoked.remove(profileKey) }
    fun isRevoked(profileKey: String): Boolean = profileKey in revoked
}

/**
 * Persistent desktop music-folder settings.
 *
 * `downloads.folder.v1` holds Base64(DPAPI-protected canonical UTF-8 path) and `downloads.folder.network` holds
 * "1"/"0"; both are always written together through [FilePrefs.putBatch]. The path is never written in plaintext.
 * A corrupt/unreadable saved blob is BLOCKED, never treated as "no folder". A protection or write failure keeps the
 * chosen folder usable for the current session only (never silently reverting to network-only mode). A failed clear
 * disables scans in memory and surfaces the save error.
 */
internal class DesktopFolderSettings(
    private val prefs: FilePrefs,
    private val protector: SecretProtector,
    private val independentRevocation: FolderRevocationPersistence = PreferencesFolderRevocationPersistence(),
    private val access: MusicFileSystem = WindowsMusicFileAccess(),
) {
    private val lock = Any()
    /** Independent layer locks so a blocked marker operation cannot hold up the independent store (and vice versa). */
    private val markerIoLock = Any()
    private val independentIoLock = Any()
    private val profileKey: String = prefs.file.toAbsolutePath().normalize().toString()
    private val preferenceKey: String = MessageDigest.getInstance("SHA-256")
        .digest(profileKey.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    /** Test seam: force the profile-local tombstone write to fail (for simultaneous-failure regression tests). */
    @Volatile internal var revocationMarkerFailureForTest: (() -> Boolean)? = null
    /** Test seam: runs at the start of marker persistence, before the first filesystem mutation. */
    @Volatile internal var revocationMarkerWriteHookForTest: (() -> Unit)? = null
    /** In-memory binding cache for the persisted root, so early recovery can reject another folder without decrypting. */
    @Volatile private var persistedRootKnown: Boolean = false
    @Volatile private var persistedRootIdentity: Path? = null
    /**
     * Durable fail-closed revocation tombstone kept beside prefs.json. A failed withdrawal writes this marker
     * independently of [FilePrefs] so a restart cannot restore an old hybrid grant even while prefs writes keep
     * failing; only a later committed grant clears it.
     */
    private val revocationMarker: Path = prefs.file.toAbsolutePath().normalize().parent
        ?.resolve(REVOCATION_MARKER_FILE)
        ?: java.nio.file.Paths.get(REVOCATION_MARKER_FILE)

    private var sessionConfig: FolderConfig? = null
    private var sessionOnlyFlag = false
    private var blockedInMemory = false
    private var clearFailedBlocked = false
    private var fallbackRevokedInMemory = false
    private var lastErrorValue: FolderSettingsError? = null
    private var noticeValue: String? = null
    /** Published under [lock] on every mutation; readers never acquire [lock] (no disk/DPAPI blocking). */
    @Volatile private var status = FolderSettingsStatus(
        sessionOnly = false,
        blocked = false,
        lastError = null,
        notice = null,
    )

    /** Atomic lock-free status view for snapshot publication and UI readers. */
    internal val statusSnapshot: FolderSettingsStatus get() = status

    /** True while the active folder is usable only for this process because protection or persistence failed. */
    val sessionOnly: Boolean get() = status.sessionOnly

    /** Last settings failure; null after a clean load/save/clear. */
    val lastError: FolderSettingsError? get() = status.lastError

    /** Localized notice for session-only use or a failed save/clear; null otherwise. */
    val notice: String? get() = status.notice

    /** True while the configured root is blocked and requires an explicit user action (choose/clear). */
    val blocked: Boolean get() = status.blocked

    private inline fun <T> locked(block: () -> T): T = synchronized(lock) {
        try {
            block()
        } finally {
            status = FolderSettingsStatus(
                sessionOnly = sessionOnlyFlag,
                blocked = clearFailedBlocked || blockedInMemory || sessionConfig?.blocked == true,
                lastError = lastErrorValue,
                notice = noticeValue,
            )
        }
    }

    fun load(): FolderConfig = locked {
        if (clearFailedBlocked) return FolderConfig(root = null, allowNetwork = false, blocked = true)
        if (sessionOnlyFlag) {
            val config = sessionConfig
            if (config != null) return config
        }
        if (blockedInMemory) return FolderConfig(root = null, allowNetwork = false, blocked = true)

        val raw = prefs.get(KEY_FOLDER)
        if (raw == null) {
            // Absent root means the original network mode, regardless of a stray network key.
            persistedRootKnown = true
            persistedRootIdentity = null
            lastErrorValue = null
            noticeValue = null
            return FolderConfig(root = null, allowNetwork = true, blocked = false)
        }
        when (val decoded = decodePersistedRoot(raw)) {
            is DecodeResult.Ok -> {
                persistedRootKnown = true
                persistedRootIdentity = decoded.canonical
                val allowNetwork = prefs.get(KEY_NETWORK) == "1" &&
                    !fallbackRevokedInMemory &&
                    !hasDurableRevocationLocked()
                lastErrorValue = null
                noticeValue = null
                FolderConfig(root = decoded.canonical, allowNetwork = allowNetwork, blocked = false)
            }
            is DecodeResult.Failed -> {
                persistedRootKnown = false
                persistedRootIdentity = null
                blockedInMemory = true
                lastErrorValue = decoded.error
                noticeValue = null
                FolderConfig(root = null, allowNetwork = false, blocked = true)
            }
        }
    }

    fun save(
        config: FolderConfig,
        stillDesired: (() -> Boolean)? = null,
    ): Boolean = locked {
        if (config.blocked) {
            lastErrorValue = FolderSettingsError.INVALID_ROOT
            noticeValue = saveFailedMessage()
            return false
        }
        val root = config.root ?: return clearLocked()
        val parsed = FolderPathPolicy.parseSafeAbsolutePath(root.toString())
        val canonical = if (parsed == null) {
            null
        } else {
            try {
                access.validateRoot(parsed, emptyList()).canonical
            } catch (_: FolderException) {
                null
            } catch (_: Throwable) {
                null
            }
        }
        if (canonical == null) {
            lastErrorValue = FolderSettingsError.INVALID_ROOT
            noticeValue = saveFailedMessage()
            return false
        }
        val sameSessionRoot = sessionOnlyFlag &&
            sessionConfig?.root?.let { FolderPathPolicy.samePath(it, canonical) } == true
        val canonicalText = canonical.toString()
        val plain = canonicalText.toByteArray(Charsets.UTF_8)
        if (canonicalText.length > FolderPathPolicy.MAX_PATH_TEXT_CHARS ||
            plain.size > FolderPathPolicy.MAX_PATH_BYTES
        ) {
            plain.fill(0)
            lastErrorValue = FolderSettingsError.INVALID_ROOT
            noticeValue = saveFailedMessage()
            return false
        }

        val blob: ByteArray? = try {
            protector.protect(plain, ENTROPY, DESCRIPTION)
        } catch (_: Throwable) {
            null
        } finally {
            plain.fill(0)
        }
        if (blob == null || blob.isEmpty() || blob.size > MAX_BLOB_BYTES) {
            // Only a durably persisted matching root is handled as a durable-root failure. A repeated selection
            // of a session-only root must stay session-only and must not stage profile-wide fail-closed state
            // against a different persisted folder.
            if (persistedRootMatches(canonical)) {
                return persistedWriteFailureLocked(canonical, config.allowNetwork, FolderSettingsError.PROTECT_FAILED)
            }
            return sessionOnlyFailure(
                canonical = canonical,
                allowNetwork = config.allowNetwork,
                error = FolderSettingsError.PROTECT_FAILED,
                message = sessionOnlyMessage(),
            )
        }
        val encoded = Base64.getEncoder().encodeToString(blob)
        if (encoded.length > MAX_ENCODED_CHARS) {
            if (persistedRootMatches(canonical)) {
                return persistedWriteFailureLocked(canonical, config.allowNetwork, FolderSettingsError.PROTECT_FAILED)
            }
            return sessionOnlyFailure(
                canonical = canonical,
                allowNetwork = config.allowNetwork,
                error = FolderSettingsError.PROTECT_FAILED,
                message = sessionOnlyMessage(),
            )
        }

        // A newly selected folder starts with network hybrid fallback off ("0"). Toggling the fallback on an
        // unchanged persisted root writes "1". A previously session-only root that is still the active session
        // root is not "new": saving it with explicit consent true must persist "1" (never report success while
        // silently persisting "0"). Both keys are updated in one transactional putBatch call.
        // Session consent only affects the explicit value we commit; durable failure/fail-closed handling below
        // must be bound to the actually persisted root, never to session-only state.
        val durablyPersisted = persistedRootMatches(canonical)
        val networkValue = if (config.allowNetwork && (durablyPersisted || sameSessionRoot)) "1" else "0"
        val persisted = prefs.putBatch(
            mapOf(KEY_FOLDER to encoded, KEY_NETWORK to networkValue),
            writeGuard = stillDesired,
        )
        if (!persisted) {
            if (durablyPersisted) {
                return persistedWriteFailureLocked(canonical, config.allowNetwork, FolderSettingsError.WRITE_FAILED)
            }
            return sessionOnlyFailure(
                canonical = canonical,
                allowNetwork = config.allowNetwork,
                error = FolderSettingsError.WRITE_FAILED,
                message = saveFailedMessage(),
            )
        }
        persistedRootKnown = true
        persistedRootIdentity = canonical
        val grantStillDesired = if (networkValue == "1" && stillDesired != null) {
            try {
                stillDesired()
            } catch (e: Error) {
                throw e
            } catch (_: Throwable) {
                false
            }
        } else {
            true
        }
        if (networkValue == "1" && !grantStillDesired) {
            // The grant passed the pre-move guard and reached disk, but withdrawal superseded it at/after commit:
            // compensate immediately (durable "0" when possible plus revocation layers) so recovery cannot grant.
            compensateSupersededGrantLocked()
            return false
        }
        if (networkValue == "1" && !clearDurableRevocationsLocked()) {
            // The prefs write alone cannot authorize consent while a durable revocation remains: restore "0"
            // best-effort, keep revocation fail-closed, and report failure instead of a phantom success.
            compensateSupersededGrantLocked()
            return false
        }
        if (networkValue == "1" && stillDesired != null) {
            // A withdrawal accepted concurrently with finalization may have written recovery layers after our clear.
            val stillDesiredAfterClear = try {
                stillDesired()
            } catch (e: Error) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (!stillDesiredAfterClear) {
                compensateSupersededGrantLocked()
                return false
            }
        }
        if (networkValue == "0") {
            // A durable "0" wins regardless of any stale revocation; clear all layers best-effort for later grants.
            clearDurableRevocationsLocked()
        }
        sessionOnlyFlag = false
        sessionConfig = null
        blockedInMemory = false
        clearFailedBlocked = false
        fallbackRevokedInMemory = false
        lastErrorValue = null
        noticeValue = null
        true
    }

    /**
     * Withdraws network-fallback consent for [root] without requiring the root to be reachable/protectable.
     * The persisted blob is decrypted only to bind the toggle to the same configured folder; a failed write is
     * fail-closed: the effective caller state stays disabled and the next successful flush writes "0".
     */
    internal fun withdrawNetworkConsent(root: Path): Boolean = locked {
        fun failClosedSession() {
            val cfg = sessionConfig
            if (sessionOnlyFlag && cfg != null) {
                val cfgRoot = cfg.root
                if (cfgRoot != null && FolderPathPolicy.samePath(cfgRoot, root)) {
                    sessionConfig = cfg.copy(allowNetwork = false)
                }
            }
        }
        val raw = prefs.get(KEY_FOLDER) ?: run {
            // A session-only folder has no durable hybrid consent bound to it, but the session copy must still
            // fail closed so a later load cannot resurrect the in-memory grant.
            persistedRootKnown = true
            persistedRootIdentity = null
            failClosedSession()
            fallbackRevokedInMemory = true
            FolderConsentSessionRevocations.mark(profileKey)
            lastErrorValue = null
            noticeValue = null
            return true
        }
        val persistedPath = decodePersistedLexical(raw)
        if (persistedPath != null) {
            persistedRootKnown = true
            persistedRootIdentity = persistedPath
            val normalizedRoot = try {
                root.toAbsolutePath().normalize()
            } catch (_: Throwable) {
                null
            }
            if (normalizedRoot != null && !FolderPathPolicy.samePath(persistedPath, normalizedRoot)) {
                // Another folder is persisted; never alter its consent from a stale/session-only selector, but
                // fail closed the session-only copy of the requested root.
                failClosedSession()
                return true
            }
        }
        // A matching or unreadable persisted blob both fail closed by revoking hybrid consent.
        val wrote = prefs.putBatch(mapOf(KEY_NETWORK to "0"))
        if (wrote) {
            failClosedSession()
            fallbackRevokedInMemory = false
            // "0" is already durable; clearing older revocation layers is best-effort and cannot re-enable consent.
            clearDurableRevocationsLocked()
            lastErrorValue = null
            noticeValue = null
            return true
        }
        // Keep the durable prefs value untouched in memory, queue a fail-closed revocation for the next flush AND
        // persist revocation independently: profile-local tombstone, independent user store and session invalidation.
        prefs.stageFailClosed(KEY_NETWORK, "0")
        failClosedSession()
        fallbackRevokedInMemory = true
        writeDurableRevocationLocked()
        lastErrorValue = FolderSettingsError.WRITE_FAILED
        noticeValue = saveFailedMessage()
        false
    }

    private fun hasDurableRevocationLocked(): Boolean {
        if (FolderConsentSessionRevocations.isRevoked(profileKey)) return true
        val independent = try {
            independentRevocation.read(preferenceKey)
        } catch (_: Throwable) {
            FolderRevocationState.UNAVAILABLE
        }
        when (independent) {
            FolderRevocationState.REVOKED, FolderRevocationState.UNAVAILABLE -> return true
            FolderRevocationState.NOT_REVOKED -> Unit
        }
        return try {
            if (DesktopPathSafety.pathTraversesLinkOrReparsePoint(revocationMarker)) {
                // A linked/ambiguous marker location must fail closed and must never be treated as cleared.
                true
            } else {
                val exists = Files.exists(revocationMarker, LinkOption.NOFOLLOW_LINKS)
                if (exists) true else !Files.notExists(revocationMarker, LinkOption.NOFOLLOW_LINKS)
            }
        } catch (_: Throwable) {
            true
        }
    }

    private fun writeDurableRevocationLocked(): Boolean {
        // Session invalidation is always recorded first so same-process restart stays revoked even if both disk writes fail.
        FolderConsentSessionRevocations.mark(profileKey)
        val layersOk = writeDurableRevocationLayers()
        if (!layersOk) {
            xlog("folders: revocation marker and independent store both failed; session invalidation active")
        }
        return layersOk
    }

    private fun writeMarkerLayer(): Boolean = synchronized(markerIoLock) {
        writeRevocationMarkerFileLocked()
    }

    private fun writeIndependentLayer(): Boolean = synchronized(independentIoLock) {
        runCatching { independentRevocation.markRevoked(preferenceKey) }.getOrDefault(false)
    }

    private fun writeDurableRevocationLayers(): Boolean {
        // Run both durable layers independently: a blocked marker filesystem call must never prevent the
        // independent store from recording revocation (and vice versa).
        val markerTask = recoveryExecutor.submit<Boolean> { writeMarkerLayer() }
        val independentTask = recoveryExecutor.submit<Boolean> { writeIndependentLayer() }
        val markerOk = try {
            markerTask.get()
        } catch (_: Throwable) {
            false
        }
        val independentOk = try {
            independentTask.get()
        } catch (_: Throwable) {
            false
        }
        return markerOk || independentOk
    }

    private fun writeRevocationMarkerFileLocked(): Boolean {
        revocationMarkerWriteHookForTest?.invoke()
        val failure = revocationMarkerFailureForTest
        if (failure != null) {
            val failed = try {
                failure()
            } catch (e: Error) {
                throw e
            } catch (_: Throwable) {
                true
            }
            if (failed) return false
        }
        var tmp: Path? = null
        return try {
            val target = revocationMarker
            if (!DesktopPathSafety.prepareSafeParentDirectoryForFile(target)) return false
            if (!DesktopPathSafety.isRegularFileOrAbsent(target)) return false
            val dir = target.parent ?: return false
            val posix = dir.fileSystem.supportedFileAttributeViews().contains("posix")
            val created = if (posix) {
                Files.createTempFile(
                    dir,
                    "${target.fileName}.",
                    ".tmp",
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                    ),
                )
            } else {
                Files.createTempFile(dir, "${target.fileName}.", ".tmp")
            }
            tmp = created
            FileChannel.open(created, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val buffer = ByteBuffer.wrap(REVOCATION_MARKER_BYTES)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            if (DesktopPathSafety.pathTraversesLinkOrReparsePoint(target) ||
                !DesktopPathSafety.isRegularFileOrAbsent(target)
            ) {
                Files.deleteIfExists(created)
                tmp = null
                return false
            }
            try {
                Files.move(created, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                if (!Files.exists(created)) throw e
                if (DesktopPathSafety.pathTraversesLinkOrReparsePoint(target) ||
                    !DesktopPathSafety.isRegularFileOrAbsent(target)
                ) {
                    throw e
                }
                Files.move(created, target, StandardCopyOption.REPLACE_EXISTING)
            }
            tmp = null
            true
        } catch (e: Error) {
            throw e
        } catch (_: Throwable) {
            false
        } finally {
            tmp?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun clearRevocationMarkerFileLocked(): Boolean {
        val target = revocationMarker
        return try {
            if (DesktopPathSafety.pathTraversesLinkOrReparsePoint(target)) return false
            // Only an affirmatively absent marker is already cleared; indeterminate attribute access is not success.
            if (DesktopPathSafety.isConfirmedAbsent(target)) return true
            // Never delete a directory, link, junction or device sitting at the marker path.
            if (DesktopPathSafety.existsConfirmed(target) != true ||
                !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) ||
                !DesktopPathSafety.isRegularFileOrAbsent(target)
            ) {
                return false
            }
            Files.deleteIfExists(target)
            DesktopPathSafety.isConfirmedAbsent(target)
        } catch (_: Throwable) {
            false
        }
    }

    private fun clearDurableRevocationsLocked(): Boolean {
        val markerOk = synchronized(markerIoLock) { clearRevocationMarkerFileLocked() }
        val independentOk = synchronized(independentIoLock) {
            runCatching { independentRevocation.clearRevoked(preferenceKey) }.getOrDefault(false)
        }
        return if (markerOk && independentOk) {
            FolderConsentSessionRevocations.clear(profileKey)
            true
        } else {
            false
        }
    }

    private fun compensateSupersededGrantLocked() {
        val reverted = try {
            prefs.putBatch(mapOf(KEY_NETWORK to "0"))
        } catch (_: Throwable) {
            false
        }
        if (!reverted) prefs.stageFailClosed(KEY_NETWORK, "0")
        fallbackRevokedInMemory = true
        writeDurableRevocationLocked()
        lastErrorValue = FolderSettingsError.WRITE_FAILED
        noticeValue = saveFailedMessage()
    }

    /**
     * Records durable fail-closed withdrawal recovery before any slow FIFO/decrypt operation. Safe to call without
     * [lock] so shutdown budget is never lost behind a blocked credentials decrypt.
     */
    internal fun recordAcceptedWithdrawal(root: Path) {
        val normalizedRoot = try {
            root.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            null
        }
        // Bind recovery to the durable folder identity. A session-only replacement must never revoke the
        // previously persisted folder's consent through profile-wide marker/independent/prefs layers.
        val known = persistedRootKnown
        val persisted = persistedRootIdentity
        if (known) {
            if (persisted == null) return
            if (normalizedRoot != null && !FolderPathPolicy.samePath(persisted, normalizedRoot)) return
        } else {
            val raw = runCatching { prefs.get(KEY_FOLDER) }.getOrNull() ?: return
            val decoded = decodePersistedLexical(raw)
            if (decoded != null) {
                persistedRootKnown = true
                persistedRootIdentity = decoded
                if (normalizedRoot != null && !FolderPathPolicy.samePath(decoded, normalizedRoot)) return
            }
            // Unreadable persisted blob falls through fail-closed.
        }
        FolderConsentSessionRevocations.mark(profileKey)
        // Start both filesystem paths independently before touching FilePrefs so a blocked marker operation cannot
        // prevent the independent store or staged fail-closed prefs from progressing.
        val markerTask = recoveryExecutor.submit<Boolean> { writeMarkerLayer() }
        val independentTask = recoveryExecutor.submit<Boolean> { writeIndependentLayer() }
        runCatching { prefs.stageFailClosed(KEY_NETWORK, "0") }
        val markerOk = try { markerTask.get() } catch (_: Throwable) { false }
        val independentOk = try { independentTask.get() } catch (_: Throwable) { false }
        if (!markerOk && !independentOk) {
            xlog("folders: early withdrawal recovery layers incomplete; session/staged-prefs active")
        }
    }

    /** Failure to persist a change for an already durable root: keep it usable, surface the error, fail closed. */
    private fun persistedWriteFailureLocked(
        canonical: Path,
        allowNetwork: Boolean,
        error: FolderSettingsError,
    ): Boolean {
        if (!allowNetwork) {
            prefs.stageFailClosed(KEY_NETWORK, "0")
            val cfg = sessionConfig
            if (sessionOnlyFlag && cfg != null) {
                val cfgRoot = cfg.root
                if (cfgRoot != null && FolderPathPolicy.samePath(cfgRoot, canonical)) {
                    sessionConfig = cfg.copy(allowNetwork = false)
                }
            }
        }
        lastErrorValue = error
        noticeValue = saveFailedMessage()
        return false
    }

    fun clear(): Boolean = locked { clearLocked() }

    private fun clearLocked(): Boolean {
        val persisted = prefs.putBatch(mapOf(KEY_FOLDER to null, KEY_NETWORK to null))
        if (persisted) {
            persistedRootKnown = true
            persistedRootIdentity = null
            sessionOnlyFlag = false
            sessionConfig = null
            blockedInMemory = false
            clearFailedBlocked = false
            fallbackRevokedInMemory = false
            clearDurableRevocationsLocked()
            lastErrorValue = null
            noticeValue = null
            return true
        }
        // Failed clear disables scans in memory; never start a stale copy after the user cleared the folder.
        sessionOnlyFlag = false
        sessionConfig = null
        clearFailedBlocked = true
        lastErrorValue = FolderSettingsError.CLEAR_FAILED
        noticeValue = saveFailedMessage()
        return false
    }

    private fun sessionOnlyFailure(
        canonical: Path,
        allowNetwork: Boolean,
        error: FolderSettingsError,
        message: String,
    ): Boolean {
        sessionOnlyFlag = true
        sessionConfig = FolderConfig(root = canonical, allowNetwork = allowNetwork, blocked = false)
        blockedInMemory = false
        clearFailedBlocked = false
        lastErrorValue = error
        noticeValue = message
        return false
    }

    private fun sessionOnlyMessage(): String =
        tr("Папка только для этого сеанса", "Folder for this session only")

    private fun saveFailedMessage(): String =
        tr("Не удалось сохранить настройку", "Could not save setting")

    private fun persistedRootMatches(canonical: Path): Boolean {
        val raw = prefs.get(KEY_FOLDER) ?: run {
            persistedRootKnown = true
            persistedRootIdentity = null
            return false
        }
        val decoded = decodePersistedRoot(raw)
        if (decoded is DecodeResult.Ok) {
            persistedRootKnown = true
            persistedRootIdentity = decoded.canonical
            return FolderPathPolicy.samePath(decoded.canonical, canonical)
        }
        return false
    }

    /** Decodes the protected blob to a safe normalized path without touching the filesystem (works unplugged). */
    private fun decodePersistedLexical(raw: String): Path? {
        if (raw.isEmpty() || raw.length > MAX_ENCODED_CHARS) return null
        val blob = try {
            Base64.getDecoder().decode(raw)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (blob.isEmpty() || blob.size > MAX_BLOB_BYTES) return null
        val plain = try {
            protector.unprotect(blob, ENTROPY)
        } catch (_: Throwable) {
            return null
        }
        try {
            if (plain.isEmpty() || plain.size > FolderPathPolicy.MAX_PATH_BYTES) return null
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(plain))
                    .toString()
            } catch (_: CharacterCodingException) {
                return null
            }
            if (text.isEmpty() || text.length > FolderPathPolicy.MAX_PATH_TEXT_CHARS || text.isBlank()) return null
            return FolderPathPolicy.parseSafeAbsolutePath(text)
        } finally {
            plain.fill(0)
        }
    }

    private sealed interface DecodeResult {
        data class Ok(val canonical: Path) : DecodeResult
        data class Failed(val error: FolderSettingsError) : DecodeResult
    }

    private fun decodePersistedRoot(raw: String): DecodeResult {
        if (raw.isEmpty() || raw.length > MAX_ENCODED_CHARS) {
            return DecodeResult.Failed(FolderSettingsError.SAVED_BLOB_UNREADABLE)
        }
        val blob = try {
            Base64.getDecoder().decode(raw)
        } catch (_: IllegalArgumentException) {
            return DecodeResult.Failed(FolderSettingsError.SAVED_BLOB_UNREADABLE)
        }
        if (blob.isEmpty() || blob.size > MAX_BLOB_BYTES) {
            return DecodeResult.Failed(FolderSettingsError.SAVED_BLOB_UNREADABLE)
        }
        val plain = try {
            protector.unprotect(blob, ENTROPY)
        } catch (_: Throwable) {
            return DecodeResult.Failed(FolderSettingsError.SAVED_BLOB_UNREADABLE)
        }
        try {
            if (plain.isEmpty() || plain.size > FolderPathPolicy.MAX_PATH_BYTES) {
                return DecodeResult.Failed(FolderSettingsError.SAVED_BLOB_UNREADABLE)
            }
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(plain))
                    .toString()
            } catch (_: CharacterCodingException) {
                return DecodeResult.Failed(FolderSettingsError.SAVED_BLOB_UNREADABLE)
            }
            if (text.isEmpty() || text.length > FolderPathPolicy.MAX_PATH_TEXT_CHARS || text.isBlank()) {
                return DecodeResult.Failed(FolderSettingsError.SAVED_BLOB_UNREADABLE)
            }
            val parsed = FolderPathPolicy.parseSafeAbsolutePath(text)
                ?: return DecodeResult.Failed(FolderSettingsError.SAVED_BLOB_UNREADABLE)
            val canonical = try {
                access.validateRoot(parsed, emptyList()).canonical
            } catch (_: FolderException) {
                return DecodeResult.Failed(FolderSettingsError.INVALID_ROOT)
            } catch (_: Throwable) {
                return DecodeResult.Failed(FolderSettingsError.INVALID_ROOT)
            }
            return DecodeResult.Ok(canonical)
        } finally {
            plain.fill(0)
        }
    }

    companion object {
        const val KEY_FOLDER = "downloads.folder.v1"
        const val KEY_NETWORK = "downloads.folder.network"
        const val ENTROPY_TEXT = "xmusic.downloads.folder.v1"
        const val DESCRIPTION = "xMusic Music Folder"
        const val REVOCATION_MARKER_FILE = "downloads.folder.revoked"
        const val MAX_ENCODED_CHARS = 96 * 1024
        const val MAX_BLOB_BYTES = 64 * 1024
        val ENTROPY: ByteArray = ENTROPY_TEXT.toByteArray(Charsets.UTF_8)
        private val REVOCATION_MARKER_BYTES: ByteArray = "revoked\n".toByteArray(Charsets.UTF_8)
        private val recoveryExecutor: java.util.concurrent.ExecutorService =
            Executors.newCachedThreadPool { r -> Thread(r, "xmusic-folder-recovery").apply { isDaemon = true } }

        /** Test hook: clears in-process session invalidation to simulate an actual new process for independent-store tests. */
        internal fun clearSessionRevocationsForTest(prefsFile: Path) {
            FolderConsentSessionRevocations.clear(prefsFile.toAbsolutePath().normalize().toString())
        }
    }
}
