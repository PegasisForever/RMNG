package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.WebLink

/** Whether the phone can take a remote launch, as the watch reports it. */
enum class PhoneReach {
    /** A connected phone can take it. */
    AVAILABLE,

    /** The watch reports that no phone can take it now, for a while or for good. */
    AWAY,

    /** The watch cannot tell, so the launch is tried. */
    UNKNOWN,
}

/** What Open on phone shows over the screen. */
sealed interface Handoff {
    data object None : Handoff

    /** The Open on phone dialog, while the phone opens the page. */
    data object Opening : Handoff

    /** The watch has no server URL, so it has no page to open. */
    data object NoServer : Handoff

    /** The phone is not connected. */
    data object NoPhone : Handoff

    /** The phone did not open the page, or did not answer in [PhoneHandoff.OPEN_TIMEOUT_MS]. */
    data object NotOpened : Handoff
}

/** The rules of Open on phone, which opens a clone's page of the web app on the phone. */
object PhoneHandoff {
    /** The longest wait for the phone to take the link. */
    const val OPEN_TIMEOUT_MS = 10_000L

    sealed interface Start {
        /** Send [url] to the phone and show the Open on phone dialog. */
        data class Open(val url: String) : Start

        /** Send nothing and show [shown]. */
        data class Refuse(val shown: Handoff) : Start
    }

    /** What a tap does: the page of [clone] at [serverUrl], unless there is none or no phone. */
    fun start(serverUrl: String?, clone: String, reach: PhoneReach): Start {
        val url = WebLink.clone(serverUrl, clone) ?: return Start.Refuse(Handoff.NoServer)
        if (reach == PhoneReach.AWAY) return Start.Refuse(Handoff.NoPhone)
        return Start.Open(url)
    }

    /** What a failed or timed out launch shows, with the phone's [reach] after it. */
    fun failed(reach: PhoneReach): Handoff = if (reach == PhoneReach.AWAY) Handoff.NoPhone else Handoff.NotOpened
}
