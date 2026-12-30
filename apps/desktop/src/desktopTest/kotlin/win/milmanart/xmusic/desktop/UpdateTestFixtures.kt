package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.desktop.update.FeedLocation
import win.milmanart.xmusic.desktop.update.ResolvedUpdateFeed
import win.milmanart.xmusic.desktop.update.UpdateManifest
import win.milmanart.xmusic.desktop.update.UpdatePaths
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.zip.CRC32
import java.util.zip.Deflater

internal class TestSigningKey private constructor(
    val privateKey: PrivateKey,
    val publicKeyHex: String,
) {
    fun sign(raw: ByteArray): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(privateKey)
            update(raw)
            sign()
        }

    companion object {
        fun generate(): TestSigningKey {
            val pair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val encoded = pair.public.encoded
            require(encoded.size >= 32)
            val raw = encoded.copyOfRange(encoded.size - 32, encoded.size)
            return TestSigningKey(pair.private, raw.joinToString("") { "%02x".format(it) })
        }
    }
}

internal data class TestZipEntry(
    val name: String,
    val data: ByteArray = ByteArray(0),
    val externalAttributes: Long = 0L,
    val compress: Boolean = false,
    val declaredUncompressedSize: Long? = null,
    val declaredCompressedSize: Long? = null,
    val flags: Int = 0,
    val method: Int? = null,
)

internal object TestZips {
    fun build(entries: List<TestZipEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        for (entry in entries) {
            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
            val method = entry.method ?: if (entry.compress) 8 else 0
            val storedBytes: ByteArray = if (method == 8) {
                val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
                try {
                    deflater.setInput(entry.data)
                    deflater.finish()
                    val compressed = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    while (!deflater.finished()) {
                        val n = deflater.deflate(buf)
                        if (n > 0) compressed.write(buf, 0, n)
                    }
                    compressed.toByteArray()
                } finally {
                    deflater.end()
                }
            } else {
                entry.data
            }
            val crc = CRC32().apply { update(entry.data) }.value
            val compressedSize = entry.declaredCompressedSize ?: storedBytes.size.toLong()
            val uncompressedSize = entry.declaredUncompressedSize ?: entry.data.size.toLong()
            val flags = entry.flags or 0x0800
            val localOffset = out.size().toLong()

            writeU32(out, 0x04034b50L)
            writeU16(out, 20)
            writeU16(out, flags)
            writeU16(out, method)
            writeU16(out, 0)
            writeU16(out, 0)
            writeU32(out, crc)
            writeU32(out, compressedSize)
            writeU32(out, uncompressedSize)
            writeU16(out, nameBytes.size)
            writeU16(out, 0)
            out.write(nameBytes)
            out.write(storedBytes)

            writeU32(central, 0x02014b50L)
            writeU16(central, 0x031E)
            writeU16(central, 20)
            writeU16(central, flags)
            writeU16(central, method)
            writeU16(central, 0)
            writeU16(central, 0)
            writeU32(central, crc)
            writeU32(central, compressedSize)
            writeU32(central, uncompressedSize)
            writeU16(central, nameBytes.size)
            writeU16(central, 0)
            writeU16(central, 0)
            writeU16(central, 0)
            writeU16(central, 0)
            writeU32(central, entry.externalAttributes)
            writeU32(central, localOffset)
            central.write(nameBytes)
        }
        val centralOffset = out.size().toLong()
        val centralBytes = central.toByteArray()
        out.write(centralBytes)
        writeU32(out, 0x06054b50L)
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, entries.size)
        writeU16(out, entries.size)
        writeU32(out, centralBytes.size.toLong())
        writeU32(out, centralOffset)
        writeU16(out, 0)
        return out.toByteArray()
    }

    fun validUpdateEntries(version: String = "9.9.9", includeRootFiles: Boolean = true): List<TestZipEntry> {
        val result = ArrayList<TestZipEntry>()
        result.add(
            TestZipEntry(
                "app/jvmArgs.txt",
                (
                    "-Dxmusic.xcore.dir=.\n" +
                        "-Dxmusic.smtc.dir=.\n" +
                        "-Dfile.encoding=UTF-8\n" +
                        "-cp\n" +
                        "lib/app.jar\n" +
                        "win.milmanart.xmusic.desktop.MainKt\n"
                    ).toByteArray(Charsets.UTF_8),
            ),
        )
        result.add(TestZipEntry("app/lib/app.jar", "fake-app-jar-$version".toByteArray()))
        result.add(TestZipEntry("app/xcore.dll", "fake-xcore".toByteArray()))
        result.add(TestZipEntry("app/win_smtc.dll", "fake-smtc".toByteArray()))
        if (includeRootFiles) {
            result.add(TestZipEntry("xMusic.exe", "new-launcher-$version".toByteArray()))
            result.add(TestZipEntry("xmusic.ico", "new-icon-$version".toByteArray()))
            result.add(TestZipEntry("Uninstall xMusic.exe", "new-uninstaller-$version".toByteArray()))
        }
        return result
    }

    fun validUpdateZip(version: String = "9.9.9", includeRootFiles: Boolean = true): ByteArray =
        build(validUpdateEntries(version, includeRootFiles))

    fun sha256Hex(bytes: ByteArray): String = UpdatePaths.sha256(bytes)

    fun manifestFor(
        version: String = "9.9.9",
        zipBytes: ByteArray,
        file: String = "xMusic-$version-win-x64.zip",
        notes: String = "Russian notes",
        notesEn: String = "English notes",
    ): UpdateManifest = UpdateManifest(
        version = version,
        file = file,
        size = zipBytes.size.toLong(),
        sha256 = sha256Hex(zipBytes),
        notes = notes,
        notesEn = notesEn,
    )

    fun encodeManifest(manifest: UpdateManifest): ByteArray =
        Json.encodeToString(UpdateManifest.serializer(), manifest).toByteArray(Charsets.UTF_8)

    fun writeSignedFeed(
        feedDir: Path,
        key: TestSigningKey,
        manifest: UpdateManifest,
        zipBytes: ByteArray,
        zipFileName: String = manifest.file,
    ): ByteArray {
        Files.createDirectories(feedDir)
        val raw = encodeManifest(manifest)
        Files.write(feedDir.resolve("latest.json"), raw)
        Files.writeString(feedDir.resolve("latest.json.sig"), key.sign(raw).joinToString("") { "%02x".format(it) } + "\n")
        Files.write(feedDir.resolve(zipFileName), zipBytes)
        return raw
    }

    fun localFeedConfig(feedDir: Path, key: TestSigningKey): ResolvedUpdateFeed =
        ResolvedUpdateFeed(FeedLocation.Local(feedDir), key.publicKeyHex, explicitOverride = true)

    fun httpFeedConfig(url: String, key: TestSigningKey): ResolvedUpdateFeed =
        ResolvedUpdateFeed(FeedLocation.Http(url.trimEnd('/')), key.publicKeyHex, explicitOverride = true)

    fun createInstalledRoot(
        base: Path,
        version: String = "0.5.0-unified",
        previous: String = "",
        pending: Boolean = false,
        tries: Int = 0,
        startedAt: Long = 123L,
        rolledBackFrom: String = "",
        appJvmArgs: String? = null,
    ): Path {
        val root = base.resolve("install-root")
        val appDir = root.resolve("versions").resolve(version).resolve("app")
        Files.createDirectories(appDir.resolve("lib"))
        Files.writeString(
            appDir.resolve("jvmArgs.txt"),
            appJvmArgs ?: "-cp\nlib/app.jar\nwin.milmanart.xmusic.desktop.MainKt\n",
            Charsets.UTF_8,
        )
        Files.writeString(appDir.resolve("lib").resolve("app.jar"), "old-app-jar", Charsets.UTF_8)
        Files.write(root.resolve("xMusic.exe"), "old-launcher".toByteArray())
        Files.write(root.resolve("xmusic.ico"), "old-icon".toByteArray())
        Files.write(root.resolve("Uninstall xMusic.exe"), "old-uninstaller".toByteArray())
        // Wave 5a installation ownership marker and relocatable runtime required by confirmStarted validation.
        Files.writeString(
            root.resolve(DesktopLauncherProtocol.INSTALL_MARKER_NAME),
            DesktopLauncherProtocol.INSTALL_MARKER_CONTENT,
            Charsets.UTF_8,
        )
        val runtimeBin = root.resolve("runtime").resolve("bin")
        Files.createDirectories(runtimeBin)
        Files.write(runtimeBin.resolve("javaw.exe"), "fake-javaw".toByteArray())
        val state = InstalledReleaseState(
            version = version,
            previous = previous,
            pending = pending,
            tries = tries,
            startedAt = startedAt,
            rolledBackFrom = rolledBackFrom,
        )
        Files.writeString(
            root.resolve(DesktopLauncherProtocol.CURRENT_FILE_NAME),
            DesktopLauncherProtocol.serializeCurrentJson(state),
            Charsets.UTF_8,
        )
        return root
    }

    fun readCurrent(root: Path): InstalledReleaseState {
        val raw = Files.readString(root.resolve(DesktopLauncherProtocol.CURRENT_FILE_NAME), Charsets.UTF_8)
        val (parsed, error) = DesktopLauncherProtocol.parseCurrentJson(raw)
        return parsed ?: error("current.json invalid: $error")
    }
}

internal class UpdateMapPrefs(initial: Map<String, String> = emptyMap()) : Prefs {
    private val map = LinkedHashMap(initial)
    override fun get(key: String): String? = synchronized(this) { map[key] }
    override fun put(key: String, value: String?) {
        synchronized(this) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }
}

private fun writeU16(out: ByteArrayOutputStream, value: Int) {
    out.write(value and 0xFF)
    out.write((value ushr 8) and 0xFF)
}

private fun writeU32(out: ByteArrayOutputStream, value: Long) {
    out.write((value and 0xFF).toInt())
    out.write(((value ushr 8) and 0xFF).toInt())
    out.write(((value ushr 16) and 0xFF).toInt())
    out.write(((value ushr 24) and 0xFF).toInt())
}
