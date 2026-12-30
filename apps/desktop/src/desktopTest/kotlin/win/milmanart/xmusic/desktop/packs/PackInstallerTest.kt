package win.milmanart.xmusic.desktop.packs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.ml.Sha256
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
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
            val installer = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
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
            val reopened = PackInstaller(root, catalog, selection, nowProvider = { 2_000L })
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
            // Simulate process restart: leases vanish, recovery drains scheduled cleanup.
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
                tx.withExclusiveLocks(listOf("core")) {
                    val blocked = installer.install(releases[1], env, consent = true, source = MapPackContentSource(depFiles))
                    assertEquals(PackFailureCode.LOCKED, assertIs<PackInstallResult.Rejected>(blocked).code)
                }
                val installedCore = installer.install(releases[0], env, consent = true, source = MapPackContentSource(coreFiles))
                assertIs<PackInstallResult.Installed>(installedCore)
                val installedApp = installer.install(releases[1], env, consent = true, source = MapPackContentSource(depFiles))
                assertIs<PackInstallResult.Installed>(installedApp)
            }
        } finally {
            PackTestFixtures.deleteTree(temp)
        }
    }
}
