package win.milmanart.xmusic.desktop.packs

/**
 * Trusted, verified catalog of pack manifests. Admission verifies the signature over exact manifest
 * bytes, parses bounded fields only after signature verification, rejects stale/not-yet-valid
 * releases, conflicting identities and dependency cycles.
 */
class VerifiedPackCatalog(
    keyRing: PackKeyRing,
    signatureVerifier: PackSignatureVerifier = Ed25519PackSignatureVerifier,
    val limits: PackLimits = PackLimits(),
    val allowlist: PackAllowlist = PackAllowlist(),
) {
    val verifier: PackVerifier = PackVerifier(keyRing, signatureVerifier, limits, allowlist)
    private val lock = Any()

    private data class Entry(
        val manifest: PackManifest,
        val manifestSha256: String,
        val keyId: String,
    )

    private val byPack = LinkedHashMap<String, LinkedHashMap<String, Entry>>()
    private val sequenceByPack = LinkedHashMap<String, LinkedHashMap<Long, String>>()
    private val errors = ArrayList<String>()

    fun keyRing(): PackKeyRing = verifier.keyRing

    fun catalogErrors(): List<String> = synchronized(lock) { errors.toList() }

    fun admit(release: SignedPackRelease, nowEpochMs: Long): PackAdmissionResult = synchronized(lock) {
        val result = verifier.verifyForAdmission(release, nowEpochMs, allowRotatedKey = false)
        if (result is PackAdmissionResult.Rejected) return result
        val accepted = result as PackAdmissionResult.Accepted
        val manifest = accepted.manifest
        val versions = byPack.getOrPut(manifest.id) { LinkedHashMap() }
        val existing = versions[manifest.version]
        if (existing != null) {
            if (existing.manifestSha256 == accepted.manifestSha256 && existing.manifest == manifest) {
                return PackAdmissionResult.Accepted(existing.manifest, existing.keyId, existing.manifestSha256)
            }
            val message = "conflicting identity for ${manifest.id}@${manifest.version}"
            errors.add(message)
            return PackAdmissionResult.Rejected(PackFailureCode.CONFLICTING_IDENTITY, message)
        }
        val sequences = sequenceByPack.getOrPut(manifest.id) { LinkedHashMap() }
        val sequenceOwner = sequences[manifest.releaseSequence]
        if (sequenceOwner != null && sequenceOwner != manifest.version) {
            val message = "release sequence ${manifest.releaseSequence} of '${manifest.id}' conflicts between '$sequenceOwner' and '${manifest.version}'"
            errors.add(message)
            return PackAdmissionResult.Rejected(PackFailureCode.CONFLICTING_IDENTITY, message)
        }
        val allManifests = ArrayList<PackManifest>()
        for (pack in byPack.values) for (entry in pack.values) allManifests.add(entry.manifest)
        allManifests.add(manifest)
        val cycle = PackDependencyGraph.findCycle(PackDependencyGraph.edgesOf(allManifests))
        if (cycle != null && manifest.id in cycle) {
            val message = "dependency cycle rejected: ${cycle.joinToString(" -> ")}"
            errors.add(message)
            return PackAdmissionResult.Rejected(PackFailureCode.DEPENDENCY_CYCLE, message)
        }
        versions[manifest.version] = Entry(manifest, accepted.manifestSha256, accepted.keyId)
        sequences[manifest.releaseSequence] = manifest.version
        PackAdmissionResult.Accepted(manifest, accepted.keyId, accepted.manifestSha256)
    }

    fun admitAll(releases: List<SignedPackRelease>, nowEpochMs: Long): List<PackAdmissionResult> =
        releases.map { admit(it, nowEpochMs) }

    fun manifests(): List<PackManifest> = synchronized(lock) {
        val out = ArrayList<PackManifest>()
        for (pack in byPack.values) for (entry in pack.values) out.add(entry.manifest)
        out
    }

    fun manifest(packId: String, version: String): PackManifest? = synchronized(lock) {
        byPack[packId]?.get(version)?.manifest
    }

    /** Returns the admitted release identity for [packId]@[version], or null when not admitted. */
    fun admitted(packId: String, version: String): PackAdmissionResult.Accepted? = synchronized(lock) {
        val entry = byPack[packId]?.get(version) ?: return null
        PackAdmissionResult.Accepted(entry.manifest, entry.keyId, entry.manifestSha256)
    }

    fun isAdmitted(packId: String, version: String, manifestSha256: String, keyId: String): Boolean = synchronized(lock) {
        val entry = byPack[packId]?.get(version) ?: return false
        entry.manifestSha256 == manifestSha256 && entry.keyId == keyId
    }

    fun versions(packId: String): List<PackManifest> = synchronized(lock) {
        byPack[packId]?.values?.map { it.manifest }?.sortedBy { it.releaseSequence } ?: emptyList()
    }

    fun latest(packId: String): PackManifest? = versions(packId).lastOrNull()

    /** Compatible manifests for [packId] under [env], newest release sequence first. */
    fun available(packId: String, env: PackEnvironment): List<PackManifest> =
        versions(packId)
            .filter { it.checkCompatibility(env).compatible }
            .sortedByDescending { it.releaseSequence }

    fun compatibility(packId: String, version: String, env: PackEnvironment): PackCompatibility {
        val manifest = manifest(packId, version)
            ?: return PackCompatibility(
                listOf(PackCompatibilityIssue(PackFailureCode.UNTRUSTED_KEY, "pack $packId@$version is not in the trusted catalog"))
            )
        return manifest.checkCompatibility(env)
    }

    fun verifyRelease(release: SignedPackRelease, nowEpochMs: Long, allowRotatedKey: Boolean = false): PackAdmissionResult =
        verifier.verifyForAdmission(release, nowEpochMs, allowRotatedKey)

    /** Revalidation trusts signatures from rotated-out keys, but still rejects revoked keys and invalid bytes. */
    fun verifyStoredRelease(release: SignedPackRelease, nowEpochMs: Long): PackAdmissionResult =
        verifier.verifyForAdmission(release, nowEpochMs, allowRotatedKey = true)

    fun trustedManifestForStored(
        release: SignedPackRelease,
        nowEpochMs: Long,
    ): PackAdmissionResult = verifyStoredRelease(release, nowEpochMs)
}

data class PackDisabledReason(
    val packId: String,
    val code: PackFailureCode,
    val message: String,
)

data class PackSelectionPlan(
    /** Selected packs plus their required dependency closure. */
    val enabled: Map<String, PackManifest>,
    /** Dependency-first installation order for [enabled]. */
    val installOrder: List<PackManifest>,
    val disabled: List<PackDisabledReason>,
)

/**
 * Resolves complete compatible pack sets locally. Every candidate version is checked against
 * app/OS/arch/ABI/model-schema constraints and dependency ranges; cycles and missing dependencies
 * exclude the requesting pack without partially selecting it.
 */
class PackCompatibilityPlanner(private val catalog: VerifiedPackCatalog) {
    fun plan(selectedIds: Collection<String>, env: PackEnvironment): PackSelectionPlan {
        val chosen = LinkedHashMap<String, PackManifest>()
        val disabled = ArrayList<PackDisabledReason>()

        fun tryChoose(id: String, range: PackVersionRange?, stack: MutableSet<String>): PackDisabledReason? {
            val already = chosen[id]
            if (already != null) {
                if (range != null && !range.contains(already.version)) {
                    return PackDisabledReason(
                        id,
                        PackFailureCode.INCOMPATIBLE_DEPENDENCY,
                        "selected ${id}@${already.version} does not satisfy ${range.describe()}",
                    )
                }
                return null
            }
            if (!stack.add(id)) {
                return PackDisabledReason(id, PackFailureCode.DEPENDENCY_CYCLE, "dependency cycle involving '$id'")
            }
            try {
                val candidates = catalog.versions(id).sortedByDescending { it.releaseSequence }
                if (candidates.isEmpty()) {
                    return PackDisabledReason(id, PackFailureCode.MISSING_DEPENDENCY, "pack '$id' is not in the trusted catalog")
                }
                var lastFailure: PackDisabledReason? = null
                for (candidate in candidates) {
                    val compat = candidate.checkCompatibility(env)
                    if (!compat.compatible) {
                        val issue = compat.issues.first()
                        lastFailure = PackDisabledReason(id, issue.code, issue.message)
                        continue
                    }
                    if (range != null && !range.contains(candidate.version)) {
                        lastFailure = PackDisabledReason(
                            id,
                            PackFailureCode.INCOMPATIBLE_DEPENDENCY,
                            "${id}@${candidate.version} does not satisfy ${range.describe()}",
                        )
                        continue
                    }
                    val snapshot = LinkedHashMap(chosen)
                    chosen[id] = candidate
                    var depFailure: PackDisabledReason? = null
                    for (dep in candidate.requiredDependencies()) {
                        val failure = tryChoose(dep.id, dep.range, stack)
                        if (failure != null) {
                            depFailure = failure
                            break
                        }
                    }
                    if (depFailure == null) return null
                    chosen.clear()
                    chosen.putAll(snapshot)
                    lastFailure = depFailure
                }
                return lastFailure ?: PackDisabledReason(id, PackFailureCode.UNSUPPORTED_APP, "no compatible version of '$id'")
            } finally {
                stack.remove(id)
            }
        }

        val selectedUnique = selectedIds.distinct().sorted()
        for (id in selectedUnique) {
            val failure = tryChoose(id, null, LinkedHashSet())
            if (failure != null) disabled.add(failure)
        }

        val order = ArrayList<PackManifest>()
        val visited = HashSet<String>()
        fun visit(id: String) {
            if (!visited.add(id)) return
            val manifest = chosen[id] ?: return
            for (dep in manifest.requiredDependencies()) visit(dep.id)
            order.add(manifest)
        }
        for (id in chosen.keys.sorted()) visit(id)

        return PackSelectionPlan(
            enabled = LinkedHashMap(chosen),
            installOrder = order,
            disabled = disabled,
        )
    }

    /** IDs of selected packs that have no compatible version in the catalog at all. */
    fun incompatibleSelected(selectedIds: Collection<String>, env: PackEnvironment): List<PackDisabledReason> =
        plan(selectedIds, env).disabled
}
