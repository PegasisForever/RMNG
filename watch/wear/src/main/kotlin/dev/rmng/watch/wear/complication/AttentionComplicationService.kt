package dev.rmng.watch.wear.complication

import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.wear.core.GlanceModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The fleet as a watch face complication, built by [AttentionComplication] from the cached
 * summary. Push only: SurfaceUpdater requests an update when what it shows changes.
 *
 * Requests arrive on the main thread, one per slot that shows it, so the summary is decoded on
 * [Dispatchers.Default].
 */
class AttentionComplicationService : SuspendingComplicationDataSourceService() {
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val glance = withContext(Dispatchers.Default) { GlanceModel.of(SummaryCache(this@AttentionComplicationService).load()) }
        return AttentionComplication.data(this, request.complicationType, glance)
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        AttentionComplication.data(this, type, AttentionComplication.PREVIEW, tap = false)
}
