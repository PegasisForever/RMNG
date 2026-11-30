package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.io.Haptic
import kotlin.coroutines.cancellation.CancellationException

/** A change in the fleet that the open app marks with its own haptic, strongest first. */
enum class FleetEvent(val haptic: Haptic) {
    /** A clone starts to need the operator: the server's attention event. */
    NEEDS_YOU(Haptic.NEEDS_YOU),

    /** A clone stops working and does not ask for the operator. */
    RUN_ENDED(Haptic.RUN_ENDED),

    /** A clone starts working. */
    RUN_STARTED(Haptic.RUN_STARTED),
}

/** What an action the operator took on the watch makes its clone do next. */
enum class OwnAction {
    /** A reply, a host agent message or a number key: the clone starts working. */
    STARTS_RUN,

    /** Esc or the host agent's stop: the clone stops working. */
    ENDS_RUN,
}

/** One [FleetBeats.acted] call: the operator's [action] at [at], epoch ms. */
class OwnMark internal constructor(internal val action: OwnAction, internal val at: Long)

/**
 * Picks the fleet events the open app plays, from the summary stream and its attention events.
 * Call [baseline] each time the stream connects: the next summary only sets what later ones
 * compare to, so nothing that changed while the app was closed plays.
 *
 * - Only clones the attention list could name count: top level and not muted.
 * - A run starts when a clone goes from idle to working, and ends when it goes from working to
 *   idle. An unknown reading keeps the state before it. Offline starts and ends nothing.
 * - A run that ends with the clone asking for the operator plays nothing here: the attention
 *   event right after it plays [FleetEvent.NEEDS_YOU].
 * - The run change that the operator's own action on the watch causes ([acted]) plays nothing,
 *   as the send or the key already confirmed. The mark lasts [OWN_MS], and the clone's next run
 *   change uses it up. A send that surely failed drops its mark ([owned]).
 * - One haptic per burst: within [BURST_MS] of a play, only a stronger event plays.
 * - While the screen is dimmed a run start plays nothing: the dimmed screen shows it only on
 *   the next ambient tick.
 */
class FleetBeats(private val clock: () -> Long = System::currentTimeMillis) {
    private class Seen(val state: CloneState, val unread: Boolean)

    /** Each clone's last known state, null until the summary after [baseline]. */
    private var known: Map<String, Seen>? = null
    private val own = HashMap<String, OwnMark>()
    private var played: FleetEvent? = null
    private var playedAt = 0L

    /** The stream (re)connected: its first summary is the new baseline. */
    @Synchronized
    fun baseline() {
        known = null
    }

    /** The operator did [action] to [clone] from the watch, now. Returns the mark, for [unacted]. */
    @Synchronized
    fun acted(clone: String, action: OwnAction): OwnMark = OwnMark(action, clock()).also { own[clone] = it }

    /** [mark]'s action surely did not reach [clone]. Drops the mark, unless a newer one replaced it. */
    @Synchronized
    fun unacted(clone: String, mark: OwnMark) {
        if (own[clone] === mark) own.remove(clone)
    }

    /** The event to play for [next], or null. [dimmed]: the watch shows the app in ambient. */
    @Synchronized
    fun onSummary(next: WatchSummary, dimmed: Boolean): FleetEvent? {
        val now = clock()
        val before = known
        val after = HashMap<String, Seen>(next.clones.size)
        var strongest: FleetEvent? = null
        for (row in next.clones) {
            val was = before?.get(row.id)
            val state = if (row.state == CloneState.UNKNOWN) was?.state ?: CloneState.UNKNOWN else row.state
            after[row.id] = Seen(state, row.unread)
            if (was == null || row.parent != null || row.muted) continue
            val change = when {
                was.state == CloneState.IDLE && state == CloneState.WORKING -> FleetEvent.RUN_STARTED
                was.state == CloneState.WORKING && state == CloneState.IDLE -> FleetEvent.RUN_ENDED
                else -> continue
            }
            val mark = own.remove(row.id)?.takeIf { now - it.at <= OWN_MS }?.action
            val mine = (change == FleetEvent.RUN_STARTED && mark == OwnAction.STARTS_RUN) ||
                (change == FleetEvent.RUN_ENDED && mark == OwnAction.ENDS_RUN)
            // The server's own test for a new attention event (control-server watch.rs).
            val asks = row.id in next.attention && !was.unread
            val quiet = mine || asks || (dimmed && change == FleetEvent.RUN_STARTED)
            if (!quiet && (strongest == null || change < strongest)) strongest = change
        }
        known = after
        own.values.removeAll { now - it.at > OWN_MS }
        return strongest?.let { admit(it, now) }
    }

    /** An attention event arrived: [FleetEvent.NEEDS_YOU], unless one just played. */
    @Synchronized
    fun onAttention(): FleetEvent? = admit(FleetEvent.NEEDS_YOU, clock())

    private fun admit(event: FleetEvent, now: Long): FleetEvent? {
        val last = played
        if (last != null && now - playedAt < BURST_MS && event >= last) return null
        played = event
        playedAt = now
        return event
    }

    /**
     * Runs [send] as the operator's [action] on [clone]. The mark goes in before the send, because
     * the summary that shows the clone working can arrive before the reply. A send that surely
     * failed drops it ([SendFailure.unsure] false), so the clone's next run change plays. One that
     * may have gone out keeps it.
     */
    suspend fun <T> owned(clone: String, action: OwnAction, send: suspend () -> T): T {
        val mark = acted(clone, action)
        try {
            return send()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!SendFailure.of(e).unsure) unacted(clone, mark)
            throw e
        }
    }

    companion object {
        /** A summary and the attention events after it arrive within this, as one server tick. */
        const val BURST_MS = 800L

        /**
         * How long an operator's action stays theirs: the server holds a working clone's slide
         * to idle for 60 s and reads clones every 4 s (control-server monitor.rs).
         */
        const val OWN_MS = 180_000L
    }
}
