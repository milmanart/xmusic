package win.milmanart.xmusic.ml

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FileArtifactStoreTest {
    private fun sourceOf(vararg pairs: Pair<String, ByteArray>): ArtifactSource =
        CountingSource(pairs.toMap())

    @Test
    fun durableReceiptAndArchitectureProfileSurviveFreshStoreInstance() = runBlocking {
        val root: Path = Files.createTempDirectory("xmusic-file-store-test-")
        try {
            val modelBytes = byteArrayOf(1, 2, 3, 4)
            val pluginBytes = byteArrayOf(9, 9)
            val plugin = ModelFile(
                "plugin.so", ArtifactRole.RUNTIME_PLUGIN, pluginBytes.size.toLong(), Sha256.hex(pluginBytes),
            )
            val descriptor = testDescriptor(bytes = modelBytes, extraFiles = listOf(plugin))
            val device = testDevice()
            val firstStore = FileArtifactStore(root)
            val first = MlModelRegistry(
                ModelManifest(models = listOf(descriptor)), firstStore, ArtifactVerifier(),
            )
            assertIs<InstallResult.Installed>(
                first.install(
                    descriptor.id, descriptor.version, device, true,
                    sourceOf("model.onnx" to modelBytes, "plugin.so" to pluginBytes),
                )
            )
            assertTrue(Files.isRegularFile(root.resolve("installed/${descriptor.id}/${descriptor.version}/.receipt")))
            assertTrue(Files.isRegularFile(root.resolve("installed/${descriptor.id}/${descriptor.version}/plugin.so")))

            // A new store/registry instance (simulating process restart) reads the persisted receipt.
            val secondStore = FileArtifactStore(root)
            val second = MlModelRegistry(
                ModelManifest(models = listOf(descriptor)), secondStore, ArtifactVerifier(),
            )
            val fresh = assertIs<VerificationResult.Valid>(
                second.verifyInstalled(descriptor.id, descriptor.version),
            )
            assertEquals(2, fresh.fileCount)
            assertIs<VerificationResult.Valid>(second.verifyInstalled(descriptor.id, descriptor.version, device))
            assertIs<ActivationResult.Activated>(second.activate(descriptor.id, descriptor.version, device))

            // Removing a mandatory installed file from disk is detected via the durable receipt.
            Files.delete(root.resolve("installed/${descriptor.id}/${descriptor.version}/plugin.so"))
            val invalid = assertIs<VerificationResult.Invalid>(
                second.verifyInstalled(descriptor.id, descriptor.version),
            )
            assertEquals(ArtifactFailure.MISSING_FILE, invalid.failure)
            assertEquals("plugin.so", invalid.file)

            // Reinstall replaces the directory atomically; abort leaves no staging directory behind.
            assertIs<InstallResult.Installed>(
                second.install(
                    descriptor.id, descriptor.version, device, true,
                    sourceOf("model.onnx" to modelBytes, "plugin.so" to pluginBytes),
                )
            )
            assertIs<VerificationResult.Valid>(second.verifyInstalled(descriptor.id, descriptor.version))
            assertEquals(emptyList(), Files.list(root.resolve("staging")).use { it.toList() })
        } finally {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }
}
