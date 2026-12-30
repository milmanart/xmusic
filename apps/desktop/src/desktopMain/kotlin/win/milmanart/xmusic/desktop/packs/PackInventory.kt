package win.milmanart.xmusic.desktop.packs

enum class PackHealth {
    READY,
    NOT_INSTALLED,
    MISSING,
    CORRUPT,
    REVOKED,
    INCOMPATIBLE,
    DISABLED,
    TOMBSTONED,
    PENDING_REMOVAL,
}

enum class PackRemediation {
    NONE,
    GRANT_CONSENT,
    REINSTALL,
    UPDATE_APP,
    ENABLE,
    REVIEW_REVOKED,
    WAIT_FOR_LEASE,
}

enum class PackConsentStatus {
    NEEDS_CONSENT,
    GRANTED,
}

data class PackDependencyView(
    val id: String,
    val minInclusive: String?,
    val maxExclusive: String?,
    val optional: Boolean,
    val description: String,
)

data class PackSourceView(
    val name: String,
    val license: String,
    val url: String,
)

/**
 * Public pack inventory row. Deliberately carries no install/root path, download URL credential or
 * raw filesystem location; byte counts, dependencies, consent, health and remediation are enough
 * for settings/capability UI.
 */
data class PackView(
    val id: String,
    val version: String,
    val role: String,
    val releaseSequence: Long,
    val downloadBytes: Long,
    val expandedBytes: Long,
    val fileCount: Int,
    val dependencies: List<PackDependencyView>,
    val sources: List<PackSourceView>,
    val consent: PackConsentStatus,
    val enabled: Boolean,
    val selected: Boolean,
    val active: Boolean,
    val installed: Boolean,
    val health: PackHealth,
    val remediation: PackRemediation,
    val remediationDetail: String = "",
)

/** Builds safe pack inventory views from verified catalog metadata, activation receipts and selection. */
class PackInventoryService(
    private val catalog: VerifiedPackCatalog,
    private val installer: PackInstaller,
    private val selectionStore: PackSelectionStore? = null,
) {
    fun inventory(env: PackEnvironment): List<PackView> {
        val choices = selectionStore?.all().orEmpty()
        val records = installer.installedRecords(env)
        val out = ArrayList<PackView>()
        val seen = HashSet<Pair<String, String>>()

        for (record in records) {
            val manifest = record.manifest ?: catalog.manifest(record.packId, record.version)
            val choice = choices[record.packId]
            val consent = if (manifest != null && hasConsent(choice, manifest)) {
                PackConsentStatus.GRANTED
            } else {
                PackConsentStatus.NEEDS_CONSENT
            }
            out.add(
                viewOf(
                    manifest = manifest,
                    packId = record.packId,
                    version = record.version,
                    fallbackDownload = record.downloadBytes,
                    fallbackExpanded = record.expandedBytes,
                    fallbackFileCount = manifest?.files?.size ?: 0,
                    consent = consent,
                    enabled = record.enabled,
                    selected = hasValidPurpose(choice) && choice?.selectedVersion == record.version && !record.tombstoned && !(choice?.tombstoned ?: false),
                    active = record.active,
                    installed = true,
                    health = record.health,
                    remediation = record.remediation,
                    detail = record.message,
                )
            )
            seen.add(record.packId to record.version)
        }

        for (manifest in catalog.manifests()) {
            if (!seen.add(manifest.id to manifest.version)) continue
            val compat = manifest.checkCompatibility(env)
            val choice = choices[manifest.id]
            val consent = if (hasConsent(choice, manifest)) {
                PackConsentStatus.GRANTED
            } else {
                PackConsentStatus.NEEDS_CONSENT
            }
            val health = if (compat.compatible) PackHealth.NOT_INSTALLED else PackHealth.INCOMPATIBLE
            val remediation = when {
                !compat.compatible -> PackRemediation.UPDATE_APP
                consent == PackConsentStatus.NEEDS_CONSENT -> PackRemediation.GRANT_CONSENT
                else -> PackRemediation.REINSTALL
            }
            val detail = if (compat.compatible) {
                if (consent == PackConsentStatus.NEEDS_CONSENT) "explicit consent is required before installation" else "not installed"
            } else {
                compat.summary()
            }
            out.add(
                viewOf(
                    manifest = manifest,
                    packId = manifest.id,
                    version = manifest.version,
                    fallbackDownload = manifest.downloadSizeBytes,
                    fallbackExpanded = manifest.expandedSizeBytes,
                    fallbackFileCount = manifest.files.size,
                    consent = consent,
                    enabled = false,
                    selected = hasValidPurpose(choice) && choice?.selectedVersion == manifest.version && !(choice?.tombstoned ?: false),
                    active = false,
                    installed = false,
                    health = health,
                    remediation = remediation,
                    detail = detail,
                )
            )
        }
        out.sortWith(compareBy({ it.id }, { -it.releaseSequence }))
        return out
    }

    fun inventoryFor(packId: String, env: PackEnvironment): List<PackView> =
        inventory(env).filter { it.id == packId }

    private fun hasValidPurpose(choice: PackChoice?): Boolean =
        choice != null && PackSelectionStore.isValidPurpose(choice.purpose) && choice.purpose == PackSelectionStore.DEFAULT_PURPOSE

    private fun hasConsent(choice: PackChoice?, manifest: PackManifest): Boolean {
        if (!hasValidPurpose(choice)) return false
        val c = choice ?: return false
        val fingerprint = manifest.consentFingerprint()
        return c.consentFingerprint == fingerprint || c.consents[manifest.version] == fingerprint
    }

    private fun viewOf(
        manifest: PackManifest?,
        packId: String,
        version: String,
        fallbackDownload: Long,
        fallbackExpanded: Long,
        fallbackFileCount: Int,
        consent: PackConsentStatus,
        enabled: Boolean,
        selected: Boolean,
        active: Boolean,
        installed: Boolean,
        health: PackHealth,
        remediation: PackRemediation,
        detail: String,
    ): PackView {
        val deps = manifest?.dependencies.orEmpty().map { dep ->
            PackDependencyView(
                id = dep.id,
                minInclusive = dep.range.minInclusive,
                maxExclusive = dep.range.maxExclusive,
                optional = dep.optional,
                description = dep.range.describe(),
            )
        }
        val sources = manifest?.sources.orEmpty().map { PackSourceView(it.name, it.license, it.url) }
        return PackView(
            id = packId,
            version = version,
            role = manifest?.role?.wire ?: "unknown",
            releaseSequence = manifest?.releaseSequence ?: 0L,
            downloadBytes = manifest?.downloadSizeBytes ?: fallbackDownload,
            expandedBytes = manifest?.expandedSizeBytes ?: fallbackExpanded,
            fileCount = manifest?.files?.size ?: fallbackFileCount,
            dependencies = deps,
            sources = sources,
            consent = consent,
            enabled = enabled,
            selected = selected,
            active = active,
            installed = installed,
            health = health,
            remediation = remediation,
            remediationDetail = detail,
        )
    }
}
