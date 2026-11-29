package dev.rmng.watch.phone

import android.content.Context
import android.content.pm.ServiceInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

data class NodeRow(val name: String, val id: String, val nearby: Boolean)

sealed interface Nodes {
    data object Loading : Nodes
    data class Found(val nodes: List<NodeRow>) : Nodes
    data class Failed(val text: String) : Nodes
}

/**
 * The watches connected to this phone, as the Wearable API last reported them. The settings
 * screen refreshes it while visible, and [AttentionService] polls it to pick its foreground
 * service type.
 */
object WatchPresence {
    private val mutable = MutableStateFlow<Nodes>(Nodes.Loading)
    val nodes: StateFlow<Nodes> = mutable.asStateFlow()

    /** True when the last reading found at least one connected watch. */
    val connected: Boolean get() = (nodes.value as? Nodes.Found)?.nodes?.isNotEmpty() == true

    /** Asks the Wearable API. A failure (no Play services) reads as [Nodes.Failed], never throws. */
    suspend fun refresh(context: Context, timeoutMs: Long = 5_000): Nodes {
        val nodes = try {
            withTimeoutOrNull(timeoutMs) {
                Nodes.Found(WatchSync.connectedNodes(context).map { NodeRow(it.displayName, it.id, it.isNearby) })
            } ?: Nodes.Failed("The Wearable API did not answer")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Nodes.Failed("The Wearable API is not available: ${AttentionText.reason(e)}")
        }
        mutable.value = nodes
        return nodes
    }

    fun isConnected(nodes: Nodes): Boolean = (nodes as? Nodes.Found)?.nodes?.isNotEmpty() == true
}

/**
 * The foreground service type of [AttentionService].
 *
 * `connectedDevice` while a watch is connected. Android describes it as "interactions with
 * external devices that require a Bluetooth, NFC, IR, USB, or network connection". With a
 * watch connected the service feeds that watch: the `/rmng/summary` data item for its tile and
 * complication, and the notifications Android bridges to it. Its runtime prerequisite is one of
 * a few manifest permissions, and the app declares CHANGE_NETWORK_STATE for it. It has no daily
 * time limit, and a BOOT_COMPLETED receiver may start it.
 *
 * `dataSync` while no watch is connected. Then the service only fetches server data for the
 * phone's own notifications, which is what `dataSync` covers. For an app that targets 35 or
 * higher, Android 15 and later allow `dataSync` 6 hours per 24 hours and refuse to start it from
 * BOOT_COMPLETED.
 *
 * Android 17 (API 37) adds no foreground service rule that applies here: its behavior changes
 * restrict only background audio for foreground services. Android's docs point continuous
 * transfer to a companion device at CompanionDeviceManager. The Wear OS app owns the watch's
 * association, so this app does not create one.
 */
object FgsPolicy {
    fun type(watchConnected: Boolean): Int =
        if (watchConnected) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    /** What the attention stream's service does when Android refuses a startForeground. */
    enum class Refusal {
        /** Stop the service: it never reached the foreground. */
        STOP,

        /** Stop the service and post why: the switch to `dataSync` found its budget used up. */
        PAUSE,

        /** Keep running as the type it has. */
        KEEP,
    }

    /**
     * The answer to a refused startForeground as [wanted], for a service whose last accepted
     * type is [current]. [foreground] is false when no start was accepted yet.
     */
    fun onRefused(foreground: Boolean, current: Int, wanted: Int): Refusal = when {
        !foreground -> Refusal.STOP
        wanted != current && wanted == type(watchConnected = false) -> Refusal.PAUSE
        else -> Refusal.KEEP
    }

    fun name(type: Int): String = when (type) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE -> "connectedDevice"
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC -> "dataSync"
        else -> "type $type"
    }
}
