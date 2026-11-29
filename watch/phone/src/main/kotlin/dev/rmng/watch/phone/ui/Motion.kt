package dev.rmng.watch.phone.ui

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * The motion tokens of `watch/design/DESIGN.md`, the same on the watch and the phone. Every animation in this
 * app uses one of these.
 */
object Motion {
    /** Presses, toggles, chips, rolling digits. */
    fun <T> snappy(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.8f, stiffness = 800f)

    /** Layout changes, list inserts, segment moves. */
    fun <T> settle(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.85f, stiffness = 380f)

    /** Confirmations only: the Test button's check. */
    fun <T> bouncy(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.55f, stiffness = 500f)

    /** Ambient "alive" signals: the attention segments, the connection dot. */
    const val BREATHE_MS = 2400

    /** One turn of a busy indicator: the comet along a working segment. */
    const val SWEEP_MS = 1600

    const val MICRO_MS = 120
    const val SHORT_MS = 220
    const val MEDIUM_MS = 360
    const val LONG_MS = 560

    /** Material's emphasized curve as one cubic: a quick start, a long settle. */
    val Emphasized: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val EmphasizedAccelerate: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    val EaseInOutSine: Easing = CubicBezierEasing(0.37f, 0f, 0.63f, 1f)

    const val STAGGER_MS = 28
    const val STAGGER_CAP = 8

    fun stagger(index: Int): Int = index.coerceIn(0, STAGGER_CAP) * STAGGER_MS

    fun <T> enter(ms: Int, delay: Int = 0): FiniteAnimationSpec<T> = tween(ms, delay, EmphasizedDecelerate)

    fun <T> exit(ms: Int): FiniteAnimationSpec<T> = tween(ms, 0, EmphasizedAccelerate)
}

/**
 * True when the system's animator duration scale is 0. Infinite animations then show their
 * static state, and springs give way to short fades.
 */
val LocalReduceMotion = compositionLocalOf { false }

/** True while the system animator duration scale is 0 ("Remove animations"). Follows changes live. */
@Composable
fun rememberReduceMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    var reduced by remember(resolver) { mutableStateOf(readReduced(resolver)) }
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

private fun readReduced(resolver: ContentResolver): Boolean =
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/** The wall clock the screen reads for "2 min ago" and "up 1 h". Tests pin it. */
val LocalNow = compositionLocalOf<() -> Long> { System::currentTimeMillis }
