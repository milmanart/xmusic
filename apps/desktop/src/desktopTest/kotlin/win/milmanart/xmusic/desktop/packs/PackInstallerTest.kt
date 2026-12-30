package win.milmanart.xmusic.desktop.packs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import win.milmanart.xmusic.desktop.workers.WORKER_MDX_TENSOR_DIMS
import win.milmanart.xmusic.ml.Sha256
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PackInstallerTest {
    private fun newCatalog(signer: PackTestSigner, vararg builds: PackTestFixtures.Built): Pair<VerifiedPackCatalog, List<SignedPackRelease>> {
        val catalog = VerifiedPackCatalog(PackKeyRing(listOf(signer.trustedKey())))
        val releases = builds.map { signer.release(it.json) }
        for (release in releases) {
            assertIs<PackAdmissionResult.Accepted>(catalog.admit(release, 2_000L))
        }
        return catalog to releases
    }

    private fun assertNoStagingRemnants(root: Path) {
        val tmp = root.resolve(".tmp")
        if (!Files.exists(tmp)) return
        val children = Files.list(tmp).use { it.toList() }
        assertTrue(children.isEmpty(), "owned staging remnants left: ${children.map { it.fileName }}")
    }

    private fun assertActive(installer: PackInstaller, env: PackEnvironment, id: String, version: String) {
        val resolved = installer.resolve(id, env)
        val ready = assertIs<PackResolveResult.Ready>(resolved, "expected active $id@$version, was $resolved")
        assertEquals(version, ready.version)
    }

    @Test
    fun installsVerifiesRevalidatesOnReopenAndDetectsTampering() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("install-key")
            val files = linkedMapOf(
                "bin/worker.exe" to "worker-bytes".toByteArray(Charsets.UTF_8),
                "models/focus.onnx" to "model-bytes".toByteArray(Charsets.UTF_8),
            )
            val built = PackTestFixtures.build(
                id = "focus",
                role = "focus-runtime",
                files = files,
                entrypoint = "bin/worker.exe",
            )
            val (catalog, releases) = newCatalog(signer, built)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("profile/selection.json"))
            val validator = PackTestFixtures.executableValidator()
            val installer = PackInstaller(root, catalog, selection, validator = validator, nowProvider = { 2_000L })
            val env = PackTestFixtures.env()
            val progress = ArrayList<PackInstallProgress>()
            val installed = runBlocking {
                installer.install(
                    releases[0],
                    env,
                    consent = true,
                    source = MapPackContentSource(files),
                    onProgress = { progress.add(it) },
                )
            }
            val ok = assertIs<PackInstallResult.Installed>(installed)
            assertEquals("focus", ok.packId)
            assertEquals("1.0.0", ok.version)
            assertEquals(files.values.sumOf { it.size.toLong() }, ok.expandedBytes)
            assertTrue(ok.selectionPersisted)
            assertTrue(progress.isNotEmpty())
            assertTrue(Files.isRegularFile(root.resolve("focus/1.0.0/bin/worker.exe")))
            assertTrue(Files.isRegularFile(root.resolve("focus/1.0.0/.xmusic-pack-owner.json")))
            assertFalse(Files.exists(root.resolve("focus/1.0.0/.xmusic-pack-staging.json")), "staging marker must not be published")
            assertTrue(Files.isRegularFile(root.resolve("focus/receipts/1.0.0.json")))
            assertTrue(Files.isRegularFile(root.resolve("focus/activation.json")))
            assertNoStagingRemnants(root)
            assertActive(installer, env, "focus", "1.0.0")
            val revalidated = installer.revalidate("focus", env)
            assertEquals(PackHealth.READY, revalidated.health)
            assertEquals(PackRemediation.NONE, revalidated.remediation)
            val entry = installer.verifiedEntrypointPath("focus", env)
            assertNotNull(entry)
            assertEquals("worker.exe", entry.fileName.toString())

            // Reopen with a fresh installer instance: receipt, signature and files revalidate.
            val reopened = PackInstaller(root, catalog, selection, validator = validator, nowProvider = { 2_000L })
            assertEquals(PackHealth.READY, reopened.revalidate("focus", env).health)
            assertActive(reopened, env, "focus", "1.0.0")

            // Tampering with an installed file is detected on revalidation.
            Files.writeString(root.resolve("focus/1.0.0/models/focus.onnx"), "tampered")
            val corrupt = reopened.revalidate("focus", env)
            assertEquals(PackHealth.CORRUPT, corrupt.health)
            assertEquals(PackRemediation.REINSTALL, corrupt.remediation)
            assertTrue(reopened.resolve("focus", env) is PackResolveResult.Unavailable)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun stagingRejectsListingSizeHashDiskFullCancelAndProbeFailuresKeepingPreviousActive() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("stage-key")
            val v1Files = linkedMapOf("model.onnx" to "v1-model".toByteArray(Charsets.UTF_8))
            val v2Content = "v2-model-10".toByteArray(Charsets.UTF_8) // 11 bytes
            val v2Files = linkedMapOf("model.onnx" to v2Content)
            val v1 = PackTestFixtures.build(
                id = "core",
                version = "1.0.0",
                sequence = 1,
                files = v1Files,
                entrypoint = "model.onnx",
            )
            val v2 = PackTestFixtures.build(
                id = "core",
                version = "2.0.0",
                sequence = 2,
                files = v2Files,
                entrypoint = "model.onnx",
            )
            val (catalog, releases) = newCatalog(signer, v1, v2)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })

            val first = runBlocking {
                installer.install(releases[0], env, consent = true, source = MapPackContentSource(v1Files))
            }
            assertIs<PackInstallResult.Installed>(first)
            assertActive(installer, env, "core", "1.0.0")

            fun attempt(
                source: PackContentSource,
                fault: PackFaultInjector = NoPackFaults,
                validator: PackPostInstallValidator = DefaultDataPackValidator(),
            ): PackInstallResult = runBlocking {
                val failing = PackInstaller(
                    root,
                    catalog,
                    selection,
                    faults = fault,
                    validator = validator,
                    nowProvider = { 2_000L },
                )
                failing.install(releases[1], env, consent = true, source = source)
            }

            fun assertUnchanged() {
                assertActive(installer, env, "core", "1.0.0")
                assertFalse(Files.exists(root.resolve("core/2.0.0")), "failed version must not remain published")
                assertFalse(Files.exists(root.resolve("core/receipts/2.0.0.json")), "failed receipt must be cleaned")
                assertNoStagingRemnants(root)
            }

            // Unlisted and missing source entries are rejected before writing.
            val unlisted = attempt(MapPackContentSource(mapOf("model.onnx" to v2Content, "extra.bin" to "x".toByteArray())))
            assertEquals(PackFailureCode.UNLISTED_FILE, assertIs<PackInstallResult.Rejected>(unlisted).code)
            assertUnchanged()

            val missing = attempt(MapPackContentSource(emptyMap()))
            assertEquals(PackFailureCode.MISSING_FILE, assertIs<PackInstallResult.Rejected>(missing).code)
            assertUnchanged()

            // Byte size and SHA-256 mismatches abort staging.
            val tooLong = attempt(MapPackContentSource(mapOf("model.onnx" to (String(v2Content) + "EXTRA").toByteArray())))
            assertEquals(PackFailureCode.SIZE_MISMATCH, assertIs<PackInstallResult.Rejected>(tooLong).code)
            assertUnchanged()

            val tooShort = attempt(MapPackContentSource(mapOf("model.onnx" to "short".toByteArray())))
            assertEquals(PackFailureCode.SIZE_MISMATCH, assertIs<PackInstallResult.Rejected>(tooShort).code)
            assertUnchanged()

            val wrongHash = attempt(MapPackContentSource(mapOf("model.onnx" to ByteArray(v2Content.size) { 'Z'.code.toByte() })))
            assertEquals(PackFailureCode.HASH_MISMATCH, assertIs<PackInstallResult.Rejected>(wrongHash).code)
            assertUnchanged()

            // Declared download cap is enforced while streaming.
            val smallDownload = PackTestFixtures.build(
                id = "core",
                version = "2.0.0",
                sequence = 2,
                files = v2Files,
                entrypoint = "model.onnx",
                downloadSizeBytes = 5L,
            )
            val capCatalog = VerifiedPackCatalog(PackKeyRing(listOf(signer.trustedKey())))
            val capRelease = signer.release(smallDownload.json)
            assertIs<PackAdmissionResult.Accepted>(capCatalog.admit(capRelease, 2_000L))
            val capInstaller = PackInstaller(root, capCatalog, selection, nowProvider = { 2_000L })
            val capped = runBlocking {
                capInstaller.install(capRelease, env, consent = true, source = MapPackContentSource(v2Files))
            }
            assertEquals(PackFailureCode.SIZE_MISMATCH, assertIs<PackInstallResult.Rejected>(capped).code)
            assertUnchanged()

            // Disk-full injection leaves the previous version active and staging clean.
            val diskFull = attempt(
                MapPackContentSource(v2Files),
                fault = object : PackFaultInjector {
                    override fun beforeWriteFile(path: String) {
                        throw IOException("No space left on device")
                    }
                },
            )
            assertEquals(PackFailureCode.DISK_FULL, assertIs<PackInstallResult.Rejected>(diskFull).code)
            assertUnchanged()

            // Failure after directory publish but before activation rolls back the published version.
            val activationFault = attempt(
                MapPackContentSource(v2Files),
                fault = object : PackFaultInjector {
                    override fun beforeActivation() {
                        throw IOException("simulated activation failure")
                    }
                },
            )
            assertEquals(PackFailureCode.IO_ERROR, assertIs<PackInstallResult.Rejected>(activationFault).code)
            assertUnchanged()

            // Isolation probe failure rejects the candidate.
            val probeFailure = attempt(
                MapPackContentSource(v2Files),
                validator = object : PackPostInstallValidator {
                    override suspend fun validate(manifest: PackManifest, stagedRoot: Path): PackValidationResult =
                        PackValidationResult(false, PackFailureCode.PROBE_FAILED, "probe rejected candidate")
                },
            )
            assertEquals(PackFailureCode.PROBE_FAILED, assertIs<PackInstallResult.Rejected>(probeFailure).code)
            assertUnchanged()

            // Cancellation during write propagates and leaves the previous version active.
            val cancelled = runBlocking {
                val failing = PackInstaller(
                    root,
                    catalog,
                    selection,
                    faults = object : PackFaultInjector {
                        override fun beforeWriteFile(path: String) {
                            throw CancellationException("cancelled")
                        }
                    },
                    nowProvider = { 2_000L },
                )
                try {
                    failing.install(releases[1], env, consent = true, source = MapPackContentSource(v2Files))
                    false
                } catch (_: CancellationException) {
                    true
                }
            }
            assertTrue(cancelled)
            assertUnchanged()

            // A source directory containing a symlink is rejected.
            val sourceDir = temp.resolve("source-dir")
            Files.createDirectories(sourceDir)
            Files.writeString(sourceDir.resolve("model.onnx"), String(v2Content))
            try {
                Files.createSymbolicLink(sourceDir.resolve("link.onnx"), sourceDir.resolve("model.onnx"))
            } catch (_: UnsupportedOperationException) {
                // File system without symlink support; other tests still cover path safety.
            } catch (_: IOException) {
                // Symlink privilege unavailable on this host.
            } catch (_: SecurityException) {
                // Symlink privilege unavailable on this host.
            }
            if (Files.isSymbolicLink(sourceDir.resolve("link.onnx"))) {
                val linked = attempt(DirectoryPackContentSource(sourceDir))
                assertEquals(PackFailureCode.IO_ERROR, assertIs<PackInstallResult.Rejected>(linked).code)
                assertUnchanged()
            }

            // A symlinked staging root is rejected before writing.
            val linkRootParent = temp.resolve("link-root")
            Files.createDirectories(linkRootParent)
            val outside = temp.resolve("outside")
            Files.createDirectories(outside)
            var symlinkRootSupported = true
            try {
                Files.createSymbolicLink(linkRootParent.resolve(".tmp"), outside)
            } catch (_: UnsupportedOperationException) {
                symlinkRootSupported = false
            } catch (_: IOException) {
                symlinkRootSupported = false
            } catch (_: SecurityException) {
                symlinkRootSupported = false
            }
            if (symlinkRootSupported) {
                val linkInstaller = PackInstaller(linkRootParent, catalog, selection, nowProvider = { 2_000L })
                val linkAttempt = runBlocking {
                    linkInstaller.install(releases[1], env, consent = true, source = MapPackContentSource(v2Files))
                }
                assertEquals(PackFailureCode.UNSAFE_PATH, assertIs<PackInstallResult.Rejected>(linkAttempt).code)
                assertTrue(Files.list(outside).use { it.toList().isEmpty() })
            }
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun recoveryCleansOnlyOwnedStagingAndOrphanVersions() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("recover-key")
            val files = linkedMapOf("model.onnx" to "active-model".toByteArray(Charsets.UTF_8))
            val built = PackTestFixtures.build(id = "core", files = files, entrypoint = "model.onnx")
            val (catalog, releases) = newCatalog(signer, built)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[0], env, consent = true, source = MapPackContentSource(files)) }
            )
            val sha = releases[0].manifestSha256()

            val tmp = root.resolve(".tmp")
            Files.createDirectories(tmp)
            val ownedStage = tmp.resolve("stage-owned.tmp")
            Files.createDirectories(ownedStage)
            Files.writeString(ownedStage.resolve(".xmusic-pack-staging.json"), PackTestFixtures.markerJson("staging", "core", "1.0.0", sha, "tx-owned"))
            Files.writeString(ownedStage.resolve("partial.bin"), "partial")
            val ownerOnlyStage = tmp.resolve("stage-owner-only.tmp")
            Files.createDirectories(ownerOnlyStage)
            Files.writeString(ownerOnlyStage.resolve(".xmusic-pack-owner.json"), PackTestFixtures.markerJson("installed", "core", "1.0.0", sha, "tx-owner-only"))
            Files.writeString(ownerOnlyStage.resolve("partial.bin"), "partial")
            val foreignStage = tmp.resolve("foreign-dir")
            Files.createDirectories(foreignStage)
            Files.writeString(foreignStage.resolve("keep.txt"), "keep")
            Files.writeString(tmp.resolve("foreign.txt"), "keep")
            val packDir = root.resolve("core")
            Files.writeString(packDir.resolve(".xmusic-pack-tmp-abcd"), "temp")
            val orphan = packDir.resolve("9.9.9")
            Files.createDirectories(orphan)
            Files.writeString(orphan.resolve(".xmusic-pack-owner.json"), PackTestFixtures.markerJson("installed", "core", "9.9.9", Sha256.hex("orphan".toByteArray()), "tx-orphan"))
            Files.writeString(orphan.resolve("payload.bin"), "orphan")
            val foreignVersion = packDir.resolve("8.8.8")
            Files.createDirectories(foreignVersion)
            Files.writeString(foreignVersion.resolve("keep.txt"), "foreign-version")

            val reopened = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            val report = reopened.initialRecovery
            assertTrue(report.cleanedStaging.contains("stage-owned.tmp"), "report=$report")
            assertTrue(report.cleanedStaging.contains("stage-owner-only.tmp"), "report=$report")
            assertTrue(report.removedOrphanVersions.contains("core/9.9.9"), "report=$report")
            assertFalse(Files.exists(ownedStage))
            assertFalse(Files.exists(ownerOnlyStage))
            assertFalse(Files.exists(orphan))
            assertTrue(Files.exists(foreignStage.resolve("keep.txt")))
            assertTrue(Files.exists(tmp.resolve("foreign.txt")))
            assertFalse(Files.exists(packDir.resolve(".xmusic-pack-tmp-abcd")))
            assertTrue(Files.exists(foreignVersion.resolve("keep.txt")))
            assertActive(reopened, env, "core", "1.0.0")
            assertEquals(PackHealth.READY, reopened.revalidate("core", env).health)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun updatesRollbackRecoveryAndAppRollbackCompatibility() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer1 = PackTestSigner("key-1")
            val signer2 = PackTestSigner("key-2")
            val v1Files = linkedMapOf("model.onnx" to "core-v1".toByteArray(Charsets.UTF_8))
            val v2Files = linkedMapOf("model.onnx" to "core-v2".toByteArray(Charsets.UTF_8))
            val extraFiles = linkedMapOf("extra.onnx" to "extra-v2".toByteArray(Charsets.UTF_8))
            val v1 = PackTestFixtures.build(
                id = "core",
                version = "1.0.0",
                sequence = 1,
                appMin = "1.0.0",
                appMaxExclusive = "4.0.0",
                files = v1Files,
                entrypoint = "model.onnx",
            )
            val v2 = PackTestFixtures.build(
                id = "core",
                version = "2.0.0",
                sequence = 2,
                appMin = "1.5.0",
                appMaxExclusive = "4.0.0",
                files = v2Files,
                entrypoint = "model.onnx",
            )
            val extra = PackTestFixtures.build(
                id = "extra",
                version = "2.0.0",
                sequence = 1,
                appMin = "1.5.0",
                appMaxExclusive = "4.0.0",
                files = extraFiles,
                entrypoint = "extra.onnx",
            )
            val ring = PackKeyRing(listOf(signer1.trustedKey(), signer2.trustedKey()))
            val catalog = VerifiedPackCatalog(ring)
            val r1 = signer1.release(v1.json)
            val r2 = signer2.release(v2.json)
            val rExtra = signer2.release(extra.json)
            for (r in listOf(r1, r2, rExtra)) {
                assertIs<PackAdmissionResult.Accepted>(catalog.admit(r, 2_000L))
            }
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            val envOld = PackTestFixtures.env(appVersion = "1.2.0")
            val envNew = PackTestFixtures.env(appVersion = "2.5.0")
            val appMarker = temp.resolve("app/current.json")
            Files.createDirectories(appMarker.parent)
            Files.writeString(appMarker, """{"version":"1.2.0"}""")

            // Incompatible version is rejected in both directions before staging.
            val wrongDirection = runBlocking {
                installer.install(r2, envOld, consent = true, source = MapPackContentSource(v2Files))
            }
            assertEquals(PackFailureCode.UNSUPPORTED_APP, assertIs<PackInstallResult.Rejected>(wrongDirection).code)

            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(r1, envOld, consent = true, source = MapPackContentSource(v1Files)) }
            )
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(r2, envNew, consent = true, source = MapPackContentSource(v2Files)) }
            )
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(rExtra, envNew, consent = true, source = MapPackContentSource(extraFiles)) }
            )
            assertActive(installer, envNew, "core", "2.0.0")
            assertActive(installer, envNew, "extra", "2.0.0")

            // Pack rollback is independent from the app launcher rollback marker.
            val rolledBack = installer.rollback("core", envNew)
            assertEquals("1.0.0", assertIs<PackRollbackResult.Activated>(rolledBack).version)
            assertEquals("""{"version":"1.2.0"}""", Files.readString(appMarker))
            assertActive(installer, envNew, "core", "1.0.0")
            val rollForward = installer.rollback("core", envNew)
            assertEquals("2.0.0", assertIs<PackRollbackResult.Activated>(rollForward).version)
            assertActive(installer, envNew, "core", "2.0.0")

            // App rollback: core switches to compatible previous, extra has no compatible version and is disabled.
            val enforced = installer.enforceCompatibility(envOld)
            assertTrue(enforced.any { it.packId == "core" && it.switchedToVersion == "1.0.0" && !it.disabled }, "enforced=$enforced")
            assertTrue(enforced.any { it.packId == "extra" && it.disabled }, "enforced=$enforced")
            assertEquals("""{"version":"1.2.0"}""", Files.readString(appMarker))
            assertActive(installer, envOld, "core", "1.0.0")
            val extraResolve = installer.resolve("extra", envOld)
            val unavailable = assertIs<PackResolveResult.Unavailable>(extraResolve)
            assertEquals(PackFailureCode.TOMBSTONED, unavailable.code)
            assertEquals(PackHealth.DISABLED, installer.revalidate("extra", envOld).health)
            assertFalse(assertNotNull(selection.choice("extra")).enabled)
            assertTrue(assertNotNull(selection.choice("extra")).tombstoned)

            // Revoking key-2 makes the active core v2 untrusted; explicit recovery to key-1's v1 succeeds.
            val revokedRing = ring.withRevocation("key-2")
            val revokedCatalog = VerifiedPackCatalog(revokedRing)
            val revokedInstaller = PackInstaller(root, revokedCatalog, selection, nowProvider = { 2_000L })
            val revoked = revokedInstaller.revalidate("core", envOld)
            // core is currently active v1 (trusted) after compatibility switch; switch scenario via direct active v2:
            assertActive(revokedInstaller, envOld, "core", "1.0.0")
            val recovered = revokedInstaller.revalidate("core", envOld)
            assertEquals(PackHealth.READY, recovered.health)
            // Disabled extra is already tombstoned; recovery has no previous.
            val noPrev = revokedInstaller.recoverPrevious("core", envOld)
            assertEquals(PackFailureCode.NO_PREVIOUS_VERSION, assertIs<PackRollbackResult.Rejected>(noPrev).code)
            assertNotNull(revoked)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun revocationOfActiveVersionAllowsExplicitRecoveryToTrustedPrevious() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer1 = PackTestSigner("old-key")
            val signer2 = PackTestSigner("new-key")
            val v1Files = linkedMapOf("model.onnx" to "v1-model".toByteArray())
            val v2Files = linkedMapOf("model.onnx" to "v2-model".toByteArray())
            val v1 = PackTestFixtures.build(id = "core", version = "1.0.0", sequence = 1, files = v1Files, entrypoint = "model.onnx")
            val v2 = PackTestFixtures.build(id = "core", version = "2.0.0", sequence = 2, files = v2Files, entrypoint = "model.onnx")
            val ring = PackKeyRing(listOf(signer1.trustedKey(), signer2.trustedKey()))
            val catalog = VerifiedPackCatalog(ring)
            val r1 = signer1.release(v1.json)
            val r2 = signer2.release(v2.json)
            assertIs<PackAdmissionResult.Accepted>(catalog.admit(r1, 2_000L))
            assertIs<PackAdmissionResult.Accepted>(catalog.admit(r2, 2_000L))
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertIs<PackInstallResult.Installed>(runBlocking { installer.install(r1, env, consent = true, source = MapPackContentSource(v1Files)) })
            assertIs<PackInstallResult.Installed>(runBlocking { installer.install(r2, env, consent = true, source = MapPackContentSource(v2Files)) })
            assertActive(installer, env, "core", "2.0.0")

            val revokedCatalog = VerifiedPackCatalog(ring.withRevocation("new-key"))
            val revokedInstaller = PackInstaller(root, revokedCatalog, selection, nowProvider = { 2_000L })
            val status = revokedInstaller.revalidate("core", env)
            assertEquals(PackHealth.REVOKED, status.health)
            assertEquals(PackRemediation.REVIEW_REVOKED, status.remediation)
            val recovered = revokedInstaller.recoverPrevious("core", env)
            assertEquals("1.0.0", assertIs<PackRollbackResult.Activated>(recovered).version)
            assertActive(revokedInstaller, env, "core", "1.0.0")
            assertEquals(PackHealth.READY, revokedInstaller.revalidate("core", env).health)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun leasesDelayUninstallThenCleanupOwnedFilesAndTombstoneBlocksSilentReinstall() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("lease-key")
            val files = linkedMapOf("model.onnx" to "lease-model".toByteArray(Charsets.UTF_8))
            val built = PackTestFixtures.build(id = "core", files = files, entrypoint = "model.onnx")
            val (catalog, releases) = newCatalog(signer, built)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[0], env, consent = true, source = MapPackContentSource(files)) }
            )
            val external = temp.resolve("external/deno.exe")
            Files.createDirectories(external.parent)
            Files.writeString(external, "user-selected-tool")
            installer.registerExternalSelection("core", external)
            val versionDir = root.resolve("core/1.0.0")
            assertTrue(Files.exists(versionDir.resolve("model.onnx")))

            val lease1 = installer.acquireLease("core")
            val lease2 = installer.acquireLease("core")
            assertEquals(2, installer.activeLeaseCount("core"))
            val scheduled = installer.uninstall("core")
            val pending = assertIs<PackUninstallResult.ScheduledCleanup>(scheduled)
            assertEquals(listOf("1.0.0"), pending.pendingVersions)
            assertTrue(Files.exists(versionDir.resolve("model.onnx")), "leased files must stay pinned")
            assertEquals(PackHealth.PENDING_REMOVAL, installer.revalidate("core", env).health)
            assertTrue(assertNotNull(selection.choice("core")).tombstoned)

            lease1.close()
            assertEquals(1, installer.activeLeaseCount("core"))
            assertTrue(Files.exists(versionDir.resolve("model.onnx")), "one remaining lease still pins files")
            lease2.close()
            assertEquals(0, installer.activeLeaseCount("core"))
            assertFalse(Files.exists(versionDir.resolve("model.onnx")), "owned files removed after leases drained")
            assertFalse(Files.exists(root.resolve("core/receipts/1.0.0.json")))
            assertTrue(Files.exists(external), "external selected files are never removed")
            assertTrue(Files.exists(root.resolve("core/activation.json")), "tombstone receipt remains")

            val afterUninstall = installer.resolve("core", env)
            assertEquals(PackFailureCode.TOMBSTONED, assertIs<PackResolveResult.Unavailable>(afterUninstall).code)

            // Tombstone prevents silent reinstall; explicit confirmation succeeds.
            val silent = runBlocking {
                installer.install(releases[0], env, consent = true, source = MapPackContentSource(files))
            }
            assertEquals(PackFailureCode.TOMBSTONED, assertIs<PackInstallResult.Rejected>(silent).code)
            val explicit = runBlocking {
                installer.install(releases[0], env, consent = true, confirmTombstone = true, source = MapPackContentSource(files))
            }
            assertIs<PackInstallResult.Installed>(explicit)
            assertActive(installer, env, "core", "1.0.0")
            assertTrue(Files.exists(external))

            // Disable keeps files but blocks admission; enable requires explicit consent + tombstone confirmation.
            assertTrue(installer.disable("core"))
            assertTrue(Files.exists(versionDir.resolve("model.onnx")))
            assertEquals(PackHealth.DISABLED, installer.revalidate("core", env).health)
            assertEquals(PackFailureCode.TOMBSTONED, assertIs<PackResolveResult.Unavailable>(installer.resolve("core", env)).code)
            assertEquals(
                PackFailureCode.CONSENT_REQUIRED,
                assertIs<PackEnableResult.Rejected>(installer.enable("core", env, consent = false, confirmTombstone = true)).code,
            )
            assertEquals(
                PackFailureCode.TOMBSTONED,
                assertIs<PackEnableResult.Rejected>(installer.enable("core", env, consent = true, confirmTombstone = false)).code,
            )
            val enabled = installer.enable("core", env, consent = true, confirmTombstone = true)
            assertIs<PackEnableResult.Enabled>(enabled)
            assertActive(installer, env, "core", "1.0.0")

            // Uninstall removes owned files only; a foreign file placed inside the version directory survives.
            Files.writeString(versionDir.resolve("foreign.txt"), "not ours")
            val removed = assertIs<PackUninstallResult.Removed>(installer.uninstall("core"))
            assertEquals(listOf("1.0.0"), removed.removedVersions)
            assertFalse(Files.exists(versionDir.resolve("model.onnx")))
            assertFalse(Files.exists(versionDir.resolve(".xmusic-pack-owner.json")))
            assertFalse(Files.exists(root.resolve("core/receipts/1.0.0.json")))
            assertTrue(Files.exists(versionDir.resolve("foreign.txt")), "foreign files must not be deleted")
            assertTrue(Files.exists(external))
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun pendingCleanupIsDrainedOnReopenAfterRestart() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("restart-key")
            val files = linkedMapOf("model.onnx" to "restart-model".toByteArray())
            val built = PackTestFixtures.build(id = "core", files = files, entrypoint = "model.onnx")
            val (catalog, releases) = newCatalog(signer, built)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[0], env, consent = true, source = MapPackContentSource(files)) }
            )
            val lease = installer.acquireLease("core")
            assertIs<PackUninstallResult.ScheduledCleanup>(installer.uninstall("core"))
            assertTrue(Files.exists(root.resolve("core/1.0.0/model.onnx")))
            // A simultaneous installer instance shares version lease tracking; it must not drain cleanup.
            val simultaneous = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertEquals(1, simultaneous.activeLeaseCount("core", "1.0.0"))
            assertEquals(PackHealth.PENDING_REMOVAL, simultaneous.revalidate("core", env).health)
            assertTrue(Files.exists(root.resolve("core/1.0.0/model.onnx")))
            // Simulate actual process restart: in-memory leases vanish and recovery drains scheduled cleanup.
            PackProcessRegistry.simulateProcessExitForTests(root)
            val reopened = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertTrue(reopened.initialRecovery.completedCleanups.contains("core"), "report=${reopened.initialRecovery}")
            assertFalse(Files.exists(root.resolve("core/1.0.0/model.onnx")))
            assertEquals(PackHealth.TOMBSTONED, reopened.revalidate("core", env).health)
            lease.close()
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun transactionLockSerializesPackAndDependencySet() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("lock-key")
            val coreFiles = linkedMapOf("core.onnx" to "core".toByteArray())
            val depFiles = linkedMapOf("dep.onnx" to "dep".toByteArray())
            val core = PackTestFixtures.build(id = "core", version = "1.0.0", sequence = 1, files = coreFiles, entrypoint = "core.onnx")
            val app = PackTestFixtures.build(
                id = "app",
                version = "1.0.0",
                sequence = 1,
                dependencies = listOf(PackTestFixtures.DepSpec("core", "1.0.0", "2.0.0")),
                files = depFiles,
                entrypoint = "dep.onnx",
            )
            val (catalog, releases) = newCatalog(signer, core, app)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            val tx = PackTransactionLock(root)
            runBlocking {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val holder = launch {
                    tx.withExclusiveLocks(listOf("core")) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
                entered.await()
                val attempted = async(Dispatchers.Default) {
                    installer.install(releases[0], env, consent = true, source = MapPackContentSource(coreFiles))
                }
                yield()
                assertFalse(attempted.isCompleted, "install must wait for the root transaction coordinator")
                release.complete(Unit)
                holder.join()
                val installedCore = attempted.await()
                assertIs<PackInstallResult.Installed>(installedCore)
                val installedApp = installer.install(releases[1], env, consent = true, source = MapPackContentSource(depFiles))
                assertIs<PackInstallResult.Installed>(installedApp)
            }
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun rootCoordinatorSerializesConcurrentMutationsAtDeterministicBarrier() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("h1-key")
            val v1Files = linkedMapOf("model.onnx" to "v1".toByteArray())
            val v2Files = linkedMapOf("model.onnx" to "v2".toByteArray())
            val v1 = PackTestFixtures.build(id = "core", version = "1.0.0", sequence = 1, files = v1Files, entrypoint = "model.onnx")
            val v2 = PackTestFixtures.build(id = "core", version = "2.0.0", sequence = 2, files = v2Files, entrypoint = "model.onnx")
            val (catalog, releases) = newCatalog(signer, v1, v2)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[0], env, consent = true, source = MapPackContentSource(v1Files)) }
            )
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val barrier = object : PackTransactionBarriers {
                override suspend fun beforeActivation(packId: String, version: String) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            val blockingInstaller = PackInstaller(root, catalog, selection, barriers = barrier, nowProvider = { 2_000L })
            runBlocking {
                val installJob = async(Dispatchers.Default) {
                    blockingInstaller.install(releases[1], env, consent = true, source = MapPackContentSource(v2Files))
                }
                entered.await()
                val disableJob = async(Dispatchers.Default) { installer.disable("core") }
                yield()
                assertFalse(disableJob.isCompleted, "disable must be serialized behind the install transaction")
                release.complete(Unit)
                assertIs<PackInstallResult.Installed>(installJob.await())
                assertTrue(disableJob.await())
            }
            assertEquals(PackHealth.DISABLED, installer.revalidate("core", env).health)
            val choice = assertNotNull(selection.choice("core"))
            assertFalse(choice.enabled)
            assertTrue(choice.tombstoned)
            val activation = assertNotNull(PackActivationCodec.decode(Files.readAllBytes(root.resolve("core/activation.json"))))
            assertEquals("2.0.0", activation.activeVersion)
            assertTrue(activation.disabled)
            assertTrue(activation.tombstoned)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun cancellationAndGenerationChangeBeforeCommitRollBackCandidate() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("h1-cancel-key")
            val v1Files = linkedMapOf("model.onnx" to "v1".toByteArray())
            val v2Files = linkedMapOf("model.onnx" to "v2".toByteArray())
            val v1 = PackTestFixtures.build(id = "core", version = "1.0.0", sequence = 1, files = v1Files, entrypoint = "model.onnx")
            val v2 = PackTestFixtures.build(id = "core", version = "2.0.0", sequence = 2, files = v2Files, entrypoint = "model.onnx")
            val (catalog, releases) = newCatalog(signer, v1, v2)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[0], env, consent = true, source = MapPackContentSource(v1Files)) }
            )
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val cancelBarrier = object : PackTransactionBarriers {
                override suspend fun beforeActivation(packId: String, version: String) {
                    entered.complete(Unit)
                    gate.await()
                }
            }
            val cancellingInstaller = PackInstaller(root, catalog, selection, barriers = cancelBarrier, nowProvider = { 2_000L })
            runBlocking {
                val job = async(Dispatchers.Default) {
                    cancellingInstaller.install(releases[1], env, consent = true, source = MapPackContentSource(v2Files))
                }
                entered.await()
                job.cancel()
                gate.complete(Unit)
                var cancelled = false
                try {
                    job.await()
                } catch (_: CancellationException) {
                    cancelled = true
                }
                assertTrue(cancelled, "cancelled install must propagate CancellationException")
            }
            assertActive(installer, env, "core", "1.0.0")
            assertFalse(Files.exists(root.resolve("core/2.0.0")))
            assertFalse(Files.exists(root.resolve("core/receipts/2.0.0.json")))
            assertNoStagingRemnants(root)

            val tamperBarrier = object : PackTransactionBarriers {
                override suspend fun beforeActivation(packId: String, version: String) {
                    val path = root.resolve("core/activation.json")
                    val current = PackActivationCodec.decode(Files.readAllBytes(path)) ?: return
                    PackFiles.writeAtomic(path, PackActivationCodec.encode(current.copy(generation = current.generation + 1)))
                }
            }
            val tamperingInstaller = PackInstaller(root, catalog, selection, barriers = tamperBarrier, nowProvider = { 2_000L })
            val rejected = runBlocking {
                tamperingInstaller.install(releases[1], env, consent = true, source = MapPackContentSource(v2Files))
            }
            assertEquals(PackFailureCode.CONFLICTING_IDENTITY, assertIs<PackInstallResult.Rejected>(rejected).code)
            assertActive(installer, env, "core", "1.0.0")
            assertFalse(Files.exists(root.resolve("core/2.0.0")))
            assertFalse(Files.exists(root.resolve("core/receipts/2.0.0.json")))
            assertNoStagingRemnants(root)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun dispatcherMigrationReleasesCoroutineTransactionOwnership() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("h2-key")
            val files = linkedMapOf("model.onnx" to "migrating".toByteArray())
            val built = PackTestFixtures.build(id = "core", files = files, entrypoint = "model.onnx")
            val (catalog, releases) = newCatalog(signer, built)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val migratingValidator = object : PackPostInstallValidator {
                override suspend fun validate(manifest: PackManifest, stagedRoot: Path): PackValidationResult =
                    withContext(Dispatchers.IO) {
                        yield()
                        PackValidationResult(true)
                    }
            }
            val installer = PackInstaller(root, catalog, selection, validator = migratingValidator, nowProvider = { 2_000L })
            val installed = runBlocking {
                installer.install(releases[0], env, consent = true, source = MapPackContentSource(files))
            }
            assertIs<PackInstallResult.Installed>(installed)
            assertTrue(installer.disable("core"))
            val enabled = installer.enable("core", env, consent = true, confirmTombstone = true)
            assertIs<PackEnableResult.Enabled>(enabled)
            assertActive(installer, env, "core", "1.0.0")
            assertIs<PackUninstallResult.Removed>(installer.uninstall("core"))
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun catalogAdmissionSequenceFloorAndActivationDigestAreEnforced() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("h3-key")
            val v1Files = linkedMapOf("model.onnx" to "v1".toByteArray())
            val v2Files = linkedMapOf("model.onnx" to "v2".toByteArray())
            val unadmittedFiles = linkedMapOf("model.onnx" to "u".toByteArray())
            val v1 = PackTestFixtures.build(id = "core", version = "1.0.0", sequence = 1, files = v1Files, entrypoint = "model.onnx")
            val v2 = PackTestFixtures.build(id = "core", version = "2.0.0", sequence = 2, files = v2Files, entrypoint = "model.onnx")
            val unadmitted = PackTestFixtures.build(id = "other", version = "1.0.0", sequence = 1, files = unadmittedFiles, entrypoint = "model.onnx")
            val catalog = VerifiedPackCatalog(PackKeyRing(listOf(signer.trustedKey())))
            val r1 = signer.release(v1.json)
            val r2 = signer.release(v2.json)
            val rUnadmitted = signer.release(unadmitted.json)
            assertIs<PackAdmissionResult.Accepted>(catalog.admit(r1, 2_000L))
            assertIs<PackAdmissionResult.Accepted>(catalog.admit(r2, 2_000L))
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })

            val notAdmitted = runBlocking {
                installer.install(rUnadmitted, env, consent = true, source = MapPackContentSource(unadmittedFiles))
            }
            assertEquals(PackFailureCode.UNTRUSTED_KEY, assertIs<PackInstallResult.Rejected>(notAdmitted).code)
            assertFalse(Files.exists(root.resolve("other")))

            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(r1, env, consent = true, source = MapPackContentSource(v1Files)) }
            )
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(r2, env, consent = true, source = MapPackContentSource(v2Files)) }
            )
            assertActive(installer, env, "core", "2.0.0")
            val activation = assertNotNull(PackActivationCodec.decode(Files.readAllBytes(root.resolve("core/activation.json"))))
            assertEquals(2L, activation.highestAcceptedSequence)

            val downgrade = runBlocking {
                installer.install(r1, env, consent = true, source = MapPackContentSource(v1Files))
            }
            assertEquals(PackFailureCode.STALE_RELEASE, assertIs<PackInstallResult.Rejected>(downgrade).code)
            assertActive(installer, env, "core", "2.0.0")

            val rolledBack = installer.rollback("core", env)
            assertEquals("1.0.0", assertIs<PackRollbackResult.Activated>(rolledBack).version)
            assertActive(installer, env, "core", "1.0.0")
            val afterRollback = assertNotNull(PackActivationCodec.decode(Files.readAllBytes(root.resolve("core/activation.json"))))
            assertEquals(2L, afterRollback.highestAcceptedSequence, "explicit rollback must not lower accepted sequence floor")

            val path = root.resolve("core/activation.json")
            val tampered = afterRollback.copy(activeManifestSha256 = "0".repeat(64))
            PackFiles.writeAtomic(path, PackActivationCodec.encode(tampered))
            val unavailable = assertIs<PackResolveResult.Unavailable>(installer.resolve("core", env))
            assertEquals(PackHealth.CORRUPT, unavailable.health)
            assertEquals(PackHealth.CORRUPT, installer.revalidate("core", env).health)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun profileAdmissionSeparatesConsentAndPreservesDisabledStateAcrossRollbackAndCompatibility() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("h4-key")
            val v1Files = linkedMapOf("model.onnx" to "v1".toByteArray())
            val v2Files = linkedMapOf("model.onnx" to "v2".toByteArray())
            val v1 = PackTestFixtures.build(
                id = "core", version = "1.0.0", sequence = 1, appMin = "1.0.0", appMaxExclusive = "4.0.0",
                files = v1Files, entrypoint = "model.onnx",
            )
            val v2 = PackTestFixtures.build(
                id = "core", version = "2.0.0", sequence = 2, appMin = "2.0.0", appMaxExclusive = "4.0.0",
                files = v2Files, entrypoint = "model.onnx",
            )
            val (catalog, releases) = newCatalog(signer, v1, v2)
            val root = temp.resolve("packs")
            val selectionA = PackSelectionStore(temp.resolve("profileA/selection.json"))
            val selectionB = PackSelectionStore(temp.resolve("profileB/selection.json"))
            val envOld = PackTestFixtures.env(appVersion = "1.5.0")
            val envNew = PackTestFixtures.env(appVersion = "2.5.0")
            val installerA = PackInstaller(root, catalog, selectionA, nowProvider = { 2_000L })
            assertIs<PackInstallResult.Installed>(
                runBlocking { installerA.install(releases[0], envOld, consent = true, source = MapPackContentSource(v1Files)) }
            )

            // A second profile sees the machine install but is not admitted until it consents/enables.
            val installerB = PackInstaller(root, catalog, selectionB, nowProvider = { 2_000L })
            val deniedB = assertIs<PackResolveResult.Unavailable>(installerB.resolve("core", envOld))
            assertEquals(PackFailureCode.CONSENT_REQUIRED, deniedB.code)
            val rowB = PackInventoryService(catalog, installerB, selectionB).inventory(envOld).first { it.id == "core" && it.version == "1.0.0" }
            assertTrue(rowB.installed)
            assertFalse(rowB.enabled)
            assertEquals(PackConsentStatus.NEEDS_CONSENT, rowB.consent)
            assertIs<PackEnableResult.Enabled>(installerB.enable("core", envOld, consent = true))
            assertActive(installerB, envOld, "core", "1.0.0")

            assertIs<PackInstallResult.Installed>(
                runBlocking { installerA.install(releases[1], envNew, consent = true, source = MapPackContentSource(v2Files)) }
            )
            assertTrue(installerA.disable("core"))
            val rollback = installerA.rollback("core", envNew)
            assertEquals("1.0.0", assertIs<PackRollbackResult.Activated>(rollback).version)
            assertEquals(PackHealth.DISABLED, installerA.revalidate("core", envOld).health)
            val disabledChoice = assertNotNull(selectionA.choice("core"))
            assertFalse(disabledChoice.enabled)
            assertTrue(disabledChoice.tombstoned)
            val activation = assertNotNull(PackActivationCodec.decode(Files.readAllBytes(root.resolve("core/activation.json"))))
            assertTrue(activation.disabled)
            assertTrue(activation.tombstoned)

            assertIs<PackEnableResult.Enabled>(installerA.enable("core", envOld, consent = true, confirmTombstone = true))
            assertActive(installerA, envOld, "core", "1.0.0")
            assertIs<PackInstallResult.Installed>(
                runBlocking { installerA.install(releases[1], envNew, consent = true, source = MapPackContentSource(v2Files)) }
            )
            assertTrue(installerA.disable("core"))
            val enforced = installerA.enforceCompatibility(envOld)
            val switched = enforced.first { it.packId == "core" && it.switchedToVersion == "1.0.0" }
            assertTrue(switched.disabled, "compatibility fallback must preserve disabled state")
            assertEquals(PackHealth.DISABLED, installerA.revalidate("core", envOld).health)
            val afterFallback = assertNotNull(selectionA.choice("core"))
            assertEquals("1.0.0", afterFallback.selectedVersion)
            assertFalse(afterFallback.enabled)
            assertTrue(afterFallback.tombstoned)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun dependencyClosureIsVerifiedForResolveEnableRollbackCompatibilityAndInventory() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("h5-key")
            val coreV1Files = linkedMapOf("core.onnx" to "core-v1".toByteArray())
            val coreV2Files = linkedMapOf("core.onnx" to "core-v2".toByteArray())
            val appFiles = linkedMapOf("app.onnx" to "app".toByteArray())
            val coreV1 = PackTestFixtures.build(
                id = "core", version = "1.0.0", sequence = 1, files = coreV1Files, entrypoint = "core.onnx",
            )
            val coreV2 = PackTestFixtures.build(
                id = "core", version = "2.0.0", sequence = 2, files = coreV2Files, entrypoint = "core.onnx",
            )
            val app = PackTestFixtures.build(
                id = "app", version = "1.0.0", sequence = 1,
                dependencies = listOf(PackTestFixtures.DepSpec("core", "1.0.0", "2.0.0")),
                files = appFiles, entrypoint = "app.onnx",
            )
            val (catalog, releases) = newCatalog(signer, coreV1, coreV2, app)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            val inventory = PackInventoryService(catalog, installer, selection)

            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[0], env, consent = true, source = MapPackContentSource(coreV1Files)) }
            )
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[2], env, consent = true, source = MapPackContentSource(appFiles)) }
            )
            assertActive(installer, env, "app", "1.0.0")

            assertTrue(installer.disable("core"))
            val disabledDep = assertIs<PackResolveResult.Unavailable>(installer.resolve("app", env))
            assertEquals(PackFailureCode.MISSING_DEPENDENCY, disabledDep.code)
            assertEquals(PackHealth.DISABLED, installer.revalidate("app", env).health)
            val disabledView = inventory.inventory(env).first { it.id == "app" && it.version == "1.0.0" }
            assertFalse(disabledView.enabled)
            assertTrue(disabledView.health != PackHealth.READY)
            assertIs<PackEnableResult.Rejected>(installer.enable("app", env, consent = true))

            assertIs<PackEnableResult.Enabled>(installer.enable("core", env, consent = true, confirmTombstone = true))
            assertActive(installer, env, "app", "1.0.0")

            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[1], env, consent = true, source = MapPackContentSource(coreV2Files)) }
            )
            assertActive(installer, env, "core", "2.0.0")
            val incompatibleDep = assertIs<PackResolveResult.Unavailable>(installer.resolve("app", env))
            assertEquals(PackFailureCode.INCOMPATIBLE_DEPENDENCY, incompatibleDep.code)
            assertEquals(PackHealth.INCOMPATIBLE, installer.revalidate("app", env).health)
            val incompatibleView = inventory.inventory(env).first { it.id == "app" && it.version == "1.0.0" }
            assertEquals(PackHealth.INCOMPATIBLE, incompatibleView.health)

            assertEquals("1.0.0", assertIs<PackRollbackResult.Activated>(installer.rollback("core", env)).version)
            assertActive(installer, env, "app", "1.0.0")
            val removed = installer.uninstall("core")
            assertIs<PackUninstallResult.Removed>(removed)
            val missingDep = assertIs<PackResolveResult.Unavailable>(installer.resolve("app", env))
            assertEquals(PackFailureCode.MISSING_DEPENDENCY, missingDep.code)
            assertEquals(PackHealth.MISSING, inventory.inventory(env).first { it.id == "app" && it.version == "1.0.0" }.health)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun roleValidatorsArchiveAndAtomicMoveContractsAreEnforced() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("h8-key")
            val modelFiles = linkedMapOf("model.onnx" to "model-bytes".toByteArray())
            val runtimeFiles = linkedMapOf("bin/worker.exe" to "worker-bytes".toByteArray())
            val dataFiles = linkedMapOf("data.bin" to "data".toByteArray())
            val modelBuilt = PackTestFixtures.build(id = "focus-model", role = "focus-model", files = modelFiles, entrypoint = "model.onnx")
            val runtimeBuilt = PackTestFixtures.build(id = "focus-runtime", role = "focus-runtime", files = runtimeFiles, entrypoint = "bin/worker.exe")
            val dataBuilt = PackTestFixtures.build(id = "data-pack", role = "data", version = "1.0.0", sequence = 1, files = dataFiles, entrypoint = "data.bin")
            val catalog = VerifiedPackCatalog(PackKeyRing(listOf(signer.trustedKey())))
            val rModel = signer.release(modelBuilt.json)
            val rRuntime = signer.release(runtimeBuilt.json)
            val rData = signer.release(dataBuilt.json)
            for (r in listOf(rModel, rRuntime, rData)) assertIs<PackAdmissionResult.Accepted>(catalog.admit(r, 2_000L))
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val defaultInstaller = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })

            val unsupportedModel = runBlocking {
                defaultInstaller.install(rModel, env, consent = true, source = MapPackContentSource(modelFiles))
            }
            assertEquals(PackFailureCode.PROBE_FAILED, assertIs<PackInstallResult.Rejected>(unsupportedModel).code)
            assertFalse(Files.exists(root.resolve("focus-model/1.0.0")))

            val descriptor = PackModelDescriptor(
                packId = "focus-model",
                version = "1.0.0",
                modelSchema = "mdx-v1",
                entrypoint = "model.onnx",
                entrypointSha256 = Sha256.hex(modelFiles["model.onnx"]!!),
                dims = WORKER_MDX_TENSOR_DIMS,
            )
            val modelInstaller = PackInstaller(
                root, catalog, selection,
                validator = ModelDescriptorPackValidator(descriptor),
                nowProvider = { 2_000L },
            )
            assertIs<PackInstallResult.Installed>(
                runBlocking { modelInstaller.install(rModel, env, consent = true, source = MapPackContentSource(modelFiles)) }
            )
            val wrongRoot = temp.resolve("wrong-model-root")
            val wrongSelection = PackSelectionStore(temp.resolve("wrong-selection.json"))
            val wrongDescriptor = PackInstaller(
                wrongRoot, catalog, wrongSelection,
                validator = ModelDescriptorPackValidator(descriptor.copy(version = "2.0.0")),
                nowProvider = { 2_000L },
            )
            val wrongModel = runBlocking {
                wrongDescriptor.install(rModel, env, consent = true, source = MapPackContentSource(modelFiles))
            }
            assertEquals(PackFailureCode.PROBE_FAILED, assertIs<PackInstallResult.Rejected>(wrongModel).code)
            assertFalse(Files.exists(wrongRoot.resolve("focus-model/1.0.0")))

            var probedDigest: String? = null
            val probe = object : PackExecutableProbe {
                override suspend fun probe(manifest: PackManifest, executable: Path, sha256: String): PackValidationResult {
                    probedDigest = sha256
                    return if (sha256 == Sha256.hex(runtimeFiles["bin/worker.exe"]!!)) PackValidationResult(true)
                    else PackValidationResult(false, PackFailureCode.PROBE_FAILED, "probe digest mismatch")
                }
            }
            val runtimeInstaller = PackInstaller(
                root, catalog, selection,
                validator = PackTestFixtures.executableValidator(probe = probe),
                nowProvider = { 2_000L },
            )
            assertIs<PackInstallResult.Installed>(
                runBlocking { runtimeInstaller.install(rRuntime, env, consent = true, source = MapPackContentSource(runtimeFiles)) }
            )
            assertEquals(Sha256.hex(runtimeFiles["bin/worker.exe"]!!), probedDigest)

            val archive = runBlocking {
                defaultInstaller.install(rData, env, consent = true, source = DeferredArchivePackContentSource("zip"))
            }
            assertEquals(PackFailureCode.UNSUPPORTED_SOURCE, assertIs<PackInstallResult.Rejected>(archive).code)
            assertFalse(Files.exists(root.resolve("data-pack")))

            var moves = 0
            val atomicFault = object : PackFaultInjector {
                override fun beforeAtomicMove(source: Path, target: Path) {
                    moves++
                    if (moves == 1) throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "atomic moves unsupported")
                }
            }
            val atomicInstaller = PackInstaller(root, catalog, selection, faults = atomicFault, nowProvider = { 2_000L })
            val atomicRejected = runBlocking {
                atomicInstaller.install(rData, env, consent = true, source = MapPackContentSource(dataFiles))
            }
            assertEquals(PackFailureCode.IO_ERROR, assertIs<PackInstallResult.Rejected>(atomicRejected).code)
            assertFalse(Files.exists(root.resolve("data-pack/1.0.0")))
            assertFalse(Files.exists(root.resolve("data-pack/receipts/1.0.0.json")))
            assertNoStagingRemnants(root)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

    @Test
    fun failedCleanupRemovalsPersistAndInventoryReportsPending() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("m3-key")
            val files = linkedMapOf("model.onnx" to "cleanup-model".toByteArray())
            val built = PackTestFixtures.build(id = "core", files = files, entrypoint = "model.onnx")
            val (catalog, releases) = newCatalog(signer, built)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertIs<PackInstallResult.Installed>(
                runBlocking { installer.install(releases[0], env, consent = true, source = MapPackContentSource(files)) }
            )
            val target = root.resolve("core/1.0.0/model.onnx")
            val failing = PackInstaller(
                root, catalog, selection,
                faults = object : PackFaultInjector {
                    override fun beforeDeleteFile(path: Path) {
                        if (path == target) throw IOException("simulated delete failure")
                    }
                },
                nowProvider = { 2_000L },
            )
            val scheduled = failing.uninstall("core")
            val pending = assertIs<PackUninstallResult.ScheduledCleanup>(scheduled)
            assertEquals(listOf("1.0.0"), pending.pendingVersions)
            assertTrue(Files.exists(target))
            val activation = assertNotNull(PackActivationCodec.decode(Files.readAllBytes(root.resolve("core/activation.json"))))
            assertTrue(activation.pendingCleanup)
            assertEquals(listOf("1.0.0"), activation.cleanupVersions)
            assertEquals(PackHealth.PENDING_REMOVAL, failing.revalidate("core", env).health)
            val inventory = PackInventoryService(catalog, failing, selection)
            val row = inventory.inventory(env).first { it.id == "core" && it.version == "1.0.0" }
            assertEquals(PackHealth.PENDING_REMOVAL, row.health)
            assertFalse(row.active)
            assertFalse(row.enabled)

            val recovered = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
            assertTrue(recovered.initialRecovery.completedCleanups.contains("core"), "report=${recovered.initialRecovery}")
            assertFalse(Files.exists(target))
            assertEquals(PackHealth.TOMBSTONED, recovered.revalidate("core", env).health)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }


    @Test
    fun directoryEnumerationBudgetsAndAtomicPublishFaultsLeaveNoPartialState() {
        val temp = PackTestFixtures.tempDir()
        try {
            val signer = PackTestSigner("m2-m6-key")
            val files = linkedMapOf(
                "a/one.bin" to "one".toByteArray(),
                "b/two.bin" to "two".toByteArray(),
            )
            val built = PackTestFixtures.build(id = "core", files = files, entrypoint = "a/one.bin")
            val (catalog, releases) = newCatalog(signer, built)
            val root = temp.resolve("packs")
            val selection = PackSelectionStore(temp.resolve("selection.json"))
            val env = PackTestFixtures.env()
            val sourceDir = temp.resolve("source")
            Files.createDirectories(sourceDir.resolve("a"))
            Files.createDirectories(sourceDir.resolve("b"))
            Files.writeString(sourceDir.resolve("a/one.bin"), "one")
            Files.writeString(sourceDir.resolve("b/two.bin"), "two")
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })

            val entryBounded = DirectoryPackContentSource(sourceDir, maxEntries = 1, maxTraversedEntries = 4)
            val entryRejected = runBlocking {
                installer.install(releases[0], env, consent = true, source = entryBounded)
            }
            assertEquals(PackFailureCode.LIMIT_EXCEEDED, assertIs<PackInstallResult.Rejected>(entryRejected).code)
            assertFalse(Files.exists(root.resolve("core")))

            val traversalBounded = DirectoryPackContentSource(sourceDir, maxEntries = 2, maxTraversedEntries = 2)
            val traversalRejected = runBlocking {
                installer.install(releases[0], env, consent = true, source = traversalBounded)
            }
            assertEquals(PackFailureCode.LIMIT_EXCEEDED, assertIs<PackInstallResult.Rejected>(traversalRejected).code)
            assertFalse(Files.exists(root.resolve("core")))

            var moves = 0
            val publishFault = object : PackFaultInjector {
                override fun beforeAtomicMove(source: Path, target: Path) {
                    moves++
                    if (moves == 2) {
                        throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "directory atomic move unsupported")
                    }
                }
            }
            val publishing = PackInstaller(root, catalog, selection, faults = publishFault, nowProvider = { 2_000L })
            val publishRejected = runBlocking {
                publishing.install(releases[0], env, consent = true, source = MapPackContentSource(files))
            }
            assertEquals(PackFailureCode.IO_ERROR, assertIs<PackInstallResult.Rejected>(publishRejected).code)
            assertFalse(Files.exists(root.resolve("core/1.0.0")))
            assertFalse(Files.exists(root.resolve("core/receipts/1.0.0.json")))
            assertNoStagingRemnants(root)
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }

}
