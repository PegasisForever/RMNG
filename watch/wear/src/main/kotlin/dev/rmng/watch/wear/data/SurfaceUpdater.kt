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
 * what they show.
 *
 * A change in who needs the operator ([ComplicationPush.NOW]) goes to the tile and the
 * complication at once. The tile also redraws for any newly saved summary, since its top line
 * shows when the summary was saved. Those redraws are limited to one per minute, and any other
 * complication change to one push per 5 minutes. A change inside a window is pushed when the
 * window ends, unless a push at once has asked for the newest summary first. That push waits on
 * the main thread's clock, which stops while the watch sleeps and is lost with the process. The
 * tile's age line then shows how old its data is.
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
    private val tileLimiter = RateLimiter(TILE_INTERVAL_MS)
    private var last: GlanceModel? = null
    private var lastSavedAt: Long? = null
    private var complicationPending = false
    private var tilePending = false

    // A push at once counts up its surface's number, and a deferred push from before it then
    // does nothing: the surface already asked for the newest summary.
    private var tilePushes = 0
    private var complicationPushes = 0

    /** [summary] is the cached one, saved at [savedAt] (epoch ms), or null when unknown. */
    @Synchronized
    fun onSummary(summary: WatchSummary?, savedAt: Long? = null) {
        val glance = GlanceModel.of(summary)
        val before = last
        val saved = savedAt != null && savedAt != lastSavedAt
        if (savedAt != null) lastSavedAt = savedAt
        if (glance == before && !saved) return
        last = glance
        when (ComplicationPush.of(before, glance)) {
            ComplicationPush.NOW -> {
                // Counts against both windows, so a smaller change right after it waits.
                tileLimiter.tryAcquire(clock())
                tilePending = false
                tilePushes++
                requestTile()
                limiter.tryAcquire(clock())
                complicationPending = false
                complicationPushes++
                requestComplication()
            }
            ComplicationPush.LIMITED -> {
                pushTile()
                pushLimited()
            }
            ComplicationPush.NONE -> pushTile()
        }
    }

    private fun pushTile() {
        if (tilePending) return
        val wait = tileLimiter.tryAcquire(clock())
        if (wait == 0L) {
            requestTile()
            return
        }
        tilePending = true
        val push = tilePushes
        schedule(wait) {
            val due = synchronized(this) {
                if (push != tilePushes) return@synchronized false
                tilePending = false
                tileLimiter.tryAcquire(clock())
                true
            }
            if (due) requestTile()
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
        val push = complicationPushes
        schedule(wait) {
            val due = synchronized(this) {
                if (push != complicationPushes) return@synchronized false
                complicationPending = false
                limiter.tryAcquire(clock())
                true
            }
            if (due) requestComplication()
        }
    }

    companion object {
        /** The complications guide's average: one push per 5 minutes. */
        const val COMPLICATION_INTERVAL_MS = 300_000L
        const val TILE_INTERVAL_MS = 60_000L
    }
}
