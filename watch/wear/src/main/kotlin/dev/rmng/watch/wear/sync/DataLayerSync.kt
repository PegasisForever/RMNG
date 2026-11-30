package dev.rmng.watch.wear.sync

import android.content.Context
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import dev.rmng.watch.shared.RelayPaths
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.wear.graph
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.tasks.await

/** Applies the phone's `/rmng/config` and `/rmng/summary` data items to the watch stores. */
object DataLayerSync {
    /**
     * Applies one changed item. Returns true when it was one of ours. [atStart]: the item comes
     * from [pull], and is applied only when [StartPull] says the watch lacks it.
     */
    suspend fun apply(context: Context, item: DataItem, atStart: Boolean = false): Boolean {
        val path = item.uri.path ?: return false
        val graph = context.graph
        when (path) {
            RelayPaths.CONFIG -> {
                val url = DataMapItem.fromDataItem(item).dataMap.getString(RelayPaths.KEY_SERVER_URL)
                if (atStart && !StartPull.wantsUrl(url, graph.settings.load().phoneUrl)) return true
                graph.settings.setPhoneUrl(url)
                graph.serverConfig.save(url)
                graph.connection.reset()
            }
            RelayPaths.SUMMARY -> {
                val json = DataMapItem.fromDataItem(item).dataMap.getString(RelayPaths.KEY_SUMMARY_JSON) ?: return true
                if (atStart && !StartPull.wantsSummary(graph.summaryCache.loadJson())) return true
                val at = System.currentTimeMillis()
                if (graph.summaryCache.saveJson(json, at)) {
                    val summary = SummaryCache.parse(json)
                    graph.surfaces.onSummary(summary, at)
                    graph.liveUpdates.onSummary(summary, at)
                }
            }
            else -> return false
        }
        return true
    }

    /**
     * Reads the items the phone already holds, on each start of the app, for a first start after
     * install: the listener only hears changes. Applies only what the watch lacks ([StartPull]).
     */
    suspend fun pull(context: Context) {
        try {
            val buffer = Wearable.getDataClient(context.applicationContext).dataItems.await()
            try {
                for (item in buffer) apply(context, item.freeze(), atStart = true)
            } finally {
                buffer.release()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // No Data Layer (no phone paired): the watch works from its own settings.
        }
    }
}

/**
 * What [DataLayerSync.pull] applies of the items it re-reads on each start. The listener applied
 * every change as it came, so a start fills in only what the watch lacks. A server URL typed on
 * the watch stays until the phone sends a new one. A stored summary stays too: the phone's copy
 * can be hours older than the one the watch's own stream wrote.
 */
internal object StartPull {
    /** True when [url] is not the last URL the watch took from the phone, [lastFromPhone]. */
    fun wantsUrl(url: String?, lastFromPhone: String?): Boolean = ServerConfig.normalizeUrl(url) != lastFromPhone

    /** True when the watch has no stored summary. */
    fun wantsSummary(storedJson: String?): Boolean = storedJson == null
}
