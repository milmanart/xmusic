package win.milmanart.xmusic.capability

/**
 * Stable, machine-readable capability reason code.
 *
 * UI code maps [value] to localized text and an optional action; never parse [FeatureState]
 * human-readable messages. Codes are lowercase snake_case and additive.
 */
@JvmInline
value class ReasonCode(val value: String) {
    override fun toString(): String = value

    companion object {
        /** Feature exists in the product but is not built yet on any platform. */
        val NOT_IMPLEMENTED = ReasonCode("not_implemented")

        /** Contract/UI exists, but the platform adapter that would make it work is not wired. */
        val ADAPTER_NOT_WIRED = ReasonCode("adapter_not_wired")

        /** This operating system / device class cannot provide the feature. */
        val PLATFORM_UNSUPPORTED = ReasonCode("platform_unsupported")

        /** Required hardware (NPU, GPU, audio device, ...) was not found. */
        val HARDWARE_MISSING = ReasonCode("hardware_missing")

        /** Required runtime/plugin/driver (xcore DLL, ORT EP, WebRTC, ...) is missing. */
        val RUNTIME_MISSING = ReasonCode("runtime_missing")

        /** Required model or payload is not installed. */
        val MODEL_MISSING = ReasonCode("model_missing")

        /** User consent is required before downloading/installing a model or payload. */
        val CONSENT_REQUIRED = ReasonCode("consent_required")

        /** Feature was switched off by the user. */
        val DISABLED_BY_USER = ReasonCode("disabled_by_user")

        /** Installed driver/runtime is present but incompatible or too old. */
        val DRIVER_INCOMPATIBLE = ReasonCode("driver_incompatible")

        /** CPU/ABI or model file architecture does not match this device. */
        val ABI_INCOMPATIBLE = ReasonCode("abi_incompatible")

        /** Model artifact failed integrity verification or is corrupted. */
        val ARTIFACT_CORRUPT = ReasonCode("artifact_corrupt")

        /** Capability probe failed (exception, timeout, denied permission). */
        val PROBE_FAILED = ReasonCode("probe_failed")

        /** Generic I/O failure (file system, network, device). */
        val IO_ERROR = ReasonCode("io_error")

        /** Model is present; the one-time compatibility/speed benchmark has not run yet. */
        val BENCHMARK_PENDING = ReasonCode("benchmark_pending")

        /** Hardware works but is too slow for real-time use. */
        val SLOW_DEVICE = ReasonCode("slow_device")

        /** Accelerator is selected/available, but real placement has no profiler/strict evidence yet. */
        val PLACEMENT_UNVERIFIED = ReasonCode("placement_unverified")

        /** Accelerator is unavailable or failed and work is running on a fallback path (e.g. CPU). */
        val FALLBACK_ACTIVE = ReasonCode("fallback_active")

        /** Network access is required (first run, download, sign-in). */
        val NETWORK_REQUIRED = ReasonCode("network_required")

        /** Account sign-in is required. */
        val SIGN_IN_REQUIRED = ReasonCode("sign_in_required")

        /** Remote service (broker, update feed, YouTube) is unavailable. */
        val SERVICE_UNAVAILABLE = ReasonCode("service_unavailable")
    }
}

/**
 * State of one capability in [CapabilityRegistry].
 *
 * Design goals:
 * - exhaustive for UI (`when` over the sealed hierarchy),
 * - carries stable [ReasonCode] plus caller-localized text (or a text key) in `message`/`summary`/`detail`,
 * - never claims a capability works when only a stub exists: use [Unavailable] or [Degraded],
 * - [NeedsConsent] is the only state from which user consent should be requested, and nothing may
 *   download/install before it becomes [Ready] / [Degraded] or the caller passes consent explicitly.
 *
 * `actionLabel` (optional, default empty) is a caller-localized hint for the single primary action
 * the UI may offer (e.g. "Enable", "Retry", "Allow download"). The registry itself performs no actions.
 */
sealed interface FeatureState {
    /** Nothing is known about the feature yet; treat as unusable. */
    data object Unknown : FeatureState

    /** A probe is in progress; UI may show a progress/indeterminate indicator. */
    data object Probing : FeatureState

    /**
     * Feature cannot be used right now. [reasonCode] is stable; [message] is a localized hint or
     * localization key explaining why; [actionLabel] is an optional localized action hint.
     */
    data class Unavailable(
        val reasonCode: ReasonCode,
        val message: String = "",
        val actionLabel: String = "",
    ) : FeatureState

    /**
     * Feature could work but requires explicit user consent (typically a model/payload download).
     * [summary] describes what will be downloaded/installed; show it before asking.
     */
    data class NeedsConsent(
        val summary: String,
        val reasonCode: ReasonCode = ReasonCode.CONSENT_REQUIRED,
        val actionLabel: String = "",
    ) : FeatureState

    /** Feature is fully working. [detail] may name the active backend/version, e.g. "NPU (QNN)". */
    data class Ready(
        val detail: String = "",
    ) : FeatureState

    /**
     * Feature works only in a reduced mode (e.g. CPU fallback instead of NPU, slow mode). UI should
     * present it as usable but surface [reasonCode]/[message] and [fallbackDetail] honestly.
     */
    data class Degraded(
        val reasonCode: ReasonCode,
        val message: String = "",
        val fallbackDetail: String = "",
        val actionLabel: String = "",
    ) : FeatureState

    /** True for [Ready] and [Degraded]: the feature can actually do something useful. */
    val isUsable: Boolean get() = this is Ready || this is Degraded

    /** True only for full [Ready]. */
    val isReady: Boolean get() = this is Ready

    /** True only for [NeedsConsent]. */
    val requiresConsent: Boolean get() = this is NeedsConsent

    /** Stable reason code attached to non-healthy states, or `null` for Unknown/Probing/Ready. */
    val reasonCodeOrNull: ReasonCode?
        get() = when (this) {
            is Unavailable -> reasonCode
            is NeedsConsent -> reasonCode
            is Degraded -> reasonCode
            else -> null
        }
}
