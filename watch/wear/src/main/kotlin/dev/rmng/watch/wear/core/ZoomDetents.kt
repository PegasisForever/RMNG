package dev.rmng.watch.wear.core

import kotlin.math.floor
import kotlin.math.log2

/** What the crown plays as it zooms the screenshot. */
sealed interface Detent {
    /** The zoom crossed a step ([ZoomDetents.step]). */
    data object Step : Detent

    /** The crown pushed past the fitted size ([atStart]) or past the largest zoom. */
    data class Limit(val atStart: Boolean) : Detent
}

/**
 * The crown's detents on the screenshot zoom, as a card list has them: a tick as the zoom
 * crosses a step, and one bump per crown gesture that pushes past a limit. A gesture ends after
 * [gapMs] without a crown event.
 */
class ZoomDetents(private val gapMs: Long) {
    private var lastEventMs = -1L
    private var limitPlayed = false

    /**
     * One crown event moved the zoom from [from] to [to], both inside the limits. [raw] is the
     * zoom the crown asked for, which may be past them. [uptimeMs] is the event's time.
     */
    fun onCrown(from: Float, to: Float, raw: Float, uptimeMs: Long): Detent? {
        if (lastEventMs < 0 || uptimeMs - lastEventMs > gapMs) limitPlayed = false
        lastEventMs = uptimeMs
        val atStart = raw < ZoomPan.MIN_SCALE
        if (atStart || raw > ZoomPan.MAX_SCALE) {
            if (limitPlayed) return null
            limitPlayed = true
            return Detent.Limit(atStart)
        }
        limitPlayed = false
        return if (step(from) != step(to)) Detent.Step else null
    }

    companion object {
        /** Zoom steps per doubling: one at 1x, 1.4x, 2x, 2.8x, 4x and 5.7x. */
        const val STEPS_PER_DOUBLING = 2

        /** The step [scale] is on, 0 at the fitted size. */
        fun step(scale: Float): Int =
            floor(log2(scale.coerceIn(ZoomPan.MIN_SCALE, ZoomPan.MAX_SCALE) / ZoomPan.MIN_SCALE) * STEPS_PER_DOUBLING + 1e-4f).toInt()
    }
}
