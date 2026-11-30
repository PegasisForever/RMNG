package dev.rmng.watch.wear.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sign

/**
 * The crown's pull past an end of a session's transcript, toward the session next to it in the
 * list. [pull] is in px, positive past the end (toward the next session) and negative past the
 * top (toward the previous one). One pull serves every session of a deck, so a session that
 * just opened cannot carry the turn on into another switch.
 *
 * Arming: a gesture starts at the first crown event after more than [GESTURE_GAP_MS] without
 * one, the library's own gap (compose-foundation 1.7.2, RotaryScrollable.kt:911-917). It arms
 * the end when that event turns toward the end of a list already at its end, and the top the
 * same way, as long as a session lies that way and nothing blocks a switch. So a switch takes a
 * stop at the end, then a turn further.
 *
 * Commit: an armed pull commits once it reaches [commitPx], once per gesture, and the rest of
 * that gesture moves nothing. An unarmed pull only shows the way, up to [UNARMED_CAP] of the
 * progress, and never commits. A touch, a blocked screen or a record that moves the end drops
 * the pull to 0 and disarms it until the next gesture.
 *
 * It compares crown event times only, so a test drives it with no clock.
 */
class CrownPull(val commitPx: Float) {
    /** Which neighbor a pull heads for. */
    enum class Side { NEXT, PREVIOUS }

    /**
     * The transcript as a crown event finds it. [atEnd] and [atTop] are true when the list
     * cannot scroll further that way. [blocked] is true while something on screen rules a
     * switch out: the transcript still loading, the voice orb or the reply sheet, a bubble in
     * flight, a notice, a back gesture.
     */
    data class Ends(
        val atEnd: Boolean,
        val atTop: Boolean,
        val hasNext: Boolean,
        val hasPrevious: Boolean,
        val blocked: Boolean = false,
    ) {
        fun has(side: Side): Boolean = if (side == Side.NEXT) hasNext else hasPrevious
    }

    /** What a leftover did: the px taken from the list, and the side it switched to, if any. */
    data class Taken(val px: Float, val commit: Side? = null, val velocity: Float = 0f)

    var pull = 0f
        private set

    /** The side this gesture may switch to, or null. */
    var armed: Side? = null
        private set

    /** True once this gesture switched: it moves nothing more. */
    var spent = false
        private set

    private var fromCrown = false
    private var lastEventMs = -1L

    /** The pull at each crown event time, newest last, for [velocity]. */
    private val samples = ArrayDeque<Long>()
    private val pulls = ArrayDeque<Float>()

    /**
     * How far the pull has gone, signed like [pull]: 1 commits. Unarmed, it eases out toward
     * [UNARMED_CAP] and never gets there.
     */
    val progress: Float
        get() {
            if (pull == 0f) return 0f
            val side = sideOf(pull)
            val p = if (armed == side) abs(pull) / commitPx else UNARMED_CAP * (1f - exp(-abs(pull) / commitPx))
            return p.coerceIn(0f, 1f) * sign(pull)
        }

    /**
     * A crown event of [delta] px, positive toward the end. Returns the side it armed when it
     * starts a gesture and arms one, else null.
     */
    fun onCrown(atMs: Long, delta: Float, ends: Ends): Side? {
        val starts = startsGesture(atMs)
        lastEventMs = atMs
        fromCrown = true
        if (!starts) return null
        // A gesture starts with no pull: the last one's springs back before the gap ends.
        spent = false
        armed = null
        pull = 0f
        clearSamples()
        if (ends.blocked) {
            drop()
            return null
        }
        armed = when {
            delta > 0f && ends.atEnd && ends.hasNext -> Side.NEXT
            delta < 0f && ends.atTop && ends.hasPrevious -> Side.PREVIOUS
            else -> null
        }
        return armed
    }

    /** True while an event at [atMs] belongs to a gesture that already switched. */
    fun holds(atMs: Long): Boolean = spent && !startsGesture(atMs)

    /**
     * A crown event at [atMs] that the deck took for itself while it switches. The gesture that
     * made the switch stays [spent]: one long spin moves one session. A gesture that starts here
     * is not spent, so once the switch ends the rest of it turns the new transcript. It never
     * arms, since only a gesture's first event arms.
     */
    fun held(atMs: Long) {
        if (startsGesture(atMs)) {
            spent = false
            armed = null
            pull = 0f
            clearSamples()
        }
        lastEventMs = atMs
        fromCrown = true
    }

    /** A finger went down: touch drags keep the list's own stretch until the next crown gesture. */
    fun onTouch() {
        fromCrown = false
        drop()
    }

    /**
     * Before the list scrolls by [delta] px (positive toward the end): a turn back against the
     * pull drains it first. Returns the px taken.
     */
    fun onPreScroll(delta: Float): Float {
        if (pull == 0f || delta == 0f || sign(delta) == sign(pull)) return 0f
        val take = if (pull > 0f) maxOf(delta, -pull) else minOf(delta, -pull)
        pull += take
        if (abs(pull) < EPSILON) pull = 0f
        sample()
        return take
    }

    /**
     * After the list scrolled: [leftover] px it could not take, positive past the end. The pull
     * takes it only after a crown event and only toward a session, so a touch drag, or a list
     * with nothing past it, keeps the list's own stretch.
     */
    fun onPostScroll(leftover: Float, ends: Ends): Taken {
        if (leftover == 0f || !fromCrown) return Taken(0f)
        if (spent) return Taken(leftover)
        val side = sideOf(leftover)
        if (ends.blocked) {
            drop()
            return Taken(0f)
        }
        if (!ends.has(side)) return Taken(0f)
        if (pull != 0f && sideOf(pull) != side) pull = 0f
        pull += leftover
        sample()
        if (armed == side && abs(pull) >= commitPx) {
            val v = velocity()
            spent = true
            armed = null
            pull = 0f
            clearSamples()
            return Taken(leftover, side, v)
        }
        return Taken(leftover)
    }

    /** The crown let go short of a switch: the pull springs back. The gesture stays armed. */
    fun release() {
        pull = 0f
        clearSamples()
    }

    /** Drops the pull to 0 and disarms it until the next gesture. */
    fun drop() {
        pull = 0f
        armed = null
        clearSamples()
    }

    /**
     * Goes on from a pull still on screen at [shown] progress (signed), springing back after a
     * [release]: the next leftover adds to what the operator sees.
     */
    fun carry(shown: Float) {
        if (pull != 0f || shown == 0f) return
        val side = sideOf(shown)
        val p = abs(shown)
        val px = if (armed == side) {
            p * commitPx
        } else {
            -commitPx * ln(1f - (p / UNARMED_CAP).coerceAtMost(MAX_UNARMED_SHARE))
        }
        pull = if (side == Side.NEXT) px else -px
    }

    /**
     * How fast the pull grew over the last [VELOCITY_WINDOW_MS] of crown events, in px per
     * second toward the side it heads for. 0 with fewer than two event times.
     */
    fun velocity(): Float {
        if (samples.size < 2) return 0f
        val now = samples.last()
        var i = samples.size - 2
        while (i > 0 && samples[i] > now - VELOCITY_WINDOW_MS) i--
        val dt = now - samples[i]
        if (dt <= 0L) return 0f
        return abs(pulls.last() - pulls[i]) * 1000f / dt
    }

    private fun startsGesture(atMs: Long): Boolean = lastEventMs < 0L || atMs - lastEventMs > GESTURE_GAP_MS

    private fun sideOf(px: Float): Side = if (px > 0f) Side.NEXT else Side.PREVIOUS

    /** Records the pull at the latest crown event time: the leftovers of one event share its time. */
    private fun sample() {
        if (samples.isNotEmpty() && samples.last() == lastEventMs) {
            pulls[pulls.size - 1] = pull
            return
        }
        samples.addLast(lastEventMs)
        pulls.addLast(pull)
        while (samples.size > MAX_SAMPLES) {
            samples.removeFirst()
            pulls.removeFirst()
        }
    }

    private fun clearSamples() {
        samples.clear()
        pulls.clear()
    }

    companion object {
        /** The pull that switches sessions, in dp. A starting value to tune on the watch. */
        const val COMMIT_DP = 64f

        /** The most an unarmed pull shows: a third of the way. */
        const val UNARMED_CAP = 0.35f

        /** A crown gesture ends after this long without an event: the library's gap. */
        const val GESTURE_GAP_MS = 200L

        /** The pull springs back this long after the last leftover that did not switch. */
        const val RELEASE_MS = 160L

        /** The window of [velocity]. */
        const val VELOCITY_WINDOW_MS = 50L

        private const val MAX_SAMPLES = 16
        private const val EPSILON = 0.01f

        /** [carry] stops short of the cap, where the unarmed curve has no inverse. */
        private const val MAX_UNARMED_SHARE = 0.99f
    }
}
