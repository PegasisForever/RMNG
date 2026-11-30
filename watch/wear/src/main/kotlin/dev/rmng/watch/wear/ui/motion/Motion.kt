package dev.rmng.watch.wear.ui.motion

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.material3.MotionScheme
import kotlin.math.min

/**
 * The motion tokens of the watch app. Every animation in the app takes its spring, duration,
 * easing and stagger from here.
 */
object Motion {
    /** Presses, toggles, chips. */
    const val SNAPPY_DAMPING = 0.8f
    const val SNAPPY_STIFFNESS = 800f

    /** Layout changes, list reorders, sheet reveals. */
    const val SETTLE_DAMPING = 0.85f
    const val SETTLE_STIFFNESS = 380f

    /** Confirmations only: sent, delivered. */
    const val BOUNCY_DAMPING = 0.55f
    const val BOUNCY_STIFFNESS = 500f

    /**
     * One session opening out of the peek card the crown pulled in. Critically damped, so the
     * clip and the flying parts never overshoot.
     */
    const val FLOW_DAMPING = 1f
    const val FLOW_STIFFNESS = 300f

    /** One breath of an ambient "alive" signal, ease in out sine. */
    const val BREATHE_MS = 2400

    /** One turn of a busy indicator, linear. */
    const val SWEEP_MS = 1600

    const val MICRO_MS = 120
    const val SHORT_MS = 220
    const val MEDIUM_MS = 360
    const val LONG_MS = 560

    /** Entering things: fast start, long soft landing. */
    val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    /** Leaving things: soft start, fast exit. */
    val EmphasizedAccelerate: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    /** The ease in out sine curve of [BREATHE_MS]. */
    val Sine: Easing = CubicBezierEasing(0.37f, 0f, 0.63f, 1f)

    /** The inward ripple of a new attention event: a long ease out. */
    val Ripple: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** The pop of a key or a chip arriving (Waiting.dc.html `.k`): an overshoot to 108%. */
    val Overshoot: Easing = CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)
    const val POP_MS = 420

    /** One turn of a small in-flight arc on a tool chip (Session.dc.html `.spin`). */
    const val SPIN_MS = 1200

    /** One turn of the light inside the voice orb (Voice.dc.html `.core`). */
    const val ORB_TURN_MS = 9000

    /** One cycle of the orb's listening rings (Voice.dc.html `.ring`). */
    const val ORB_RING_MS = 2400

    /** The failure shake: 3 cycles of 6 dp. */
    const val SHAKE_MS = 420
    const val SHAKE_CYCLES = 3

    const val STAGGER_MS = 28
    const val STAGGER_CAP = 8

    /** The start delay of the item at [index] in a staggered entry. Items past the cap share the last delay. */
    fun stagger(index: Int): Int = min(index.coerceAtLeast(0), STAGGER_CAP) * STAGGER_MS
}

/**
 * The motion in effect: the tokens, or their reduced form when the system animator duration
 * scale is 0 (springs become [Motion.MICRO_MS] fades, infinite animations hold still).
 * Read it with [LocalMotion].
 *
 * [instant] is the ambient form ([Ambient]): reduced, and every spec snaps, so a change that
 * reaches the dimmed screen on a tick draws one frame.
 */
@Immutable
class MotionSpec(val reduced: Boolean, val instant: Boolean = false) {
    fun <T> snappy(visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reduced) fade() else spring(Motion.SNAPPY_DAMPING, Motion.SNAPPY_STIFFNESS, visibilityThreshold)

    fun <T> settle(visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reduced) fade() else spring(Motion.SETTLE_DAMPING, Motion.SETTLE_STIFFNESS, visibilityThreshold)

    fun <T> bouncy(visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reduced) fade() else spring(Motion.BOUNCY_DAMPING, Motion.BOUNCY_STIFFNESS, visibilityThreshold)

    fun <T> flow(visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reduced) fade() else spring(Motion.FLOW_DAMPING, Motion.FLOW_STIFFNESS, visibilityThreshold)

    /** A tween for something arriving: emphasized decelerate. */
    fun <T> enter(durationMs: Int = Motion.MEDIUM_MS, delayMs: Int = 0): FiniteAnimationSpec<T> =
        if (reduced) fade() else tween(durationMs, delayMs, Motion.EmphasizedDecelerate)

    /** A tween for something leaving: emphasized accelerate. */
    fun <T> exit(durationMs: Int = Motion.SHORT_MS, delayMs: Int = 0): FiniteAnimationSpec<T> =
        if (reduced) fade() else tween(durationMs, delayMs, Motion.EmphasizedAccelerate)

    /** A tween at an exact pace, for color wipes and fades that must take a known time. */
    fun <T> timed(durationMs: Int, delayMs: Int = 0, easing: Easing = Motion.EmphasizedDecelerate): FiniteAnimationSpec<T> =
        if (reduced) fade() else tween(durationMs, delayMs, easing)

    /** A key or chip popping in: [Motion.POP_MS] on the [Motion.Overshoot] curve. */
    fun <T> pop(delayMs: Int = 0): FiniteAnimationSpec<T> =
        if (reduced) fade() else tween(Motion.POP_MS, delayMs, Motion.Overshoot)

    /** The stagger delay of [index], 0 when reduced. */
    fun stagger(index: Int): Int = if (reduced) 0 else Motion.stagger(index)

    /** The distance a thing travels on entry: [full] normally, 0 when reduced (it only fades). */
    fun travel(full: Float): Float = if (reduced) 0f else full

    private fun <T> fade(): FiniteAnimationSpec<T> = if (instant) snap() else tween(Motion.MICRO_MS, easing = LinearEasing)

    /**
     * The Material motion scheme for the Wear components: their expressive springs, or
     * [Motion.MICRO_MS] tweens when reduced, or snaps when [instant].
     */
    fun materialScheme(): MotionScheme = when {
        instant -> InstantScheme
        reduced -> ReducedScheme
        else -> MotionScheme.expressive()
    }

    override fun equals(other: Any?): Boolean = other is MotionSpec && other.reduced == reduced && other.instant == instant
    override fun hashCode(): Int = 31 * reduced.hashCode() + instant.hashCode()

    companion object {
        val Full = MotionSpec(false)
        val Reduced = MotionSpec(true)

        /** Ambient mode: nothing moves, every change lands in one frame. */
        val Ambient = MotionSpec(reduced = true, instant = true)
    }
}

private object InstantScheme : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = snap()
}

private object ReducedScheme : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = tween(Motion.MICRO_MS)
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = tween(Motion.MICRO_MS)
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = tween(Motion.MICRO_MS)
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = tween(Motion.MICRO_MS)
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = tween(Motion.MICRO_MS)
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = tween(Motion.MICRO_MS)
}

val LocalMotion = staticCompositionLocalOf { MotionSpec.Full }

/** True while the system animator duration scale is 0 ("Remove animations"). Follows changes live. */
@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    val resolver = context.contentResolver
    var reduced by remember { mutableStateOf(readReduced(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduced = readReduced(resolver)
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduced
}

private fun readReduced(resolver: android.content.ContentResolver): Boolean =
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
