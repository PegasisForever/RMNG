package dev.rmng.watch.wear.io

import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.LiveRun
import dev.rmng.watch.wear.core.LiveRuns
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [LiveUpdates] between its store, the notification and the clock, with fakes for each. */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveUpdatesTest {
    private val t0 = 1_800_000_000_000L
    private val clone = "we-142"

    private class FakeStore : RunStore {
        var runs = LiveRuns()
        var asked = false
        var saves = 0

        override suspend fun load() = runs

        override suspend fun save(runs: LiveRuns) {
            this.runs = runs
            saves++
        }

        override suspend fun asked() = asked

        override suspend fun setAsked() {
            asked = true
        }
    }

    private class FakeSurface(var permitted: Boolean = true) : RunSurface {
        val shown = mutableMapOf<String, LiveRun>()
        val log = mutableListOf<String>()

        override fun permitted() = permitted

        override fun show(run: LiveRun, now: Long) {
            if (!permitted) return
            shown[run.clone] = run
            log += "show ${run.clone}"
        }

        override fun hide(clone: String) {
            shown -= clone
            log += "hide $clone"
        }
    }

    private val stored = WatchSummary(
        attention = listOf(clone),
        clones = listOf(CloneRow(clone, "Fix login redirect", CloneState.IDLE, unread = true, sessions = SessionCounts(idle = 1))),
    )
    private val working = WatchSummary(clones = listOf(CloneRow(clone, "Fix login redirect", CloneState.WORKING, sessions = SessionCounts(busy = 1))))

    private class FakeAlarm : RunAlarm {
        var at: Long? = null
        var sets = 0

        override fun set(at: Long, now: Long) {
            this.at = at
            sets++
        }

        override fun cancel() {
            at = null
        }
    }

    private fun TestScope.live(store: RunStore = FakeStore(), surface: RunSurface = FakeSurface(), alarm: RunAlarm = RunAlarm.None) =
        LiveUpdates(store, surface, { stored }, backgroundScope, alarm) { t0 + testScheduler.currentTime }

    private fun TestScope.now() = t0 + testScheduler.currentTime

    @Test fun aSendShowsTheCloneAndTheNeedsYouSummaryEndsIt() = runTest {
        val store = FakeStore()
        val surface = FakeSurface()
        val live = live(store, surface)
        live.sent(clone, now())
        runCurrent()
        assertEquals("Fix login redirect", surface.shown.getValue(clone).title)
        assertEquals(setOf(clone), store.runs.runs.keys)

        advanceTimeBy(5_000)
        live.onSummary(working, now())
        advanceTimeBy(60_000)
        live.onSummary(stored, now())
        assertEquals(listOf("show $clone", "hide $clone"), surface.log)
        assertTrue(store.runs.runs.isEmpty())
    }

    @Test fun theTimerEndsARunWithNoNews() = runTest {
        val surface = FakeSurface()
        val live = live(surface = surface)
        live.sent(clone, now())
        runCurrent()
        // The stored summary still says the clone needs the operator: the grace check ends it.
        advanceTimeBy(LiveRuns.GRACE_MS - 1)
        runCurrent()
        assertTrue(clone in surface.shown)
        advanceTimeBy(2)
        runCurrent()
        assertFalse(clone in surface.shown)
    }

    @Test fun anArmedRunEndsAtItsDeadline() = runTest {
        val surface = FakeSurface()
        val live = live(surface = surface)
        live.sent(clone, now())
        runCurrent()
        live.onSummary(working, now())
        advanceTimeBy(LiveRuns.TIMEOUT_MS - 1)
        runCurrent()
        assertTrue(clone in surface.shown)
        advanceTimeBy(2)
        runCurrent()
        assertFalse(clone in surface.shown)
    }

    /**
     * A frozen or killed process never runs its own timer, so the alarm holds the same time, and
     * the check it sends ends the run in a new process.
     */
    @Test fun theAlarmEndsARunWhenTheProcessTimerNeverFires() = runTest {
        val store = FakeStore()
        val surface = FakeSurface()
        val alarm = FakeAlarm()
        val sentAt = now()
        live(store, surface, alarm).sent(clone, sentAt)
        runCurrent()
        assertEquals(sentAt + LiveRuns.GRACE_MS, alarm.at)

        // A summary that shows the clone working arms the run: the alarm moves to the deadline.
        advanceTimeBy(5_000)
        val armed = live(store, surface, alarm)
        armed.onSummary(working, now())
        assertEquals(sentAt + LiveRuns.TIMEOUT_MS, alarm.at)
        // A summary that leaves the deadline where it was does not set the alarm again.
        val sets = alarm.sets
        armed.onSummary(working, now() + 1_000)
        assertEquals(sets, alarm.sets)
        armed.onSummary(stored, now() + 60_000)
        assertEquals("the run ended, so no alarm is left", null, alarm.at)

        // The next run's process is gone when the alarm fires. A new one runs the check.
        val second = now()
        live(store, surface, alarm).sent(clone, second)
        runCurrent()
        val fired = alarm.at!!
        assertEquals(second + LiveRuns.GRACE_MS, fired)
        LiveUpdates(store, surface, { stored }, backgroundScope, alarm) { fired }.check()
        assertFalse(clone in surface.shown)
        assertTrue(store.runs.runs.isEmpty())
        assertEquals(null, alarm.at)
    }

    /** A send reads the stored summary and posts in its own context, off the main thread on the watch. */
    @Test fun aSendWorksInItsOwnContext() = runTest {
        var where: String? = null
        val live = LiveUpdates(FakeStore(), FakeSurface(), {
            where = currentCoroutineContext()[CoroutineName]?.name
            stored
        }, backgroundScope, work = CoroutineName("work")) { now() }
        live.sent(clone, now())
        runCurrent()
        assertEquals("work", where)
    }

    @Test fun aDismissalHoldsAcrossAProcessRestart() = runTest {
        val store = FakeStore()
        val surface = FakeSurface()
        val first = live(store, surface)
        first.sent(clone, now())
        runCurrent()
        first.dismissed(clone, store.runs.runs.getValue(clone).id, unpinned = true)
        assertFalse(clone in surface.shown)

        // A new process reads the dismissed run back from the store.
        val again = live(store, surface)
        again.sent(clone, now())
        runCurrent()
        assertFalse(clone in surface.shown)
        assertEquals(listOf("show $clone", "hide $clone"), surface.log)
    }

    @Test fun noRunsMeansNoStoreWorkPerSummary() = runTest {
        val store = FakeStore()
        val live = live(store)
        live.onSummary(working, now())
        live.onSummary(stored, now())
        assertEquals(0, store.saves)
    }

    @Test fun withoutThePermissionTheFirstRunAsksOnce() = runTest {
        val store = FakeStore()
        val surface = FakeSurface(permitted = false)
        val live = live(store, surface)
        live.sent(clone, now())
        runCurrent()
        assertTrue(live.asking.value)
        assertTrue(surface.shown.isEmpty())

        surface.permitted = true
        live.answered(granted = true)
        runCurrent()
        assertFalse(live.asking.value)
        assertTrue(store.asked)
        assertTrue("the run shows once allowed", clone in surface.shown)
    }

    @Test fun afterNotNowItDoesNotAskAgain() = runTest {
        val store = FakeStore()
        val surface = FakeSurface(permitted = false)
        val live = live(store, surface)
        live.sent(clone, now())
        runCurrent()
        live.answered(granted = false)
        runCurrent()
        assertTrue(store.asked)

        live.sent(clone, now())
        runCurrent()
        assertFalse(live.asking.value)
    }
}
