package dev.rmng.watch.shared

import java.io.IOException
import java.net.URLEncoder
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable

/**
 * The control server calls the watch and the phone make. Every call throws
 * [RmngHttpException] on a non-2xx reply and IOException on a network failure. Event flows
 * complete when the connection ends (wrap them in [reconnecting]) and drop keep-alive comments.
 */
interface RmngApi {
    /** GET /api/watch. */
    suspend fun summary(): WatchSummary

    /** GET /api/watch/events. Parse with [toWatchEvent]. */
    fun summaryEvents(): Flow<SseEvent>

    /** GET /api/hosts/:id/sessions. */
    suspend fun sessions(clone: String): List<AgentSession>

    /** GET /api/hosts/:id/sessions/:sid?tail=&full=. */
    suspend fun session(clone: String, sid: String, tail: Int = 40, full: Boolean = false): SessionDetail

    /** GET /api/hosts/:id/sessions/:sid/events?tail=&full=. Parse with [toSessionEvent]. */
    fun sessionEvents(clone: String, sid: String, tail: Int = 40, full: Boolean = false): Flow<SseEvent>

    /** POST /api/hosts/:id/sessions/:sid/message with priority "now" when [now], else "next". */
    suspend fun sendToSession(clone: String, sid: String, text: String, now: Boolean = false): SendResult

    /** POST /api/hosts/:id/sessions/:sid/keys with tmux key names ("1", "Escape", "Enter"). */
    suspend fun sendKeys(clone: String, sid: String, keys: List<String>)

    /** GET /api/chat/:id, the last [tail] messages when set. */
    suspend fun chat(clone: String, tail: Int? = null): ChatSnapshot

    /** GET /api/chat/:id/events. Parse with [toChatSnapshot]. */
    fun chatEvents(clone: String, tail: Int? = null): Flow<SseEvent>

    /** POST /api/chat/:id. */
    suspend fun sendChat(clone: String, text: String)

    /** POST /api/chat/:id/abort. */
    suspend fun abortChat(clone: String)

    /** POST /api/hosts/:id/seen: clears unread without changing the selected clone. */
    suspend fun seen(clone: String)

    /** POST /api/clones/:id/mute. */
    suspend fun mute(clone: String, muted: Boolean)

    /** GET /api/hosts/:id/screenshot.jpg, fitted inside [w] x [h]. JPEG bytes. */
    suspend fun screenshot(clone: String, w: Int, h: Int, monitor: Int = 0): ByteArray

    /** POST /api/activate: shows the clone on the desk. Switches the selection for every viewer. */
    suspend fun activate(clone: String)

    /**
     * POST /api/voice/session: a Google access token and the setup for a Gemini Live call on
     * Vertex AI about session [sid], with the [tools] the watch implements. The fakes of the
     * other screens need not implement it.
     */
    suspend fun voiceSession(clone: String, sid: String, tools: List<String>): VoiceSession =
        throw UnsupportedOperationException("voiceSession")

    /** POST /api/voice/read: one Talk read tool's answer, as text for the model. */
    suspend fun voiceRead(clone: String, sid: String, what: VoiceReadKind, count: Int? = null, includeTools: Boolean = false): VoiceRead =
        throw UnsupportedOperationException("voiceRead")

    /** GET /api/voice/events?clone=&sid=. Parse with [toVoiceEvent]. */
    fun voiceEvents(clone: String, sid: String): Flow<SseEvent> = throw UnsupportedOperationException("voiceEvents")
}

/** [RmngApi] over any [Transport]. */
class RmngApiClient(val transport: Transport) : RmngApi {
    override suspend fun summary(): WatchSummary = get("/api/watch", WatchSummary.serializer())

    override fun summaryEvents(): Flow<SseEvent> = transport.stream("/api/watch/events").sseEvents()

    override suspend fun sessions(clone: String): List<AgentSession> =
        get("${hostPath(clone)}/sessions", SessionsResponse.serializer()).sessions

    override suspend fun session(clone: String, sid: String, tail: Int, full: Boolean): SessionDetail =
        get("${sessionPath(clone, sid)}?tail=$tail&full=${flag(full)}", SessionDetail.serializer())

    override fun sessionEvents(clone: String, sid: String, tail: Int, full: Boolean): Flow<SseEvent> =
        transport.stream("${sessionPath(clone, sid)}/events?tail=$tail&full=${flag(full)}").sseEvents()

    override suspend fun sendToSession(clone: String, sid: String, text: String, now: Boolean): SendResult {
        val body = encode(MessageBody.serializer(), MessageBody(text, if (now) "now" else "next"))
        return RmngJson.decodeFromString(SendResult.serializer(), call("POST", "${sessionPath(clone, sid)}/message", body).text())
    }

    override suspend fun sendKeys(clone: String, sid: String, keys: List<String>) {
        call("POST", "${sessionPath(clone, sid)}/keys", encode(KeysBody.serializer(), KeysBody(keys)), needsBody = false)
    }

    override suspend fun chat(clone: String, tail: Int?): ChatSnapshot =
        get("/api/chat/${seg(clone)}${tailQuery(tail)}", ChatSnapshot.serializer())

    override fun chatEvents(clone: String, tail: Int?): Flow<SseEvent> =
        transport.stream("/api/chat/${seg(clone)}/events${tailQuery(tail)}").sseEvents()

    override suspend fun sendChat(clone: String, text: String) {
        call("POST", "/api/chat/${seg(clone)}", encode(TextBody.serializer(), TextBody(text)), needsBody = false)
    }

    override suspend fun abortChat(clone: String) {
        call("POST", "/api/chat/${seg(clone)}/abort", null, needsBody = false)
    }

    override suspend fun seen(clone: String) {
        call("POST", "${hostPath(clone)}/seen", null, needsBody = false)
    }

    override suspend fun mute(clone: String, muted: Boolean) {
        call("POST", "/api/clones/${seg(clone)}/mute", encode(MuteBody.serializer(), MuteBody(muted)), needsBody = false)
    }

    override suspend fun screenshot(clone: String, w: Int, h: Int, monitor: Int): ByteArray =
        call("GET", "${hostPath(clone)}/screenshot.jpg?monitor=$monitor&w=$w&h=$h", null).body

    override suspend fun activate(clone: String) {
        // The reply is the whole control state, often too large for the phone relay: unread.
        call("POST", "/api/activate", encode(IdBody.serializer(), IdBody(clone)), needsBody = false)
    }

    override suspend fun voiceSession(clone: String, sid: String, tools: List<String>): VoiceSession {
        val body = encode(VoiceSessionBody.serializer(), VoiceSessionBody(clone, sid, tools))
        return RmngJson.decodeFromString(VoiceSession.serializer(), call("POST", "/api/voice/session", body).text())
    }

    override suspend fun voiceRead(clone: String, sid: String, what: VoiceReadKind, count: Int?, includeTools: Boolean): VoiceRead {
        val body = encode(VoiceReadBody.serializer(), VoiceReadBody(clone, sid, what, count, includeTools))
        return RmngJson.decodeFromString(VoiceRead.serializer(), call("POST", "/api/voice/read", body).text())
    }

    override fun voiceEvents(clone: String, sid: String): Flow<SseEvent> =
        transport.stream("/api/voice/events?clone=${seg(clone)}&sid=${seg(sid)}").sseEvents()

    private suspend fun <T> get(path: String, serializer: KSerializer<T>): T =
        RmngJson.decodeFromString(serializer, call("GET", path, null).text())

    /**
     * Makes one request. A reply whose body the phone relay left out ([TransportResponse.truncated])
     * fails with [ReplyTooLargeException] when the caller reads the body ([needsBody]).
     */
    private suspend fun call(method: String, path: String, body: String?, needsBody: Boolean = true): TransportResponse {
        val res = transport.request(method, path, body)
        if (!res.ok) throw RmngHttpException(res.status, res.text().take(2000), path)
        if (res.truncated && needsBody) throw ReplyTooLargeException(path)
        return res
    }

    private fun <T> encode(serializer: KSerializer<T>, value: T): String = RmngJson.encodeToString(serializer, value)

    private fun hostPath(clone: String) = "/api/hosts/${seg(clone)}"
    private fun sessionPath(clone: String, sid: String) = "${hostPath(clone)}/sessions/${seg(sid)}"
    private fun flag(b: Boolean) = if (b) "1" else "0"
    private fun tailQuery(tail: Int?) = if (tail == null) "" else "?tail=$tail"

    @Serializable private data class MessageBody(val text: String, val priority: String)
    @Serializable private data class KeysBody(val keys: List<String>)
    @Serializable private data class TextBody(val text: String)
    @Serializable private data class MuteBody(val muted: Boolean)
    @Serializable private data class IdBody(val id: String)
    @Serializable private data class VoiceSessionBody(val clone: String, val sid: String, val tools: List<String>)
    @Serializable private data class VoiceReadBody(
        val clone: String,
        val sid: String,
        val what: VoiceReadKind,
        val count: Int? = null,
        val includeTools: Boolean = false,
    )

    companion object {
        /** Percent-encodes one path segment. */
        fun seg(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}

/** The phone relay left out a reply's body because it was over the relay's size limit. */
class ReplyTooLargeException(val path: String) : IOException("The reply to $path was too large for the phone relay")
