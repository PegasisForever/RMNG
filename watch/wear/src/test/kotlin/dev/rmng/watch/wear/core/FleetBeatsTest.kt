package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.CloneState.IDLE
import dev.rmng.watch.shared.CloneState.OFFLINE
import dev.rmng.watch.shared.CloneState.UNKNOWN
import dev.rmng.watch.shared.CloneState.WORKING
import dev.rmng.watch.shared.RelayCodec
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.FleetBeats.Companion.BURST_MS
import dev.rmng.watch.wear.core.FleetBeats.Companion.OWN_MS
import dev.rmng.watch.wear.core.FleetEvent.NEEDS_YOU
import dev.rmng.watch.wear.core.FleetEvent.RUN_ENDED
import dev.rmng.watch.wear.core.FleetEvent.RUN_STARTED
import dev.rmng.watch.wear.io.Haptic
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which fleet changes the open app plays, and how each one feels. */
class FleetBeatsTest {
    private var now = 1_800_000_000_000L
    private val beats = FleetBeats { now }

    /** A summary of clones a, b and c in [states], with [attention] asking for the operator (unread). */
    private fun fleet(vararg states: CloneState, attention: Set<String> = emptySet(), muted: Set<String> = emptySet(), parent: Map<String, String> = emptyMap()): WatchSummary {
        val ids = listOf("a", "b", "c")
        val rows = states.mapIndexed { i, s -> CloneRow(ids[i], state = s, unread = ids[i] in attention, muted = ids[i] in muted, parent = parent[ids[i]]) }
        return WatchSummary(attention = ids.filter { it in attention }, clones = rows)
    }

    /** Waits past the burst window, then hands [summary] in. */
    private fun next(summary: WatchSummary, dimmed: Boolean = false): FleetEvent? {
        now += BURST_MS
        return beats.onSummary(summary, dimmed)
    }

    @Test fun eachEventHasItsOwnHaptic() {
        assertEquals(Haptic.NEEDS_YOU, NEEDS_YOU.haptic)
        assertEquals(Haptic.RUN_STARTED, RUN_STARTED.haptic)
        assertEquals(Haptic.RUN_ENDED, RUN_ENDED.haptic)
    }

    @Test fun theFirstSummaryIsTheBaseline() {
        assertNull(next(fleet(WORKING, IDLE)))
        assertNull(next(fleet(WORKING, IDLE)))
    }

    @Test fun idleToWorkingStartsARunAndWorkingToIdleEndsIt() {
        next(fleet(IDLE, IDLE))
        assertEquals(RUN_STARTED, next(fleet(WORKING, IDLE)))
        assertNull(next(fleet(WORKING, IDLE)))
        assertEquals(RUN_ENDED, next(fleet(IDLE, IDLE)))
    }

    /** A run that ends with the clone asking for the operator leaves the haptic to the attention event. */
    @Test fun aRunThatEndsAskingPlaysOnlyTheAttentionEvent() {
        next(fleet(WORKING))
        assertNull(next(fleet(IDLE, attention = setOf("a"))))
        assertEquals(NEEDS_YOU, beats.onAttention())
    }

    /**
     * A clone that was already unread raises no attention event (the server's edge is unread
     * going from false to true), so its run end plays here.
     */
    @Test fun anOldAskDoesNotSwallowARunEnd() {
        next(fleet(WORKING, attention = setOf("a")))
        assertEquals(RUN_ENDED, next(fleet(IDLE, attention = setOf("a"))))
    }

    /** An unknown reading keeps the state before it, so a run that ends behind one still ends. */
    @Test fun anUnknownReadingKeepsTheStateBeforeIt() {
        next(fleet(WORKING))
        assertNull(next(fleet(UNKNOWN)))
        assertEquals(RUN_ENDED, next(fleet(IDLE)))
        assertNull(next(fleet(UNKNOWN)))
        assertNull(next(fleet(IDLE)))
    }

    @Test fun offlineStartsAndEndsNothing() {
        next(fleet(WORKING))
        assertNull(next(fleet(OFFLINE)))
        assertNull(next(fleet(WORKING)))
        assertNull(next(fleet(OFFLINE)))
        assertNull(next(fleet(IDLE)))
    }

    /** Muted clones and sub clones never reach the attention list, and play nothing either. */
    @Test fun mutedAndSubClonesPlayNothing() {
        next(fleet(IDLE, IDLE, muted = setOf("a"), parent = mapOf("b" to "c")))
        assertNull(next(fleet(WORKING, WORKING, muted = setOf("a"), parent = mapOf("b" to "c"))))
        assertNull(next(fleet(IDLE, IDLE, muted = setOf("a"), parent = mapOf("b" to "c"))))
    }

    /** A clone new to the fleet sets its baseline: it starts nothing. */
    @Test fun aNewCloneIsItsOwnBaseline() {
        next(fleet(IDLE))
        assertNull(next(fleet(IDLE, WORKING)))
        assertEquals(RUN_ENDED, next(fleet(IDLE, IDLE)))
    }

    /** A reconnect starts from the summary it gets: what changed while away plays nothing. */
    @Test fun aReconnectIsANewBaseline() {
        next(fleet(IDLE, WORKING))
        beats.baseline()
        assertNull(next(fleet(WORKING, IDLE)))
        assertEquals(RUN_ENDED, next(fleet(IDLE, IDLE)))
    }

    /** Several clones change in one summary: the strongest event plays, once. */
    @Test fun oneSummaryPlaysItsStrongestEvent() {
        next(fleet(IDLE, WORKING, IDLE))
        assertEquals(RUN_ENDED, next(fleet(WORKING, IDLE, WORKING)))
    }

    /** The send already confirmed: the run it starts plays nothing. The run's end still plays. */
    @Test fun theOperatorsOwnStartPlaysNothing() {
        next(fleet(IDLE))
        beats.acted("a", OwnAction.STARTS_RUN)
        now += 6_000
        assertNull(next(fleet(WORKING)))
        assertEquals(RUN_ENDED, next(fleet(IDLE)))
        // The mark is used up: a second run start plays.
        assertEquals(RUN_STARTED, next(fleet(WORKING)))
    }

    /** Esc, or the host agent's stop: the run end it causes plays nothing. */
    @Test fun theOperatorsOwnEndPlaysNothing() {
        next(fleet(WORKING))
        beats.acted("a", OwnAction.ENDS_RUN)
        now += 64_000
        assertNull(next(fleet(IDLE)))
    }

    /** A mark covers only the change its action causes, and only for its clone. */
    @Test fun aMarkCoversOnlyItsOwnChange() {
        next(fleet(WORKING, IDLE))
        beats.acted("a", OwnAction.STARTS_RUN)
        // A reply to a clone that was already working: the end that follows is the agent's news.
        assertEquals(RUN_ENDED, next(fleet(IDLE, IDLE)))
        assertEquals(RUN_STARTED, next(fleet(WORKING, IDLE)))
        beats.acted("a", OwnAction.ENDS_RUN)
        assertEquals(RUN_STARTED, next(fleet(WORKING, WORKING)))
    }

    /** Sends [action] to clone a through [FleetBeats.owned], failing with [e]. */
    private fun failedSend(action: OwnAction, e: Exception) = runBlocking {
        runCatching { beats.owned<Unit>("a", action) { throw e } }
    }

    /** A refused send started nothing: the clone's next start, from the desk, plays. */
    @Test fun aSendThatSurelyFailedDropsItsMark() {
        next(fleet(IDLE))
        failedSend(OwnAction.STARTS_RUN, RmngHttpException(409, "a dialog is open", "/api/sessions"))
        assertEquals(RUN_STARTED, next(fleet(WORKING)))
        failedSend(OwnAction.ENDS_RUN, IOException("failed to connect"))
        assertEquals(RUN_ENDED, next(fleet(IDLE)))
    }

    /** A send that may have gone out keeps its mark. */
    @Test fun aSendThatMayHaveGoneOutKeepsItsMark() {
        next(fleet(IDLE))
        failedSend(OwnAction.STARTS_RUN, RmngHttpException(RelayCodec.STATUS_RELAY_TIMEOUT, "relay: timed out", "/api/sessions"))
        assertNull(next(fleet(WORKING)))
    }

    /** An older send's failure leaves the mark of a newer one. */
    @Test fun aFailureLeavesANewerMark() {
        next(fleet(IDLE))
        val first = beats.acted("a", OwnAction.STARTS_RUN)
        beats.acted("a", OwnAction.STARTS_RUN)
        beats.unacted("a", first)
        assertNull(next(fleet(WORKING)))
    }

    @Test fun aMarkRunsOut() {
        next(fleet(IDLE))
        beats.acted("a", OwnAction.STARTS_RUN)
        now += OWN_MS
        assertEquals(RUN_STARTED, next(fleet(WORKING)))
    }

    /** Dimmed, a run start waits for the screen to show it, so it plays nothing. A run end plays. */
    @Test fun dimmedOnlyARunStartIsQuiet() {
        next(fleet(IDLE, WORKING))
        assertNull(next(fleet(WORKING, WORKING), dimmed = true))
        assertEquals(RUN_ENDED, next(fleet(WORKING, IDLE), dimmed = true))
    }

    /** A summary and its attention events come as one burst: one haptic, the strongest. */
    @Test fun oneHapticPerBurst() {
        next(fleet(WORKING, IDLE))
        assertEquals(RUN_ENDED, next(fleet(IDLE, IDLE)))
        now += 10
        assertEquals(NEEDS_YOU, beats.onAttention())
        now += 10
        assertNull(beats.onAttention())
        now += 10
        assertNull(beats.onSummary(fleet(IDLE, WORKING), dimmed = false))
        now += BURST_MS
        assertEquals(NEEDS_YOU, beats.onAttention())
    }

    @Test fun aWeakerEventAfterAStrongerOneWaitsOutTheBurst() {
        next(fleet(IDLE, WORKING))
        assertEquals(NEEDS_YOU, beats.onAttention())
        now += BURST_MS - 1
        assertNull(beats.onSummary(fleet(WORKING, WORKING), dimmed = false))
    }
}
