package dev.rmng.watch.wear.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.IntOffset
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.lazy.TransformationSpec
import dev.rmng.watch.wear.ui.motion.AmbientColorPainter
import dev.rmng.watch.wear.ui.motion.border
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.rmng.watch.wear.ui.theme.lineBox
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.AccountRow
import dev.rmng.watch.shared.Provider
import dev.rmng.watch.wear.core.UsageLevel
import dev.rmng.watch.wear.core.UsageModel
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.ui.motion.AMBIENT_ARC
import dev.rmng.watch.wear.ui.motion.AMBIENT_EDGE_PX
import dev.rmng.watch.wear.ui.motion.ambientNumeral
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.MorphingLoader
import dev.rmng.watch.wear.ui.motion.MotionSpec
import dev.rmng.watch.wear.ui.motion.RollingNumber
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Per account usage as ring gauges: the 7 day window, with the Fable (or 5 hour) window inside. */
@Composable
fun UsageScreen() {
    val graph = LocalContext.current.graph
    val summary by graph.fleet.summary.collectAsHeldState()
    UsageView(summary?.accounts, System.currentTimeMillis())
}

/**
 * Usage.dc.html: the selected account as the bezel gauges (its 7 day window as the full-screen
 * ring, its Fable or 5 hour window as the ring inside it, a tick at the even pace point), its
 * numbers in the middle, and every other account under them as a row, by 7 day use, highest
 * first ([UsageModel.othersByUse]). A row has a small gauge of both windows, the account's
 * label and 7 day percentage, and its reset time. The crown scrolls the rows with a tick per
 * row. The rings sweep from 0 on open with a stagger. A tap on a row selects that account and
 * scrolls back to the top. Null [accounts]: no summary yet.
 */
@Composable
fun UsageView(accounts: List<AccountRow>?, now: Long, state: TransformingLazyColumnState = rememberTransformingLazyColumnState()) {
    val motion = LocalMotion.current
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    var selected by remember { mutableIntStateOf(0) }
    val list = accounts.orEmpty()
    if (selected >= list.size) selected = 0
    // Elapsed ms since open: the clock of the text entrances.
    val timeline = remember { Animatable(0f) }
    LaunchedEffect(Unit) { timeline.animateTo(TIMELINE_MS, tween(TIMELINE_MS.toInt(), easing = LinearEasing)) }
    val spec = rememberTransformationSpec()

    // The rings are the bezel: no curved time over them.
    ScreenScaffold(scrollState = state, timeText = {}, scrollIndicator = null) { _ ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val radius = minOf(maxWidth, maxHeight) / 2
            // Wear's small screen (under 225 dp, as Wear Material 3's isSmallScreen): its
            // progress rings are thinner (CircularProgressIndicatorDefaults: 8 and 5 dp, not 12
            // and 8), and the numbers stand closer, so the lens holds the title and all three
            // lines of the center at their type sizes.
            val rings = if (maxWidth < SMALL_SCREEN) Rings.Small else Rings.Large
            val title = "Usage · 7 days"
            val measurer = rememberTextMeasurer()
            val density = LocalDensity.current
            val titleTop = with(density) {
                // The title stands where the lens is as wide as the title.
                val half = measurer.measure(title, RmngType.TitleS, maxLines = 1).size.width / 2f
                val opaque = (radius - rings.lensInset - LENS_FADE).toPx()
                // The cap's top: the line box's half leading, then 0.2 em of the font's ascent.
                val ink = (RmngType.TitleS.lineHeight.toPx() - RmngType.TitleS.fontSize.toPx()) / 2f + 0.2f * RmngType.TitleS.fontSize.toPx()
                val fromCenter = kotlin.math.sqrt((opaque * opaque - half * half).coerceAtLeast(0f))
                maxOf(maxHeight * TITLE_TOP, (radius.toPx() - fromCenter - ink).toDp())
            }
            when {
                accounts == null -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    MorphingLoader(size = 44.dp)
                    Spacer(Modifier.height(8.dp))
                    Text("Loading usage", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar)
                }
                list.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    BezelGauges(null, null, null, appearDelay = 0, rings = rings)
                    Text("No accounts", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar)
                }
                else -> {
                    val big = list[selected]
                    BezelGauges(big.d7, inner(big), UsageModel.pacePct(big.d7ResetsAt, UsageModel.WEEK_MS, now), appearDelay = 0, rings = rings)
                    val others = remember(list, selected) { UsageModel.othersByUse(list.map { it.d7 }, selected) }
                    // The list scrolls in a lens inside the inner ring.
                    val clear = radius - rings.lensInset
                    // The rows span the lens at the middle of the screen. Their rounded ends keep
                    // their ink inside it.
                    val rowInset = (radius - clear).coerceAtLeast(0.dp)
                    val crown = rememberCardCrown(state)
                    TransformingLazyColumn(
                        state = state,
                        contentPadding = PaddingValues(top = titleTop, bottom = maxHeight * TITLE_TOP),
                        verticalArrangement = Arrangement.spacedBy(rings.itemGap),
                        rotaryScrollableBehavior = crown.behavior,
                        modifier = Modifier.fillMaxSize().lens(clear - LENS_FADE, clear).then(crown.modifier),
                    ) {
                        item(key = "title") {
                            // Usage.dc.html transforms only the bottom edge: the title at the top
                            // keeps its full size and color.
                            Text(
                                title,
                                style = RmngType.TitleS,
                                color = RmngColors.OnSurfaceVar,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().lineBox(RmngType.TitleS).entrance(timeline, motion, 0),
                            )
                        }
                        item(key = "center") {
                            AnimatedContent(
                                targetState = selected,
                                transitionSpec = { fadeIn(motion.enter(Motion.SHORT_MS)) togetherWith fadeOut(motion.exit(Motion.MICRO_MS)) },
                                label = "usage center",
                                contentAlignment = Alignment.TopCenter,
                                modifier = Modifier.transformedHeight(this, spec).contentMorph(this, spec).fillMaxWidth().padding(bottom = rings.centerBottom).entrance(timeline, motion, 7),
                            ) { i ->
                                // The exiting index can be past the end of a list that just got shorter.
                                list.getOrNull(i)?.let { Center(it, now, compact = rings == Rings.Small) }
                            }
                        }
                        if (others.isNotEmpty()) {
                            item(key = "others") {
                                Text(
                                    "Other accounts",
                                    style = RmngType.LabelS,
                                    color = RmngColors.OnSurfaceVar,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.transformedHeight(this, spec).contentMorph(this, spec).fillMaxWidth().lineBox(RmngType.LabelS).entrance(timeline, motion, 4),
                                )
                            }
                            itemsIndexed(others, key = { _, i -> "a:" + list[i].id }) { slot, i ->
                                AccountItem(
                                    a = list[i],
                                    slot = slot,
                                    now = now,
                                    timeline = timeline,
                                    spec = spec,
                                    compact = rings == Rings.Small,
                                    modifier = Modifier
                                        .animateItem(fadeInSpec = motion.enter(Motion.MEDIUM_MS), placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit(Motion.SHORT_MS))
                                        .transformedHeight(this, spec)
                                        .padding(horizontal = rowInset)
                                        .fillMaxWidth(),
                                    onClick = {
                                        haptics.play(Haptic.TICK)
                                        selected = i
                                        scope.launch { if (motion.reduced) state.scrollToItem(0) else state.animateScrollToItem(0) }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun inner(a: AccountRow): Double? = if (a.provider == Provider.CODEX) a.h5 else a.fable

/** Every gauge's color: 90% and over `--attn`, 70% and over `--wait`, otherwise `--work`. */
private fun levelColor(pct: Double?): Color = when (UsageModel.level(pct)) {
    UsageLevel.FULL -> RmngColors.Attn
    UsageLevel.HIGH -> RmngColors.Wait
    UsageLevel.OK -> RmngColors.Work
}

/** The text step of [levelColor]. */
private fun levelText(pct: Double?): Color = when (UsageModel.level(pct)) {
    UsageLevel.FULL -> RmngColors.AttnTx
    UsageLevel.HIGH -> RmngColors.WaitTx
    UsageLevel.OK -> RmngColors.WorkTx
}

/**
 * "74%", then "Fable 31%" 10 dp under it, then "work · resets Fri" 4 dp under that. [compact]
 * (the 41 mm screen): the numeral's line box ends at its baseline and the lines under it
 * stand 2 dp apart.
 */
@Composable
private fun Center(a: AccountRow, now: Long, compact: Boolean) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(if (compact) Modifier.toBaseline(2.dp) else Modifier) {
            val pct = a.d7?.roundToInt() ?: 0
            RollingNumber(pct, ambientNumeral(RmngType.NumXl), RmngColors.OnSurface, modifier = Modifier.alignByBaseline(), description = "$pct percent")
            // The % stands on the numeral's baseline, 2 dp after it.
            Text(
                "%",
                style = RmngType.NumXs,
                color = RmngColors.OnSurfaceVar,
                modifier = Modifier.padding(start = 2.dp).alignByBaseline(),
            )
        }
        val innerPct = inner(a)
        if (innerPct != null) {
            Spacer(Modifier.height(if (compact) 2.dp else 10.dp))
            Text(
                (if (a.provider == Provider.CODEX) "5h " else "Fable ") + "${innerPct.roundToInt()}%",
                style = RmngType.BodyM,
                color = levelText(innerPct),
                modifier = Modifier.lineBox(RmngType.BodyM),
            )
        }
        Spacer(Modifier.height(if (compact) 0.dp else 4.dp))
        Text(
            listOfNotNull(a.label.ifBlank { a.id }, UsageModel.resetsShort(now, a.d7ResetsAt), if (!a.assignable) "off" else null).joinToString(" · "),
            style = RmngType.BodyS,
            color = RmngColors.OnSurfaceVar,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 4.dp).lineBox(RmngType.BodyS),
        )
    }
}

/**
 * One of the other accounts: a small gauge of its 7 day window with its inner window inside, its
 * label and 7 day percentage in the level's color, and its reset time. [compact] (the 41 mm
 * screen) moves the percentage to the second line. A `--surface-low` card, an outline in
 * ambient.
 */
@Composable
private fun TransformingLazyColumnItemScope.AccountItem(
    a: AccountRow,
    slot: Int,
    now: Long,
    timeline: Animatable<Float, *>,
    spec: TransformationSpec,
    compact: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    val pct = a.d7?.roundToInt()
    val innerPct = inner(a)
    // Rows past the first screen sweep in as soon as they scroll into view.
    val stagger = slot.coerceAtMost(MAX_STAGGERED)
    Button(
        onClick = onClick,
        containerPainter = remember(ambient) { AmbientColorPainter(RmngColors.SurfaceLow, ambient) },
        border = ambient.border(RmngColors.SurfaceLow),
        shape = RoundedCornerShape(ROW_CORNER),
        contentPadding = PaddingValues(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        transformation = SurfaceTransformation(spec),
        modifier = modifier
            .entrance(timeline, motion, 5 + stagger)
            .semantics { contentDescription = "${a.label.ifBlank { a.id }}: ${pct ?: 0} percent" },
    ) {
        Box(Modifier.size(ROW_GAUGE).align(Alignment.CenterVertically), contentAlignment = Alignment.Center) {
            // The card is `--surface-low`, so the tracks are a step lighter.
            Gauge(a.d7, ROW_GAUGE_STROKE, appearDelay = 260 + stagger * 90, modifier = Modifier.size(ROW_GAUGE), track = RmngColors.Surface)
            if (innerPct != null) {
                val innerSize = ROW_GAUGE - (ROW_GAUGE_STROKE + ROW_GAUGE_GAP) * 2
                Gauge(innerPct, ROW_INNER_STROKE, appearDelay = 380 + stagger * 90, modifier = Modifier.size(innerSize), track = RmngColors.Surface)
            }
        }
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f).align(Alignment.CenterVertically)) {
            val resets = UsageModel.resetsShort(now, a.d7ResetsAt)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    a.label.ifBlank { a.id },
                    style = RmngType.TitleS,
                    color = RmngColors.OnSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (pct != null && !compact) {
                    Spacer(Modifier.width(4.dp))
                    Text("$pct%", style = RmngType.TitleS, color = levelText(a.d7), maxLines = 1)
                }
            }
            // The 41 mm row is too narrow for the label and the percentage on one line: the
            // percentage leads the second line there, before the reset time without "resets".
            val second = buildAnnotatedString {
                if (compact && pct != null) {
                    withStyle(SpanStyle(color = levelText(a.d7))) { append("$pct%") }
                }
                val rest = listOfNotNull(if (compact) resets?.removePrefix("resets ") else resets, if (!a.assignable) "off" else null)
                rest.forEachIndexed { n, part ->
                    if (n > 0 || length > 0) append(" · ")
                    append(part)
                }
            }
            Text(second, style = RmngType.LabelS, color = RmngColors.OnSurfaceVar, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * The bezel gauges (Usage.dc.html): the full-screen progress ring, 12 dp wide and 2 dp in from
 * the edge, over a `--surface-low` track, and 4 dp inside it the 8 dp ring of [inner], with a
 * 3 dp tick across the outer ring at [pace]. Each sweeps clockwise from 12 o'clock.
 */
@Composable
private fun BezelGauges(value: Double?, inner: Double?, pace: Double?, appearDelay: Int, rings: Rings) {
    val outer = rememberSweep(value, appearDelay)
    val inside = rememberSweep(inner, appearDelay + 120)
    val tick = remember { Animatable(0f) }
    val motion = LocalMotion.current
    LaunchedEffect(Unit) {
        delay(if (motion.reduced) 0L else (appearDelay + 520).toLong())
        tick.animateTo(1f, motion.enter(Motion.MEDIUM_MS))
    }
    val outerColor by animateColorAsState(levelColor(value), motion.timed(Motion.MEDIUM_MS), label = "gauge color")
    val innerColor by animateColorAsState(levelColor(inner), motion.timed(Motion.MEDIUM_MS), label = "inner color")
    val pacePart = pace?.let { (it / 100.0).toFloat() }
    val ambient = LocalAmbient.current
    Canvas(Modifier.fillMaxSize()) {
        val a = ambient.dim
        val w = rings.big.toPx()
        val c = Offset(size.width / 2f, size.height / 2f)
        val r = size.minDimension / 2f - EDGE.toPx() - w / 2f
        ring(RmngColors.SurfaceLow, c, r, w, 1f, track = true, alpha = 1f - a)
        if (value != null) ring(outerColor, c, r, ambientWidth(w, a), outer.value)
        if (inner != null) {
            val iw = rings.inner.toPx()
            val ir = r - w / 2f - RING_GAP.toPx() - iw / 2f
            ring(RmngColors.SurfaceLow, c, ir, iw, 1f, track = true, alpha = 1f - a)
            ring(innerColor, c, ir, ambientWidth(iw, a), inside.value)
        }
        if (pacePart != null && tick.value > 0f) {
            val angle = (pacePart * 360f - 90f) * (PI.toFloat() / 180f)
            // In ambient the tick crosses the thin ring only, and keeps clear of the bezel.
            val from = lerp(r - w / 2f - 3.dp.toPx(), r - 4.dp.toPx(), a)
            val to = lerp(r + w / 2f + 1.dp.toPx(), minOf(r + 3.dp.toPx(), size.minDimension / 2f - AMBIENT_EDGE_PX), a)
            drawLine(
                RmngColors.OnSurface.copy(alpha = tick.value),
                Offset(c.x + from * cos(angle), c.y + from * sin(angle)),
                Offset(c.x + to * cos(angle), c.y + to * sin(angle)),
                strokeWidth = lerp(3.dp.toPx(), AMBIENT_ARC.toPx(), a),
                cap = StrokeCap.Round,
            )
        }
    }
}

/** A small gauge: one ring of [value] over its [track]. */
@Composable
private fun Gauge(value: Double?, stroke: Dp, appearDelay: Int, modifier: Modifier, track: Color = RmngColors.SurfaceLow) {
    val sweep = rememberSweep(value, appearDelay)
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    val color by animateColorAsState(levelColor(value), motion.timed(Motion.MEDIUM_MS), label = "mini color")
    Canvas(modifier) {
        val a = ambient.dim
        val w = stroke.toPx()
        val r = size.minDimension / 2f - w / 2f
        val c = Offset(size.width / 2f, size.height / 2f)
        ring(track, c, r, w, 1f, track = true, alpha = 1f - a)
        if (value != null) ring(color, c, r, ambientWidth(w, a), sweep.value)
    }
}

/**
 * A gauge's fill, 0 to 1: it sweeps to [value] over [GAUGE_SWEEP_MS] on the emphasized curve
 * after [appearDelay] the first time, and later changes spring to the new value.
 */
@Composable
private fun rememberSweep(value: Double?, appearDelay: Int): Animatable<Float, *> {
    val motion = LocalMotion.current
    val a = remember { Animatable(0f) }
    val first = remember { booleanArrayOf(true) }
    LaunchedEffect(value) {
        val v = ((value ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
        if (first[0]) {
            first[0] = false
            sweepIn(a, v, appearDelay, motion)
        } else {
            a.animateTo(v, motion.settle())
        }
    }
    return a
}

private suspend fun sweepIn(a: Animatable<Float, *>, target: Float, delayMs: Int, motion: MotionSpec) {
    if (motion.reduced) {
        a.snapTo(target)
        return
    }
    delay(delayMs.toLong())
    a.animateTo(target, motion.timed(GAUGE_SWEEP_MS, easing = Motion.EmphasizedDecelerate))
}

/** A gauge ring [w] px wide, thinned toward [AMBIENT_ARC] by the ambient [dim]. */
private fun DrawScope.ambientWidth(w: Float, dim: Float): Float = if (dim > 0f) lerp(w, AMBIENT_ARC.toPx(), dim) else w

private fun DrawScope.ring(color: Color, c: Offset, r: Float, w: Float, part: Float, track: Boolean = false, alpha: Float = 1f) {
    if (part <= 0f || alpha <= 0f) return
    if (track) {
        drawCircle(color, radius = r, center = c, style = Stroke(width = w), alpha = alpha)
        return
    }
    drawArc(
        color = color,
        startAngle = -90f,
        sweepAngle = 360f * part.coerceAtMost(1f),
        useCenter = false,
        topLeft = Offset(c.x - r, c.y - r),
        size = Size(r * 2, r * 2),
        style = Stroke(width = w, cap = StrokeCap.Round),
    )
}

/**
 * Text arriving on open (Usage.dc.html `.f`): fades and rises 6 dp over 400 ms, 200 ms plus the
 * stagger of [index] into the screen's [timeline] (elapsed ms since open).
 */
private fun Modifier.entrance(timeline: Animatable<Float, *>, motion: MotionSpec, index: Int): Modifier {
    val start = 200f + motion.stagger(index)
    return graphicsLayer {
        val local = if (motion.reduced) 1f else ((timeline.value - start) / 400f).coerceIn(0f, 1f)
        val p = Motion.EmphasizedDecelerate.transform(local)
        alpha = p
        translationY = (1f - p) * 6.dp.toPx()
    }
}

/** The title's top, as a share of the screen height: Usage.dc.html's y 96 of 456 px. */
private const val TITLE_TOP = 96f / 456f

/** The rings: the outer 2 dp in from the edge, the inner 4 dp inside it. */
private val EDGE = 2.dp
private val RING_GAP = 4.dp

/**
 * The ring widths (Wear Material 3 `CircularProgressIndicatorDefaults`: large and small
 * strokes, 12 and 8 dp, or 8 and 5 dp on a small screen) and what follows from them: the lens
 * clear 4 dp inside the inner ring, the gap between list items, and the room under the center.
 */
private enum class Rings(val big: Dp, val inner: Dp, val itemGap: Dp, val centerBottom: Dp) {
    Large(12.dp, 8.dp, 8.dp, 16.dp),
    // The center ends higher: the small gauges still start under the lens.
    Small(8.dp, 5.dp, 2.dp, 30.dp);

    val lensInset: Dp get() = EDGE + big + RING_GAP + inner + 4.dp
}

/** Wear Material 3's small screen: narrower than 225 dp. */
private val SMALL_SCREEN = 225.dp

/** The lens fades over 4 dp. */
private val LENS_FADE = 4.dp

/** Ends a layout [margin] under its first baseline: the numeral's descent holds no ink. */
private fun Modifier.toBaseline(margin: Dp): Modifier = layout { measurable, constraints ->
    val p = measurable.measure(constraints)
    val base = p[FirstBaseline]
    val h = if (base == AlignmentLine.Unspecified) p.height else minOf(p.height, base + margin.roundToPx())
    layout(p.width, h) { p.place(0, 0) }
}

/** An account row: a 28 dp gauge, its 7 day ring 4 dp wide and the inner window's 3 dp, 1.5 dp inside it. */
private val ROW_GAUGE = 28.dp
private val ROW_GAUGE_STROKE = 4.dp
private val ROW_INNER_STROKE = 3.dp
private val ROW_GAUGE_GAP = 1.5.dp
private val ROW_CORNER = 24.dp

/** Rows after this many share its entrance delay. */
private const val MAX_STAGGERED = 4
private const val GAUGE_SWEEP_MS = 1100
private const val TIMELINE_MS = 1_400f
