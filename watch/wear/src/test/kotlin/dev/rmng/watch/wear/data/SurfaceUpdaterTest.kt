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

    /** [base] with the idle clone pega-we-120 working: only the complication's arc changes. */
    private val oneMoreWorking = base.withState("pega-we-120", CloneState.WORKING)

    /** [base] with pega-we-131 no longer needing the operator: the attention count changes. */
    private val oneLessAttention = base.copy(attention = base.attention - "pega-we-131")

    private fun WatchSummary.withState(id: String, state: CloneState) =
        copy(clones = clones.map { if (it.id == id) it.copy(state = state) else it })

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
     * An attention change goes out at once, even inside the minute after the last push: the
     * deferred push waits on a clock that stops while the watch sleeps.
     */
    @Test fun anAttentionChangePushesTheComplicationAtOnce() {
        updater.onSummary(base)
        now += 5_000
        updater.onSummary(oneLessAttention)
        assertEquals(2, complications)
        assertEquals(emptyList<Pair<Long, () -> Unit>>(), scheduled)
        updater.onSummary(null)
        assertEquals(3, complications)
    }

    @Test fun arcChangesInsideTheMinuteMakeOneDeferredPush() {
        updater.onSummary(base)
        now += 5_000
        updater.onSummary(oneMoreWorking)
        now += 5_000
        updater.onSummary(base)
        assertEquals(3, tiles)
        assertEquals(1, complications)
        assertEquals(1, scheduled.size)
        assertEquals(1_060_000L, scheduled.single().first)
        runScheduledUntil(1_060_000L)
        assertEquals(2, complications)
        // The window starts again from the deferred push.
        now += 1_000
        updater.onSummary(oneMoreWorking)
        assertEquals(2, complications)
        assertEquals(1_120_000L, scheduled.single().first)
    }

    @Test fun thePushDecision() {
        val g = GlanceModel.of(base)
        assertEquals(ComplicationPush.NOW, ComplicationPush.of(null, g))
        assertEquals(ComplicationPush.NONE, ComplicationPush.of(g, GlanceModel.of(base)))
        assertEquals(ComplicationPush.NOW, ComplicationPush.of(g, GlanceModel.of(oneLessAttention)))
        assertEquals(ComplicationPush.NOW, ComplicationPush.of(g, GlanceModel.EMPTY))
        assertEquals(ComplicationPush.LIMITED, ComplicationPush.of(g, GlanceModel.of(oneMoreWorking)))
        // A title the complication does not show: the tile redraws, the complication does not.
        val retitled = GlanceModel.of(base.copy(clones = base.clones.map { if (it.id == "pega-we-150") it.copy(title = "Renamed") else it }))
        assertEquals(ComplicationPush.NONE, ComplicationPush.of(g, retitled))
    }
}
