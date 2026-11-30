package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.Animatable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.theme.RmngColors
import kotlin.math.PI
import kotlin.math.min
import kotlinx.coroutines.launch

/** The state of one clone on the bezel ring. */
enum class RingState {
    ATTENTION, WORKING, IDLE, OFFLINE, UNKNOWN;

    val color: Color get() = when (this) {
        ATTENTION -> RmngColors.Attn
        WORKING -> RmngColors.Work
        IDLE -> RmngColors.Idle
        OFFLINE -> RmngColors.Off
        UNKNOWN -> RmngColors.Wait
    }

    companion object {
        fun of(dot: DotState): RingState = when (dot) {
            DotState.ATTENTION -> ATTENTION
            DotState.WORKING -> WORKING
            DotState.IDLE -> IDLE
            DotState.OFFLINE -> OFFLINE
            DotState.UNKNOWN, DotState.WAITING -> UNKNOWN
        }
    }
}

/**
 * One arc of the ring. [alert] marks a clone in the summary's `attention` list: when it turns
 * on, the arc ripples and plays [Haptic.NEEDS_YOU].
 */
@Immutable
data class RingSegment(val key: String, val state: RingState, val alert: Boolean = false)

/**
 * The fleet as the round screen's edge (Main.dc.html): one arc per clone over an 8 dp track,
 * its outer edge [inset] inside the bezel, clockwise from 12 o'clock in list order, with
 * 2.5 degree gaps. The arcs are [thickness] wide and attention arcs breathe to 8 dp.
 *
 * - Working arcs carry a soft comet that runs along them once per [Motion.SWEEP_MS].
 * - Attention arcs breathe in rose ([Motion.BREATHE_MS]).
 * - A state change crossfades the color and springs the arc's width. Reorders, arrivals and
 *   departures slide the arcs around the ring on [Motion.SETTLE_STIFFNESS].
 * - A segment whose [RingSegment.alert] turns on flashes, sends one ripple inward and plays a
 *   [Haptic.NEEDS_YOU] on the same frame. [onAlert] is called in that frame.
 * - [highlightKey] lights the arc of the list row in focus (the crown moves it).
 * - [unreachable] turns the whole ring dim grey and still.
 * - [silent] keeps that haptic off while another screen covers the ring.
 *
 * On first show the arcs draw themselves in clockwise with the list's stagger. In ambient
 * ([Ambient]) the track goes and the arcs thin to [AMBIENT_ARC] outlines, still, and they
 * thicken back as the screen wakes.
 */
@Composable
fun BezelRing(
    segments: List<RingSegment>,
    modifier: Modifier = Modifier,
    highlightKey: String? = null,
    unreachable: Boolean = false,
    inset: Dp = 10.dp,
    thickness: Dp = 6.dp,
    track: Dp = 8.dp,
    clock: LiveClock = currentLiveClock(),
    silent: Boolean = false,
    onAlert: (key: String) -> Unit = {},
) {
    val motion = LocalMotion.current
    val haptics = LocalHaptics.current
    val ambient = LocalAmbient.current
    val scope = rememberCoroutineScope()
    val model = remember { RingModel() }
    val alertCallback by rememberUpdatedState(onAlert)
    // The segments effect below outlives the pass that launched it: it reads silent as it is now.
    val silentNow by rememberUpdatedState(silent)
    val buzz = { if (silentNow) HapticChoreographer.Silent else haptics }

    LaunchedEffect(segments) {
        // The first segments ever shown draw themselves in. Later ones arrive one by one.
        val first = model.segs.isEmpty()
        val n = segments.size
        val step = if (n == 0) 0f else 360f / n
        val incoming = segments.mapTo(HashSet()) { it.key }
        model.order = segments.map { it.key }
        segments.forEachIndexed { i, s ->
            val start = i * step + GAP_DEG / 2f
            val sweep = (step - GAP_DEG).coerceAtLeast(0.01f)
            val existing = model.segs[s.key]
            if (existing == null || existing.leaving) {
                val seg = existing ?: Seg(s.key, s.state.color).also { model.segs[s.key] = it }
                seg.leaving = false
                seg.state = s.state
                seg.index = i
                seg.alert = s.alert
                seg.targetStart = start
                seg.targetSweep = sweep
                scope.launch { seg.color.animateTo(s.state.color, motion.timed(Motion.SHORT_MS)) }
                if (first) {
                    // Draw in clockwise from each arc's start, staggered like the rows.
                    seg.start.snapTo(start)
                    seg.sweep.snapTo(0f)
                    scope.launch { seg.sweep.animateTo(sweep, motion.timed(Motion.LONG_MS + 200, motion.stagger(i))) }
                } else {
                    if (existing == null) {
                        seg.start.snapTo(start + sweep / 2f)
                        seg.sweep.snapTo(0f)
                    }
                    scope.launch { seg.start.animateTo(start, motion.settle()) }
                    scope.launch { seg.sweep.animateTo(sweep, motion.settle()) }
                    if (s.alert) scope.launch { model.alert(seg, buzz(), motion) { alertCallback(s.key) } }
                }
            } else {
                val changed = existing.state != s.state
                val newAlert = s.alert && !existing.alert
                existing.state = s.state
                existing.index = i
                existing.alert = s.alert
                existing.targetStart = start
                existing.targetSweep = sweep
                scope.launch { existing.start.animateTo(start, motion.settle()) }
                scope.launch { existing.sweep.animateTo(sweep, motion.settle()) }
                if (changed) {
                    scope.launch { existing.color.animateTo(s.state.color, motion.timed(Motion.SHORT_MS)) }
                    scope.launch {
                        existing.boost.snapTo(1f)
                        existing.boost.animateTo(0f, motion.settle())
                    }
                }
                if (newAlert) scope.launch { model.alert(existing, buzz(), motion) { alertCallback(s.key) } }
            }
        }
        // Departures fold into their own center, then go.
        model.segs.values.filter { it.key !in incoming && !it.leaving }.forEach { seg ->
            seg.leaving = true
            scope.launch {
                val center = seg.start.value + seg.sweep.value / 2f
                launch { seg.start.animateTo(center, motion.settle()) }
                seg.sweep.animateTo(0f, motion.settle())
                if (seg.leaving) model.segs.remove(seg.key)
            }
        }
    }

    LaunchedEffect(unreachable) {
        model.dim.animateTo(if (unreachable) 1f else 0f, motion.timed(Motion.LONG_MS))
    }

    LaunchedEffect(highlightKey, segments) {
        val seg = highlightKey?.let { model.segs[it] }
        if (seg == null) {
            model.highlight.animateTo(0f, motion.timed(Motion.MEDIUM_MS))
            return@LaunchedEffect
        }
        if (model.highlight.value == 0f) {
            model.hlStart.snapTo(seg.targetStart)
            model.hlSweep.snapTo(seg.targetSweep)
        }
        launch { model.highlight.animateTo(1f, motion.timed(Motion.SHORT_MS)) }
        launch { model.hlStart.animateTo(seg.targetStart, motion.snappy()) }
        model.hlSweep.animateTo(seg.targetSweep, motion.snappy())
    }

    // Only working comets and breathing attention arcs move: a ring of idle clones draws once.
    val moving by remember {
        derivedStateOf { model.dim.value < 1f && model.segs.values.any { it.state == RingState.ATTENTION || it.state == RingState.WORKING } }
    }
    KeepTicking(clock, moving)

    Canvas(modifier.fillMaxSize().clearAndSetSemantics { }) {
        val a = ambient.dim
        val w = thickness.toPx()
        val tw = track.toPx()
        val r = size.minDimension / 2f - inset.toPx() - tw / 2f
        if (r <= 0f) return@Canvas
        val c = Offset(size.width / 2f, size.height / 2f)
        val dim = model.dim.value
        val thin = AMBIENT_ARC.toPx()
        val capDeg = (lerp(w, thin, a) / 2f / r) * (180f / PI.toFloat())

        // The track. Brighter grey when the server cannot be reached, so the ring still reads.
        if (a < 1f) {
            drawCircle(
                lerp(RmngColors.Track, RmngColors.Surface, dim * if (model.segs.isEmpty()) 1f else 0.4f),
                radius = r,
                center = c,
                style = Stroke(width = tw),
                alpha = 1f - a,
            )
        }
        val cometDeg = COMET_LENGTH.toPx() / r * (180f / PI.toFloat())

        for (key in model.drawOrder()) {
            val seg = model.segs[key] ?: continue
            val sweep = seg.sweep.value
            if (sweep <= 0.05f) continue
            val start = seg.start.value
            val color = lerp(seg.color.value, RmngColors.Surface, dim)
            val breathing = seg.state == RingState.ATTENTION && dim < 1f
            val breath = if (breathing) clock.wave() else 1f
            val full = w * (1f + 0.33f * seg.boost.value) * if (breathing) lerp(1f, tw / w, breath) else 1f
            val width = if (a > 0f) lerp(full, thin, a) else full
            val alpha = if (breathing) lerp(lerp(0.55f, 1f, breath), 1f, a) else 1f
            val visStart = start + capDeg
            val visSweep = (sweep - 2 * capDeg).coerceAtLeast(0.01f)

            if (seg.state == RingState.UNKNOWN) {
                // No reading: a hollow arc, the ring version of the hollow amber dot.
                val gap = lerp(w, thin, a) * 0.35f
                arc(color.copy(alpha = alpha), c, r - gap, visStart, visSweep, 1.dp.toPx())
                arc(color.copy(alpha = alpha), c, r + gap, visStart, visSweep, 1.dp.toPx())
            } else {
                arc(color.copy(alpha = alpha), c, r, visStart, visSweep, width)
            }
            if (seg.state == RingState.WORKING && clock.animating && dim < 1f && a < 1f) {
                comet(c, r, w, visStart, visSweep, cometDeg, clock.loop(Motion.SWEEP_MS, seg.index * COMET_OFFSET_MS), (1f - dim) * (1f - a))
            }
            val flash = seg.flash.value * (1f - a)
            if (flash > 0f) arc(RmngColors.OnSurface.copy(alpha = flash), c, r, visStart, visSweep, width * (1f + 0.33f * flash))
        }

        // The focused row's arc: lit brighter and wider, with a light rim just inside the track.
        val hl = model.highlight.value * (1f - a)
        if (hl > 0f && model.hlSweep.value > 0.05f) {
            val hs = model.hlStart.value + capDeg
            val hw = (model.hlSweep.value - 2 * capDeg).coerceAtLeast(0.01f)
            val rim = r - tw / 2f - 3.dp.toPx()
            arc(RmngColors.OnSurface.copy(alpha = 0.45f * hl), c, r, hs, hw, tw)
            arc(RmngColors.OnSurface.copy(alpha = 0.95f * hl * (1f - dim * 0.6f)), c, rim, hs, hw, 2.dp.toPx())
        }

        // Attention ripples travel inward from the ring toward the center: Main.dc.html's
        // ripple, from the ring (100 dp) to 60 dp, its stroke from 3 dp to 1 dp.
        for (rip in model.ripples) {
            val p = rip.progress.value
            val e = Motion.Ripple.transform(p)
            val radius = lerp(r, r * 0.6f, e)
            val ra = 0.7f * (1f - (p / 0.7f).coerceAtMost(1f)) * (1f - a)
            if (ra <= 0f) continue
            drawCircle(
                RmngColors.Attn.copy(alpha = ra),
                radius = radius,
                center = c,
                style = Stroke(width = lerp(3.dp.toPx(), 1.dp.toPx(), e)),
            )
            // A faint wash behind the wavefront, so the ripple reads as light, not a line.
            drawCircle(
                Brush.radialGradient(
                    0f to RmngColors.Attn.copy(alpha = 0f),
                    0.86f to RmngColors.Attn.copy(alpha = 0f),
                    1f to RmngColors.Attn.copy(alpha = ra * 0.15f),
                    center = c,
                    radius = radius,
                ),
                radius = radius,
                center = c,
            )
        }
    }
}

private fun DrawScope.arc(color: Color, c: Offset, r: Float, startDeg: Float, sweepDeg: Float, width: Float, cap: StrokeCap = StrokeCap.Round) {
    drawArc(
        color = color,
        startAngle = startDeg - 90f,
        sweepAngle = sweepDeg,
        useCenter = false,
        topLeft = Offset(c.x - r, c.y - r),
        size = Size(r * 2, r * 2),
        style = Stroke(width = width, cap = cap),
    )
}

/**
 * The working comet (Main.dc.html `.comet`): a short pill of `--work-hi` at 85% that runs from
 * the arc's start to its end, fading in and out at the ends so the loop never pops. [phase] is
 * 0 to 1.
 */
private fun DrawScope.comet(c: Offset, r: Float, w: Float, startDeg: Float, sweepDeg: Float, cometDeg: Float, phase: Float, strength: Float) {
    val len = min(cometDeg, sweepDeg * 0.7f)
    if (len < 1f) return
    val travel = sweepDeg - len
    val tail = startDeg + travel * phase
    val fade = min(1f, min(phase, 1f - phase) / 0.14f) * strength
    if (fade <= 0f) return
    arc(RmngColors.WorkHi.copy(alpha = 0.85f * fade), c, r, tail, len, w)
}

private class Seg(val key: String, color: Color) {
    val start = Animatable(0f)
    val sweep = Animatable(0f)
    val color = Animatable(color)
    val boost = Animatable(0f)
    val flash = Animatable(0f)
    var state by mutableStateOf(RingState.IDLE)
    var index = 0
    var alert = false
    var leaving = false
    var targetStart = 0f
    var targetSweep = 0f
}

private class Ripple {
    val progress = Animatable(0f)
}

private class RingModel {
    val segs = mutableStateMapOf<String, Seg>()
    var order: List<String> by mutableStateOf(emptyList())
    val ripples = mutableStateListOf<Ripple>()
    val dim = Animatable(0f)
    val highlight = Animatable(0f)
    val hlStart = Animatable(0f)
    val hlSweep = Animatable(0f)

    /** Leaving arcs first, so arrivals draw over them. */
    fun drawOrder(): List<String> = segs.keys.filter { it !in order } + order

    /**
     * A new attention event on [seg]: the ripple, the flash and [Haptic.NEEDS_YOU] all start
     * on the frame [haptics] returns.
     */
    suspend fun alert(seg: Seg, haptics: HapticChoreographer, motion: MotionSpec, onFrame: () -> Unit) {
        haptics.onFrame(Haptic.NEEDS_YOU)
        onFrame()
        if (motion.reduced) return
        val ripple = Ripple()
        ripples.add(ripple)
        kotlinx.coroutines.coroutineScope {
            launch {
                seg.flash.snapTo(1f)
                seg.flash.animateTo(0f, tween(Motion.MEDIUM_MS, easing = Motion.EmphasizedDecelerate))
            }
            launch {
                seg.boost.snapTo(1f)
                seg.boost.animateTo(0f, motion.settle())
            }
            ripple.progress.animateTo(1f, tween(RIPPLE_MS, easing = LinearEasing))
        }
        ripples.remove(ripple)
    }
}

/** An arc's width in ambient: the watch face's ambient ring. */
val AMBIENT_ARC = 1.5.dp

/** The visible gap between arcs, in degrees. */
private const val GAP_DEG = 2.5f

/** The comet's length along the ring: Main.dc.html's 18 dp. */
private val COMET_LENGTH = 18.dp

/** Working arcs start their comets this far apart, so they never run in lockstep. */
private const val COMET_OFFSET_MS = 370
private const val RIPPLE_MS = 2400
