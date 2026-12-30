package win.milmanart.xmusic.desktop.update

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.Locale

/** A signed feed location: HTTPS (or loopback HTTP for tests) or a local directory for dev/test feeds. */
sealed interface FeedLocation {
    data class Http(val baseUrl: String) : FeedLocation
    data class Local(val directory: Path) : FeedLocation
}

/** Resolved feed configuration: location plus the pinned Ed25519 public key (hex, 32 bytes). */
data class ResolvedUpdateFeed(
    val location: FeedLocation,
    val publicKeyHex: String,
    val explicitOverride: Boolean,
)

internal sealed interface UpdateFeedResolution {
    data class Resolved(val config: ResolvedUpdateFeed) : UpdateFeedResolution
    data class InvalidOverride(val reason: String) : UpdateFeedResolution
}

internal object UpdateFeedResolver {
    const val DEFAULT_FEED_URL = "https://xmusic.milmanart.win/updates/windows"
    const val PUBLIC_KEY_HEX = "937a2a4a0086e3065dd197e9a7e91f88c8e116217147328d9abaf5c6306263dd"
    const val ENV_FEED = "XMUSIC_UPDATE_FEED"
    const val FEED_FILE_NAME = "update_feed.txt"
    const val MANIFEST_NAME = "latest.json"
    const val SIGNATURE_NAME = "latest.json.sig"

    private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")
    private val SCHEME_PREFIX = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

    /** Resolves the explicit override (`XMUSIC_UPDATE_FEED`, then `<profile>/update_feed.txt`) else default. */
    fun resolve(
        profileDir: Path,
        env: Map<String, String> = System.getenv(),
        defaultFeedUrl: String = DEFAULT_FEED_URL,
        publicKeyHex: String = PUBLIC_KEY_HEX,
    ): UpdateFeedResolution {
        val envRaw = env[ENV_FEED]?.trim().orEmpty()
        if (envRaw.isNotEmpty()) return parseOverride(envRaw, publicKeyHex)
        val feedFile = profileDir.toAbsolutePath().normalize().resolve(FEED_FILE_NAME)
        if (Files.exists(feedFile, LinkOption.NOFOLLOW_LINKS)) {
            if (!UpdatePaths.isPlainRegularFile(feedFile)) return UpdateFeedResolution.InvalidOverride("feed_file")
            val rawBytes = UpdatePaths.readBoundedRegularFile(feedFile, UpdateLimits.MAX_FEED_FILE_BYTES)
                ?: return UpdateFeedResolution.InvalidOverride("feed_file")
            val raw = String(rawBytes, Charsets.UTF_8).trim()
            if (raw.isNotEmpty()) return parseOverride(raw, publicKeyHex)
        }
        val location = parseLocation(defaultFeedUrl)
            ?: return UpdateFeedResolution.InvalidOverride("default_feed")
        return UpdateFeedResolution.Resolved(
            ResolvedUpdateFeed(location = location, publicKeyHex = publicKeyHex, explicitOverride = false),
        )
    }

    private fun parseOverride(raw: String, publicKeyHex: String): UpdateFeedResolution {
        val location = parseLocation(raw) ?: return UpdateFeedResolution.InvalidOverride("feed_url")
        return UpdateFeedResolution.Resolved(
            ResolvedUpdateFeed(location = location, publicKeyHex = publicKeyHex, explicitOverride = true),
        )
    }

    /** Validates an explicit override or the default feed. HTTPS is required except loopback/local dev feeds. */
    fun parseLocation(rawInput: String): FeedLocation? {
        val raw = rawInput.trim()
        if (raw.isEmpty() || raw.length > UpdateLimits.MAX_FEED_URL_CHARS) return null
        if (raw.any { it == '\u0000' || it == '\r' || it == '\n' || it.code < 0x20 || it.code == 0x7F }) return null
        if (SCHEME_PREFIX.containsMatchIn(raw)) {
            if (raw.contains('\\')) return null
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            when (scheme) {
                "https", "http" -> {
                    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
                    if (host.isBlank()) return null
                    if (scheme == "http" && host !in LOOPBACK_HOSTS) return null
                    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
                    val port = uri.port
                    if (port < -1 || port > 65535) return null
                    val path = uri.rawPath.orEmpty()
                    if (path.any { it == '\\' } || path.split('/').any { it == "." || it == ".." }) return null
                    val cleanRaw = raw.trimEnd('/')
                    val parsed = runCatching { URI(cleanRaw) }.getOrNull() ?: return null
                    if (parsed.host.isNullOrBlank()) return null
                    return FeedLocation.Http(cleanRaw)
                }
                "file" -> {
                    if (!uri.host.isNullOrBlank() && !uri.host.equals("localhost", ignoreCase = true)) return null
                    val path = runCatching { Paths.get(uri) }.getOrNull() ?: return null
                    if (!path.isAbsolute) return null
                    return FeedLocation.Local(path.normalize())
                }
                else -> return null
            }
        }
        val path = runCatching { Paths.get(raw) }.getOrNull() ?: return null
        if (!path.isAbsolute || raw.contains('\u0000')) return null
        return FeedLocation.Local(path.normalize())
    }
}

/** Blocking feed transport seam; tests inject fakes and the default supports HTTPS/loopback HTTP and local dirs. */
internal interface UpdateTransport {
    fun fetchBytes(source: FeedLocation, name: String, maxBytes: Int, timeoutMs: Int): ByteArray
    fun download(
        source: FeedLocation,
        name: String,
        maxBytes: Long,
        expectedSize: Long,
        timeoutMs: Int,
        sink: (ByteArray, Int) -> Unit,
        onProgress: (Long, Long) -> Unit,
    )
}

/** Default transport: strict `java.net.HttpURLConnection` with no redirects and bounded reads/timeouts. */
internal object DefaultUpdateTransport : UpdateTransport {
    private const val USER_AGENT = "xMusic-desktop-updater"
    private const val BUFFER_SIZE = 64 * 1024

    override fun fetchBytes(source: FeedLocation, name: String, maxBytes: Int, timeoutMs: Int): ByteArray {
        validateFeedName(name)
        return when (source) {
            is FeedLocation.Local -> {
                val file = localFile(source, name)
                if (!UpdatePaths.isPlainRegularFile(file)) throw UpdateFailureException(UpdateFailureKind.NETWORK)
                val size = runCatching { Files.size(file) }.getOrNull()
                    ?: throw UpdateFailureException(UpdateFailureKind.NETWORK)
                if (size > maxBytes) throw UpdateFailureException(UpdateFailureKind.MANIFEST_TOO_LARGE)
                try {
                    Files.newInputStream(file).use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            total += read
                            if (total > maxBytes) throw UpdateFailureException(UpdateFailureKind.MANIFEST_TOO_LARGE)
                            out.write(buffer, 0, read)
                        }
                        out.toByteArray()
                    }
                } catch (e: UpdateFailureException) {
                    throw e
                } catch (_: IOException) {
                    throw UpdateFailureException(UpdateFailureKind.NETWORK)
                }
            }
            is FeedLocation.Http -> fetchHttp(source, name, maxBytes, timeoutMs)
        }
    }

    override fun download(
        source: FeedLocation,
        name: String,
        maxBytes: Long,
        expectedSize: Long,
        timeoutMs: Int,
        sink: (ByteArray, Int) -> Unit,
        onProgress: (Long, Long) -> Unit,
    ) {
        validateFeedName(name)
        when (source) {
            is FeedLocation.Local -> {
                val file = localFile(source, name)
                if (!UpdatePaths.isPlainRegularFile(file)) throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
                val size = runCatching { Files.size(file) }.getOrNull()
                    ?: throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
                if (size > maxBytes || (expectedSize > 0 && size > expectedSize)) {
                    throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                }
                if (expectedSize > 0 && size != expectedSize) {
                    throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                }
                readLocalDownload(file, maxBytes, expectedSize, sink, onProgress)
            }
            is FeedLocation.Http -> downloadHttp(source, name, maxBytes, expectedSize, timeoutMs, sink, onProgress)
        }
    }

    private fun readLocalDownload(
        file: Path,
        maxBytes: Long,
        expectedSize: Long,
        sink: (ByteArray, Int) -> Unit,
        onProgress: (Long, Long) -> Unit,
    ) {
        try {
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                var total = 0L
                val totalHint = if (expectedSize > 0) expectedSize else runCatching { Files.size(file) }.getOrDefault(0L)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > maxBytes || (expectedSize > 0 && total > expectedSize)) {
                        throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                    }
                    sink(buffer, read)
                    onProgress(total, totalHint)
                }
                if (expectedSize > 0 && total != expectedSize) {
                    throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                }
            }
        } catch (e: UpdateFailureException) {
            throw e
        } catch (_: IOException) {
            throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
        }
    }

    private fun fetchHttp(source: FeedLocation.Http, name: String, maxBytes: Int, timeoutMs: Int): ByteArray {
        val url = feedUrl(source, name)
        val connection = openConnection(url, timeoutMs, maxBytes.toLong(), 0L)
        try {
            val code = try {
                connection.responseCode
            } catch (_: IOException) {
                throw UpdateFailureException(UpdateFailureKind.NETWORK)
            }
            if (code !in 200..299) throw UpdateFailureException(UpdateFailureKind.NETWORK)
            val length = connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
            if (length != null && (length < 0 || length > maxBytes)) {
                throw UpdateFailureException(UpdateFailureKind.MANIFEST_TOO_LARGE)
            }
            try {
                (connection.inputStream ?: throw UpdateFailureException(UpdateFailureKind.NETWORK)).use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        total += read
                        if (total > maxBytes) throw UpdateFailureException(UpdateFailureKind.MANIFEST_TOO_LARGE)
                        out.write(buffer, 0, read)
                    }
                    return out.toByteArray()
                }
            } catch (e: UpdateFailureException) {
                throw e
            } catch (_: IOException) {
                throw UpdateFailureException(UpdateFailureKind.NETWORK)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadHttp(
        source: FeedLocation.Http,
        name: String,
        maxBytes: Long,
        expectedSize: Long,
        timeoutMs: Int,
        sink: (ByteArray, Int) -> Unit,
        onProgress: (Long, Long) -> Unit,
    ) {
        val url = feedUrl(source, name)
        val connection = openConnection(url, timeoutMs, maxBytes, expectedSize)
        try {
            val code = try {
                connection.responseCode
            } catch (_: IOException) {
                throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
            }
            if (code !in 200..299) throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
            val length = connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
            if (length != null && (length < 0 || length > maxBytes || (expectedSize > 0 && length > expectedSize))) {
                throw UpdateFailureException(UpdateFailureKind.DAMAGED)
            }
            if (length != null && expectedSize > 0 && length != expectedSize) {
                throw UpdateFailureException(UpdateFailureKind.DAMAGED)
            }
            try {
                (connection.inputStream ?: throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)).use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var total = 0L
                    val totalHint = if (expectedSize > 0) expectedSize else (length ?: 0L)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        total += read
                        if (total > maxBytes || (expectedSize > 0 && total > expectedSize)) {
                            throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                        }
                        sink(buffer, read)
                        onProgress(total, totalHint)
                    }
                    if (expectedSize > 0 && total != expectedSize) {
                        throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                    }
                }
            } catch (e: UpdateFailureException) {
                throw e
            } catch (_: IOException) {
                throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(
        url: URL,
        timeoutMs: Int,
        maxBytes: Long,
        expectedSize: Long,
    ): HttpURLConnection {
        val connection = try {
            url.openConnection() as? HttpURLConnection
        } catch (_: Throwable) {
            null
        } ?: throw UpdateFailureException(UpdateFailureKind.NETWORK)
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.requestMethod = "GET"
        connection.connectTimeout = timeoutMs.coerceAtLeast(1)
        connection.readTimeout = timeoutMs.coerceAtLeast(1)
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept", "*/*")
        connection.setRequestProperty("Cache-Control", "no-cache")
        return connection
    }

    private fun feedUrl(source: FeedLocation.Http, name: String): URL {
        val base = source.baseUrl.trimEnd('/')
        return try {
            URL("$base/$name")
        } catch (_: Throwable) {
            throw UpdateFailureException(UpdateFailureKind.INVALID_FEED)
        }
    }

    private fun localFile(source: FeedLocation.Local, name: String): Path {
        val dir = source.directory.toAbsolutePath().normalize()
        val file = dir.resolve(name).normalize()
        if (file.parent != dir || !file.startsWith(dir)) {
            throw UpdateFailureException(UpdateFailureKind.INVALID_FEED)
        }
        return file
    }

    private fun validateFeedName(name: String) {
        if (name.isEmpty() || name.length > UpdateLimits.MAX_ARCHIVE_FILE_CHARS ||
            name.contains('/') || name.contains('\\') || name == "." || name == ".." ||
            name.contains("..") || name.any { it == ':' || it.code < 0x20 }
        ) {
            throw UpdateFailureException(UpdateFailureKind.BAD_FILE)
        }
    }
}

/** High-level feed client: verifies signed manifest bytes and exact archive size/SHA-256 before extraction. */
internal object UpdateFeedClient {
    fun fetchManifest(config: ResolvedUpdateFeed, transport: UpdateTransport): UpdateManifest {
        val raw = transport.fetchBytes(
            config.location,
            UpdateFeedResolver.MANIFEST_NAME,
            UpdateLimits.MAX_MANIFEST_BYTES,
            UpdateLimits.MANIFEST_TIMEOUT_MS,
        )
        val sig = transport.fetchBytes(
            config.location,
            UpdateFeedResolver.SIGNATURE_NAME,
            UpdateLimits.MAX_SIG_BYTES,
            UpdateLimits.MANIFEST_TIMEOUT_MS,
        )
        return UpdateManifestCodec.verifyAndParse(raw, sig, config.publicKeyHex)
    }

    fun downloadArchive(
        config: ResolvedUpdateFeed,
        manifest: UpdateManifest,
        transport: UpdateTransport,
        destination: Path,
        onProgress: (Float) -> Unit = {},
    ): Path {
        val parent = destination.toAbsolutePath().normalize().parent
            ?: throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
        if (!UpdatePaths.ensurePlainDirectory(parent)) {
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
        val dest = destination.toAbsolutePath().normalize()
        if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
            if (!UpdatePaths.isPlainRegularFile(dest)) throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
            if (!runCatching { Files.deleteIfExists(dest) }.getOrDefault(false)) {
                throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
            }
        }
        try {
            Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                var lastProgress = -1
                transport.download(
                    config.location,
                    manifest.file,
                    UpdateLimits.MAX_ARCHIVE_BYTES,
                    manifest.size,
                    UpdateLimits.ARCHIVE_TIMEOUT_MS,
                    sink = { buffer, length -> out.write(buffer, 0, length) },
                    onProgress = { read, total ->
                        val denom = if (total > 0) total else manifest.size
                        val pct = if (denom > 0) ((read * 100) / denom).coerceIn(0, 100).toInt() else 0
                        if (pct != lastProgress) {
                            lastProgress = pct
                            onProgress(pct / 100f)
                        }
                    },
                )
                out.flush()
            }
            runCatching {
                java.nio.channels.FileChannel.open(dest, StandardOpenOption.WRITE).use { it.force(true) }
            }
            val size = runCatching { Files.size(dest) }.getOrNull() ?: -1L
            if (size != manifest.size) throw UpdateFailureException(UpdateFailureKind.DAMAGED)
            val hash = runCatching { UpdatePaths.sha256(dest) }.getOrNull()
            if (hash == null || !hash.equals(manifest.sha256, ignoreCase = true)) {
                throw UpdateFailureException(UpdateFailureKind.BAD_SHA)
            }
            onProgress(1f)
            return dest
        } catch (t: Throwable) {
            runCatching {
                if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS) && UpdatePaths.isPlainRegularFile(dest)) {
                    Files.deleteIfExists(dest)
                }
            }
            if (t is UpdateFailureException) throw t
            throw UpdateFailureException(UpdateFailureKind.DOWNLOAD_FAILED)
        }
    }
}
