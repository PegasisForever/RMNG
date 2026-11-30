package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.rmng.watch.wear.ui.theme.RmngColors

/** What the session halo shows. */
enum class HaloState { BUSY, WAITING, IDLE }

/**
 * The session's state at the very edge of the screen, readable from across a desk
 * (Session.dc.html, Waiting.dc.html): a [width] ring at the bezel.
 *
 * - BUSY: a blue arc with a long gradient tail sweeps the bezel once per [Motion.SWEEP_MS]:
 *   clear for 230 degrees, `--work` at 90% by 350, `--work-hi` at its head.
 * - WAITING: the edge turns amber with a soft inner glow of `--wait` at 35%, and pulses
 *   ([Motion.BREATHE_MS]).
 * - IDLE: the halo fades out over [Motion.LONG_MS].
 *
 * Changes between states crossfade. Reduced motion shows the busy arc still at 12 o'clock and
 * the amber edge at full strength. In ambient ([Ambient]) the halo is a still [AMBIENT_ARC]
 * ring in the state's color, [AMBIENT_EDGE_PX] in from the bezel, with no glow.
 */
@Composable
fun BezelHalo(
    state: HaloState,
    modifier: Modifier = Modifier,
    width: Dp = 5.dp,
    clock: LiveClock = currentLiveClock(),
) {
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    val busyState = animateFloatAsState(
        if (state == HaloState.BUSY) 1f else 0f,
        if (state == HaloState.IDLE) motion.timed(Motion.LONG_MS, easing = Motion.EmphasizedAccelerate) else motion.timed(Motion.MEDIUM_MS),
        label = "halo busy",
    )
    val busy by busyState
    val waitingState = animateFloatAsState(
        if (state == HaloState.WAITING) 1f else 0f,
        if (state == HaloState.IDLE) motion.timed(Motion.LONG_MS, easing = Motion.EmphasizedAccelerate) else motion.timed(Motion.MEDIUM_MS),
        label = "halo waiting",
    )
    val waiting by waitingState
    val moving by remember { derivedStateOf { busyState.value > 0f || waitingState.value > 0f } }
    KeepTicking(clock, moving)
    Canvas(modifier.fillMaxSize().clearAndSetSemantics { }) {
        val w = width.toPx()
        val c = Offset(size.width / 2f, size.height / 2f)
        val edge = size.minDimension / 2f
        val r = edge - w / 2f
        val a = ambient.dim

        if (a > 0f) {
            val line = AMBIENT_ARC.toPx()
            val ar = edge - AMBIENT_EDGE_PX - line / 2f
            if (busy > 0f) drawCircle(RmngColors.Work, radius = ar, center = c, style = Stroke(width = line), alpha = a * busy)
            if (waiting > 0f) drawCircle(RmngColors.Wait, radius = ar, center = c, style = Stroke(width = line), alpha = a * waiting)
        }
        if (a >= 1f) return@Canvas

        if (busy > 0f) {
            val angle = clock.loop(Motion.SWEEP_MS) * 360f
            val clear = RmngColors.Work.copy(alpha = 0f)
            val brush = Brush.sweepGradient(
                0f to clear,
                230f / 360f to clear,
                350f / 360f to RmngColors.Work.copy(alpha = 0.9f),
                1f to RmngColors.WorkHi,
                center = c,
            )
            // The gradient's bright end leads: rotate so the head sits at [angle] from 12 o'clock.
            rotate(angle - 90f, c) {
                drawCircle(brush, radius = r, center = c, style = Stroke(width = w), alpha = busy * (1f - a))
            }
        }

        if (waiting > 0f) {
            val pulse = lerp(0.45f, 1f, clock.wave(Motion.BREATHE_MS))
            val shown = waiting * pulse * (1f - a)
            // Waiting.dc.html's inset glow: 80 px of blur at 35%, about 40 dp deep.
            val glow = 40.dp.toPx()
            fun at(inset: Float) = ((edge - inset) / edge).coerceIn(0f, 1f)
            val amber = RmngColors.Wait
            drawCircle(
                Brush.radialGradient(
                    0f to amber.copy(alpha = 0f),
                    at(glow) to amber.copy(alpha = 0f),
                    at(glow * 0.5f) to amber.copy(alpha = 0.35f * 0.16f),
                    at(w) to amber.copy(alpha = 0.35f * 0.4f),
                    1f to amber.copy(alpha = 0.35f * 0.5f),
                    center = c,
                    radius = edge,
                ),
                radius = edge,
                center = c,
                alpha = shown,
            )
            drawCircle(amber, radius = r, center = c, style = Stroke(width = w), alpha = shown)
        }
    }
}
