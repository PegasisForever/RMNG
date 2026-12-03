package dev.rmng.watch.wear.talk

import dev.rmng.watch.shared.VoiceSession
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** A WebSocket as [LiveClient] uses it: OkHttp's in the app, a fake in tests. */
interface LiveSocket {
    fun send(text: String): Boolean
    /** Bytes queued and not yet sent. */
    fun queueSize(): Long
    fun close(code: Int, reason: String): Boolean
    fun cancel()
}

/** What a [LiveSocket] reports. Called from the socket's own thread. */
interface LiveSocketListener {
    fun onOpen()
    fun onMessage(text: String)
    fun onClosed(code: Int, reason: String)
    fun onFailure(error: Throwable)
}

fun interface LiveConnector {
    /** Opens [url] with [headers] on the upgrade request. */
    fun connect(url: String, headers: Map<String, String>, listener: LiveSocketListener): LiveSocket
}

/**
 * [LiveConnector] over OkHttp. Give it a client of its own, bound to the network the call
 * should use with `Network.socketFactory`, so the RMNG transport keeps its own choice.
 */
class OkHttpLiveConnector(private val client: OkHttpClient) : LiveConnector {
    override fun connect(url: String, headers: Map<String, String>, listener: LiveSocketListener): LiveSocket {
        val request = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen()
                override fun onMessage(webSocket: WebSocket, text: String) = listener.onMessage(text)
                // Google sends its JSON in binary frames too (browsers receive it as a Blob).
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.onMessage(bytes.utf8())
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(code, reason)
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val why = response?.let { "HTTP ${it.code}: ${t.message ?: it.message}" }
                    listener.onFailure(if (why != null) LiveSocketException(why, t) else t)
                }
            },
        )
        return object : LiveSocket {
            override fun send(text: String) = ws.send(text)
            override fun queueSize() = ws.queueSize()
            override fun close(code: Int, reason: String) = ws.close(code, reason)
            override fun cancel() = ws.cancel()
        }
    }
}

class LiveSocketException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A call's link to Gemini Live as [TalkCall] uses it: [LiveClient] in the app, a fake in tests. */
interface LiveLink {
    val state: StateFlow<LiveClient.State>
    val link: StateFlow<LiveClient.Link>
    /** Every server event, in order. One collector. */
    val events: Flow<LiveEvent>
    fun start(first: VoiceSession)
    fun sendAudio(frame: String): Boolean
    fun sendText(text: String, turnComplete: Boolean): Boolean
    fun sendToolResponse(responses: List<FunctionResponse>): Boolean
    fun close()
}

/**
 * One Talk call's connection to Gemini Live, across reconnects.
 *
 * - It opens the Vertex AI endpoint with the server's Google access token in the
 *   `Authorization` header, sends the server's setup with the watch's keys added, and after
 *   `setupComplete` sends the server's opening turn once per fresh session.
 * - It keeps the newest resumable handle. On `goAway` it moves to a new connection with that
 *   handle once the model is not mid-turn, and no later than [Config.goAwayMarginMs] before the
 *   deadline. On a dropped connection it resumes with the handle, or starts fresh when it has
 *   none. A resume keeps the current token while it has more than a minute left. A fresh
 *   session always mints a new one, with the server's current setup and opening. An
 *   access token is not used up by a connection: one token can open many.
 * - [Config.refreshLeadMs] before the token expires it mints a new one and resumes on it.
 * - It gives up after [Config.maxReconnects] reconnects in a row. The count starts over only
 *   once a connection has stayed Ready for [Config.stableMs], so a server that accepts the setup
 *   and then closes cannot make it mint tokens without end.
 * - It watches the socket's send queue: [Link.SLOW] past [Config.slowQueueMs] of audio, and
 *   [Link.STALLED] past [Config.stallQueueMs], where audio frames are dropped until it drains.
 *
 * Every socket callback goes through one inbox, read by one coroutine in [scope], so the
 * connection state needs no lock. Audio frames go straight to the live socket from the audio
 * thread. Nothing runs after [close].
 */
class LiveClient(
    private val connector: LiveConnector,
    private val scope: CoroutineScope,
    /** Mints a new session and access token: the server's `POST /api/voice/session`. */
    private val mint: suspend () -> VoiceSession,
    private val clock: () -> Long = System::currentTimeMillis,
    private val config: Config = Config(),
) : LiveLink {
    data class Config(
        val vad: LiveProtocol.Vad = LiveProtocol.Vad(),
        val maxReconnects: Int = 3,
        val backoffMs: List<Long> = listOf(500, 1_000, 2_000),
        val refreshLeadMs: Long = 5 * 60_000,
        val goAwayMarginMs: Long = 1_000,
        val setupTimeoutMs: Long = 10_000,
        /** A connection Ready this long starts the reconnect count over. */
        val stableMs: Long = 30_000,
        val slowQueueMs: Long = 500,
        val stallQueueMs: Long = 2_000,
    )

    sealed interface State {
        data object Idle : State
        data class Connecting(val resume: Boolean) : State
        /** The setup is complete: audio and turns flow. */
        data class Ready(val resumed: Boolean) : State
        data class Reconnecting(val why: String) : State
        /** Ended by [close] when [error] is null. */
        data class Closed(val error: String?) : State
    }

    enum class Link { NORMAL, SLOW, STALLED }

    private val _state = MutableStateFlow<State>(State.Idle)
    override val state: StateFlow<State> = _state.asStateFlow()
    private val _link = MutableStateFlow(Link.NORMAL)
    override val link: StateFlow<Link> = _link.asStateFlow()

    private val eventChannel = Channel<LiveEvent>(Channel.UNLIMITED)
    /** Every server event, in order. One collector. */
    override val events: Flow<LiveEvent> = eventChannel.receiveAsFlow()

    /** Send queue figures for the device probe. */
    val maxQueueBytes = AtomicLong()
    val framesSent = AtomicLong()
    val framesDropped = AtomicLong()

    /** The newest resumable handle. */
    var handle: String? = null
        private set

    private sealed interface Input {
        val gen: Int
        data class Opened(override val gen: Int) : Input
        data class Message(override val gen: Int, val text: String) : Input
        data class Ended(override val gen: Int, val why: String) : Input
        data class Timer(override val gen: Int, val kind: TimerKind) : Input
    }

    private enum class TimerKind { SETUP, GO_AWAY, REFRESH, STABLE }

    private val inbox = Channel<Input>(Channel.UNLIMITED)
    private var loop: Job? = null
    private var session: VoiceSession? = null
    @Volatile private var socket: LiveSocket? = null
    @Volatile private var live: LiveSocket? = null
    private var gen = 0
    private var resuming = false
    private var generating = false
    private var moveWhenIdle = false
    private var attempts = 0
    @Volatile private var closing = false
    private val timers = mutableListOf<Job>()

    /** Opens the call on [first], the session the caller minted. */
    override fun start(first: VoiceSession) {
        check(loop == null) { "already started" }
        session = first
        loop = scope.launch {
            connect(resume = false)
            for (input in inbox) {
                if (closing) break
                if (input.gen != gen) continue
                handle(input)
            }
        }
    }

    /**
     * Sends one encoded audio frame (see [AudioFrameEncoder]). False when it was dropped: no
     * live connection, or the send queue is stalled.
     */
    override fun sendAudio(frame: String): Boolean {
        val s = live ?: return drop()
        val queued = s.queueSize()
        maxQueueBytes.accumulateAndGet(queued, ::maxOf)
        val ms = queuedMs(queued)
        _link.value = when {
            ms > config.stallQueueMs -> Link.STALLED
            ms > config.slowQueueMs -> Link.SLOW
            ms <= config.slowQueueMs / 2 -> Link.NORMAL
            _link.value == Link.STALLED -> Link.SLOW
            else -> _link.value
        }
        if (_link.value == Link.STALLED) return drop()
        if (!s.send(frame)) return drop()
        framesSent.incrementAndGet()
        return true
    }

    /** Milliseconds of input audio [bytes] of queued `realtimeInput` messages hold. */
    fun queuedMs(bytes: Long): Long = bytes * 3 / 4 / LiveProtocol.INPUT_BYTES_PER_MS

    private fun drop(): Boolean {
        framesDropped.incrementAndGet()
        return false
    }

    /** A user turn of text. [turnComplete] false: context the model reads without answering. */
    override fun sendText(text: String, turnComplete: Boolean): Boolean =
        live?.send(LiveProtocol.clientContent(text, turnComplete)) == true

    override fun sendToolResponse(responses: List<FunctionResponse>): Boolean =
        live?.send(LiveProtocol.toolResponse(responses)) == true

    /** Ends the call: closes the socket and stops every timer. */
    override fun close() {
        if (closing) return
        closing = true
        live = null
        _state.value = State.Closed(null)
        val s = socket
        socket = null
        s?.close(1000, "call ended")
        // Torn down at once rather than after the close handshake, so the radio is free.
        s?.cancel()
        synchronized(timers) { timers.forEach { it.cancel() } }
        inbox.close()
        eventChannel.close()
        loop?.cancel()
    }

    // ---- inside the loop ----

    private suspend fun handle(input: Input) {
        when (input) {
            is Input.Opened -> {
                val s = session ?: return
                socket?.send(LiveProtocol.setup(s.setup, if (resuming) handle else null, s.vocabulary, config.vad))
            }
            is Input.Message -> {
                val events = try {
                    LiveProtocol.parse(input.text)
                } catch (e: Exception) {
                    return
                }
                for (e in events) onEvent(e)
            }
            is Input.Ended -> onEnded(input.why)
            is Input.Timer -> when (input.kind) {
                TimerKind.SETUP -> if (_state.value !is State.Ready) {
                    socket?.cancel()
                    onEnded("no setupComplete within ${config.setupTimeoutMs} ms")
                }
                TimerKind.GO_AWAY -> move("goAway deadline")
                TimerKind.REFRESH -> refresh()
                TimerKind.STABLE -> if (_state.value is State.Ready) attempts = 0
            }
        }
    }

    private suspend fun onEvent(e: LiveEvent) {
        when (e) {
            LiveEvent.SetupComplete -> {
                val resumed = resuming
                timer(config.stableMs, TimerKind.STABLE)
                live = socket
                _state.value = State.Ready(resumed)
                if (!resumed) session?.opening?.takeIf { it.isNotBlank() }?.let { socket?.send(LiveProtocol.clientContent(it, true)) }
                scheduleRefresh()
            }
            is LiveEvent.ResumptionUpdate -> if (e.resumable && e.newHandle != null) handle = e.newHandle
            is LiveEvent.GoAway -> {
                moveWhenIdle = true
                val left = e.timeLeftMs ?: 0
                if (!generating) {
                    move("goAway")
                } else {
                    timer(maxOf(0, left - config.goAwayMarginMs), TimerKind.GO_AWAY)
                }
            }
            is LiveEvent.Audio, is LiveEvent.OutputTranscript, is LiveEvent.ModelText -> generating = true
            LiveEvent.TurnComplete, LiveEvent.Interrupted -> {
                generating = false
                if (moveWhenIdle) move("goAway, turn complete")
            }
            else -> {}
        }
        if (e != LiveEvent.SetupComplete) eventChannel.trySend(e)
    }

    private suspend fun onEnded(why: String) {
        live = null
        socket = null
        if (closing) return
        // A resume that never got its setup through means the handle is no good.
        if (resuming && _state.value !is State.Ready) handle = null
        attempts++
        if (attempts > config.maxReconnects) {
            _state.value = State.Closed("Connection lost: $why")
            close(error = "Connection lost: $why")
            return
        }
        _state.value = State.Reconnecting(why)
        delay(config.backoffMs.getOrElse(attempts - 1) { config.backoffMs.last() })
        reconnect()
    }

    /** Moves the session to a new connection, now: on goAway and on a token refresh. */
    private suspend fun move(why: String) {
        moveWhenIdle = false
        val old = socket
        live = null
        socket = null
        gen++ // the old socket's callbacks are ignored from here
        old?.close(1000, why)
        _state.value = State.Reconnecting(why)
        reconnect()
    }

    private suspend fun reconnect() {
        val s = session ?: return
        val needToken = handle == null || expiresSoon(s, 60_000)
        if (needToken) {
            val fresh = try {
                mint()
            } catch (e: Exception) {
                onEnded("could not get a new token: ${e.message ?: e.javaClass.simpleName}")
                return
            }
            session = fresh
        }
        connect(resume = handle != null)
    }

    private fun connect(resume: Boolean) {
        val s = session ?: return
        gen++
        val myGen = gen
        resuming = resume
        generating = false
        _state.value = State.Connecting(resume)
        socket = connector.connect(
            s.wsUrl,
            mapOf("Authorization" to "Bearer ${s.token}"),
            object : LiveSocketListener {
                override fun onOpen() {
                    inbox.trySend(Input.Opened(myGen))
                }
                override fun onMessage(text: String) {
                    inbox.trySend(Input.Message(myGen, text))
                }
                override fun onClosed(code: Int, reason: String) {
                    inbox.trySend(Input.Ended(myGen, "closed $code ${reason.take(120)}".trim()))
                }
                override fun onFailure(error: Throwable) {
                    inbox.trySend(Input.Ended(myGen, error.message ?: error.javaClass.simpleName))
                }
            },
        )
        timer(config.setupTimeoutMs, TimerKind.SETUP)
    }

    private suspend fun refresh() {
        if (_state.value !is State.Ready || handle == null) return
        val fresh = try {
            mint()
        } catch (e: Exception) {
            return // the current token runs on until it expires
        }
        session = fresh
        if (generating) moveWhenIdle = true else move("token refresh")
    }

    private fun scheduleRefresh() {
        val s = session ?: return
        val expires = expiresAtMs(s) ?: return
        val wait = expires - config.refreshLeadMs - clock()
        if (wait > 0) timer(wait, TimerKind.REFRESH)
    }

    private fun expiresSoon(s: VoiceSession, withinMs: Long): Boolean {
        val expires = expiresAtMs(s) ?: return false
        return expires - clock() < withinMs
    }

    private fun timer(afterMs: Long, kind: TimerKind) {
        val myGen = gen
        val job = scope.launch {
            delay(afterMs)
            inbox.trySend(Input.Timer(myGen, kind))
        }
        synchronized(timers) {
            timers.removeAll { !it.isActive }
            timers += job
        }
    }

    private fun close(error: String) {
        close()
        _state.value = State.Closed(error)
    }

    companion object {
        fun expiresAtMs(s: VoiceSession): Long? =
            s.expiresAt.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
    }
}
