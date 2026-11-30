package dev.rmng.watch.wear.ui.motion

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlin.math.PI
import kotlin.math.cos
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * The time base of the infinite animations on one screen (the comet, the breathing, the
 * spinning arcs). It ticks only while something on the screen needs it ([KeepTicking]), the
 * screen is resumed and motion is not reduced, so a screen where nothing moves draws no frames.
 * After a pause of its screen or of [KeepTicking] it resumes where it stopped. Reduced motion,
 * which ambient also sets, swaps in [LiveClock.Still], so after a wake the animations start again
 * at phase 0.
 *
 * Read [loop] and [wave] in a draw or graphicsLayer lambda only: the value changes every frame,
 * and reading it there redraws without recomposing. Read them only in the branch that moves,
 * so a still part does not redraw because another part keeps the clock ticking.
 */
@Stable
class LiveClock internal constructor(val animating: Boolean) {
    private val elapsed = mutableLongStateOf(0L)
    private val holders = MutableStateFlow(0)

    /** Running time in ms. Frozen while the screen is not resumed or nothing needs it. */
    val millis: Long get() = elapsed.longValue

    /** A linear 0 to 1 ramp that repeats every [periodMs], shifted by [offsetMs]. 0 when not animating. */
    fun loop(periodMs: Int = Motion.SWEEP_MS, offsetMs: Int = 0): Float {
        if (!animating) return 0f
        val t = (millis + offsetMs).mod(periodMs.toLong())
        return t.toFloat() / periodMs
    }

    /**
     * An ease in out sine wave from 0 up to 1 and back every [periodMs]. Holds at [still]
     * when not animating, so a reduced screen shows a fixed, fully readable state.
     */
    fun wave(periodMs: Int = Motion.BREATHE_MS, offsetMs: Int = 0, still: Float = 1f): Float {
        if (!animating) return still
        val p = loop(periodMs, offsetMs)
        return (0.5 - 0.5 * cos(2 * PI * p)).toFloat()
    }

    internal fun hold() = holders.update { it + 1 }

    internal fun drop() = holders.update { it - 1 }

    /** Ticks on every frame while at least one [KeepTicking] holds the clock. */
    internal suspend fun run() {
        holders.map { it > 0 }.distinctUntilChanged().collectLatest { needed ->
            if (!needed) return@collectLatest
            var last = -1L
            while (true) {
                withFrameMillis { now ->
                    if (last >= 0) elapsed.longValue += now - last
                    last = now
                }
            }
        }
    }

    companion object {
        /** A clock that never ticks: infinite animations show their still state. */
        val Still = LiveClock(animating = false)
    }
}

/**
 * Keeps [clock] ticking while this call is in the composition with [active] true. A moving part
 * calls it for as long as it moves: a working dot, a breathing arc, a loader.
 */
@Composable
fun KeepTicking(clock: LiveClock, active: Boolean = true) {
    if (!clock.animating || !active) return
    DisposableEffect(clock) {
        clock.hold()
        onDispose { clock.drop() }
    }
}

/**
 * A [LiveClock] that ticks while this composition's lifecycle is resumed, [enabled] is true,
 * motion is not reduced and a [KeepTicking] holds it.
 *
 * [enabled] pauses the same clock rather than swapping in [LiveClock.Still]: a new instance
 * would recompose every part that reads it and restart them all at phase 0.
 */
@Composable
fun rememberLiveClock(enabled: Boolean = true): LiveClock {
    val reduced = LocalMotion.current.reduced
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val resumed = state.isAtLeast(Lifecycle.State.RESUMED)
    val clock = remember(reduced) { if (reduced) LiveClock.Still else LiveClock(animating = true) }
    if (enabled && resumed && !reduced) {
        LaunchedEffect(clock) { clock.run() }
    }
    return clock
}

/** The screen's shared clock. Null outside [ProvideLiveClock]: components then make their own. */
val LocalLiveClock = compositionLocalOf<LiveClock?> { null }

/** Gives [content] one shared [LiveClock], so every dot and ring on a screen ticks on one frame loop. */
@Composable
fun ProvideLiveClock(enabled: Boolean = true, content: @Composable () -> Unit) {
    val clock = rememberLiveClock(enabled)
    CompositionLocalProvider(LocalLiveClock provides clock, content = content)
}

/** The provided clock, or one of this composable's own. */
@Composable
fun currentLiveClock(): LiveClock = LocalLiveClock.current ?: rememberLiveClock()
