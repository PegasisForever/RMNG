package dev.rmng.watch.phone.widget

import android.content.Context
import android.util.Log
import androidx.glance.appwidget.updateAll
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.shared.WatchSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * When the widget may show a new fleet: at once when the needs-you count changed, else at most
 * once per [intervalMs]. No Android types here.
 */
class WidgetThrottle(private val intervalMs: Long = INTERVAL_MS) {
    private var shown: FleetSnapshot? = null
    private var shownAt = 0L

    /** Ms to wait before showing [fleet] at [now]: 0 for now, null when the widget shows it already. */
    fun waitFor(fleet: FleetSnapshot, now: Long): Long? {
        val last = shown ?: return 0L
        if (fleet == last) return null
        if (fleet.counts.attention != last.counts.attention) return 0L
        return (shownAt + intervalMs - now).coerceAtLeast(0L)
    }

    fun shown(fleet: FleetSnapshot, at: Long) {
        shown = fleet
        shownAt = at
    }

    companion object {
        const val INTERVAL_MS = 60_000L
    }
}

/**
 * The fleet [WidgetUpdater] passed on last. A running widget session redraws from it, and a new
 * one shows it unless the summary cache holds a newer one. Null until the first summary of this
 * process.
 */
object WidgetFeed {
    private val mutable = MutableStateFlow<FleetSnapshot?>(null)
    val fleet: StateFlow<FleetSnapshot?> = mutable.asStateFlow()

    fun set(fleet: FleetSnapshot?) {
        mutable.value = fleet
    }
}

/**
 * Passes each summary of the attention stream to the widget, as [WidgetThrottle] allows. A
 * change inside the minute is shown when the minute ends, the newest one only. That wait runs
 * in [scope] and ends with it. The widget's next redraw, at the latest its hourly one, then
 * shows the cached summary. Call it from [scope]'s thread.
 */
class WidgetUpdater internal constructor(
    private val scope: CoroutineScope,
    private val show: suspend (FleetSnapshot) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, scope: CoroutineScope) : this(scope, show(context.applicationContext))

    private val throttle = WidgetThrottle()
    private var latest: FleetSnapshot? = null
    private var pending: Job? = null

    /** [summary] is the newest, stored at [savedAt] (epoch ms). */
    fun onSummary(summary: WatchSummary, savedAt: Long?) {
        val fleet = FleetSnapshot.of(summary, savedAt)
        latest = fleet
        val wait = throttle.waitFor(fleet, clock()) ?: return
        if (wait == 0L) {
            pending?.cancel()
            pending = null
            push(fleet)
        } else if (pending == null) {
            pending = scope.launch {
                delay(wait)
                pending = null
                latest?.let { if (throttle.waitFor(it, clock()) != null) push(it) }
            }
        }
    }

    private fun push(fleet: FleetSnapshot) {
        throttle.shown(fleet, clock())
        scope.launch { show(fleet) }
    }

    private companion object {
        const val TAG = "RmngWidget"

        fun show(app: Context): suspend (FleetSnapshot) -> Unit = { fleet ->
            WidgetFeed.set(fleet)
            try {
                FleetWidget().updateAll(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No widget host, or the Glance session failed: the stream goes on.
                Log.w(TAG, "widget update failed", e)
            }
        }
    }
}
