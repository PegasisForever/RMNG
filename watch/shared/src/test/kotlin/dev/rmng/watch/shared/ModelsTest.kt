package dev.rmng.watch.shared

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    private val summary = RmngJson.decodeFromString(WatchSummary.serializer(), Fixtures.text("watch_summary.json"))

    @Test
    fun watchSummaryParses() {
        assertEquals(1, summary.v)
        assertEquals("pega-we-142", summary.selected)
        assertEquals(listOf("pega-we-150", "pega-we-131"), summary.attention)
        assertEquals(7, summary.clones.size)

        val c = summary.clone("pega-we-142")!!
        assertEquals(CloneState.WORKING, c.state)
        assertEquals("WE-142", c.ticket)
        assertTrue(c.host.busy)
        assertEquals("⚙ bash: rmng desktop c1 screenshot", c.host.activity)
        assertEquals(SessionCounts(busy = 2), c.sessions)

        val sub = summary.clone("pega-we-142b")!!
        assertEquals("pega-we-142", sub.parent)
        assertTrue(sub.muted)

        val offline = summary.clone("pega-we-131")!!
        assertEquals(CloneState.OFFLINE, offline.state)
        assertTrue(offline.headless)
        assertNull(offline.sessions)
        assertNull(offline.ticket)

        assertEquals(CloneState.UNKNOWN, summary.clone("haoran-dev-1642")!!.state)
    }

    @Test
    fun unknownEnumValueFallsBackToDefault() {
        assertEquals(CloneState.UNKNOWN, summary.clone("pega-we-121")!!.state)
    }

    @Test
    fun countsAndAttentionOrder() {
        assertEquals(FleetCounts(attention = 2, working = 2, idle = 4, offline = 1), summary.counts())
        assertEquals(listOf("pega-we-150", "pega-we-131"), summary.attentionClones().map { it.id })
    }

    @Test
    fun accountsAndOps() {
        val alice = summary.accounts[0]
        assertEquals(Provider.CLAUDE, alice.provider)
        assertEquals("alice", alice.label)
        assertEquals(38.0, alice.d7!!, 0.0)
        assertEquals(13.0, alice.fable!!, 0.0)
        assertNull(alice.h5)
        assertEquals(2, alice.resets)
        assertFalse(summary.accounts[1].assignable)
        assertEquals(Provider.CODEX, summary.accounts[2].provider)
        assertNull(summary.accounts[2].fable)

        val op = summary.ops.single()
        assertEquals("clone", op.kind)
        assertEquals(40.0, op.pct, 0.0)
        assertEquals("running", op.status)
    }

    @Test
    fun summaryRoundTrips() {
        val json = RmngJson.encodeToString(WatchSummary.serializer(), summary)
        assertEquals(summary, RmngJson.decodeFromString(WatchSummary.serializer(), json))
    }

    @Test
    fun sessionsParse() {
        val list = RmngJson.decodeFromString(SessionsResponse.serializer(), Fixtures.text("sessions.json")).sessions
        assertEquals(5, list.size)

        val busy = list[0]
        assertEquals(Agent.CLAUDE, busy.agent)
        assertEquals(SessionStatus.BUSY, busy.status)
        assertEquals(SendVia.TMUX, busy.send)
        assertTrue(busy.keys)
        assertEquals("Bash", busy.tool!!.name)
        assertEquals(12L, busy.tool.runningForSeconds)
        assertEquals(1795931696480L, busy.startedAt)
        assertEquals("Fix login redirect", busy.displayTitle)

        val waiting = list[1]
        assertEquals(Agent.CODEX, waiting.agent)
        assertEquals(SessionStatus.WAITING, waiting.status)
        assertEquals("permission prompt", waiting.waitingFor)
        assertEquals("bun install", waiting.pending!!.input)

        assertEquals(SendVia.SOCKET, list[2].send)
        assertEquals("vscode", list[2].displayTitle)
        assertFalse(list[2].keys)

        val readOnly = list[3]
        assertEquals(Agent.CURSOR, readOnly.agent)
        assertFalse(readOnly.canSend)
        assertEquals("c0ffee00", readOnly.displayTitle)

        val future = list[4]
        assertEquals(Agent.UNKNOWN, future.agent)
        assertEquals(SessionStatus.UNKNOWN, future.status)
        assertNull(future.send)
    }

    @Test
    fun sessionDetailParses() {
        val d = RmngJson.decodeFromString(SessionDetail.serializer(), Fixtures.text("session_detail.json"))
        assertEquals("49a5c1f2-8d1e-4c62-9a0b-6c1f0e2d7b31", d.session.id)
        assertEquals(
            listOf(RecKind.TITLE, RecKind.USER, RecKind.ASSISTANT, RecKind.TOOL, RecKind.RESULT, RecKind.TOOL, RecKind.ASSISTANT, RecKind.COMPACT, RecKind.ASSISTANT),
            d.records.map { it.k },
        )
        assertTrue(d.records[1].op)
        assertFalse(d.records[2].op)
        assertEquals("Bash", d.records[3].tool)
        assertTrue(d.records[4].x.endsWith("(+1834 bytes)"))
        assertTrue(d.records[6].sc)
        assertEquals("read:api", d.records[6].a)
        assertEquals(1795931750L, d.records[8].t)
    }

    @Test
    fun chatSnapshotParses() {
        val c = RmngJson.decodeFromString(ChatSnapshot.serializer(), Fixtures.text("chat_snapshot.json"))
        assertTrue(c.busy)
        assertEquals("⚙ bash: rmng desktop c1 screenshot", c.activity)
        assertEquals(4, c.messages.size)
        assertEquals(ChatRole.USER, c.messages[0].role)
        assertEquals(ChatRole.ASSISTANT, c.messages[1].role)
        assertEquals(1795931819117L, c.messages[1].ts)
        assertEquals("pending-1", c.messages[3].id)
        assertEquals(1795935600000L, c.scheduled.single().at)

        val empty = RmngJson.decodeFromString(ChatSnapshot.serializer(), """{"busy":false,"messages":[],"scheduled":[]}""")
        assertNull(empty.activity)
        assertTrue(empty.messages.isEmpty())
    }

    @Test
    fun accountUsageParsesAndProjects() {
        val all = RmngJson.decodeFromString(ListSerializer(ClaudeUsage.serializer()), Fixtures.text("claude_accounts.json"))
        assertEquals(11, all.size)
        assertEquals(10, all.count { it.provider == Provider.CLAUDE })

        val alice = all[0]
        assertEquals(38.0, alice.sevenDay!!.pct, 0.0)
        assertEquals("2026-12-05T15:00:00.057869+00:00", alice.sevenDay.resetsAt)
        assertEquals(13.0, alice.fable!!.pct, 0.0)
        assertNull(alice.fiveHour)
        assertEquals(2, alice.resetCredits)
        assertTrue(alice.resetDetail!!.lines().size == 2)

        val row = alice.toAccountRow()
        assertEquals(
            AccountRow(alice.id, Provider.CLAUDE, "alice", true, 38.0, "2026-12-05T15:00:00.057869+00:00", null, 13.0, 2),
            row,
        )

        val dead = all.single { !it.assignable }
        assertTrue(dead.stale)
        assertTrue(dead.error!!.isNotEmpty())

        val codex = all.single { it.provider == Provider.CODEX }
        assertNull(codex.fable)
        assertNull(codex.resetDetail)
        assertEquals("mallory", codex.toAccountRow().label)
        assertEquals(89.0, codex.toAccountRow().d7!!, 0.0)
    }

    @Test
    fun watchEventsFromFixture() = runBlocking {
        val evs = Fixtures.sseLines("watch_events.sse").asFlow().sseEvents().asWatchEvents().toList()
        assertEquals(4, evs.size)
        val s = evs[0] as WatchEvent.Summary
        assertEquals(summary, s.summary)
        assertEquals(summary, RmngJson.decodeFromString(WatchSummary.serializer(), s.json))
        assertEquals(WatchEvent.Ping, evs[1])
        val a = (evs[2] as WatchEvent.Attention).event
        assertEquals("pega-we-150", a.id)
        assertFalse(a.offline)
        assertEquals(1795931901541L, a.at)
        assertEquals("Done. Tests pass.\nShall I open the PR?", a.lastSaid)
    }

    @Test
    fun sessionEventsBuildAView() = runBlocking {
        val evs = Fixtures.sseLines("session_events.sse").asFlow().sseEvents().asSessionEvents().toList()
        assertTrue(evs[0] is SessionEvent.Snapshot)
        assertEquals(SessionEvent.Gone, evs.last())

        val view = evs.fold(SessionView.EMPTY) { v, e -> v.apply(e) }
        assertEquals(11, view.records.size)
        assertEquals(SessionStatus.IDLE, view.session!!.status)
        assertTrue(view.gone)
        assertEquals("Fixed. The login redirect now lands on the board.", view.lastAssistant()!!.x)

        val capped = evs.fold(SessionView(null, emptyList(), maxRecords = 3)) { v, e -> v.apply(e) }
        assertEquals(3, capped.records.size)
        assertEquals(RecKind.ASSISTANT, capped.records.last().k)
    }

    @Test
    fun chatEventsFromFixture() = runBlocking {
        val snaps = Fixtures.sseLines("chat_events.sse").asFlow().sseEvents().asChatSnapshots().toList()
        assertFalse(snaps.single().busy)
    }

    /** The server's `brief` event, as watch.rs writes it. */
    @Test
    fun aBriefEventReadsItsSummary() {
        val event = SseEvent("brief", "{\"id\":\"pega-we-150\",\"at\":3,\"brief\":\"Tests pass.\"}").toWatchEvent()
        assertEquals(WatchEvent.Brief(AttentionBrief("pega-we-150", 3, "Tests pass.")), event)
    }

    @Test
    fun unknownEventsAreSkipped() {
        assertNull(SseEvent("lxcStats", "{}").toWatchEvent())
        assertNull(SseEvent("version", "{}").toSessionEvent())
        assertNull(SseEvent("ping", "{}").toChatSnapshot())
    }
}
