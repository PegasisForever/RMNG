package dev.rmng.watch.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull

/** One event of GET /api/watch/events. */
sealed interface WatchEvent {
    /** The default event. [json] is the raw data, for the cache and the `/rmng/summary` item. */
    data class Summary(val summary: WatchSummary, val json: String) : WatchEvent
    data class Attention(val event: AttentionEvent) : WatchEvent
    data class Brief(val brief: AttentionBrief) : WatchEvent
    data object Ping : WatchEvent
}

/** One event of GET /api/hosts/:id/sessions/:sid/events. */
sealed interface SessionEvent {
    /** The default event: the session and its backfilled tail. */
    data class Snapshot(val detail: SessionDetail) : SessionEvent
    data class Record(val rec: Rec) : SessionEvent
    data class Session(val session: AgentSession) : SessionEvent
    data object Ping : SessionEvent
    /** The session died. The server ends the stream after it. */
    data object Gone : SessionEvent
}

/** Null for an event this client does not know, and for comments. Throws on bad JSON. */
fun SseEvent.toWatchEvent(): WatchEvent? = when (event) {
    SseEvent.MESSAGE -> WatchEvent.Summary(RmngJson.decodeFromString(WatchSummary.serializer(), data), data)
    "attention" -> WatchEvent.Attention(RmngJson.decodeFromString(AttentionEvent.serializer(), data))
    "brief" -> WatchEvent.Brief(RmngJson.decodeFromString(AttentionBrief.serializer(), data))
    "ping" -> WatchEvent.Ping
    else -> null
}

/** Null for an event this client does not know, and for comments. Throws on bad JSON. */
fun SseEvent.toSessionEvent(): SessionEvent? = when (event) {
    SseEvent.MESSAGE -> SessionEvent.Snapshot(RmngJson.decodeFromString(SessionDetail.serializer(), data))
    "record" -> SessionEvent.Record(RmngJson.decodeFromString(Rec.serializer(), data))
    "session" -> SessionEvent.Session(RmngJson.decodeFromString(AgentSession.serializer(), data))
    "ping" -> SessionEvent.Ping
    "gone" -> SessionEvent.Gone
    else -> null
}

/** The snapshot of a default event of GET /api/chat/:id/events, null for `ping` and others. */
fun SseEvent.toChatSnapshot(): ChatSnapshot? =
    if (isDefault) RmngJson.decodeFromString(ChatSnapshot.serializer(), data) else null

fun Flow<SseEvent>.asWatchEvents(): Flow<WatchEvent> = mapNotNull { it.toWatchEvent() }
fun Flow<SseEvent>.asSessionEvents(): Flow<SessionEvent> = mapNotNull { it.toSessionEvent() }
fun Flow<SseEvent>.asChatSnapshots(): Flow<ChatSnapshot> = mapNotNull { it.toChatSnapshot() }

/**
 * A session screen's state built from its event stream: start from [EMPTY] (or a GET), then
 * [apply] each event. Keeps the newest [maxRecords] records.
 */
data class SessionView(
    val session: AgentSession?,
    val records: List<Rec>,
    val gone: Boolean = false,
    val maxRecords: Int = DEFAULT_MAX_RECORDS,
) {
    fun apply(event: SessionEvent): SessionView = when (event) {
        is SessionEvent.Snapshot -> copy(session = event.detail.session, records = event.detail.records.takeLast(maxRecords), gone = false)
        is SessionEvent.Record -> copy(records = (records + event.rec).takeLast(maxRecords))
        is SessionEvent.Session -> copy(session = event.session)
        SessionEvent.Gone -> copy(gone = true)
        SessionEvent.Ping -> this
    }

    /** The newest assistant record, for read aloud. Subagent records are skipped. */
    fun lastAssistant(): Rec? = records.lastOrNull { it.k == RecKind.ASSISTANT && !it.sc }

    companion object {
        const val DEFAULT_MAX_RECORDS = 200
        val EMPTY = SessionView(null, emptyList())
    }
}
