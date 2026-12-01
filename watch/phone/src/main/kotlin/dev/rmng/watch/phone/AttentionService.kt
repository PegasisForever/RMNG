package dev.rmng.watch.phone

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.rmng.watch.phone.widget.WidgetUpdater
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AttentionBrief
import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngApiClient
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchEvent
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.asWatchEvents
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Holds `GET /api/watch/events` while "Hold the attention stream" is on and a server URL is
 * set. Each changed summary goes to the summary cache, the `/rmng/summary` data item and the
 * home screen widget, and each `attention` event becomes a notification that Android bridges
 * to the watch, plus a row in the settings screen's feed. When the stream (re)connects, clones
 * already in attention with no notification showing, and not dismissed by the operator, are
 * notified then.
 *
 * A foreground service started from the app. Its type follows [FgsPolicy]: `connectedDevice`
 * while a watch is connected, `dataSync` otherwise, checked every [PRESENCE_POLL_MS]. Only the
 * `dataSync` time counts against Android's 6 hours per 24 hours, after which Android calls
 * [onTimeout]. Bringing the app to the foreground resets that budget, and the app starts the
 * service again whenever it opens.
 */
class AttentionService : LifecycleService() {
    private lateinit var notifier: Notifier
    private lateinit var settings: PhoneSettings
    private lateinit var feed: FeedStore
    private lateinit var widget: WidgetUpdater
    private var loop: Job? = null
    private var presence: Job? = null
    private var backfill: Job? = null
    private var foreground = false

    /** The type passed to the last successful startForeground. */
    private var fgsType = 0

    /** The attention list of the last summary. Notifications of clones that left it are cancelled. */
    private var lastAttention: List<String>? = null

    /** The agent of each clone's last attention, so a repeat posts without a sessions call. */
    private val agents = ConcurrentHashMap<String, Agent>()

    /**
     * A `brief` that came before its alert was posted, by clone: the live post can still be
     * waiting for its sessions call. [AttentionBrief.at] ties it to its alert. Main thread only.
     */
    private val earlyBriefs = HashMap<String, AttentionBrief>()

    /** Fires when a network comes up, to retry at once instead of waiting out the backoff. */
    private val networkUp = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            networkUp.tryEmit(Unit)
        }
    }

    override fun onCreate() {
        super.onCreate()
        notifier = Notifier(this)
        settings = PhoneSettings(this)
        feed = FeedStore(this)
        widget = WidgetUpdater(this, lifecycleScope)
        notifier.ensureChannels()
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback) }
            .onFailure { Log.w(TAG, "no network callback", it) }
        lifecycleScope.launch {
            StreamStatus.state.collect { if (foreground && it.running) notifier.updateStream(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val watch = if (intent?.hasExtra(EXTRA_WATCH) == true) intent.getBooleanExtra(EXTRA_WATCH, false) else WatchPresence.connected
        // Every startForegroundService call wants a startForeground call, even on a running service.
        if (!goForeground(FgsPolicy.type(watch))) return START_NOT_STICKY
        if (loop == null) loop = lifecycleScope.launch { run() }
        if (presence == null) presence = lifecycleScope.launch { followWatch() }
        return START_STICKY
    }

    /**
     * Enters the foreground as [type], or changes the running service to it. True when the
     * service is in the foreground afterwards. Stops the service when Android refused the first
     * start, or refused a change to `dataSync` (its daily budget is used up).
     */
    private fun goForeground(type: Int): Boolean {
        try {
            ServiceCompat.startForeground(this, Notifier.ID_STREAM, notifier.stream(StreamStatus.state.value), type)
            if (fgsType != type) Log.i(TAG, "foreground as ${FgsPolicy.name(type)}")
            foreground = true
            fgsType = type
            notifier.cancelStopped()
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException: started from the background, or the
            // 6 hour dataSync budget is used up. Opening the app starts the service again.
            Log.w(TAG, "startForeground(${FgsPolicy.name(type)}) refused", e)
            when (FgsPolicy.onRefused(foreground, fgsType, type)) {
                FgsPolicy.Refusal.STOP -> {
                    StreamStatus.set(StreamState.Paused("Android refused to start the stream (${AttentionText.reason(e)}). Open the app to try again."))
                    stopSelf()
                }
                FgsPolicy.Refusal.PAUSE ->
                    pause("The watch disconnected, and Android allows no more background data sync today. Open RMNG Watch to start the stream again.")
                FgsPolicy.Refusal.KEEP -> Unit
            }
        }
        return foreground
    }

    /** Android 15 and later: the dataSync budget ran out. The service must stop within seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        pause("With no watch connected, Android allows 6 hours of background data sync a day. Open RMNG Watch to start the stream again.")
    }

    private fun pause(text: String) {
        // The service is no longer in the foreground: its notification must not come back.
        foreground = false
        StreamStatus.set(StreamState.Paused(text))
        notifier.postStopped(text)
        stopSelf()
    }

    override fun onDestroy() {
        // First, so that no state change below re-posts the ongoing notification.
        foreground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        if (StreamStatus.state.value !is StreamState.Paused) StreamStatus.set(StreamState.Off)
        super.onDestroy()
    }

    /**
     * Re-reads the connected watches and moves the service to the type [FgsPolicy] picks. A
     * failed reading changes nothing: a Wearable API hiccup is not a disconnected watch.
     */
    private suspend fun followWatch() {
        while (true) {
            val nodes = WatchPresence.refresh(this)
            val want = FgsPolicy.type(WatchPresence.isConnected(nodes))
            if (nodes is Nodes.Found && foreground && want != fgsType) goForeground(want)
            withTimeoutOrNull(PRESENCE_POLL_MS) { networkUp.first() }
            delay(1_000)
        }
    }

    /** Follows the URL and the hold switch: a new URL restarts the stream, off stops the service. */
    private suspend fun run() {
        combine(ServerConfig(this).serverUrl, settings.hold) { url, hold -> url to hold }
            .collectLatest { (url, hold) ->
                when {
                    !hold -> {
                        StreamStatus.set(StreamState.Off)
                        stopSelf()
                    }
                    url == null -> {
                        StreamStatus.set(StreamState.NoServer)
                        stopSelf()
                    }
                    else -> hold(url)
                }
            }
    }

    /** Holds the stream at [url] until cancelled, reconnecting with [Backoff]. */
    private suspend fun hold(url: String) {
        val api = RmngApiClient(Backend.transport(url))
        val cache = SummaryCache(this)
        val pusher = SummaryPusher()
        val backoff = Backoff()
        while (true) {
            StreamStatus.set(StreamState.Connecting(url))
            lastAttention = null
            var upSince = 0L
            val error = try {
                api.summaryEvents().asWatchEvents().collect { event ->
                    if (upSince == 0L) {
                        upSince = System.currentTimeMillis()
                        StreamStatus.set(StreamState.Connected(url, upSince, null))
                    }
                    handle(event, url, api, cache, pusher)
                }
                "the server ended the stream"
            } catch (e: CancellationException) {
                backfill?.cancel()
                throw e
            } catch (e: Exception) {
                AttentionText.reason(e)
            }
            backfill?.cancel()
            val up = if (upSince == 0L) 0L else System.currentTimeMillis() - upSince
            val wait = backoff.next(up)
            Log.i(TAG, "stream ended after $up ms ($error), retrying in $wait ms")
            StreamStatus.set(StreamState.Retrying(url, System.currentTimeMillis() + wait, error))
            withTimeoutOrNull(wait) { networkUp.first() }
        }
    }

    private suspend fun handle(event: WatchEvent, url: String, api: RmngApi, cache: SummaryCache, pusher: SummaryPusher) {
        when (event) {
            is WatchEvent.Summary -> {
                val now = System.currentTimeMillis()
                // The server sends a summary on change and on connect: on connect it can be the cached one.
                val savedAt = if (cache.saveJson(event.json, now)) now else cache.savedAt.first()
                widget.onSummary(event.summary, savedAt)
                val first = lastAttention == null
                if (event.summary.attention != lastAttention) {
                    notifier.cancelAttentionExcept(event.summary.attention)
                    settings.retainDismissed(event.summary.attention)
                    lastAttention = event.summary.attention
                }
                // The first summary of a connection: notify what happened while disconnected.
                if (first) backfill = lifecycleScope.launch { backfill(event.summary, url, api) }
                val counts = event.summary.counts()
                val state = StreamStatus.state.value
                if (state is StreamState.Connected && state.counts != counts) StreamStatus.set(state.copy(counts = counts))
                val push = pusher.decide(event.summary, event.json) ?: return
                try {
                    if (WatchSync.pushSummary(this, push.json, push.urgent)) pusher.pushed(push)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // No Wearable API or no Play services: the stream and the notifications go on.
                    Log.w(TAG, "summary push failed", e)
                }
            }
            is WatchEvent.Attention -> {
                // A new attention edge: an earlier dismissal no longer holds.
                settings.removeDismissed(event.event.id)
                lifecycleScope.launch { postLive(event.event, url, api) }
            }
            // On the main thread, like postLive, so a brief and its post cannot interleave.
            is WatchEvent.Brief -> lifecycleScope.launch {
                if (!notifier.applyBrief(event.brief, url)) earlyBriefs[event.brief.id] = event.brief
            }
            WatchEvent.Ping -> Unit
        }
    }

    /**
     * A live attention event: the notification with the agent's mark, and the feed row. A clone
     * seen before posts at once with the agent it had, and the sessions call that follows only
     * updates that for next time.
     */
    private suspend fun postLive(event: AttentionEvent, url: String, api: RmngApi) {
        val before = lastAttention
        val cached = agents[event.id]
        val agent = cached ?: session(api, event.id, LIVE_SESSIONS_TIMEOUT_MS)?.agent
        agent?.let { agents[event.id] = it }
        // The feed keeps the event. The notification goes up only if the clone still needs the operator.
        val brief = earlyBriefs.remove(event.id)?.takeIf { it.at == event.at }?.brief
        if (AttentionGate.stillWanted(event.id, before, lastAttention)) notifier.postAttention(event, url, agent, alert = true, brief = brief)
        feed.add(FeedItem.of(event, agent))
        if (cached != null) session(api, event.id, BACKFILL_SESSIONS_TIMEOUT_MS)?.agent?.let { agents[event.id] = it }
    }

    /**
     * Posts the clones of [summary]'s attention list that have no notification showing and that
     * the operator did not dismiss. Their last words come from the session [AgentPick] chooses.
     * A clone that left the list before its turn is skipped. Only the first one posted alerts.
     */
    private suspend fun backfill(summary: WatchSummary, url: String, api: RmngApi) {
        val todo = Backfill.plan(summary.attentionClones(), notifier.showingAttention(), settings.loadDismissed())
        if (todo.isNotEmpty()) Log.i(TAG, "notifying ${todo.size} clone(s) that wanted the operator while disconnected")
        var alerted = false
        for (clone in todo) {
            val session = session(api, clone.id, BACKFILL_SESSIONS_TIMEOUT_MS)
            session?.agent?.let { agents[clone.id] = it }
            if (!AttentionGate.stillWanted(clone.id, summary.attention, lastAttention)) continue
            val event = AttentionEvent(
                id = clone.id,
                title = clone.title,
                offline = clone.state == CloneState.OFFLINE,
                at = session?.since ?: System.currentTimeMillis(),
                lastSaid = session?.lastSaid,
            )
            notifier.postAttention(event, url, session?.agent, alert = !alerted)
            alerted = true
            feed.add(FeedItem.of(event, session?.agent))
        }
    }

    /** The session that most likely raised the clone's attention, or null on any failure. */
    private suspend fun session(api: RmngApi, clone: String, timeoutMs: Long) = try {
        withTimeoutOrNull(timeoutMs) { AgentPick.pick(api.sessions(clone)) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "sessions of $clone failed", e)
        null
    }

    companion object {
        private const val TAG = "RmngAttention"

        /** True or false: whether a watch was connected when the caller started the service. */
        private const val EXTRA_WATCH = "dev.rmng.watch.extra.WATCH"

        private const val PRESENCE_POLL_MS = 60_000L
        private const val LIVE_SESSIONS_TIMEOUT_MS = 1_500L
        private const val BACKFILL_SESSIONS_TIMEOUT_MS = 3_000L

        /**
         * Starts or stops the service to match the settings. Call it from the app while it is
         * visible, or from a broadcast that lets an app start a foreground service. [watch] is
         * whether a watch is connected now; null asks the Wearable API first.
         */
        suspend fun apply(context: Context, watch: Boolean? = null) {
            val hold = PhoneSettings(context).loadHold()
            val url = ServerConfig(context).load()
            if (!hold || url == null) {
                stop(context)
                StreamStatus.set(if (hold) StreamState.NoServer else StreamState.Off)
                return
            }
            val connected = watch ?: WatchPresence.isConnected(WatchPresence.refresh(context, timeoutMs = 2_000))
            try {
                ContextCompat.startForegroundService(context, Intent(context, AttentionService::class.java).putExtra(EXTRA_WATCH, connected))
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException or IllegalStateException: the app is in the background.
                Log.w(TAG, "start refused", e)
                StreamStatus.set(StreamState.Paused("Android refused to start the stream (${AttentionText.reason(e)}). Open the app to try again."))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AttentionService::class.java))
        }
    }
}
