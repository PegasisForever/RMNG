package dev.rmng.watch.wear.tile

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.SendResult
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SseEvent
import dev.rmng.watch.shared.WatchSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Records the two calls a Continue makes. Every other call throws. */
internal class FakeSessionsApi(
    var sessions: List<AgentSession> = emptyList(),
    var sessionsError: Exception? = null,
    var sendError: Exception? = null,
) : RmngApi {
    val sends = mutableListOf<String>()
    var lists = 0

    /** When set, a send waits for it. */
    var sendGate: CompletableDeferred<Unit>? = null

    override suspend fun sessions(clone: String): List<AgentSession> {
        lists++
        sessionsError?.let { throw it }
        return sessions
    }

    override suspend fun sendToSession(clone: String, sid: String, text: String, now: Boolean): SendResult {
        sendGate?.await()
        sends += "$clone $sid $text ${if (now) "now" else "next"}"
        sendError?.let { throw it }
        return SendResult(true, SendVia.TMUX)
    }

    override suspend fun summary(): WatchSummary = error("unused")
    override fun summaryEvents(): Flow<SseEvent> = emptyFlow()
    override suspend fun session(clone: String, sid: String, tail: Int, full: Boolean): SessionDetail = error("unused")
    override fun sessionEvents(clone: String, sid: String, tail: Int, full: Boolean): Flow<SseEvent> = emptyFlow()
    override suspend fun sendKeys(clone: String, sid: String, keys: List<String>) = error("unused")
    override suspend fun chat(clone: String, tail: Int?): ChatSnapshot = error("unused")
    override fun chatEvents(clone: String, tail: Int?): Flow<SseEvent> = emptyFlow()
    override suspend fun sendChat(clone: String, text: String) = error("unused")
    override suspend fun abortChat(clone: String) = error("unused")
    override suspend fun seen(clone: String) = error("unused")
    override suspend fun mute(clone: String, muted: Boolean) = error("unused")
    override suspend fun screenshot(clone: String, w: Int, h: Int, monitor: Int): ByteArray = error("unused")
    override suspend fun activate(clone: String) = error("unused")
}
