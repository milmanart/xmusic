package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import win.milmanart.xmusic.ui.canAutoOfferColdStartGoogleSignIn

class ColdStartPolicyTest {
    private fun releaseGate(
        devExtras: Boolean = false,
        debug: Boolean = false,
        force: Boolean = false,
        probe: Boolean = false,
    ) = isAndroidColdStartEntryAllowed(devExtras, debug, force, probe)

    @Test
    fun releaseColdLaunchAllowsGoogleEntryButDebugAndProbeDoNot() {
        assertTrue(releaseGate(), "release cold launch may auto-offer Google")
        assertFalse(releaseGate(devExtras = true), "debug DEV_EXTRAS stays quiet by default")
        assertFalse(releaseGate(debug = true), "debug build stays quiet by default")
        assertTrue(releaseGate(devExtras = true, debug = true, force = true), "explicit QA force flag works")
        assertFalse(releaseGate(probe = true, force = true), "probe intents never auto-offer")
    }

    @Test
    fun afterLogoutNextColdLaunchCanOfferGoogleAgain() {
        fun allowed(
            entryGate: Boolean = true,
            linked: Boolean = false,
            signedIn: Boolean = false,
            signOutPending: Boolean = false,
            online: Boolean = true,
            blocking: Boolean = false,
        ) = entryGate && canAutoOfferColdStartGoogleSignIn(
            claimAvailable = true,
            capabilitySettled = true,
            blockingModal = blocking,
            connectAllowed = true,
            signInAllowed = true,
            linked = linked,
            signedIn = signedIn,
            signOutPending = signOutPending,
            pickerAvailable = true,
            online = online,
        )
        // Successful logout clears linked + YouTube session and leaves no pending cleanup marker.
        assertTrue(allowed(), "post-logout cold launch must offer Google again")
        assertFalse(allowed(linked = true), "linked Connect does not auto-offer Google picker")
        assertFalse(allowed(signedIn = true), "signed-in YouTube does not auto-offer Google picker")
        assertFalse(allowed(signOutPending = true), "unfinished sign-out cleanup waits instead of offering")
        assertFalse(allowed(online = false), "offline cold launch does not offer")
        assertFalse(allowed(blocking = true), "Focus/update/delete modal defers the picker")
        assertFalse(allowed(entryGate = false), "debug build stays quiet after logout too")
    }

    @Test
    fun signedInStartupConsumesProcessLatchSoSignOutDoesNotReopenPicker() {
        val latch = java.util.concurrent.atomic.AtomicBoolean(false)
        fun decide(linked: Boolean, signedIn: Boolean, offline: Boolean = false): Boolean {
            if (linked || signedIn) {
                latch.compareAndSet(false, true)
                return false
            }
            if (offline) return false
            if (!latch.compareAndSet(false, true)) return false
            return canAutoOfferColdStartGoogleSignIn(
                claimAvailable = true,
                capabilitySettled = true,
                blockingModal = false,
                connectAllowed = true,
                signInAllowed = true,
                linked = linked,
                signedIn = signedIn,
                signOutPending = false,
                pickerAvailable = true,
                online = true,
            )
        }
        assertFalse(decide(linked = true, signedIn = true), "signed-in startup does not offer")
        assertFalse(decide(linked = false, signedIn = false), "same-process sign-out must not re-open picker")
    }
}
