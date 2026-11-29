package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.ChatMessage
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.PendingTool
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolStateTest {
    @Test fun aToolWithoutResultRunsOnlyWhileItsThreadIsOpen() {
        val recs = listOf(
            Rec(RecKind.TOOL, 1, "cargo test", tool = "Bash"),
            Rec(RecKind.TOOL, 2, "cargo clippy", tool = "Bash"),
        )
        // Parallel calls of one turn both run.
        assertEquals(listOf(ToolState.RUNNING, ToolState.RUNNING), Transcript.lines(recs, busy = true).map { (it as Line.Tool).state })
        // Idle: nothing runs.
        assertEquals(listOf(ToolState.STOPPED, ToolState.STOPPED), Transcript.lines(recs, busy = false).map { (it as Line.Tool).state })
        // Text after a tool closes its thread.
        val closed = Transcript.lines(recs + Rec(RecKind.ASSISTANT, 3, "done"), busy = true)
        assertEquals(ToolState.STOPPED, (closed[1] as Line.Tool).state)
    }

    @Test fun aSubagentDoesNotCloseTheMainThread() {
        val recs = listOf(
            Rec(RecKind.TOOL, 1, "explore", tool = "Task"),
            Rec(RecKind.ASSISTANT, 2, "reading", sc = true, a = "read:api"),
        )
        assertEquals(ToolState.RUNNING, (Transcript.lines(recs, busy = true)[0] as Line.Tool).state)
    }

    @Test fun resultsMarkDoneOrFailed() {
        val ok = Transcript.lines(listOf(Rec(RecKind.TOOL, 1, "ls", tool = "Bash"), Rec(RecKind.RESULT, 2, "a b c")), busy = true)
        assertEquals(ToolState.DONE, (ok[0] as Line.Tool).state)
        val bad = Transcript.lines(listOf(Rec(RecKind.TOOL, 1, "x", tool = "Bash"), Rec(RecKind.RESULT, 2, "Exit code 101\nerror[E0425]")), busy = true)
        assertEquals(ToolState.FAILED, (bad[0] as Line.Tool).state)
    }

    @Test fun errorResults() {
        assertTrue(Transcript.isError("<tool_use_error>File does not exist.</tool_use_error>"))
        assertTrue(Transcript.isError("Exit code 1"))
        assertTrue(Transcript.isError("  Error: no such file"))
        assertFalse(Transcript.isError("Exit code 0"))
        assertFalse(Transcript.isError("test result: ok. 12 passed"))
        assertFalse(Transcript.isError("The file has been updated."))
    }
}

class OutboxTest {
    private fun prompt(key: String, text: String) = ThreadRow(key, text)
    private fun other(key: String) = ThreadRow(key, null)

    @Test fun aSendIsEchoedByTheFirstMatchingRowAfterIt() {
        var box = Outbox()
        val (b1, key) = box.add("continue", now = false, lastKey = "r2")
        box = b1
        // An older "continue" before the send is not its echo.
        val rows = listOf(prompt("r1", "continue"), other("r2"), other("r3"), prompt("r4", "continue"))
        box = box.reconcile(rows)
        assertEquals("r4", box[key]!!.echo)
        assertEquals(SendStage.SENT, box[key]!!.stage)
    }

    @Test fun theSocketPrefixAndSpacingDoNotMatter() {
        val (box, key) = Outbox().add("look  at\nthis", now = true, lastKey = null)
        val out = box.reconcile(listOf(prompt("e", "[From the operator, via RMNG] look at this")))
        assertEquals("e", out[key]!!.echo)
    }

    @Test fun aClippedEchoMatchesItsStart() {
        val long = "please read the whole ledger module and tell me where the workflow agents are dropped"
        val (box, key) = Outbox().add(long, now = false, lastKey = null)
        assertEquals("e", box.reconcile(listOf(prompt("e", long.take(40) + "…")))[key]!!.echo)
        // Too short a clip is not trusted.
        val (box2, key2) = Outbox().add(long, now = false, lastKey = null)
        assertNull(box2.reconcile(listOf(prompt("e", "please…")))[key2]!!.echo)
    }

    @Test fun twoEqualSendsTakeTwoEchoesInOrder() {
        var box = Outbox()
        val (b1, k1) = box.add("yes", false, "r0")
        val (b2, k2) = b1.add("yes", false, "r0")
        box = b2.reconcile(listOf(other("r0"), prompt("e1", "yes")))
        assertEquals("e1", box[k1]!!.echo)
        assertNull(box[k2]!!.echo)
        box = box.reconcile(listOf(other("r0"), prompt("e1", "yes"), prompt("e2", "yes")))
        assertEquals("e2", box[k2]!!.echo)
    }

    @Test fun layoutGivesTheEchoTheSendsKeyAndKeepsWaitingSendsLast() {
        val (b1, k1) = Outbox().add("one", false, null)
        val (b2, k2) = b1.add("two", false, null)
        val rows = listOf(other("a"), prompt("e1", "one"), other("b"))
        val box = b2.reconcile(rows)
        val laid = box.layout(rows, { it.key }, { r, s -> r.copy(key = s.key) }, { s -> ThreadRow(s.key, s.text) })
        assertEquals(listOf("a", k1, "b", k2), laid.map { it.key })
    }

    @Test fun failedSendsAreNotMatchedAndRetryClearsTheError() {
        val (b1, key) = Outbox().add("go", false, null)
        val failed = b1.failed(key, "HTTP 502")
        assertNull(failed.reconcile(listOf(prompt("e", "go")))[key]!!.echo)
        val again = failed.retrying(key)
        assertEquals(SendStage.SENDING, again[key]!!.stage)
        assertNull(again[key]!!.error)
        assertEquals("typed into tmux", again.sent(key, Outbox.label(SendVia.TMUX))[key]!!.label)
        assertEquals("via Claude socket", Outbox.label(SendVia.SOCKET))
    }

    @Test fun aTimedOutSendIsUnsureUntilItsEchoArrives() {
        val (b1, key) = Outbox().add("go", false, null)
        val unsure = b1.ended(key, SendFailure.of(java.io.InterruptedIOException("The phone did not answer in 25 s")))
        assertEquals(SendStage.UNSURE, unsure[key]!!.stage)
        assertEquals("The phone did not answer in 25 s", unsure[key]!!.error)
        // The text was typed after all: the echo makes it sent.
        val echoed = unsure.reconcile(listOf(prompt("e", "go")))[key]!!
        assertEquals(SendStage.SENT, echoed.stage)
        assertEquals("e", echoed.echo)
        assertNull(echoed.error)
    }

    @Test fun sendFailuresSayWhyFromTheServersFirstLine() {
        val dialog = SendFailure.of(
            dev.rmng.watch.shared.RmngHttpException(409, "the session has a dialog open (permission prompt), and text typed into its pane would answer it", "/message"),
        )
        assertFalse(dialog.unsure)
        assertTrue(dialog.reason, dialog.reason.startsWith("The session has a dialog open"))
        val none = SendFailure.of(dev.rmng.watch.shared.RmngHttpException(409, "this session takes no messages: it has no tmux pane and no messaging socket", "/message"))
        assertTrue(none.reason.startsWith("This session takes no messages"))
        // The phone's 504 and OkHttp's call timeout may have reached the server.
        assertTrue(SendFailure.of(dev.rmng.watch.shared.RmngHttpException(504, "relay: the server did not answer in time", "/message")).unsure)
        assertTrue(SendFailure.of(java.io.InterruptedIOException("timeout")).unsure)
        assertEquals("The server did not answer in time", SendFailure.of(dev.rmng.watch.shared.RmngHttpException(504, "relay: the server did not answer in time", "/m")).reason)
        // A connect that timed out never sent anything, and neither did a refusal.
        assertFalse(SendFailure.of(java.net.SocketTimeoutException("failed to connect to box/1.2.3.4 (port 443) after 10000ms")).unsure)
        assertFalse(SendFailure.of(dev.rmng.watch.shared.RmngHttpException(502, "", "/m")).unsure)
        assertEquals("HTTP 502", SendFailure.of(dev.rmng.watch.shared.RmngHttpException(502, "", "/m")).reason)
    }

    @Test fun keepsTheNewestSends() {
        var box = Outbox()
        repeat(Outbox.MAX_SENDS + 3) { box = box.add("m$it", false, null).first }
        assertEquals(Outbox.MAX_SENDS, box.sends.size)
        assertEquals("m${Outbox.MAX_SENDS + 2}", box.sends.last().text)
    }
}

class SessionUiThreadTest {
    private val session = AgentSession("s", status = SessionStatus.BUSY, send = SendVia.TMUX)
    private val snapshot = SessionEvent.Snapshot(SessionDetail(session, listOf(Rec(RecKind.USER, 1, "hi", op = true), Rec(RecKind.ASSISTANT, 2, "hello"))))

    @Test fun onlyLiveRecordsAreFresh() {
        var ui = SessionUi().onEvent(snapshot)
        assertTrue(ui.fresh.isEmpty())
        ui = ui.onEvent(SessionEvent.Record(Rec(RecKind.ASSISTANT, 3, "new words")))
        val key = ui.lines.last().key
        assertEquals(setOf(key), ui.fresh)
        assertEquals("new words", ui.freshSaid(key)?.text)
        // A reconnect snapshot with more records is backfill: nothing new is fresh.
        val again = ui.onEvent(SessionEvent.Snapshot(SessionDetail(session, ui.view.records + Rec(RecKind.ASSISTANT, 4, "missed while away"))))
        assertEquals(setOf(key), again.fresh)
    }

    @Test fun aSendShowsAtOnceAndBecomesItsEcho() {
        var ui = SessionUi().onEvent(snapshot)
        val (next, key) = ui.send("continue", now = false)
        ui = next
        assertEquals(key, ui.rows.last().key)
        assertEquals(SendStage.SENDING, (ui.rows.last() as Line.Prompt).send!!.stage)
        ui = ui.sent(key, SendVia.TMUX)
        // Records arrive, then the echo: the bubble keeps its key and its label, in the echo's place.
        ui = ui.onEvent(SessionEvent.Record(Rec(RecKind.ASSISTANT, 3, "still on the last turn")))
        assertEquals(key, ui.rows.last().key)
        ui = ui.onEvent(SessionEvent.Record(Rec(RecKind.USER, 4, "continue", op = true)))
        val rows = ui.rows
        assertEquals(1, rows.count { it.key == key })
        val echo = rows.last() as Line.Prompt
        assertEquals(key, echo.key)
        assertEquals("typed into tmux", echo.send!!.label)
        assertEquals(4, rows.size)
    }

    @Test fun chatRowsKeepTheirKeyWhenAPendingIdBecomesReal() {
        val snap = ChatSnapshot(messages = listOf(ChatMessage("1", ChatRole.ASSISTANT, "hello")))
        var ui = ChatUi().onSnapshot(snap)
        val (next, key) = ui.send("add a route")
        ui = next
        assertEquals(key, ui.rows.last().key)
        ui = ui.onSnapshot(snap.copy(messages = snap.messages + ChatMessage("pending-1", ChatRole.USER, "add a route")))
        assertEquals(listOf("m:1", key), ui.rows.map { it.key })
        ui = ui.onSnapshot(snap.copy(messages = snap.messages + ChatMessage("u-77", ChatRole.USER, "add a route")))
        assertEquals(listOf("m:1", key), ui.rows.map { it.key })
        // The reply that follows is fresh: it types out.
        ui = ui.onSnapshot(snap.copy(messages = snap.messages + ChatMessage("u-77", ChatRole.USER, "add a route") + ChatMessage("9", ChatRole.ASSISTANT, "done")))
        assertEquals(setOf("m:9"), ui.fresh)
    }
}

class AskTest {
    private val waiting = AgentSession("s", status = SessionStatus.WAITING)

    @Test fun everyOptionGetsANumberKey() {
        val four = Ask("Waiting · question", "Which?", listOf("a", "b", "c", "d"))
        assertEquals(listOf("1", "2", "3", "4"), dev.rmng.watch.wear.ui.numberKeys(four))
        assertEquals(listOf("1", "2"), dev.rmng.watch.wear.ui.numberKeys(four.copy(options = listOf("a"))))
        assertEquals(listOf("1", "2", "3"), dev.rmng.watch.wear.ui.numberKeys(null))
        assertEquals("question", four.kind)
    }

    @Test fun aQuestionWithItsOptions() {
        val input = """{"questions":[{"question":"Which store?","header":"Store","options":[{"label":"Cookie","description":"keep"},{"label":"Server \"store\"","description":"move"}],"multiSelect":false},{"question":"Second?","options":[{"label":"No"}]}]}"""
        val ask = Ask.of(waiting.copy(waitingFor = "input needed", pending = PendingTool("AskUserQuestion", input)))!!
        assertEquals("Waiting · question", ask.eyebrow)
        assertEquals("Which store?", ask.question)
        assertEquals(listOf("Cookie", "Server \"store\""), ask.options)
    }

    @Test fun aQuestionCutOffByTheHook() {
        val cut = """{"questions":[{"question":"Which session store should the redirect fix use?","header":"Store","options":[{"label":"Keep the cookie store","description":"The redirect reads the cookie as it does no"""
        val ask = Ask.of(waiting.copy(pending = PendingTool("AskUserQuestion", cut)))!!
        assertEquals("Which session store should the redirect fix use?", ask.question)
        assertEquals(listOf("Keep the cookie store"), ask.options)
    }

    @Test fun aPermissionPromptAndThePlainWait() {
        val perm = Ask.of(waiting.copy(waitingFor = "permission prompt", pending = PendingTool("Bash", "rm -rf target")))!!
        assertEquals("Waiting · permission prompt", perm.eyebrow)
        assertEquals("Allow Bash?", perm.question)
        assertEquals("rm -rf target", perm.detail)
        val plain = Ask.of(waiting.copy(waitingFor = "dialog open", lastSaid = "Pick one"))!!
        assertEquals("Waiting · dialog open", plain.eyebrow)
        assertEquals("Pick one", plain.question)
        assertNull(Ask.of(waiting.copy(status = SessionStatus.BUSY)))
    }
}

class WordsTest {
    @Test fun spansAndLookup() {
        val spans = Words.spans("  one two\nthree ")
        assertEquals(listOf(2..4, 6..8, 10..14), spans)
        assertEquals(1, Words.at(spans, 5))
        assertEquals(2, Words.at(spans, 12))
        assertEquals(-1, Words.at(spans, 15))
    }

    @Test fun karaokeMapsSpokenWordsToShownOnes() {
        val shown = "The **login** redirect is `fixed`. See [the PR](https://x/y)."
        val spoken = SpeechText.of(shown)
        val map = Karaoke.align(shown, spoken)
        val spokenWords = Words.spans(spoken).map { spoken.substring(it) }
        // "The login redirect is fixed. See the PR." : the link's label words find their shown words.
        assertEquals(listOf("The", "login", "redirect", "is", "fixed.", "See", "the", "PR."), spokenWords)
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 4, 5, 6, 7), map)
        val code = Karaoke.align("run it\n```\nls\n```\nthen stop", SpeechText.of("run it\n```\nls\n```\nthen stop"))
        // "code block." has no shown counterpart: it keeps the last word lit.
        val spokenSpans = Words.spans(SpeechText.of("run it\n```\nls\n```\nthen stop"))
        assertEquals(1, Karaoke.shownWord(code, spokenSpans, spokenSpans[2].first))
    }

    @Test fun revealPlanTargetsAbout400ms() {
        val short = RevealPlan.of(6)
        assertEquals(34f, short.staggerMs)
        assertEquals((5 * 34) + 204, short.totalMs)
        val long = RevealPlan.of(100)
        assertTrue(long.totalMs in 400..520)
        assertEquals(0, long.settled(0f))
        assertEquals(100, long.settled(long.totalMs.toFloat()))
        assertEquals(0f, long.progress(50, 0f))
        assertEquals(1f, long.progress(0, long.fadeMs.toFloat()))
        assertEquals(0, RevealPlan.of(0).totalMs)
        assertEquals(1, RevealPlan.of(1).settled(RevealPlan.FADE_MS.toFloat()))
    }
}
