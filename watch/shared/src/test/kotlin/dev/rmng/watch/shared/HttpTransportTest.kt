package dev.rmng.watch.shared

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class HttpTransportTest {
    private lateinit var server: MockWebServer
    private lateinit var transport: HttpTransport

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
        transport = HttpTransport(server.url("/").toString())
    }

    @After
    fun stop() {
        server.close()
    }

    @Test
    fun baseUrlLosesTrailingSlash() {
        assertTrue(!transport.baseUrl.endsWith("/"))
    }

    @Test
    fun getAndPost() = runBlocking {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(Fixtures.text("watch_summary.json")).build())
        server.enqueue(MockResponse.Builder().code(204).build())
        val api = RmngApiClient(transport)

        assertEquals(7, api.summary().clones.size)
        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/api/watch", get.target)

        api.mute("c1", true)
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("/api/clones/c1/mute", post.target)
        assertEquals("""{"muted":true}""", post.body!!.utf8())
        assertTrue(post.headers["Content-Type"]!!.startsWith("application/json"))
    }

    @Test
    fun postWithoutBodySendsEmptyBody() = runBlocking {
        server.enqueue(MockResponse.Builder().code(204).build())
        RmngApiClient(transport).seen("c1")
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals(0L, req.bodySize)
    }

    @Test
    fun binaryBody() = runBlocking {
        val jpeg = byteArrayOf(-1, -40, -1, -32, 0, 16)
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "image/jpeg").body(Buffer().write(jpeg)).build())
        val res = transport.request("GET", "/api/hosts/c1/screenshot.jpg?monitor=0&w=456&h=456")
        assertEquals("image/jpeg", res.contentType)
        assertTrue(jpeg.contentEquals(res.body))
    }

    @Test
    fun streamEmitsLinesAndEvents() = runBlocking {
        server.enqueue(
            MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
                .chunkedBody(Fixtures.text("session_events.sse"), 64).build(),
        )
        val evs = RmngApiClient(transport).sessionEvents("c1", "s1").asSessionEvents().toList()
        assertEquals("/api/hosts/c1/sessions/s1/events?tail=40&full=0", server.takeRequest().target)
        assertTrue(evs.first() is SessionEvent.Snapshot)
        assertEquals(SessionEvent.Gone, evs.last())
    }

    @Test
    fun streamRefusalThrows() = runBlocking {
        server.enqueue(MockResponse.Builder().code(409).body("archived").build())
        try {
            transport.stream("/api/watch/events").toList()
            fail("expected 409")
        } catch (e: RmngHttpException) {
            assertEquals(409, e.status)
            assertEquals("archived", e.body)
        }
    }

    @Test
    fun pipeCopiesRawBytes() = runBlocking {
        val body = Fixtures.text("watch_events.sse")
        server.enqueue(MockResponse.Builder().code(200).chunkedBody(body, 100).build())
        val out = ByteArrayOutputStream()
        RelayServer(transport).pipe("/rmng/sse/api/watch/events", out)
        assertEquals("/api/watch/events", server.takeRequest().target)
        assertEquals(body, out.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun cancellingAStreamClosesTheConnection() = runBlocking {
        // One event, then a stall far longer than the test allows.
        val first = "event: ping\ndata: {}\n\n"
        server.enqueue(
            MockResponse.Builder().code(200).body(first + ":".repeat(4000))
                .throttleBody(first.length.toLong(), 30, TimeUnit.SECONDS).build(),
        )
        val started = System.nanoTime()
        val evs = withTimeout(10_000) { transport.stream("/api/watch/events").sseEvents().take(1).toList() }
        assertEquals("ping", evs.single().event)
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 5_000_000_000L)
    }

    @Test
    fun cancellingAPipeClosesTheConnection() = runBlocking {
        val first = "event: ping\ndata: {}\n\n"
        server.enqueue(
            MockResponse.Builder().code(200).body(first + ":".repeat(4000))
                .throttleBody(first.length.toLong(), 30, TimeUnit.SECONDS).build(),
        )
        val out = ByteArrayOutputStream()
        val started = System.nanoTime()
        val job = launch { transport.pipe("/api/watch/events", out) }
        while (out.size() < first.length) delay(20)
        job.cancelAndJoin()
        assertEquals(first, out.toString(Charsets.UTF_8.name()))
        assertTrue(System.nanoTime() - started < 5_000_000_000L)
    }

    @Test
    fun reconnectingResubscribesWithBackoff() = runTest {
        var attempts = 0
        val errors = mutableListOf<Throwable?>()
        val upstream: Flow<Int> = flow {
            attempts++
            if (attempts == 2) throw IOException("drop")
            emit(attempts)
        }
        val got = upstream.reconnecting(onError = { errors.add(it) }).take(3).toList()
        assertEquals(listOf(1, 3, 4), got)
        assertEquals(null, errors[0])
        assertTrue(errors[1] is IOException)
    }
}
