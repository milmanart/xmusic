package win.milmanart.xmusic.desktop.discord

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

@Serializable
data class VencordReceipt(
    val schema: Int = 1,
    val pluginDir: String,
    val targetPath: String,
    val files: Map<String, String>,
)

/** Atomic, bounded ownership receipts under <profile>/discord/. */
class DiscordReceipts(private val profileDir: Path) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    val dir: Path = profileDir.resolve("discord")
    val vencordReceiptPath: Path = dir.resolve("vencord-receipt.json")

    fun readVencord(): VencordReceipt? {
        val file = vencordReceiptPath
        return try {
            if (!Files.isRegularFile(file)) return null
            val size = Files.size(file)
            if (size <= 0 || size > 65_536) return null
            json.decodeFromString<VencordReceipt>(Files.readString(file, StandardCharsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }

    fun writeVencord(receipt: VencordReceipt): Boolean = atomicWrite(
        vencordReceiptPath,
        json.encodeToString(receipt).toByteArray(StandardCharsets.UTF_8),
    )

    fun deleteVencord(): Boolean = try {
        Files.deleteIfExists(vencordReceiptPath)
        true
    } catch (_: Throwable) {
        false
    }

    private fun atomicWrite(target: Path, bytes: ByteArray): Boolean {
        var temp: Path? = null
        return try {
            Files.createDirectories(target.parent)
            temp = target.resolveSibling(target.fileName.toString() + ".tmp-" + UUID.randomUUID())
            Files.write(temp, bytes)
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
            temp = null
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (temp != null) runCatching { Files.deleteIfExists(temp!!) }
        }
    }
}
