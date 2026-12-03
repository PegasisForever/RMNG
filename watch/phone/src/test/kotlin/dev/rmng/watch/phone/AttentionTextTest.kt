package dev.rmng.watch.phone

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.FleetCounts
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.RmngJson
import java.io.IOException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttentionTextTest {
    /** A message a watch shows at a glance stays as the agent wrote it, line breaks included. */
    @Test
    fun aShortMessageStaysWhole() {
        assertEquals("Done. Tests pass.\nShall I open the PR?", AttentionText.short("  Done. Tests pass.\nShall I open the PR?\n"))
        val exact = "a".repeat(AttentionText.SHORT_MAX)
        assertEquals(exact, AttentionText.short(exact))
    }

    @Test
    fun aLongMessageKeepsItsFirstSentence() {
        val long = "Fixed the redirect loop in the login flow. " + "The rest explains every file that changed and why. ".repeat(5)
        assertEquals("Fixed the redirect loop in the login flow.…", AttentionText.short(long))
    }

    @Test
    fun codeAndMarkdownDoNotReachTheWatch() {
        val long = "## Summary\n\n**Done**: the `auth` tests pass.\n\n```kotlin\nfun main() {}\n```\n- " + "Next steps follow here in detail. ".repeat(5)
        assertEquals("Summary Done: the auth tests pass.…", AttentionText.short(long))
    }

    @Test
    fun aLongFirstSentenceIsCutAtAWord() {
        val long = "word ".repeat(60).trim()
        val cut = AttentionText.short(long)
        assertTrue(cut, cut.length <= AttentionText.SHORT_MAX)
        assertTrue(cut, cut.endsWith("word…"))
    }

    /** The server's brief wins over the cut, and the idle line covers a clone with no words. */
    @Test
    fun theBriefIsTheMessageWhenThereIsOne() {
        val e = AttentionEvent(id = "a", lastSaid = "x".repeat(300))
        assertEquals("Tests pass, PR ready.", AttentionText.body(e, brief = " Tests pass, PR ready. "))
        assertEquals("x".repeat(AttentionText.SHORT_MAX - 1) + "…", AttentionText.body(e, brief = " "))
        assertEquals("The clone is now idle.", AttentionText.body(AttentionEvent(id = "a"), brief = null))
    }

    @Test
    fun titleAndBodyOfAnIdleClone() {
        val e = AttentionEvent(id = "pega-we-150", title = "Add retry to the invoice webhook", at = 1, lastSaid = "  Done. The PR is open.\n")
        assertEquals("Add retry to the invoice webhook stopped working", AttentionText.title(e))
        assertEquals("Done. The PR is open.", AttentionText.body(e))
    }

    @Test
    fun theFirstChoiceShowsOnDeskAndTheSecondMarksSeen() {
        assertEquals(listOf("Show on desk", "Mark seen", "continue", "yes", "stop"), AttentionText.CHOICES)
        assertTrue(AttentionText.showsOnDesk(AttentionText.CHOICES[0]))
        assertTrue(AttentionText.marksSeen(AttentionText.CHOICES[1]))
        assertTrue("typed or spoken", AttentionText.showsOnDesk(" SHOW ON DESK "))
        assertTrue("typed or spoken", AttentionText.marksSeen(" mark seen "))
        assertFalse(AttentionText.showsOnDesk("Mark seen"))
        assertFalse(AttentionText.marksSeen("Show on desk"))
        for (text in listOf(null, "", "continue", "yes", "stop", "mark seen and continue", "show on desk now")) {
            assertFalse(text.toString(), AttentionText.marksSeen(text))
            assertFalse(text.toString(), AttentionText.showsOnDesk(text))
        }
    }

    @Test
    fun aBlankTitleFallsBackToTheId() {
        assertEquals("pega-we-131 stopped working", AttentionText.title(AttentionEvent(id = "pega-we-131", title = " ")))
    }

    @Test
    fun noLastSaidSaysWhatHappenedAsTheWebAppDoes() {
        assertEquals("The clone is now idle.", AttentionText.body(AttentionEvent(id = "a")))
        assertEquals("The clone went offline.", AttentionText.body(AttentionEvent(id = "a", offline = true, lastSaid = "")))
    }

    @Test
    fun parsesTheServerAttentionEvent() {
        val e = RmngJson.decodeFromString(
            AttentionEvent.serializer(),
            """{"id":"pega-we-150","title":"Add retry","offline":false,"at":1795931901541,"lastSaid":"Should I push?"}""",
        )
        assertEquals("Add retry stopped working", AttentionText.title(e))
        assertEquals("Should I push?", AttentionText.body(e))
    }

    @Test
    fun tagsRoundTrip() {
        assertEquals("clone:pega-we-150", AttentionText.tag("pega-we-150"))
        assertEquals("pega-we-150", AttentionText.cloneOfTag("clone:pega-we-150"))
        assertNull(AttentionText.cloneOfTag("other"))
        assertNull(AttentionText.cloneOfTag(null))
        assertEquals("clone-pega-we-150", AttentionText.dismissalId("pega-we-150"))
    }

    @Test
    fun sentLines() {
        val session = AgentSession(id = "49a5c1f2-8d1e", agent = Agent.CODEX, title = "Migrate the board reducer")
        assertEquals("Sent to Codex: Migrate the board reducer", AttentionText.sent(ReplyTarget.Session(session)))
        assertEquals("Sent to Claude Code: 49a5c1f2", AttentionText.sent(ReplyTarget.Session(AgentSession(id = "49a5c1f2-8d1e", agent = Agent.CLAUDE))))
        assertEquals("Sent to the host agent", AttentionText.sent(ReplyTarget.HostAgent))
    }

    @Test
    fun failureLines() {
        assertEquals(
            "Not sent: HTTP 409, session cannot take messages",
            AttentionText.failed("Not sent", RmngHttpException(409, "\nsession cannot take messages\nmore", "/x")),
        )
        assertEquals("Not muted: HTTP 502", AttentionText.failed("Not muted", RmngHttpException(502, "", "/x")))
        assertEquals("Not marked seen: IOException", AttentionText.failed("Not marked seen", IOException()))
        assertEquals("connect timed out", AttentionText.reason(IOException("connect timed out")))
        assertEquals(120, AttentionText.reason(IOException("x".repeat(500))).length)
    }

    /**
     * A reply that runs out of its 9 s during the send may still arrive, so it does not say "Not
     * sent". One that runs out after the send, during the mark seen, keeps "Sent to" as the last line.
     */
    @Test
    fun timeoutLines() {
        val timeout = runBlocking {
            try {
                withTimeout(1) { delay(1_000) }
                error("expected a timeout")
            } catch (e: TimeoutCancellationException) {
                e
            }
        }
        assertEquals("May not have been sent: timed out", AttentionText.timedOut("Not sent", timeout, reply = true, delivered = false))
        assertNull(AttentionText.timedOut("Not sent", timeout, reply = true, delivered = true))
        assertEquals("Not muted: timed out", AttentionText.timedOut("Not muted", timeout, reply = false, delivered = false))
        assertEquals("Not marked seen: timed out", AttentionText.timedOut("Not marked seen", timeout, reply = false, delivered = false))
    }

    @Test
    fun countsLeaveOutZeroOffline() {
        assertEquals("2 need you, 3 working, 5 idle", AttentionText.counts(FleetCounts(2, 3, 5, 0)))
        assertEquals("0 need you, 0 working, 1 idle, 4 offline", AttentionText.counts(FleetCounts(0, 0, 1, 4)))
    }

    @Test
    fun hostOfAUrl() {
        assertEquals("box.tail1234.ts.net", AttentionText.host("https://box.tail1234.ts.net"))
        assertEquals("10.0.0.5:8080", AttentionText.host("http://10.0.0.5:8080/x"))
    }

    @Test
    fun streamStateLines() {
        assertEquals("Off", StreamState.Off.describe(0))
        assertEquals("Connecting to box.ts.net", StreamState.Connecting("https://box.ts.net").describe(0))
        assertEquals(
            "Connected to box.ts.net: 1 need you, 2 working, 3 idle",
            StreamState.Connected("https://box.ts.net", 0, FleetCounts(1, 2, 3, 0)).describe(0),
        )
        assertEquals("Reconnecting in 8 s (HTTP 502)", StreamState.Retrying("https://box.ts.net", 10_000, "HTTP 502").describe(2_500))
        assertEquals("Reconnecting in 0 s (x)", StreamState.Retrying("https://box.ts.net", 10_000, "x").describe(20_000))
    }
}
