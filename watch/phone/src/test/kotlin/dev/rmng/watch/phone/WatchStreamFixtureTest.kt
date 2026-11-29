package dev.rmng.watch.phone

import dev.rmng.watch.shared.WatchEvent
import dev.rmng.watch.shared.asWatchEvents
import dev.rmng.watch.shared.sseEvents
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's handling of a recorded `/api/watch/events` stream (a copy of the :shared fixture). */
class WatchStreamFixtureTest {
    private val events = runBlocking {
        val text = requireNotNull(javaClass.getResource("/fixtures/watch_events.sse")).readText()
        text.lines().asFlow().sseEvents().asWatchEvents().toList()
    }

    @Test
    fun theSummaryIsPushedUrgentlyOnceAndTheAttentionEventReadsWell() {
        val summary = events.filterIsInstance<WatchEvent.Summary>().first()
        val pusher = SummaryPusher()
        val push = requireNotNull(pusher.decide(summary.summary, summary.json))
        assertTrue(push.urgent)
        assertEquals(listOf("pega-we-150", "pega-we-131"), push.glance.attention)
        pusher.pushed(push)
        assertNull(pusher.decide(summary.summary, summary.json))

        val attention = events.filterIsInstance<WatchEvent.Attention>().single().event
        assertEquals("Add retry to the invoice webhook stopped working", AttentionText.title(attention))
        assertEquals("Done. Tests pass.\nShall I open the PR?", AttentionText.body(attention))
        assertEquals("clone-pega-we-150", AttentionText.dismissalId(attention.id))
    }

    @Test
    fun pingsCarryNothing() {
        assertTrue(events.count { it == WatchEvent.Ping } >= 1)
    }
}
