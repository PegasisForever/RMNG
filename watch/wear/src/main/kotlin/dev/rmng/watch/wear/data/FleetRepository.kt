package dev.rmng.watch.wear.data

import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchEvent
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.asWatchEvents
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.net.follow
import dev.rmng.watch.wear.net.reason
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

/** The summary stream state, for the fleet screen's status line. */
data class FleetLive(val link: Link = Link.CONNECTING, val error: String? = null)

/**
 * The fleet summary. The cache is the one source: the phone's `/rmng/summary` pushes and this
 * app's own stream both write it, and the screens, the tile and the complication read it.
 */
class FleetRepository(
    private val api: RmngApi,
    private val cache: SummaryCache,
    private val surfaces: SurfaceUpdater,
    private val haptics: Haptics,
    scope: CoroutineScope,
) {
    val summary: StateFlow<WatchSummary?> = cache.summary.stateIn(scope, SharingStarted.Eagerly, null)
    val savedAt: StateFlow<Long?> = cache.savedAt.stateIn(scope, SharingStarted.Eagerly, null)

    private val _live = MutableStateFlow(FleetLive())
    val live: StateFlow<FleetLive> = _live

    private val _attention = MutableSharedFlow<AttentionEvent>(extraBufferCapacity = 8)
    val attention: SharedFlow<AttentionEvent> = _attention

    private val _retries = MutableStateFlow(0)

    /** Bumped by [retry]. The activity restarts the stream on each change. */
    val retries: StateFlow<Int> = _retries

    /** The operator asked to try the server again now, without waiting out the backoff. */
    fun retry() {
        _retries.value += 1
    }

    private val ringsOnScreen = AtomicInteger(0)

    /**
     * While a bezel ring is on screen it plays the attention double click itself, on the frame
     * its ripple starts. Call with true when it shows and false when it goes.
     */
    fun claimAttentionHaptics(claimed: Boolean) {
        if (claimed) ringsOnScreen.incrementAndGet() else ringsOnScreen.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    /**
     * Holds GET /api/watch/events until cancelled. The activity runs it while it is started, so
     * an attention event here means the app is open: it buzzes twice, unless a bezel ring on
     * screen plays that buzz with its ripple.
     */
    suspend fun runLive() {
        _live.value = FleetLive(Link.CONNECTING)
        follow(
            open = { api.summaryEvents().asWatchEvents() },
            onItem = { e ->
                when (e) {
                    is WatchEvent.Summary -> {
                        _live.value = FleetLive(Link.LIVE)
                        if (cache.saveJson(e.json)) surfaces.onSummary(e.summary)
                    }
                    is WatchEvent.Attention -> {
                        if (ringsOnScreen.get() == 0) haptics.doubleClick()
                        _attention.tryEmit(e.event)
                    }
                    WatchEvent.Ping -> if (_live.value.link != Link.LIVE) _live.value = FleetLive(Link.LIVE)
                }
                true
            },
            onFailure = { e ->
                _live.value = FleetLive(Link.RETRYING, e.reason())
                true
            },
        )
    }
}
