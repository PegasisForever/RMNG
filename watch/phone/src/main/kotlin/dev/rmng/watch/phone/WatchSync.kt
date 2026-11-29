package dev.rmng.watch.phone

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import dev.rmng.watch.shared.RelayPaths
import kotlinx.coroutines.tasks.await

/** The Data Layer items the phone writes for the watch, and the watch nodes it sees. */
object WatchSync {
    private const val TAG = "RmngWatchSync"

    /** Data items must stay under 100 KB. A summary over this is not pushed. */
    private const val MAX_ITEM_BYTES = 95_000

    /** Set on every config sync, so a sync of an unchanged URL still reaches the watch as a change. */
    const val KEY_SYNCED_AT = "syncedAt"

    /** Writes `/rmng/config` with [url]. The watch gets it whenever it is connected. */
    suspend fun pushConfig(context: Context, url: String) {
        val request = PutDataMapRequest.create(RelayPaths.CONFIG).apply {
            dataMap.putString(RelayPaths.KEY_SERVER_URL, url)
            dataMap.putLong(KEY_SYNCED_AT, System.currentTimeMillis())
        }.asPutDataRequest().setUrgent()
        Wearable.getDataClient(context).putDataItem(request).await()
    }

    /** Writes `/rmng/summary` with the summary [json]. Returns false when it was too large to push. */
    suspend fun pushSummary(context: Context, json: String, urgent: Boolean): Boolean {
        val size = json.encodeToByteArray().size
        if (size > MAX_ITEM_BYTES) {
            Log.w(TAG, "summary of $size bytes is over the data item limit, not pushed")
            return false
        }
        val request = PutDataMapRequest.create(RelayPaths.SUMMARY).apply {
            dataMap.putString(RelayPaths.KEY_SUMMARY_JSON, json)
        }.asPutDataRequest()
        if (urgent) request.setUrgent()
        Wearable.getDataClient(context).putDataItem(request).await()
        return true
    }

    /** The nodes connected now, directly or through the cloud. Throws when the Wearable API is missing. */
    suspend fun connectedNodes(context: Context): List<Node> =
        Wearable.getNodeClient(context).connectedNodes.await()
}
