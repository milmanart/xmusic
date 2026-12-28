package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.tr
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.util.Base64

internal enum class FolderSettingsError {
    SAVED_BLOB_UNREADABLE,
    INVALID_ROOT,
    PROTECT_FAILED,
    WRITE_FAILED,
    CLEAR_FAILED,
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
) {
    private val lock = Any()
    private val access = WindowsMusicFileAccess()

    private var sessionConfig: FolderConfig? = null
    private var sessionOnlyFlag = false
    private var blockedInMemory = false
    private var clearFailedBlocked = false
    private var lastErrorValue: FolderSettingsError? = null
    private var noticeValue: String? = null

    /** True while the active folder is usable only for this process because protection or persistence failed. */
    val sessionOnly: Boolean get() = synchronized(lock) { sessionOnlyFlag }

    /** Last settings failure; null after a clean load/save/clear. */
    val lastError: FolderSettingsError? get() = synchronized(lock) { lastErrorValue }

    /** Localized notice for session-only use or a failed save/clear; null otherwise. */
    val notice: String? get() = synchronized(lock) { noticeValue }

    /** True while the configured root is blocked and requires an explicit user action (choose/clear). */
    val blocked: Boolean
        get() = synchronized(lock) {
            clearFailedBlocked || blockedInMemory || sessionConfig?.blocked == true
        }

    fun load(): FolderConfig = synchronized(lock) {
        if (clearFailedBlocked) return FolderConfig(root = null, allowNetwork = false, blocked = true)
        if (sessionOnlyFlag) {
            val config = sessionConfig
            if (config != null) return config
        }
        if (blockedInMemory) return FolderConfig(root = null, allowNetwork = false, blocked = true)

        val raw = prefs.get(KEY_FOLDER)
        if (raw == null) {
            // Absent root means the original network mode, regardless of a stray network key.
            lastErrorValue = null
            noticeValue = null
            return FolderConfig(root = null, allowNetwork = true, blocked = false)
        }
        when (val decoded = decodePersistedRoot(raw)) {
            is DecodeResult.Ok -> {
                val allowNetwork = prefs.get(KEY_NETWORK) == "1"
                lastErrorValue = null
                noticeValue = null
                FolderConfig(root = decoded.canonical, allowNetwork = allowNetwork, blocked = false)
            }
            is DecodeResult.Failed -> {
                blockedInMemory = true
                lastErrorValue = decoded.error
                noticeValue = null
                FolderConfig(root = null, allowNetwork = false, blocked = true)
            }
        }
    }

    fun save(config: FolderConfig): Boolean = synchronized(lock) {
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
            return sessionOnlyFailure(
                canonical = canonical,
                allowNetwork = config.allowNetwork,
                error = FolderSettingsError.PROTECT_FAILED,
                message = sessionOnlyMessage(),
            )
        }
        val encoded = Base64.getEncoder().encodeToString(blob)
        if (encoded.length > MAX_ENCODED_CHARS) {
            return sessionOnlyFailure(
                canonical = canonical,
                allowNetwork = config.allowNetwork,
                error = FolderSettingsError.PROTECT_FAILED,
                message = sessionOnlyMessage(),
            )
        }

        // A newly selected folder starts with network hybrid fallback off ("0"). Toggling the fallback on an
        // unchanged persisted root writes "1". Both keys are updated in one putBatch call.
        val networkValue = if (config.allowNetwork && persistedRootMatches(canonical)) "1" else "0"
        val persisted = prefs.putBatch(mapOf(KEY_FOLDER to encoded, KEY_NETWORK to networkValue))
        if (!persisted) {
            return sessionOnlyFailure(
                canonical = canonical,
                allowNetwork = config.allowNetwork,
                error = FolderSettingsError.WRITE_FAILED,
                message = saveFailedMessage(),
            )
        }
        sessionOnlyFlag = false
        sessionConfig = null
        blockedInMemory = false
        clearFailedBlocked = false
        lastErrorValue = null
        noticeValue = null
        true
    }

    fun clear(): Boolean = synchronized(lock) { clearLocked() }

    private fun clearLocked(): Boolean {
        val persisted = prefs.putBatch(mapOf(KEY_FOLDER to null, KEY_NETWORK to null))
        if (persisted) {
            sessionOnlyFlag = false
            sessionConfig = null
            blockedInMemory = false
            clearFailedBlocked = false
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
        val raw = prefs.get(KEY_FOLDER) ?: return false
        val decoded = decodePersistedRoot(raw)
        return decoded is DecodeResult.Ok && FolderPathPolicy.samePath(decoded.canonical, canonical)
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
        const val MAX_ENCODED_CHARS = 96 * 1024
        const val MAX_BLOB_BYTES = 64 * 1024
        val ENTROPY: ByteArray = ENTROPY_TEXT.toByteArray(Charsets.UTF_8)
    }
}
