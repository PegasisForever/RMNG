package dev.rmng.watch.wear.data

import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.ComplicationPush
import dev.rmng.watch.wear.core.Fixtures
import dev.rmng.watch.wear.core.GlanceModel
import org.junit.Assert.assertEquals
import org.junit.Test

class SurfaceUpdaterTest {
    private val base = Fixtures.summary()

    /** [base] with the idle clone pega-we-120 working: only the complication's split changes. */
    private val oneMoreWorking = base.withState("pega-we-120", CloneState.WORKING)

    /** [base] with pega-we-131 no longer needing the operator: the attention count changes. */
    private val oneLessAttention = base.copy(attention = base.attention - "pega-we-131")

    private fun WatchSummary.withState(id: String, state: CloneState) =
        copy(clones = clones.map { if (it.id == id) it.copy(state = state) else it })

    private fun WatchSummary.withTitle(id: String, title: String) =
        copy(clones = clones.map { if (it.id == id) it.copy(title = title) else it })

    private var now = 1_000_000L
    private var tiles = 0
    private var complications = 0
    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
    private val updater = SurfaceUpdater(
        requestTile = { tiles++ },
        requestComplication = { complications++ },
        schedule = { delay, run -> scheduled += (now + delay) to run },
        clock = { now },
    )

    /** When the pushes waiting for their window's end are due. */
    private fun due(): List<Long> = scheduled.map { it.first }

    private fun runScheduledUntil(t: Long) {
        now = t
        val due = scheduled.filter { it.first <= t }
        scheduled.removeAll(due)
        due.forEach { it.second() }
    }

    @Test fun anUnchangedGlanceRequestsNothing() {
        updater.onSummary(base)
        updater.onSummary(base.copy(v = base.v))
        assertEquals(1, tiles)
        assertEquals(1, complications)
    }

    /**
     * An attention change goes out at once, even inside the window after the last push: the
     * deferred push waits on a clock that stops while the watch sleeps.
     */
    @Test fun anAttentionChangePushesBothAtOnce() {
        updater.onSummary(base)
        now += 5_000
        updater.onSummary(oneLessAttention)
        assertEquals(2, complications)
        // The tile redraws at once too: nothing waits for a window's end.
        assertEquals(2, tiles)
        assertEquals(emptyList<Long>(), due())
        updater.onSummary(null)
        assertEquals(3, complications)
        assertEquals(3, tiles)
    }

    @Test fun splitChangesInsideTheWindowMakeOneDeferredPush() {
        val window = SurfaceUpdater.COMPLICATION_INTERVAL_MS
        val tileWindow = SurfaceUpdater.TILE_INTERVAL_MS
        updater.onSummary(base)
        now += 5_000
        updater.onSummary(oneMoreWorking)
        now += 5_000
        updater.onSummary(base)
        assertEquals(1, tiles)
        assertEquals(1, complications)
        // The tile's redraw and the complication's push, each at its own window's end.
        assertEquals(listOf(1_000_000L + tileWindow, 1_000_000L + window), due())
        runScheduledUntil(1_000_000L + window)
        assertEquals(2, tiles)
        assertEquals(2, complications)
        // The window starts again from the deferred push.
        now += 1_000
        updater.onSummary(oneMoreWorking)
        assertEquals(2, complications)
        assertEquals(listOf(1_000_000L + window + tileWindow, 1_000_000L + 2 * window), due())
    }

    /** The complications guide's average rate: one push per 5 minutes. */
    @Test fun theWindowIsFiveMinutes() {
        assertEquals(300_000L, SurfaceUpdater.COMPLICATION_INTERVAL_MS)
    }

    /** A clone that starts to need the operator is never held back by the window. */
    @Test fun aNewFirstAttentionCloneGoesOutAtOnceInsideTheWindow() {
        updater.onSummary(base)
        now += 5_000
        updater.onSummary(oneMoreWorking)
        assertEquals(1, complications)
        now += 5_000
        // pega-we-120 now needs the operator in place of pega-we-150: the count stays at 2.
        val swapped = oneMoreWorking.copy(attention = listOf("pega-we-120", "pega-we-131"))
        updater.onSummary(swapped)
        assertEquals(2, complications)
        assertEquals(2, tiles)
    }

    /**
     * A push at once takes the place of the pushes waiting for their windows' end: they would
     * ask for the same summary again.
     */
    @Test fun aPushAtOnceReplacesTheWaitingPushes() {
        val window = SurfaceUpdater.COMPLICATION_INTERVAL_MS
        updater.onSummary(base)
        now += 5_000
        updater.onSummary(oneMoreWorking)
        assertEquals(2, due().size)
        now += 5_000
        updater.onSummary(oneMoreWorking.copy(attention = oneMoreWorking.attention - "pega-we-131"))
        assertEquals(2, tiles)
        assertEquals(2, complications)
        runScheduledUntil(1_000_000L + window)
        assertEquals(2, tiles)
        assertEquals(2, complications)
    }

    /** A smaller change after a push at once still waits for its window's end, and goes out then. */
    @Test fun aChangeAfterAPushAtOnceIsStillPushed() {
        val window = SurfaceUpdater.COMPLICATION_INTERVAL_MS
        val tileWindow = SurfaceUpdater.TILE_INTERVAL_MS
        updater.onSummary(base)
        now += 5_000
        updater.onSummary(oneMoreWorking)
        now += 5_000
        updater.onSummary(oneMoreWorking.copy(attention = oneMoreWorking.attention - "pega-we-131"))
        now += 5_000
        // pega-we-120 idle again: only the split changes.
        updater.onSummary(oneLessAttention)
        assertEquals(2, tiles)
        assertEquals(2, complications)
        runScheduledUntil(1_000_000L + tileWindow)
        assertEquals(3, tiles)
        assertEquals(2, complications)
        runScheduledUntil(1_000_000L + window)
        assertEquals(3, tiles)
        assertEquals(3, complications)
    }

    /** Saves with no change in who needs the operator redraw the tile at most once a minute. */
    @Test fun theTileRedrawsAtMostOnceAMinute() {
        updater.onSummary(base, savedAt = 1)
        assertEquals(1, tiles)
        now += 5_000
        updater.onSummary(base, savedAt = 2)
        now += 20_000
        updater.onSummary(oneMoreWorking, savedAt = 3)
        assertEquals(1, tiles)
        assertEquals(listOf(1_060_000L, 1_000_000L + SurfaceUpdater.COMPLICATION_INTERVAL_MS), due())
        runScheduledUntil(1_060_000L)
        assertEquals(2, tiles)
        // Past the window: at once again.
        now += 61_000
        updater.onSummary(oneMoreWorking, savedAt = 4)
        assertEquals(3, tiles)
    }

    /** The tile shows when the summary was saved: a new save redraws it even when nothing else changed. */
    @Test fun aNewSaveRedrawsOnlyTheTile() {
        updater.onSummary(base, savedAt = 1)
        now += 61_000
        updater.onSummary(base, savedAt = 2)
        assertEquals(2, tiles)
        assertEquals(1, complications)
        // The app's start passes the stored summary and time again: nothing to redraw.
        now += 61_000
        updater.onSummary(base, savedAt = 2)
        assertEquals(2, tiles)
    }

    @Test fun thePushDecision() {
        val g = GlanceModel.of(base)
        assertEquals(ComplicationPush.NOW, ComplicationPush.of(null, g))
        assertEquals(ComplicationPush.NONE, ComplicationPush.of(g, GlanceModel.of(base)))
        assertEquals(ComplicationPush.NOW, ComplicationPush.of(g, GlanceModel.of(oneLessAttention)))
        assertEquals(ComplicationPush.NOW, ComplicationPush.of(g, GlanceModel.EMPTY))
        assertEquals(ComplicationPush.LIMITED, ComplicationPush.of(g, GlanceModel.of(oneMoreWorking)))
        // A different first clone that needs the operator, with the same count.
        assertEquals(ComplicationPush.NOW, ComplicationPush.of(g, GlanceModel.of(base.copy(attention = base.attention.reversed()))))
        // The first clone's new title is in the long text, but nobody new needs the operator.
        val leadRetitled = GlanceModel.of(base.withTitle("pega-we-150", "Renamed"))
        assertEquals(ComplicationPush.LIMITED, ComplicationPush.of(g, leadRetitled))
        // A title the complication does not show: the tile redraws, the complication does not.
        val retitled = GlanceModel.of(base.withTitle("pega-we-131", "Renamed"))
        assertEquals(ComplicationPush.NONE, ComplicationPush.of(g, retitled))
        // The tile's count leaves out an attention id the clone list lacks, and so does the complication.
        assertEquals(ComplicationPush.NONE, ComplicationPush.of(g, GlanceModel.of(base.copy(attention = base.attention + "gone"))))
    }
}
