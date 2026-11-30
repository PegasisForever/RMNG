package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStateTest {
    private val events = Fixtures.sessionEvents()

    @Test fun theFixtureStreamFoldsIntoTheScreenState() {
        assertEquals(6, events.size)
        var ui = SessionUi()
        assertEquals(Link.CONNECTING, ui.link)
        for (e in events) ui = ui.onEvent(e)
        assertEquals(Link.ENDED, ui.link)
        assertTrue(ui.view.gone)
        // 9 backfilled records plus 2 live ones.
        assertEquals(11, ui.view.records.size)
        assertEquals("Fixed. The login redirect now lands on the board.", ui.view.lastAssistant()?.x)
        assertEquals("idle", ui.view.session?.status?.name?.lowercase())
        // The new Bash tool row has no result.
        assertNull((ui.lines.last { it is Line.Tool } as Line.Tool).result)
    }

    @Test fun autoReadSpeaksOnlyNewMainAssistantText() {
        val spoken = events.mapNotNull { SessionUi.autoReadText(it) }
        // The snapshot is backfill and the tool record is not assistant text.
        assertEquals(listOf("Fixed. The login redirect now lands on the board."), spoken)
        val sub = SessionEvent.Record(Rec(RecKind.ASSISTANT, 1, "from a subagent", sc = true))
        assertNull(SessionUi.autoReadText(sub))
        assertNull(SessionUi.autoReadText(SessionEvent.Record(Rec(RecKind.ASSISTANT, 1, "  "))))
    }

    @Test fun failures() {
        val retry = SessionUi().onFailure(502, "HTTP 502")
        assertEquals(Link.RETRYING, retry.link)
        assertEquals("HTTP 502", retry.error)
        val gone = SessionUi().onFailure(404, "HTTP 404")
        assertEquals(Link.ENDED, gone.link)
        assertEquals("Session not found", gone.error)
        // The next event brings the stream back.
        val back = retry.onEvent(events.first())
        assertEquals(Link.LIVE, back.link)
        assertNull(back.error)
    }

    @Test fun toggleExpandsAndCollapses() {
        val ui = SessionUi().toggle("k1")
        assertEquals(setOf("k1"), ui.expanded)
        assertEquals(emptySet<String>(), ui.toggle("k1").expanded)
    }

    @Test fun chatUi() {
        val snap = RmngJson.decodeFromString(ChatSnapshot.serializer(), Fixtures.text("chat_snapshot.json"))
        val ui = ChatUi().onFailure("HTTP 502").onSnapshot(snap)
        assertEquals(Link.LIVE, ui.link)
        assertNull(ui.error)
        assertEquals(4, ui.chat?.messages?.size)
        assertEquals(Link.RETRYING, ui.onFailure("gone").link)
        assertEquals(snap, ui.onFailure("gone").chat)
    }

    private val busy = AgentSession("s", status = SessionStatus.BUSY)
    private val start = SessionEvent.Snapshot(
        SessionDetail(busy, listOf(Rec(RecKind.USER, 1, "run the tests", op = true), Rec(RecKind.TOOL, 2, "cargo test", tool = "Bash"))),
    )

    private fun said(t: Long) = SessionEvent.Record(Rec(RecKind.ASSISTANT, t, "step $t"))

    @Test fun aCopyKeepsTheTranscript() {
        val ui = SessionUi().onEvent(start).onEvent(said(3))
        val lines = ui.lines
        assertSame(lines, ui.copy(notice = "x").lines)
        assertSame(lines, ui.toggle("k").lines)
        assertSame(lines, ui.send("hi", now = false).first.lines)
        // Rows add nothing to an empty outbox.
        assertSame(lines, ui.copy(notice = "x").rows)
    }

    @Test fun theMemoNeverChangesEquality() {
        val a = SessionUi().onEvent(start).onEvent(said(3))
        val b = SessionUi().onEvent(start).onEvent(said(3))
        assertNotSame(a.memo, b.memo)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertTrue(a != b.copy(notice = "x"))
    }

    @Test fun aPingOnALiveStreamReturnsTheSameState() {
        val live = SessionUi().onEvent(start)
        assertSame(live, live.onEvent(SessionEvent.Ping))
        // A ping still brings a stream that failed, or has not opened yet, back to live.
        val back = live.onFailure(502, "HTTP 502").onEvent(SessionEvent.Ping)
        assertEquals(Link.LIVE, back.link)
        assertNull(back.error)
        assertEquals(Link.LIVE, SessionUi().onEvent(SessionEvent.Ping).link)
    }

    @Test fun theTranscriptBuildsOncePerRecord() {
        var ui = SessionUi().onEvent(start)
        val before = ui.memo.builds
        for (t in 3L..7L) {
            ui = ui.onEvent(said(t))
            // What the screen and auto read look at after each record.
            ui.rows
            ui.copy(notice = "n").lines
            ui.freshSaid(ui.lines.last().key)
        }
        assertEquals(before + 5, ui.memo.builds)
        assertEquals(Transcript.lines(ui.view.records, busy = true), ui.lines)
        // A ping and a session update that keeps the busy flag build nothing.
        ui = ui.onEvent(SessionEvent.Ping).onEvent(SessionEvent.Session(busy.copy(title = "Tests")))
        assertEquals(before + 5, ui.memo.builds)
    }

    @Test fun aBusyChangeRebuildsTheTranscript() {
        val running = SessionUi().onEvent(start)
        assertEquals(ToolState.RUNNING, (running.lines.last() as Line.Tool).state)
        val before = running.memo.builds
        val idle = running.onEvent(SessionEvent.Session(busy.copy(status = SessionStatus.IDLE)))
        assertEquals(ToolState.STOPPED, (idle.lines.last() as Line.Tool).state)
        assertEquals(before + 1, idle.memo.builds)
        // An older state still reads its own transcript from the shared memo.
        assertEquals(ToolState.RUNNING, (running.lines.last() as Line.Tool).state)
    }

    /** Opened from the list: the card's title and state show at once, and the stream is still to connect. */
    @Test fun aSeedShowsTheSessionBeforeTheStream() {
        val ui = SessionUi.seeded(busy.copy(title = "Run the tests"))
        assertEquals("Run the tests", ui.view.session?.title)
        assertEquals(Link.CONNECTING, ui.link)
        assertTrue(ui.lines.isEmpty())
        assertEquals(SessionUi(), SessionUi.seeded(null))
    }

    /** A transcript loaded ahead of a switch: its rows show, and only the stream makes the link live. */
    @Test fun aPrefetchFillsAnEmptyScreenAndLeavesTheLinkAlone() {
        val seeded = SessionUi.seeded(busy)
        val ahead = seeded.prefetched(start.detail)
        assertEquals(Link.CONNECTING, ahead.link)
        assertEquals(2, ahead.lines.size)
        assertTrue(ahead.fresh.isEmpty())
        // The stream's own snapshot then replaces the records and makes the link live.
        val live = ahead.onEvent(start)
        assertEquals(Link.LIVE, live.link)
        assertEquals(2, live.lines.size)
    }

    @Test fun aPrefetchNeverReplacesRecordsTheScreenHas() {
        val live = SessionUi().onEvent(start).onEvent(said(3))
        assertSame(live, live.prefetched(SessionDetail(busy, emptyList())))
    }

    /** The reducer runs on Dispatchers.Default while composition reads on the main thread. */
    @Test fun parallelReadersEachGetTheirOwnTranscript() {
        val memo = TranscriptMemo()
        val short = (1L..20L).map { Rec(RecKind.ASSISTANT, it, "line $it") }
        val long = short + Rec(RecKind.TOOL, 21, "ls", tool = "Bash")
        val want = mapOf(short to Transcript.lines(short), long to Transcript.lines(long, busy = true))
        val pool = Executors.newFixedThreadPool(4)
        try {
            val runs = (0 until 4).map { worker ->
                Callable {
                    repeat(2_000) { i ->
                        val records = if ((i + worker) % 2 == 0) short else long
                        assertEquals(want[records], memo.get(records, busy = records === long))
                    }
                }
            }
            pool.invokeAll(runs, 30, TimeUnit.SECONDS).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
