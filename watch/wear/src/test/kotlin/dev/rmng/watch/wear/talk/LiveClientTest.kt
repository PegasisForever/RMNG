package dev.rmng.watch.wear.talk

import dev.rmng.watch.shared.VoiceSession
import dev.rmng.watch.shared.VoiceState
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveClientTest {
    private class FakeSocket(val url: String, val listener: LiveSocketListener) : LiveSocket {
        val sent = mutableListOf<String>()
        var queue = 0L
        var closedWith: Int? = null
        var cancelled = false
        override fun send(text: String): Boolean {
            if (closedWith != null || cancelled) return false
            sent += text
            return true
        }
        override fun queueSize() = queue
        override fun close(code: Int, reason: String): Boolean {
            closedWith = code
            return true
        }
        override fun cancel() {
            cancelled = true
        }

        fun open() = listener.onOpen()
        fun server(json: String) = listener.onMessage(json)
        fun drop() = listener.onFailure(IOException("connection reset"))

        /** The setup this socket sent: its resumption handle, or null for a fresh session. */
        fun setupHandle(): String? {
            val setup = Json.parseToJsonElement(sent.first()).jsonObject["setup"]!!.jsonObject
            return (setup["sessionResumption"] as JsonObject)["handle"]?.toString()?.trim('"')
        }

        fun texts(): List<String> = sent.filter { it.startsWith("{\"clientContent\"") }
    }

    private class FakeConnector : LiveConnector {
        val sockets = mutableListOf<FakeSocket>()
        override fun connect(url: String, listener: LiveSocketListener): LiveSocket = FakeSocket(url, listener).also { sockets += it }
        val last get() = sockets.last()
    }

    private fun voice(token: String, expiresAt: String = "1970-01-01T00:30:00Z") = VoiceSession(
        token = token,
        wsUrl = "wss://example/BidiGenerateContentConstrained",
        model = "models/gemini-4-live",
        expiresAt = expiresAt,
        vocabulary = listOf("Postgres"),
        opening = "[watch] Start.",
        state = VoiceState(),
    )

    private class Harness(val scope: TestScope) {
        val connector = FakeConnector()
        var minted = 0
        var mintError: Exception? = null
        val client = LiveClient(
            connector,
            scope.backgroundScope,
            mint = {
                mintError?.let { throw it }
                minted++
                VoiceSession(
                    token = "auth_tokens/t${minted + 1}", wsUrl = "wss://example/BidiGenerateContentConstrained",
                    model = "models/gemini-4-live", expiresAt = "1970-01-01T01:00:00Z", opening = "[watch] Start.", state = VoiceState(),
                )
            },
            clock = { scope.testScheduler.currentTime },
        )
        val events = mutableListOf<LiveEvent>()

        fun start(first: VoiceSession) {
            scope.backgroundScope.launch { client.events.collect { events += it } }
            client.start(first)
            scope.runCurrent()
        }

        /** Opens the newest socket and completes its setup. */
        fun ready() {
            connector.last.open()
            scope.runCurrent()
            connector.last.server("""{"setupComplete":{}}""")
            scope.runCurrent()
        }

        fun server(json: String) {
            connector.last.server(json)
            scope.runCurrent()
        }
    }

    @Test
    fun aCallOpensWithTheTokenThenSendsTheSetupAndTheOpeningOnce() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/a b"))
        val s = h.connector.last
        assertEquals("wss://example/BidiGenerateContentConstrained?access_token=auth_tokens%2Fa+b", s.url)
        assertEquals(LiveClient.State.Connecting(resume = false), h.client.state.value)
        h.ready()
        assertEquals(LiveClient.State.Ready(resumed = false), h.client.state.value)
        assertNull(s.setupHandle())
        assertEquals(listOf(LiveProtocol.clientContent("[watch] Start.", true)), s.texts())
        h.server("""{"serverContent":{"outputTranscription":{"text":"Hi."},"turnComplete":true}}""")
        assertEquals(listOf(LiveEvent.OutputTranscript("Hi."), LiveEvent.TurnComplete), h.events)
        h.client.close()
    }

    @Test
    fun goAwayWhileIdleResumesOnTheNewestResumableHandleWithTheSameToken() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        h.ready()
        h.server("""{"sessionResumptionUpdate":{"newHandle":"h1","resumable":true}}""")
        // Not resumable: the handle stays h1.
        h.server("""{"sessionResumptionUpdate":{"newHandle":"","resumable":false}}""")
        val first = h.connector.last
        h.server("""{"goAway":{"timeLeft":"10s"}}""")
        assertEquals(1000, first.closedWith)
        assertEquals(2, h.connector.sockets.size)
        assertTrue(h.connector.last.url.endsWith("access_token=auth_tokens%2Ft1"))
        assertEquals(0, h.minted)
        h.ready()
        assertEquals("h1", h.connector.last.setupHandle())
        assertEquals(LiveClient.State.Ready(resumed = true), h.client.state.value)
        // A resumed session is not briefed again.
        assertTrue(h.connector.last.texts().isEmpty())
        // The old socket's late close is ignored.
        first.listener.onClosed(1000, "bye")
        runCurrent()
        assertEquals(LiveClient.State.Ready(resumed = true), h.client.state.value)
        h.client.close()
    }

    @Test
    fun goAwayDuringATurnWaitsForTheTurnOrTheDeadline() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        h.ready()
        h.server("""{"sessionResumptionUpdate":{"newHandle":"h1","resumable":true}}""")
        h.server("""{"serverContent":{"outputTranscription":{"text":"So the"}}}""")
        h.server("""{"goAway":{"timeLeft":"5s"}}""")
        assertEquals(1, h.connector.sockets.size)
        h.server("""{"serverContent":{"turnComplete":true}}""")
        assertEquals(2, h.connector.sockets.size)
        h.ready()

        // A turn that does not end moves at the deadline less the margin.
        h.server("""{"serverContent":{"outputTranscription":{"text":"Still"}}}""")
        h.server("""{"goAway":{"timeLeft":"5s"}}""")
        advanceTimeBy(3_900)
        runCurrent()
        assertEquals(2, h.connector.sockets.size)
        advanceTimeBy(200)
        runCurrent()
        assertEquals(3, h.connector.sockets.size)
        h.client.close()
    }

    @Test
    fun aDropWithoutAHandleStartsFreshOnANewToken() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        h.ready()
        h.connector.last.drop()
        runCurrent()
        assertEquals(LiveClient.State.Reconnecting("connection reset"), h.client.state.value)
        advanceTimeBy(600)
        runCurrent()
        assertEquals(1, h.minted)
        assertTrue(h.connector.last.url.endsWith("auth_tokens%2Ft2"))
        h.ready()
        assertNull(h.connector.last.setupHandle())
        assertEquals(LiveClient.State.Ready(resumed = false), h.client.state.value)
        assertEquals(listOf(LiveProtocol.clientContent("[watch] Start.", true)), h.connector.last.texts())
        h.client.close()
    }

    @Test
    fun aResumeThatFailsFallsBackToAFreshStart() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        h.ready()
        h.server("""{"sessionResumptionUpdate":{"newHandle":"h1","resumable":true}}""")
        h.connector.last.drop()
        advanceTimeBy(600)
        runCurrent()
        // Resumes on the same token first.
        h.connector.last.open()
        runCurrent()
        assertEquals("h1", h.connector.last.setupHandle())
        h.connector.last.listener.onClosed(1008, "session not found")
        advanceTimeBy(1_100)
        runCurrent()
        assertNull(h.client.handle)
        assertEquals(1, h.minted)
        h.ready()
        assertNull(h.connector.last.setupHandle())
        h.client.close()
    }

    @Test
    fun theTokenIsRenewedBeforeItExpiresAndTheSessionResumesOnIt() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1", expiresAt = "1970-01-01T00:30:00Z"))
        h.ready()
        h.server("""{"sessionResumptionUpdate":{"newHandle":"h9","resumable":true}}""")
        advanceTimeBy(24 * 60_000L)
        runCurrent()
        assertEquals(0, h.minted)
        advanceTimeBy(60_001)
        runCurrent()
        assertEquals(1, h.minted)
        assertTrue(h.connector.last.url.endsWith("auth_tokens%2Ft2"))
        h.connector.last.open()
        runCurrent()
        assertEquals("h9", h.connector.last.setupHandle())
        h.client.close()
    }

    @Test
    fun aSlowLinkIsReportedAndAStalledOneDropsAudio() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        assertFalse("no live socket before the setup completes", h.client.sendAudio("frame"))
        h.ready()
        val s = h.connector.last
        assertTrue(h.client.sendAudio("frame"))
        assertEquals(LiveClient.Link.NORMAL, h.client.link.value)
        // 600 ms of 16 kHz audio as base64: 600 * 32 * 4 / 3 bytes.
        s.queue = 600L * 32 * 4 / 3
        assertTrue(h.client.sendAudio("frame"))
        assertEquals(LiveClient.Link.SLOW, h.client.link.value)
        s.queue = 2_100L * 32 * 4 / 3
        assertFalse(h.client.sendAudio("frame"))
        assertEquals(LiveClient.Link.STALLED, h.client.link.value)
        s.queue = 400L * 32 * 4 / 3
        assertTrue(h.client.sendAudio("frame"))
        assertEquals(LiveClient.Link.SLOW, h.client.link.value)
        s.queue = 0
        assertTrue(h.client.sendAudio("frame"))
        assertEquals(LiveClient.Link.NORMAL, h.client.link.value)
        assertEquals(4, h.client.framesSent.get())
        assertEquals(2, h.client.framesDropped.get())
        assertEquals(2_100L * 32 * 4 / 3, h.client.maxQueueBytes.get())
        h.client.close()
    }

    @Test
    fun closeReleasesTheSocketAndNothingReconnects() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        h.ready()
        val s = h.connector.last
        h.client.close()
        assertEquals(1000, s.closedWith)
        assertTrue(s.cancelled)
        s.drop()
        advanceTimeBy(60 * 60_000L)
        runCurrent()
        assertEquals(1, h.connector.sockets.size)
        assertEquals(LiveClient.State.Closed(null), h.client.state.value)
        assertFalse(h.client.sendText("x", true))
        assertEquals(emptyList<LiveEvent>(), h.client.events.toList())
    }

    @Test
    fun repeatedFailuresEndTheCallWithTheReason() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        repeat(4) {
            h.connector.last.drop()
            advanceTimeBy(2_100)
            runCurrent()
        }
        assertEquals(LiveClient.State.Closed("Connection lost: connection reset"), h.client.state.value)
        assertEquals(4, h.connector.sockets.size)
    }

    @Test
    fun aServerThatClosesRightAfterTheSetupStillEndsTheCall() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        repeat(4) {
            h.ready()
            h.connector.last.drop()
            advanceTimeBy(2_100)
            runCurrent()
        }
        assertEquals(LiveClient.State.Closed("Connection lost: connection reset"), h.client.state.value)
        assertEquals("one fresh token per reconnect, and no more", 3, h.minted)
    }

    @Test
    fun aConnectionThatStaysUpStartsTheReconnectCountOver() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        repeat(4) {
            h.ready()
            advanceTimeBy(30_001)
            runCurrent()
            h.connector.last.drop()
            advanceTimeBy(2_100)
            runCurrent()
        }
        h.ready()
        assertEquals(LiveClient.State.Ready(resumed = false), h.client.state.value)
        h.client.close()
    }

    @Test
    fun aSetupThatNeverCompletesCountsAsAFailure() = runTest {
        val h = Harness(this)
        h.start(voice("auth_tokens/t1"))
        h.connector.last.open()
        advanceTimeBy(10_001)
        runCurrent()
        assertTrue(h.connector.sockets.first().cancelled)
        assertTrue(h.client.state.value is LiveClient.State.Reconnecting)
        h.client.close()
    }
}
