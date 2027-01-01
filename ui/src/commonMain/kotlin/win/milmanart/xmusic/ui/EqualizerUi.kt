package win.milmanart.xmusic.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.dsp.EqBands
import win.milmanart.xmusic.audio.dsp.EqPresets
import win.milmanart.xmusic.audio.dsp.EqProfile
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.tr
import kotlin.math.abs
import kotlin.math.roundToInt

private const val EQ_BAND_COUNT = 10
private const val EQ_NARROW_WIDTH_DP = 380f
private const val EQ_BAND_WIDTH_NARROW_DP = 42f
private const val EQ_FADER_HEIGHT_DP = 160f
private const val EQ_LABEL_ROW_HEIGHT_DP = 24f
private const val EQ_THUMB_PAD_DP = 10f

/**
 * 10-band graphic equalizer card. Design agreed with Neon: compact vertical faders with a response curve,
 * one-line scrollable preset strip, reset in the header, responsive narrow layout with pinned dB axis and
 * keyboard/pointer/touch accessibility. All existing test tags and host-coalescing semantics are preserved.
 */
@Composable
internal fun DesktopEqualizerCard(audio: DesktopAudioUi, capabilities: CapabilitySnapshot?) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val eqState = capabilities?.get(FeatureKey.EQUALIZER) ?: FeatureState.Unknown
    val eqActive = audio.onEqProfileChange != null &&
        capabilities != null &&
        equalizerDspActive(capabilities) &&
        capabilityIsUsable(capabilities, FeatureKey.AUDIO_ENGINE)
    Card(tr("Эквалайзер", "Equalizer")) {
        if (!eqActive) {
            CapabilityStatusRow(
                title = tr("10-полосный эквалайзер", "10-band equalizer"),
                state = eqState,
                testTag = "capability-EQUALIZER",
            )
            audio.onRetryEq?.let { retry ->
                Spacer(Modifier.height(8.dp))
                Btn(
                    text = tr("Повторить проверку", "Retry check"),
                    icon = null,
                    primary = false,
                    modifier = Modifier.testTag("eq-retry"),
                    onClick = retry,
                )
            }
            return@Card
        }
        var draft by remember { mutableStateOf(audio.eqProfile) }
        var activeDragBand by remember { mutableStateOf<Int?>(null) }
        var awaitingHost by remember { mutableStateOf<EqProfile?>(null) }
        LaunchedEffect(audio.eqProfile, activeDragBand, awaitingHost) {
            val expected = awaitingHost
            when {
                activeDragBand != null -> Unit
                expected != null && audio.eqProfile == expected -> {
                    awaitingHost = null
                    draft = audio.eqProfile
                }
                expected != null -> Unit
                else -> draft = audio.eqProfile
            }
        }
        fun applyLocal(next: EqProfile) {
            if (next == draft) return
            draft = next
            awaitingHost = if (next == audio.eqProfile) null else next
            audio.onEqProfileChange?.invoke(next)
        }
        val gains = draft.gainsDb
        val activeBand = activeDragBand
        val subtitle = when {
            activeBand != null -> {
                val bandGain = gains.getOrElse(activeBand) { 0.0 }
                "${formatEqFrequency(activeBand, langRu)} · ${formatEqDb(bandGain, langRu)}"
            }
            draft.isFlat -> tr("Обход эквалайзера", "Equalizer bypassed")
            else -> tr("Преамп ${formatEqDb(draft.preampDb, langRu)}", "Preamp ${formatEqDb(draft.preampDb, langRu)}")
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                subtitle,
                style = t(12, color = x.onSurfaceVariant),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            EqualizerResetButton(
                enabled = draft.effectivePresetId != EqPresets.FLAT,
                langRu = langRu,
            ) { applyLocal(draft.withPreset(EqPresets.FLAT)) }
        }
        Spacer(Modifier.height(4.dp))
        EqualizerPresetStrip(draft = draft, langRu = langRu) { id ->
            if (id != draft.effectivePresetId) applyLocal(draft.withPreset(id))
        }
        Spacer(Modifier.height(10.dp))
        EqualizerDeck(
            gains = gains,
            isFlat = draft.isFlat,
            langRu = langRu,
            activeBand = activeDragBand,
            onBandChange = { index, raw, drag ->
                val stepped = stepEqGain(raw)
                val current = draft.gainsDb.getOrElse(index) { 0.0 }.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
                if (stepped != current) applyLocal(draft.withBandGain(index, stepped))
            },
            onDragStateChange = { index -> activeDragBand = index },
        )
    }
}

@Composable
private fun EqualizerResetButton(enabled: Boolean, langRu: Boolean, onReset: () -> Unit) {
    val x = LocalX.current
    val pill = RoundedCornerShape(999.dp)
    val fg = if (enabled) x.onSurface else x.outline
    Row(
        Modifier.height(30.dp)
            .clip(pill)
            .background(x.tonalFill)
            .pressable(.97f, enabled = enabled, focusShape = pill, onClick = onReset)
            .padding(horizontal = 12.dp)
            .testTag("eq-reset"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(XIcons.Refresh, null, Modifier.size(15.dp), tint = fg)
        Text(
            tr("Сбросить", "Reset"),
            style = t(12, FontWeight.SemiBold, fg),
            maxLines = 1,
        )
    }
}

@Composable
private fun EqualizerPresetStrip(draft: EqProfile, langRu: Boolean, onSelect: (String) -> Unit) {
    val x = LocalX.current
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val showArrows = LocalWindowLayout.current != WindowLayout.COMPACT
    val order = listOf(EqPresets.FLAT, EqPresets.CUSTOM) +
        EqPresets.all.map { it.id }.filter { it != EqPresets.FLAT }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (showArrows && scroll.value > 0) {
            IconBtn(
                XIcons.ChevronLeft,
                tr("Прокрутить пресеты влево", "Scroll presets left"),
                size = 26.dp,
                iconSize = 16.dp,
            ) { scope.launch { scroll.animateScrollBy(-160f) } }
        }
        Row(
            Modifier.weight(1f)
                .horizontalScroll(scroll)
                .pointerInput(scroll) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Scroll) {
                                val change = event.changes.firstOrNull() ?: continue
                                val delta = change.scrollDelta
                                val horizontalPx = when {
                                    delta.x != 0f -> delta.x * 64f
                                    event.keyboardModifiers.isShiftPressed && delta.y != 0f -> delta.y * 64f
                                    else -> 0f
                                }
                                if (horizontalPx != 0f) {
                                    change.consume()
                                    scope.launch { scroll.scrollBy(horizontalPx) }
                                }
                            }
                        }
                    }
                }
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            order.forEachIndexed { index, id ->
                if (index == 2) {
                    Box(
                        Modifier.padding(horizontal = 2.dp)
                            .width(1.dp).height(16.dp)
                            .background(x.outlineVariant.copy(alpha = 0.55f)),
                    )
                }
                val preset = EqPresets.find(id)
                val title = preset?.title(langRu) ?: tr("Свой", "Custom")
                val isCustom = id == EqPresets.CUSTOM
                val selected = if (isCustom) draft.isCustom else draft.effectivePresetId == id
                val hasSavedCustom = isCustom && !draft.isCustom && !EqBands.isFlat(draft.customGains)
                EqualizerPresetChip(
                    text = title,
                    selected = selected,
                    flatStyle = id == EqPresets.FLAT,
                    showSavedDot = hasSavedCustom,
                    modifier = Modifier.testTag("eq-preset-$id"),
                    onClick = { onSelect(id) },
                )
            }
        }
        if (showArrows && scroll.value < scroll.maxValue) {
            IconBtn(
                XIcons.ChevronRight,
                tr("Прокрутить пресеты вправо", "Scroll presets right"),
                size = 26.dp,
                iconSize = 16.dp,
            ) { scope.launch { scroll.animateScrollBy(160f) } }
        }
    }
}

@Composable
private fun EqualizerPresetChip(
    text: String,
    selected: Boolean,
    flatStyle: Boolean,
    showSavedDot: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val x = LocalX.current
    val pill = RoundedCornerShape(999.dp)
    val bg = when {
        selected && flatStyle -> x.secondaryContainer
        selected -> x.primary
        else -> x.surfaceContainer
    }
    val border = when {
        selected && flatStyle -> x.outline.copy(alpha = 0.6f)
        selected -> Color.Transparent
        else -> x.outlineVariant.copy(alpha = 0.55f)
    }
    val fg = when {
        selected && flatStyle -> x.onSecondaryContainer
        selected -> x.onPrimary
        else -> x.onSurfaceVariant
    }
    Row(
        modifier.height(34.dp)
            .clip(pill)
            .background(bg)
            .border(1.dp, border, pill)
            .semantics {
                role = Role.RadioButton
                this.selected = selected
            }
            .pressable(
                sx = 0.97f,
                enabled = true,
                focusShape = pill,
                hoverHighlight = !selected,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (showSavedDot) Box(Modifier.size(5.dp).clip(CircleShape).background(x.outline))
        Text(
            text,
            style = t(13, if (selected) FontWeight.SemiBold else FontWeight.Medium, fg),
            maxLines = 1,
        )
    }
}

@Composable
private fun EqualizerDeck(
    gains: List<Double>,
    isFlat: Boolean,
    langRu: Boolean,
    activeBand: Int?,
    onBandChange: (index: Int, gainDb: Double, drag: Boolean) -> Unit,
    onDragStateChange: (Int?) -> Unit,
) {
    val x = LocalX.current
    val shape = RoundedCornerShape(16.dp)
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(x.surfaceContainer)
            .border(1.dp, x.outlineVariant.copy(alpha = if (x.dark) 0.40f else 0.55f), shape),
    ) {
        val narrow = maxWidth.value < EQ_NARROW_WIDTH_DP
        val pad = if (narrow) 8.dp else 12.dp
        val axisWidth = if (narrow) 28.dp else 32.dp
        val bandScroll = rememberScrollState()
        val focusRequesters = remember { List(EQ_BAND_COUNT) { FocusRequester() } }
        Row(Modifier.fillMaxWidth().padding(pad), verticalAlignment = Alignment.Top) {
            Column(Modifier.width(axisWidth), horizontalAlignment = Alignment.End) {
                Box(Modifier.height(EQ_LABEL_ROW_HEIGHT_DP.dp).fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    Text(
                        if (langRu) "дБ" else "dB",
                        style = t(9, color = x.onSurfaceVariant),
                        maxLines = 1,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                }
                EqualizerDbAxis(narrow = narrow)
                Box(
                    Modifier.height(EQ_LABEL_ROW_HEIGHT_DP.dp).fillMaxWidth(),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Text(
                        if (langRu) "Гц" else "Hz",
                        style = t(9, color = x.onSurfaceVariant),
                        maxLines = 1,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            val deckHeight = (EQ_LABEL_ROW_HEIGHT_DP * 2 + EQ_FADER_HEIGHT_DP).dp
            val outerModifier = if (narrow) {
                Modifier.weight(1f).horizontalScroll(bandScroll).height(deckHeight)
            } else {
                Modifier.weight(1f).height(deckHeight)
            }
            Box(outerModifier) {
                val contentModifier = if (narrow) {
                    Modifier.width(EQ_BAND_WIDTH_NARROW_DP.dp * EQ_BAND_COUNT).height(deckHeight)
                } else {
                    Modifier.fillMaxSize()
                }
                Box(contentModifier) {
                    EqualizerResponseCanvas(
                        gains = gains,
                        isFlat = isFlat,
                        modifier = Modifier.matchParentSize(),
                    )
                    Row(Modifier.matchParentSize()) {
                        for (index in 0 until EQ_BAND_COUNT) {
                            val bandModifier = if (narrow) {
                                Modifier.width(EQ_BAND_WIDTH_NARROW_DP.dp)
                            } else {
                                Modifier.weight(1f)
                            }
                            val gain = gains.getOrElse(index) { 0.0 }.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
                            EqualizerBandColumn(
                                index = index,
                                gainDb = gain,
                                langRu = langRu,
                                active = activeBand == index,
                                scrollableParent = narrow,
                                focusRequester = focusRequesters[index],
                                onMoveFocus = { delta ->
                                    val target = index + delta
                                    if (target in 0 until EQ_BAND_COUNT) {
                                        runCatching { focusRequesters[target].requestFocus() }
                                    }
                                },
                                onDragChange = { db -> onBandChange(index, db, true) },
                                onDragState = { dragging -> onDragStateChange(if (dragging) index else null) },
                                onDiscreteChange = { db -> onBandChange(index, db, false) },
                                modifier = bandModifier,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EqualizerDbAxis(narrow: Boolean) {
    val x = LocalX.current
    val ticks = if (narrow) listOf(12.0, 0.0, -12.0) else listOf(12.0, 6.0, 0.0, -6.0, -12.0)
    Box(Modifier.height(EQ_FADER_HEIGHT_DP.dp).fillMaxWidth()) {
        ticks.forEach { db ->
            val y = eqGainToYDp(db)
            Box(
                Modifier.align(Alignment.TopEnd)
                    .offset(y = y - 7.dp)
                    .padding(end = 4.dp),
            ) {
                Text(
                    if (db > 0) "+${db.toInt()}" else if (db < 0) "-${(-db).toInt()}" else "0",
                    style = t(
                        9,
                        if (db == 0.0) FontWeight.SemiBold else FontWeight.Normal,
                        if (db == 0.0) x.onSurfaceVariant else x.onSurfaceVariant.copy(alpha = 0.55f),
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun EqualizerBandColumn(
    index: Int,
    gainDb: Double,
    langRu: Boolean,
    active: Boolean,
    scrollableParent: Boolean,
    focusRequester: FocusRequester,
    onMoveFocus: (Int) -> Unit,
    onDragChange: (Double) -> Unit,
    onDragState: (Boolean) -> Unit,
    onDiscreteChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    val freqLabel = EqBands.label(index, langRu)
    val valueColor = when {
        active -> x.primary
        abs(gainDb) > 0.0001 -> x.onSurface
        else -> x.onSurfaceVariant.copy(alpha = 0.55f)
    }
    Column(
        modifier.height((EQ_LABEL_ROW_HEIGHT_DP * 2 + EQ_FADER_HEIGHT_DP).dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.height(EQ_LABEL_ROW_HEIGHT_DP.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                formatEqValue(gainDb),
                style = t(11, if (active) FontWeight.SemiBold else FontWeight.Medium, valueColor)
                    .copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        EqBandFader(
            index = index,
            gainDb = gainDb,
            langRu = langRu,
            scrollableParent = scrollableParent,
            focusRequester = focusRequester,
            onMoveFocus = onMoveFocus,
            onDragChange = onDragChange,
            onDragState = onDragState,
            onDiscreteChange = onDiscreteChange,
            modifier = Modifier.fillMaxWidth().height(EQ_FADER_HEIGHT_DP.dp),
        )
        Box(Modifier.height(EQ_LABEL_ROW_HEIGHT_DP.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                freqLabel,
                style = t(
                    11,
                    if (active) FontWeight.SemiBold else FontWeight.Medium,
                    if (active) x.onSurface else x.onSurfaceVariant,
                ),
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun EqualizerResponseCanvas(
    gains: List<Double>,
    isFlat: Boolean,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    Canvas(modifier) {
        val labelRowPx = EQ_LABEL_ROW_HEIGHT_DP.dp.toPx()
        val faderHeightPx = EQ_FADER_HEIGHT_DP.dp.toPx()
        val thumbPadPx = EQ_THUMB_PAD_DP.dp.toPx()
        val top = labelRowPx + thumbPadPx
        val usable = (faderHeightPx - thumbPadPx * 2f).coerceAtLeast(1f)
        fun yFor(db: Double): Float {
            val clamped = db.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
            val fraction = ((EqBands.MAX_DB - clamped) / (2.0 * EqBands.MAX_DB)).toFloat()
            return top + fraction * usable
        }
        val gridAlpha = if (x.dark) 0.30f else 0.45f
        for (tick in listOf(12.0, 6.0, -6.0, -12.0)) {
            val y = yFor(tick)
            drawLine(
                color = x.outlineVariant.copy(alpha = gridAlpha),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1.dp.toPx(),
            )
        }
        val zeroY = yFor(0.0)
        drawLine(
            color = x.outline.copy(alpha = if (x.dark) 0.55f else 0.60f),
            start = Offset(0f, zeroY),
            end = Offset(size.width, zeroY),
            strokeWidth = 1.25.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())),
        )
        val count = EQ_BAND_COUNT
        val xs = FloatArray(count) { i -> (i + 0.5f) * size.width / count }
        val ys = FloatArray(count) { i -> yFor(gains.getOrElse(i) { 0.0 }) }
        val curve = smoothEqCurve(xs, ys)
        if (!isFlat) {
            val fill = Path().apply {
                addPath(curve)
                lineTo(xs.last(), zeroY)
                lineTo(xs.first(), zeroY)
                close()
            }
            drawPath(
                fill,
                brush = Brush.verticalGradient(
                    colors = listOf(x.primary.copy(alpha = if (x.dark) 0.12f else 0.08f), Color.Transparent),
                    startY = top,
                    endY = top + usable,
                ),
            )
        }
        drawPath(
            curve,
            color = x.primary.copy(alpha = if (isFlat) 0.22f else 0.58f),
            style = Stroke(width = 1.75.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

/** Monotone cubic Hermite curve through the 10 band centres (Fritsch-Carlson; no overshoot). */
private fun smoothEqCurve(xs: FloatArray, ys: FloatArray): Path {
    val n = xs.size
    val path = Path()
    if (n == 0) return path
    path.moveTo(xs[0], ys[0])
    if (n == 1) return path
    val secants = FloatArray(n - 1) { i -> (ys[i + 1] - ys[i]) / (xs[i + 1] - xs[i]) }
    val slopes = FloatArray(n)
    slopes[0] = secants[0]
    slopes[n - 1] = secants[n - 2]
    for (i in 1 until n - 1) {
        val a = secants[i - 1]
        val b = secants[i]
        slopes[i] = if (a * b <= 0f) 0f else {
            val m = (a + b) / 2f
            val limit = 3f * minOf(abs(a), abs(b))
            m.coerceIn(-limit, limit)
        }
    }
    for (i in 0 until n - 1) {
        val dx = xs[i + 1] - xs[i]
        path.cubicTo(
            xs[i] + dx / 3f, ys[i] + slopes[i] * dx / 3f,
            xs[i + 1] - dx / 3f, ys[i + 1] - slopes[i + 1] * dx / 3f,
            xs[i + 1], ys[i + 1],
        )
    }
    return path
}

@Composable
private fun EqBandFader(
    index: Int,
    gainDb: Double,
    langRu: Boolean,
    scrollableParent: Boolean,
    focusRequester: FocusRequester,
    onMoveFocus: (Int) -> Unit,
    onDragChange: (Double) -> Unit,
    onDragState: (Boolean) -> Unit,
    onDiscreteChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    val latestGain by rememberUpdatedState(gainDb)
    val latestOnDrag by rememberUpdatedState(onDragChange)
    val latestOnDiscrete by rememberUpdatedState(onDiscreteChange)
    val latestOnDragState by rememberUpdatedState(onDragState)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    var dragging by remember { mutableStateOf(false) }
    val emphasized = hovered || focused || dragging
    val grooveWidth by animateDpAsState(if (emphasized) 6.dp else 4.dp, animationSpec = lively())
    val thumbRadius by animateDpAsState(if (emphasized) 8.dp else 6.dp, animationSpec = lively())
    val density = LocalDensity.current
    val thumbPadPx = with(density) { EQ_THUMB_PAD_DP.dp.toPx() }
    val shortcuts = LocalShortcutState.current
    val freqDescription = formatEqFrequency(index, langRu)
    Box(
        modifier
            .focusRequester(focusRequester)
            .trackArrowInputFocus("eq-band-$index", shortcuts)
            .focusable(interactionSource = interaction)
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val step = if (event.isShiftPressed) 0.1 else 0.5
                val changed = when (event.key) {
                    Key.DirectionUp -> latestGain + step
                    Key.DirectionDown -> latestGain - step
                    Key.PageUp -> latestGain + 2.0
                    Key.PageDown -> latestGain - 2.0
                    Key.MoveHome -> -EqBands.MAX_DB
                    Key.MoveEnd -> EqBands.MAX_DB
                    Key.Zero, Key.Backspace, Key.Delete -> 0.0
                    else -> null
                }
                if (changed != null) {
                    latestOnDiscrete(stepEqGain(changed))
                    return@onPreviewKeyEvent true
                }
                when (event.key) {
                    Key.DirectionLeft -> { onMoveFocus(-1); true }
                    Key.DirectionRight -> { onMoveFocus(1); true }
                    else -> false
                }
            }
            .pointerInput(index, scrollableParent, thumbPadPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var lockedVertical = !scrollableParent
                    var dragStarted = false
                    fun startDrag() {
                        if (!dragStarted) {
                            dragStarted = true
                            dragging = true
                            latestOnDragState(true)
                        }
                    }
                    fun heightPx() = size.height.toFloat().coerceAtLeast(1f)
                    try {
                        if (lockedVertical) {
                            startDrag()
                            val db = applyEqZeroDetent(yToSteppedDb(down.position.y, heightPx(), thumbPadPx))
                            latestOnDrag(db)
                            down.consume()
                        }
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed) break
                            if (!change.pressed) {
                                if (!lockedVertical) {
                                    val db = yToSteppedDb(change.position.y, heightPx(), thumbPadPx)
                                    latestOnDiscrete(applyEqZeroDetent(db))
                                }
                                change.consume()
                                break
                            }
                            if (!lockedVertical) {
                                val delta = change.position - down.position
                                if (abs(delta.x) > viewConfiguration.touchSlop && abs(delta.x) > abs(delta.y)) {
                                    break
                                }
                                if (abs(delta.y) > viewConfiguration.touchSlop) {
                                    lockedVertical = true
                                    startDrag()
                                }
                            }
                            if (lockedVertical) {
                                val db = yToSteppedDb(change.position.y, heightPx(), thumbPadPx)
                                latestOnDrag(applyEqZeroDetent(db))
                                change.consume()
                            }
                        }
                    } finally {
                        if (dragStarted) {
                            dragging = false
                            latestOnDragState(false)
                        }
                    }
                }
            }
            .semantics {
                contentDescription = freqDescription
                stateDescription = formatEqDb(gainDb, langRu)
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = gainDb.toFloat(),
                    range = -EqBands.MAX_DB.toFloat()..EqBands.MAX_DB.toFloat(),
                )
                setProgress { target ->
                    latestOnDiscrete(stepEqGain(target.toDouble()))
                    true
                }
            }
            .then(if (focused) Modifier.border(2.dp, x.primary, RoundedCornerShape(10.dp)) else Modifier)
            .testTag("eq-band-$index"),
    ) {
        val dark = x.dark
        Canvas(Modifier.fillMaxSize()) {
            val centerX = size.width / 2f
            val top = EQ_THUMB_PAD_DP.dp.toPx()
            val bottom = size.height - top
            val zero = (top + bottom) / 2f
            val thumbY = eqGainToY(gainDb, size.height, top)
            val groove = grooveWidth.toPx()
            val thumb = thumbRadius.toPx()
            if (emphasized) {
                drawCircle(
                    color = x.primary.copy(alpha = if (dark) 0.14f else 0.10f),
                    radius = thumb * 1.8f,
                    center = Offset(centerX, thumbY),
                )
            }
            drawLine(
                color = x.outlineVariant.copy(alpha = if (dark) 0.70f else 0.80f),
                start = Offset(centerX, top),
                end = Offset(centerX, bottom),
                strokeWidth = groove,
                cap = StrokeCap.Round,
            )
            if (abs(gainDb) > 0.0001) {
                drawLine(
                    color = x.primary.copy(alpha = if (emphasized) 1f else 0.85f),
                    start = Offset(centerX, zero),
                    end = Offset(centerX, thumbY),
                    strokeWidth = groove,
                    cap = StrokeCap.Round,
                )
            }
            drawCircle(
                color = x.surfaceContainer,
                radius = thumb + 1.5.dp.toPx(),
                center = Offset(centerX, thumbY),
            )
            drawCircle(
                color = x.primary,
                radius = thumb,
                center = Offset(centerX, thumbY),
            )
        }
    }
}

private fun yToSteppedDb(y: Float, heightPx: Float, thumbPadPx: Float): Double {
    val usable = (heightPx - thumbPadPx * 2f).coerceAtLeast(1f)
    val fraction = ((y - thumbPadPx) / usable).coerceIn(0f, 1f)
    val raw = EqBands.MAX_DB * (1.0 - 2.0 * fraction)
    return stepEqGain(raw)
}

private fun applyEqZeroDetent(db: Double): Double = if (abs(db) <= 0.2) 0.0 else db

private fun stepEqGain(value: Double): Double {
    if (!value.isFinite()) return 0.0
    val clipped = value.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
    val tenths = (clipped * 10.0).roundToInt()
    return if (tenths == 0) 0.0 else tenths / 10.0
}

private fun eqGainToYDp(db: Double): Dp {
    val clamped = db.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
    val fraction = ((EqBands.MAX_DB - clamped) / (2.0 * EqBands.MAX_DB)).toFloat()
    val usable = (EQ_FADER_HEIGHT_DP - EQ_THUMB_PAD_DP * 2f).coerceAtLeast(1f)
    return (EQ_THUMB_PAD_DP + fraction * usable).dp
}

private fun eqGainToY(db: Double, heightPx: Float, thumbPadPx: Float): Float {
    val clamped = db.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
    val fraction = ((EqBands.MAX_DB - clamped) / (2.0 * EqBands.MAX_DB)).toFloat()
    val usable = (heightPx - thumbPadPx * 2f).coerceAtLeast(1f)
    return thumbPadPx + fraction * usable
}

private fun formatEqValue(value: Double): String {
    val tenths = (value * 10.0).roundToInt()
    if (tenths == 0) return "0"
    val sign = if (tenths > 0) "+" else "-"
    val absTenths = abs(tenths)
    return "$sign${absTenths / 10}.${absTenths % 10}"
}

private fun formatEqDb(value: Double, langRu: Boolean): String {
    val tenths = (value * 10.0).roundToInt()
    val unit = if (langRu) "дБ" else "dB"
    if (tenths == 0) return "0 $unit"
    val sign = if (tenths > 0) "+" else "-"
    val absTenths = abs(tenths)
    return "$sign${absTenths / 10}.${absTenths % 10} $unit"
}

private fun formatEqFrequency(index: Int, langRu: Boolean): String {
    val hz = EqBands.frequencies.getOrElse(index) { 0 }
    val unitHz = if (langRu) "Гц" else "Hz"
    val unitKhz = if (langRu) "кГц" else "kHz"
    return if (hz >= 1000) {
        val k = hz / 1000.0
        val number = if (k % 1.0 == 0.0) k.toInt().toString() else k.toString()
        "$number $unitKhz"
    } else {
        "$hz $unitHz"
    }
}
