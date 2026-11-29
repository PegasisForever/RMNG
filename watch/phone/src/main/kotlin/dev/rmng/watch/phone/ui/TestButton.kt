package dev.rmng.watch.phone.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import dev.rmng.watch.phone.Outcome
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay

/** The Test button's look. */
enum class TestPhase { IDLE, RUNNING, OK, FAIL }

/**
 * The phase for [outcome]: a result shows for [RESULT_MS] after it arrives, then the button
 * is a plain Test button again (the result line under it stays).
 */
@Composable
fun rememberTestPhase(outcome: Outcome?): TestPhase {
    var fresh by remember { mutableStateOf(false) }
    LaunchedEffect(outcome) {
        fresh = outcome is Outcome.Done || outcome is Outcome.Failed
        if (fresh) {
            delay(RESULT_MS)
            fresh = false
        }
    }
    return when {
        outcome == Outcome.Running -> TestPhase.RUNNING
        fresh && outcome is Outcome.Done -> TestPhase.OK
        fresh && outcome is Outcome.Failed -> TestPhase.FAIL
        else -> TestPhase.IDLE
    }
}

const val RESULT_MS = 2_600L

/**
 * "Test" as a pill. Pressed, it springs into a circle with the shape-morphing loading
 * indicator. A reached server morphs the circle into a green 9-sided cookie with a check drawn
 * in (`bouncy`). A failure turns it rose with a cross and shakes it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TestButton(phase: TestPhase, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val reduce = LocalReduceMotion.current
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val width by animateDpAsState(if (phase == TestPhase.IDLE) 104.dp else HEIGHT, if (reduce) tween(Motion.MICRO_MS) else Motion.settle(), label = "width")
    val container by animateColorAsState(
        when (phase) {
            TestPhase.IDLE -> scheme.secondaryContainer
            TestPhase.RUNNING -> scheme.surfaceContainerHighest
            TestPhase.OK -> RmngColors.Mine
            TestPhase.FAIL -> RmngColors.Attn
        },
        tween(Motion.MEDIUM_MS),
        label = "container",
    )
    val squish by animateFloatAsState(if (pressed) 0.92f else 1f, Motion.snappy(), label = "press")
    val burst = remember { Animatable(0f) }
    val shake = remember { Animatable(1f) }
    LaunchedEffect(phase) {
        when (phase) {
            TestPhase.OK -> if (reduce) burst.snapTo(1f) else burst.animateTo(1f, Motion.bouncy())
            TestPhase.FAIL -> {
                burst.snapTo(0f)
                if (!reduce) {
                    shake.snapTo(0f)
                    shake.animateTo(1f, tween(SHAKE_MS, easing = LinearEasing))
                }
            }
            else -> burst.animateTo(0f, if (reduce) tween(Motion.MICRO_MS) else Motion.settle())
        }
    }
    val morph = remember { Morph(MaterialShapes.Circle, MaterialShapes.Cookie9Sided) }
    val path = remember { Path() }
    val matrix = remember { Matrix() }
    val label = when (phase) {
        TestPhase.IDLE -> "Test the server URL"
        TestPhase.RUNNING -> "Testing"
        TestPhase.OK -> "Server reached"
        TestPhase.FAIL -> "Test failed"
    }

    Box(
        modifier
            .height(HEIGHT)
            .width(width)
            .graphicsLayer {
                scaleX = squish
                scaleY = squish
                // Three cycles of 6 dp, dying out.
                val s = shake.value
                translationX = if (s < 1f) sin(s * 3f * 2f * PI.toFloat()) * 6.dp.toPx() * (1f - s) else 0f
            }
            .semantics {
                contentDescription = label
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .matchParentSize()
                .drawBehind {
                    val b = burst.value
                    if (b <= 0.001f || size.width > size.height + 0.5f) {
                        drawRoundRect(container, cornerRadius = CornerRadius(size.height / 2f))
                    } else {
                        drawMorph(morph, b.coerceIn(0f, 1f), path, matrix, container)
                    }
                },
        )
        Box(
            Modifier
                .matchParentSize()
                .clip(RoundedCornerShape(percent = 50))
                .clickable(
                    interactionSource = interaction,
                    indication = ripple(),
                    enabled = enabled && phase != TestPhase.RUNNING,
                    role = Role.Button,
                    onClick = onClick,
                ),
        )
        AnimatedContent(
            targetState = phase,
            transitionSpec = {
                (fadeIn(tween(Motion.SHORT_MS, Motion.MICRO_MS)) + scaleIn(Motion.snappy(), 0.7f)) togetherWith
                    (fadeOut(tween(Motion.MICRO_MS)) + scaleOut(tween(Motion.MICRO_MS), 0.7f))
            },
            label = "content",
        ) { p ->
            when (p) {
                TestPhase.IDLE -> Text("Test", style = MaterialTheme.typography.labelLarge, color = if (enabled) scheme.onSecondaryContainer else scheme.onSurfaceVariant)
                TestPhase.RUNNING -> LoadingIndicator(Modifier.size(36.dp), color = scheme.onSurface)
                TestPhase.OK -> DrawnMark(check = true, color = RmngColors.OnMine)
                TestPhase.FAIL -> DrawnMark(check = false, color = RmngColors.AttnDeep)
            }
        }
    }
}

private val HEIGHT = 48.dp
private const val SHAKE_MS = 420

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun DrawScope.drawMorph(morph: Morph, progress: Float, path: Path, matrix: Matrix, color: Color) {
    path.rewind()
    morph.toPath(progress, path)
    matrix.reset()
    matrix.scale(size.width, size.height)
    path.transform(matrix)
    // The cookie turns a little as it pops, so it reads as a shape change, not a scale.
    rotate(progress * 36f) { drawPath(path, color) }
}

/** A check or a cross whose strokes draw in, the check with the `bouncy` spring. */
@Composable
private fun DrawnMark(check: Boolean, color: Color) {
    val reduce = LocalReduceMotion.current
    val trim = remember { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduce) trim.animateTo(1f, if (check) Motion.bouncy() else tween(Motion.SHORT_MS, easing = Motion.EmphasizedDecelerate))
    }
    val measure = remember { PathMeasure() }
    val out = remember { Path() }
    Canvas(Modifier.size(24.dp)) {
        val u = size.minDimension / 24f
        val strokes = if (check) {
            listOf(listOf(5f to 12.5f, 10f to 17.5f, 19.5f to 7f))
        } else {
            listOf(listOf(7f to 7f, 17f to 17f), listOf(17f to 7f, 7f to 17f))
        }
        val t = trim.value.coerceIn(0f, 1f)
        strokes.forEachIndexed { i, points ->
            // A cross draws its two strokes one after the other.
            val share = if (strokes.size == 1) t else ((t * strokes.size) - i).coerceIn(0f, 1f)
            if (share <= 0f) return@forEachIndexed
            val full = Path().apply {
                moveTo(points[0].first * u, points[0].second * u)
                for (p in points.drop(1)) lineTo(p.first * u, p.second * u)
            }
            measure.setPath(full, false)
            out.rewind()
            measure.getSegment(0f, measure.length * share, out, true)
            drawPath(out, color, style = Stroke(2.6f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
