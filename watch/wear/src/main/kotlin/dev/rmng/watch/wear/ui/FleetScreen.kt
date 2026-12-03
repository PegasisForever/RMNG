package dev.rmng.watch.wear.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.onehandedgesture.OneHandedGesturePriority
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.AttentionLead
import dev.rmng.watch.wear.core.FleetGroups
import dev.rmng.watch.wear.core.FleetHealth
import dev.rmng.watch.wear.core.FleetModel
import dev.rmng.watch.wear.core.LinkNotice
import dev.rmng.watch.wear.core.Pinch
import dev.rmng.watch.wear.core.Format
import dev.rmng.watch.wear.core.StatusText
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.ui.motion.AnimatedStatusDot
import dev.rmng.watch.wear.ui.motion.BezelRing
import dev.rmng.watch.wear.ui.motion.DotState
import dev.rmng.watch.wear.ui.motion.ExpandSource
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.MorphingLoader
import dev.rmng.watch.wear.ui.motion.MotionSpec
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import dev.rmng.watch.wear.ui.motion.RingSegment
import dev.rmng.watch.wear.ui.motion.RingState
import dev.rmng.watch.wear.ui.motion.RollingNumber
import dev.rmng.watch.wear.ui.motion.Ambient
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.border
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.ui.motion.colors
import dev.rmng.watch.wear.ui.motion.hiddenInAmbient
import dev.rmng.watch.wear.ui.motion.ambientNumeral
import dev.rmng.watch.wear.ui.motion.rememberDimmed
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import dev.rmng.watch.wear.ui.theme.lineBox
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * [notice]: what the fleet says about a deep link it could not follow, or not yet. [front]:
 * nothing is open over the fleet, so a double pinch may open a clone.
 */
@Composable
fun FleetScreen(
    onClone: (String) -> Unit,
    onUsage: () -> Unit,
    onSettings: () -> Unit,
    covered: Boolean = false,
    notice: LinkNotice? = null,
    front: Boolean = true,
    onRemote: () -> Unit = {},
) {
    val graph = LocalContext.current.graph
    val summary by graph.fleet.summary.collectAsHeldState()
    val savedAt by graph.fleet.savedAt.collectAsHeldState()
    val live by graph.fleet.live.collectAsHeldState()
    val status by graph.connection.status.collectAsHeldState()
    ClaimAttentionBuzz(graph.fleet::claimAttentionHaptics, covered)
    FleetView(summary, savedAt, live, status, System.currentTimeMillis(), onClone, onUsage, onSettings, onRetry = graph.fleet::retry, covered = covered, notice = notice, front = front, onRemote = onRemote)
}

/**
 * The ring plays the attention buzz with its ripple while it is on screen, so [claim] takes the
 * buzz from the repository while the screen is resumed and not [covered]. Dimmed, the ring shows
 * a new attention only on the tick, so it lets go and the repository buzzes at once instead.
 */
@Composable
internal fun ClaimAttentionBuzz(claim: (Boolean) -> Unit, covered: Boolean) {
    val dimmed = rememberDimmed()
    if (!covered && !dimmed) {
        LifecycleResumeEffect(claim) {
            claim(true)
            onPauseOrDispose { claim(false) }
        }
    }
}

/**
 * The fleet: the bezel ring around the edge, the "need you" count rolling in the middle, the
 * clone rows under it. While the fleet is [front], a double pinch opens the clone the count
 * leads with, after bringing its card into plain view when it stands low ([Pinch.fleet]).
 * Pure: every input is a parameter, so screenshot tests drive it.
 *
 * In ambient the ring thins, the count is drawn in outline, the rows lose their fills to
 * outlines and Retry hides (DESIGN.md, "Ambient"). The ring stays silent there and over the wake,
 * as FleetScreen leaves the attention buzz to the repository then.
 */
@Composable
fun FleetView(
    summary: WatchSummary?,
    savedAt: Long?,
    live: FleetLive,
    status: LinkStatus,
    now: Long,
    onClone: (String) -> Unit,
    onUsage: () -> Unit,
    onSettings: () -> Unit,
    onRetry: () -> Unit = {},
    /** Another screen is open over this one: the ring holds still. */
    covered: Boolean = false,
    state: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    /** About a deep link the fleet could not follow, or not yet ([LinkNoticeChip]). */
    notice: LinkNotice? = null,
    /** Nothing is open over the fleet: a double pinch may open a clone. */
    front: Boolean = true,
    /** Opens the desk remote. */
    onRemote: () -> Unit = {},
) {
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    val dimmed = rememberDimmed()
    val health = StatusText.health(summary != null, live, status)
    val ordered = remember(summary) { summary?.let { FleetModel.rows(it) } ?: emptyList() }
    val rows = rememberStagedRows(ordered, motion, state)
    val attention = remember(summary) { summary?.attention?.toSet() ?: emptySet() }
    val origin = LocalExpandOrigin.current
    val entry = remember { EntryTracker() }
    if (rows.isNotEmpty()) entry.firstRows(rows)

    val rowKeys = remember(rows) { rows.associate { "c:" + it.id to it.id } }
    val focused by remember(state, rowKeys) { derivedStateOf { focusedRow(state, rowKeys) } }
    var scrolled by remember { mutableStateOf(false) }
    // Read in a flow, not in composition: the flag flips off and on with every crown event.
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress }.collectLatest { scrolling ->
            if (scrolling) scrolled = true else {
                delay(HIGHLIGHT_LINGER_MS)
                scrolled = false
            }
        }
    }
    val segments = remember(rows, attention) {
        rows.map { RingSegment(it.id, RingState.of(DotState.of(FleetModel.dot(it, it.id in attention))), alert = it.id in attention) }
    }
    val crown = rememberCardCrown(state)

    // The double pinch opens the clone the count leads with. Its card carries the hint while it
    // leads, and takes the pinch in plain view. Out of view, the list takes it and brings the
    // card to the middle first.
    val pinchOn = LocalPinch.current.enabled
    val lead = if (pinchOn) remember(summary) { summary?.let { AttentionLead.of(it)?.id } } else null
    val latestSummary by rememberUpdatedState(summary)
    val latestFront by rememberUpdatedState(front)
    val pinchTo by remember(state, pinchOn) {
        derivedStateOf { if (pinchOn) Pinch.fleet(latestSummary, latestFront) { state.inPlainView("c:$it") } else null }
    }
    val leadSpot = rememberPinchSpot("fleet.lead")
    val bringSpot = rememberPinchSpot("fleet.bring", OneHandedGesturePriority.Scrollable)
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()

    ProvideLiveClock(enabled = !covered) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val spec = rememberTransformationSpec()
            // Main.dc.html: the list scrolls in a lens just inside the fleet ring's track, its
            // header 40 dp down on the 228 dp screen, its rows 176 dp wide.
            val radius = minOf(maxWidth, maxHeight) / 2
            val lensClear = radius - RING_INSET - RING_TRACK - LENS_GAP
            val side = maxWidth * ROW_SIDE
            // The summary line's middle sits 91 dp under the header's top: it spans at most the
            // lens's opaque chord there (176 dp on the 45 mm screen), plus 2 dp of glyph margin.
            val opaque = (lensClear - LENS_FADE).value
            val dy = (maxHeight * HEADER_TOP + SUMMARY_MIDDLE - maxHeight / 2).value
            val chord = (2f * kotlin.math.sqrt((opaque * opaque - dy * dy).coerceAtLeast(0f))).dp + 2.dp
            val summaryInset = ((maxWidth - chord) / 2).coerceAtLeast(0.dp)
            val list: @Composable (PaddingValues) -> Unit = { padding ->
            // The header spans the screen (its summary line is 176 dp wide); the rows keep [side].
            val pad = PaddingValues(top = maxHeight * HEADER_TOP, bottom = padding.calculateBottomPadding())
            TransformingLazyColumn(
                state = state,
                contentPadding = pad,
                verticalArrangement = Arrangement.spacedBy(ROW_GAP),
                rotaryScrollableBehavior = crown.behavior,
                modifier = Modifier.fillMaxSize().lens(lensClear - LENS_FADE, lensClear).then(crown.modifier),
            ) {
                    item(key = "header") {
                        Header(summary, health, live, status, savedAt, now, summaryInset, Modifier.transformedHeight(this, spec).contentMorph(this, spec))
                    }
                    itemsIndexed(rows, key = { _, row -> "c:" + row.id }) { index, row ->
                        CloneCard(
                            row = row,
                            attention = row.id in attention,
                            index = index,
                            entry = entry,
                            spec = spec,
                            motion = motion,
                            side = side,
                            onOpen = { source, color, corner ->
                                origin.launch(row.id, source, color, corner)
                                onClone(row.id)
                            },
                            pinch = leadSpot.takeIf { row.id == lead },
                            pinched = pinchTo?.let { it.open && it.id == row.id } == true,
                        )
                    }
                    summary?.ops?.takeIf { it.isNotEmpty() }?.let { ops ->
                        items(ops, key = { "op:" + it.id }) { op ->
                            Box(Modifier.padding(horizontal = side)) {
                                InfoLine("${op.kind} ${op.target} ${op.pct.toInt()}%", spec, color = RmngColors.WorkTx, maxLines = 1)
                            }
                        }
                    }
                    // The desk remote needs clones to step through.
                    if (summary?.clones?.isNotEmpty() == true) {
                        item(key = "remote") {
                            Row(
                                Modifier.transformedHeight(this, spec).fillMaxWidth().padding(top = 4.dp),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                CompactButton(
                                    onClick = onRemote,
                                    icon = { ButtonIcon(Icons.Remote, null) },
                                    label = { Text("Remote", style = RmngType.LabelM) },
                                    colors = ambient.colors(
                                        ButtonDefaults.filledTonalButtonColors(
                                            containerColor = RmngColors.Surface,
                                            contentColor = RmngColors.OnSurface,
                                            iconColor = RmngColors.OnSurface,
                                        ),
                                    ),
                                    border = ambient.border(RmngColors.Surface),
                                )
                            }
                        }
                    }
                    // Settings shows before the first summary too: it is where a first run sets the server.
                    item(key = "footer") {
                        Row(
                            Modifier.transformedHeight(this, spec).fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        ) {
                            val colors = ambient.colors(
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = RmngColors.Surface,
                                    contentColor = RmngColors.OnSurface,
                                    iconColor = RmngColors.OnSurface,
                                ),
                            )
                            val border = ambient.border(RmngColors.Surface)
                            if (summary != null) {
                                CompactButton(
                                    onClick = onUsage,
                                    icon = { ButtonIcon(Icons.Chart, null) },
                                    label = { Text("Usage", style = RmngType.LabelM) },
                                    colors = colors,
                                    border = border,
                                )
                            }
                            CompactButton(
                                onClick = onSettings,
                                icon = { ButtonIcon(Icons.Settings, "Settings") },
                                colors = colors,
                                border = border,
                            )
                        }
                    }
                }
            }
            // The ring's focus highlight is the scroll position here: no second indicator.
            val timeText: @Composable () -> Unit = { RmngTimeText(top = TIME_TOP) }
            if (health == FleetHealth.UNREACHABLE) {
                ScreenScaffold(scrollState = state, scrollIndicator = null, timeText = timeText, edgeButton = { RetryEdgeButton(onRetry, Modifier.hiddenInAmbient(ambient)) }) { list(it) }
            } else {
                ScreenScaffold(scrollState = state, scrollIndicator = null, timeText = timeText) { list(it) }
            }
            // Covered, the ring does not claim the attention buzz, so the repository plays it.
            // The ring's own buzz would be a second one.
            BezelRing(
                segments = segments,
                highlightKey = focused.takeIf { scrolled },
                unreachable = health == FleetHealth.UNREACHABLE,
                inset = RING_INSET,
                track = RING_TRACK,
                silent = covered || dimmed,
            )
            LinkNoticeChip(notice, maxHeight, retry = health == FleetHealth.UNREACHABLE, Modifier.align(Alignment.BottomCenter))
            pinchTo?.takeIf { !it.open }?.let { to ->
                val row = rows.firstOrNull { it.id == to.id }
                if (row != null) {
                    PinchAction(bringSpot, "show ${row.displayTitle}") {
                        haptics.play(Haptic.CLICK)
                        // The header is item 0.
                        val index = 1 + rows.indexOf(row)
                        scope.launch { state.bringToMiddle(index, motion.reduced) }
                    }
                    PinchScrollHint(bringSpot, state)
                }
            }
        }
    }
}

/** The big count, its label and the counts line. Or the loader, or the unreachable notice. */
@Composable
private fun Header(
    summary: WatchSummary?,
    health: FleetHealth,
    live: FleetLive,
    status: LinkStatus,
    savedAt: Long?,
    now: Long,
    summaryInset: androidx.compose.ui.unit.Dp,
    modifier: Modifier,
) {
    val motion = LocalMotion.current
    val mode = when {
        summary != null -> HeaderMode.COUNTS
        health == FleetHealth.UNREACHABLE -> HeaderMode.UNREACHABLE
        else -> HeaderMode.LOADING
    }
    AnimatedContent(
        targetState = mode,
        transitionSpec = { (fadeIn(motion.enter()) + scaleIn(motion.settle(), initialScale = 0.92f)) togetherWith fadeOut(motion.exit()) },
        modifier = modifier.fillMaxWidth().padding(bottom = HEADER_BOTTOM),
        contentAlignment = Alignment.TopCenter,
        label = "fleet header",
    ) { m ->
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            when (m) {
                HeaderMode.COUNTS -> Counts(summary ?: WatchSummary(), health, live, status, savedAt, now, summaryInset)
                HeaderMode.LOADING -> {
                    MorphingLoader(size = 44.dp, modifier = Modifier.padding(top = 6.dp, bottom = 8.dp))
                    Text("Connecting", style = RmngType.TitleM, color = RmngColors.OnSurface)
                    Spacer(Modifier.height(2.dp))
                    Text(StatusText.connectingPath(status), style = RmngType.LabelS, color = RmngColors.OnSurfaceVar, textAlign = TextAlign.Center, maxLines = 2)
                }
                HeaderMode.UNREACHABLE -> {
                    Spacer(Modifier.height(18.dp))
                    Text("Can't reach RMNG", style = RmngType.TitleL, color = RmngColors.OnSurface, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        StatusText.triedPath(status),
                        style = RmngType.LabelS,
                        color = RmngColors.OnSurfaceVar,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 18.dp),
                    )
                }
            }
        }
    }
}

private enum class HeaderMode { LOADING, COUNTS, UNREACHABLE }

@Composable
private fun Counts(summary: WatchSummary, health: FleetHealth, live: FleetLive, status: LinkStatus, savedAt: Long?, now: Long, summaryInset: androidx.compose.ui.unit.Dp) {
    val motion = LocalMotion.current
    val target = FleetModel.groups(summary)
    // On open the numbers roll up from 0, once, as the ring draws in.
    val counts = rememberRolledIn(target, motion)
    val need = counts.attention > 0
    val numberColor by animateColorAsState(if (need) RmngColors.AttnHi else RmngColors.OnSurface, motion.timed(Motion.SHORT_MS), label = "count color")
    val labelColor by animateColorAsState(if (need) RmngColors.AttnTx else RmngColors.OnSurfaceVar, motion.timed(Motion.SHORT_MS), label = "label color")
    // Main.dc.html: the count (t-num-xl), "need you" 2 dp under it, the summary line 3 dp under that.
    RollingNumber(counts.attention, ambientNumeral(RmngType.NumXl), { numberColor }, description = "${counts.attention} need you")
    Spacer(Modifier.height(2.dp))
    TintedText("need you", RmngType.TitleM, { labelColor }, modifier = Modifier.lineBox(RmngType.TitleM))
    Spacer(Modifier.height(3.dp))
    // One line on the 45 mm screen (176 dp). Where the round screen is narrower it wraps
    // between its phrases, each separator staying with the phrase before it.
    FlowRow(
        Modifier.padding(horizontal = summaryInset),
        horizontalArrangement = Arrangement.Center,
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        CountPart(counts.working, "working", RmngColors.WorkTx, separator = true)
        CountPart(counts.idle, "idle", RmngColors.OnSurfaceVar, separator = counts.offline > 0)
        if (counts.offline > 0) CountPart(counts.offline, "offline", RmngColors.OffTx, separator = false)
    }
    if (health != FleetHealth.LIVE) {
        Spacer(Modifier.height(2.dp))
        Text(
            StatusText.linkLine(live, status, savedAt, now),
            style = RmngType.LabelS,
            color = RmngColors.WaitTx,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
    }
    if (summary.clones.isEmpty()) {
        Spacer(Modifier.height(10.dp))
        Text("No clones running", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar)
    }
}

/** [target], but 0 for the first [Motion.MEDIUM_MS] the header is shown, so it rolls up. */
@Composable
private fun rememberRolledIn(target: FleetGroups, motion: MotionSpec): FleetGroups {
    var opened by remember { mutableStateOf(motion.reduced) }
    LaunchedEffect(Unit) {
        delay(Motion.MEDIUM_MS.toLong())
        opened = true
    }
    return if (opened) target else FleetGroups.EMPTY
}

/**
 * "4 working": the count at its prominent weight inside the phrase's color (`t-body-m`), and
 * the " · " after it when another phrase follows.
 */
@Composable
private fun CountPart(n: Int, label: String, color: Color, separator: Boolean) {
    Row(Modifier.lineBox(RmngType.BodyM), verticalAlignment = Alignment.CenterVertically) {
        RollingNumber(n, RmngType.count(RmngType.BodyM), color, description = "$n $label")
        Text(" $label", style = RmngType.BodyM, color = color)
        if (separator) Text(" · ", style = RmngType.BodyM, color = RmngColors.OnSurfaceVar)
    }
}

@Composable
private fun RetryEdgeButton(onRetry: () -> Unit, modifier: Modifier) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    EdgeButton(
        onClick = onRetry,
        modifier = modifier,
        buttonSize = EdgeButtonSize.Small,
        interactionSource = press,
        colors = ButtonDefaults.buttonColors(containerColor = RmngColors.Surface, contentColor = RmngColors.OnSurface, iconColor = RmngColors.OnSurface),
    ) {
        Icon(Icons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text("Retry", style = RmngType.LabelM)
    }
}

/**
 * The row look of each state (Main.dc.html): only the attention row is tinted. A working row is
 * `--surface`. An idle or offline row recedes by size and tone, not opacity: `--surface-low`,
 * its title at 500 in `--on-surface-var`, one line, drawn at 84%.
 */
internal data class RowLook(val surface: Color, val title: Color, val subtitle: Color, val recedes: Boolean = false) {
    companion object {
        fun of(dot: DotState): RowLook = when (dot) {
            DotState.ATTENTION -> RowLook(RmngColors.AttnDeep, RmngColors.OnAttnDeep, RmngColors.AttnTx)
            DotState.WORKING -> RowLook(RmngColors.Surface, RmngColors.OnSurface, RmngColors.WorkTx)
            DotState.OFFLINE -> RowLook(RmngColors.SurfaceLow, RmngColors.OnSurfaceVar, RmngColors.OffTx, recedes = true)
            DotState.UNKNOWN, DotState.WAITING -> RowLook(RmngColors.Surface, RmngColors.OnSurface, RmngColors.WaitTx)
            DotState.IDLE -> RowLook(RmngColors.SurfaceLow, RmngColors.OnSurfaceVar, RmngColors.OnSurfaceVar, recedes = true)
        }
    }
}

@Composable
private fun TransformingLazyColumnItemScope.CloneCard(
    row: CloneRow,
    attention: Boolean,
    index: Int,
    entry: EntryTracker,
    spec: TransformationSpec,
    motion: MotionSpec,
    side: androidx.compose.ui.unit.Dp,
    onOpen: (ExpandSource, Color, Float) -> Unit,
    /** The hint, on the card the count leads with. */
    pinch: PinchSpot? = null,
    /** The card takes the double pinch now. */
    pinched: Boolean = false,
) {
    val dot = DotState.of(FleetModel.dot(row, attention))
    val look = RowLook.of(dot)
    val density = LocalDensity.current
    val ambient = LocalAmbient.current
    val wipeOrigin = with(density) { (ROW_PAD_START + ROW_DOT / 2).toPx() }
    val corner = with(density) { ROW_CORNER.toPx() }
    val painter = remember { WipePainter(look.surface, wipeOrigin, ambient) }
    LaunchedEffect(look.surface) { painter.wipeTo(look.surface, motion) }
    val titleColor by animateColorAsState(look.title, motion.timed(Motion.SHORT_MS), label = "row title")
    val subColor by animateColorAsState(look.subtitle, motion.timed(Motion.SHORT_MS), label = "row subtitle")
    val recede by animateFloatAsState(if (look.recedes) IDLE_SCALE else 1f, motion.settle(), label = "row recede")
    val source = remember { ExpandSource() }
    // A deep link opens the clone out of this card ([ExpandOrigin.launchFromCard]).
    val origin = LocalExpandOrigin.current
    DisposableEffect(origin, row.id, source) {
        origin.register(row.id, source, { painter.current }, corner)
        onDispose { origin.unregister(row.id, source) }
    }
    val rise = remember(row.id) { Animatable(if (entry.animates(row.id)) 0f else 1f) }
    LaunchedEffect(rise) {
        if (rise.value < 1f) {
            delay(motion.stagger(index).toLong())
            rise.animateTo(1f, motion.settle())
        }
    }
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    // The server writes a gear before tool activity. The row draws its own.
    val activity = row.host.activity?.takeIf { row.host.busy && it.isNotBlank() }?.removePrefix("⚙")?.trim()
    val subtitle = Format.cloneSubtitle(row, attention)
    PinchHaptics {
        Button(
            onClick = { onOpen(source, painter.current, corner) },
            containerPainter = painter,
            shape = RoundedCornerShape(ROW_CORNER),
            border = ambient.border(look.surface),
            modifier = Modifier
                .animateItem(
                    fadeInSpec = motion.enter(Motion.MEDIUM_MS),
                    placementSpec = motion.settle(IntOffset(1, 1)),
                    fadeOutSpec = motion.exit(Motion.SHORT_MS),
                )
                .transformedHeight(this, spec)
                .padding(horizontal = side)
                .fillMaxWidth()
                .graphicsLayer {
                    val p = rise.value
                    translationY = (1f - p) * 24.dp.toPx()
                    alpha = p.coerceIn(0f, 1f) * if (row.muted) 0.6f else 1f
                    // The receding scale sits on the row, from its top center, so the rise and the
                    // list's own morph keep their own transforms.
                    scaleX = recede
                    scaleY = recede
                    transformOrigin = TransformOrigin(0.5f, 0f)
                }
                .then(with(source) { Modifier.container() })
                .pinch(pinch.takeIf { pinched }, "open ${row.displayTitle}", press) { onOpen(source, painter.current, corner) },
            transformation = SurfaceTransformation(spec),
            contentPadding = if (look.recedes) RECEDED_PADDING else ROW_PADDING,
            interactionSource = press,
        ) {
            AnimatedStatusDot(
                dot,
                with(source) { Modifier.part("dot") }.align(if (look.recedes) Alignment.CenterVertically else Alignment.Top).padding(top = if (look.recedes) 0.dp else ROW_DOT_TOP),
                size = ROW_DOT,
            )
            Spacer(Modifier.width(ROW_DOT_GAP))
            val text: @Composable (Modifier) -> Unit = { m ->
                Column(m, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    TintedText(
                        row.displayTitle,
                        if (look.recedes) RmngType.TitleM.copy(fontWeight = FontWeight(500)) else RmngType.TitleM,
                        { titleColor },
                        maxLines = 3,
                        modifier = with(source) { Modifier.part("title") },
                    )
                    when {
                        // Main.dc.html: an idle row is one line.
                        look.recedes -> Unit
                        // A working row shows what it runs, as a command line.
                        activity != null && dot == DotState.WORKING -> CommandLine(activity, { subColor }, maxLines = 2)
                        else -> TintedText(subtitle, RmngType.LabelS, { subColor }, maxLines = 2)
                    }
                }
            }
            val textBox = Modifier.weight(1f).align(Alignment.CenterVertically)
            // The hint stands in for the title and its line. The dot keeps the state in view.
            if (pinch != null) PinchHint(pinch, textBox, tint = look.title) { text(Modifier.fillMaxWidth()) } else text(textBox)
        }
    }
}

/** Main.dc.html's rows: 176 dp of a 228 dp screen, 26 dp corners. */
private val ROW_PAD_START = 18.dp
private val ROW_PADDING = PaddingValues(start = ROW_PAD_START, end = 20.dp, top = 10.dp, bottom = 10.dp)

/** An idle row is 58 dp: at 84% it still draws 48.7 dp, over the 48 dp touch target. */
private val RECEDED_PADDING = PaddingValues(start = ROW_PAD_START, end = 20.dp, top = 20.dp, bottom = 20.dp)
private val ROW_CORNER = 26.dp
private val ROW_DOT = 12.dp

/** The dot sits on the first line, so a two-line title keeps its dot in view. */
private val ROW_DOT_TOP = 3.dp
private val ROW_DOT_GAP = 12.dp
private val ROW_GAP = 4.dp
private const val IDLE_SCALE = 0.84f

/** The rows' side margin, as a share of the screen width: 26 dp of 228. */
private const val ROW_SIDE = 26f / 228f

/** The header's top, as a share of the screen height: 40 dp of 228. */
private const val HEADER_TOP = 40f / 228f
private val HEADER_BOTTOM = 8.dp

/** The fleet ring: its track's outer edge 10 dp inside the bezel, 8 dp wide. */
private val RING_INSET = 10.dp
private val RING_TRACK = 8.dp

/** The summary line's middle under the header's top: the count, "need you" and half a line. */
private val SUMMARY_MIDDLE = 91.dp

/** The list's lens: clear 2 dp inside the ring's track, fading over 4 dp. */
private val LENS_GAP = 2.dp
private val LENS_FADE = 4.dp

/** The curved time's top padding: its baseline 37 dp in from the edge, inside the ring. */
private val TIME_TOP = 22.dp

/**
 * A card background that changes color with a wipe: the new color grows as a circle from the
 * status dot across the card in [Motion.SHORT_MS]. Drawn in the draw phase only. It fades out
 * in ambient, where the card's border stands in for it.
 */
@Stable
private class WipePainter(initial: Color, private val originX: Float, private val ambient: Ambient) : Painter() {
    private var base by mutableStateOf(initial)
    private var next by mutableStateOf(initial)
    private val progress = Animatable(1f)

    /** The color the card is settling on. */
    val current: Color get() = next

    override val intrinsicSize: Size get() = Size.Unspecified

    override fun DrawScope.onDraw() {
        val shown = 1f - ambient.dim
        if (shown <= 0f) return
        val p = progress.value
        drawRect(base, alpha = shown)
        if (next != base && p > 0f) {
            val reach = hypot(size.width, size.height)
            drawCircle(next, radius = reach * p, center = Offset(originX, size.height / 2f), alpha = shown)
        }
    }

    suspend fun wipeTo(color: Color, motion: MotionSpec) {
        if (color == next) return
        base = next
        next = color
        progress.snapTo(0f)
        progress.animateTo(1f, motion.timed(Motion.SHORT_MS, easing = Motion.EmphasizedDecelerate))
        base = color
    }
}

/**
 * Remembers which rows were on the first screenful, so only they rise in with the stagger,
 * once. Rows that arrive later fade in through `animateItem`.
 */
@Stable
private class EntryTracker {
    private var initial: Set<String>? = null
    private val done = HashSet<String>()

    fun firstRows(rows: List<CloneRow>) {
        if (initial == null) initial = rows.take(Motion.STAGGER_CAP + 4).mapTo(HashSet()) { it.id }
    }

    fun animates(id: String): Boolean = initial?.contains(id) == true && done.add(id)
}

/**
 * The rows in display order. A change that only reorders the same clones shows the new states
 * in the old order first (the color wipe plays in place), then moves them after
 * [Motion.SHORT_MS], so the eye sees what changed and then where it went.
 */
@Composable
private fun rememberStagedRows(rows: List<CloneRow>, motion: MotionSpec, state: TransformingLazyColumnState): List<CloneRow> {
    var shown by remember { mutableStateOf(rows) }
    LaunchedEffect(rows) {
        val old = shown.map { it.id }
        val new = rows.map { it.id }
        // The list keeps its center row in place when rows move. At the top, keep the top
        // instead, so the count stays put and the rows make room under it.
        fun show(next: List<CloneRow>) {
            val atTop = !state.canScrollBackward
            shown = next
            if (atTop && next.map { it.id } != old) state.requestScrollToItem(0)
        }
        if (motion.reduced || old == new || old.toSet() != new.toSet()) {
            show(rows)
            return@LaunchedEffect
        }
        val byId = rows.associateBy { it.id }
        shown = old.map { byId.getValue(it) }
        delay(Motion.SHORT_MS.toLong())
        show(rows)
    }
    return shown
}

/**
 * The clone row nearest the middle of the screen: the row the crown is on. [rowKeys] maps each
 * row's list key to its clone id. It runs on every scroll frame, so it allocates nothing.
 */
private fun focusedRow(state: TransformingLazyColumnState, rowKeys: Map<String, String>): String? {
    val info = state.layoutInfo
    val mid = info.viewportSize.height / 2
    var nearest: String? = null
    var distance = Int.MAX_VALUE
    for (item in info.visibleItems) {
        val id = rowKeys[item.key] ?: continue
        val d = abs(item.offset + item.transformedHeight / 2 - mid)
        if (d < distance) {
            nearest = id
            distance = d
        }
    }
    return nearest
}

/**
 * Scales and fades an item that is not a surface at the round screen's edges, like the cards
 * around it: the container transformation (scale from its top, and alpha), which keeps what it
 * draws inside its transformed height (TOKENS.md, "List transformation").
 */
internal fun Modifier.contentMorph(scope: TransformingLazyColumnItemScope, spec: TransformationSpec): Modifier {
    val t = with(scope) { SurfaceTransformation(spec) }
    return graphicsLayer { with(t) { applyContainerTransformation() } }
}

private const val HIGHLIGHT_LINGER_MS = 1_400L
