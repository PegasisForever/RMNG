package dev.rmng.watch.wear.core

import kotlin.math.abs

/**
 * The desk remote's crown: one clone per [stepPx] of turn, through a list of clones. A turn
 * that pushes past the first or last clone bumps once per crown gesture, and a gesture ends
 * after [gapMs] without a crown event, as on a card list ([ZoomDetents] does the same for the
 * screenshot's zoom).
 *
 * Turn left over from an earlier gesture is dropped, so each gesture starts a full step from
 * the next clone. It compares crown event times only, so a test drives it with no clock.
 */
class RemoteDial(private val stepPx: Float, private val gapMs: Long) {
    /** Where one crown event left the dial: the clone's [index], and what the crown plays. */
    data class Turn(val index: Int, val detent: Detent?)

    private var carry = 0f
    private var lastEventMs = -1L
    private var limitPlayed = false

    /**
     * One crown event of [pixels] (positive turns toward the end of the list) at [uptimeMs],
     * with the dial on [index] of [count] clones. A fast event can move more than one clone, and
     * plays one step.
     */
    fun onCrown(index: Int, count: Int, pixels: Float, uptimeMs: Long): Turn {
        if (lastEventMs < 0 || uptimeMs - lastEventMs > gapMs) {
            carry = 0f
            limitPlayed = false
        }
        lastEventMs = uptimeMs
        if (count <= 0 || pixels == 0f) return Turn(index, null)
        val at = index.coerceIn(0, count - 1)
        val atStart = pixels < 0 && at == 0
        if (atStart || (pixels > 0 && at == count - 1)) {
            carry = 0f
            if (limitPlayed) return Turn(at, null)
            limitPlayed = true
            return Turn(at, Detent.Limit(atStart))
        }
        limitPlayed = false
        // A turn back drops what the other way had gathered.
        if (carry != 0f && (carry > 0) != (pixels > 0)) carry = 0f
        carry += pixels
        val steps = (carry / stepPx).toInt()
        if (steps == 0) return Turn(at, null)
        carry -= steps * stepPx
        val to = (at + steps).coerceIn(0, count - 1)
        // A spin that runs into an end stops there: the next event in that way bumps.
        if (abs(to - at) < abs(steps)) carry = 0f
        return Turn(to, Detent.Step)
    }

    companion object {
        /** The turn that moves one clone, in dp. A starting value to tune on the watch. */
        const val STEP_DP = 36f
    }
}

/**
 * Which clone the desk remote shows, and the one POST /api/activate at a time that puts it on
 * the desk. The desk's selection is [desk], as the summary or a done switch last said.
 *
 * - [show] points the remote at a clone and asks for no switch.
 * - [aim] points the remote at a clone the crown turned to. It needs a switch when it is not on the desk and not
 *   already in flight.
 * - [rest] says the crown rested on the clone the remote shows. Only then does [due] hand out
 *   a switch, and only while none is in flight. So a quick turn through the list sends nothing,
 *   and the latest clone the crown rested on wins.
 * - [done] ends the switch in flight. When the remote has moved on meanwhile, [due] then hands
 *   out its clone, also when that clone was on the desk before the switch landed.
 *
 * A failed switch for the clone the remote shows sets [failure]. It does not retry on its own:
 * turning away and back aims again.
 */
class DeskSwitch(desk: String?, target: String?) {
    /** The desk's selection, as the watch last heard it. */
    var desk: String? = desk
        private set

    /** The clone the remote shows. */
    var target: String? = target
        private set

    /** The clone a switch is in flight for, or null. */
    var inFlight: String? = null
        private set

    /** Why the switch to [target] failed, or null. */
    var failure: String? = null
        private set

    /** [target] still needs a switch. */
    var pending = false
        private set

    private var rested = false

    /** [target] came from [aim], not [show]: the operator turned to it. */
    private var aimed = false

    /** What [done] means for the screen. */
    enum class Outcome {
        /** The desk shows the clone the remote shows: play the confirm. */
        SHOWN,

        /** The switch to the clone the remote shows failed: show [failure] with the heavy click. */
        FAILED,

        /** The switch was for a clone the remote has left: nothing to show. */
        STALE,
    }

    /** Shows [id] with no switch: the remote opened there, or the clone it showed is gone. */
    fun show(id: String) {
        target = id
        failure = null
        rested = false
        aimed = false
        pending = false
    }

    fun aim(id: String) {
        if (id == target) return
        target = id
        failure = null
        rested = false
        aimed = true
        pending = id != desk && id != inFlight
    }

    /** The crown rested on [target]. */
    fun rest() {
        rested = true
    }

    /** The clone to switch the desk to now, or null. The caller runs it and calls [done]. */
    fun due(): String? {
        if (!pending || !rested || inFlight != null) return null
        pending = false
        return target.also { inFlight = it }
    }

    /** The switch to [id] ended, with [error] when it failed. */
    fun done(id: String, error: String?): Outcome {
        if (inFlight == id) inFlight = null
        if (error == null) desk = id
        // A switch that landed for a clone the crown left moved the desk away from the aimed one,
        // which may have been on the desk when the crown turned back to it.
        if (error == null && id != target && aimed) pending = target != desk && target != inFlight
        return when {
            id != target -> Outcome.STALE
            error == null -> Outcome.SHOWN
            else -> {
                failure = error
                Outcome.FAILED
            }
        }
    }

    /** The summary says the desk shows [id]. */
    fun deskIs(id: String?) {
        desk = id
        if (id == target && inFlight == null) pending = false
    }

    companion object {
        /** How long the crown rests on a clone before the desk switches to it. */
        const val REST_MS = 500L
    }
}
