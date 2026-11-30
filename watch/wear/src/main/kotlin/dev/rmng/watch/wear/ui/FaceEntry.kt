package dev.rmng.watch.wear.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ListSubHeader
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import dev.rmng.watch.wear.face.FaceState
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.KeepTicking
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.border
import dev.rmng.watch.wear.ui.motion.colors
import dev.rmng.watch.wear.ui.motion.LiveClock
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.currentLiveClock
import dev.rmng.watch.wear.ui.theme.RmngColors
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** What a tap on the watch face entry does. */
enum class FaceAction { INSTALL, ACTIVATE, ASK_PERMISSION, OPEN_SETTINGS, RECHECK }

/**
 * The mark in the middle of the entry's ring glyph. It also picks the entry's colors.
 * [CHECKING] spins as [BUSY] does, for a read the operator did not start.
 */
enum class FaceMark { NONE, CHECKING, BUSY, CHECK, ALERT, CROSS }

/** The watch face entry for one [FaceState]: its two lines, what a tap does, and its mark. */
data class FaceEntryUi(val label: String, val detail: String, val action: FaceAction?, val mark: FaceMark) {
    companion object {
        /** Null for [FaceState.Hidden]: the entry does not show. */
        fun of(state: FaceState): FaceEntryUi? = when (state) {
            FaceState.Hidden -> null
            FaceState.Checking -> FaceEntryUi("RMNG watch face", "Checking the watch", null, FaceMark.CHECKING)
            FaceState.Ready -> FaceEntryUi(INSTALL, "The fleet ring as your watch face", FaceAction.INSTALL, FaceMark.NONE)
            is FaceState.Working -> when (state.step) {
                FaceState.Working.Step.ADDING -> FaceEntryUi("Installing watch face", "Adding it to your watch faces", null, FaceMark.BUSY)
                FaceState.Working.Step.UPDATING -> FaceEntryUi("Updating watch face", "Installing the newer face", null, FaceMark.BUSY)
                FaceState.Working.Step.ACTIVATING -> FaceEntryUi("Setting watch face", "Making it your watch face", null, FaceMark.BUSY)
            }
            is FaceState.Installed -> when {
                state.active -> FaceEntryUi("RMNG watch face", "Your watch face now", FaceAction.RECHECK, FaceMark.CHECK)
                state.canActivate -> FaceEntryUi("Use RMNG watch face", "Installed. Tap to make it your face", FaceAction.ACTIVATE, FaceMark.NONE)
                else -> FaceEntryUi("RMNG watch face", "Installed. Touch and hold your watch face to pick it", FaceAction.RECHECK, FaceMark.NONE)
            }
            is FaceState.NeedsPermission ->
                if (state.canAsk) {
                    FaceEntryUi("Allow face change", "RMNG asks before it sets your watch face", FaceAction.ASK_PERMISSION, FaceMark.ALERT)
                } else {
                    FaceEntryUi("Allow face change", "Allow it in RMNG's app settings", FaceAction.OPEN_SETTINGS, FaceMark.ALERT)
                }
            FaceState.NoSlot -> FaceEntryUi("No watch face slot left", "Remove a face RMNG added, then tap to retry", FaceAction.INSTALL, FaceMark.ALERT)
            is FaceState.Failed -> FaceEntryUi("Watch face failed", state.reason, FaceAction.INSTALL, FaceMark.CROSS)
        }

        const val INSTALL = "Install RMNG watch face"
    }
}

/**
 * The watch face section of Settings: a header and one button that carries the install state.
 * Nothing shows for [FaceState.Hidden].
 */
fun TransformingLazyColumnScope.faceItems(state: FaceState, spec: TransformationSpec, onAction: (FaceAction) -> Unit) {
    val ui = FaceEntryUi.of(state) ?: return
    item(key = "face:header") {
        ListSubHeader(modifier = Modifier.listItem(this, spec), transformation = surface(spec)) { Text("Watch face") }
    }
    item(key = "face") {
        FaceButton(ui, onAction, Modifier.listItem(this, spec), surface(spec))
    }
}

@Composable
private fun FaceButton(
    ui: FaceEntryUi,
    onAction: (FaceAction) -> Unit,
    modifier: Modifier,
    transformation: SurfaceTransformation,
) {
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    val base = ButtonDefaults.filledTonalButtonColors()
    val (container, content, secondary) = when (ui.mark) {
        FaceMark.ALERT -> Triple(RmngColors.WaitDeep, RmngColors.WaitTx, RmngColors.OnSurfaceVar)
        FaceMark.CROSS -> Triple(RmngColors.AttnDeep, RmngColors.OnAttnDeep, RmngColors.AttnTx)
        else -> Triple(base.containerColor, base.contentColor, base.secondaryContentColor)
    }
    val containerColor by animateColorAsState(container, motion.timed(Motion.SHORT_MS), label = "face container")
    val contentColor by animateColorAsState(content, motion.timed(Motion.SHORT_MS), label = "face content")
    val secondaryColor by animateColorAsState(secondary, motion.timed(Motion.SHORT_MS), label = "face secondary")
    Button(
        onClick = { ui.action?.let(onAction) },
        modifier = modifier,
        colors = ambient.colors(
            ButtonDefaults.filledTonalButtonColors(
                containerColor = containerColor,
                contentColor = contentColor,
                secondaryContentColor = secondaryColor,
                iconColor = contentColor,
            ),
        ),
        border = ambient.border(container),
        transformation = transformation,
        icon = { FaceGlyph(ui.mark, Modifier.size(24.dp).align(Alignment.Center)) },
        label = { RollingLine(ui.label, maxLines = 2) },
        secondaryLabel = { RollingLine(ui.detail, maxLines = 3) },
    )
}

/**
 * A button line that rolls to new text over [Motion.MEDIUM_MS]: the old line slides up and
 * fades in the first [LEAVE_SHARE] (emphasized accelerate), the new one rises into place from
 * [ENTER_AT] (emphasized decelerate), and the line's height springs to fit
 * ([Motion.SETTLE_DAMPING]). Both lines are in the frame the text changes, so no frame shows
 * neither.
 */
@Composable
private fun RollingLine(text: String, maxLines: Int) {
    val motion = LocalMotion.current
    val travel = with(LocalDensity.current) { motion.travel(8.dp.toPx()) }
    // The text of the last composition, so a change knows what it replaces.
    val last = remember { arrayOf(text) }
    val leaving = remember(text) { last[0].takeIf { it != text } }
    SideEffect { last[0] = text }
    // Linear time through the change. Each line applies its own curve.
    val time = remember(text) { Animatable(if (leaving == null) 1f else 0f) }
    var rolling by remember(text) { mutableStateOf(leaving != null) }
    LaunchedEffect(time) {
        time.animateTo(1f, motion.timed(Motion.MEDIUM_MS, easing = LinearEasing))
        rolling = false
    }
    Layout(
        content = {
            Text(
                text,
                Modifier.graphicsLayer {
                    val e = Motion.EmphasizedDecelerate.transform(((time.value - ENTER_AT) / (1f - ENTER_AT)).coerceIn(0f, 1f))
                    alpha = e
                    translationY = travel * (1f - e)
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                },
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
            if (rolling && leaving != null) {
                Text(
                    leaving,
                    Modifier.graphicsLayer {
                        val x = (time.value / LEAVE_SHARE).coerceIn(0f, 1f)
                        alpha = 1f - x
                        translationY = -travel * Motion.EmphasizedAccelerate.transform(x)
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    },
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        modifier = Modifier.animateContentSize(motion.settle(IntSize.VisibilityThreshold)),
    ) { measurables, constraints ->
        // The new line alone sets the size. The old one keeps its own height while it leaves.
        val line = measurables[0].measure(constraints)
        val old = measurables.getOrNull(1)?.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        layout(line.width, line.height) {
            line.place(0, 0)
            old?.place(0, 0)
        }
    }
}

/** The share of a [RollingLine] change in which the old line leaves. */
private const val LEAVE_SHARE = 0.4f

/** Where in a [RollingLine] change the new line starts to rise. */
private const val ENTER_AT = 0.15f

/**
 * The RMNG watch face's ring in miniature: one arc per state group, from 12 o'clock, in the
 * fleet's colors. [FaceMark.BUSY] and [FaceMark.CHECKING] spin it thinner, with shortened
 * arcs. When the spin ends the ring winds forward into place, as the face does on wake
 * (emphasized decelerate), and thickens, and the mark draws itself in the middle (path trim,
 * [Motion.BOUNCY_DAMPING] spring): a check, a cross or an exclamation mark. The alert and
 * failure marks dim the ring to grey.
 *
 * A glyph that first shows with a mark draws it at once. After [FaceMark.BUSY] work, the check
 * plays the confirm haptic and the cross the heavy one, on the frame the mark starts.
 */
@Composable
fun FaceGlyph(mark: FaceMark, modifier: Modifier = Modifier, clock: LiveClock = currentLiveClock()) {
    val motion = LocalMotion.current
    val haptics = LocalHaptics.current
    val spinning = mark == FaceMark.BUSY || mark == FaceMark.CHECKING
    val drawn = mark == FaceMark.CHECK || mark == FaceMark.CROSS || mark == FaceMark.ALERT
    val dims = mark == FaceMark.ALERT || mark == FaceMark.CROSS
    val markProgress = remember { Animatable(if (drawn) 1f else 0f) }
    val pop = remember { Animatable(1f) }
    // 1 while spinning: the arcs shorten to a loader's dashes.
    val dash = remember { Animatable(if (spinning) 1f else 0f) }
    // The ring's stroke as a share of its full width: thinner while spinning.
    val weight = remember { Animatable(if (spinning) SPIN_WEIGHT else 1f) }
    // 0 to 1 over the wind from where the spin stopped to 12 o'clock.
    val wind = remember { Animatable(1f) }
    val dim = remember { Animatable(if (dims) 1f else 0f) }
    // Where the spin was on the last frame drawn. The draw phase writes it, so reading it here
    // costs no recomposition.
    val spinAt = remember { floatArrayOf(0f) }
    val windFrom = remember(spinning) { if (spinning) 0f else spinAt[0] }
    val windTo = if (windFrom == 0f) 0f else if (360f - windFrom < MIN_WIND) 720f else 360f
    // Whether the last spin was work the operator started, which earns a haptic.
    val worked = remember { booleanArrayOf(false) }
    LaunchedEffect(mark) {
        coroutineScope {
            launch { dim.animateTo(if (dims) 1f else 0f, motion.timed(Motion.MEDIUM_MS)) }
            if (spinning) {
                if (mark == FaceMark.BUSY) worked[0] = true
                wind.snapTo(0f)
                launch { markProgress.animateTo(0f, motion.exit(Motion.MICRO_MS)) }
                launch { weight.animateTo(SPIN_WEIGHT, motion.settle()) }
                dash.animateTo(1f, motion.settle())
                return@coroutineScope
            }
            launch { dash.animateTo(0f, motion.settle()) }
            launch { weight.animateTo(1f, motion.enter(Motion.LONG_MS)) }
            launch { wind.animateTo(1f, motion.enter(Motion.LONG_MS)) }
            if (drawn && markProgress.value < 1f) {
                if (worked[0]) {
                    when (mark) {
                        FaceMark.CHECK -> haptics.onFrame(Haptic.CONFIRM)
                        FaceMark.CROSS -> haptics.onFrame(Haptic.HEAVY)
                        else -> Unit
                    }
                }
                worked[0] = false
                pop.snapTo(if (motion.reduced) 1f else 0.6f)
                launch { pop.animateTo(1f, motion.bouncy()) }
                markProgress.animateTo(1f, motion.bouncy(visibilityThreshold = 0.002f))
            } else if (!drawn) {
                worked[0] = false
                markProgress.animateTo(0f, motion.exit(Motion.SHORT_MS))
            }
        }
    }
    KeepTicking(clock, spinning)
    val path = remember { Path() }
    val part = remember { Path() }
    val measure = remember { PathMeasure() }
    Canvas(modifier) {
        val w = size.minDimension
        val stroke = w * RING_STROKE * weight.value
        val r = (w - w * RING_STROKE) / 2f
        val c = Offset(size.width / 2f, size.height / 2f)
        val angle = if (spinning) {
            (if (clock.animating) clock.loop(Motion.SWEEP_MS) * 360f else 0f).also { spinAt[0] = it }
        } else {
            windFrom + (windTo - windFrom) * wind.value
        }
        val d = dim.value
        val k = 1f - 0.5f * dash.value
        rotate(angle, c) {
            var start = -90f
            val free = 360f - GAP * SEGMENTS.size
            for ((color, share) in SEGMENTS) {
                val sweep = free * share / SEGMENT_TOTAL
                drawArc(
                    lerp(color, RmngColors.Surface, d * 0.7f),
                    startAngle = start,
                    sweepAngle = sweep * k,
                    useCenter = false,
                    topLeft = Offset(c.x - r, c.y - r),
                    size = Size(r * 2, r * 2),
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                start += sweep + GAP
            }
        }
        val m = markProgress.value
        if (m > 0f) {
            val color = when (mark) {
                FaceMark.CROSS -> RmngColors.AttnHi
                FaceMark.ALERT -> RmngColors.WaitTx
                else -> RmngColors.MineTx
            }
            scale(pop.value * MARK_SCALE, c) {
                when (mark) {
                    FaceMark.CROSS -> drawCross(path, measure, part, color, m, w * 0.15f)
                    FaceMark.ALERT -> drawAlert(path, measure, part, color, m, w * 0.15f)
                    else -> drawCheck(path, measure, part, color, m, w * 0.15f)
                }
            }
        }
    }
}

/** The four state groups at the mockup fleet's proportions: 2 need you, 4 working, 2 idle, 1 offline. */
private val SEGMENTS: List<Pair<Color, Float>> = listOf(
    RmngColors.Attn to 2f,
    RmngColors.Work to 4f,
    RmngColors.Idle to 2f,
    RmngColors.Off to 1f,
)
private val SEGMENT_TOTAL = SEGMENTS.sumOf { it.second.toDouble() }.toFloat()
private const val GAP = 24f
private const val RING_STROKE = 0.11f
private const val SPIN_WEIGHT = 0.6f
private const val MARK_SCALE = 0.62f

/** Less forward travel than this, and the ring winds one more turn: a stop must read as a settle. */
private const val MIN_WIND = 24f

/** StatusGlyph's check: M5 12.5 l4.5 4.5 L19 7.5 in a 24 box, trimmed to [t]. */
private fun DrawScope.drawCheck(path: Path, measure: PathMeasure, part: Path, color: Color, t: Float, stroke: Float) {
    val k = size.minDimension / 24f
    path.reset()
    path.moveTo(5f * k, 12.5f * k)
    path.lineTo(9.5f * k, 17f * k)
    path.lineTo(19f * k, 7.5f * k)
    trim(path, measure, part, t)
    drawPath(part, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** Two strokes, the second following the first. */
private fun DrawScope.drawCross(path: Path, measure: PathMeasure, part: Path, color: Color, t: Float, stroke: Float) {
    val k = size.minDimension / 24f
    val style = Stroke(width = stroke, cap = StrokeCap.Round)
    path.reset()
    path.moveTo(7f * k, 7f * k)
    path.lineTo(17f * k, 17f * k)
    trim(path, measure, part, (t * 2f).coerceIn(0f, 1f))
    drawPath(part, color, style = style)
    val b = (t * 2f - 1f).coerceIn(0f, 1f)
    if (b > 0f) {
        path.reset()
        path.moveTo(17f * k, 7f * k)
        path.lineTo(7f * k, 17f * k)
        trim(path, measure, part, b)
        drawPath(part, color, style = style)
    }
}

/** A bar drawn down from the top, then the dot under it. */
private fun DrawScope.drawAlert(path: Path, measure: PathMeasure, part: Path, color: Color, t: Float, stroke: Float) {
    val k = size.minDimension / 24f
    path.reset()
    path.moveTo(12f * k, 5f * k)
    path.lineTo(12f * k, 13.5f * k)
    trim(path, measure, part, (t * 1.4f).coerceIn(0f, 1f))
    drawPath(part, color, style = Stroke(width = stroke, cap = StrokeCap.Round))
    val dot = ((t - 0.6f) / 0.4f).coerceIn(0f, 1f)
    if (dot > 0f) drawCircle(color, radius = stroke * 0.62f * dot, center = Offset(12f * k, 18.5f * k))
}

private fun trim(path: Path, measure: PathMeasure, out: Path, t: Float) {
    out.reset()
    measure.setPath(path, false)
    // A spring overshoots past 1: the mark is whole from there.
    measure.getSegment(0f, measure.length * t.coerceIn(0f, 1f), out, true)
}
