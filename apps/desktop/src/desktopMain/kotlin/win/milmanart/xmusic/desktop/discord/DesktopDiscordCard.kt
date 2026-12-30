package win.milmanart.xmusic.desktop.discord

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.desktop.DesktopGraph
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.Btn
import win.milmanart.xmusic.ui.Card
import win.milmanart.xmusic.ui.LocalShortcutState
import win.milmanart.xmusic.ui.LocalX
import win.milmanart.xmusic.ui.SetRow
import win.milmanart.xmusic.ui.StatusLine
import win.milmanart.xmusic.ui.t
import win.milmanart.xmusic.ui.trackTextInputFocus

/** Card callbacks; separated from the graph so deterministic UI tests can drive the card directly. */
data class DesktopDiscordCardActions(
    val refresh: () -> Unit = {},
    val setEnabled: (Boolean) -> Unit = {},
    val applyClientId: (String) -> Unit = {},
    val setShowInstrumental: (Boolean) -> Unit = {},
    val setKeepCustomStatus: (Boolean) -> Unit = {},
    val setVencordDesired: (Boolean) -> Unit = {},
    val setPhoecordDesired: (Boolean) -> Unit = {},
    val chooseCheckout: () -> Unit = {},
    val clearCheckout: () -> Unit = {},
    val retryRpc: () -> Unit = {},
    val selectPipe: (Int) -> Unit = {},
    val resetPipe: () -> Unit = {},
    val retryPersist: () -> Unit = {},
)

/** Graph-backed wrapper used by DesktopSettingsCard; all work is off the UI thread. */
@Composable
fun DesktopDiscordCard(graph: DesktopGraph) {
    val state by graph.discord.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val actions = remember(graph, scope) {
        DesktopDiscordCardActions(
            refresh = { scope.launch { runCatching { graph.discord.refresh() } } },
            setEnabled = { on ->
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.setEnabled(on) } } }
            },
            applyClientId = { raw ->
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.setClientId(raw) } } }
            },
            setShowInstrumental = { on ->
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.setShowInstrumental(on) } } }
            },
            setKeepCustomStatus = { on ->
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.setKeepCustomStatus(on) } } }
            },
            setVencordDesired = { on ->
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.setVencordFilterDesired(on) } } }
            },
            setPhoecordDesired = { on ->
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.setPhoecordFilterDesired(on) } } }
            },
            chooseCheckout = {
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.chooseVencordCheckout() } } }
            },
            clearCheckout = {
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.clearVencordCheckout() } } }
            },
            retryRpc = { scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.retryRpc() } } } },
            selectPipe = { index ->
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.selectRpcPipe(index) } } }
            },
            resetPipe = {
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.clearRpcPipeSelection() } } }
            },
            retryPersist = {
                scope.launch { withContext(Dispatchers.IO) { runCatching { graph.discord.retryPersist() } } }
            },
        )
    }
    DesktopDiscordCard(state = state, actions = actions)
}

/**
 * Collapsible desktop-only Discord section. Shows honest RPC/filter state without leaking raw paths or secrets.
 * Nothing here performs writes by itself; staging/enable/removal of Vencord is manual-only and PhoeCord stays
 * read-only Tier 1 with `NO_LOCAL_HOOK`.
 */
@Composable
fun DesktopDiscordCard(
    state: DesktopDiscordState,
    actions: DesktopDiscordCardActions = DesktopDiscordCardActions(),
    initiallyExpanded: Boolean = false,
) {
    val x = LocalX.current
    val shortcuts = LocalShortcutState.current
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    LaunchedEffect(expanded, state.runtimeAvailable) {
        if (expanded && state.runtimeAvailable) actions.refresh()
    }
    Card(tr("Discord", "Discord")) {
        Row(
            Modifier.fillMaxWidth()
                .clickable { expanded = !expanded }
                .testTag("desktop-discord-section-toggle")
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(if (expanded) "▾" else "▸", style = t(16, FontWeight.SemiBold, x.onSurfaceVariant))
            Column(Modifier.weight(1f)) {
                Text(tr("Presence и фильтры активностей", "Presence and activity filters"), style = t(14, FontWeight.SemiBold))
                Text(
                    tr(
                        "Rich Presence по умолчанию выключен; фильтры требуют ручной сборки Vencord.",
                        "Rich Presence is off by default; filters require manual Vencord builds.",
                    ),
                    style = t(12, color = x.onSurfaceVariant),
                )
            }
        }
        if (!expanded) return@Card

        if (!state.runtimeAvailable) {
            val message = when (state.availability) {
                DesktopDiscordAvailability.SMOKE ->
                    tr(
                        "Интеграция Discord отключена в режиме smoke.",
                        "Discord integration is disabled in smoke mode.",
                    )
                DesktopDiscordAvailability.UNSUPPORTED_PLATFORM ->
                    tr(
                        "Интеграция Discord доступна только в Windows.",
                        "Discord integration is available on Windows only.",
                    )
                else ->
                    tr(
                        "Интеграция Discord недоступна в этом запуске.",
                        "Discord integration is unavailable in this run.",
                    )
            }
            TaggedStatus("desktop-discord-unavailable", message)
            return@Card
        }

        Spacer(Modifier.height(8.dp))
        val switchColors = SwitchDefaults.colors(
            checkedThumbColor = x.bg,
            checkedTrackColor = x.primary,
            uncheckedThumbColor = x.outline,
            uncheckedTrackColor = x.surfaceContainerHigh,
            uncheckedBorderColor = x.outlineVariant,
        )

        // ---- Opt-in RPC ----
        SetRow(
            tr("Rich Presence (Discord RPC)", "Rich Presence (Discord RPC)"),
            tr(
                "Отправляет только вашу локальную активность прослушивания xMusic. По умолчанию выключено.",
                "Publishes only your local xMusic listening activity. Off by default.",
            ),
        ) {
            Switch(
                checked = state.enabled,
                onCheckedChange = { actions.setEnabled(it) },
                colors = switchColors,
                modifier = Modifier.testTag("desktop-discord-enabled"),
            )
        }
        RpcStatusBlock(state, actions)
        Spacer(Modifier.height(8.dp))

        Text(
            tr(
                "ID приложения Discord (пусто — встроенный)",
                "Discord application ID (blank uses bundled)",
            ),
            style = t(13, color = x.onSurfaceVariant),
        )
        Spacer(Modifier.height(6.dp))
        var clientIdText by remember(state.clientIdInput) { mutableStateOf(state.clientIdInput) }
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                .border(1.dp, x.outlineVariant, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            if (clientIdText.isEmpty()) {
                Text("1576693200893120772", style = t(14, color = x.outline))
            }
            BasicTextField(
                value = clientIdText,
                onValueChange = { clientIdText = it },
                singleLine = true,
                textStyle = t(14),
                cursorBrush = SolidColor(x.primary),
                modifier = Modifier.fillMaxWidth()
                    .testTag("desktop-discord-client-id")
                    .trackTextInputFocus("desktop-discord-client-id", shortcuts),
            )
        }
        val localValidation = DiscordPolicy.validatePrefAppId(clientIdText)
        if (!localValidation.ok || !state.clientIdValid) {
            Spacer(Modifier.height(4.dp))
            Text(
                tr(
                    "Некорректный ID: нужен канонический ASCII uint64 (1…18446744073709551615).",
                    "Invalid ID: use canonical ASCII uint64 (1…18446744073709551615).",
                ),
                style = t(12, color = x.err),
                modifier = Modifier.testTag("desktop-discord-client-id-warning"),
            )
        } else if (clientIdText.trim().isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                tr(
                    "Пользовательский ID заменит встроенный; фильтр и RPC должны использовать один ID.",
                    "A custom ID replaces the bundled ID; filter and RPC must use the same ID.",
                ),
                style = t(12, color = x.onSurfaceVariant),
                modifier = Modifier.testTag("desktop-discord-client-id-custom-warning"),
            )
        }
        Spacer(Modifier.height(6.dp))
        Btn(
            tr("Применить ID", "Apply ID"),
            icon = null,
            primary = false,
            modifier = Modifier.testTag("desktop-discord-client-id-apply"),
        ) { actions.applyClientId(clientIdText) }

        Spacer(Modifier.height(10.dp))
        SetRow(
            tr("Показывать инструментал", "Show instrumental playback"),
            tr(
                "Сохраняемая настройка; применяется поддерживающими её компонентами.",
                "Stored preference for components that support it.",
            ),
        ) {
            Switch(
                checked = state.showInstrumental,
                onCheckedChange = { actions.setShowInstrumental(it) },
                colors = switchColors,
                modifier = Modifier.testTag("desktop-discord-show-instrumental"),
            )
        }
        SetRow(
            tr("Сохранять свой статус", "Keep custom status"),
            tr(
                "Сохраняет ваш Custom Status. Строгое скрытие статуса из локального списка может быть недоступно.",
                "Keeps your Custom Status. Strict local-list suppression may be unavailable on some clients.",
            ),
        ) {
            Switch(
                checked = state.keepCustomStatus,
                onCheckedChange = { actions.setKeepCustomStatus(it) },
                colors = switchColors,
                modifier = Modifier.testTag("desktop-discord-keep-custom-status"),
            )
        }

        // ---- Filters ----
        Spacer(Modifier.height(12.dp))
        Text(tr("Фильтры активностей", "Activity filters"), style = t(15, FontWeight.SemiBold))
        Spacer(Modifier.height(4.dp))
        StatusLine(
            tr(
                "Фильтры независимы от RPC. Выбор ниже сохраняется только как пожелание и не запускает установку или запись.",
                "Filters are independent of RPC. The choice below is stored as a preference only and never triggers installs or writes.",
            ),
        )
        SetRow(
            tr("Vencord: оставлять только xMusic", "Vencord: keep only xMusic"),
            tr(
                "Только пожелание. xMusic не запускает git/pnpm и не меняет Vencord settings.json.",
                "Preference only. xMusic never runs git/pnpm or writes Vencord settings.json.",
            ),
        ) {
            Switch(
                checked = state.vencordFilterDesired,
                onCheckedChange = { actions.setVencordDesired(it) },
                colors = switchColors,
                modifier = Modifier.testTag("desktop-discord-vencord-desired"),
            )
        }
        SetRow(
            tr("PhoeCord: оставлять только xMusic", "PhoeCord: keep only xMusic"),
            tr(
                "Только пожелание. PhoeCord остаётся Tier 1 (только чтение, NO_LOCAL_HOOK).",
                "Preference only. PhoeCord stays Tier 1 (read-only, NO_LOCAL_HOOK).",
            ),
        ) {
            Switch(
                checked = state.phoecordFilterDesired,
                onCheckedChange = { actions.setPhoecordDesired(it) },
                colors = switchColors,
                modifier = Modifier.testTag("desktop-discord-phoecord-desired"),
            )
        }

        Spacer(Modifier.height(10.dp))
        Text(tr("Исходники Vencord", "Vencord source checkout"), style = t(15, FontWeight.SemiBold))
        Spacer(Modifier.height(4.dp))
        Text(
            tr("Выбранный каталог: ", "Selected checkout: ") +
                (state.checkoutDisplayName ?: tr("не выбран", "not selected")),
            style = t(13, color = x.onSurfaceVariant),
            modifier = Modifier.testTag("desktop-discord-checkout-name"),
        )
        if (state.checkoutBlocked) {
            TaggedStatus(
                "desktop-discord-checkout-blocked",
                tr(
                    "Сохранённая настройка Vencord повреждена или недоступна (BLOCKED). Выберите исходники заново или очистите настройку.",
                    "The saved Vencord checkout setting is corrupt or unreadable (BLOCKED). Choose the checkout again or clear the setting.",
                ),
            )
        } else if (state.checkoutSessionOnly) {
            TaggedStatus(
                "desktop-discord-checkout-session-only",
                tr(
                    "Путь к Vencord используется только в этом сеансе: сохранить защищённую настройку не удалось.",
                    "The Vencord checkout is used for this session only: the protected setting could not be saved.",
                ),
            )
        }
        if (state.checkoutError != null && !state.checkoutBlocked && !state.checkoutSessionOnly) {
            TaggedStatus("desktop-discord-checkout-error", checkoutErrorLabel(state.checkoutError))
        }
        state.checkoutInvalidReason?.let { reason ->
            Spacer(Modifier.height(4.dp))
            Text(
                tr("Папка исходников отклонена: ", "Checkout rejected: ") + reason,
                style = t(12, color = x.err),
                modifier = Modifier.testTag("desktop-discord-checkout-rejected"),
            )
        }
        Spacer(Modifier.height(6.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Btn(
                tr("Выбрать исходники", "Choose checkout"),
                icon = null,
                primary = false,
                modifier = Modifier.testTag("desktop-discord-checkout-choose"),
            ) { actions.chooseCheckout() }
            Btn(
                tr("Очистить путь", "Clear checkout"),
                icon = null,
                primary = false,
                enabled = state.checkoutDisplayName != null || state.checkoutBlocked,
                modifier = Modifier.testTag("desktop-discord-checkout-clear"),
            ) { actions.clearCheckout() }
        }
        Spacer(Modifier.height(6.dp))
        TaggedStatus(
            "desktop-discord-manual-steps",
            tr(
                "Ручная сборка: после копирования исходников закройте Discord, выполните pnpm build и при необходимости pnpm inject, включите XMusicOnlyPresence в Vencord Plugins и перезапустите Discord. xMusic никогда не выполняет эти команды сам.",
                "Manual build: after staging the source, close Discord, run pnpm build and pnpm inject if needed, enable XMusicOnlyPresence in Vencord Plugins and restart Discord. xMusic never runs these commands itself.",
            ),
        )
        TaggedStatus(
            "desktop-discord-risk",
            tr(
                "Vencord требует сборки из исходников и ручного pnpm build/inject. Vencord и PhoeCord — сторонние модификации клиента, не одобренные Discord; их использование может нарушать Discord Terms of Service и создавать риск для аккаунта. xMusic не обещает официального одобрения или гарантированной невидимости.",
                "Vencord requires a source build and manual pnpm build/inject. Vencord and PhoeCord are third-party client modifications not approved by Discord; using them may violate Discord Terms of Service and puts your account at risk. xMusic never claims official approval or guaranteed invisibility.",
            ),
        )
        TaggedStatus(
            "desktop-discord-phoecord-notice",
            tr(
                "PhoeCord: NO_LOCAL_HOOK — доступны только чтение инвентаря и безопасный статус. xMusic не устанавливает Gateway-фильтр, не меняет конфигурацию PhoeCord и не удаляет автоматически существующие legacy-плагины.",
                "PhoeCord: NO_LOCAL_HOOK — only read-only inventory and safe status are available. xMusic does not install a Gateway-frame filter, modify PhoeCord config or automatically delete existing legacy plugins.",
            ),
        )

        // ---- Inventory & status ----
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(tr("Инвентаризация Discord", "Discord inventory"), style = t(15, FontWeight.SemiBold))
                Text(
                    if (state.scanning) tr("Сканирование…", "Scanning…")
                    else when (state.inventory?.completeness) {
                        DiscordCompleteness.COMPLETE -> tr("Проверено полностью", "Scan complete")
                        DiscordCompleteness.PARTIAL -> tr("Проверено частично", "Scan partial")
                        null -> tr("Ещё не обновлялось", "Not refreshed yet")
                    },
                    style = t(12, color = x.onSurfaceVariant),
                    modifier = Modifier.testTag("desktop-discord-scan-status"),
                )
            }
            Btn(
                tr("Обновить", "Refresh"),
                icon = null,
                primary = false,
                enabled = !state.scanning,
                modifier = Modifier.testTag("desktop-discord-refresh"),
            ) { actions.refresh() }
        }
        state.lastError?.let { error ->
            Spacer(Modifier.height(4.dp))
            Text(
                tr("Последняя ошибка: ", "Last error: ") + error,
                style = t(12, color = x.err),
                modifier = Modifier.testTag("desktop-discord-last-error"),
            )
        }

        val inventory = state.inventory
        val nowMono = rememberDiscordNowMono(state.inventoryCheckedAtMonoMs)
        val inventoryStale = discordInventoryStale(state, nowMono)
        if (inventory != null) {
            inventory.checkedAtUtcMs.takeIf { it > 0L }?.let { checked ->
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("Последняя проверка: ", "Last check: ") + discordLastCheckLabel(checked),
                    style = t(12, color = x.onSurfaceVariant),
                    modifier = Modifier.testTag("desktop-discord-inventory-last-check"),
                )
            }
            if (inventoryStale) {
                TaggedStatus(
                    "desktop-discord-stale-badge",
                    tr("Данные устарели (старше 30 с); живые факты понижены до UNKNOWN.", "Inventory stale (older than 30s); live facts downgraded to UNKNOWN."),
                )
            }
            Spacer(Modifier.height(8.dp))
            val hostsById = remember(inventory) { inventory.hosts.associateBy { it.id } }
            Text(
                tr("Каналы (pipe): ", "Pipes: ") +
                    inventory.pipes.joinToString(", ") { it.index.toString() }.ifEmpty { "—" },
                style = t(12, color = x.onSurfaceVariant),
                modifier = Modifier.testTag("desktop-discord-pipes"),
            )
            Text(tr("Хосты", "Hosts"), style = t(13, FontWeight.SemiBold))
            if (inventory.hosts.isEmpty()) {
                Text(tr("Хосты Discord не обнаружены.", "No Discord hosts detected."), style = t(12, color = x.onSurfaceVariant))
            } else {
                inventory.hosts.forEach { host ->
                    val running = if (inventoryStale) DiscordFact.UNKNOWN else host.running
                    val candidate = if (!host.verified) " · " + tr("кандидат", "candidate") else ""
                    Text(
                        "• ${discordHostLabel(host)} (${host.generation}) · " +
                            tr("запущен", "running") + ": " + discordFactLabel(running) +
                            " · ${host.evidence}$candidate",
                        style = t(12, color = x.onSurfaceVariant),
                    )
                }
            }
            if (inventory.loaders.isNotEmpty()) {
                Text(tr("Загрузчики", "Loaders"), style = t(13, FontWeight.SemiBold))
                inventory.loaders.forEach { loader ->
                    val active = if (inventoryStale) DiscordFact.UNKNOWN else loader.active
                    Text(
                        "• ${loader.kind} · ${loader.build ?: "?"} · " +
                            tr("активен", "active") + ": " + discordFactLabel(active),
                        style = t(12, color = x.onSurfaceVariant),
                    )
                }
            }
            if (inventory.bindings.isNotEmpty()) {
                Text(tr("Привязки фильтров", "Filter bindings"), style = t(13, FontWeight.SemiBold))
                inventory.bindings.forEach { binding ->
                    val hostLabel = binding.hostId?.let { id -> hostsById[id]?.let(::discordHostLabel) ?: id }
                        ?: tr("без хоста", "unassigned")
                    val loaderKind = binding.loaderId.substringBefore(':').uppercase()
                    val targetLabel = when {
                        binding.loaderId.startsWith("vencord") -> state.checkoutDisplayName ?: "Vencord"
                        binding.loaderId.startsWith("phoecord") -> "PhoeCord"
                        else -> loaderKind
                    }
                    val reason = binding.reason?.let { " · $it" } ?: ""
                    val loaded = if (inventoryStale) DiscordFact.UNKNOWN else binding.loaded
                    Text(
                        "• $hostLabel · $loaderKind · " +
                            tr("цель", "target") + ": $targetLabel · ${binding.compatibility} · " +
                            tr("плагин", "plugin") + ": " + discordPluginLabel(binding.plugin) +
                            " · " + tr("включён", "enabled") + ": " + discordFactLabel(binding.enabled) +
                            " · " + tr("загружен", "loaded") + ": " + discordFactLabel(loaded) +
                            " · " + tr("покрытие", "coverage") + ": " + discordCoverageLabel(binding.coverage) +
                            reason,
                        style = t(12, color = x.onSurfaceVariant),
                    )
                }
            }
            if (inventory.issues.isNotEmpty()) {
                Text(tr("Предупреждения", "Warnings"), style = t(13, FontWeight.SemiBold))
                inventory.issues.forEach { issue ->
                    Text(
                        "• ${discordIssueLabel(issue.code)}",
                        style = t(12, color = x.onSurfaceVariant),
                    )
                }
            }
        }

        state.vencordStatus?.let { status ->
            Spacer(Modifier.height(6.dp))
            val builtText = if (status.built) "yes" else "no"
            val ignoreText = if (status.ignoreActivitiesEnabled) "yes" else "no"
            val statusLine = buildString {
                append("Vencord: ").append(discordPluginLabel(status.state))
                append(" · built=").append(builtText)
                append(" · enabled=").append(discordFactLabel(status.enabled))
                append(" · IgnoreActivities=").append(ignoreText)
                status.reason?.let { append(" · ").append(it) }
            }
            Text(
                statusLine,
                style = t(12, color = x.onSurfaceVariant),
                modifier = Modifier.testTag("desktop-discord-vencord-status"),
            )
            val configuredId = status.allowedAppId
            if (configuredId != null) {
                if (state.effectiveClientId != null) {
                    val configured = DiscordPolicy.resolvePolicy(configuredId, status.keepCustomStatus)
                    if (!configured.validId) {
                        Text(
                            tr(
                                "ID в Vencord не удалось подтвердить — проверьте настройки Vencord вручную.",
                                "The ID configured in Vencord could not be verified — check Vencord settings manually.",
                            ),
                            style = t(12, color = x.err),
                            modifier = Modifier.testTag("desktop-discord-vencord-id-unverified"),
                        )
                    } else if (configured.effectiveId != state.effectiveClientId) {
                        Text(
                            tr(
                                "ID в Vencord отличается от эффективного ID xMusic — обновите его вручную в Vencord.",
                                "The ID configured in Vencord differs from xMusic's effective ID — update it manually in Vencord.",
                            ),
                            style = t(12, color = x.err),
                            modifier = Modifier.testTag("desktop-discord-vencord-id-mismatch"),
                        )
                    }
                }
            } else if (status.state != DiscordPluginState.ABSENT && status.state != DiscordPluginState.UNKNOWN) {
                Text(
                    tr(
                        "ID в Vencord не указан — проверьте настройки Vencord вручную.",
                        "No ID is configured in Vencord — check Vencord settings manually.",
                    ),
                    style = t(12, color = x.err),
                    modifier = Modifier.testTag("desktop-discord-vencord-id-unverified"),
                )
            }
            if (status.keepCustomStatus != null && status.keepCustomStatus != state.keepCustomStatus) {
                Text(
                    tr(
                        "Настройка Custom Status в Vencord отличается от xMusic.",
                        "Vencord's Custom Status setting differs from xMusic.",
                    ),
                    style = t(12, color = x.err),
                    modifier = Modifier.testTag("desktop-discord-vencord-custom-status-mismatch"),
                )
            }
        }
        if (state.rpcIdPolicyBlocked) {
            TaggedStatus(
                "desktop-discord-rpc-id-blocked",
                tr(
                    "Публикация RPC остановлена: выбранный ID несовместим с активным фильтром Vencord.",
                    "RPC publishing is paused: the selected ID is incompatible with the active Vencord filter.",
                ),
            )
        }
        state.phoecordStatus?.let { status ->
            val phoeLine = "PhoeCord: ${discordPluginLabel(status.pluginState)}" +
                " · enabled=${discordFactLabel(status.enabled)}" +
                " · coverage=UNSUPPORTED" +
                " · ${status.reason ?: "NO_LOCAL_HOOK"}"
            Text(
                phoeLine,
                style = t(12, color = x.onSurfaceVariant),
                modifier = Modifier.testTag("desktop-discord-phoecord-status"),
            )
        }

        if (discordHasOverlapWarning(state)) {
            TaggedStatus(
                "desktop-discord-overlap-warning",
                tr(
                    "OVERLAPPING_FILTERS: несколько фильтров или IgnoreActivities активны на одном хосте; xMusic не отключает чужие плагины. Проверьте, что IgnoreActivities не скрывает xMusic.",
                    "OVERLAPPING_FILTERS: multiple filters or IgnoreActivities are active on one host; xMusic never disables other plugins. Check that IgnoreActivities does not hide xMusic.",
                ),
            )
        }
        discordSharedScopes(state.inventory).forEach { scope ->
            TaggedStatus(
                "desktop-discord-shared-scope-warning",
                tr("Общая область действия", "Shared scope") +
                    " (${scope.loaderKind}): ${scope.hosts.joinToString(", ")} — " +
                    tr("одна цель затрагивает все перечисленные каналы.", "one destination affects every listed channel."),
            )
        }
    }
}

@Composable
private fun RpcStatusBlock(state: DesktopDiscordState, actions: DesktopDiscordCardActions) {
    val x = LocalX.current
    val effective = state.rpcEffectiveClientId ?: state.effectiveClientId ?: "—"
    Spacer(Modifier.height(6.dp))
    Text(
        tr("Статус RPC: ", "RPC status: ") + discordRpcStatusLabel(state.rpcStatus),
        style = t(13, color = x.onSurfaceVariant),
        modifier = Modifier.testTag("desktop-discord-rpc-status"),
    )
    Text(
        tr("Канал (pipe): ", "Pipe: ") + (state.rpcPipeIndex?.toString() ?: "—"),
        style = t(13, color = x.onSurfaceVariant),
        modifier = Modifier.testTag("desktop-discord-rpc-pipe"),
    )
    state.selectedRpcPipeIndex?.let { selected ->
        Text(
            tr("Выбранный канал (только сеанс): ", "Selected pipe (session only): ") + selected,
            style = t(12, color = x.onSurfaceVariant),
            modifier = Modifier.testTag("desktop-discord-rpc-selected-pipe"),
        )
    }
    Text(
        tr("Эффективный ID: ", "Effective ID: ") + effective,
        style = t(13, color = x.onSurfaceVariant),
        modifier = Modifier.testTag("desktop-discord-rpc-effective-id"),
    )
    if (state.enabledPersistFailed) {
        TaggedStatus(
            "desktop-discord-enabled-unsaved",
            tr(
                "Настройка RPC не сохранена на диск. Повторите сохранение, иначе после перезапуска может восстановиться прежнее состояние.",
                "The RPC setting could not be saved to disk. Retry saving or a previous state may return after restart.",
            ),
        )
        Spacer(Modifier.height(4.dp))
        Btn(
            tr("Повторить сохранение", "Retry saving"),
            icon = null,
            primary = false,
            modifier = Modifier.testTag("desktop-discord-retry-persist"),
        ) { actions.retryPersist() }
    }
    val pipes = state.inventory?.pipes?.map { it.index }.orEmpty()
    val routingAmbiguous = pipes.size > 1 || state.rpcStatus == DiscordRpcStatus.CHOOSE_PIPE
    if (routingAmbiguous || state.selectedRpcPipeIndex != null) {
        if (routingAmbiguous) {
            TaggedStatus(
                "desktop-discord-routing-warning",
                tr(
                    "Несколько каналов Discord: аккаунт получателя определить нельзя. Выберите точный канал для этого сеанса.",
                    "Multiple Discord pipes: the receiving account cannot be inferred. Choose an exact pipe for this session.",
                ),
            )
        }
        if (pipes.isNotEmpty() || state.selectedRpcPipeIndex != null) {
            Spacer(Modifier.height(4.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pipes.forEach { index ->
                    Btn(
                        tr("Канал ", "Pipe ") + index,
                        icon = null,
                        primary = state.selectedRpcPipeIndex == index,
                        modifier = Modifier.testTag("desktop-discord-pipe-option-$index"),
                    ) { actions.selectPipe(index) }
                }
                if (state.selectedRpcPipeIndex != null) {
                    Btn(
                        tr("Автовыбор", "Reset to automatic"),
                        icon = null,
                        primary = false,
                        modifier = Modifier.testTag("desktop-discord-pipe-reset"),
                    ) { actions.resetPipe() }
                }
            }
        }
    }
    val retryable = state.rpcStatus in RETRYABLE_RPC_STATUSES || state.lastError == "RPC_INIT_FAILED"
    if (state.enabled && retryable) {
        Spacer(Modifier.height(6.dp))
        Btn(
            tr("Повторить RPC", "Retry RPC"),
            icon = null,
            primary = false,
            modifier = Modifier.testTag("desktop-discord-rpc-retry"),
        ) { actions.retryRpc() }
    }
}

@Composable
private fun rememberDiscordNowMono(checkedAtMonoMs: Long?): Long {
    var now by remember { mutableStateOf(discordMonoMs()) }
    LaunchedEffect(checkedAtMonoMs) {
        now = discordMonoMs()
        val checked = checkedAtMonoMs
        if (checked != null) {
            val remaining = 30_000L - (now - checked)
            if (remaining > 0L) {
                delay(remaining)
                now = discordMonoMs()
            }
        }
    }
    return now
}

internal fun discordMonoMs(): Long = System.nanoTime() / 1_000_000L

internal fun discordInventoryStale(state: DesktopDiscordState, nowMonoMs: Long, maxAgeMs: Long = 30_000L): Boolean {
    val inventory = state.inventory ?: return false
    val checkedMono = state.inventoryCheckedAtMonoMs
    if (checkedMono != null) return nowMonoMs - checkedMono > maxAgeMs
    if (inventory.checkedAtUtcMs <= 0L) return false
    return kotlin.math.abs(System.currentTimeMillis() - inventory.checkedAtUtcMs) > maxAgeMs
}

internal fun discordLastCheckLabel(checkedAtUtcMs: Long): String = try {
    java.time.Instant.ofEpochMilli(checkedAtUtcMs)
        .atOffset(java.time.ZoneOffset.UTC)
        .toLocalTime()
        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        .toString() + " UTC"
} catch (_: Throwable) {
    "—"
}

@Composable
private fun TaggedStatus(tag: String, text: String) {
    Box(Modifier.fillMaxWidth().testTag(tag)) {
        StatusLine(text)
    }
}

private val RETRYABLE_RPC_STATUSES = setOf(
    DiscordRpcStatus.NO_PIPE,
    DiscordRpcStatus.CHOOSE_PIPE,
    DiscordRpcStatus.PEER_UNKNOWN,
    DiscordRpcStatus.TIMEOUT,
    DiscordRpcStatus.REJECTED,
)

internal data class DiscordSharedScope(val loaderKind: String, val hosts: List<String>)

internal fun discordHasOverlapWarning(state: DesktopDiscordState): Boolean =
    state.inventory?.issues?.any { it.code == "OVERLAPPING_FILTERS" } == true ||
        state.vencordStatus?.ignoreActivitiesEnabled == true

internal fun discordSharedScopes(inventory: DiscordInventory?): List<DiscordSharedScope> {
    if (inventory == null) return emptyList()
    val hostsById = inventory.hosts.associateBy { it.id }
    val loadersById = inventory.loaders.associateBy { it.id }
    return inventory.bindings
        .filter { it.hostId != null && it.targetId.isNotBlank() }
        .groupBy { it.targetId }
        .mapNotNull { (_, rows) ->
            val hostIds = rows.mapNotNull { it.hostId }.distinct()
            if (hostIds.size <= 1) return@mapNotNull null
            val loaderId = rows.first().loaderId
            val kind = loadersById[loaderId]?.kind ?: loaderId.substringBefore(':').uppercase()
            val labels = hostIds.map { id ->
                val host = hostsById[id]
                Triple(
                    if (host != null) discordChannelRank(host.channel) else 99,
                    host?.build.orEmpty(),
                    host?.let(::discordHostLabel) ?: id,
                )
            }.sortedWith(compareBy({ it.first }, { it.second }, { it.third })).map { it.third }
            DiscordSharedScope(kind, labels)
        }
}

private fun discordChannelRank(channel: DiscordChannel): Int = when (channel) {
    DiscordChannel.STABLE -> 0
    DiscordChannel.PTB -> 1
    DiscordChannel.CANARY -> 2
    DiscordChannel.OTHER -> 3
}

internal fun discordHostLabel(host: DiscordHost): String {
    val channel = when (host.channel) {
        DiscordChannel.STABLE -> "Stable"
        DiscordChannel.PTB -> "PTB"
        DiscordChannel.CANARY -> "Canary"
        DiscordChannel.OTHER -> tr("Другой", "Other")
    }
    return "$channel ${host.build}"
}

internal fun discordRpcStatusLabel(status: DiscordRpcStatus): String = when (status) {
    DiscordRpcStatus.OFF -> "OFF"
    DiscordRpcStatus.INVALID_ID -> "INVALID_ID"
    DiscordRpcStatus.NO_PIPE -> "NO_PIPE"
    DiscordRpcStatus.CHOOSE_PIPE -> "CHOOSE_PIPE"
    DiscordRpcStatus.CONNECTING -> "CONNECTING"
    DiscordRpcStatus.CONNECTED -> "CONNECTED"
    DiscordRpcStatus.SENT -> "SENT"
    DiscordRpcStatus.CLEARED -> "CLEARED"
    DiscordRpcStatus.PEER_UNKNOWN -> "PEER_UNKNOWN"
    DiscordRpcStatus.TIMEOUT -> "TIMEOUT"
    DiscordRpcStatus.REJECTED -> "REJECTED"
}

internal fun discordPluginLabel(state: DiscordPluginState): String = state.name

internal fun discordCoverageLabel(coverage: DiscordFilterCoverage): String = coverage.name

internal fun discordFactLabel(fact: DiscordFact): String = fact.name

internal fun discordIssueLabel(code: String): String = when (code) {
    "OVERLAPPING_FILTERS" -> "OVERLAPPING_FILTERS: " + tr(
        "несколько активных фильтров на одном хосте; проверьте IgnoreActivities.",
        "multiple active filters on one host; check IgnoreActivities.",
    )
    "VENCORD_CHECKOUT_INVALID" -> "VENCORD_CHECKOUT_INVALID: " + tr(
        "выбранная папка исходников Vencord не прошла проверку.",
        "the selected Vencord checkout failed validation.",
    )
    "CONFIG_INVALID" -> "CONFIG_INVALID: " + tr(
        "не удалось прочитать настройки загрузчика.",
        "loader settings could not be read.",
    )
    "CONFIG_CAP_EXCEEDED" -> "CONFIG_CAP_EXCEEDED: " + tr(
        "файл настроек превысил допустимый размер.",
        "a settings file exceeded the bounded size.",
    )
    "VERSION_CAP_EXCEEDED" -> "VERSION_CAP_EXCEEDED: " + tr(
        "список версий обрезан, инвентарь частичный.",
        "version listing was capped; inventory is partial.",
    )
    "PIPE_CAP_EXCEEDED" -> "PIPE_CAP_EXCEEDED: " + tr(
        "список каналов обрезан, инвентарь частичный.",
        "pipe listing was capped; inventory is partial.",
    )
    "READ_FAILED" -> "READ_FAILED: " + tr(
        "не удалось прочитать локальный файл.",
        "a local file could not be read.",
    )
    "CONFIG_UNSUPPORTED_TOML" -> "CONFIG_UNSUPPORTED_TOML: " + tr(
        "конфигурация PhoeCord не поддерживается парсером.",
        "PhoeCord configuration is not supported by the bounded parser.",
    )
    else -> code
}

internal fun checkoutErrorLabel(error: DiscordCheckoutError): String = when (error) {
    DiscordCheckoutError.SAVED_BLOB_UNREADABLE -> tr(
        "Сохранённый путь к Vencord повреждён или недоступен (BLOCKED).",
        "The saved Vencord checkout setting is corrupt or unreadable (BLOCKED).",
    )
    DiscordCheckoutError.INVALID_CHECKOUT -> tr(
        "Выбранная папка не является корректным исходником Vencord.",
        "The selected directory is not a valid Vencord source checkout.",
    )
    DiscordCheckoutError.PROTECT_FAILED -> tr(
        "Не удалось защитить путь к Vencord; он используется только в этом сеансе.",
        "Could not protect the Vencord checkout path; it is used for this session only.",
    )
    DiscordCheckoutError.WRITE_FAILED -> tr(
        "Не удалось сохранить путь к Vencord; он используется только в этом сеансе.",
        "Could not save the Vencord checkout path; it is used for this session only.",
    )
    DiscordCheckoutError.CLEAR_FAILED -> tr(
        "Не удалось очистить сохранённый путь к Vencord.",
        "Could not clear the saved Vencord checkout path.",
    )
}
