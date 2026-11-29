package dev.rmng.watch.wear.core

/** The transport setting. */
enum class TransportMode(val label: String) {
    AUTO("Auto"),
    PHONE("Phone relay"),
    DIRECT("Direct"),
    ;

    companion object {
        fun parse(s: String?): TransportMode = entries.firstOrNull { it.name == s } ?: AUTO
    }
}

sealed interface RouteChoice {
    /** Relay through the phone node [nodeId]. */
    data class Phone(val nodeId: String) : RouteChoice

    /** Straight to the server at [url] over the watch's own network. */
    data class Direct(val url: String) : RouteChoice

    data class Unavailable(val reason: String) : RouteChoice
}

object RoutePolicy {
    const val NO_PHONE = "Phone not reachable"
    const val NO_URL = "No server URL. Set one in Settings or on the phone."
    const val NOTHING = "No phone and no server URL"

    /**
     * Auto: the relay when the phone companion is a reachable node, else direct with [url].
     * Phone and Direct use only their own path.
     */
    fun choose(mode: TransportMode, phoneNodeId: String?, url: String?): RouteChoice = when (mode) {
        TransportMode.AUTO -> when {
            phoneNodeId != null -> RouteChoice.Phone(phoneNodeId)
            url != null -> RouteChoice.Direct(url)
            else -> RouteChoice.Unavailable(NOTHING)
        }
        TransportMode.PHONE -> phoneNodeId?.let { RouteChoice.Phone(it) } ?: RouteChoice.Unavailable(NO_PHONE)
        TransportMode.DIRECT -> url?.let { RouteChoice.Direct(it) } ?: RouteChoice.Unavailable(NO_URL)
    }
}
