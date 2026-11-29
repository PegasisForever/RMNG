package dev.rmng.watch.phone

import android.content.pm.ServiceInfo
import dev.rmng.watch.phone.ui.slots
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.FleetCounts
import dev.rmng.watch.shared.SessionStatus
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

class FleetTest {
    private val summary = runBlocking {
        val text = requireNotNull(javaClass.getResource("/fixtures/watch_events.sse")).readText()
        text.lines().asFlow().sseEvents().asWatchEvents().toList()
    }.filterIsInstance<WatchEvent.Summary>().first().summary

    @Test
    fun theRingGroupsClonesAttentionFirstAndCountsEachOnce() {
        val fleet = FleetSnapshot.of(summary, savedAt = 5)
        val kinds = fleet.clones.map { it.kind }
        assertEquals(kinds.sortedBy { it.ordinal }, kinds)
        assertEquals(listOf("pega-we-150", "pega-we-131"), fleet.attention)
        // pega-we-131 is offline and in attention: it is an attention segment, not an offline one.
        assertEquals(RingKind.ATTENTION, fleet.clones.first { it.id == "pega-we-131" }.kind)
        val c = fleet.counts
        assertEquals(fleet.clones.size, c.attention + c.working + c.idle + c.offline)
        assertEquals(5L, fleet.savedAt)
    }

    @Test
    fun noReadingIsItsOwnSegmentButCountsAsIdle() {
        val s = dev.rmng.watch.shared.WatchSummary(clones = listOf(CloneRow("a", state = CloneState.UNKNOWN), CloneRow("b", state = CloneState.IDLE)))
        val fleet = FleetSnapshot.of(s)
        assertEquals(listOf(RingKind.IDLE, RingKind.UNKNOWN), fleet.clones.map { it.kind })
        assertEquals(FleetCounts(0, 0, 2, 0), fleet.counts)
    }

    @Test
    fun slotsLeaveEqualGapsAndOneCloneIsAFullRing() {
        assertEquals(emptyList<Pair<Float, Float>>(), slots(0))
        assertEquals(listOf(0f to 360f), slots(1))
        val four = slots(4)
        assertEquals(1f, four[0].first, 0.001f)
        assertEquals(88f, four[0].second, 0.001f)
        assertEquals(91f, four[1].first, 0.001f)
        // Many clones: the gap shrinks with the step, so a segment never vanishes.
        val many = slots(400)
        assertTrue(many.all { it.second > 0f })
    }

    @Test
    fun backfillSkipsShowingAndDismissedClonesAndCaps() {
        val attention = (1..10).map { CloneRow("c$it") }
        val plan = Backfill.plan(attention, showing = setOf("c1"), dismissed = setOf("c2", "c9"))
        assertEquals(listOf("c3", "c4", "c5", "c6", "c7", "c8"), plan.map { it.id })
        assertEquals(emptyList<CloneRow>(), Backfill.plan(emptyList(), emptySet(), emptySet()))
    }

    @Test
    fun theStoppedSessionGivesTheAvatarAndShellsNever() {
        fun s(id: String, status: SessionStatus, since: Long?, agent: Agent = Agent.CLAUDE) =
            AgentSession(id = id, agent = agent, status = status, since = since)
        val picked = AgentPick.pick(
            listOf(
                s("busy", SessionStatus.BUSY, 900, Agent.CODEX),
                s("shell", SessionStatus.SHELL, 999, Agent.UNKNOWN),
                s("old", SessionStatus.IDLE, 100),
                s("asking", SessionStatus.WAITING, 500, Agent.CODEX),
            ),
        )
        assertEquals("asking", picked?.id)
        assertEquals("busy", AgentPick.pick(listOf(s("u", SessionStatus.UNKNOWN, 1), s("busy", SessionStatus.BUSY, 0)))?.id)
        assertNull(AgentPick.pick(listOf(s("shell", SessionStatus.SHELL, 1))))
    }

    @Test
    fun theFeedKeepsTheNewestEdgePerCloneNewestFirst() {
        val a1 = FeedItem("a", "A", null, at = 100)
        val b = FeedItem("b", "B", "hi", at = 200)
        val a2 = FeedItem("a", "A", "again", at = 300)
        val feed = FeedItem.add(FeedItem.add(FeedItem.add(emptyList(), a1), b), a2)
        assertEquals(listOf(a2, b), feed)
        val capped = (1..20).fold(emptyList<FeedItem>()) { acc, i -> FeedItem.add(acc, FeedItem("c$i", "C", null, at = i.toLong())) }
        assertEquals(FeedItem.MAX, capped.size)
        assertEquals("c20", capped.first().clone)
        assertEquals(feed, FeedStore.decode(FeedStore.encode(feed)))
        assertEquals(emptyList<FeedItem>(), FeedStore.decode("not json"))
    }

    @Test
    fun aFeedItemFromAnEvent() {
        val item = FeedItem.of(AttentionEvent("pega-we-131", " ", offline = true, at = 0, lastSaid = "  "), Agent.UNKNOWN, now = 42)
        assertEquals(FeedItem("pega-we-131", "pega-we-131", null, at = 42, agent = null, offline = true), item)
        assertEquals("pega-we-131@42", item.key)
    }

    @Test
    fun aConnectedWatchMakesTheServiceAConnectedDevice() {
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, FgsPolicy.type(watchConnected = true))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, FgsPolicy.type(watchConnected = false))
        assertEquals("connectedDevice", FgsPolicy.name(FgsPolicy.type(true)))
    }

    @Test
    fun aRefusedStartForegroundStopsPausesOrKeepsTheService() {
        val device = FgsPolicy.type(watchConnected = true)
        val sync = FgsPolicy.type(watchConnected = false)
        // The first start: the service never reached the foreground.
        assertEquals(FgsPolicy.Refusal.STOP, FgsPolicy.onRefused(foreground = false, current = 0, wanted = sync))
        assertEquals(FgsPolicy.Refusal.STOP, FgsPolicy.onRefused(foreground = false, current = 0, wanted = device))
        // The watch left and the dataSync budget is used up.
        assertEquals(FgsPolicy.Refusal.PAUSE, FgsPolicy.onRefused(foreground = true, current = device, wanted = sync))
        // A refused switch to connectedDevice, or a refused repeat of the type it has.
        assertEquals(FgsPolicy.Refusal.KEEP, FgsPolicy.onRefused(foreground = true, current = sync, wanted = device))
        assertEquals(FgsPolicy.Refusal.KEEP, FgsPolicy.onRefused(foreground = true, current = sync, wanted = sync))
        assertEquals(FgsPolicy.Refusal.KEEP, FgsPolicy.onRefused(foreground = true, current = device, wanted = device))
    }

    /** A notification decided before a network wait goes up only if its clone did not leave the list meanwhile. */
    @Test
    fun aCloneThatLeftTheAttentionListDuringTheWaitIsNotPosted() {
        assertEquals(false, AttentionGate.stillWanted("b", before = listOf("a", "b", "c"), now = listOf("a", "c")))
        assertTrue(AttentionGate.stillWanted("b", before = listOf("a", "b"), now = listOf("b")))
        // Not in the list before: the summary of its event was dropped, so the event decides.
        assertTrue(AttentionGate.stillWanted("b", before = listOf("a"), now = listOf("a")))
        // No summary yet on this connection, before or after the wait.
        assertTrue(AttentionGate.stillWanted("b", before = null, now = listOf("a")))
        assertTrue(AttentionGate.stillWanted("b", before = listOf("b"), now = null))
    }

    @Test
    fun watchPresenceReadsOnlyAFoundNonEmptyList() {
        assertTrue(WatchPresence.isConnected(Nodes.Found(listOf(NodeRow("w", "1", true)))))
        assertEquals(false, WatchPresence.isConnected(Nodes.Found(emptyList())))
        assertEquals(false, WatchPresence.isConnected(Nodes.Failed("x")))
        assertEquals(false, WatchPresence.isConnected(Nodes.Loading))
    }

    @Test
    fun shortTimes() {
        val now = 10_000_000L
        assertEquals("now", AttentionText.ago(now - 10_000, now))
        assertEquals("1 min", AttentionText.ago(now - 50_000, now))
        assertEquals("14 min", AttentionText.ago(now - 14 * 60_000, now))
        assertEquals("3 h", AttentionText.ago(now - 3 * 3_600_000 - 5, now))
        assertEquals("2 d", AttentionText.ago(now - 2 * 86_400_000L, now + 1))
        assertEquals("now", AttentionText.ago(now + 5_000, now))
        assertEquals("12 s", AttentionText.uptime(now - 12_000, now))
        assertEquals("4 min", AttentionText.uptime(now - 4 * 60_000 - 59_000, now))
        assertEquals("2 h 13 min", AttentionText.uptime(now - (2 * 3_600_000 + 13 * 60_000), now))
    }
}
