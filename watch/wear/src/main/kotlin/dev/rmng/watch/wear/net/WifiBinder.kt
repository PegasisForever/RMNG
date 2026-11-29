package dev.rmng.watch.wear.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The Wi-Fi request of the Direct path, as [Connection] uses it. */
internal interface WifiPath {
    /** Allows Wi-Fi requests, or drops the one held and refuses new ones. */
    fun allow(on: Boolean)

    /** Requests Wi-Fi and waits up to [timeoutMs] for it. Null when it did not come up. */
    suspend fun acquire(timeoutMs: Long): Network?

    /** Drops the request, so traffic goes back to the default network. */
    fun release()
}

/**
 * Holds a Wi-Fi network request and binds the process to the network it brings up. A watch
 * near its phone sends traffic over the Bluetooth proxy by default, which does not reach a LAN
 * or tailnet server, so the Direct path asks for Wi-Fi first.
 *
 * It asks only while [allow] is on (the app is in the foreground): a call made after that
 * goes over the default network, so nothing in the background turns the Wi-Fi radio on.
 */
internal class WifiBinder(context: Context) : WifiPath {
    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var allowed = false
    private val _network = MutableStateFlow<Network?>(null)

    /** The bound Wi-Fi network, or null. */
    val network: StateFlow<Network?> = _network

    @Synchronized
    override fun allow(on: Boolean) {
        allowed = on
        if (!on) release()
    }

    /** False when requests are not allowed. */
    @Synchronized
    private fun ensureRequest(): Boolean {
        if (!allowed) return false
        if (callback != null) return true
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cm.bindProcessToNetwork(network)
                _network.value = network
            }

            override fun onLost(network: Network) {
                if (_network.value == network) {
                    cm.bindProcessToNetwork(null)
                    _network.value = null
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.requestNetwork(request, cb)
        callback = cb
        return true
    }

    /**
     * Requests Wi-Fi when no request is held, then waits up to [timeoutMs] for it. Returns the
     * network, or null when Wi-Fi did not come up in time (the request stays, so a later call
     * may find it) or requests are not allowed.
     */
    override suspend fun acquire(timeoutMs: Long): Network? {
        if (!ensureRequest()) return null
        return withTimeoutOrNull(timeoutMs) { _network.filterNotNull().first() }
    }

    /** Drops the request and unbinds the process, so traffic goes back to the default network. */
    @Synchronized
    override fun release() {
        val cb = callback ?: return
        callback = null
        runCatching { cm.unregisterNetworkCallback(cb) }
        cm.bindProcessToNetwork(null)
        _network.value = null
    }
}
