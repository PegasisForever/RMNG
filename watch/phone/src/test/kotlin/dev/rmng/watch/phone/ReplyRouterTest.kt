package dev.rmng.watch.phone

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.SendResult
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.SessionsResponse
import dev.rmng.watch.shared.SseEvent
import dev.rmng.watch.shared.WatchSummary
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class ReplyRouterTest {
    private fun s(
        id: String,
        status: SessionStatus,
        since: Long? = null,
        send: SendVia? = SendVia.TMUX,
        startedAt: Long? = null,
    ) = AgentSession(id = id, agent = Agent.CLAUDE, status = status, since = since, send = send, startedAt = startedAt)

    @Test
    fun theNewestIdleSessionWins() {
        val picked = ReplyRouter.pick(
            listOf(
                s("old-idle", SessionStatus.IDLE, since = 100),
                s("new-idle", SessionStatus.IDLE, since = 300),
                s("busy", SessionStatus.BUSY, since = 400),
            ),
        )
        assertEquals("new-idle", picked?.id)
    }

    @Test
    fun aBusySessionWinsOverOneWithNoStatus() {
        val picked = ReplyRouter.pick(
            listOf(
                s("unknown", SessionStatus.UNKNOWN, since = 900),
                s("busy", SessionStatus.BUSY, since = 100),
            ),
        )
        assertEquals("busy", picked?.id)
    }

    @Test
    fun readOnlyWaitingAndShellSessionsNeverGetText() {
        val picked = ReplyRouter.pick(
            listOf(
                s("read-only", SessionStatus.IDLE, since = 900, send = null),
                s("prompt", SessionStatus.WAITING, since = 800),
                s("shell", SessionStatus.SHELL, since = 700),
            ),
        )
        assertNull(picked)
    }

    @Test
    fun aMissingSinceSortsLastThenStartedAtDecides() {
        val picked = ReplyRouter.pick(
            listOf(
                s("no-since", SessionStatus.IDLE, since = null, startedAt = 999),
                s("a", SessionStatus.IDLE, since = 5, startedAt = 1),
                s("b", SessionStatus.IDLE, since = 5, startedAt = 2),
            ),
        )
        assertEquals("b", picked?.id)
    }

    @Test
    fun theServerFixtureGoesToTheIdleSocketSession() {
        // A copy of the :shared fixture: a busy tmux session, a Codex session in a permission
        // prompt, an idle socket session, a read-only idle Cursor session, and an unknown agent.
        val json = requireNotNull(javaClass.getResource("/fixtures/sessions.json")).readText()
        val sessions = RmngJson.decodeFromString(SessionsResponse.serializer(), json).sessions
        assertEquals("b7d0e6c2-3f41-4b8a-a1d9-2e5c7f9a0b13", ReplyRouter.pick(sessions)?.id)
    }

    @Test
    fun deliverSendsToThePickedSession() = runBlocking {
        val api = FakeApi(listOf(s("idle", SessionStatus.IDLE, since = 1)))
        val target = ReplyRouter.deliver(api, "c1", "continue")
        assertEquals("idle", (target as ReplyTarget.Session).session.id)
        assertEquals(listOf("session c1 idle continue next"), api.calls)
    }

    @Test
    fun deliverFallsBackToTheHostAgentWithNoSession() = runBlocking {
        val api = FakeApi(listOf(s("prompt", SessionStatus.WAITING)))
        assertEquals(ReplyTarget.HostAgent, ReplyRouter.deliver(api, "c1", "yes"))
        assertEquals(listOf("chat c1 yes"), api.calls)
    }

    @Test
    fun deliverFallsBackWhenTheServerHasNoSessionRoutes() = runBlocking {
        val api = FakeApi(emptyList(), sessionsError = RmngHttpException(404, "not found", "/api/hosts/c1/sessions"))
        assertEquals(ReplyTarget.HostAgent, ReplyRouter.deliver(api, "c1", "stop"))
        assertEquals(listOf("chat c1 stop"), api.calls)
    }

    @Test
    fun deliverFallsBackWhenTheServerAnswers405() = runBlocking {
        val api = FakeApi(emptyList(), sessionsError = RmngHttpException(405, "method not allowed", "/api/hosts/c1/sessions"))
        assertEquals(ReplyTarget.HostAgent, ReplyRouter.deliver(api, "c1", "stop"))
    }

    @Test
    fun aClonesUnreadableSessionsFailTheReply() = runBlocking {
        // 503: the server could not read the clone. The reply must not reach the host agent in
        // place of the session that asked.
        val api = FakeApi(emptyList(), sessionsError = RmngHttpException(503, "could not read the clone", "/api/hosts/c1/sessions"))
        try {
            ReplyRouter.deliver(api, "c1", "yes")
            fail("expected the 503")
        } catch (e: RmngHttpException) {
            assertEquals(503, e.status)
        }
        assertEquals(emptyList<String>(), api.calls)
    }

    @Test
    fun deliverFallsBackWhenTheSessionStoppedTakingMessages() = runBlocking {
        val api = FakeApi(listOf(s("idle", SessionStatus.IDLE)), sendStatus = 409)
        assertEquals(ReplyTarget.HostAgent, ReplyRouter.deliver(api, "c1", "continue"))
        assertEquals(listOf("session c1 idle continue next", "chat c1 continue"), api.calls)
    }

    @Test
    fun deliverPassesOtherErrorsOn() = runBlocking {
        val api = FakeApi(listOf(s("idle", SessionStatus.IDLE)), sendStatus = 500)
        try {
            ReplyRouter.deliver(api, "c1", "continue")
            fail("expected the 500")
        } catch (e: RmngHttpException) {
            assertEquals(500, e.status)
        }
        assertEquals(listOf("session c1 idle continue next"), api.calls)
    }

    @Test
    fun deliverPassesNetworkErrorsOn() = runBlocking {
        val api = FakeApi(emptyList(), sessionsError = IOException("unreachable"))
        try {
            ReplyRouter.deliver(api, "c1", "continue")
            fail("expected the IOException")
        } catch (e: IOException) {
            assertEquals("unreachable", e.message)
        }
        assertEquals(emptyList<String>(), api.calls)
    }

    private class FakeApi(
        val list: List<AgentSession>,
        val sessionsError: Exception? = null,
        val sendStatus: Int = 200,
    ) : RmngApi {
        val calls = mutableListOf<String>()

        override suspend fun sessions(clone: String): List<AgentSession> {
            sessionsError?.let { throw it }
            return list
        }

        override suspend fun sendToSession(clone: String, sid: String, text: String, now: Boolean): SendResult {
            calls.add("session $clone $sid $text ${if (now) "now" else "next"}")
            if (sendStatus != 200) throw RmngHttpException(sendStatus, "no", "/message")
            return SendResult(true, SendVia.TMUX)
        }

        override suspend fun sendChat(clone: String, text: String) {
            calls.add("chat $clone $text")
        }

        override suspend fun summary(): WatchSummary = error("unused")
        override fun summaryEvents(): Flow<SseEvent> = emptyFlow()
        override suspend fun session(clone: String, sid: String, tail: Int, full: Boolean): SessionDetail = error("unused")
        override fun sessionEvents(clone: String, sid: String, tail: Int, full: Boolean): Flow<SseEvent> = emptyFlow()
        override suspend fun sendKeys(clone: String, sid: String, keys: List<String>) = error("unused")
        override suspend fun chat(clone: String, tail: Int?): ChatSnapshot = error("unused")
        override fun chatEvents(clone: String, tail: Int?): Flow<SseEvent> = emptyFlow()
        override suspend fun abortChat(clone: String) = error("unused")
        override suspend fun seen(clone: String) = error("unused")
        override suspend fun mute(clone: String, muted: Boolean) = error("unused")
        override suspend fun screenshot(clone: String, w: Int, h: Int, monitor: Int): ByteArray = error("unused")
        override suspend fun activate(clone: String) = error("unused")
    }
}
