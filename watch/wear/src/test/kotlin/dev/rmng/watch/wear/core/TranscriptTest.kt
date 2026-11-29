package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.SessionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptTest {
    private val events = Fixtures.sessionEvents()
    private val snapshot = (events.first() as SessionEvent.Snapshot).detail

    @Test fun linesFromTheFixtureSnapshot() {
        val lines = Transcript.lines(snapshot.records)
        // 9 records: the result attaches to the Bash tool row, so 8 rows.
        assertEquals(8, lines.size)
        assertEquals(Line.Note::class, lines[0]::class)
        assertEquals("Title: Fix login redirect", (lines[0] as Line.Note).text)
        val prompt = lines[1] as Line.Prompt
        assertTrue(prompt.operator)
        val bash = lines[3] as Line.Tool
        assertEquals("Bash", bash.name)
        assertEquals("crates/control-server/src/web.rs:412: let redirect = … (+1834 bytes)", bash.result)
        val task = lines[4] as Line.Tool
        assertNull(task.result)
        val sub = lines[5] as Line.Said
        assertTrue(sub.sidechain)
        assertEquals("read:api", sub.agent)
        assertEquals("Conversation compacted", (lines[6] as Line.Note).text)
        assertFalse((lines[7] as Line.Said).sidechain)
    }

    @Test fun aResultAttachesOnlyWithinTheSameAgent() {
        val recs = listOf(
            Rec(RecKind.TOOL, 1, "main tool", tool = "Bash"),
            Rec(RecKind.TOOL, 2, "sub tool", tool = "Read", sc = true, a = "read:api"),
            Rec(RecKind.RESULT, 3, "main result"),
            Rec(RecKind.RESULT, 4, "sub result", sc = true, a = "read:api"),
            Rec(RecKind.RESULT, 5, "orphan result"),
        )
        val lines = Transcript.lines(recs)
        assertEquals(2, lines.size)
        assertEquals("main result", (lines[0] as Line.Tool).result)
        assertEquals("sub result", (lines[1] as Line.Tool).result)
    }

    @Test fun keysAreUniqueAndSurviveTrimmingTheFront() {
        val recs = List(5) { Rec(RecKind.ASSISTANT, 100, "same text") } + Rec(RecKind.USER, 101, "go on")
        val keys = Transcript.lines(recs).map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        // Trimming a different record off the front leaves the later keys alone.
        val more = listOf(Rec(RecKind.TITLE, 50, "t")) + recs
        assertEquals(keys, Transcript.lines(more).drop(1).map { it.key })
    }

    @Test fun unknownKindsAreSkipped() {
        assertTrue(Transcript.lines(listOf(Rec(RecKind.UNKNOWN, 1, "x"))).isEmpty())
    }
}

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
}
