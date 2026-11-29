package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.rmng.watch.wear.ui.theme.RmngColors
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** What a [StatusGlyph] shows. */
enum class GlyphState {
    /** A small arc spinning: a tool running, a message on its way. */
    RUNNING,

    /** A drawn check. */
    DONE,

    /** A drawn cross. */
    FAILED,

    /** A still dim dot: finished without a reading. */
    STILL,
}

/**
 * The glyph of a tool chip and of a sent message (Session.dc.html): a spinning arc while in
 * flight that morphs into a check (or a cross) when the result arrives. The arc closes up and
 * fades as the mark draws itself (path trim, [Motion.BOUNCY_DAMPING] spring) and pops from 60%.
 *
 * A glyph that first shows already done or failed draws its mark at once: the morph plays only
 * for a change seen on screen. [onMark] runs on the frame the mark starts drawing (for the
 * delivery haptic).
 */
@Composable
fun StatusGlyph(
    state: GlyphState,
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
    runningColor: Color = RmngColors.Work,
    doneColor: Color = RmngColors.OnSurfaceVar,
    failedColor: Color = RmngColors.AttnHi,
    stillColor: Color = RmngColors.OnSurfaceVar,
    clock: LiveClock = currentLiveClock(),
    onMark: (() -> Unit)? = null,
) {
    val motion = LocalMotion.current
    val final = state == GlyphState.DONE || state == GlyphState.FAILED
    // 0: the arc, 1: the mark. Starts at the mark when the glyph first shows finished.
    val mark = remember { Animatable(if (final) 1f else 0f) }
    val pop = remember { Animatable(1f) }
    LaunchedEffect(final) {
        if (final && mark.value < 1f) {
            onMark?.invoke()
            pop.snapTo(if (motion.reduced) 1f else 0.6f)
            coroutineScope {
                launch { pop.animateTo(1f, motion.bouncy()) }
                mark.animateTo(1f, motion.bouncy(visibilityThreshold = 0.002f))
            }
        } else if (!final) {
            mark.snapTo(0f)
        }
    }
    val markColor = if (state == GlyphState.FAILED) failedColor else doneColor
    val color by animateColorAsState(if (final) markColor else if (state == GlyphState.STILL) stillColor else runningColor, motion.timed(Motion.SHORT_MS), label = "glyph color")
    // The arc spins until the mark has mostly drawn over it (see arcAlpha below).
    val arcShown by remember { derivedStateOf { mark.value < 0.625f } }
    KeepTicking(clock, state != GlyphState.STILL && arcShown)
    val check = remember { Path() }
    val cross = remember { Path() }
    val measure = remember { PathMeasure() }
    val part = remember { Path() }
    Canvas(modifier.size(size).semantics { contentDescription = state.label }) {
        val m = mark.value.coerceAtLeast(0f)
        val w = this.size.minDimension
        val stroke = w * 0.15f
        val c = Offset(w / 2f, w / 2f)

        // The arc: Session.dc.html draws r 5.5 of 14 with a 12 of 40 dash, one turn per 1.2 s.
        val arcAlpha = (1f - m * 1.6f).coerceIn(0f, 1f)
        if (state == GlyphState.STILL && m <= 0f) {
            drawCircle(color, radius = w * 0.14f, center = c)
        } else if (arcAlpha > 0f) {
            val r = w * (5.5f / 14f)
            val sweep = lerp(124f, 330f, m.coerceIn(0f, 1f))
            val angle = if (clock.animating) clock.loop(Motion.SPIN_MS) * 360f else -90f
            rotate(angle, c) {
                drawArc(
                    color.copy(alpha = color.alpha * arcAlpha),
                    startAngle = 0f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(c.x - r, c.y - r),
                    size = Size(r * 2, r * 2),
                    style = Stroke(width = w * (2f / 14f), cap = StrokeCap.Round),
                )
            }
        }
        if (m > 0f) {
            val s = pop.value
            scale(s, c) {
                if (state == GlyphState.FAILED) drawCross(cross, measure, part, color, m, stroke) else drawCheck(check, measure, part, color, m, stroke)
            }
        }
    }
}

private val GlyphState.label: String get() = when (this) {
    GlyphState.RUNNING -> "running"
    GlyphState.DONE -> "done"
    GlyphState.FAILED -> "failed"
    GlyphState.STILL -> "stopped"
}

/** Session.dc.html's check: M5 12.5 l4.5 4.5 L19 7.5 in a 24 box, trimmed to [t]. */
private fun DrawScope.drawCheck(path: Path, measure: PathMeasure, part: Path, color: Color, t: Float, stroke: Float) {
    val k = size.minDimension / 24f
    path.reset()
    path.moveTo(5f * k, 12.5f * k)
    path.lineTo(9.5f * k, 17f * k)
    path.lineTo(19f * k, 7.5f * k)
    trimmed(path, measure, part, t)
    drawPath(part, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** Voice.dc.html's cross: two strokes, the second following the first. */
private fun DrawScope.drawCross(path: Path, measure: PathMeasure, part: Path, color: Color, t: Float, stroke: Float) {
    val k = size.minDimension / 24f
    val style = Stroke(width = stroke, cap = StrokeCap.Round)
    val a = (t * 2f).coerceIn(0f, 1f)
    val b = (t * 2f - 1f).coerceIn(0f, 1f)
    path.reset()
    path.moveTo(7f * k, 7f * k)
    path.lineTo(17f * k, 17f * k)
    trimmed(path, measure, part, a)
    drawPath(part, color, style = style)
    if (b > 0f) {
        path.reset()
        path.moveTo(17f * k, 7f * k)
        path.lineTo(7f * k, 17f * k)
        trimmed(path, measure, part, b)
        drawPath(part, color, style = style)
    }
}

private fun trimmed(path: Path, measure: PathMeasure, out: Path, t: Float) {
    out.reset()
    measure.setPath(path, false)
    // A spring overshoots past 1: the mark is whole from there.
    measure.getSegment(0f, measure.length * t.coerceIn(0f, 1f), out, true)
}
