package dev.rmng.watch.wear.ui.motion

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.circle
import androidx.graphics.shapes.star
import androidx.graphics.shapes.toPath
import dev.rmng.watch.wear.ui.theme.RmngColors

/**
 * The Material 3 Expressive loading indicator: a soft shape that morphs through seven forms
 * (burst, cookie, pentagon, clover, sun, six cookie, circle) while it turns. Each morph takes
 * [STEP_MS] on an overshooting curve and adds a quarter turn, over a slow constant spin.
 * Reduced motion shows the cookie, still. In ambient ([Ambient]) the still cookie is an
 * outline, and the plate goes.
 *
 * [contained] puts it on a round [containerColor] plate, for loading over content.
 */
@Composable
fun MorphingLoader(
    modifier: Modifier = Modifier,
    color: Color = RmngColors.Work,
    size: Dp = 48.dp,
    contained: Boolean = false,
    containerColor: Color = RmngColors.Surface,
    clock: LiveClock = currentLiveClock(),
) {
    val morphs = remember { LoaderShapes.morphs }
    val path = remember { android.graphics.Path() }
    val ambient = LocalAmbient.current
    KeepTicking(clock)
    Canvas(modifier.size(size).semantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate }) {
        val half = this.size.minDimension / 2f
        val outline = ambient.dim >= 1f
        if (contained && !outline) drawCircle(containerColor, radius = half)
        val shapeRadius = half * if (contained) 0.62f else 0.92f
        val t = clock.millis
        val step = if (clock.animating) (t / STEP_MS).toInt() else 1
        val local = if (clock.animating) (t % STEP_MS).toFloat() / STEP_MS else 0f
        val eased = Overshoot.transform(local)
        val morph = morphs[step.mod(morphs.size)]
        path.rewind()
        morph.toPath(eased.coerceIn(0f, 1f), path)
        val spin = if (clock.animating) (t % SPIN_MS).toFloat() / SPIN_MS * 360f else 0f
        val angle = spin + 90f * (step + eased)
        // A small breath in scale on each morph, so the shape feels pushed, not swapped.
        val pulse = 1f + 0.06f * kotlin.math.sin(local * Math.PI.toFloat())
        val composePath = path.asComposePath()
        translate(half, half) {
            rotate(angle, pivot = androidx.compose.ui.geometry.Offset.Zero) {
                val k = shapeRadius * pulse
                scale(k, pivot = androidx.compose.ui.geometry.Offset.Zero) {
                    if (outline) drawPath(composePath, color, style = Stroke(AMBIENT_LINE.toPx() / k)) else drawPath(composePath, color)
                }
            }
        }
    }
}

private object LoaderShapes {
    private fun r(x: Float) = CornerRounding(x)

    private val forms: List<RoundedPolygon> = listOf(
        RoundedPolygon.star(10, radius = 1f, innerRadius = 0.8f, rounding = r(0.12f), innerRounding = r(0.12f)),
        RoundedPolygon.star(9, radius = 1f, innerRadius = 0.82f, rounding = r(0.32f), innerRounding = r(0.2f)),
        RoundedPolygon(5, radius = 0.98f, rounding = r(0.3f)),
        RoundedPolygon.star(4, radius = 1f, innerRadius = 0.56f, rounding = r(0.42f), innerRounding = r(0.12f)),
        RoundedPolygon.star(8, radius = 1f, innerRadius = 0.84f, rounding = r(0.16f), innerRounding = r(0.16f)),
        RoundedPolygon.star(6, radius = 1f, innerRadius = 0.76f, rounding = r(0.36f), innerRounding = r(0.2f)),
        RoundedPolygon.circle(8, radius = 0.94f),
    )

    /** Each form morphing into the next, the last back into the first. */
    val morphs: List<Morph> = forms.indices.map { i -> Morph(forms[i], forms[(i + 1) % forms.size]) }
}

private val Overshoot = androidx.compose.animation.core.CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)
private const val STEP_MS = 650L
private const val SPIN_MS = 4666L
