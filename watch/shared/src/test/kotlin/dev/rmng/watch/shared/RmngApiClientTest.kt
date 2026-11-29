package dev.rmng.watch.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class RmngApiClientTest {
    private class Recorder(var reply: TransportResponse = TransportResponse(204, null, ByteArray(0))) : Transport {
        val calls = mutableListOf<String>()
        val streams = mutableListOf<String>()
        override suspend fun request(method: String, path: String, body: String?): TransportResponse {
            calls.add(if (body == null) "$method $path" else "$method $path $body")
            return reply
        }

        override fun stream(path: String): Flow<String> {
            streams.add(path)
            return emptyFlow()
        }
    }

    private fun json(s: String) = TransportResponse(200, "application/json", s.encodeToByteArray())

    @Test
    fun aReplyTheRelayLeftOutForSizeIsTyped() = runBlocking {
        val t = Recorder(TransportResponse(200, "image/jpeg", ByteArray(0), truncated = true))
        val api = RmngApiClient(t)
        try {
            api.screenshot("c1", 456, 408)
            fail("a truncated screenshot must not read as an image")
        } catch (e: ReplyTooLargeException) {
            assertEquals("/api/hosts/c1/screenshot.jpg?monitor=0&w=456&h=408", e.path)
        }
        // A call that needs no body still succeeds on a truncated reply.
        api.activate("c1")
    }

    @Test
    fun everyCallHitsItsRoute() = runBlocking {
        val t = Recorder()
        val api = RmngApiClient(t)

        api.sendKeys("c1", "s1", listOf("1", "Enter"))
        api.sendChat("c1", "status?")
        api.abortChat("c1")
        api.seen("c1")
        api.mute("c1", true)
        api.mute("c1", false)
        api.activate("c1")
        api.screenshot("c1", 456, 408)
        api.screenshot("c1", 200, 200, monitor = 1)

        t.reply = json("""{"ok":true,"via":"tmux"}""")
        assertEquals(SendResult(true, SendVia.TMUX), api.sendToSession("c1", "s1", "yes, go ahead"))

        t.reply = json(Fixtures.text("sessions.json"))
        assertEquals(5, api.sessions("c1").size)
        t.reply = json(Fixtures.text("session_detail.json"))
        assertEquals(9, api.session("c1", "s1").records.size)
        api.session("c1", "s1", tail = 10, full = true)
        t.reply = json(Fixtures.text("chat_snapshot.json"))
        api.chat("c1")
        api.chat("c1", tail = 3)
        t.reply = json(Fixtures.text("watch_summary.json"))
        api.summary()

        assertEquals(
            listOf(
                """POST /api/hosts/c1/sessions/s1/keys {"keys":["1","Enter"]}""",
                """POST /api/chat/c1 {"text":"status?"}""",
                "POST /api/chat/c1/abort",
                "POST /api/hosts/c1/seen",
                """POST /api/clones/c1/mute {"muted":true}""",
                """POST /api/clones/c1/mute {"muted":false}""",
                """POST /api/activate {"id":"c1"}""",
                "GET /api/hosts/c1/screenshot.jpg?monitor=0&w=456&h=408",
                "GET /api/hosts/c1/screenshot.jpg?monitor=1&w=200&h=200",
                """POST /api/hosts/c1/sessions/s1/message {"text":"yes, go ahead","priority":"next"}""",
                "GET /api/hosts/c1/sessions",
                "GET /api/hosts/c1/sessions/s1?tail=40&full=0",
                "GET /api/hosts/c1/sessions/s1?tail=10&full=1",
                "GET /api/chat/c1",
                "GET /api/chat/c1?tail=3",
                "GET /api/watch",
            ),
            t.calls,
        )
    }

    @Test
    fun streamsUseTheirRoutes() {
        val t = Recorder()
        val api = RmngApiClient(t)
        api.summaryEvents()
        api.sessionEvents("c1", "s1")
        api.sessionEvents("c1", "s1", tail = 5, full = true)
        api.chatEvents("c1")
        api.chatEvents("c1", tail = 3)
        assertEquals(
            listOf(
                "/api/watch/events",
                "/api/hosts/c1/sessions/s1/events?tail=40&full=0",
                "/api/hosts/c1/sessions/s1/events?tail=5&full=1",
                "/api/chat/c1/events",
                "/api/chat/c1/events?tail=3",
            ),
            t.streams,
        )
    }

    @Test
    fun pathSegmentsAreEncoded() = runBlocking {
        val t = Recorder()
        RmngApiClient(t).seen("a b/c")
        assertEquals("POST /api/hosts/a%20b%2Fc/seen", t.calls.single())
    }

    @Test
    fun non2xxThrows() = runBlocking {
        val t = Recorder(TransportResponse(409, "text/plain", "session cannot take messages".encodeToByteArray()))
        try {
            RmngApiClient(t).sendToSession("c1", "s1", "hi")
            fail("expected 409")
        } catch (e: RmngHttpException) {
            assertEquals(409, e.status)
            assertEquals("session cannot take messages", e.body)
            assertEquals("/api/hosts/c1/sessions/s1/message", e.path)
        }
    }
}
