package dev.rmng.watch.wear.tile

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.SendFailure
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuickSendTest {
    private fun session(id: String, status: SessionStatus, send: SendVia? = SendVia.TMUX) =
        AgentSession(id, Agent.CLAUDE, title = "Session $id", status = status, send = send)

    private val idle = session("s1", SessionStatus.IDLE)

    // --- Which session Continue goes to ---

    @Test fun theOneIdleSessionThatTakesMessagesGetsTheReply() {
        val busy = session("s2", SessionStatus.BUSY)
        val readOnly = session("s3", SessionStatus.IDLE, send = null)
        val shell = session("s4", SessionStatus.SHELL)
        assertEquals(QuickTarget.Send(idle), QuickSend.target(listOf(busy, idle, readOnly, shell)))
    }

    /** A dialog takes typed text as an answer: the app opens that session at its question instead. */
    @Test fun aSessionWithADialogOpenNeverGetsTheReply() {
        val dialog = session("s2", SessionStatus.WAITING)
        assertEquals(QuickTarget.Open(openWaiting = true), QuickSend.target(listOf(idle, dialog)))
        // Two dialogs: the app cannot tell which one to open.
        assertEquals(QuickTarget.Open(openWaiting = false), QuickSend.target(listOf(dialog, session("s3", SessionStatus.WAITING))))
    }

    @Test fun noneOrSeveralIdleSessionsOpenTheClone() {
        assertEquals(QuickTarget.Open(openWaiting = false), QuickSend.target(emptyList()))
        assertEquals(QuickTarget.Open(openWaiting = false), QuickSend.target(listOf(session("s2", SessionStatus.BUSY))))
        assertEquals(QuickTarget.Open(openWaiting = false), QuickSend.target(listOf(idle, session("s2", SessionStatus.IDLE))))
    }

    @Test fun theCountdownShowsWholeSecondsThreeToOne() {
        assertEquals(3, QuickSend.secondsLeft(1f))
        assertEquals(3, QuickSend.secondsLeft(0.7f))
        assertEquals(2, QuickSend.secondsLeft(2f / 3f))
        assertEquals(2, QuickSend.secondsLeft(0.34f))
        assertEquals(1, QuickSend.secondsLeft(0.3f))
        assertEquals(1, QuickSend.secondsLeft(0f))
    }

    // --- The sender ---

    private fun TestScope.sender(api: FakeSessionsApi): QuickSender =
        QuickSender(api, "we-142", backgroundScope).also {
            it.start()
            runCurrent()
        }

    @Test fun itSendsContinueWithPriorityNextWhenTheCountdownEnds() = runTest {
        val api = FakeSessionsApi(listOf(idle))
        val s = sender(api)
        assertEquals(QuickStage.Counting(idle), s.stage.value)
        advanceTimeBy(QuickSend.COUNTDOWN_MS - 1)
        runCurrent()
        assertEquals(emptyList<String>(), api.sends)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf("we-142 s1 continue next"), api.sends)
        assertEquals(QuickStage.Sent(idle, SendVia.TMUX), s.stage.value)
    }

    @Test fun undoDuringTheCountdownSendsNothing() = runTest {
        val api = FakeSessionsApi(listOf(idle))
        val s = sender(api)
        advanceTimeBy(2_500)
        s.undo()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(emptyList<String>(), api.sends)
        assertEquals(QuickStage.Undone, s.stage.value)
    }

    /** Once the send started, Undo cannot take it back: the stage stays with the send. */
    @Test fun undoAfterTheSendStartedDoesNothing() = runTest {
        val api = FakeSessionsApi(listOf(idle)).apply { sendGate = CompletableDeferred() }
        val s = sender(api)
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        assertEquals(QuickStage.Sending(idle), s.stage.value)
        s.undo()
        assertEquals(QuickStage.Sending(idle), s.stage.value)
        api.sendGate!!.complete(Unit)
        runCurrent()
        assertEquals(QuickStage.Sent(idle, SendVia.TMUX), s.stage.value)
    }

    /** The screen swiped away: its scope ends, and the countdown with it. */
    @Test fun endingTheScopeDuringTheCountdownSendsNothing() = runTest {
        val api = FakeSessionsApi(listOf(idle))
        val scope = TestScope(testScheduler)
        val s = QuickSender(api, "we-142", scope)
        s.start()
        runCurrent()
        assertTrue(s.stage.value is QuickStage.Counting)
        scope.cancel()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(emptyList<String>(), api.sends)
    }

    @Test fun aDialogOpensTheCloneAtItsSession() = runTest {
        val api = FakeSessionsApi(listOf(idle, session("s2", SessionStatus.WAITING)))
        val s = sender(api)
        assertEquals(QuickStage.Open(openWaiting = true), s.stage.value)
        advanceTimeBy(10_000)
        assertEquals(emptyList<String>(), api.sends)
    }

    @Test fun aFailedListCanBeRetriedAndIsNeverMaybeSent() = runTest {
        val api = FakeSessionsApi(listOf(idle), sessionsError = RmngHttpException(504, "relay: the server did not answer in time", "/sessions"))
        val s = sender(api)
        val failed = s.stage.value as QuickStage.Failed
        assertEquals(null, failed.session)
        assertFalse(failed.failure.unsure)
        assertEquals("The server did not answer in time", failed.failure.reason)
        api.sessionsError = null
        s.retry()
        runCurrent()
        assertEquals(2, api.lists)
        assertEquals(QuickStage.Counting(idle), s.stage.value)
    }

    /** Retry starts over: the sessions again, the target again, and the countdown with Undo. */
    @Test fun aRetriedSendReadsTheSessionsAndCountsDownAgain() = runTest {
        val api = FakeSessionsApi(listOf(idle), sendError = RmngHttpException(409, "the session has a dialog open", "/message"))
        val s = sender(api)
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        val failed = s.stage.value as QuickStage.Failed
        assertEquals(idle, failed.session)
        assertFalse(failed.failure.unsure)
        api.sendError = null
        s.retry()
        runCurrent()
        assertEquals(2, api.lists)
        assertEquals(QuickStage.Counting(idle), s.stage.value)
        assertEquals(1, api.sends.size)
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        assertEquals(2, api.sends.size)
        assertEquals(QuickStage.Sent(idle, SendVia.TMUX), s.stage.value)
    }

    /** The session the send failed for is no longer idle: Retry sends nothing to it. */
    @Test fun aRetryAfterTheSessionMovedOnSendsNothing() = runTest {
        val api = FakeSessionsApi(listOf(idle), sendError = RmngHttpException(409, "the session has a dialog open", "/message"))
        val s = sender(api)
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        api.sendError = null
        // The operator answered the dialog, and the agent works again.
        api.sessions = listOf(idle.copy(status = SessionStatus.BUSY))
        s.retry()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(QuickStage.Open(openWaiting = false), s.stage.value)
        assertEquals(1, api.sends.size)
    }

    /** The dialog that refused the send is still open: Retry opens the clone at it. */
    @Test fun aRetryWhileTheDialogIsOpenOpensTheClone() = runTest {
        val api = FakeSessionsApi(listOf(idle), sendError = RmngHttpException(409, "the session has a dialog open", "/message"))
        val s = sender(api)
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        api.sendError = null
        api.sessions = listOf(idle.copy(status = SessionStatus.WAITING))
        s.retry()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(QuickStage.Open(openWaiting = true), s.stage.value)
        assertEquals(1, api.sends.size)
    }

    /** Undo works on a retry's countdown too. */
    @Test fun undoStopsARetriedSend() = runTest {
        val api = FakeSessionsApi(listOf(idle), sendError = RmngHttpException(409, "the session has a dialog open", "/message"))
        val s = sender(api)
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        api.sendError = null
        s.retry()
        runCurrent()
        s.undo()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(QuickStage.Undone, s.stage.value)
        assertEquals(1, api.sends.size)
    }

    /** A send that timed out after it went out may be typed already: Retry does nothing. */
    @Test fun aSendThatMayHaveGoneOutIsNotRetried() = runTest {
        val api = FakeSessionsApi(listOf(idle), sendError = RmngHttpException(504, "relay: the server did not answer in time", "/message"))
        val s = sender(api)
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        assertTrue((s.stage.value as QuickStage.Failed).failure.unsure)
        s.retry()
        runCurrent()
        assertEquals(1, api.sends.size)
    }

    /** A delivered Continue starts the clone's Live Update, from the moment the send began. */
    @Test fun aDeliveredSendStartsTheLiveUpdateOnce() = runTest {
        val api = FakeSessionsApi(listOf(idle), sendError = RmngHttpException(409, "the session has a dialog open", "/message"))
        val sent = mutableListOf<Long>()
        val s = QuickSender(api, "we-142", backgroundScope) { sent += it }.also {
            it.start()
            runCurrent()
        }
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        assertEquals("not for a refused send", emptyList<Long>(), sent)
        api.sendError = null
        s.retry()
        runCurrent()
        val before = System.currentTimeMillis()
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        assertEquals(1, sent.size)
        assertTrue(sent.single() in before..System.currentTimeMillis())
    }

    // --- A new tap on the tile while the screen shows a Continue ---

    /** The same clone's Continue still runs: the tap keeps it. Another clone, or an ended one: a new Continue. */
    @Test fun aNewTapStartsAnewUnlessTheSameCloneStillRuns() = runTest {
        assertTrue(QuickSend.startsAnew(null, "we-142"))
        val counting = sender(FakeSessionsApi(listOf(idle)))
        assertEquals(QuickStage.Counting(idle), counting.stage.value)
        assertFalse(QuickSend.startsAnew(counting, "we-142"))
        assertTrue(QuickSend.startsAnew(counting, "we-155"))
        val failed = sender(FakeSessionsApi(listOf(idle), sendError = IOException("unreachable")))
        advanceTimeBy(QuickSend.COUNTDOWN_MS + 1)
        runCurrent()
        assertTrue(failed.stage.value is QuickStage.Failed)
        assertTrue(QuickSend.startsAnew(failed, "we-142"))
    }

    @Test fun whichStagesHaveEnded() {
        val ended = listOf(
            QuickStage.Sent(idle, SendVia.TMUX),
            QuickStage.Failed(idle, SendFailure.of(IOException("unreachable"))),
            QuickStage.Undone,
            QuickStage.Open(openWaiting = false),
        )
        val running = listOf(QuickStage.Finding, QuickStage.Counting(idle), QuickStage.Sending(idle))
        assertTrue(ended.all { it.ended })
        assertTrue(running.none { it.ended })
    }

    @Test fun startRunsOnce() = runTest {
        val api = FakeSessionsApi(listOf(idle))
        val s = sender(api)
        s.start()
        runCurrent()
        assertEquals(1, api.lists)
    }

    @Test fun aNetworkErrorWhileListingSaysWhy() = runTest {
        val down = FakeSessionsApi(sessionsError = IOException("unreachable"))
        val t = sender(down)
        assertEquals("Unreachable", (t.stage.value as QuickStage.Failed).failure.reason)
    }
}
