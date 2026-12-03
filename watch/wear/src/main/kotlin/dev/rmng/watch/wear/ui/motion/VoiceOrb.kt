package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.PI
import dev.rmng.watch.wear.ui.theme.RmngColors
import kotlin.math.cos
import kotlin.math.sin

/**
 * The colors of the voice orb (Voice.dc.html): emerald to speak, since what it hears lands as
 * the operator's green bubble, and rose to interrupt.
 */
enum class OrbTint(
    val light: Color,
    val mid: Color,
    val deep: Color,
    val ring: Color,
    /** The word being heard, at the end of the transcript line. */
    val word: Color,
    /** The header line, "To <title>" or "Interrupt <title>". */
    val label: Color,
) {
    SPEAK(RmngColors.MineSoft, RmngColors.Mine, RmngColors.MineDeep, RmngColors.MineTx.copy(alpha = 0.5f), RmngColors.MineTx, RmngColors.OnSurfaceVar),
    INTERRUPT(RmngColors.AttnTx, RmngColors.Attn, RmngColors.AttnDeep, RmngColors.AttnHi.copy(alpha = 0.5f), RmngColors.AttnTx, RmngColors.AttnTx),

    /** Gemini talking in a Talk call: neutral grey, since the words are not the operator's. */
    GEMINI(RmngColors.OnSurface, RmngColors.Idle, RmngColors.Surface, RmngColors.OnSurfaceVar.copy(alpha = 0.5f), RmngColors.OnSurface, RmngColors.OnSurfaceVar);

    /** The light that turns inside the orb: `--mine-hi`, rose-100 to interrupt, `--on-surface` for Gemini. */
    val sheen: Color get() = when (this) {
        SPEAK -> RmngColors.MineHi
        INTERRUPT -> RmngColors.OnAttnDeep
        GEMINI -> RmngColors.OnSurface
    }
}

/** How the orb is listening. */
enum class OrbMode {
    /** Hearing the operator: it swells with the voice level and sends out rings. */
    LISTENING,

    /** Speech ended, waiting for the final words: still, breathing slowly. */
    THINKING,

    /** Nothing usable came back: small and grey. */
    MISSED,
}

/**
 * The listening orb (`watch/design/DESIGN.md`, signature element 6; Voice.dc.html): a soft blob in the tint's
 * radial gradient that scales and wobbles with the voice [level] (0 to 1, smoothed by the
 * caller, read at draw time), a band of light turning inside it, a glow under it, and two rings
 * that leave it while it listens.
 *
 * It draws centered in its bounds at [radius]. [presence] (0 to 1, read at draw time) fades
 * the life in: the overlay raises it as the Speak button lands as this circle. In ambient
 * ([Ambient]) it is a still ring in the tint.
 */
@Composable
fun VoiceOrb(
    level: () -> Float,
    tint: OrbTint,
    mode: OrbMode,
    modifier: Modifier = Modifier,
    radius: Dp = 37.dp,
    presence: () -> Float = { 1f },
    clock: LiveClock = currentLiveClock(),
) {
    val motion = LocalMotion.current
    val listening by animateFloatAsState(if (mode == OrbMode.LISTENING) 1f else 0f, motion.settle(), label = "orb listening")
    val missed by animateFloatAsState(if (mode == OrbMode.MISSED) 1f else 0f, motion.settle(), label = "orb missed")
    val blob = remember { Path() }
    val ambient = LocalAmbient.current
    KeepTicking(clock)
    Canvas(modifier.clearAndSetSemantics { }) {
        val c = Offset(size.width / 2f, size.height / 2f)
        val pres = presence().coerceIn(0f, 1f)
        if (ambient.dim >= 1f) {
            val line = AMBIENT_ARC.toPx()
            drawCircle(tint.mid, radius = radius.toPx() - line / 2f, center = c, style = Stroke(width = line), alpha = pres)
            return@Canvas
        }
        val lv = (level().coerceIn(0f, 1f) * listening)
        val t = clock.millis
        // Voice.dc.html .level: 1.0 to 1.2. Missed shrinks to 82%.
        val breath = if (clock.animating) clock.wave(Motion.BREATHE_MS) else 0.5f
        val swell = 1f + 0.2f * lv + 0.03f * breath * (1f - listening)
        val r = radius.toPx() * swell * lerp(1f, 0.82f, missed)

        if (listening > 0f && clock.animating && pres > 0f) drawRings(c, radius.toPx(), tint, listening * pres, clock)

        // The glow: Voice.dc.html's 20 dp box shadow of the tint at 50%.
        val glow = (0.55f + 0.35f * lv) * pres * (1f - 0.7f * missed)
        drawCircle(
            Brush.radialGradient(
                0f to tint.mid.copy(alpha = glow),
                0.55f to tint.mid.copy(alpha = glow * 0.35f),
                1f to tint.mid.copy(alpha = 0f),
                center = c,
                radius = r * 1.9f,
            ),
            radius = r * 1.9f,
            center = c,
        )

        blobPath(blob, c, r, t, clock.animating, 1f + 1.3f * lv)
        val fill = Brush.radialGradient(
            0f to tint.light,
            0.45f to tint.mid,
            1f to tint.deep,
            center = Offset(c.x - 0.3f * r, c.y - 0.4f * r),
            radius = r * 1.91f,
        )
        val grey = Brush.radialGradient(
            0f to RmngColors.OnSurfaceVar,
            0.45f to RmngColors.Idle,
            1f to RmngColors.Surface,
            center = Offset(c.x - 0.3f * r, c.y - 0.4f * r),
            radius = r * 1.91f,
        )
        drawPath(blob, fill, alpha = pres * (1f - missed))
        if (missed > 0f) drawPath(blob, grey, alpha = pres * missed)

        // Voice.dc.html .core: light turning inside the orb once per 9 s, the sheen and the
        // highlight on opposite sides, so the turn reads without a seam at the center.
        clipPath(blob) {
            val turn = (if (clock.animating) clock.loop(Motion.ORB_TURN_MS) else 0.1f) * 2f * PI.toFloat()
            val a = Offset(c.x + cos(turn) * r * 0.42f, c.y + sin(turn) * r * 0.42f)
            val b = Offset(c.x - cos(turn) * r * 0.5f, c.y - sin(turn) * r * 0.5f)
            drawCircle(
                Brush.radialGradient(0f to tint.sheen.copy(alpha = 0.28f), 1f to tint.sheen.copy(alpha = 0f), center = a, radius = r * 0.85f),
                radius = r * 0.85f,
                center = a,
                alpha = pres * (1f - missed),
            )
            drawCircle(
                Brush.radialGradient(0f to tint.light.copy(alpha = 0.35f), 1f to tint.light.copy(alpha = 0f), center = b, radius = r * 0.75f),
                radius = r * 0.75f,
                center = b,
                alpha = pres * (1f - missed),
            )
        }
    }
}

/** The bounds the orb fills at rest in a box of [width] by [height] centered at [center]. */
fun orbBounds(center: Offset, radius: Float): Rect = Rect(center.x - radius, center.y - radius, center.x + radius, center.y + radius)

/** Two rings that leave the orb and fade, 1.2 s apart (Voice.dc.html `.ring`). */
private fun DrawScope.drawRings(c: Offset, base: Float, tint: OrbTint, strength: Float, clock: LiveClock) {
    // Voice.dc.html: 180 px rings around a 148 px orb, from 70% to 150%, .6 to 0 opacity.
    val ringR = base * (90f / 74f)
    for (j in 0..1) {
        val e = Motion.Ripple.transform(clock.loop(Motion.ORB_RING_MS, j * Motion.ORB_RING_MS / 2))
        val scale = lerp(0.7f, 1.5f, e)
        val alpha = (1f - e) * strength * tint.ring.alpha * 1.2f
        drawCircle(tint.ring.copy(alpha = alpha.coerceIn(0f, 1f)), radius = ringR * scale - 1.dp.toPx(), center = c, style = Stroke(width = 2.dp.toPx()))
    }
}

/**
 * The orb's outline: a circle with three slow harmonics on it, so it never sits still while
 * it listens (Voice.dc.html `.orb` border radius morph). [energy] grows them with the voice.
 */
private fun blobPath(path: Path, c: Offset, r: Float, t: Long, animating: Boolean, energy: Float) {
    path.reset()
    val n = 72
    val tt = if (animating) t.toFloat() else 0f
    val p2 = tt / 5000f * 2f * PI.toFloat()
    val p3 = -tt / 3700f * 2f * PI.toFloat()
    val p4 = tt / 2900f * 2f * PI.toFloat()
    for (i in 0..n) {
        val a = i.toFloat() / n * 2f * PI.toFloat()
        val wob = 0.030f * sin(2f * a + p2) + 0.018f * sin(3f * a + p3) + 0.009f * sin(4f * a + p4)
        val rr = r * (1f + wob * energy)
        val x = c.x + rr * cos(a)
        val y = c.y + rr * sin(a)
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
}
