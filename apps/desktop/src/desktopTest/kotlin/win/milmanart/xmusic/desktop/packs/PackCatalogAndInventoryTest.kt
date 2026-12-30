package win.milmanart.xmusic.desktop.packs

import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.desktop.FilePrefs
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PackCatalogAndInventoryTest {
    private class CountingSource(private val inner: MapPackContentSource) : PackContentSource {
        var listCalls = 0
        var openCalls = 0
        override fun listEntries(): List<String> {
            listCalls++
            return inner.listEntries()
        }

        override fun open(path: String): InputStream {
            openCalls++
            return inner.open(path)
        }
    }

    private fun catalog(signer: PackTestSigner): VerifiedPackCatalog =
        VerifiedPackCatalog(PackKeyRing(listOf(signer.trustedKey())))

    @Test
    fun noInstallWithoutConsentAndSelectionIsIndependentAndPathFree() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("inv-key")
            val cat = catalog(signer)
            val built = PackTestFixtures.build(
                id = "core",
                version = "1.0.0",
                role = "focus-model",
                sequence = 1,
                dependencies = listOf(PackTestFixtures.DepSpec("dep-a", "1.0.0", "2.0.0")),
                files = linkedMapOf(
                    "model/model.onnx" to "model-bytes".toByteArray(),
                    "LICENSE" to "MIT".toByteArray(),
                ),
                entrypoint = "model/model.onnx",
                sources = listOf("weights" to "Apache-2.0"),
            )
            val release = signer.release(built.json)
            assertIs<PackAdmissionResult.Accepted>(cat.admit(release, 2_000L))

            val root = temp.resolve("packs")
            val selectionFile = temp.resolve("profile/packs/selection.v1.json")
            val selection = PackSelectionStore(selectionFile)
            val prefs = FilePrefs(temp.resolve("profile/prefs.json"))
            prefs.put("training.enabled", "false")
            prefs.put("telemetry.enabled", "false")
            val prefsBefore = prefs.snapshot()
            val installer = PackInstaller(root, cat, selection, nowProvider = { 2_000L })
            val env = PackTestFixtures.env()

            val source = CountingSource(MapPackContentSource(built.files))
            val noConsent = runBlocking {
                installer.install(release, env, consent = false, source = source)
            }
            val offer = assertIs<PackInstallResult.NeedsConsent>(noConsent).offer
            assertEquals("core", offer.packId)
            assertEquals("1.0.0", offer.version)
            assertEquals(built.files.values.sumOf { it.size.toLong() }, offer.expandedBytes)
            assertEquals(2, offer.fileCount)
            assertEquals(listOf("dep-a:1.0.0..<2.0.0"), offer.dependencies)
            assertEquals(0, source.listCalls)
            assertEquals(0, source.openCalls)
            assertFalse(Files.exists(selectionFile), "selection must not be written without consent")
            assertFalse(Files.exists(root.resolve("core")), "no install tree without consent")
            assertEquals(prefsBefore, prefs.snapshot(), "pack selection must not alter telemetry/training prefs")

            // Missing dependency blocks install even with consent.
            val missingDep = runBlocking {
                installer.install(release, env, consent = true, source = source)
            }
            val missing = assertIs<PackInstallResult.Rejected>(missingDep)
            assertEquals(PackFailureCode.MISSING_DEPENDENCY, missing.code)
            assertTrue(Files.exists(root.resolve("core/receipts/1.0.0.json")) == false)
            assertEquals(0, source.openCalls, "source must not open when dependency check fails")

            // Inventory lists available catalog entry and still shows consent needed.
            val inventory = PackInventoryService(cat, installer, selection)
            val before = inventory.inventory(env)
            val coreBefore = before.first { it.id == "core" && it.version == "1.0.0" }
            assertEquals(PackConsentStatus.NEEDS_CONSENT, coreBefore.consent)
            assertEquals(PackHealth.NOT_INSTALLED, coreBefore.health)
            assertEquals(PackRemediation.GRANT_CONSENT, coreBefore.remediation)
            assertFalse(coreBefore.installed)
            assertFalse(coreBefore.enabled)
            assertEquals(2, coreBefore.fileCount)
            assertEquals(built.files.values.sumOf { it.size.toLong() }, coreBefore.expandedBytes)
            assertEquals(listOf("dep-a"), coreBefore.dependencies.map { it.id })
            assertEquals("Apache-2.0", coreBefore.sources.single().license)

            // Install a dependency-less pack to test successful inventory/selection independence.
            val depBuilt = PackTestFixtures.build(
                id = "dep-a",
                version = "1.0.0",
                sequence = 1,
                files = linkedMapOf("dep.onnx" to "dep".toByteArray()),
                entrypoint = "dep.onnx",
            )
            val depRelease = signer.release(depBuilt.json)
            assertIs<PackAdmissionResult.Accepted>(cat.admit(depRelease, 2_000L))
            val depSource = CountingSource(MapPackContentSource(depBuilt.files))
            val installed = runBlocking {
                installer.install(depRelease, env, consent = true, source = depSource)
            }
            val ok = assertIs<PackInstallResult.Installed>(installed)
            assertEquals("dep-a", ok.packId)
            assertTrue(ok.selectionPersisted)
            assertTrue(Files.isRegularFile(selectionFile))
            val choice = assertNotNull(selection.choice("dep-a"))
            assertEquals("1.0.0", choice.selectedVersion)
            assertEquals(PackSelectionStore.DEFAULT_PURPOSE, choice.purpose)
            assertEquals(prefsBefore, prefs.snapshot(), "selection must be persisted separately from feature prefs")

            val after = inventory.inventory(env)
            val depView = after.first { it.id == "dep-a" && it.version == "1.0.0" }
            assertTrue(depView.installed)
            assertTrue(depView.active)
            assertTrue(depView.enabled)
            assertTrue(depView.selected)
            assertEquals(PackHealth.READY, depView.health, "view=$depView")
            assertEquals(PackRemediation.NONE, depView.remediation)
            assertEquals(PackConsentStatus.GRANTED, depView.consent)
            assertEquals("1.0.0", depView.version)
            assertEquals("data", depView.role)
            assertFalse(depView.toString().contains(root.toString()), "inventory view must not expose raw install paths")
            assertFalse(after.toString().contains(root.toString()), "inventory must not expose raw install paths")
            assertFalse(depView.toString().contains(temp.toString()), "inventory view must not contain profile path")
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun compatibilityPlannerSelectsCompatibleSetAndReportsDisabledPacks() {
        val signer = PackTestSigner("plan-key")
        val cat = catalog(signer)
        val coreV1 = PackTestFixtures.build(
            id = "core",
            version = "1.0.0",
            sequence = 1,
            appMin = "1.0.0",
            appMaxExclusive = "3.0.0",
            files = linkedMapOf("core.onnx" to "v1".toByteArray()),
            entrypoint = "core.onnx",
        )
        val coreV2 = PackTestFixtures.build(
            id = "core",
            version = "2.0.0",
            sequence = 2,
            appMin = "2.0.0",
            appMaxExclusive = "4.0.0",
            files = linkedMapOf("core.onnx" to "v2".toByteArray()),
            entrypoint = "core.onnx",
        )
        val extra = PackTestFixtures.build(
            id = "extra",
            version = "1.0.0",
            sequence = 1,
            appMin = "1.0.0",
            appMaxExclusive = "4.0.0",
            dependencies = listOf(PackTestFixtures.DepSpec("core", "1.0.0", "2.0.0")),
            files = linkedMapOf("extra.onnx" to "extra".toByteArray()),
            entrypoint = "extra.onnx",
        )
        val orphan = PackTestFixtures.build(
            id = "orphan",
            version = "1.0.0",
            sequence = 1,
            dependencies = listOf(PackTestFixtures.DepSpec("missing-dep", "1.0.0", "2.0.0")),
            files = linkedMapOf("orphan.onnx" to "orphan".toByteArray()),
            entrypoint = "orphan.onnx",
        )
        for (built in listOf(coreV1, coreV2, extra, orphan)) {
            assertIs<PackAdmissionResult.Accepted>(cat.admit(signer.release(built.json), 2_000L))
        }
        val planner = PackCompatibilityPlanner(cat)

        val app15 = PackTestFixtures.env(appVersion = "1.5.0")
        val plan15 = planner.plan(listOf("core"), app15)
        assertEquals("1.0.0", plan15.enabled["core"]?.version)
        assertTrue(plan15.disabled.isEmpty())

        val app25 = PackTestFixtures.env(appVersion = "2.5.0")
        val plan25 = planner.plan(listOf("core"), app25)
        assertEquals("2.0.0", plan25.enabled["core"]?.version)

        // extra pins core to [1.0.0, 2.0.0), so the compatible set picks core v1 and orders dependency first.
        val extraPlan = planner.plan(listOf("extra"), app25)
        assertEquals("1.0.0", extraPlan.enabled["extra"]?.version)
        assertEquals("1.0.0", extraPlan.enabled["core"]?.version)
        assertEquals(listOf("core", "extra"), extraPlan.installOrder.map { it.id })

        val missingPlan = planner.plan(listOf("orphan"), app25)
        assertFalse(missingPlan.enabled.containsKey("orphan"))
        assertTrue(missingPlan.disabled.any { it.code == PackFailureCode.MISSING_DEPENDENCY })

        val app50 = PackTestFixtures.env(appVersion = "5.0.0")
        val nonePlan = planner.plan(listOf("core"), app50)
        assertTrue(nonePlan.enabled.isEmpty())
        assertTrue(nonePlan.disabled.any { it.code == PackFailureCode.UNSUPPORTED_APP })

        val available = cat.available("core", app25)
        assertEquals(listOf("2.0.0", "1.0.0"), available.map { it.version })
        val compat = cat.compatibility("core", "2.0.0", app15)
        assertFalse(compat.compatible)
        assertTrue(compat.issues.any { it.code == PackFailureCode.UNSUPPORTED_APP })
    }

    @Test
    fun selectionStoreVersioningAndBoundedParsing() {
        val temp = PackTestFixtures.tempDir()
        try {
            val file = temp.resolve("selection.json")
            val store = PackSelectionStore(file)
            assertTrue(store.save(PackChoice("core", "1.0.0", "abc", enabled = true, consentedAtEpochMs = 10L)))
            assertEquals("1.0.0", store.choice("core")?.selectedVersion)
            // Unknown schema version is ignored, not silently accepted.
            Files.writeString(file, """{"schemaVersion":99,"choices":{}}""")
            assertTrue(store.all().isEmpty())
            // Oversized/corrupt file is ignored.
            Files.writeString(file, "{not-json")
            assertTrue(store.all().isEmpty())
            Files.writeString(file, "x".repeat(100_000))
            assertTrue(store.all().isEmpty())
            assertFalse(store.save(PackChoice("BAD ID", "1.0.0")))
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }
}
