package dev.rmng.watch.wear.data

import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchEvent
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.asWatchEvents
import dev.rmng.watch.wear.core.FleetBeats
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.net.follow
import dev.rmng.watch.wear.net.reason
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

/** The summary stream state, for the fleet screen's status line. */
data class FleetLive(val link: Link = Link.CONNECTING, val error: String? = null)

/**
 * The fleet summary. The cache is the one source: the phone's `/rmng/summary` pushes and this
 * app's own stream both write it, and the screens, the tile and the complication read it.
 * [onStored] hears each summary this stream stores, after the surfaces. [beats] picks the fleet
 * haptics the stream plays.
 */
class FleetRepository(
    private val api: RmngApi,
    private val cache: SummaryCache,
    private val surfaces: SurfaceUpdater,
    private val haptics: Haptics,
    scope: CoroutineScope,
    private val onStored: suspend (WatchSummary, Long) -> Unit = { _, _ -> },
    private val beats: FleetBeats = FleetBeats(),
) {
    /** The cached summary. Its JSON is decoded on [Dispatchers.Default], not on [scope]'s thread. */
    val summary: StateFlow<WatchSummary?> = cache.summary.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, null)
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

    /** True while the watch shows the app in ambient. MainActivity keeps it. */
    @Volatile var dimmed = false

    /**
     * While a bezel ring is on screen it plays the attention haptic itself, on the frame its
     * ripple starts. Call with true when it shows and false when it goes.
     */
    fun claimAttentionHaptics(claimed: Boolean) {
        if (claimed) ringsOnScreen.incrementAndGet() else ringsOnScreen.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    /**
     * Holds GET /api/watch/events until cancelled. The activity runs it while it is started, so
     * what arrives here arrives while the app is open, and plays the fleet haptic [beats] picks:
     * after the cache write for a summary, at once for an attention event. A bezel ring on
     * screen plays the attention haptic with its ripple instead.
     *
     * The stream is read and decoded on [Dispatchers.Default]. Each event is handled on the
     * caller's thread, in order: the cache write, then the tile and complication update.
     */
    suspend fun runLive() {
        _live.value = FleetLive(Link.CONNECTING)
        follow(
            open = {
                beats.baseline()
                api.summaryEvents().asWatchEvents().flowOn(Dispatchers.Default)
            },
            onItem = { e ->
                when (e) {
                    is WatchEvent.Summary -> {
                        _live.value = FleetLive(Link.LIVE)
                        val at = System.currentTimeMillis()
                        if (cache.saveJson(e.json, at)) {
                            surfaces.onSummary(e.summary, at)
                            onStored(e.summary, at)
                        }
                        beats.onSummary(e.summary, dimmed)?.let { haptics.play(it.haptic) }
                    }
                    is WatchEvent.Attention -> {
                        val event = beats.onAttention()
                        if (event != null && ringsOnScreen.get() == 0) haptics.play(event.haptic)
                        _attention.tryEmit(e.event)
                    }
                    // The phone puts the summary in its alert, and the watch shows that alert.
                    is WatchEvent.Brief -> Unit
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
