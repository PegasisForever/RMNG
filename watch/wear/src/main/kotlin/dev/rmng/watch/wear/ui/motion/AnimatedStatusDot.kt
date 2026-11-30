package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.rmng.watch.wear.core.Dot
import dev.rmng.watch.wear.core.SessionDot
import dev.rmng.watch.wear.ui.theme.RmngColors

/** What a status dot shows. One per state color in DESIGN.md. */
enum class DotState {
    ATTENTION, WORKING, IDLE, OFFLINE, UNKNOWN, WAITING;

    val color: Color get() = when (this) {
        ATTENTION -> RmngColors.Attn
        WORKING -> RmngColors.Work
        IDLE -> RmngColors.Idle
        OFFLINE -> RmngColors.Off
        UNKNOWN, WAITING -> RmngColors.Wait
    }

    val label: String get() = when (this) {
        ATTENTION -> "needs you"
        WORKING -> "working"
        IDLE -> "idle"
        OFFLINE -> "offline"
        UNKNOWN -> "no reading"
        WAITING -> "waiting"
    }

    companion object {
        fun of(dot: Dot): DotState = when (dot) {
            Dot.UNREAD -> ATTENTION
            Dot.WORKING -> WORKING
            Dot.IDLE -> IDLE
            Dot.OFFLINE -> OFFLINE
            Dot.UNKNOWN -> UNKNOWN
        }

        fun of(dot: SessionDot): DotState = when (dot) {
            SessionDot.BUSY -> WORKING
            SessionDot.WAITING -> WAITING
            SessionDot.IDLE -> IDLE
            SessionDot.OTHER -> UNKNOWN
        }
    }
}

/**
 * A status dot that moves with its state: working has a thin arc spinning around a smaller
 * core (one turn per [Motion.SWEEP_MS]), attention breathes and sends out a soft halo,
 * waiting breathes in amber, no reading is a hollow amber ring. A state change crossfades the
 * color and morphs the core, the arc and the ring into each other.
 *
 * The halo draws up to 5 dp outside [size]: leave room or let it overlap its neighbors. In
 * ambient ([Ambient]) every state is a still ring in its color.
 */
@Composable
fun AnimatedStatusDot(
    state: DotState,
    modifier: Modifier = Modifier,
    size: Dp = 12.dp,
    clock: LiveClock = currentLiveClock(),
) {
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    val color by animateColorAsState(state.color, motion.timed(Motion.SHORT_MS), label = "dot color")
    val workingState = animateFloatAsState(if (state == DotState.WORKING) 1f else 0f, motion.settle(), label = "dot working")
    val working by workingState
    val hollow by animateFloatAsState(if (state == DotState.UNKNOWN) 1f else 0f, motion.settle(), label = "dot hollow")
    val breathingState = animateFloatAsState(
        if (state == DotState.ATTENTION || state == DotState.WAITING) 1f else 0f,
        motion.timed(Motion.MEDIUM_MS),
        label = "dot breathing",
    )
    val breathing by breathingState
    // An idle, offline or unknown dot needs no frames: it neither holds the clock nor reads it.
    val moving by remember { derivedStateOf { workingState.value > 0f || breathingState.value > 0f } }
    KeepTicking(clock, moving)
    Canvas(modifier.size(size).semantics { contentDescription = state.label }) {
        val r = this.size.minDimension / 2f
        val c = Offset(r, r)
        val a = ambient.dim
        if (a > 0f) {
            val w = AMBIENT_DOT_RING.toPx()
            drawCircle(color, radius = r - w / 2f, center = c, style = Stroke(width = w), alpha = a)
        }
        if (a >= 1f) return@Canvas

        // Attention halo: a ring that leaves the dot and fades, once per breath.
        if (breathing > 0f && clock.animating) {
            val p = clock.loop(Motion.BREATHE_MS)
            val eased = Motion.EmphasizedDecelerate.transform(p)
            val spread = 5.dp.toPx() * eased
            drawCircle(color.copy(alpha = 0.5f * (1f - eased) * breathing), radius = r + spread, center = c)
        }

        // The core: full size at rest, a quarter smaller inside the working arc.
        val core = lerp(r, r * 0.5f, working)
        val coreAlpha = if (breathing > 0f) lerp(1f, 0.82f + 0.18f * clock.wave(), breathing) else 1f
        if (hollow < 1f) {
            drawCircle(color.copy(alpha = coreAlpha * (1f - hollow)), radius = core * (1f - 0.25f * hollow), center = c)
        }
        if (hollow > 0f) {
            val w = 2.dp.toPx()
            drawCircle(color.copy(alpha = hollow), radius = r - w / 2f, center = c, style = Stroke(width = w))
        }

        // Working: a comet arc spins around the core.
        if (working > 0f) {
            val stroke = 1.5.dp.toPx()
            val arcR = r - stroke / 2f
            val angle = if (clock.animating) clock.loop(Motion.SWEEP_MS) * 360f else -90f
            val sweep = 130f
            rotate(angle, c) {
                drawArc(
                    brush = Brush.sweepGradient(
                        0f to RmngColors.WorkTx.copy(alpha = 0f),
                        sweep / 360f to RmngColors.WorkTx.copy(alpha = working),
                        center = c,
                    ),
                    startAngle = 0f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(c.x - arcR, c.y - arcR),
                    size = androidx.compose.ui.geometry.Size(arcR * 2, arcR * 2),
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
    }
}

/** A status dot's ring in ambient. */
private val AMBIENT_DOT_RING = 1.5.dp
