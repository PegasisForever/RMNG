package dev.rmng.watch.wear.sync

import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hears the phone's data items: `/rmng/config` (the server URL) and `/rmng/summary` (the latest
 * summary). The summary goes into the cache, and the tile and complication redraw from it, so
 * they stay current without the watch holding a connection.
 */
class DataLayerListenerService : WearableListenerService() {
    override fun onDataChanged(dataEvents: DataEventBuffer) {
        // Runs on a binder thread. The items are frozen first: the buffer is released on return.
        val items = dataEvents.filter { it.type == DataEvent.TYPE_CHANGED }.map { it.dataItem.freeze() }
        if (items.isEmpty()) return
        runBlocking {
            withTimeoutOrNull(WRITE_TIMEOUT_MS) {
                for (item in items) DataLayerSync.apply(this@DataLayerListenerService, item)
            }
        }
    }

    private companion object {
        const val WRITE_TIMEOUT_MS = 5_000L
    }
}
