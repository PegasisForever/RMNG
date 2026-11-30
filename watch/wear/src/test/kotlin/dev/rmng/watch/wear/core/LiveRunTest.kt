package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.LiveRuns.Companion.EXTEND_MS
import dev.rmng.watch.wear.core.LiveRuns.Companion.GRACE_MS
import dev.rmng.watch.wear.core.LiveRuns.Companion.TIMEOUT_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The runs behind the Live Update: when one starts, ends, and shows. */
class LiveRunTest {
    private val t0 = 1_800_000_000_000L
    private val clone = "we-142"

    private fun row(state: CloneState, sessions: SessionCounts? = null, unread: Boolean = false) =
        CloneRow(clone, "Fix login redirect", state, unread = unread, sessions = sessions)

    private fun fleet(row: CloneRow?, attention: Boolean = false, others: List<CloneRow> = emptyList()) =
        WatchSummary(attention = if (attention) listOf(clone) else emptyList(), clones = listOfNotNull(row) + others)

    /** The clone needs the operator: they reply from the watch. */
    private val waitingForYou = fleet(row(CloneState.IDLE, SessionCounts(idle = 1), unread = true), attention = true)
    private val working = fleet(row(CloneState.WORKING, SessionCounts(busy = 1)))
    private val idle = fleet(row(CloneState.IDLE, SessionCounts(idle = 1)))
    private val needsYou = fleet(row(CloneState.IDLE, SessionCounts(idle = 1), unread = true), attention = true)

    private fun started(at: Long = t0, summary: WatchSummary? = waitingForYou): LiveRuns.Step =
        LiveRuns().send(clone, "Fix login redirect", at, summary)

    private fun LiveRuns.Step.then(f: (LiveRuns) -> LiveRuns.Step): LiveRuns.Step = f(state)

    private fun hides(step: LiveRuns.Step): List<HideWhy> = step.effects.filterIsInstance<RunEffect.Hide>().map { it.why }

    private fun shows(step: LiveRuns.Step): List<LiveRun> = step.effects.filterIsInstance<RunEffect.Show>().map { it.run }

    @Test fun aSendStartsARunAndShowsIt() {
        val step = started()
        val run = step.state.runs.getValue(clone)
        assertEquals(listOf(run), shows(step))
        assertEquals("Fix login redirect", run.title)
        assertEquals(t0, run.id)
        assertEquals(t0, run.sentAt)
        assertEquals(t0 + TIMEOUT_MS, run.deadline)
        assertFalse(run.armed)
        assertEquals(RunPhase.ATTENTION, run.phase)
    }

    @Test fun workingThenNeedsYouEndsTheRun() {
        val armed = started().then { it.summary(working, t0 + 5_000) }
        assertTrue(armed.state.runs.getValue(clone).armed)
        assertEquals(emptyList<HideWhy>(), hides(armed))

        val end = armed.then { it.summary(needsYou, t0 + 20_000) }
        assertEquals(listOf(HideWhy.NEEDS_YOU), hides(end))
        assertTrue(end.state.runs.isEmpty())
    }

    @Test fun workingThenIdleEndsTheRun() {
        val end = started().then { it.summary(working, t0 + 5_000) }.then { it.summary(idle, t0 + 70_000) }
        assertEquals(listOf(HideWhy.IDLE), hides(end))
        assertTrue(end.state.runs.isEmpty())
    }

    /** The clone still reads as it did before the reply: the agent may not have started. */
    @Test fun beforeTheCloneWorksTheOldStateDoesNotEndTheRun() {
        val early = started().then { it.summary(needsYou, t0 + 3_000) }.then { it.summary(idle, t0 + 10_000) }
        assertEquals(emptyList<HideWhy>(), hides(early))
        assertEquals(RunPhase.IDLE, early.state.runs.getValue(clone).phase)

        val late = early.then { it.summary(idle, t0 + GRACE_MS) }
        assertEquals(listOf(HideWhy.IDLE), hides(late))
    }

    /** No summary since the send: the grace check ends it on the stored state. */
    @Test fun withNoNewsTheGraceCheckEndsTheRun() {
        val step = started()
        assertEquals(emptyList<HideWhy>(), hides(step.then { it.tick(t0 + GRACE_MS - 1) }))
        assertEquals(listOf(HideWhy.NEEDS_YOU), hides(step.then { it.tick(t0 + GRACE_MS) }))
    }

    @Test fun aSummaryStoredBeforeTheSendIsIgnored() {
        val step = started().then { it.summary(idle, t0 - 1) }
        assertEquals(emptyList<RunEffect>(), step.effects)
        assertEquals(started().state, step.state)
    }

    @Test fun anArmedRunWithNoNewsTimesOut() {
        val armed = started().then { it.summary(working, t0 + 5_000) }
        assertEquals(emptyList<HideWhy>(), hides(armed.then { it.tick(t0 + TIMEOUT_MS - 1) }))
        val end = armed.then { it.tick(t0 + TIMEOUT_MS) }
        assertEquals(listOf(HideWhy.TIMEOUT), hides(end))
        assertTrue(end.state.runs.isEmpty())
    }

    @Test fun aSummaryAfterTheDeadlineEndsTheRunFirst() {
        val end = started().then { it.summary(working, t0 + 5_000) }.then { it.summary(working, t0 + TIMEOUT_MS + 1) }
        assertEquals(listOf(HideWhy.TIMEOUT), hides(end))
        assertTrue(end.state.runs.isEmpty())
    }

    @Test fun aSecondSendRestartsTheTimer() {
        val first = started().then { it.summary(working, t0 + 5_000) }
        val t1 = t0 + 20 * 60_000L
        val second = first.then { it.send(clone, "Fix login redirect", t1, working) }
        val run = second.state.runs.getValue(clone)
        assertEquals("the same run", t0, run.id)
        assertEquals(t1, run.sentAt)
        assertEquals(t1 + TIMEOUT_MS, run.deadline)
        assertFalse("it waits for a sign of work again", run.armed)
        assertEquals(listOf(run), shows(second))
        // Past the first send's deadline, the run goes on.
        assertEquals(emptyList<HideWhy>(), hides(second.then { it.tick(t0 + TIMEOUT_MS + 1) }))
        assertEquals(listOf(HideWhy.TIMEOUT), hides(second.then { it.tick(t1 + TIMEOUT_MS) }))
    }

    @Test fun workTheSummaryShowsMovesTheDeadlineInSteps() {
        val armed = started().then { it.summary(working, t0 + 5_000) }
        assertEquals("under a step: no update", emptyList<LiveRun>(), shows(armed))
        assertEquals(t0 + TIMEOUT_MS, armed.state.runs.getValue(clone).deadline)

        val later = t0 + EXTEND_MS + 1_000
        val moved = armed.then { it.summary(working, later) }
        val run = moved.state.runs.getValue(clone)
        assertEquals(later + TIMEOUT_MS, run.deadline)
        assertEquals(listOf(run), shows(moved))
        assertEquals("the chronometer keeps counting from the send", t0, run.sentAt)
    }

    @Test fun aDismissedRunIsNeverShownAgain() {
        val armed = started().then { it.summary(working, t0 + 5_000) }
        val dismissed = armed.then { it.dismiss(clone, t0, t0 + 6_000, unpinned = false) }
        assertEquals(listOf(HideWhy.DISMISSED), hides(dismissed))
        assertTrue(dismissed.state.runs.getValue(clone).dismissed)
        assertEquals(emptyList<LiveRun>(), dismissed.state.showing())

        // Not when the deadline moves, and not on another send in the same run.
        val moved = dismissed.then { it.summary(working, t0 + EXTEND_MS + 6_000) }
        assertEquals(emptyList<LiveRun>(), shows(moved))
        val again = moved.then { it.send(clone, "Fix login redirect", t0 + EXTEND_MS + 7_000, working) }
        assertEquals(emptyList<LiveRun>(), shows(again))
        assertTrue(again.state.runs.getValue(clone).dismissed)

        // The run still ends, and the next run shows.
        val end = again.then { it.summary(working, t0 + EXTEND_MS + 9_000) }.then { it.summary(needsYou, t0 + EXTEND_MS + 80_000) }
        assertEquals(listOf(HideWhy.NEEDS_YOU), hides(end))
        val next = end.then { it.send(clone, "Fix login redirect", t0 + EXTEND_MS + 90_000, needsYou) }
        assertEquals(1, shows(next).size)
        assertEquals(t0 + EXTEND_MS + 90_000, next.state.runs.getValue(clone).id)
    }

    @Test fun unpinHidesTheRun() {
        val step = started().then { it.dismiss(clone, t0, t0 + 1_000, unpinned = true) }
        assertEquals(listOf(HideWhy.UNPINNED), hides(step))
        assertTrue(step.state.runs.getValue(clone).dismissed)
    }

    @Test fun aDismissalOfAnEarlierRunChangesNothing() {
        val step = started().then { it.dismiss(clone, t0 - 60_000, t0 + 1_000, unpinned = false) }
        assertEquals(emptyList<RunEffect>(), step.effects)
        assertFalse(step.state.runs.getValue(clone).dismissed)
    }

    @Test fun aNewQuestionEndsTheRunAtOnce() {
        val first = started().then { it.summary(fleet(row(CloneState.WORKING, SessionCounts(busy = 1))), t0 + 2_000) }
        assertEquals(0, first.state.runs.getValue(clone).waitingFloor)
        val asking = first.then { it.summary(fleet(row(CloneState.WORKING, SessionCounts(waiting = 1))), t0 + 9_000) }
        assertEquals(listOf(HideWhy.NEEDS_YOU), hides(asking))
    }

    /** Another session already waited at its prompt when the operator replied to this one. */
    @Test fun aSessionThatAlreadyWaitedIsNotANewQuestion() {
        val other = fleet(row(CloneState.WORKING, SessionCounts(busy = 1, waiting = 1)))
        val step = started().then { it.summary(other, t0 + 2_000) }.then { it.summary(other, t0 + 9_000) }
        assertEquals(emptyList<HideWhy>(), hides(step))
        assertEquals(1, step.state.runs.getValue(clone).waitingFloor)

        // That prompt is answered, then this session asks: one waiting again, above the floor.
        val answered = step.then { it.summary(fleet(row(CloneState.WORKING, SessionCounts(busy = 2))), t0 + 12_000) }
        assertEquals(0, answered.state.runs.getValue(clone).waitingFloor)
        val asks = answered.then { it.summary(other, t0 + 15_000) }
        assertEquals(listOf(HideWhy.NEEDS_YOU), hides(asks))
    }

    @Test fun offlineOrGoneEndsTheRunAtOnce() {
        val offline = started().then { it.summary(fleet(row(CloneState.OFFLINE)), t0 + 1_000) }
        assertEquals(listOf(HideWhy.OFFLINE), hides(offline))
        val gone = started().then { it.summary(fleet(null), t0 + 1_000) }
        assertEquals(listOf(HideWhy.OFFLINE), hides(gone))
    }

    @Test fun noReadingKeepsTheRun() {
        val step = started().then { it.summary(fleet(row(CloneState.UNKNOWN)), t0 + GRACE_MS + 1) }
        assertEquals(emptyList<RunEffect>(), step.effects)
        assertEquals(RunPhase.UNKNOWN, step.state.runs.getValue(clone).phase)
    }

    @Test fun eachCloneHasItsOwnRun() {
        val b = CloneRow("we-155", "Usage reset banner", CloneState.WORKING, sessions = SessionCounts(busy = 1))
        val both = started().then { it.send("we-155", "Usage reset banner", t0 + 1_000, fleet(null, others = listOf(b))) }
        assertEquals(setOf(clone, "we-155"), both.state.runs.keys)
        val end = both.then { it.summary(fleet(row(CloneState.WORKING, SessionCounts(busy = 1)), others = listOf(b)), t0 + 3_000) }
            .then { it.summary(fleet(row(CloneState.IDLE), attention = true, others = listOf(b)), t0 + 70_000) }
        assertEquals(listOf(RunEffect.Hide(clone, HideWhy.NEEDS_YOU)), end.effects)
        assertEquals(setOf("we-155"), end.state.runs.keys)
    }

    @Test fun theNextWakeIsTheGraceCheckThenTheDeadline() {
        val step = started()
        assertEquals(t0 + GRACE_MS, step.state.nextWake(t0))
        assertEquals(t0 + TIMEOUT_MS, step.state.nextWake(t0 + GRACE_MS))
        val armed = step.then { it.summary(working, t0 + 5_000) }
        assertEquals(t0 + TIMEOUT_MS, armed.state.nextWake(t0 + 5_000))
        assertNull(LiveRuns().nextWake(t0))
    }

    @Test fun thePhaseReadsTheSummary() {
        assertEquals(RunPhase.ATTENTION, RunPhase.of(needsYou, clone, null))
        assertEquals(RunPhase.WORKING, RunPhase.of(working, clone, null))
        assertEquals("a busy session counts while the clone reads idle", RunPhase.WORKING, RunPhase.of(fleet(row(CloneState.IDLE, SessionCounts(busy = 1))), clone, null))
        assertEquals(RunPhase.IDLE, RunPhase.of(idle, clone, null))
        assertEquals(RunPhase.UNKNOWN, RunPhase.of(fleet(row(CloneState.UNKNOWN)), clone, null))
        assertEquals(RunPhase.GONE, RunPhase.of(fleet(null), clone, null))
        assertEquals("no floor yet: no question", RunPhase.WORKING, RunPhase.of(fleet(row(CloneState.WORKING, SessionCounts(waiting = 1))), clone, null))
    }

    @Test fun theStateRoundTripsAsJson() {
        val state = started().then { it.summary(working, t0 + 5_000) }.state
        val json = RmngJson.encodeToString(LiveRuns.serializer(), state)
        assertEquals(state, RmngJson.decodeFromString(LiveRuns.serializer(), json))
    }
}
