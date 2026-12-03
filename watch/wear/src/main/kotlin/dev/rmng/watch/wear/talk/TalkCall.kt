package dev.rmng.watch.wear.talk

import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.VoiceEvent
import dev.rmng.watch.shared.VoiceNote
import dev.rmng.watch.shared.VoiceSession
import dev.rmng.watch.shared.asVoiceEvents
import dev.rmng.watch.wear.core.SendFailure
import dev.rmng.watch.wear.io.Haptic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The session a call is about, and its title for the screen and the notification. */
data class TalkTarget(val clone: String, val sid: String, val title: String)

enum class TalkPhase {
    /** Getting a token from the server. */
    STARTING,
    CONNECTING,
    LIVE,
    RECONNECTING,
    /** The call did not start or broke off. [TalkUi.failure] says why. */
    FAILED,
    ENDED,
}

/** Who is talking, for the orb's tint. */
enum class Turn { NONE, MODEL, OPERATOR }

/** One line of captions: the model's words, or the operator's ([mine]). */
data class Caption(val id: Int, val mine: Boolean, val text: String)

/** A proposal's countdown with Undo (design 7.2, check 6). */
data class Countdown(val proposalId: String, val startedAtMs: Long, val ms: Long)

/** Why a call failed, as the screen shows it. */
data class TalkFailure(val title: String, val detail: String? = null, val retry: Boolean = true)

/** Why a call ended. */
enum class TalkEnd { OPERATOR, MODEL, SILENCE, FOCUS }

/** What the call screen shows. */
data class TalkUi(
    val target: TalkTarget,
    val phase: TalkPhase = TalkPhase.STARTING,
    val turn: Turn = Turn.NONE,
    /** Oldest first, at most [TalkConfig.maxCaptions]. */
    val captions: List<Caption> = emptyList(),
    /** What the operator is saying now, as the server hears it so far. */
    val interim: String = "",
    val card: Proposal? = null,
    val countdown: Countdown? = null,
    /** A tap on Confirm is running its action. */
    val confirming: Boolean = false,
    /** The send queue is slow or stalled (design 6.4). */
    val slow: Boolean = false,
    val failure: TalkFailure? = null,
    val ended: TalkEnd? = null,
)

/** What a call needs from the watch: the network, the Gemini link and the audio. */
interface TalkPlatform {
    /** Picks the network for the call (design 6.1). It may wait a few seconds for Wi-Fi. */
    suspend fun prepareNetwork()

    /** The Gemini link on that network. */
    fun link(scope: CoroutineScope, mint: suspend () -> VoiceSession): LiveLink

    /** Opens the mic and the speaker. Throws [MicUnavailable]. */
    fun audio(sink: AudioSink, fullDuplex: Boolean): CallAudio

    /** True while the display is on (the screen may still be dimmed in ambient). */
    fun screenOn(): Boolean

    /** Lets go of the network request and the call's own HTTP client. */
    fun release()
}

/** The call's timing. The silence values follow voice-research.md, recommendation 10. */
data class TalkConfig(
    /** Quiet this long: the model asks whether to keep talking. */
    val warnMs: Long = 180_000,
    /** Quiet this long: the call ends. */
    val endMs: Long = 290_000,
    /** The end while a job handed to the host agent has not answered. */
    val hostEndMs: Long = 600_000,
    val checkMs: Long = 5_000,
    /** A spoken cue waits until the operator has been quiet this long, and the model too. */
    val quietMs: Long = 1_500,
    /** Audio focus lost this long, such as for a phone call: the call ends (design 11). */
    val focusEndMs: Long = 60_000,
    /** After `end_conversation`, the model's goodbye may play this long. */
    val goodbyeMs: Long = 8_000,
    val fullDuplex: Boolean = false,
    val maxCaptions: Int = 24,
)

/**
 * One Talk call about one session, from the token to the end. It ties the pieces of steps 3
 * and 4 to the audio and the screen:
 *
 * - Server events: audio to [CallAudio], transcription to the captions and final input pieces
 *   to [Proposals.onInputTranscript], tool calls to [TalkTools.handle], cancellations to
 *   [Proposals.cancelCalls]. A cancelled `confirm_action` that still runs drops its proposal,
 *   so it stops. Playback that drains after a proposal opens its agreement window
 *   ([Proposals.onPlaybackDone]). A server interruption flushes playback and stops a countdown.
 * - A link that leaves Ready ends the model's open turn: what is queued plays out, and the mic
 *   opens after it, since the new connection does not finish the old turn.
 * - `GET /api/voice/events` notes: silent ones go out at once as context. Spoken ones, the
 *   watch's own cues and a tap's [TalkTools.tapNote] wait until neither side has spoken for
 *   [TalkConfig.quietMs], then go out as one turn.
 * - Silence: after [TalkConfig.warnMs] with neither side talking, a cue has the model ask
 *   whether to keep talking. The call ends at [TalkConfig.endMs], or [TalkConfig.hostEndMs]
 *   while the host agent works on a job from this call. The model's answer to the cue does
 *   not count as talking.
 * - The countdown ([ConfirmUi]) shows on the card once the model's audio played out, so the
 *   mic hears the whole window. Undo, the screen dimming or turning off stops it.
 * - Confirm on the card names the proposal it was pressed for, and does nothing in the first
 *   [CONFIRM_ARM_MS] a proposal shows, so a touch or pinch meant for something else cannot run it.
 * - Audio focus lost, also before the audio opened: playback and the mic pause, and cues wait.
 *
 * Everything runs in [scope], which should run one coroutine at a time: the call's state needs
 * no lock. The audio threads reach it only through [Proposals], which is thread safe, and
 * through launches. [end] releases the mic, the speaker, the socket and the network at once.
 */
class TalkCall(
    val target: TalkTarget,
    private val api: RmngApi,
    private val platform: TalkPlatform,
    private val scope: CoroutineScope,
    private val haptics: (Haptic) -> Unit,
    /** True while the call's screen shows, resumed and not in ambient. */
    private val shown: StateFlow<Boolean>,
    private val clock: () -> Long,
    private val config: TalkConfig = TalkConfig(),
    /** The call ended or failed: its resources are released. Called once. */
    private val onStopped: (TalkCall) -> Unit = {},
) : ConfirmUi {
    private val _ui = MutableStateFlow(TalkUi(target))
    val ui: StateFlow<TalkUi> = _ui.asStateFlow()

    val proposals = Proposals(clock)
    private var tools: TalkTools? = null
    private var link: LiveLink? = null
    @Volatile private var audio: CallAudio? = null
    private var stopped = false
    private var everLive = false

    private var nextCaption = 1
    /** The caption the model's current turn writes to, and the operator's. */
    private var modelLine: Int? = null
    private var mineLine: Int? = null

    private var lastActivity = clock()
    private var lastOperator = Long.MIN_VALUE / 2
    private var warned = false
    private var hostTaskOpen = false
    private var gone = false
    /** Model audio arrived since the newest proposal was made. */
    @Volatile private var audioSinceProposal = false
    private var lastCard: String? = null

    private val cues = mutableListOf<String>()
    private var cueJob: Job? = null
    private val silent = mutableListOf<String>()
    private val cancelled = HashSet<String>()
    private var toolsRunning = 0
    /** Each `confirm_action` call that runs, to the proposal it confirms. */
    private val confirmsRunning = HashMap<String, String>()
    private var undo: CompletableDeferred<Boolean>? = null
    private var focusJob: Job? = null
    private var focusLost = false
    /** When the card's current proposal first showed. */
    private var cardAt = Long.MIN_VALUE / 2

    /** The orb's level: the model's playback while it talks, else the mic. Any thread. */
    fun level(): Float {
        val a = audio ?: return 0f
        return if (a.modelSpeaking) a.outLevel() else a.micLevel()
    }

    /** True until the call ended or failed. */
    val active: Boolean get() = !stopped

    fun start() {
        scope.launch { open() }
    }

    private suspend fun open() {
        val session = try {
            coroutineScope {
                val net = async { platform.prepareNetwork() }
                val s = mint()
                net.await()
                s
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(failureOf(e))
            return
        }
        if (stopped) return
        val l = platform.link(scope) { mint() }
        link = l
        val a = try {
            platform.audio(sink, config.fullDuplex)
        } catch (e: Exception) {
            l.close()
            fail(TalkFailure("Microphone unavailable", e.message, retry = true))
            return
        }
        audio = a
        // Focus went while the token was minted.
        if (focusLost) a.pause(true)
        tools = TalkTools(
            api, target.clone, target.sid, session, proposals, ::screenAwake, this,
            onEnd = ::endAfterGoodbye, cancelled = { it in cancelled },
        )
        _ui.update { it.copy(phase = TalkPhase.CONNECTING) }
        scope.launch { l.events.collect(::onEvent) }
        scope.launch { l.state.collect(::onLinkState) }
        scope.launch { l.link.collect { s -> _ui.update { it.copy(slow = s != LiveClient.Link.NORMAL) } } }
        scope.launch { proposals.card.collect(::onCard) }
        l.start(session)
    }

    private suspend fun mint(): VoiceSession = api.voiceSession(target.clone, target.sid, TalkTools.NAMES)

    private fun screenAwake(): Boolean = shown.value && platform.screenOn()

    // ---- the link ----

    private fun onLinkState(s: LiveClient.State) {
        if (stopped) return
        when (s) {
            is LiveClient.State.Ready -> {
                if (!everLive) {
                    everLive = true
                    lastActivity = clock()
                    audio?.start()
                    haptics(Haptic.TICK)
                    scope.launch { notes() }
                    scope.launch { silence() }
                }
                _ui.update { it.copy(phase = TalkPhase.LIVE) }
                silent.forEach { link?.sendText(it, false) }
                silent.clear()
                flushCues()
            }
            is LiveClient.State.Connecting -> if (everLive) {
                linkLeft()
                _ui.update { it.copy(phase = TalkPhase.RECONNECTING) }
            }
            is LiveClient.State.Reconnecting -> {
                linkLeft()
                _ui.update { it.copy(phase = TalkPhase.RECONNECTING) }
            }
            is LiveClient.State.Closed -> s.error?.let { fail(TalkFailure("Connection lost", it, retry = true)) }
            LiveClient.State.Idle -> Unit
        }
    }

    /** The connection went: no turnComplete will end the model's open turn, so it ends here. */
    private fun linkLeft() {
        audio?.modelTurnEnded()
        modelLine = null
    }

    private fun onEvent(e: LiveEvent) {
        if (stopped) return
        when (e) {
            is LiveEvent.Audio -> {
                audioSinceProposal = true
                if (!warned) lastActivity = clock()
                audio?.play(e.pcm)
                mineLine = null
                setTurn(Turn.MODEL)
            }
            is LiveEvent.OutputTranscript -> {
                modelLine = caption(modelLine, mine = false, e.text)
            }
            is LiveEvent.InputTranscript -> {
                operatorSpoke()
                if (e.interim) {
                    _ui.update { it.copy(interim = e.text.trim(), turn = Turn.OPERATOR) }
                } else {
                    proposals.onInputTranscript(e.text)
                    modelLine = null
                    mineLine = caption(mineLine, mine = true, e.text)
                    _ui.update { it.copy(interim = "") }
                }
            }
            LiveEvent.Interrupted -> {
                audio?.flush()
                modelLine = null
                setTurn(Turn.NONE)
                // The server heard the operator speak: that stops a countdown.
                undo?.complete(false)
            }
            LiveEvent.GenerationComplete -> audio?.modelTurnEnded()
            LiveEvent.TurnComplete -> {
                audio?.modelTurnEnded()
                modelLine = null
            }
            is LiveEvent.ToolCall -> e.calls.forEach { c -> scope.launch { runTool(c) } }
            is LiveEvent.ToolCallCancellation -> {
                cancelled += e.ids
                proposals.cancelCalls(e.ids)
                // A confirmation the server withdrew must not run: its proposal goes.
                e.ids.forEach { id -> confirmsRunning[id]?.let { proposals.cancel(it) } }
            }
            else -> Unit
        }
    }

    private fun setTurn(t: Turn) {
        if (_ui.value.turn != t) _ui.update { it.copy(turn = t) }
    }

    /** Adds [text] to caption [id], or starts a new caption. Returns the caption's id. */
    private fun caption(id: Int?, mine: Boolean, text: String): Int {
        var out = id
        _ui.update { ui ->
            val list = ui.captions
            val last = list.lastOrNull()
            val next = if (id != null && last?.id == id) {
                list.dropLast(1) + last.copy(text = last.text + text)
            } else {
                val c = Caption(nextCaption++, mine, text.trimStart())
                out = c.id
                (list + c).takeLast(config.maxCaptions)
            }
            ui.copy(captions = next)
        }
        return out!!
    }

    private fun operatorSpoke() {
        val now = clock()
        lastOperator = now
        lastActivity = now
        warned = false
    }

    // ---- audio ----

    private val sink = object : AudioSink {
        override fun frame(json: String) {
            link?.sendAudio(json)
        }

        override fun micOpened() {
            if (!stopped) haptics(Haptic.TICK)
        }

        override fun drained() {
            // Only audio the model played after the newest proposal opens its window.
            if (audioSinceProposal) proposals.onPlaybackDone()
            scope.launch {
                if (_ui.value.turn == Turn.MODEL) setTurn(Turn.NONE)
                flushCues()
            }
        }

        override fun failed(reason: String) {
            scope.launch { fail(TalkFailure("Microphone unavailable", reason, retry = true)) }
        }
    }

    // ---- tools and the card ----

    private suspend fun runTool(c: FunctionCall) {
        val t = tools ?: return
        if (c.id in cancelled) return
        toolsRunning++
        lastActivity = clock()
        val confirms = if (c.name == "confirm_action") (c.args["proposal_id"] as? JsonPrimitive)?.contentOrNull.orEmpty() else null
        val target = confirms?.let { id -> proposals.card.value?.takeIf { it.id == id } }
        if (confirms != null) confirmsRunning[c.id] = confirms
        val r = try {
            t.handle(c)
        } finally {
            toolsRunning--
            confirmsRunning.remove(c.id)
            lastActivity = clock()
        }
        if (stopped) return
        if (c.id in cancelled) {
            // Cancelled while it ran: a proposal it made goes too, and no answer is sent.
            proposals.cancelCalls(listOf(c.id))
            // An action that ran anyway is told, so the model does not offer it again.
            if (target != null && (r.response["ok"] != null || r.response["unsure"] != null)) {
                delivered(r.response, target.kind)
                cue(t.ranNote(target.card, r.response))
            }
            return
        }
        if (c.name.startsWith("propose_") && r.response["proposal_id"] != null) audioSinceProposal = false
        link?.sendToolResponse(listOf(r))
        if (confirms != null) delivered(r.response, target?.kind)
    }

    private fun delivered(result: JsonObject, kind: ProposalKind?) {
        if (result["ok"] != null) {
            haptics(Haptic.CONFIRM)
            if (kind == ProposalKind.HOST_TASK) hostTaskOpen = true
        } else {
            haptics(Haptic.HEAVY)
        }
    }

    private fun onCard(p: Proposal?) {
        if (p != null && p.id != lastCard) {
            cardAt = clock()
            if (!stopped) haptics(Haptic.NEEDS_YOU)
        }
        lastCard = p?.id
        _ui.update { it.copy(card = p) }
    }

    override suspend fun countdown(p: Proposal, ms: Long): Boolean {
        // The ring starts once the model's audio played out: in half duplex the mic is closed
        // while it plays, and the operator must be heard for the whole window.
        withTimeoutOrNull(DRAIN_WAIT_MS) { while (audio?.modelSpeaking == true) delay(DRAIN_POLL_MS) }
        val stop = CompletableDeferred<Boolean>()
        undo = stop
        _ui.update { it.copy(countdown = Countdown(p.id, clock(), ms)) }
        return try {
            coroutineScope {
                val dimmed = async { shown.first { !it } }
                val ran = withTimeoutOrNull(ms) {
                    select {
                        stop.onAwait { it }
                        dimmed.onAwait { false }
                    }
                } ?: platform.screenOn()
                dimmed.cancel()
                ran
            }
        } finally {
            undo = null
            lastActivity = clock()
            _ui.update { it.copy(countdown = null) }
        }
    }

    /** Runs [block] on the call's own coroutine, where its state lives. For calls from the screen and the service. */
    private fun post(block: () -> Unit) {
        scope.launch { block() }
    }

    /**
     * Confirm on the card, by tap or double pinch: runs proposal [id] at once
     * ([TalkTools.confirmByTap]). Nothing happens when the card shows another proposal now, or
     * showed this one for less than [CONFIRM_ARM_MS].
     */
    fun confirm(id: String) = post {
        val ui = _ui.value
        val p = ui.card ?: return@post
        val t = tools ?: return@post
        if (p.id != id || clock() - cardAt < CONFIRM_ARM_MS) return@post
        if (ui.countdown != null || ui.confirming || stopped) return@post
        _ui.update { it.copy(confirming = true) }
        lastActivity = clock()
        scope.launch {
            val r = try {
                t.confirmByTap(p.id)
            } finally {
                _ui.update { it.copy(confirming = false) }
            }
            if (stopped) return@launch
            delivered(r, p.kind)
            cue(t.tapNote(p.card, r))
        }
    }

    /** Undo during the countdown. */
    fun undo() = post { undo?.complete(false) }

    /** Cancel on the card: drops the proposal and tells the model. */
    fun cancelCard() = post {
        val p = _ui.value.card ?: return@post
        if (_ui.value.countdown != null) {
            undo?.complete(false)
            return@post
        }
        if (proposals.cancel(p.id)) cue("[watch] The operator cancelled this on the watch: ${p.card}. Nothing was sent.")
    }

    /** A tap or double pinch while the model talks: its audio stops and the mic opens. */
    fun interrupt() = post {
        val a = audio ?: return@post
        if (!a.modelSpeaking) return@post
        a.interrupt()
        modelLine = null
        operatorSpoke()
        setTurn(Turn.NONE)
    }

    // ---- notes and cues ----

    private suspend fun notes() {
        var wait = NOTES_RETRY_MS
        while (!stopped && !gone) {
            try {
                api.voiceEvents(target.clone, target.sid).asVoiceEvents().collect { e ->
                    wait = NOTES_RETRY_MS
                    when (e) {
                        is VoiceEvent.Note -> onNote(e.note)
                        VoiceEvent.Gone -> {
                            gone = true
                            proposals.clear()
                        }
                        VoiceEvent.Ping -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The stream broke: follow it again after a pause.
            }
            if (gone) return
            delay(wait)
            wait = minOf(wait * 2, NOTES_RETRY_MAX_MS)
        }
    }

    private fun onNote(n: VoiceNote) {
        if (n.text.startsWith(HOST_REPLIED)) hostTaskOpen = false
        if (n.speak) {
            lastActivity = clock()
            warned = false
            cue(n.text)
        } else if (_ui.value.phase == TalkPhase.LIVE && link?.sendText(n.text, false) == true) {
            Unit
        } else {
            silent += n.text
        }
    }

    /** Queues a turn the model answers. It goes out once neither side speaks. */
    private fun cue(text: String) {
        cues += text
        flushCues()
    }

    private fun flushCues() {
        if (cues.isEmpty() || cueJob?.isActive == true || stopped) return
        cueJob = scope.launch {
            while (cues.isNotEmpty() && !stopped) {
                if (quiet()) {
                    if (link?.sendText(cues.joinToString("\n"), true) == true) cues.clear()
                }
                if (cues.isNotEmpty()) delay(CUE_POLL_MS)
            }
        }
    }

    private fun quiet(): Boolean =
        _ui.value.phase == TalkPhase.LIVE &&
            !focusLost &&
            audio?.modelSpeaking != true &&
            clock() - lastOperator >= config.quietMs

    // ---- silence and focus ----

    private suspend fun silence() {
        while (!stopped) {
            delay(config.checkMs)
            if (toolsRunning > 0 || _ui.value.countdown != null || _ui.value.confirming) {
                lastActivity = clock()
                continue
            }
            val quiet = clock() - lastActivity
            if (quiet >= if (hostTaskOpen) config.hostEndMs else config.endMs) {
                stop(TalkEnd.SILENCE)
                return
            }
            if (quiet >= config.warnMs && !warned) {
                warned = true
                cue(SILENCE_CUE)
            }
        }
    }

    /**
     * Audio focus lost, such as for a phone call: the call pauses, and ends if it is not back
     * soon. Cues wait for focus to come back.
     */
    fun focus(lost: Boolean) = post {
        if (stopped) return@post
        focusLost = lost
        audio?.pause(lost)
        focusJob?.cancel()
        focusJob = if (lost) {
            scope.launch {
                delay(config.focusEndMs)
                stop(TalkEnd.FOCUS)
            }
        } else {
            null
        }
        if (!lost) flushCues()
    }

    // ---- the end ----

    /** `end_conversation`: the goodbye plays out, then the call ends. */
    private fun endAfterGoodbye() {
        scope.launch {
            // The tool's answer goes out first, and the goodbye may still be on its way.
            delay(GOODBYE_GRACE_MS)
            withTimeoutOrNull(config.goodbyeMs) { while (audio?.modelSpeaking == true) delay(100) }
            stop(TalkEnd.MODEL)
        }
    }

    /** Ends the call: releases everything at once. */
    fun end(why: TalkEnd) = post { stop(why) }

    /** The foreground service could not start, so the call cannot keep the mic. */
    fun serviceFailed(reason: String) = post { fail(TalkFailure("Microphone unavailable", reason, retry = true)) }

    private fun stop(why: TalkEnd) {
        if (stopped) return
        release()
        haptics(Haptic.CALL_ENDED)
        _ui.update { it.copy(phase = TalkPhase.ENDED, ended = why, countdown = null, card = null, confirming = false) }
        onStopped(this)
        scope.cancel()
    }

    private fun fail(f: TalkFailure) {
        if (stopped) return
        release()
        haptics(Haptic.HEAVY)
        _ui.update { it.copy(phase = TalkPhase.FAILED, failure = f, countdown = null, card = null, confirming = false, turn = Turn.NONE) }
        onStopped(this)
        scope.cancel()
    }

    private fun release() {
        stopped = true
        undo?.complete(false)
        proposals.clear()
        link?.close()
        audio?.release()
        platform.release()
    }

    companion object {
        private const val CUE_POLL_MS = 250L
        private const val NOTES_RETRY_MS = 1_000L
        private const val NOTES_RETRY_MAX_MS = 15_000L
        private const val GOODBYE_GRACE_MS = 500L
        private const val HOST_REPLIED = "[host agent replied]"
        /** The longest the countdown waits for the model's audio to play out. */
        private const val DRAIN_WAIT_MS = 4_000L
        private const val DRAIN_POLL_MS = 50L

        /** A proposal's Confirm takes no tap or pinch until it has shown this long. */
        const val CONFIRM_ARM_MS = 600L

        const val SILENCE_CUE = "[watch] Neither of you has spoken for three minutes. In one short sentence, ask whether " +
            "the operator wants to keep talking. The watch ends the call after two more quiet minutes."

        /** What the screen says when the call could not start. */
        fun failureOf(e: Throwable): TalkFailure {
            val why = SendFailure.of(e).reason
            if (e !is RmngHttpException) return TalkFailure("Can't reach RMNG", why, retry = true)
            return when (e.status) {
                // The server's other 409s, such as an archived clone, carry their own line.
                409 -> when {
                    "turned off" in why -> TalkFailure("Talk is off in RMNG Settings", why, retry = false)
                    // No Vertex AI service account is set, or its key is broken.
                    why.lowercase().let { "service account" in it || "vertex" in it } ->
                        TalkFailure("Set up Vertex AI in RMNG Settings", why, retry = false)
                    else -> TalkFailure("Talk did not start", why, retry = false)
                }
                // Vertex AI or Google's token service did not answer, or refused the server.
                502 -> TalkFailure("Vertex AI unreachable", why, retry = true)
                404 -> TalkFailure("Session not found", why, retry = false)
                // A server older than Talk has no /api/voice routes, and its web app answers a POST with 405.
                405 -> TalkFailure("Update the RMNG server", why, retry = false)
                else -> TalkFailure("Talk did not start", why, retry = true)
            }
        }
    }
}
