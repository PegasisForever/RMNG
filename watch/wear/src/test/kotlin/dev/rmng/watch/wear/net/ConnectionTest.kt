package dev.rmng.watch.wear.net

import android.net.Network
import dev.rmng.watch.shared.HttpTransport
import dev.rmng.watch.shared.RelayLink
import dev.rmng.watch.shared.RelayTransport
import dev.rmng.watch.shared.Transport
import dev.rmng.watch.wear.core.TransportMode
import dev.rmng.watch.wear.data.WearPrefs
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionTest {
    private val url = "https://box.tail1234.ts.net"
    private var prefs = WearPrefs(mode = TransportMode.DIRECT)
    private var serverUrl: String? = url
    private var now = 1_000_000L
    private var lookups = 0
    private var phoneNode: Connection.PhoneNode? = Connection.PhoneNode("n1", "Pixel 10")

    /** Wi-Fi that never comes up: each wait ends when the test says so, with no network. */
    private class SlowWifi : WifiPath {
        var waiting = 0
        var releases = 0
        var timeUp = CompletableDeferred<Unit>()

        override fun allow(on: Boolean) {}

        override suspend fun acquire(timeoutMs: Long): Network? {
            waiting++
            try {
                timeUp.await()
            } finally {
                waiting--
            }
            return null
        }

        override fun release() {
            releases++
        }
    }

    private val wifi = SlowWifi().apply { timeUp.complete(Unit) }

    private object NoLink : RelayLink {
        override suspend fun sendRequest(path: String, data: ByteArray): ByteArray = error("unused")
        override suspend fun openChannel(path: String): InputStream = error("unused")
    }

    private fun connection(w: WifiPath = wifi) = Connection(
        loadPrefs = { prefs },
        loadServerUrl = { serverUrl },
        wifi = w,
        findPhone = { lookups++; phoneNode },
        relayTo = { NoLink },
        clock = { now },
    )

    /** One call waiting for Wi-Fi does not hold up the next: each waits on its own. */
    @Test fun aCallDoesNotQueueBehindAnotherCallsWifiWait() = runTest {
        val slow = SlowWifi()
        val c = connection(slow)
        val first = async { c.transport() }
        val second = async { c.transport() }
        runCurrent()
        assertEquals(2, slow.waiting)
        slow.timeUp.complete(Unit)
        val a = first.await()
        val b = second.await()
        assertTrue(a is HttpTransport)
        // The second call finds the transport the first one made for the same URL and network.
        assertSame(a, b)
        assertEquals(LinkStatus.Direct(url, wifi = false), c.status.value)
    }

    /** A Direct call that ends its Wi-Fi wait after a later call picked the relay keeps the relay's status. */
    @Test fun aDirectCallPickedBeforeTheRelayDoesNotOverwriteItsStatus() = runTest {
        val slow = SlowWifi()
        val c = connection(slow)
        val first = async { c.transport() }
        runCurrent()
        assertEquals(1, slow.waiting)
        prefs = WearPrefs(mode = TransportMode.PHONE)
        c.reset()
        assertTrue(c.transport() is RelayTransport)
        slow.timeUp.complete(Unit)
        assertTrue(first.await() is HttpTransport)
        assertEquals(LinkStatus.Phone("Pixel 10"), c.status.value)
    }

    @Test fun directReusesItsTransportUntilTheUrlChangesOrTheAppPauses() = runTest {
        val c = connection()
        val a = c.transport()
        assertSame(a, c.transport())
        serverUrl = "https://other.tail1234.ts.net"
        val b = c.transport()
        assertNotSame(a, b)
        c.pause()
        assertNotSame(b, c.transport())
    }

    /** Wi-Fi that records what it is allowed to do. */
    private class GateWifi : WifiPath {
        val allowed = mutableListOf<Boolean>()

        override fun allow(on: Boolean) {
            allowed += on
        }

        override suspend fun acquire(timeoutMs: Long): Network? = null

        override fun release() {}
    }

    /**
     * The Continue screen starts over the app before the app stops: the app's pause leaves
     * Wi-Fi to the screen on top, and the last pause drops it.
     */
    @Test fun wifiStaysAllowedUntilTheLastActivityPauses() {
        val gate = GateWifi()
        val c = connection(gate)
        c.resume()
        c.resume()
        c.pause()
        assertEquals(listOf(true, true), gate.allowed)
        c.pause()
        assertEquals(listOf(true, true, false), gate.allowed)
        // A pause with nothing held still drops it.
        c.pause()
        assertEquals(listOf(true, true, false, false), gate.allowed)
    }

    @Test fun thePhoneAnswerIsKeptFor15SecondsOrUntilARelayCallFails() = runTest {
        prefs = WearPrefs(mode = TransportMode.AUTO)
        val c = connection()
        val relay = c.transport()
        assertTrue(relay is RelayTransport)
        assertEquals(LinkStatus.Phone("Pixel 10"), c.status.value)
        now += 10_000
        assertSame(relay, c.transport())
        assertEquals(1, lookups)
        now += 6_000
        c.transport()
        assertEquals(2, lookups)
        c.phoneFailed()
        c.transport()
        assertEquals(3, lookups)
    }

    @Test fun thePhoneRouteDropsWifiAndTheDirectTransport() = runTest {
        prefs = WearPrefs(mode = TransportMode.AUTO)
        phoneNode = null
        val c = connection()
        val direct: Transport = c.transport()
        assertTrue(direct is HttpTransport)
        // The phone comes back after the 15 s the last answer is kept.
        phoneNode = Connection.PhoneNode("n1", "Pixel 10")
        now += 16_000
        assertTrue(c.transport() is RelayTransport)
        assertEquals(1, wifi.releases)
        // Gone again: a new direct transport, not the one cached before the relay.
        phoneNode = null
        now += 16_000
        assertNotSame(direct, c.transport())
    }

    @Test fun onlyADifferentRouteMovesOpenStreams() {
        val c = connection()
        c.useRoute(listOf("AUTO", null, url))
        assertEquals(0, c.routeEpoch.value)
        c.useRoute(listOf("AUTO", null, url))
        assertEquals(0, c.routeEpoch.value)
        c.useRoute(listOf("DIRECT", null, url))
        assertEquals(1, c.routeEpoch.value)
    }
}
