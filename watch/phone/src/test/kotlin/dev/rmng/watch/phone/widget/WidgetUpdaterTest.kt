package dev.rmng.watch.phone.widget

import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.WatchSummary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The widget shows a new needs-you count at once, and any other change at most once a minute. */
@OptIn(ExperimentalCoroutinesApi::class)
class WidgetUpdaterTest {
    private fun summary(attention: List<String>, working: Int): WatchSummary {
        val clones = (attention.map { CloneRow(it, it, CloneState.IDLE, unread = true) }) +
            List(working) { CloneRow("w$it", "w$it", CloneState.WORKING) } +
            CloneRow("idle", "idle", CloneState.IDLE)
        return WatchSummary(attention = attention, clones = clones)
    }

    private class Rig(scope: TestScope) {
        val shown = mutableListOf<Pair<Long, FleetSnapshot>>()
        val clock = { scope.testScheduler.currentTime }
        val updater = WidgetUpdater(scope, { shown += clock() to it }, clock)
    }

    @Test
    fun theFirstSummaryShowsAtOnce() = runTest {
        val rig = Rig(this)
        rig.updater.onSummary(summary(listOf("a"), 2), savedAt = 1L)
        runCurrent()
        assertEquals(listOf(0L), rig.shown.map { it.first })
        assertEquals(1, rig.shown.single().second.counts.attention)
    }

    @Test
    fun changesInsideTheMinuteWaitForItsEndAndShowTheNewest() = runTest {
        val rig = Rig(this)
        rig.updater.onSummary(summary(emptyList(), 2), savedAt = 1L)
        advanceTimeBy(10_000)
        rig.updater.onSummary(summary(emptyList(), 3), savedAt = 2L)
        advanceTimeBy(10_000)
        rig.updater.onSummary(summary(emptyList(), 4), savedAt = 3L)
        advanceTimeBy(39_000)
        runCurrent()
        assertEquals("nothing new before the minute ends", 1, rig.shown.size)
        advanceTimeBy(1_001)
        assertEquals(listOf(0L, 60_000L), rig.shown.map { it.first })
        assertEquals(4, rig.shown.last().second.counts.working)
        assertEquals(3L, rig.shown.last().second.savedAt)
    }

    @Test
    fun aNewNeedsYouCountShowsAtOnceInsideTheMinute() = runTest {
        val rig = Rig(this)
        rig.updater.onSummary(summary(emptyList(), 2), savedAt = 1L)
        advanceTimeBy(5_000)
        rig.updater.onSummary(summary(emptyList(), 3), savedAt = 2L)
        advanceTimeBy(5_000)
        rig.updater.onSummary(summary(listOf("a"), 3), savedAt = 3L)
        runCurrent()
        assertEquals(listOf(0L, 10_000L), rig.shown.map { it.first })
        // The waiting working change is in the shown fleet: nothing is left to show at the minute's end.
        advanceTimeBy(120_000)
        assertEquals(2, rig.shown.size)
    }

    @Test
    fun theMinuteCountsFromTheLastShownFleet() = runTest {
        val rig = Rig(this)
        rig.updater.onSummary(summary(emptyList(), 2), savedAt = 1L)
        advanceTimeBy(30_000)
        rig.updater.onSummary(summary(listOf("a"), 2), savedAt = 2L)
        advanceTimeBy(20_000)
        rig.updater.onSummary(summary(listOf("a"), 3), savedAt = 3L)
        advanceTimeBy(39_000)
        runCurrent()
        assertEquals(2, rig.shown.size)
        advanceTimeBy(1_001)
        assertEquals(listOf(0L, 30_000L, 90_000L), rig.shown.map { it.first })
    }

    @Test
    fun theSameSummaryAgainShowsNothing() = runTest {
        val rig = Rig(this)
        rig.updater.onSummary(summary(listOf("a"), 2), savedAt = 1L)
        advanceTimeBy(120_000)
        rig.updater.onSummary(summary(listOf("a"), 2), savedAt = 1L)
        advanceTimeBy(120_000)
        assertEquals(1, rig.shown.size)
    }

    @Test
    fun theThrottleSaysWhenToShow() {
        val throttle = WidgetThrottle(intervalMs = 60_000)
        val a = FleetSnapshot.of(summary(emptyList(), 2), 1L)
        val b = FleetSnapshot.of(summary(emptyList(), 3), 2L)
        val c = FleetSnapshot.of(summary(listOf("x"), 3), 3L)
        assertEquals(0L, throttle.waitFor(a, 0))
        throttle.shown(a, 1_000)
        assertNull("shown already", throttle.waitFor(a, 2_000))
        assertEquals(45_000L, throttle.waitFor(b, 16_000))
        assertEquals("a new needs-you count", 0L, throttle.waitFor(c, 16_000))
        assertEquals(0L, throttle.waitFor(b, 61_000))
    }
}
