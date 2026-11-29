package dev.rmng.watch.wear.data

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.complication.AttentionComplicationService
import dev.rmng.watch.wear.core.ComplicationPush
import dev.rmng.watch.wear.core.GlanceModel
import dev.rmng.watch.wear.core.RateLimiter
import dev.rmng.watch.wear.tile.FleetTileService

/**
 * Asks the system to redraw the tile and the complication when the cached summary changes
 * what they show. A new attention count goes to the complication at once. A change to only its
 * working arc is limited to one push per minute: one inside the window is pushed when the
 * window ends. That later push waits on the main thread's clock, which stops while the watch
 * sleeps and is lost with the process, so only the arc waits for it.
 */
class SurfaceUpdater internal constructor(
    private val requestTile: () -> Unit,
    private val requestComplication: () -> Unit,
    private val schedule: (delayMs: Long, run: () -> Unit) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(context.applicationContext, Handler(Looper.getMainLooper()))

    private constructor(app: Context, main: Handler) : this(
        requestTile = { TileService.getUpdater(app).requestUpdate(FleetTileService::class.java) },
        requestComplication = {
            ComplicationDataSourceUpdateRequester
                .create(app, ComponentName(app, AttentionComplicationService::class.java))
                .requestUpdateAll()
        },
        schedule = { delayMs, run -> main.postDelayed(run, delayMs) },
    )

    private val limiter = RateLimiter(COMPLICATION_INTERVAL_MS)
    private var last: GlanceModel? = null
    private var complicationPending = false

    @Synchronized
    fun onSummary(summary: WatchSummary?) {
        val glance = GlanceModel.of(summary)
        val before = last
        if (glance == before) return
        last = glance
        requestTile()
        when (ComplicationPush.of(before, glance)) {
            ComplicationPush.NOW -> {
                // Counts against the window, so an arc change right after it waits.
                limiter.tryAcquire(clock())
                requestComplication()
            }
            ComplicationPush.LIMITED -> pushLimited()
            ComplicationPush.NONE -> Unit
        }
    }

    private fun pushLimited() {
        if (complicationPending) return
        val wait = limiter.tryAcquire(clock())
        if (wait == 0L) {
            requestComplication()
            return
        }
        complicationPending = true
        schedule(wait) {
            synchronized(this) {
                complicationPending = false
                limiter.tryAcquire(clock())
            }
            requestComplication()
        }
    }

    companion object {
        const val COMPLICATION_INTERVAL_MS = 60_000L
    }
}
