package dev.rmng.watch.phone

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.rmng.watch.shared.HttpTransport
import dev.rmng.watch.shared.RmngApiClient
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.SummaryCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException

/** The result line of a button that talks to something. */
sealed interface Outcome {
    data object Running : Outcome
    data class Done(val text: String) : Outcome
    data class Failed(val text: String) : Outcome
}

data class SettingsUi(
    val urlField: String = "",
    val savedUrl: String? = null,
    val hold: Boolean = true,
    val stream: StreamState = StreamState.Off,
    val test: Outcome? = null,
    val sync: Outcome? = null,
    val nodes: Nodes = Nodes.Loading,
    val notificationsAllowed: Boolean = false,
    /** Null where Android has no local network permission (before API 37). */
    val localNetworkAllowed: Boolean? = null,
    /** The newest summary the phone has, live or cached. Null before the first. */
    val fleet: FleetSnapshot? = null,
    /** Recent attention edges, newest first. */
    val feed: List<FeedItem> = emptyList(),
) {
    /** The field as it would be saved. */
    val fieldUrl: String? get() = ServerConfig.normalizeUrl(urlField)
    val unsaved: Boolean get() = fieldUrl != savedUrl

    /** True when the ring shows the fleet as it is now, not a cached summary. */
    val live: Boolean get() = stream is StreamState.Connected

    val watchConnected: Boolean get() = WatchPresence.isConnected(nodes)
}

class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val context get() = getApplication<Application>()
    private val config = ServerConfig(app)
    private val settings = PhoneSettings(app)
    private val local = MutableStateFlow(SettingsUi())

    private val cache = SummaryCache(app)
    private val fleet = combine(cache.summary, cache.savedAt) { summary, at -> summary?.let { FleetSnapshot.of(it, at) } }

    val ui: StateFlow<SettingsUi> =
        combine(
            combine(local, StreamStatus.state, config.serverUrl, settings.hold) { ui, stream, url, hold ->
                ui.copy(stream = stream, savedUrl = url, hold = hold)
            },
            fleet,
            FeedStore(app).items,
            WatchPresence.nodes,
        ) { ui, fleet, feed, nodes -> ui.copy(fleet = fleet, feed = feed, nodes = nodes) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsUi())

    init {
        viewModelScope.launch {
            val url = config.load()
            local.update { if (it.urlField.isEmpty()) it.copy(urlField = url.orEmpty()) else it }
        }
        refreshPermissions()
    }

    fun onUrlChange(text: String) {
        local.update { it.copy(urlField = text, test = null) }
    }

    /** Saves the URL, starts or restarts the stream, and syncs the URL to the watch. */
    fun save() {
        val url = ui.value.fieldUrl
        viewModelScope.launch {
            config.save(url)
            local.update { it.copy(urlField = url.orEmpty()) }
            AttentionService.apply(context)
            if (url != null) syncNow(url)
        }
    }

    /** GET /api/watch at the URL in the field, saved or not. */
    fun test() {
        val url = ui.value.fieldUrl ?: run {
            local.update { it.copy(test = Outcome.Failed("Enter the server URL first")) }
            return
        }
        local.update { it.copy(test = Outcome.Running) }
        viewModelScope.launch {
            val started = System.currentTimeMillis()
            val outcome = try {
                val summary = RmngApiClient(HttpTransport(url)).summary()
                val ms = System.currentTimeMillis() - started
                Outcome.Done("Reached ${AttentionText.host(url)} in $ms ms: ${summary.clones.size} clones, ${AttentionText.counts(summary.counts())}.")
            } catch (e: CancellationException) {
                throw e
            } catch (_: SerializationException) {
                // A server older than the watch routes answers /api/watch with the web app's HTML.
                Outcome.Failed("${AttentionText.host(url)} answered, but not with a watch summary. Its RMNG may predate the watch routes.")
            } catch (e: Exception) {
                Outcome.Failed("Failed: ${AttentionText.reason(e)}")
            }
            local.update { it.copy(test = outcome) }
        }
    }

    fun setHold(on: Boolean) {
        viewModelScope.launch {
            settings.setHold(on)
            AttentionService.apply(context)
        }
    }

    /** Starts the stream again when it should run. The app calls it each time it comes to the front. */
    fun applyStream() {
        viewModelScope.launch {
            Notifier(context).cancelStopped()
            AttentionService.apply(context)
        }
    }

    fun syncToWatch() {
        val url = ui.value.savedUrl ?: run {
            local.update { it.copy(sync = Outcome.Failed("Save a server URL first")) }
            return
        }
        viewModelScope.launch { syncNow(url) }
    }

    private suspend fun syncNow(url: String) {
        local.update { it.copy(sync = Outcome.Running) }
        val outcome = try {
            WatchSync.pushConfig(context, url)
            Outcome.Done("Sent ${AttentionText.host(url)} to the watch. It arrives when the watch is connected.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome.Failed("Sync failed: ${AttentionText.reason(e)}")
        }
        local.update { it.copy(sync = outcome) }
        refreshNodes()
    }

    /** Asks the Wearable API for the connected watches. The screen keeps the last list meanwhile. */
    fun refreshNodes() {
        viewModelScope.launch { WatchPresence.refresh(context) }
    }

    fun refreshPermissions() {
        val notifications = Notifier(context).canPost()
        val localNetwork = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        } else {
            null
        }
        local.update { it.copy(notificationsAllowed = notifications, localNetworkAllowed = localNetwork) }
    }
}
