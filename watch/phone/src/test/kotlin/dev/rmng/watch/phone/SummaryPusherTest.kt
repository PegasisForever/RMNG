package dev.rmng.watch.phone

import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.HostAgentState
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.WatchSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryPusherTest {
    private fun summary(attention: List<String>, activity: String? = null) = WatchSummary(
        attention = attention,
        clones = listOf(
            CloneRow(id = "a", title = "Alpha", state = CloneState.IDLE, unread = "a" in attention),
            CloneRow(id = "b", title = "Beta", state = CloneState.WORKING, host = HostAgentState(busy = true, activity = activity)),
        ),
    )

    private fun json(s: WatchSummary) = RmngJson.encodeToString(WatchSummary.serializer(), s)

    @Test
    fun theFirstSummaryIsUrgent() {
        val p = SummaryPusher()
        val s = summary(listOf("a"))
        val push = p.decide(s, json(s))!!
        assertTrue(push.urgent)
        assertEquals(listOf("Alpha"), push.glance.titles)
    }

    @Test
    fun theSameJsonTwiceIsPushedOnce() {
        val p = SummaryPusher()
        val s = summary(listOf("a"))
        p.pushed(p.decide(s, json(s))!!)
        assertNull(p.decide(s, json(s)))
    }

    @Test
    fun aFailedPushIsTriedAgain() {
        val p = SummaryPusher()
        val s = summary(listOf("a"))
        p.decide(s, json(s))!!
        // No pushed() call: the push failed.
        assertTrue(p.decide(s, json(s))!!.urgent)
    }

    @Test
    fun anActivityLineIsNotUrgent() {
        val p = SummaryPusher()
        val first = summary(listOf("a"), activity = "⚙ Bash: cargo test")
        p.pushed(p.decide(first, json(first))!!)
        val next = summary(listOf("a"), activity = "⚙ Read: src/main.rs")
        val push = p.decide(next, json(next))!!
        assertFalse(push.urgent)
    }

    @Test
    fun anAttentionChangeIsUrgent() {
        val p = SummaryPusher()
        val first = summary(emptyList())
        p.pushed(p.decide(first, json(first))!!)
        val next = summary(listOf("a"))
        assertTrue(p.decide(next, json(next))!!.urgent)
    }

    @Test
    fun theGlanceCountsMatchTheTile() {
        val g = Glance.of(summary(listOf("a")))
        assertEquals(1, g.counts.attention)
        assertEquals(1, g.counts.working)
        assertEquals(1, g.counts.idle)
    }
}
