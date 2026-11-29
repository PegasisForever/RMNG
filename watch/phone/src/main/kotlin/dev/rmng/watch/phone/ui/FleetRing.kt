package dev.rmng.watch.phone.ui

import androidx.compose.animation.Animatable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.rmng.watch.phone.RingClone
import dev.rmng.watch.phone.RingKind
import kotlin.math.PI
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The fleet as a ring, the watch's bezel ring drawn as a circle: one segment per clone with
 * 2 degree gaps, colored by state. Working segments carry a light that travels along them,
 * attention segments breathe. Segments sweep in on first show, and on each update they spring
 * to their new place and crossfade color. A changed fleet sends one gleam around the ring, and
 * a new attention clone flashes its segment and sends a ripple inward.
 *
 * [live] false draws every segment dim: the summary is cached, not current. All animated
 * values are read in the draw phase, so an animation frame redraws without recomposing.
 */
@Composable
fun FleetRing(
    clones: List<RingClone>?,
    live: Boolean,
    modifier: Modifier = Modifier,
    diameter: Dp = 240.dp,
    strokeWidth: Dp = 12.dp,
    center: @Composable BoxScope.() -> Unit = {},
) {
    val reduce = LocalReduceMotion.current
    val motion = remember { RingMotion() }
    val scope = rememberCoroutineScope()
    LaunchedEffect(clones) { motion.update(clones.orEmpty(), scope, reduce) }

    val liveness = animateFloatAsState(if (live) 1f else 0f, tween(Motion.LONG_MS), label = "live")
    // Only working segments carry a light and only attention segments breathe: a fleet with
    // neither, or a dim ring, runs no frame loop.
    val lit by remember { derivedStateOf { liveness.value > 0f } }
    val moving = lit && clones.orEmpty().any { it.kind == RingKind.WORKING || it.kind == RingKind.ATTENTION }
    val breathe: State<Float>?
    val comet: State<Float>?
    if (reduce || !moving) {
        breathe = null
        comet = null
    } else {
        val infinite = rememberInfiniteTransition(label = "ring")
        breathe = infinite.animateFloat(
            0f,
            1f,
            infiniteRepeatable(tween(Motion.BREATHE_MS / 2, easing = Motion.EaseInOutSine), RepeatMode.Reverse),
            label = "breathe",
        )
        comet = infinite.animateFloat(0f, 1f, infiniteRepeatable(tween(Motion.SWEEP_MS, easing = LinearEasing)), label = "comet")
    }

    Box(modifier.size(diameter), contentAlignment = Alignment.Center) {
        Canvas(
            Modifier
                .fillMaxSize()
                // Its own layer, so the gleam can light only what the ring has drawn.
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
        ) {
            drawRing(motion, strokeWidth.toPx(), liveness.value, breathe?.value ?: 1f, comet?.value)
        }
        center()
    }
}

/** One clone's segment. Angles are degrees clockwise from 12 o'clock. */
@Stable
private class Segment(val id: String, kind: RingKind, start: Float, color: Color) {
    var kind by mutableStateOf(kind)
    val start = Animatable(start)
    val sweep = Animatable(0f)
    val color = Animatable(color)
    val flash = Animatable(0f)
    var leaving = false
}

@Stable
private class RingMotion {
    val segments = mutableStateListOf<Segment>()

    /** 1 at rest. Runs 0 to 1 once per fleet change: the light that goes around the ring. */
    val gleam = Animatable(1f)

    /** 1 at rest. Runs 0 to 1 when a clone joins the attention list. */
    val ripple = Animatable(1f)

    private var attention: Set<String>? = null
    private var glance: List<Int>? = null

    fun update(clones: List<RingClone>, scope: CoroutineScope, reduce: Boolean) {
        val slots = slots(clones.size)
        val current = segments.filter { !it.leaving }.associateBy { it.id }
        val wanted = clones.mapTo(HashSet()) { it.id }
        val next = ArrayList<Segment>(clones.size + 4)
        clones.forEachIndexed { i, clone ->
            val (start, sweep) = slots[i]
            val color = RmngColors.ring(clone.kind)
            val seg = current[clone.id]
            if (seg == null) {
                val fresh = Segment(clone.id, clone.kind, start, color)
                next += fresh
                scope.launch {
                    if (reduce) fresh.sweep.snapTo(sweep) else fresh.sweep.animateTo(sweep, Motion.enter(INTRO_MS, Motion.stagger(i)))
                }
            } else {
                val becameAttention = seg.kind != RingKind.ATTENTION && clone.kind == RingKind.ATTENTION
                seg.kind = clone.kind
                next += seg
                if (reduce) {
                    scope.launch { seg.start.snapTo(start) }
                    scope.launch { seg.sweep.snapTo(sweep) }
                    scope.launch { seg.color.snapTo(color) }
                } else {
                    scope.launch { seg.start.animateTo(start, Motion.settle()) }
                    scope.launch { seg.sweep.animateTo(sweep, Motion.settle()) }
                    scope.launch { seg.color.animateTo(color, tween(Motion.MEDIUM_MS)) }
                    if (becameAttention) {
                        scope.launch {
                            seg.flash.snapTo(1f)
                            seg.flash.animateTo(0f, tween(FLASH_MS, easing = Motion.EmphasizedDecelerate))
                        }
                    }
                }
            }
        }
        // A clone that left collapses into the middle of its segment, then goes.
        for (seg in segments) {
            if (seg.id in wanted && !seg.leaving) continue
            next += seg
            if (seg.leaving) continue
            seg.leaving = true
            scope.launch { seg.start.animateTo(seg.start.value + seg.sweep.value / 2f, Motion.settle()) }
            scope.launch {
                try {
                    seg.sweep.animateTo(0f, Motion.exit(Motion.MEDIUM_MS))
                    segments.remove(seg)
                } catch (e: CancellationException) {
                    segments.remove(seg)
                    throw e
                }
            }
        }
        segments.clear()
        segments.addAll(next)

        val nowAttention = clones.filter { it.kind == RingKind.ATTENTION }.mapTo(HashSet()) { it.id }
        val nowGlance = RingKind.entries.map { k -> clones.count { it.kind == k } }
        val before = attention
        if (before != null && !reduce) {
            if ((nowAttention - before).isNotEmpty()) {
                scope.launch {
                    ripple.snapTo(0f)
                    ripple.animateTo(1f, tween(RIPPLE_MS, easing = Motion.EmphasizedDecelerate))
                }
            }
            if (nowGlance != glance || nowAttention != before) {
                scope.launch {
                    gleam.snapTo(0f)
                    gleam.animateTo(1f, tween(GLEAM_MS, easing = Motion.Emphasized))
                }
            }
        }
        attention = nowAttention
        glance = nowGlance
    }

    companion object {
        const val INTRO_MS = 1000
        const val FLASH_MS = 900
        const val RIPPLE_MS = 1400
        const val GLEAM_MS = 1100
    }
}

/** The visible gap between two segments. */
private const val GAP_DEG = 2f

/** Each clone's (start, sweep) in degrees. One clone is a full ring. */
internal fun slots(n: Int): List<Pair<Float, Float>> {
    if (n <= 0) return emptyList()
    if (n == 1) return listOf(0f to 360f)
    val step = 360f / n
    val gap = min(GAP_DEG, step * 0.4f)
    return List(n) { i -> (i * step + gap / 2f) to (step - gap) }
}

private fun degreesOf(length: Float, radius: Float): Float = (length / radius) * (180f / PI.toFloat())

private fun DrawScope.drawRing(motion: RingMotion, stroke: Float, live: Float, breathe: Float, comet: Float?) {
    val grow = stroke * 0.28f
    val radius = size.minDimension / 2f - stroke / 2f - grow
    val topLeft = Offset(center.x - radius, center.y - radius)
    val arcSize = Size(radius * 2f, radius * 2f)
    drawCircle(RmngColors.Track, radius, style = Stroke(stroke))

    var working = 0
    for (seg in motion.segments) {
        val sweep = seg.sweep.value
        if (sweep < 0.2f) continue
        val kind = seg.kind
        val base = lerp(RmngColors.Dim, seg.color.value, live)
        val color = seg.flash.value.let { f -> if (f > 0f) lerp(base, RmngColors.OnSurface, f * 0.6f) else base }
        var width = stroke
        var alpha = 1f
        if (kind == RingKind.ATTENTION) {
            alpha = lerp(1f, 0.55f + 0.45f * breathe, live)
            width = stroke + grow * breathe * live
        }
        val start = seg.start.value - 90f
        val cap = degreesOf(width / 2f, radius)
        if (kind == RingKind.UNKNOWN && live > 0.5f) {
            // No reading: a hollow segment, as the web app's hollow amber dot.
            val hair = stroke * 0.16f
            arc(color, start, sweep, cap, radius - width / 2f + hair / 2f, hair)
            arc(color, start, sweep, cap, radius + width / 2f - hair / 2f, hair)
        } else {
            arc(color.copy(alpha = alpha), start, sweep, cap, radius, width)
        }
        if (kind == RingKind.WORKING && comet != null && live > 0f) {
            val usable = sweep - 2f * cap
            val length = min(COMET_DEG, usable * 0.7f)
            if (length > 1f) {
                // Each working segment's light starts later, as the mockup's 0.37 s steps.
                val phase = (comet + working * COMET_STEP) % 1f
                val tail = start + cap + (usable - length) * phase
                val light = RmngColors.WorkHi.copy(alpha = 0.85f * live)
                val head = length / 360f
                rotate(tail, center) {
                    drawArc(
                        brush = Brush.sweepGradient(
                            0f to Color.Transparent,
                            head to light,
                            head + 0.006f to light,
                            head + 0.03f to Color.Transparent,
                            1f to Color.Transparent,
                            center = center,
                        ),
                        startAngle = 0f,
                        sweepAngle = length,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width, cap = StrokeCap.Round),
                    )
                }
            }
            working++
        }
    }

    val gleam = motion.gleam.value
    if (gleam < 1f) {
        val headAngle = gleam * 360f - 90f
        val bright = RmngColors.OnSurface.copy(alpha = 0.75f * (1f - gleam * gleam))
        val trail = GLEAM_TRAIL_DEG / 360f
        rotate(headAngle - GLEAM_TRAIL_DEG, center) {
            drawArc(
                brush = Brush.sweepGradient(0f to Color.Transparent, trail to bright, trail + 0.002f to Color.Transparent, 1f to Color.Transparent, center = center),
                startAngle = 0f,
                sweepAngle = GLEAM_TRAIL_DEG,
                useCenter = false,
                topLeft = Offset(center.x - radius, center.y - radius),
                size = arcSize,
                style = Stroke(stroke + grow * 2f),
                blendMode = BlendMode.SrcAtop,
            )
        }
    }

    val ripple = motion.ripple.value
    if (ripple < 1f) {
        drawCircle(
            RmngColors.Attn.copy(alpha = 0.7f * (1f - ripple)),
            radius = lerp(radius, radius * 0.42f, ripple),
            style = Stroke(lerp(stroke * 0.3f, stroke * 0.08f, ripple)),
        )
    }
}

/** A segment from [start] over [sweep] degrees whose round caps stay inside it. */
private fun DrawScope.arc(color: Color, start: Float, sweep: Float, cap: Float, radius: Float, width: Float) {
    val topLeft = Offset(center.x - radius, center.y - radius)
    val size = Size(radius * 2f, radius * 2f)
    if (sweep >= 359.9f) {
        drawCircle(color, radius, style = Stroke(width))
        return
    }
    val inner = sweep - 2f * cap
    if (inner > 0f) {
        drawArc(color, start + cap, inner, false, topLeft, size, style = Stroke(width, cap = StrokeCap.Round))
    } else {
        // Too short for its caps: a dot at the segment's middle, as wide as the segment allows.
        drawArc(color, start + sweep / 2f, 0.01f, false, topLeft, size, style = Stroke(width * (sweep / (2f * cap)).coerceIn(0.35f, 1f), cap = StrokeCap.Round))
    }
}

private const val COMET_DEG = 16f
private const val COMET_STEP = 0.37f / 1.6f
private const val GLEAM_TRAIL_DEG = 70f
