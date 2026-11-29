package dev.rmng.watch.shared

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RelayTest {
    private fun obj(bytes: ByteArray): JsonObject = Json.parseToJsonElement(bytes.decodeToString()).jsonObject

    @Test
    fun requestWireShape() {
        val get = obj(RelayCodec.encodeRequest(RelayRequest("GET", "/api/watch")))
        assertEquals(setOf("method", "path"), get.keys)
        assertEquals("GET", get["method"]!!.jsonPrimitive.content)

        val post = RelayRequest("POST", "/api/chat/c1", """{"text":"hi"}""")
        val o = obj(RelayCodec.encodeRequest(post))
        assertEquals("""{"text":"hi"}""", o["body"]!!.jsonPrimitive.content)
        assertEquals(post, RelayCodec.decodeRequest(RelayCodec.encodeRequest(post)))
    }

    @Test
    fun textReplyTravelsAsBody() {
        val json = Fixtures.text("watch_summary.json")
        val r = RelayCodec.responseOf(200, "application/json", json.encodeToByteArray())
        assertEquals(json, r.body)
        assertNull(r.bodyB64)
        val o = obj(RelayCodec.encodeResponse(r))
        assertEquals(setOf("status", "type", "body"), o.keys)
        val back = RelayCodec.decodeResponse(RelayCodec.encodeCapped(r)).toTransportResponse()
        assertEquals(200, back.status)
        assertEquals(json, back.text())
    }

    @Test
    fun binaryReplyTravelsAsBase64() {
        val jpeg = ByteArray(5000) { (it * 31 + 7).toByte() }.also {
            it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte()
        }
        val r = RelayCodec.responseOf(200, "image/jpeg", jpeg)
        assertNull(r.body)
        assertArrayEquals(jpeg, Base64.getDecoder().decode(r.bodyB64))
        val back = RelayCodec.decodeResponse(RelayCodec.encodeCapped(r)).toTransportResponse()
        assertEquals("image/jpeg", back.contentType)
        assertArrayEquals(jpeg, back.body)
    }

    @Test
    fun emptyReplyHasNoBody() {
        val r = RelayCodec.responseOf(204, null, ByteArray(0))
        assertEquals(setOf("status"), obj(RelayCodec.encodeResponse(r)).keys)
        assertEquals(0, r.toTransportResponse().body.size)
        assertTrue(r.toTransportResponse().ok)
    }

    @Test
    fun oversizeReplyKeepsItsStatusAndDropsItsBody() {
        val big = ByteArray(80_000) { 1 } // base64 grows it past the cap
        val bytes = RelayCodec.encodeCapped(RelayCodec.responseOf(200, "image/jpeg", big))
        assertTrue(bytes.size < RelayCodec.MAX_REPLY_BYTES)
        val r = RelayCodec.decodeResponse(bytes).toTransportResponse()
        assertEquals(200, r.status)
        assertEquals("image/jpeg", r.contentType)
        assertTrue(r.truncated)
        assertEquals(0, r.body.size)
    }

    @Test
    fun aTruncatedReplyFailsOnlyACallThatReadsItsBody() = runBlocking {
        val state = "{\"hosts\":[" + "\"x\",".repeat(30_000) + "\"y\"]}"
        val server = object : Transport {
            override suspend fun request(method: String, path: String, body: String?): TransportResponse =
                TransportResponse(200, "application/json", state.encodeToByteArray())

            override fun stream(path: String): Flow<String> = flow { }
        }
        val api = RmngApiClient(RelayTransport(LoopLink(RelayServer(server))))
        // POST /api/activate answers with the whole control state, which nobody reads.
        api.activate("c1")
        try {
            api.summary()
            fail("expected the IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("too large"))
        }
    }

    @Test
    fun aServerTimeoutBecomes504() = runBlocking {
        val slow = object : Transport {
            override suspend fun request(method: String, path: String, body: String?): TransportResponse =
                throw java.io.InterruptedIOException("timeout")

            override fun stream(path: String): Flow<String> = flow { }
        }
        val r = RelayCodec.decodeResponse(RelayServer(slow).answer(RelayCodec.encodeRequest(RelayRequest("POST", "/api/chat/c1", "{}"))))
        assertEquals(RelayCodec.STATUS_RELAY_TIMEOUT, r.status)

        val unreachable = object : Transport {
            override suspend fun request(method: String, path: String, body: String?): TransportResponse =
                throw java.net.SocketTimeoutException("failed to connect to box/100.64.0.1 (port 443) after 10000ms")

            override fun stream(path: String): Flow<String> = flow { }
        }
        val c = RelayCodec.decodeResponse(RelayServer(unreachable).answer(RelayCodec.encodeRequest(RelayRequest("POST", "/api/chat/c1", "{}"))))
        assertEquals(RelayCodec.STATUS_RELAY_ERROR, c.status)
    }

    @Test
    fun textTypes() {
        assertTrue(RelayCodec.isTextType("application/json"))
        assertTrue(RelayCodec.isTextType("application/json; charset=utf-8"))
        assertTrue(RelayCodec.isTextType("text/plain;charset=utf-8"))
        assertTrue(RelayCodec.isTextType("text/event-stream"))
        assertTrue(RelayCodec.isTextType("application/problem+json"))
        assertTrue(RelayCodec.isTextType(null))
        assertFalse(RelayCodec.isTextType("image/jpeg"))
        assertFalse(RelayCodec.isTextType("application/octet-stream"))
    }

    @Test
    fun channelPaths() {
        assertEquals("/rmng/sse/api/watch/events", RelayPaths.sseChannel("/api/watch/events"))
        assertEquals("/api/hosts/c1/sessions/s1/events?tail=40&full=0",
            RelayPaths.apiPathOfChannel("/rmng/sse/api/hosts/c1/sessions/s1/events?tail=40&full=0"))
        assertNull(RelayPaths.apiPathOfChannel("/rmng/http"))
        assertNull(RelayPaths.apiPathOfChannel("/rmng/ssex/api"))
    }

    /** A fake server behind the phone: answers requests and streams fixtures. */
    private class FakeServer : Transport {
        val seen = mutableListOf<Triple<String, String, String?>>()
        override suspend fun request(method: String, path: String, body: String?): TransportResponse {
            seen.add(Triple(method, path, body))
            return when {
                path == "/api/watch" -> TransportResponse(200, "application/json", Fixtures.text("watch_summary.json").encodeToByteArray())
                path.endsWith("/screenshot.jpg?monitor=0&w=456&h=456") -> TransportResponse(200, "image/jpeg", byteArrayOf(-1, -40, 1, 2, 3))
                path.endsWith("/message") -> TransportResponse(200, "application/json", """{"ok":true,"via":"socket"}""".encodeToByteArray())
                path == "/api/boom" -> throw IOException("connection refused")
                else -> TransportResponse(404, "text/plain", "no route".encodeToByteArray())
            }
        }

        override fun stream(path: String): Flow<String> = when (path) {
            "/api/watch/events" -> Fixtures.sseLines("watch_events.sse").asFlow()
            "/api/hosts/gone/sessions/x/events?tail=40&full=0" -> flow { throw RmngHttpException(404, "unknown session", path) }
            else -> flow { throw IOException("reset") }
        }
    }

    /** The watch side of the link, wired straight to a phone-side [RelayServer]. */
    private class LoopLink(private val phone: RelayServer) : RelayLink {
        var lastPath: String? = null
        override suspend fun sendRequest(path: String, data: ByteArray): ByteArray {
            assertEquals(RelayPaths.HTTP, path)
            return phone.answer(data)
        }

        override suspend fun openChannel(path: String): InputStream {
            lastPath = path
            val out = ByteArrayOutputStream()
            phone.pipe(path, out)
            return out.toByteArray().inputStream()
        }
    }

    @Test
    fun apiOverRelayLoop() = runBlocking {
        val server = FakeServer()
        val link = LoopLink(RelayServer(server))
        val api = RmngApiClient(RelayTransport(link))

        assertEquals(7, api.summary().clones.size)
        assertArrayEquals(byteArrayOf(-1, -40, 1, 2, 3), api.screenshot("c1", 456, 456))
        assertEquals(SendResult(true, SendVia.SOCKET), api.sendToSession("c1", "s1", "continue", now = true))
        assertEquals(Triple("POST", "/api/hosts/c1/sessions/s1/message", """{"text":"continue","priority":"now"}"""), server.seen.last())

        val evs = api.summaryEvents().asWatchEvents().toList()
        assertEquals("/rmng/sse/api/watch/events", link.lastPath)
        assertEquals(4, evs.size)
        assertTrue(evs[2] is WatchEvent.Attention)

        try {
            api.sessions("missing")
            fail("expected 404")
        } catch (e: RmngHttpException) {
            assertEquals(404, e.status)
            assertEquals("no route", e.body)
        }
    }

    @Test
    fun relayReportsServerFailures() = runBlocking {
        val phone = RelayServer(FakeServer())
        val r = RelayCodec.decodeResponse(phone.answer(RelayCodec.encodeRequest(RelayRequest("GET", "/api/boom"))))
        assertEquals(502, r.status)
        assertEquals("relay: connection refused", r.body)

        val bad = RelayCodec.decodeResponse(phone.answer("not json".encodeToByteArray()))
        assertEquals(502, bad.status)
    }

    @Test
    fun relayStreamRefusalBecomesException() = runBlocking {
        val api = RmngApiClient(RelayTransport(LoopLink(RelayServer(FakeServer()))))
        try {
            api.sessionEvents("gone", "x").toList()
            fail("expected 404")
        } catch (e: RmngHttpException) {
            assertEquals(404, e.status)
            assertEquals("unknown session", e.body)
        }
        // A network error upstream ends the stream with no events.
        assertEquals(emptyList<SseEvent>(), api.chatEvents("c1").toList())
    }

    /** One event, then blocks until closed, like a quiet Data Layer channel. */
    private class QuietChannel(first: String) : InputStream() {
        private val queue = LinkedBlockingQueue<Int>().apply { first.encodeToByteArray().forEach { add(it.toInt() and 0xFF) } }
        @Volatile var closed = false
        override fun read(): Int {
            val b = queue.take()
            return if (b < 0) -1 else b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val first = read()
            if (first < 0) return -1
            b[off] = first.toByte()
            var n = 1
            while (n < len) {
                val next = queue.peek() ?: break
                if (next < 0) break
                b[off + n++] = queue.take().toByte()
            }
            return n
        }

        override fun close() {
            closed = true
            queue.add(-1)
        }
    }

    @Test
    fun cancellingARelayStreamClosesTheChannel() = runBlocking {
        val channel = QuietChannel("event: ping\ndata: {}\n\n")
        val link = object : RelayLink {
            override suspend fun sendRequest(path: String, data: ByteArray): ByteArray = error("unused")
            override suspend fun openChannel(path: String): InputStream = channel
        }
        val evs = withTimeout(5_000) { RelayTransport(link).stream("/api/watch/events").sseEvents().take(1).toList() }
        assertEquals("ping", evs.single().event)
        assertTrue(channel.closed)
    }

    @Test
    fun aSilentRelayStreamFailsAndClosesTheChannel() = runBlocking {
        val channel = QuietChannel("event: ping\ndata: {}\n\n")
        val link = object : RelayLink {
            override suspend fun sendRequest(path: String, data: ByteArray): ByteArray = error("unused")
            override suspend fun openChannel(path: String): InputStream = channel
        }
        val lines = mutableListOf<String>()
        try {
            withTimeout(5_000) { RelayTransport(link, idleTimeoutMs = 300).stream("/api/watch/events").collect { lines.add(it) } }
            fail("expected the stream to fail")
        } catch (e: StreamIdleException) {
            assertEquals("/api/watch/events", e.path)
        }
        assertEquals(listOf("event: ping", "data: {}", ""), lines)
        assertTrue(channel.closed)
    }

    @Test
    fun aStreamCancelledBeforeItsReaderStartsStillClosesTheChannel() = runBlocking {
        val closed = AtomicInteger()
        var pending: Continuation<Unit>? = null
        val opening = CompletableDeferred<Unit>()
        val lines = blockingLines(
            onCancel = { _: String -> closed.incrementAndGet() },
            // An open that completes although its caller was cancelled, as a Data Layer open does.
            open = {
                suspendCoroutine<Unit> { pending = it; opening.complete(Unit) }
                "channel"
            },
            // Unconfined: the reader of a cancelled flow completes before the flow's cleanup runs.
            readOn = Dispatchers.Unconfined,
        ) { _, _ -> fail("a cancelled stream must not read") }
        val collector = launch { lines.collect {} }
        opening.await()
        collector.cancel()
        pending!!.resume(Unit)
        collector.join()
        assertEquals(1, closed.get())
    }

    @Test
    fun pipeRejectsNonRelayChannel() = runBlocking {
        val out = ByteArrayOutputStream()
        RelayServer(FakeServer()).pipe("/rmng/http", out)
        assertTrue(out.toString().startsWith("event: ${RelayPaths.ERROR_EVENT}\n"))
    }
}
