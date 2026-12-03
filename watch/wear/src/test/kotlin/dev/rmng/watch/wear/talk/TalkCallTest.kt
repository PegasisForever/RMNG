package dev.rmng.watch.wear.talk

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.ChatSnapshot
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
import dev.rmng.watch.wear.io.Haptic
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The call's state machine against a fake Gemini link, fake audio and a fake server. */
@OptIn(ExperimentalCoroutinesApi::class)
class TalkCallTest {
    private class FakeLink : LiveLink {
        override val state = MutableStateFlow<LiveClient.State>(LiveClient.State.Idle)
        override val link = MutableStateFlow(LiveClient.Link.NORMAL)
        private val channel = Channel<LiveEvent>(Channel.UNLIMITED)
        override val events: Flow<LiveEvent> = channel.receiveAsFlow()
        var started: VoiceSession? = null
        var closed = false
        val texts = mutableListOf<Pair<String, Boolean>>()
        val responses = mutableListOf<FunctionResponse>()
        var frames = 0

        override fun start(first: VoiceSession) {
            started = first
            state.value = LiveClient.State.Connecting(false)
        }
        override fun sendAudio(frame: String): Boolean {
            frames++
            return true
        }
        override fun sendText(text: String, turnComplete: Boolean): Boolean {
            if (state.value !is LiveClient.State.Ready) return false
            texts += text to turnComplete
            return true
        }
        override fun sendToolResponse(responses: List<FunctionResponse>): Boolean {
            this.responses += responses
            return true
        }
        override fun close() {
            closed = true
        }

        fun ready() {
            state.value = LiveClient.State.Ready(resumed = false)
        }
        fun server(vararg e: LiveEvent) = e.forEach { channel.trySend(it) }
    }

    private class FakeAudio : CallAudio {
        var started = false
        var released = false
        val played = mutableListOf<Int>()
        var turnEnds = 0
        var flushes = 0
        var interrupts = 0
        var paused = false
        override var modelSpeaking = false
        override fun start() {
            started = true
        }
        override fun play(pcm: ByteArray) {
            played += pcm.size
            modelSpeaking = true
        }
        override fun modelTurnEnded() {
            turnEnds++
        }
        override fun flush() {
            flushes++
            modelSpeaking = false
        }
        override fun interrupt() {
            interrupts++
            modelSpeaking = false
        }
        override fun micLevel() = 0.25f
        override fun outLevel() = 0.75f
        override fun pause(paused: Boolean) {
            this.paused = paused
        }
        override fun release() {
            released = true
        }
    }

    private class FakePlatform : TalkPlatform {
        val link = FakeLink()
        val audio = FakeAudio()
        var sink: AudioSink? = null
        var micError: Exception? = null
        var screen = true
        var released = 0
        var fullDuplex: Boolean? = null
        override suspend fun prepareNetwork() = Unit
        override fun link(scope: CoroutineScope, mint: suspend () -> VoiceSession): LiveLink = link
        override fun audio(sink: AudioSink, fullDuplex: Boolean): CallAudio {
            micError?.let { throw it }
            this.sink = sink
            this.fullDuplex = fullDuplex
            return audio
        }
        override fun screenOn() = screen
        override fun release() {
            released++
        }
    }

    private class FakeApi(var state: VoiceState) : RmngApi {
        var mintError: Exception? = null
        var mints = 0
        val actions = mutableListOf<String>()
        /** Key presses wait for this, as a slow relay would. */
        var holdKeys: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val notes = Channel<SseEvent>(Channel.UNLIMITED)

        override suspend fun voiceSession(clone: String, sid: String, tools: List<String>): VoiceSession {
            mints++
            mintError?.let { throw it }
            return VoiceSession(token = "t$mints", wsUrl = "w", model = "m", setup = JsonObject(emptyMap()), messagePrefix = "(spoken on the watch) ", state = state)
        }
        override suspend fun voiceRead(clone: String, sid: String, what: VoiceReadKind, count: Int?, includeTools: Boolean) = VoiceRead("text for $what", state)
        override fun voiceEvents(clone: String, sid: String): Flow<SseEvent> = notes.receiveAsFlow()
        override suspend fun sendKeys(clone: String, sid: String, keys: List<String>) {
            holdKeys?.await()
            actions += "keys $keys"
        }
        override suspend fun sendToSession(clone: String, sid: String, text: String, now: Boolean): SendResult {
            actions += "message $text"
            return SendResult(true, SendVia.TMUX)
        }
        override suspend fun sendChat(clone: String, text: String) {
            actions += "chat $text"
        }

        fun note(text: String, speak: Boolean) {
            notes.trySend(SseEvent("note", """{"text":${JsonPrimitive(text)},"speak":$speak}"""))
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

    private class Rig(test: TestScope, state: VoiceState, config: TalkConfig = TalkConfig()) {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val api = FakeApi(state)
        val platform = FakePlatform()
        val link get() = platform.link
        val audio get() = platform.audio
        val shown = MutableStateFlow(true)
        val haptics = mutableListOf<Haptic>()
        var stopped = 0
        val call = TalkCall(
            target = TalkTarget("c1", "s1", "Fix login"),
            api = api,
            platform = platform,
            scope = scope,
            haptics = { haptics += it },
            shown = shown,
            clock = { test.testScheduler.currentTime },
            config = config,
            onStopped = { stopped++ },
        )
        val ui get() = call.ui.value
        var nextId = 1

        fun tool(name: String, vararg args: Pair<String, Any>): String {
            val json = buildJsonObject {
                args.forEach { (k, v) ->
                    when (v) {
                        is Int -> put(k, v)
                        else -> put(k, v.toString())
                    }
                }
            }
            val id = "call${nextId++}"
            link.server(LiveEvent.ToolCall(listOf(FunctionCall(id, name, json))))
            return id
        }

        fun response(id: String): JsonObject = link.responses.single { it.id == id }.response
    }

    /** A call that is live: token, link and audio up. */
    private fun TestScope.live(state: VoiceState = question, config: TalkConfig = TalkConfig()): Rig {
        val r = Rig(this, state, config)
        r.call.start()
        runCurrent()
        r.link.ready()
        runCurrent()
        return r
    }

    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.content

    // ---- starting ----

    @Test fun aCallMintsConnectsAndGoesLive() = runTest {
        val r = Rig(this, question, TalkConfig(fullDuplex = false))
        assertEquals(TalkPhase.STARTING, r.ui.phase)
        r.call.start()
        runCurrent()
        assertEquals(TalkPhase.CONNECTING, r.ui.phase)
        assertEquals("t1", r.link.started?.token)
        assertEquals(false, r.platform.fullDuplex)
        assertFalse("the mic waits for the link", r.audio.started)
        r.link.ready()
        runCurrent()
        assertEquals(TalkPhase.LIVE, r.ui.phase)
        assertTrue(r.audio.started)
        assertEquals(listOf(Haptic.TICK), r.haptics)
    }

    @Test fun noVertexAccountShowsWhereToSetItAndOffersNoRetry() = runTest {
        val r = Rig(this, question)
        r.api.mintError = RmngHttpException(409, "no Vertex AI service account is set", "/api/voice/session")
        r.call.start()
        runCurrent()
        assertEquals(TalkPhase.FAILED, r.ui.phase)
        assertEquals(TalkFailure("Set up Vertex AI in RMNG Settings", "No Vertex AI service account is set", retry = false), r.ui.failure)
        assertNull("no link opens", r.link.started)
        assertEquals(1, r.platform.released)
        assertEquals(1, r.stopped)
        assertEquals(listOf(Haptic.HEAVY), r.haptics)
    }

    @Test fun aBrokenVertexKeyAlsoAsksForTheSetup() {
        val f = TalkCall.failureOf(RmngHttpException(409, "the Vertex AI service account key is not valid JSON", "/api/voice/session"))
        assertEquals("Set up Vertex AI in RMNG Settings", f.title)
        assertFalse(f.retry)
        val g = TalkCall.failureOf(RmngHttpException(409, "the service account key has no private_key", "/api/voice/session"))
        assertEquals("Set up Vertex AI in RMNG Settings", g.title)
    }

    @Test fun anArchivedCloneDoesNotAskForVertexAi() {
        val f = TalkCall.failureOf(RmngHttpException(409, "clone 'x' is archived; unarchive it first", "/api/voice/session"))
        assertEquals("Talk did not start", f.title)
        assertTrue(f.detail!!.contains("archived"))
        assertFalse(f.retry)
        val off = TalkCall.failureOf(RmngHttpException(409, "Talk is turned off in Settings", "/api/voice/session"))
        assertEquals("Talk is off in RMNG Settings", off.title)
    }

    @Test fun aGoogleFailureOffersRetry() = runTest {
        val r = Rig(this, question)
        r.api.mintError = RmngHttpException(502, "Google refused the service account (400): invalid_grant", "/api/voice/session")
        r.call.start()
        runCurrent()
        assertEquals("Vertex AI unreachable", r.ui.failure?.title)
        assertTrue(r.ui.failure!!.retry)
        for (line in listOf("Vertex AI unreachable: timeout", "Vertex AI refused the token (403): permission denied")) {
            val f = TalkCall.failureOf(RmngHttpException(502, line, "/api/voice/session"))
            assertEquals(TalkFailure("Vertex AI unreachable", line, retry = true), f)
        }
        assertEquals("Can't reach RMNG", TalkCall.failureOf(IOException("timeout")).title)
    }

    @Test fun aServerOlderThanTalkAsksForAnUpdateWithNoRetry() = runTest {
        val r = Rig(this, question)
        r.api.mintError = RmngHttpException(405, "", "/api/voice/session")
        r.call.start()
        runCurrent()
        assertEquals("Update the RMNG server", r.ui.failure?.title)
        assertFalse(r.ui.failure!!.retry)
    }

    @Test fun aBusyMicStopsTheCallBeforeItConnects() = runTest {
        val r = Rig(this, question)
        r.platform.micError = MicUnavailable("the microphone is busy")
        r.call.start()
        runCurrent()
        assertEquals(TalkFailure("Microphone unavailable", "the microphone is busy", retry = true), r.ui.failure)
        assertTrue(r.link.closed)
        assertNull(r.link.started)
    }

    @Test fun aLostConnectionFailsTheCall() = runTest {
        val r = live()
        r.link.state.value = LiveClient.State.Reconnecting("reset")
        runCurrent()
        assertEquals(TalkPhase.RECONNECTING, r.ui.phase)
        r.link.state.value = LiveClient.State.Closed("Connection lost: reset")
        runCurrent()
        assertEquals(TalkPhase.FAILED, r.ui.phase)
        assertEquals("Connection lost", r.ui.failure?.title)
        assertTrue(r.audio.released)
    }

    // ---- what the server says ----

    @Test fun audioPlaysAndCaptionsFollowBothSides() = runTest {
        val r = live()
        r.link.server(LiveEvent.Audio(ByteArray(480)), LiveEvent.OutputTranscript("It asks which"), LiveEvent.OutputTranscript(" database to use."))
        runCurrent()
        assertEquals(listOf(480), r.audio.played)
        assertEquals(Turn.MODEL, r.ui.turn)
        assertEquals(listOf(Caption(1, false, "It asks which database to use.")), r.ui.captions)
        r.link.server(LiveEvent.TurnComplete, LiveEvent.InputTranscript("go with", interim = true))
        runCurrent()
        assertEquals(1, r.audio.turnEnds)
        assertEquals("go with", r.ui.interim)
        assertEquals(Turn.OPERATOR, r.ui.turn)
        r.link.server(LiveEvent.InputTranscript("Go with Postgres", interim = false))
        runCurrent()
        assertEquals("", r.ui.interim)
        assertEquals(Caption(2, true, "Go with Postgres"), r.ui.captions.last())
    }

    @Test fun aServerInterruptionFlushesPlayback() = runTest {
        val r = live()
        r.link.server(LiveEvent.Audio(ByteArray(480)), LiveEvent.Interrupted)
        runCurrent()
        assertEquals(1, r.audio.flushes)
        assertEquals(Turn.NONE, r.ui.turn)
    }

    @Test fun micFramesGoToTheLinkAndTheGateTicksOpen() = runTest {
        val r = live()
        val sink = r.platform.sink!!
        sink.frame("{}")
        sink.micOpened()
        assertEquals(1, r.link.frames)
        assertEquals(listOf(Haptic.TICK, Haptic.TICK), r.haptics)
    }

    @Test fun aTapWhileGeminiTalksInterruptsIt() = runTest {
        val r = live()
        r.call.interrupt()
        runCurrent()
        assertEquals("nothing to interrupt", 0, r.audio.interrupts)
        r.link.server(LiveEvent.Audio(ByteArray(480)))
        runCurrent()
        r.call.interrupt()
        runCurrent()
        assertEquals(1, r.audio.interrupts)
        assertEquals(Turn.NONE, r.ui.turn)
    }

    @Test fun captionsKeepTheNewestLines() = runTest {
        val r = live(config = TalkConfig(maxCaptions = 3))
        repeat(5) { i ->
            r.link.server(LiveEvent.OutputTranscript("line $i"), LiveEvent.TurnComplete)
        }
        runCurrent()
        assertEquals(listOf("line 2", "line 3", "line 4"), r.ui.captions.map { it.text })
    }

    // ---- tools, the card and confirmation ----

    @Test fun aToolCallIsAnswered() = runTest {
        val r = live()
        val id = r.tool("get_session")
        runCurrent()
        assertEquals("text for SESSION", r.response(id).s("result"))
    }

    @Test fun aProposalShowsItsCardWithTheNeedsYouHaptic() = runTest {
        val r = live()
        r.tool("propose_answer", "option" to 1, "label" to "Postgres")
        runCurrent()
        assertEquals("Answer 1. Postgres", r.ui.card?.card)
        assertEquals(Haptic.NEEDS_YOU, r.haptics.last())
    }

    @Test fun aCancelledCallDropsItsProposalAndGetsNoAnswer() = runTest {
        val r = live()
        val id = r.tool("propose_answer", "option" to 1, "label" to "Postgres")
        r.link.server(LiveEvent.ToolCallCancellation(listOf(id)))
        runCurrent()
        assertNull(r.ui.card)
        assertTrue(r.link.responses.none { it.id == id })
    }

    /** The read-back plays out, then the operator says yes: the window opens only after that audio. */
    private fun TestScope.proposeAndAgree(r: Rig, yes: String = "yes, do that"): String {
        val p = r.tool("propose_answer", "option" to 1, "label" to "Postgres")
        runCurrent()
        val id = r.response(p).s("proposal_id")!!
        // A drain from audio before the read-back opens nothing.
        r.platform.sink!!.drained()
        assertFalse(r.call.proposals.listening())
        r.link.server(LiveEvent.Audio(ByteArray(480)), LiveEvent.TurnComplete)
        runCurrent()
        r.audio.modelSpeaking = false
        r.platform.sink!!.drained()
        assertTrue(r.call.proposals.listening())
        r.link.server(LiveEvent.InputTranscript(yes, interim = false))
        runCurrent()
        return id
    }

    @Test fun aSpokenYesRunsAfterTheCountdown() = runTest {
        val r = live()
        val id = proposeAndAgree(r)
        val c = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        assertNotNull(r.ui.countdown)
        assertEquals(id, r.ui.countdown?.proposalId)
        assertTrue(r.api.actions.isEmpty())
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        runCurrent()
        assertNull(r.ui.countdown)
        assertEquals(listOf("keys [1]"), r.api.actions)
        assertEquals("true", r.response(c).s("ok"))
        assertEquals(Haptic.CONFIRM, r.haptics.last())
    }

    @Test fun undoStopsTheCountdown() = runTest {
        val r = live()
        val id = proposeAndAgree(r)
        val c = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        r.call.undo()
        runCurrent()
        assertEquals(TalkTools.UNDONE, r.response(c).s("error"))
        assertTrue(r.api.actions.isEmpty())
        assertEquals(Haptic.HEAVY, r.haptics.last())
    }

    @Test fun theScreenDimmingStopsTheCountdown() = runTest {
        val r = live()
        val id = proposeAndAgree(r)
        val c = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        r.shown.value = false
        runCurrent()
        assertNotNull(r.response(c).s("error"))
        assertTrue(r.api.actions.isEmpty())
    }

    @Test fun aDimmedScreenRefusesTheSpokenYes() = runTest {
        val r = live()
        val id = proposeAndAgree(r)
        r.shown.value = false
        val c = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        assertEquals(TalkTools.RAISE_THE_WATCH, r.response(c).s("error"))
        r.shown.value = true
        r.platform.screen = false
        val c2 = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        assertEquals(TalkTools.RAISE_THE_WATCH, r.response(c2).s("error"))
    }

    @Test fun aYesSaidBeforeTheReadBackDoesNotCount() = runTest {
        val r = live()
        val p = r.tool("propose_answer", "option" to 1, "label" to "Postgres")
        runCurrent()
        val id = r.response(p).s("proposal_id")!!
        r.link.server(LiveEvent.InputTranscript("yes", interim = false))
        runCurrent()
        val c = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        advanceTimeBy(Proposals.TRANSCRIPT_WAIT_MS + 1)
        runCurrent()
        assertEquals(TalkTools.NO_SPOKEN_YES, r.response(c).s("error"))
    }

    @Test fun aTapOnConfirmRunsAtOnceAndTellsTheModelOnceQuiet() = runTest {
        val r = live()
        val p = r.tool("propose_answer", "option" to 2, "label" to "SQLite")
        runCurrent()
        r.link.server(LiveEvent.Audio(ByteArray(480)))
        runCurrent()
        advanceTimeBy(TalkCall.CONFIRM_ARM_MS)
        r.call.confirm(r.response(p).s("proposal_id")!!)
        runCurrent()
        assertEquals(listOf("keys [2]"), r.api.actions)
        assertEquals(Haptic.CONFIRM, r.haptics.last())
        assertTrue("the note waits while Gemini talks", r.link.texts.isEmpty())
        r.audio.modelSpeaking = false
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf("[watch] The operator confirmed on the watch: Answer 2. SQLite. It went through." to true), r.link.texts)
    }

    @Test fun aConfirmTheServerCancelsStopsItsCountdown() = runTest {
        val r = live()
        val id = proposeAndAgree(r)
        val c = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        assertNotNull(r.ui.countdown)
        r.link.server(LiveEvent.ToolCallCancellation(listOf(c)))
        runCurrent()
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        runCurrent()
        assertTrue(r.api.actions.isEmpty())
        assertNull(r.ui.countdown)
        assertNull(r.ui.card)
        assertTrue(r.link.responses.none { it.id == c })
    }

    @Test fun aConfirmCancelledAfterItRanStillTellsTheModel() = runTest {
        val r = live()
        val id = proposeAndAgree(r)
        r.api.holdKeys = kotlinx.coroutines.CompletableDeferred()
        val c = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        advanceTimeBy(TalkTools.COUNTDOWN_MS + 1)
        runCurrent()
        // The key press is on its way when the server cancels the call.
        r.link.server(LiveEvent.ToolCallCancellation(listOf(c)))
        runCurrent()
        r.api.holdKeys!!.complete(Unit)
        runCurrent()
        assertEquals(listOf("keys [1]"), r.api.actions)
        assertTrue(r.link.responses.none { it.id == c })
        assertEquals(Haptic.CONFIRM, r.haptics.last())
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(
            "[watch] Your confirm_action call was cancelled, but the action had already run: Answer 1. Postgres. It went through." to true,
            r.link.texts.last(),
        )
    }

    @Test fun aServerInterruptionStopsTheCountdown() = runTest {
        val r = live()
        val id = proposeAndAgree(r)
        val c = r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        r.link.server(LiveEvent.Interrupted)
        runCurrent()
        assertEquals(TalkTools.UNDONE, r.response(c).s("error"))
        assertTrue(r.api.actions.isEmpty())
    }

    @Test fun theCountdownStartsOnceTheModelsAudioPlayedOut() = runTest {
        val r = live()
        val id = proposeAndAgree(r)
        r.audio.modelSpeaking = true
        r.tool("confirm_action", "proposal_id" to id)
        runCurrent()
        assertNull(r.ui.countdown)
        r.audio.modelSpeaking = false
        advanceTimeBy(100)
        runCurrent()
        assertNotNull(r.ui.countdown)
    }

    @Test fun confirmRunsOnlyTheCardItWasPressedForOnceItHasShownAMoment() = runTest {
        val r = live()
        val a = r.response(r.tool("propose_answer", "option" to 1, "label" to "Postgres").also { runCurrent() }).s("proposal_id")!!
        advanceTimeBy(TalkCall.CONFIRM_ARM_MS)
        val b = r.response(r.tool("propose_answer", "option" to 2, "label" to "SQLite").also { runCurrent() }).s("proposal_id")!!
        // Pressed for the card that was just replaced.
        r.call.confirm(a)
        runCurrent()
        // Pressed for the new card before it showed long enough.
        r.call.confirm(b)
        runCurrent()
        assertTrue(r.api.actions.isEmpty())
        advanceTimeBy(TalkCall.CONFIRM_ARM_MS)
        r.call.confirm(b)
        runCurrent()
        assertEquals(listOf("keys [2]"), r.api.actions)
    }

    @Test fun cancelOnTheCardDropsItAndTellsTheModel() = runTest {
        val r = live()
        r.tool("propose_answer", "option" to 2, "label" to "SQLite")
        runCurrent()
        r.call.cancelCard()
        advanceTimeBy(2_000)
        runCurrent()
        assertNull(r.ui.card)
        assertEquals("[watch] The operator cancelled this on the watch: Answer 2. SQLite. Nothing was sent.", r.link.texts.single().first)
    }

    @Test fun endConversationEndsOnceTheGoodbyePlayed() = runTest {
        val r = live()
        r.link.server(LiveEvent.Audio(ByteArray(480)))
        r.tool("end_conversation")
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("the goodbye still plays", TalkPhase.LIVE, r.ui.phase)
        r.audio.modelSpeaking = false
        advanceTimeBy(200)
        runCurrent()
        assertEquals(TalkPhase.ENDED, r.ui.phase)
        assertEquals(TalkEnd.MODEL, r.ui.ended)
        assertTrue(r.link.closed)
        assertTrue(r.audio.released)
        assertEquals(Haptic.CALL_ENDED, r.haptics.last())
    }

    // ---- notes ----

    @Test fun silentNotesGoOutAtOnceAndSpokenOnesWaitForQuiet() = runTest {
        val r = live()
        r.api.note("[update] The agent is now busy", speak = false)
        runCurrent()
        assertEquals(listOf("[update] The agent is now busy" to false), r.link.texts)
        r.link.server(LiveEvent.Audio(ByteArray(480)))
        r.api.note("[host agent replied] It is safe.", speak = true)
        r.api.note("[update] The question was answered.", speak = true)
        runCurrent()
        advanceTimeBy(5_000)
        assertEquals("Gemini still talks", 1, r.link.texts.size)
        // The operator starts talking as Gemini stops.
        r.link.server(LiveEvent.InputTranscript("hmm", interim = true))
        runCurrent()
        r.audio.modelSpeaking = false
        advanceTimeBy(1_000)
        assertEquals("the operator talked a moment ago", 1, r.link.texts.size)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("[host agent replied] It is safe.\n[update] The question was answered." to true, r.link.texts.last())
    }

    @Test fun notesWaitForTheLinkWhileItReconnects() = runTest {
        val r = live()
        r.link.state.value = LiveClient.State.Reconnecting("goAway")
        runCurrent()
        r.api.note("[update] busy", speak = false)
        runCurrent()
        assertTrue(r.link.texts.isEmpty())
        r.link.ready()
        runCurrent()
        assertEquals(listOf("[update] busy" to false), r.link.texts)
    }

    @Test fun theSessionEndingDropsTheProposal() = runTest {
        val r = live()
        r.tool("propose_answer", "option" to 1, "label" to "Postgres")
        runCurrent()
        r.api.notes.trySend(SseEvent("gone", "{}"))
        runCurrent()
        assertNull(r.ui.card)
        assertEquals(TalkPhase.LIVE, r.ui.phase)
    }

    // ---- silence ----

    @Test fun silenceWarnsAtThreeMinutesAndEndsAtFive() = runTest {
        val r = live()
        advanceTimeBy(175_000)
        runCurrent()
        assertTrue(r.link.texts.isEmpty())
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(TalkCall.SILENCE_CUE to true, r.link.texts.single())
        // Gemini's answer to the cue is not talking.
        r.link.server(LiveEvent.Audio(ByteArray(480)))
        runCurrent()
        r.audio.modelSpeaking = false
        advanceTimeBy(110_000)
        runCurrent()
        assertEquals(TalkPhase.ENDED, r.ui.phase)
        assertEquals(TalkEnd.SILENCE, r.ui.ended)
        assertTrue(r.audio.released)
        assertTrue(r.link.closed)
    }

    @Test fun theOperatorTalkingResetsTheSilence() = runTest {
        val r = live()
        advanceTimeBy(185_000)
        runCurrent()
        r.link.server(LiveEvent.InputTranscript("keep going", interim = false))
        runCurrent()
        advanceTimeBy(200_000)
        runCurrent()
        assertEquals(TalkPhase.LIVE, r.ui.phase)
        advanceTimeBy(100_000)
        runCurrent()
        assertEquals(TalkPhase.ENDED, r.ui.phase)
    }

    @Test fun aJobWithTheHostAgentKeepsTheCallLonger() = runTest {
        val r = live()
        val p = r.tool("propose_host_task", "text" to "check the API")
        runCurrent()
        advanceTimeBy(TalkCall.CONFIRM_ARM_MS)
        r.call.confirm(r.response(p).s("proposal_id")!!)
        runCurrent()
        assertEquals(listOf("chat check the API"), r.api.actions)
        advanceTimeBy(400_000)
        runCurrent()
        assertEquals(TalkPhase.LIVE, r.ui.phase)
        advanceTimeBy(250_000)
        runCurrent()
        assertEquals(TalkPhase.ENDED, r.ui.phase)
    }

    // ---- focus and the end ----

    @Test fun lostFocusPausesAndEndsAfterAMinute() = runTest {
        val r = live()
        r.call.focus(lost = true)
        runCurrent()
        assertTrue(r.audio.paused)
        advanceTimeBy(30_000)
        r.call.focus(lost = false)
        runCurrent()
        assertFalse(r.audio.paused)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(TalkPhase.LIVE, r.ui.phase)
        r.call.focus(lost = true)
        advanceTimeBy(60_001)
        runCurrent()
        assertEquals(TalkEnd.FOCUS, r.ui.ended)
    }

    @Test fun focusLostBeforeTheAudioOpenedStillPausesItAndCuesWait() = runTest {
        val r = Rig(this, question)
        // The service hears of the phone call while the token is minted.
        r.call.focus(lost = true)
        r.call.start()
        runCurrent()
        r.link.ready()
        runCurrent()
        assertTrue(r.audio.paused)
        r.api.note("[update] The agent finished.", speak = true)
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue("nothing is spoken over the phone call", r.link.texts.isEmpty())
        r.call.focus(lost = false)
        advanceTimeBy(1_000)
        runCurrent()
        assertFalse(r.audio.paused)
        assertEquals(listOf("[update] The agent finished." to true), r.link.texts)
    }

    @Test fun aLinkThatDropsMidTurnEndsTheModelsTurn() = runTest {
        val r = live()
        r.link.server(LiveEvent.Audio(ByteArray(480)))
        runCurrent()
        r.link.state.value = LiveClient.State.Reconnecting("reset")
        runCurrent()
        assertEquals(1, r.audio.turnEnds)
        r.link.state.value = LiveClient.State.Connecting(resume = true)
        runCurrent()
        assertEquals(2, r.audio.turnEnds)
    }

    @Test fun endReleasesEverythingOnce() = runTest {
        val r = live()
        r.call.end(TalkEnd.OPERATOR)
        r.call.end(TalkEnd.OPERATOR)
        runCurrent()
        assertEquals(TalkPhase.ENDED, r.ui.phase)
        assertTrue(r.link.closed)
        assertTrue(r.audio.released)
        assertEquals(1, r.platform.released)
        assertEquals(1, r.stopped)
        assertFalse(r.call.active)
        // Nothing runs after the end.
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals(listOf(Haptic.TICK, Haptic.CALL_ENDED), r.haptics)
    }

    @Test fun theOrbFollowsWhoeverTalks() = runTest {
        val r = live()
        assertEquals(0.25f, r.call.level(), 0f)
        r.audio.modelSpeaking = true
        assertEquals(0.75f, r.call.level(), 0f)
    }
}
