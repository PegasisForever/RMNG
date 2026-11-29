package dev.rmng.watch.wear.core

import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.net.LinkStatus

/** What the fleet screen shows around the data: a loader, the live list, or the unreachable state. */
enum class FleetHealth {
    /** No summary yet and the stream is still connecting. */
    LOADING,

    /** The stream is live, or connecting with a cached summary to show. */
    LIVE,

    /** The server cannot be reached: the ring goes grey and Retry shows. */
    UNREACHABLE,
}

object StatusText {
    /** "Live via phone", "HTTP 502 Wi-Fi box.lan (updated 3m ago)", "Offline: no phone and no URL". */
    fun linkLine(live: FleetLive, status: LinkStatus, savedAt: Long?, now: Long): String {
        val age = savedAt?.let { " (updated ${Format.ago(now, it)} ago)" } ?: ""
        val path = when (status) {
            LinkStatus.Unknown -> ""
            is LinkStatus.Phone -> " via ${status.nodeName}"
            is LinkStatus.Direct -> " " + (if (status.wifi) "Wi-Fi " else "") + Format.host(status.url)
            is LinkStatus.Offline -> return "Offline: ${status.reason}$age"
        }
        return when (live.link) {
            Link.LIVE -> "Live$path"
            Link.CONNECTING -> "Connecting$path"
            else -> (live.error ?: "Reconnecting") + path + age
        }
    }

    fun health(hasSummary: Boolean, live: FleetLive, status: LinkStatus): FleetHealth = when {
        status is LinkStatus.Offline -> FleetHealth.UNREACHABLE
        live.link == Link.RETRYING || live.link == Link.ENDED -> FleetHealth.UNREACHABLE
        live.link == Link.CONNECTING && !hasSummary -> FleetHealth.LOADING
        else -> FleetHealth.LIVE
    }

    /** The one line under "Can't reach RMNG": which path was tried. */
    fun triedPath(status: LinkStatus): String = when (status) {
        is LinkStatus.Phone -> "Tried the phone relay (${status.nodeName})"
        is LinkStatus.Direct -> if (status.wifi) "Tried Wi-Fi to ${Format.host(status.url)}" else "Tried ${Format.host(status.url)}"
        is LinkStatus.Offline -> status.reason
        LinkStatus.Unknown -> "Looking for the phone or Wi-Fi"
    }

    /** The line under the loader: the path being opened. */
    fun connectingPath(status: LinkStatus): String = when (status) {
        is LinkStatus.Phone -> "via ${status.nodeName}"
        is LinkStatus.Direct -> (if (status.wifi) "Wi-Fi " else "") + Format.host(status.url)
        is LinkStatus.Offline -> status.reason
        LinkStatus.Unknown -> "Finding a path"
    }
}
