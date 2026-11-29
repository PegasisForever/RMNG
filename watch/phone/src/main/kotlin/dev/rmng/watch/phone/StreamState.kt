package dev.rmng.watch.phone

import dev.rmng.watch.shared.FleetCounts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the attention stream is doing, for the settings screen and the service notification. */
sealed interface StreamState {
    /** The service is not running. */
    data object Off : StreamState

    /** The stream is on, but no server URL is set. */
    data object NoServer : StreamState

    data class Connecting(val url: String) : StreamState

    /** [since] is epoch ms of the first event. [counts] are of the newest summary. */
    data class Connected(val url: String, val since: Long, val counts: FleetCounts?) : StreamState

    /** The last attempt failed with [error]. The next one starts at [at] (epoch ms) or when a network comes up. */
    data class Retrying(val url: String, val at: Long, val error: String) : StreamState

    /** Android stopped the service or refused to start it. Opening the app starts it again. */
    data class Paused(val reason: String) : StreamState

    /** True while the service holds or retries the stream. */
    val running: Boolean get() = this is Connecting || this is Connected || this is Retrying

    /** One line for this state at [now] (epoch ms). */
    fun describe(now: Long): String = when (this) {
        Off -> "Off"
        NoServer -> "Set the server URL first"
        is Connecting -> "Connecting to ${AttentionText.host(url)}"
        is Connected -> buildString {
            append("Connected to ${AttentionText.host(url)}")
            if (counts != null) append(": ${AttentionText.counts(counts)}")
        }
        is Retrying -> {
            val secs = ((at - now + 999) / 1000).coerceAtLeast(0)
            "Reconnecting in $secs s ($error)"
        }
        is Paused -> reason
    }
}

/** The process-wide stream state. [AttentionService] writes it, the settings screen reads it. */
object StreamStatus {
    private val mutable = MutableStateFlow<StreamState>(StreamState.Off)
    val state: StateFlow<StreamState> = mutable.asStateFlow()

    fun set(state: StreamState) {
        mutable.value = state
    }
}
