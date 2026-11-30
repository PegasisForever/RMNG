package dev.rmng.watch.wear.net

import android.content.Context
import android.net.Network
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import dev.rmng.watch.shared.HttpTransport
import dev.rmng.watch.shared.RelayLink
import dev.rmng.watch.shared.RelayPaths
import dev.rmng.watch.shared.RelayTransport
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.Transport
import dev.rmng.watch.shared.TransportResponse
import dev.rmng.watch.wear.core.RouteChoice
import dev.rmng.watch.wear.core.RoutePolicy
import dev.rmng.watch.wear.core.TransportMode
import dev.rmng.watch.wear.data.WearPrefs
import dev.rmng.watch.wear.data.WearSettings
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/** Which path the app reaches the server by, for the status line. */
sealed interface LinkStatus {
    data object Unknown : LinkStatus
    data class Phone(val nodeName: String) : LinkStatus
    /** [wifi] false: Wi-Fi did not come up, so the request went over the default network. */
    data class Direct(val url: String, val wifi: Boolean) : LinkStatus
    data class Offline(val reason: String) : LinkStatus
}

/**
 * Picks the transport for each call from the transport setting (Auto, Phone relay, Direct):
 * the relay through the phone companion when it is a reachable node, else straight to the
 * server URL over Wi-Fi. Requests Wi-Fi only while some activity holds it between [resume] and
 * [pause], which each activity calls as it starts and stops: a call made outside that window
 * (a view model finishing a send) goes over the default network.
 */
class Connection internal constructor(
    private val loadPrefs: suspend () -> WearPrefs,
    private val loadServerUrl: suspend () -> String?,
    private val wifi: WifiPath,
    /** The reachable phone that runs the companion app, or null. */
    private val findPhone: suspend () -> PhoneNode?,
    private val relayTo: (nodeId: String) -> RelayLink,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, settings: WearSettings, config: ServerConfig) : this(
        loadPrefs = settings::load,
        loadServerUrl = config::load,
        wifi = WifiBinder(context.applicationContext),
        findPhone = capabilityLookup(context.applicationContext),
        relayTo = { nodeId -> DataLayerLink(context.applicationContext, nodeId) },
    )

    private val mutex = Mutex()

    private val _status = MutableStateFlow<LinkStatus>(LinkStatus.Unknown)
    val status: StateFlow<LinkStatus> = _status

    private val _routeEpoch = MutableStateFlow(0)

    /**
     * Goes up by one each time the transport setting or the server URL changes. Open streams
     * watch it ([followRoute]) and reopen on the new path.
     */
    val routeEpoch: StateFlow<Int> = _routeEpoch
    private var route: Any? = null

    private var phone: PhoneNode? = null

    // Written outside the mutex by [reset], [pause] and [phoneFailed], and read under it by
    // event streams that run on Dispatchers.Default.
    @Volatile private var phoneCheckedAt = 0L
    @Volatile private var relay: Pair<String, RelayTransport>? = null
    @Volatile private var direct: Triple<String, Network?, HttpTransport>? = null

    /**
     * The route the newest [pick] chose. A Direct call whose Wi-Fi wait ends after a newer pick
     * chose another route sets neither the status nor the cache.
     */
    private var lastChoice: RouteChoice? = null

    internal data class PhoneNode(val id: String, val name: String)

    /** The route [pick] chose: a transport to use now, or the Direct path, which waits for Wi-Fi first. */
    private sealed interface Pick {
        class Ready(val transport: Transport) : Pick
        class Direct(val url: String) : Pick
    }

    /** The transport for the next call. Throws IOException when no path is usable. */
    suspend fun transport(): Transport {
        val url = when (val pick = pick()) {
            is Pick.Ready -> return pick.transport
            is Pick.Direct -> pick.url
        }
        // The wait for Wi-Fi holds no lock: other calls go ahead, each with its own wait.
        val network = wifi.acquire(WIFI_WAIT_MS)
        return mutex.withLock {
            val cached = direct?.takeIf { it.first == url && it.second == network }?.third
            if (lastChoice != RouteChoice.Direct(url)) return@withLock cached ?: HttpTransport(url)
            _status.value = LinkStatus.Direct(url, network != null)
            cached ?: HttpTransport(url).also { direct = Triple(url, network, it) }
        }
    }

    private suspend fun pick(): Pick = mutex.withLock {
        val prefs = loadPrefs()
        val url = ServerConfig.normalizeUrl(prefs.directUrl) ?: loadServerUrl()
        val node = if (prefs.mode == TransportMode.DIRECT) null else phoneNode()
        val choice = RoutePolicy.choose(prefs.mode, node?.id, url)
        lastChoice = choice
        when (choice) {
            is RouteChoice.Phone -> {
                wifi.release()
                direct = null
                _status.value = LinkStatus.Phone(node?.name ?: "phone")
                Pick.Ready(
                    relay?.takeIf { it.first == choice.nodeId }?.second
                        ?: RelayTransport(relayTo(choice.nodeId)).also { relay = choice.nodeId to it },
                )
            }
            is RouteChoice.Direct -> Pick.Direct(choice.url)
            is RouteChoice.Unavailable -> {
                _status.value = LinkStatus.Offline(choice.reason)
                throw IOException(choice.reason)
            }
        }
    }

    /** A relay call failed: look the phone node up again on the next call. */
    fun phoneFailed() {
        phoneCheckedAt = 0L
    }

    /**
     * The path settings are now [key] (mode, Wi-Fi URL and server URL): pick the path again on
     * the next call. A key that differs from the last one also moves every open stream over.
     */
    fun useRoute(key: Any) {
        reset()
        if (route != null && route != key) _routeEpoch.value += 1
        route = key
    }

    /** Pick the path again on the next call. */
    fun reset() {
        phoneCheckedAt = 0L
        relay = null
        direct = null
    }

    /** Activities between [resume] and [pause]. */
    private var holds = 0

    /** An activity came to the foreground: Direct calls may request Wi-Fi. */
    @Synchronized
    fun resume() {
        holds++
        wifi.allow(true)
    }

    /**
     * An activity left the foreground. Once none holds it, drop the Wi-Fi request and make no
     * new one. A start of one activity over another comes before the other's stop, so counting
     * keeps Wi-Fi for the one on top.
     */
    @Synchronized
    fun pause() {
        holds = (holds - 1).coerceAtLeast(0)
        if (holds > 0) return
        wifi.allow(false)
        direct = null
    }

    private suspend fun phoneNode(): PhoneNode? {
        val now = clock()
        if (now - phoneCheckedAt < PHONE_CACHE_MS) return phone
        phone = try {
            findPhone()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        phoneCheckedAt = now
        return phone
    }

    companion object {
        const val WIFI_WAIT_MS = 8_000L
        const val PHONE_CACHE_MS = 15_000L

        /** The nearest reachable node that declares the phone app's relay capability. */
        private fun capabilityLookup(app: Context): suspend () -> PhoneNode? {
            val capabilities = Wearable.getCapabilityClient(app)
            return {
                capabilities.getCapability(RelayPaths.CAPABILITY, CapabilityClient.FILTER_REACHABLE).await()
                    .nodes.sortedByDescending { it.isNearby }.firstOrNull()
                    ?.let { PhoneNode(it.id, it.displayName) }
            }
        }
    }
}

/** A [Transport] that asks [connection] for the path on every call, so one API client serves the whole app. */
class SwitchingTransport(private val connection: Connection) : Transport {
    override suspend fun request(method: String, path: String, body: String?): TransportResponse {
        val transport = connection.transport()
        try {
            return transport.request(method, path, body)
        } catch (e: IOException) {
            if (transport is RelayTransport) connection.phoneFailed()
            throw e
        }
    }

    override fun stream(path: String): Flow<String> = flow {
        val transport = connection.transport()
        emitAll(
            transport.stream(path).catch { e ->
                if (e is IOException && transport is RelayTransport) connection.phoneFailed()
                throw e
            },
        )
    }
}
