package dev.rmng.watch.wear.talk

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.RelayCodec
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.SendResult
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.SseEvent
import dev.rmng.watch.shared.VoiceRead
import dev.rmng.watch.shared.VoiceReadKind
import dev.rmng.watch.shared.VoiceSession
import dev.rmng.watch.shared.VoiceState
import dev.rmng.watch.shared.WatchSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TalkToolsTest {
    /** Answers reads with [state] and records every action. */
    private class FakeApi(var state: VoiceState) : RmngApi {
        val actions = mutableListOf<String>()
        val reads = mutableListOf<String>()
        var actionError: Exception? = null
        var readError: Exception? = null
        /** The next read waits for this, as a slow relay would. */
        var holdNextRead: CompletableDeferred<Unit>? = null

        override suspend fun voiceRead(clone: String, sid: String, what: VoiceReadKind, count: Int?, includeTools: Boolean): VoiceRead {
            reads += "$clone $sid $what $count $includeTools"
            holdNextRead?.let {
                holdNextRead = null
                it.await()
            }
            readError?.let { throw it }
            return VoiceRead("text for $what", state)
        }

        override suspend fun sendKeys(clone: String, sid: String, keys: List<String>) {
            actionError?.let { throw it }
            actions += "keys $clone $sid $keys"
        }

        override suspend fun sendToSession(clone: String, sid: String, text: String, now: Boolean): SendResult {
            actionError?.let { throw it }
            actions += "message $clone $sid ${if (now) "now" else "next"} $text"
            return SendResult(true, SendVia.TMUX)
        }

        override suspend fun sendChat(clone: String, text: String) {
            actionError?.let { throw it }
            actions += "chat $clone $text"
        }

        override suspend fun summary(): WatchSummary = error("unused")
        override fun summaryEvents(): Flow<SseEvent> = emptyFlow()
        override suspend fun sessions(clone: String): List<AgentSession> = error("unused")
        override suspend fun session(clone: String, sid: String, tail: Int, full: Boolean): SessionDetail = error("unused")
        override fun sessionEvents(clone: String, sid: String, tail: Int, full: Boolean): Flow<SseEvent> = emptyFlow()
        override suspend fun chat(clone: String, tail: Int?): ChatSnapshot = error("unused")
        override fun chatEvents(clone: String, tail: Int?): Flow<SseEvent> = emptyFlow()
        override suspend fun abortChat(clone: String) = error("unused")
        override suspend fun seen(clone: String) = error("unused")
        override suspend fun mute(clone: String, muted: Boolean) = error("unused")
        override suspend fun screenshot(clone: String, w: Int, h: Int, monitor: Int): ByteArray = error("unused")
        override suspend fun activate(clone: String) = error("unused")
    }

    private val question = VoiceState(
        agent = Agent.CLAUDE, status = SessionStatus.WAITING, waitingFor = "input needed",
        pendingTool = "AskUserQuestion", question = "Which database?", options = listOf("Postgres", "SQLite"),
        send = SendVia.TMUX, keys = true, key = "q1",
    )
    private val forcePush = VoiceState(
        agent = Agent.CLAUDE, status = SessionStatus.WAITING, waitingFor = "permission prompt",
        pendingTool = "Bash", send = SendVia.TMUX, keys = true, destructive = true, tapOnly = true, key = "fp",
    )
    private val busy = VoiceState(agent = Agent.CLAUDE, status = SessionStatus.BUSY, send = SendVia.TMUX, keys = true, key = "b")

    private class Call(scope: TestScope, state: VoiceState) {
        val api = FakeApi(state)
        val proposals = Proposals { scope.testScheduler.currentTime }
        var awake = true
        var ended = false
        /** Null: the countdown runs out after its time. Set: completes with the value. */
        var undo: CompletableDeferred<Boolean>? = null
        val countdowns = mutableListOf<String>()
        val tools = TalkTools(
            api, "c1", "s1",
            VoiceSession(
                token = "t", wsUrl = "w", model = "m", setup = JsonObject(emptyMap()), messagePrefix = "(spoken on the watch) ",
                hostTaskPrefix = "About session s1.\n(spoken on the watch) ", state = state,
            ),
            proposals,
            screenAwake = { awake },
            ui = { p, ms ->
                countdowns += p.card
                undo?.await() ?: run {
                    kotlinx.coroutines.delay(ms)
                    true
                }
            },
            onEnd = { ended = true },
        )
        var nextId = 1

        suspend fun tool(name: String, vararg args: Pair<String, Any>): JsonObject {
            val json = buildJsonObject {
                args.forEach { (k, v) ->
                    when (v) {
                        is Int -> put(k, v)
                        is Boolean -> put(k, v)
                        else -> put(k, v.toString())
                    }
                }
            }
            return tools.handle(FunctionCall("call${nextId++}", name, json)).response
        }

        /** The model read the proposal back, and the operator answered. */
        fun operatorSays(text: String) {
            proposals.onPlaybackDone()
            proposals.onInputTranscript(text)
        }
    }

    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    @Test
    fun readsAnswerWithTheServersText() = runTest {
        val c = Call(this, question)
        assertEquals("text for SESSION", c.tool("get_session").s("result"))
        assertEquals("text for TRANSCRIPT", c.tool("get_transcript", "count" to 99, "include_tools" to true).s("result"))
        c.tool("get_host_chat")
        assertEquals(listOf("c1 s1 SESSION null false", "c1 s1 TRANSCRIPT 40 true", "c1 s1 HOST_CHAT 3 false"), c.api.reads)
        c.api.readError = RmngHttpException(503, "could not read the agent sessions of clone 'c1'", "/api/voice/read")
        assertEquals("Could not read the agent sessions of clone 'c1'", c.tool("get_session").s("error"))
    }

    @Test
    fun aSpokenYesTheCountdownAndOneKeyPress() = runTest {
        val c = Call(this, question)
        val p = c.tool("propose_answer", "option" to 2, "label" to "sqlite")
        assertEquals("Picks option 2, SQLite, for the question: Which database?", p.s("effect"))
        assertEquals("a clear spoken yes to your question", p.s("needs"))
        val id = p.s("proposal_id")!!
        assertEquals("Answer 2. SQLite", c.proposals.card.value?.card)
        c.operatorSays("yeah, go with two")
        val result = async { c.tool("confirm_action", "proposal_id" to id) }
        runCurrent()
        assertEquals(listOf("Answer 2. SQLite"), c.countdowns)
        assertTrue(c.api.actions.isEmpty())
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        assertEquals("true", result.await().s("ok"))
        assertEquals(listOf("keys c1 s1 [2]"), c.api.actions)
        // It ran once and is gone.
        assertEquals(TalkTools.NO_PROPOSAL, c.tool("confirm_action", "proposal_id" to id).s("error"))
    }

    @Test
    fun withoutAClearYesNothingRuns() = runTest {
        val c = Call(this, question)
        val id = c.tool("propose_answer", "option" to 1, "label" to "Postgres").s("proposal_id")!!
        c.operatorSays("yes, but wait")
        assertEquals(TalkTools.NO_SPOKEN_YES, c.tool("confirm_action", "proposal_id" to id).s("error"))
        // Silence: waits for a late transcript, then refuses.
        val id2 = c.tool("propose_answer", "option" to 1, "label" to "Postgres").s("proposal_id")!!
        c.proposals.onPlaybackDone()
        val r = async { c.tool("confirm_action", "proposal_id" to id2) }
        advanceTimeBy(Proposals.TRANSCRIPT_WAIT_MS + 1)
        assertEquals(TalkTools.NO_SPOKEN_YES, r.await().s("error"))
        assertTrue(c.api.actions.isEmpty())
    }

    @Test
    fun theScreenMustBeAwake() = runTest {
        val c = Call(this, question)
        val id = c.tool("propose_answer", "option" to 1, "label" to "Postgres").s("proposal_id")!!
        c.operatorSays("yes")
        c.awake = false
        assertEquals(TalkTools.RAISE_THE_WATCH, c.tool("confirm_action", "proposal_id" to id).s("error"))
        assertTrue(c.api.actions.isEmpty())
    }

    @Test
    fun aChangedQuestionIsRefusedWithWhatItAsksNow() = runTest {
        val c = Call(this, question)
        val id = c.tool("propose_answer", "option" to 2, "label" to "SQLite").s("proposal_id")!!
        c.operatorSays("sure")
        c.api.state = question.copy(key = "q2", options = listOf("A", "B"))
        val r = c.tool("confirm_action", "proposal_id" to id)
        assertEquals(TalkTools.QUESTION_CHANGED, r.s("error"))
        assertEquals("text for SESSION", r.s("now"))
        assertTrue(c.api.actions.isEmpty())
    }

    @Test
    fun undoOrOtherSpeechDuringTheCountdownStopsIt() = runTest {
        val c = Call(this, busy)
        val id = c.tool("propose_interrupt").s("proposal_id")!!
        c.operatorSays("yes")
        c.undo = CompletableDeferred()
        val r = async { c.tool("confirm_action", "proposal_id" to id) }
        runCurrent()
        c.undo!!.complete(false)
        assertEquals(TalkTools.UNDONE, r.await().s("error"))

        c.undo = null
        val id2 = c.tool("propose_interrupt").s("proposal_id")!!
        c.operatorSays("yes")
        val r2 = async { c.tool("confirm_action", "proposal_id" to id2) }
        runCurrent()
        // A late piece of the yes does not stop it, other words do.
        c.proposals.onInputTranscript("do it")
        runCurrent()
        assertFalse(r2.isCompleted)
        c.proposals.onInputTranscript("no wait")
        runCurrent()
        assertEquals(TalkTools.UNDONE, r2.await().s("error"))
        assertTrue(c.api.actions.isEmpty())
    }

    @Test
    fun wordsHeardWhileTheSessionIsReadAreCheckedToo() = runTest {
        val c = Call(this, question)
        val id = c.tool("propose_answer", "option" to 1, "label" to "Postgres").s("proposal_id")!!
        c.operatorSays("Yes,")
        val gate = CompletableDeferred<Unit>()
        c.api.holdNextRead = gate
        val r = async { c.tool("confirm_action", "proposal_id" to id) }
        runCurrent()
        // The staleness read is still out when the rest of the sentence arrives.
        c.proposals.onInputTranscript("but wait")
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        assertEquals(TalkTools.UNDONE, r.await().s("error"))
        assertTrue(c.api.actions.isEmpty())
    }

    @Test
    fun namingAnotherOptionDuringTheCountdownStopsIt() = runTest {
        val c = Call(this, question)
        val id = c.tool("propose_answer", "option" to 2, "label" to "SQLite").s("proposal_id")!!
        c.operatorSays("yes")
        val r = async { c.tool("confirm_action", "proposal_id" to id) }
        runCurrent()
        c.proposals.onInputTranscript("go with one")
        runCurrent()
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        assertEquals(TalkTools.UNDONE, r.await().s("error"))
        assertTrue(c.api.actions.isEmpty())
    }

    @Test
    fun aTapAndASpokenYesTogetherRunItOnce() = runTest {
        val c = Call(this, busy)
        val id = c.tool("propose_host_task", "text" to "check the API").s("proposal_id")!!
        c.operatorSays("yes")
        val voice = async { c.tool("confirm_action", "proposal_id" to id) }
        runCurrent()
        // The tap's read hangs while the spoken countdown runs out.
        val gate = CompletableDeferred<Unit>()
        c.api.holdNextRead = gate
        val tap = async { c.tools.confirmByTap(id) }
        runCurrent()
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        assertEquals("true", voice.await().s("ok"))
        gate.complete(Unit)
        assertEquals(TalkTools.NO_PROPOSAL, tap.await().s("error"))
        assertEquals(1, c.api.actions.size)
    }

    @Test
    fun aSpokenYesWaitsForATapThatRuns() = runTest {
        val c = Call(this, busy)
        val id = c.tool("propose_interrupt").s("proposal_id")!!
        c.operatorSays("yes")
        val gate = CompletableDeferred<Unit>()
        c.api.holdNextRead = gate
        val tap = async { c.tools.confirmByTap(id) }
        runCurrent()
        assertEquals(TalkTools.TAPPING, c.tool("confirm_action", "proposal_id" to id).s("error"))
        gate.complete(Unit)
        assertEquals("true", tap.await().s("ok"))
        assertEquals(listOf("keys c1 s1 [Escape]"), c.api.actions)
    }

    @Test
    fun aReadAfterTheYesStartsTheWindowOver() = runTest {
        val c = Call(this, question.copy(pendingTool = null, status = SessionStatus.BUSY))
        val id = c.tool("propose_message", "text" to "use staging").s("proposal_id")!!
        c.operatorSays("okay read me the diff first")
        c.tool("get_transcript")
        val r = async { c.tool("confirm_action", "proposal_id" to id) }
        advanceTimeBy(Proposals.TRANSCRIPT_WAIT_MS + 1)
        assertEquals(TalkTools.NO_SPOKEN_YES, r.await().s("error"))
        assertTrue(c.api.actions.isEmpty())
    }

    @Test
    fun aMenuWithSeveralQuestionsIsNotAnswered() = runTest {
        val c = Call(this, question.copy(questionCount = 2))
        val r = c.tool("propose_answer", "option" to 1, "label" to "Postgres")
        assertTrue(r.s("error")!!.startsWith("the menu has 2 questions, and Talk answers only a menu with one"))
        assertEquals(null, c.proposals.card.value)
    }

    @Test
    fun aDestructivePromptTakesATapAndARefusalStillWorksByVoice() = runTest {
        val c = Call(this, forcePush)
        val p = c.tool("propose_approve")
        assertEquals("true", p.s("tap_only"))
        assertEquals("true", p.s("destructive"))
        assertEquals("Allows the Bash permission prompt once. The command is destructive.", p.s("effect"))
        val id = p.s("proposal_id")!!
        c.operatorSays("yes")
        assertEquals(TalkTools.TAP_TO_APPROVE, c.tool("confirm_action", "proposal_id" to id).s("error"))
        assertTrue(c.api.actions.isEmpty())
        // The tap on the card runs it, with no countdown.
        val result = c.tools.confirmByTap(id)
        assertEquals("true", result.s("ok"))
        assertEquals(listOf("keys c1 s1 [Enter]"), c.api.actions)
        assertTrue(c.countdowns.isEmpty())
        assertEquals("[watch] The operator confirmed on the watch: Allow Bash. It went through.", c.tools.tapNote("Allow Bash", result))

        // Refusing by voice is not tap only.
        val esc = c.tool("propose_interrupt")
        assertEquals(null, esc.s("tap_only"))
    }

    @Test
    fun messagesCarryThePrefixAndADialogNeedsInterrupt() = runTest {
        val c = Call(this, question)
        assertTrue(c.tool("propose_message", "text" to "use staging").s("error")!!.startsWith("the session has a dialog open"))
        val p = c.tool("propose_message", "text" to "use staging", "interrupt" to true)
        assertEquals(
            "Types this into the session: use staging It stops the agent first, which also refuses any open question or permission prompt.",
            p.s("effect"),
        )
        c.operatorSays("ok")
        val r = async { c.tool("confirm_action", "proposal_id" to p.s("proposal_id")!!) }
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        assertEquals("tmux", r.await().s("via"))
        assertEquals(listOf("message c1 s1 now (spoken on the watch) use staging"), c.api.actions)
    }

    @Test
    fun aHostTaskGoesToTheChatWithItsPrefix() = runTest {
        val c = Call(this, busy)
        val id = c.tool("propose_host_task", "text" to "check whether the API breaks").s("proposal_id")!!
        c.operatorSays("go ahead")
        val r = async { c.tool("confirm_action", "proposal_id" to id) }
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        assertEquals("true", r.await().s("ok"))
        assertEquals(listOf("chat c1 About session s1.\n(spoken on the watch) check whether the API breaks"), c.api.actions)
    }

    @Test
    fun aTimeoutIsUnsureAndAConflictCarriesTheServersLine() = runTest {
        val c = Call(this, busy)
        c.api.actionError = RmngHttpException(RelayCodec.STATUS_RELAY_TIMEOUT, "relay: timed out", "/x")
        val id = c.tool("propose_interrupt").s("proposal_id")!!
        c.operatorSays("yes")
        val r = async { c.tool("confirm_action", "proposal_id" to id) }
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        val unsure = r.await()
        assertEquals("true", unsure.s("unsure"))
        assertTrue(unsure.s("error")!!.startsWith("It may have gone through"))
        // Never retried: the proposal is gone.
        assertEquals(TalkTools.NO_PROPOSAL, c.tool("confirm_action", "proposal_id" to id).s("error"))

        c.api.actionError = RmngHttpException(409, "this session takes no messages: it has no tmux pane\nmore", "/x")
        val id2 = c.tool("propose_interrupt").s("proposal_id")!!
        c.operatorSays("yes")
        val r2 = async { c.tool("confirm_action", "proposal_id" to id2) }
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        assertEquals("This session takes no messages: it has no tmux pane", r2.await().s("error"))
    }

    @Test
    fun proposalsAreCheckedAgainstTheSession() = runTest {
        val c = Call(this, question)
        assertTrue(c.tool("propose_answer", "option" to 3, "label" to "X").s("error")!!.startsWith("there is no option 3. The options are: 1. Postgres, 2. SQLite"))
        assertEquals("option 1 is Postgres, not SQLite", c.tool("propose_answer", "option" to 1, "label" to "SQLite").s("error"))
        assertEquals("the session is not showing a permission prompt now", c.tool("propose_approve").s("error"))
        val codex = Call(this, question.copy(agent = Agent.CODEX))
        assertEquals("picking a menu option works on Claude Code sessions only", codex.tool("propose_answer", "option" to 1).s("error"))
        val noPane = Call(this, busy.copy(keys = false))
        assertTrue(noPane.tool("propose_interrupt").s("error")!!.contains("no terminal pane"))
        assertEquals("the message is empty", c.tool("propose_message", "text" to " ").s("error"))
    }

    @Test
    fun cancelAndEnd() = runTest {
        val c = Call(this, busy)
        val id = c.tool("propose_interrupt").s("proposal_id")!!
        assertEquals("true", c.tool("cancel_action", "proposal_id" to id).s("ok"))
        assertEquals(TalkTools.NO_PROPOSAL, c.tool("cancel_action", "proposal_id" to id).s("error"))
        assertEquals("true", c.tool("end_conversation").s("ok"))
        assertTrue(c.ended)
        assertEquals("unknown tool teleport", c.tool("teleport").s("error"))
    }
}
