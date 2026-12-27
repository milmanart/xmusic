package win.milmanart.xmusic.ui

import win.milmanart.xmusic.capability.CapabilityRegistry
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CapabilityUiTest {
    private fun snap(vararg pairs: Pair<FeatureKey, FeatureState>) = CapabilitySnapshot(mapOf(*pairs))

    @Test
    fun interactive_only_for_ready_degraded_and_consent() {
        assertTrue(capabilityIsInteractive(FeatureState.Ready()))
        assertTrue(capabilityIsInteractive(FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE)))
        assertTrue(capabilityIsInteractive(FeatureState.NeedsConsent("download 50 MB")))
        assertFalse(capabilityIsInteractive(FeatureState.Unknown))
        assertFalse(capabilityIsInteractive(FeatureState.Probing))
        assertFalse(capabilityIsInteractive(FeatureState.Unavailable(ReasonCode.MODEL_MISSING)))
    }

    @Test
    fun null_snapshot_keeps_legacy_behaviour() {
        assertTrue(capabilityIsUsable(null, FeatureKey.EQUALIZER))
        assertTrue(capabilityCanInteract(null, FeatureKey.FOCUS_LOCAL))
        assertTrue(shouldShowDownloadsTab(null))
        assertTrue(shouldShowUpdates(null))
        assertTrue(equalizerDspActive(null))
        assertEquals(CapabilityControl.INTERACTIVE, capabilityControlMode(null, FeatureKey.FOCUS_HOST))
        assertEquals(CapabilityControl.HIDDEN, capabilityControlMode(null, FeatureKey.FOCUS_HOST, legacyVisible = false))
    }

    @Test
    fun unavailable_snapshot_hides_downloads_tab_and_updates() {
        val snapshot = snap(
            FeatureKey.OFFLINE_DOWNLOADS to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, "Downloads are not wired yet"),
            FeatureKey.UPDATES to FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED),
        )
        assertFalse(shouldShowDownloadsTab(snapshot))
        assertFalse(shouldShowUpdates(snapshot))
        assertFalse(capabilityIsUsable(snapshot, FeatureKey.OFFLINE_DOWNLOADS))
        // A missing key reads as Unknown: not interactive either.
        assertFalse(capabilityCanInteract(snapshot, FeatureKey.YOUTUBE_SIGN_IN))

        assertTrue(shouldShowDownloadsTab(snap(FeatureKey.OFFLINE_DOWNLOADS to FeatureState.Ready("LocalFile"))))
        assertTrue(shouldShowDownloadsTab(snap(FeatureKey.OFFLINE_DOWNLOADS to FeatureState.Degraded(ReasonCode.SLOW_DEVICE))))
        assertFalse(shouldShowDownloadsTab(snap(FeatureKey.OFFLINE_DOWNLOADS to FeatureState.NeedsConsent("50 MB"))))
        assertTrue(shouldShowUpdates(snap(FeatureKey.UPDATES to FeatureState.Degraded(ReasonCode.SERVICE_UNAVAILABLE))))
    }

    @Test
    fun control_mode_never_offers_dead_or_fake_toggles() {
        val unavailable = snap(FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "xcore DLL is missing"))
        assertEquals(CapabilityControl.STATUS_ONLY, capabilityControlMode(unavailable, FeatureKey.FOCUS_LOCAL))
        assertEquals(CapabilityControl.HIDDEN, capabilityControlMode(unavailable, FeatureKey.FOCUS_LOCAL, callbackAvailable = false))

        val ready = snap(FeatureKey.FOCUS_LOCAL to FeatureState.Ready())
        assertEquals(CapabilityControl.INTERACTIVE, capabilityControlMode(ready, FeatureKey.FOCUS_LOCAL))
        // No callback means no control at all (never a dead switch), even when the capability is ready.
        assertEquals(CapabilityControl.HIDDEN, capabilityControlMode(ready, FeatureKey.FOCUS_LOCAL, callbackAvailable = false))

        val consent = snap(FeatureKey.FOCUS_LOCAL to FeatureState.NeedsConsent("Focus model 50 MB"))
        assertEquals(CapabilityControl.INTERACTIVE, capabilityControlMode(consent, FeatureKey.FOCUS_LOCAL))

        val degraded = snap(FeatureKey.EQUALIZER to FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE, "DSP is in progress"))
        assertEquals(CapabilityControl.STATUS_ONLY, capabilityControlMode(degraded, FeatureKey.EQUALIZER, requireFullyReady = true))
        assertEquals(CapabilityControl.INTERACTIVE, capabilityControlMode(degraded, FeatureKey.EQUALIZER))
    }

    @Test
    fun equalizer_is_active_only_when_ready() {
        assertTrue(equalizerDspActive(snap(FeatureKey.EQUALIZER to FeatureState.Ready("10-band FIR"))))
        assertFalse(equalizerDspActive(snap(FeatureKey.EQUALIZER to FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE))))
        assertFalse(equalizerDspActive(snap(FeatureKey.EQUALIZER to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED))))
        assertFalse(equalizerDspActive(CapabilitySnapshot.EMPTY))
    }

    @Test
    fun status_text_is_localized_for_every_state() {
        val states = listOf(
            FeatureState.Unknown,
            FeatureState.Probing,
            FeatureState.Ready("NPU (QNN)"),
            FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE, "CPU fallback", "CPU"),
            FeatureState.Degraded(ReasonCode.SLOW_DEVICE),
            FeatureState.NeedsConsent("Focus model, 50 MB"),
            FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "NPU not found"),
            FeatureState.Unavailable(ReasonCode.MODEL_MISSING, actionLabel = "Download"),
        )
        for (state in states) {
            val ru = capabilityStatusText(state, langRu = true)
            val en = capabilityStatusText(state, langRu = false)
            assertTrue(ru.isNotBlank(), "ru blank for $state")
            assertTrue(en.isNotBlank(), "en blank for $state")
            assertNotEquals(ru, en, "ru/en should differ for $state")
        }
        assertTrue(capabilityStatusText(FeatureState.Ready("NPU (QNN)"), true).contains("Готово"))
        assertTrue(capabilityStatusText(FeatureState.Ready("NPU (QNN)"), false).contains("Ready"))
        assertTrue(capabilityStatusText(FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "NPU not found"), false).contains("NPU not found"))
        assertTrue(capabilityStatusText(FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE, "CPU fallback", "CPU"), false).contains("CPU fallback"))
        assertTrue(capabilityStatusText(FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE, "CPU fallback", "CPU"), false).contains("CPU"))
        assertTrue(capabilityStatusText(FeatureState.NeedsConsent("Focus model, 50 MB"), false).contains("Focus model"))
        assertTrue(capabilityStatusText(FeatureState.Unavailable(ReasonCode.MODEL_MISSING, actionLabel = "Download"), false).contains("Download"))
        // A blank message falls back to the localized reason code text.
        assertTrue(capabilityStatusText(FeatureState.Unavailable(ReasonCode.MODEL_MISSING), true).contains("модел"))
        assertTrue(capabilityStatusText(FeatureState.Unavailable(ReasonCode.MODEL_MISSING), false).contains("model"))
    }

    @Test
    fun every_reason_code_has_ru_and_en_text() {
        val codes = listOf(
            ReasonCode.NOT_IMPLEMENTED, ReasonCode.ADAPTER_NOT_WIRED, ReasonCode.PLATFORM_UNSUPPORTED,
            ReasonCode.HARDWARE_MISSING, ReasonCode.RUNTIME_MISSING, ReasonCode.MODEL_MISSING,
            ReasonCode.CONSENT_REQUIRED, ReasonCode.DISABLED_BY_USER, ReasonCode.DRIVER_INCOMPATIBLE,
            ReasonCode.ABI_INCOMPATIBLE, ReasonCode.ARTIFACT_CORRUPT, ReasonCode.PROBE_FAILED, ReasonCode.IO_ERROR,
            ReasonCode.BENCHMARK_PENDING, ReasonCode.SLOW_DEVICE, ReasonCode.PLACEMENT_UNVERIFIED,
            ReasonCode.FALLBACK_ACTIVE, ReasonCode.NETWORK_REQUIRED, ReasonCode.SIGN_IN_REQUIRED,
            ReasonCode.SERVICE_UNAVAILABLE,
        )
        for (code in codes) {
            val ru = capabilityReasonText(code, true)
            val en = capabilityReasonText(code, false)
            assertTrue(ru.isNotBlank(), "ru blank for $code")
            assertTrue(en.isNotBlank(), "en blank for $code")
            assertNotEquals(ru, en, "ru == en for $code")
        }
        assertTrue(capabilityReasonText(ReasonCode.MODEL_MISSING, true).contains("модел"))
        assertTrue(capabilityReasonText(ReasonCode.MODEL_MISSING, false).contains("model"))
        // Unknown future codes still get a readable fallback in both languages.
        assertTrue(capabilityReasonText(ReasonCode("future_code"), true).isNotBlank())
        assertTrue(capabilityReasonText(ReasonCode("future_code"), false).isNotBlank())
    }

    @Test
    fun about_line_never_claims_android_on_desktop() {
        val desktopRu = aboutClientLine("1.2.3", "desktop Windows 11", langRu = true)
        val desktopEn = aboutClientLine("1.2.3", "desktop Windows 11", langRu = false)
        assertFalse(desktopRu.contains("Android", ignoreCase = true))
        assertFalse(desktopEn.contains("Android", ignoreCase = true))
        assertTrue(desktopRu.contains("компьютер"))
        assertTrue(desktopEn.contains("desktop"))
        assertTrue(desktopRu.contains("1.2.3") && desktopRu.contains("Onest"))
        val androidRu = aboutClientLine("1.2.3", "android 15 Google Pixel", langRu = true)
        assertTrue(androidRu.contains("Android"))
        val neutral = aboutClientLine("1.2.3", "ios", langRu = false)
        assertFalse(neutral.contains("Android", ignoreCase = true))
        assertFalse(neutral.contains("desktop", ignoreCase = true))
    }

    @Test
    fun guest_mode_and_focus_titles_are_localized() {
        val state = FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, "not wired")
        assertTrue(guestModeStatusText(state, true).startsWith("Гостевой режим"))
        assertTrue(guestModeStatusText(state, false).startsWith("Guest mode"))
        assertTrue(guestModeStatusText(state, true).contains("not wired"))
        val focusKeys = listOf(FeatureKey.FOCUS_LOCAL, FeatureKey.FOCUS_NPU, FeatureKey.FOCUS_GPU, FeatureKey.FOCUS_HOST)
        val ru = focusKeys.map { focusCapabilityTitle(it, true) }
        val en = focusKeys.map { focusCapabilityTitle(it, false) }
        assertTrue(ru.all { it.isNotBlank() })
        assertTrue(en.all { it.isNotBlank() })
        assertNotEquals(ru, en)
    }

    @Test
    fun registry_snapshot_flows_into_gating_helpers() {
        val registry = CapabilityRegistry(mapOf(
            FeatureKey.OFFLINE_DOWNLOADS to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED),
            FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "xcore DLL is missing"),
        ))
        val snapshot = registry.snapshot.value
        assertFalse(shouldShowDownloadsTab(snapshot))
        assertFalse(capabilityCanInteract(snapshot, FeatureKey.FOCUS_LOCAL))
        assertTrue(capabilityStatusText(snapshot[FeatureKey.FOCUS_LOCAL], true).contains("xcore DLL is missing"))
        registry.set(FeatureKey.OFFLINE_DOWNLOADS, FeatureState.Ready("LocalFile"))
        registry.set(FeatureKey.FOCUS_LOCAL, FeatureState.Ready("CPU"))
        assertTrue(shouldShowDownloadsTab(registry.snapshot.value))
        assertTrue(capabilityCanInteract(registry.snapshot.value, FeatureKey.FOCUS_LOCAL))
    }

    @Test
    fun connect_ui_stays_reachable_while_unlinked_or_reconnecting_but_not_when_disabled() {
        assertTrue(capabilityAllowsConnectUi(null as CapabilitySnapshot?))
        assertTrue(capabilityAllowsConnectUi(FeatureState.Ready("Connect proto 2")))
        assertTrue(capabilityAllowsConnectUi(FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE)))
        assertTrue(capabilityAllowsConnectUi(FeatureState.Unavailable(ReasonCode.SIGN_IN_REQUIRED, "pair")))
        assertTrue(capabilityAllowsConnectUi(FeatureState.Unavailable(ReasonCode.SERVICE_UNAVAILABLE, "retry")))
        assertFalse(capabilityAllowsConnectUi(FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "off")))
        assertFalse(capabilityAllowsConnectUi(FeatureState.Unavailable(ReasonCode.PROBE_FAILED, "bad url")))
        assertFalse(capabilityAllowsConnectUi(FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED, "nowhere")))
        assertFalse(capabilityAllowsConnectUi(FeatureState.Probing))
        assertFalse(capabilityAllowsConnectUi(FeatureState.Unknown))

        assertTrue(capabilityAllowsConnectUi(snap(FeatureKey.CONNECT_SYNC to FeatureState.Unavailable(ReasonCode.SIGN_IN_REQUIRED))))
        assertFalse(capabilityAllowsConnectUi(snap(FeatureKey.CONNECT_SYNC to FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER))))
        // The generic helper still treats Unavailable(SIGN_IN_REQUIRED) as non-interactive (old gating semantics).
        assertFalse(capabilityCanInteract(snap(FeatureKey.CONNECT_SYNC to FeatureState.Unavailable(ReasonCode.SIGN_IN_REQUIRED)), FeatureKey.CONNECT_SYNC))
    }

    @Test
    fun focus_host_toggle_is_clickable_when_only_disabled_by_user() {
        assertTrue(capabilityAllowsFocusHostToggle(FeatureState.Ready("NPU (QNN)")))
        assertTrue(capabilityAllowsFocusHostToggle(FeatureState.Degraded(ReasonCode.PLACEMENT_UNVERIFIED, "unverified")))
        assertTrue(capabilityAllowsFocusHostToggle(FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "off")))
        assertFalse(capabilityAllowsFocusHostToggle(FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, "desktop")))
        assertFalse(capabilityAllowsFocusHostToggle(FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "no rtc")))
        assertFalse(capabilityAllowsFocusHostToggle(FeatureState.Unknown))
    }

    @Test
    fun setupIsRecoverableOnlyWhenWired() {
        val states = listOf<FeatureState?>(
            null,
            FeatureState.Unknown,
            FeatureState.Probing,
            FeatureState.Ready("CPU"),
            FeatureState.Degraded(ReasonCode.PLACEMENT_UNVERIFIED),
            FeatureState.NeedsConsent("Focus model"),
            FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER),
            FeatureState.Unavailable(ReasonCode.MODEL_MISSING),
            FeatureState.Unavailable(ReasonCode.PROBE_FAILED),
            FeatureState.Unavailable(ReasonCode.ARTIFACT_CORRUPT),
            FeatureState.Unavailable(ReasonCode.BENCHMARK_PENDING),
            FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING),
            FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING),
            FeatureState.Unavailable(ReasonCode.PLATFORM_UNSUPPORTED),
            FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED),
            FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED),
            FeatureState.Unavailable(ReasonCode.IO_ERROR),
        )
        for (state in states) {
            assertFalse(canConfigureFocus(state, wired = false), "unwired must never configure: $state")
        }
        for (state in states.take(11)) {
            assertTrue(canConfigureFocus(state, wired = true), "wired setup/recoverable state must configure: $state")
        }
        for (state in states.drop(11)) {
            assertFalse(canConfigureFocus(state, wired = true), "unsupported/runtime-missing must stay status-only: $state")
        }
    }

    @Test
    fun enabledHostCanAlwaysBeDisabledButEnableIsGated() {
        val offHost = FocusHostUi(supported = true, enabled = false)
        val enabledHost = FocusHostUi(supported = false, enabled = true)
        val unsupportedHost = FocusHostUi(supported = false, enabled = false)
        val ready = FeatureState.Ready("NPU (QNN)")
        val disabledByUser = FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER)
        val runtimeMissing = FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING)

        // Unwired never toggles, even an enabled host.
        assertFalse(canToggleFocusHost(ready, enabledHost, developerMode = true, wired = false, moduleOn = true, connected = true))
        assertFalse(canToggleFocusHost(null, offHost, developerMode = true, wired = false, moduleOn = true, connected = true))

        // Enabled + wired can always be disabled regardless of module, link, support, developer mode or state.
        for (state in listOf(null, ready, disabledByUser, runtimeMissing, FeatureState.Unknown)) {
            assertTrue(canToggleFocusHost(state, enabledHost, developerMode = false, wired = true, moduleOn = false, connected = false))
            assertTrue(canToggleFocusHost(state, enabledHost, developerMode = true, wired = true, moduleOn = false, connected = false))
        }

        // Enable requires module, connected (linked+ready), support/dev mode and an allowed state.
        assertTrue(canToggleFocusHost(disabledByUser, offHost, developerMode = false, wired = true, moduleOn = true, connected = true))
        assertTrue(canToggleFocusHost(ready, offHost, developerMode = false, wired = true, moduleOn = true, connected = true))
        assertFalse(canToggleFocusHost(FeatureState.Unknown, offHost, developerMode = false, wired = true, moduleOn = true, connected = true))
        assertFalse(canToggleFocusHost(runtimeMissing, offHost, developerMode = true, wired = true, moduleOn = true, connected = true))
        assertFalse(canToggleFocusHost(ready, unsupportedHost, developerMode = false, wired = true, moduleOn = true, connected = true))
        assertTrue(canToggleFocusHost(ready, unsupportedHost, developerMode = true, wired = true, moduleOn = true, connected = true))
        assertFalse(canToggleFocusHost(ready, offHost, developerMode = false, wired = true, moduleOn = false, connected = true))
        assertFalse(canToggleFocusHost(ready, offHost, developerMode = false, wired = true, moduleOn = true, connected = false))
        // Legacy null state keeps enable support with module/connected flags true.
        assertTrue(canToggleFocusHost(null, offHost, developerMode = false, wired = true, moduleOn = true, connected = true))
        assertFalse(canToggleFocusHost(null, unsupportedHost, developerMode = false, wired = true, moduleOn = true, connected = true))
    }

    @Test
    fun connect_error_text_never_echoes_raw_broker_messages() {
        val badCode = ConnectException("bad_code", "bad_code <raw broker text>")
        assertEquals("bad_code", connectErrorTag(badCode))
        val en = connectErrorText(badCode, langRu = false)
        val ru = connectErrorText(badCode, langRu = true)
        assertTrue(en.contains("Invalid or expired", ignoreCase = true), en)
        assertFalse(en.contains("raw broker"), en)
        assertFalse(ru.contains("raw broker"), ru)
        assertTrue(ru.contains("Неверный"), ru)

        val transport = IllegalStateException("https://secret.example/?token=abc")
        assertEquals("IllegalStateException", connectErrorTag(transport))
        val fallback = connectErrorText(transport, langRu = false)
        assertTrue(fallback.contains("IllegalStateException"), fallback)
        assertFalse(fallback.contains("secret.example"), fallback)
        assertFalse(fallback.contains("token=abc"), fallback)

        assertTrue(connectErrorText(ConnectException("bad_token", "raw"), langRu = false).contains("unlinked", ignoreCase = true))
        assertTrue(connectErrorText(ConnectException("timeout", "raw"), langRu = false).contains("did not respond", ignoreCase = true))
        assertTrue(connectErrorText(ConnectException("offline", "raw"), langRu = false).contains("No connection", ignoreCase = true))
    }
}
