package win.milmanart.xmusic.desktop.discord

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.ui.LocalShortcutState
import win.milmanart.xmusic.ui.ShortcutState
import win.milmanart.xmusic.ui.XTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopDiscordCardUiTest {
    private fun withLang(lang: String, block: () -> Unit) {
        val previous = Lang.current
        try {
            Lang.set(lang)
            block()
        } finally {
            Lang.set(previous)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun cardIsCollapsedByDefaultAndExplicitRefreshExpandsAndCollapses() = withLang("en") {
        var refreshCalls = 0
        runDesktopComposeUiTest(width = 900, height = 1400) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(availability = DesktopDiscordAvailability.AVAILABLE),
                            actions = DesktopDiscordCardActions(refresh = { refreshCalls++ }),
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-section-toggle").assertExists()
            onNodeWithTag("desktop-discord-refresh").assertDoesNotExist()
            onNodeWithTag("desktop-discord-enabled").assertDoesNotExist()
            onNodeWithTag("desktop-discord-checkout-choose").assertDoesNotExist()

            onNodeWithTag("desktop-discord-section-toggle").performClick()
            waitForIdle()
            onNodeWithTag("desktop-discord-refresh").assertExists()
            onNodeWithTag("desktop-discord-enabled").assertExists()
            waitForIdle()
            assertEquals(1, refreshCalls, "expanding the card triggers one scan")
            onNodeWithTag("desktop-discord-refresh").performClick()
            waitForIdle()
            assertEquals(2, refreshCalls)

            onNodeWithTag("desktop-discord-section-toggle").performClick()
            waitForIdle()
            onNodeWithTag("desktop-discord-refresh").assertDoesNotExist()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun togglesAndClientIdValidationAndApplyInvokeCallbacks() = withLang("en") {
        val toggled = ArrayList<String>()
        val applied = ArrayList<String>()
        runDesktopComposeUiTest(width = 900, height = 1500) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                enabled = false,
                                clientIdInput = "",
                                showInstrumental = true,
                                keepCustomStatus = true,
                                vencordFilterDesired = false,
                                phoecordFilterDesired = false,
                            ),
                            actions = DesktopDiscordCardActions(
                                setEnabled = { toggled += "enabled:$it" },
                                setShowInstrumental = { toggled += "instrumental:$it" },
                                setKeepCustomStatus = { toggled += "custom:$it" },
                                setVencordDesired = { toggled += "vencord:$it" },
                                setPhoecordDesired = { toggled += "phoecord:$it" },
                                applyClientId = { applied += it },
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText("RPC status: OFF").assertExists()
            onNodeWithText("Effective ID: 1576693200893120772").assertExists()
            onNodeWithTag("desktop-discord-enabled").performClick()
            onNodeWithTag("desktop-discord-show-instrumental").performClick()
            onNodeWithTag("desktop-discord-keep-custom-status").performClick()
            onNodeWithTag("desktop-discord-vencord-desired").performClick()
            onNodeWithTag("desktop-discord-phoecord-desired").performClick()
            waitForIdle()
            assertEquals(
                listOf(
                    "enabled:true",
                    "instrumental:false",
                    "custom:false",
                    "vencord:true",
                    "phoecord:true",
                ),
                toggled,
            )

            onNodeWithTag("desktop-discord-client-id").performTextInput("0")
            waitForIdle()
            onNodeWithTag("desktop-discord-client-id-warning").assertExists()
            onNodeWithTag("desktop-discord-client-id-apply").performClick()
            waitForIdle()
            assertEquals(listOf("0"), applied)
        }

        // Valid custom ID shows no validation warning, shows the custom-ID notice and effective ID.
        runDesktopComposeUiTest(width = 900, height = 1500) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                enabled = true,
                                clientIdInput = "1234567890123456789",
                                effectiveClientId = "1234567890123456789",
                                rpcEffectiveClientId = "1234567890123456789",
                                rpcStatus = DiscordRpcStatus.SENT,
                                rpcPipeIndex = 0,
                            ),
                            actions = DesktopDiscordCardActions(),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-client-id-warning").assertDoesNotExist()
            onNodeWithTag("desktop-discord-client-id-custom-warning").assertExists()
            onNodeWithText("RPC status: SENT").assertExists()
            onNodeWithText("Pipe: 0").assertExists()
            onNodeWithText("Effective ID: 1234567890123456789").assertExists()
        }

        // Invalid persisted state shows the warning even with an empty local field.
        runDesktopComposeUiTest(width = 900, height = 1500) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                enabled = true,
                                clientIdInput = "01",
                                clientIdValid = false,
                                effectiveClientId = null,
                                rpcStatus = DiscordRpcStatus.INVALID_ID,
                                rpcEffectiveClientId = null,
                                lastError = "INVALID_CLIENT_ID",
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-client-id-warning").assertExists()
            onNodeWithText("RPC status: INVALID_ID").assertExists()
            onNodeWithText("Last error: INVALID_CLIENT_ID").assertExists()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun filtersShowStatusesWarningsRiskAndNeverLeakRawPaths() = withLang("en") {
        val hosts = listOf(
            DiscordHost(
                id = "electron:stable:1.2.3",
                generation = DiscordGeneration.ELECTRON,
                channel = DiscordChannel.STABLE,
                build = "1.2.3",
                installPath = "C:\\S3CR3TPATH\\Discord\\app-1.2.3",
                running = DiscordFact.YES,
                evidence = "layout+exe+app.asar",
            ),
            DiscordHost(
                id = "electron:ptb:2.0.0",
                generation = DiscordGeneration.ELECTRON,
                channel = DiscordChannel.PTB,
                build = "2.0.0",
                installPath = "C:\\S3CR3TPATH\\DiscordPTB\\app-2.0.0",
                running = DiscordFact.NO,
                evidence = "layout+exe+app.asar",
            ),
            DiscordHost(
                id = "phoenix:3.0.0",
                generation = DiscordGeneration.PHOENIX,
                channel = DiscordChannel.OTHER,
                build = "3.0.0",
                installPath = "C:\\S3CR3TPATH\\phoenix-3.0.0",
                running = DiscordFact.YES,
                evidence = "layout+exe",
            ),
        )
        val loaders = listOf(
            DiscordLoader(
                id = "vencord:data",
                kind = "VENCORD",
                build = "installed-data",
                footprint = "C:\\S3CR3TPATH\\Roaming\\Vencord",
                dataId = "vencord",
                active = DiscordFact.UNKNOWN,
            ),
            DiscordLoader(
                id = "phoecord:data",
                kind = "PHOECORD",
                build = "existing",
                footprint = "C:\\S3CR3TPATH\\Roaming\\phoecord",
                dataId = "phoecord",
                active = DiscordFact.UNKNOWN,
            ),
        )
        val bindings = listOf(
            DiscordBinding(
                hostId = "electron:stable:1.2.3",
                loaderId = "vencord:data",
                targetId = "C:\\S3CR3TPATH\\Roaming\\Vencord",
                compatibility = "SOURCE_BUILD_REQUIRED",
                plugin = DiscordPluginState.INSTALLED,
                enabled = DiscordFact.YES,
                loaded = DiscordFact.UNKNOWN,
                coverage = DiscordFilterCoverage.UNSUPPORTED,
                reason = "VENCORD_SOURCE_BUILD_REQUIRED",
            ),
            DiscordBinding(
                hostId = "electron:ptb:2.0.0",
                loaderId = "vencord:data",
                targetId = "C:\\S3CR3TPATH\\Roaming\\Vencord",
                compatibility = "SOURCE_BUILD_REQUIRED",
                plugin = DiscordPluginState.INSTALLED,
                enabled = DiscordFact.YES,
                loaded = DiscordFact.UNKNOWN,
                coverage = DiscordFilterCoverage.UNSUPPORTED,
                reason = "VENCORD_SOURCE_BUILD_REQUIRED",
            ),
            DiscordBinding(
                hostId = "phoenix:3.0.0",
                loaderId = "phoecord:data",
                targetId = "C:\\S3CR3TPATH\\Roaming\\phoecord",
                compatibility = "PHOENIX_PHOECORD",
                plugin = DiscordPluginState.LEGACY,
                enabled = DiscordFact.YES,
                loaded = DiscordFact.UNKNOWN,
                coverage = DiscordFilterCoverage.UNSUPPORTED,
                reason = "NO_LOCAL_HOOK",
            ),
        )
        val inventory = DiscordInventory(
            revision = 7L,
            checkedAtUtcMs = 1_700_000_000_000L,
            durationMs = 5L,
            completeness = DiscordCompleteness.PARTIAL,
            hosts = hosts,
            loaders = loaders,
            bindings = bindings,
            pipes = listOf(DiscordPipe(0), DiscordPipe(2)),
            issues = listOf(
                DiscordIssue("OVERLAPPING_FILTERS", targetId = "electron:stable:1.2.3"),
                DiscordIssue("CONFIG_INVALID", targetId = "C:\\S3CR3TPATH\\Roaming\\Vencord\\settings\\settings.json"),
            ),
        )
        val state = DesktopDiscordState(
            availability = DesktopDiscordAvailability.AVAILABLE,
            enabled = true,
            clientIdInput = "",
            effectiveClientId = DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            rpcEffectiveClientId = DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            rpcStatus = DiscordRpcStatus.SENT,
            rpcPipeIndex = 0,
            inventory = inventory,
            vencordStatus = VencordStatus(
                state = DiscordPluginState.INSTALLED,
                built = true,
                enabled = DiscordFact.YES,
                ignoreActivitiesEnabled = true,
                allowedAppId = "42",
                keepCustomStatus = true,
                reason = null,
            ),
            phoecordStatus = PhoeCordStatus(
                cliPresent = true,
                dataPresent = true,
                pluginState = DiscordPluginState.LEGACY,
                configSupported = true,
                enabled = DiscordFact.YES,
                inPluginsOff = false,
                allowedAppIds = listOf(DiscordPolicy.BUNDLED_XMUSIC_APP_ID),
                keepCustomStatus = true,
                debugLog = false,
            ),
            checkoutDisplayName = "my-vencord-checkout",
            checkoutError = null,
        )

        runDesktopComposeUiTest(width = 900, height = 2400) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(state = state, initiallyExpanded = true)
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Scan partial").assertExists()
            onNodeWithTag("desktop-discord-pipes").assertExists()
            onNodeWithText("Pipes: 0, 2").assertExists()
            onAllNodesWithText("layout+exe+app.asar", substring = true, useUnmergedTree = true).assertCountEquals(2)
            onAllNodesWithText("VENCORD_SOURCE_BUILD_REQUIRED", substring = true, useUnmergedTree = true).assertCountEquals(2)
            onAllNodesWithText("PHOENIX_PHOECORD", substring = true, useUnmergedTree = true).assertCountEquals(1)
            onNodeWithTag("desktop-discord-vencord-status").assertExists()
            onNodeWithText(
                "Vencord: INSTALLED · built=yes · enabled=YES · IgnoreActivities=yes",
                substring = true,
            ).assertExists()
            onNodeWithTag("desktop-discord-vencord-id-mismatch").assertExists()
            onNodeWithTag("desktop-discord-phoecord-status").assertExists()
            onNodeWithTag("desktop-discord-overlap-warning").assertExists()
            onNodeWithText("Shared scope (VENCORD)", substring = true).assertExists()
            onNodeWithText("Stable 1.2.3, PTB 2.0.0", substring = true).assertExists()
            onNodeWithTag("desktop-discord-shared-scope-warning").assertExists()
            onNodeWithTag("desktop-discord-risk").assertExists()
            onNodeWithText("Terms of Service", substring = true).assertExists()
            onNodeWithTag("desktop-discord-manual-steps").assertExists()
            onNodeWithTag("desktop-discord-phoecord-notice").assertExists()
            onNodeWithText("Selected checkout: my-vencord-checkout").assertExists()
            onNodeWithText("Checkout rejected", substring = true).assertDoesNotExist()
            // Raw paths from hosts/loaders/bindings/issues must never be rendered.
            onAllNodesWithText("S3CR3TPATH", substring = true, useUnmergedTree = true).assertCountEquals(0)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun checkoutChooseClearBlockedSessionAndStateHelpers() = withLang("en") {
        var chooseCalls = 0
        var clearCalls = 0
        runDesktopComposeUiTest(width = 900, height = 1500) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                checkoutDisplayName = "my-checkout",
                            ),
                            actions = DesktopDiscordCardActions(
                                chooseCheckout = { chooseCalls++ },
                                clearCheckout = { clearCalls++ },
                                setVencordDesired = {},
                                setPhoecordDesired = {},
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Selected checkout: my-checkout").assertExists()
            onNodeWithTag("desktop-discord-checkout-choose").performClick()
            onNodeWithTag("desktop-discord-checkout-clear").performClick()
            waitForIdle()
            assertEquals(1, chooseCalls)
            assertEquals(1, clearCalls)
            onNodeWithTag("desktop-discord-risk").assertExists()
            onNodeWithTag("desktop-discord-phoecord-notice").assertExists()
        }

        runDesktopComposeUiTest(width = 900, height = 1500) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                checkoutBlocked = true,
                                checkoutError = DiscordCheckoutError.SAVED_BLOB_UNREADABLE,
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-checkout-blocked").assertExists()
            onNodeWithText("Selected checkout: not selected").assertExists()
            onNodeWithTag("desktop-discord-checkout-clear").assertExists()
        }

        runDesktopComposeUiTest(width = 900, height = 1500) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                checkoutDisplayName = "my-checkout",
                                checkoutSessionOnly = true,
                                checkoutError = DiscordCheckoutError.PROTECT_FAILED,
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-checkout-session-only").assertExists()
            onNodeWithText("Selected checkout: my-checkout").assertExists()
        }

        // Pure helper checks for shared-scope and overlap warnings.
        val hosts = listOf(
            DiscordHost("electron:stable:1", DiscordGeneration.ELECTRON, DiscordChannel.STABLE, "1", "", DiscordFact.YES, "x"),
            DiscordHost("electron:ptb:2", DiscordGeneration.ELECTRON, DiscordChannel.PTB, "2", "", DiscordFact.NO, "x"),
        )
        val inv = DiscordInventory(
            revision = 1,
            checkedAtUtcMs = 0,
            durationMs = 0,
            completeness = DiscordCompleteness.COMPLETE,
            hosts = hosts,
            loaders = listOf(DiscordLoader("vencord:data", "VENCORD", "x", "", "vencord", DiscordFact.UNKNOWN)),
            bindings = listOf(
                DiscordBinding("electron:stable:1", "vencord:data", "t", "c", DiscordPluginState.INSTALLED, DiscordFact.YES, DiscordFact.UNKNOWN, DiscordFilterCoverage.UNVERIFIED),
                DiscordBinding("electron:ptb:2", "vencord:data", "t", "c", DiscordPluginState.INSTALLED, DiscordFact.YES, DiscordFact.UNKNOWN, DiscordFilterCoverage.UNVERIFIED),
            ),
        )
        val scopes = discordSharedScopes(inv)
        assertEquals(1, scopes.size)
        assertEquals(listOf("Stable 1", "PTB 2"), scopes.single().hosts)
        assertFalse(discordHasOverlapWarning(DesktopDiscordState(inventory = inv)))
        assertTrue(
            discordHasOverlapWarning(
                DesktopDiscordState(inventory = inv.copy(issues = listOf(DiscordIssue("OVERLAPPING_FILTERS")))),
            ),
        )
        assertTrue(discordHasOverlapWarning(DesktopDiscordState(vencordStatus = VencordStatus(
            DiscordPluginState.INSTALLED, true, DiscordFact.YES, true, null, null,
        ))))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun unavailableSmokeAndPlatformStatesHideAllControls() = withLang("en") {
        val availability = mutableStateOf(DesktopDiscordAvailability.SMOKE)
        runDesktopComposeUiTest(width = 900, height = 900) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(availability = availability.value),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-unavailable").assertIsDisplayed()
            onNodeWithText("Discord integration is disabled in smoke mode.").assertIsDisplayed()
            onNodeWithTag("desktop-discord-refresh").assertDoesNotExist()
            onNodeWithTag("desktop-discord-enabled").assertDoesNotExist()
            onNodeWithTag("desktop-discord-client-id").assertDoesNotExist()
            onNodeWithTag("desktop-discord-checkout-choose").assertDoesNotExist()

            availability.value = DesktopDiscordAvailability.UNSUPPORTED_PLATFORM
            waitForIdle()
            onNodeWithText("Discord integration is available on Windows only.").assertIsDisplayed()
            onNodeWithTag("desktop-discord-refresh").assertDoesNotExist()

            availability.value = DesktopDiscordAvailability.UNAVAILABLE
            waitForIdle()
            onNodeWithText("Discord integration is unavailable in this run.").assertIsDisplayed()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun routingWarningPipeSelectionResetAndRetryAfterInitFailure() = withLang("en") {
        val selected = ArrayList<String>()
        var retries = 0
        var resets = 0
        val inventory = DiscordInventory(
            revision = 2,
            checkedAtUtcMs = 1_700_000_000_000L,
            durationMs = 1,
            completeness = DiscordCompleteness.COMPLETE,
            pipes = listOf(DiscordPipe(0), DiscordPipe(2)),
        )
        runDesktopComposeUiTest(width = 900, height = 2200) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                enabled = true,
                                rpcStatus = DiscordRpcStatus.CHOOSE_PIPE,
                                inventory = inventory,
                                selectedRpcPipeIndex = 2,
                            ),
                            actions = DesktopDiscordCardActions(
                                selectPipe = { selected += "select:$it" },
                                resetPipe = {
                                    resets++
                                    selected += "reset"
                                },
                                retryRpc = { retries++ },
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-routing-warning").assertExists()
            onNodeWithText("Selected pipe (session only): 2").assertExists()
            onNodeWithTag("desktop-discord-pipe-option-0").performClick()
            onNodeWithTag("desktop-discord-pipe-option-2").performClick()
            onNodeWithTag("desktop-discord-pipe-reset").performClick()
            onNodeWithTag("desktop-discord-rpc-retry").performClick()
            waitForIdle()
            assertEquals(listOf("select:0", "select:2", "reset"), selected)
            assertEquals(1, resets)
            assertEquals(1, retries)
        }

        runDesktopComposeUiTest(width = 900, height = 1800) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                enabled = true,
                                rpcStatus = DiscordRpcStatus.OFF,
                                lastError = "RPC_INIT_FAILED",
                                enabledPersistFailed = true,
                            ),
                            actions = DesktopDiscordCardActions(
                                retryRpc = { retries++ },
                                retryPersist = { resets++ },
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-rpc-retry").assertExists()
            onNodeWithTag("desktop-discord-enabled-unsaved").assertExists()
            onNodeWithTag("desktop-discord-retry-persist").performClick()
            onNodeWithTag("desktop-discord-rpc-retry").performClick()
            waitForIdle()
            assertEquals(2, retries)
            assertEquals(2, resets)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun staleInventoryShowsLastCheckBadgeAndDowngradesLiveFacts() = withLang("en") {
        val inventory = DiscordInventory(
            revision = 3,
            checkedAtUtcMs = 1_700_000_000_000L,
            durationMs = 1,
            completeness = DiscordCompleteness.COMPLETE,
            hosts = listOf(
                DiscordHost(
                    id = "electron:stable:1.0.0",
                    generation = DiscordGeneration.ELECTRON,
                    channel = DiscordChannel.STABLE,
                    build = "1.0.0",
                    installPath = "",
                    running = DiscordFact.YES,
                    evidence = "layout+exe+app.asar",
                    verified = false,
                ),
            ),
            loaders = listOf(DiscordLoader("vencord:data", "VENCORD", "installed-data", "", "vencord", DiscordFact.YES)),
            bindings = listOf(
                DiscordBinding(
                    hostId = "electron:stable:1.0.0",
                    loaderId = "vencord:data",
                    targetId = "vencord:data",
                    compatibility = "SOURCE_BUILD_REQUIRED",
                    plugin = DiscordPluginState.INSTALLED,
                    enabled = DiscordFact.YES,
                    loaded = DiscordFact.YES,
                    coverage = DiscordFilterCoverage.UNSUPPORTED,
                ),
            ),
        )
        runDesktopComposeUiTest(width = 900, height = 2200) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                inventory = inventory,
                                inventoryCheckedAtMonoMs = 0L,
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-inventory-last-check").assertExists()
            onNodeWithTag("desktop-discord-stale-badge").assertExists()
            onNodeWithText("running: UNKNOWN", substring = true).assertExists()
            onNodeWithText("active: UNKNOWN", substring = true).assertExists()
            onNodeWithText("loaded: UNKNOWN", substring = true).assertExists()
            onNodeWithText("candidate", substring = true).assertExists()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun vencordUnverifiedIdAndCustomStatusMismatchAreShown() = withLang("en") {
        runDesktopComposeUiTest(width = 900, height = 1800) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        DesktopDiscordCard(
                            state = DesktopDiscordState(
                                availability = DesktopDiscordAvailability.AVAILABLE,
                                enabled = true,
                                keepCustomStatus = true,
                                effectiveClientId = "42",
                                vencordStatus = VencordStatus(
                                    state = DiscordPluginState.INSTALLED,
                                    built = true,
                                    enabled = DiscordFact.YES,
                                    ignoreActivitiesEnabled = false,
                                    allowedAppId = null,
                                    keepCustomStatus = false,
                                    reason = null,
                                ),
                            ),
                            initiallyExpanded = true,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop-discord-vencord-id-unverified").assertExists()
            onNodeWithTag("desktop-discord-vencord-custom-status-mismatch").assertExists()
        }
    }
}
