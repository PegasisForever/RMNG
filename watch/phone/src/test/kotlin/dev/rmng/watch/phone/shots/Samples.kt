package dev.rmng.watch.phone.shots

import dev.rmng.watch.phone.FeedItem
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.phone.NodeRow
import dev.rmng.watch.phone.Nodes
import dev.rmng.watch.phone.Outcome
import dev.rmng.watch.phone.SettingsActions
import dev.rmng.watch.phone.SettingsUi
import dev.rmng.watch.phone.StreamState
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.WatchSummary

/** Screen states for the screenshot tests, with titles from the recorded fixtures. */
object Samples {
    /** The pinned wall clock (LocalNow) of every shot. */
    const val NOW = 1_795_932_000_000L
    const val URL = "https://box.tail1234.ts.net"

    private val clones = listOf(
        CloneRow("pega-we-150", "Add retry to the invoice webhook", CloneState.IDLE, unread = true),
        CloneRow("pega-we-131", "pega-we-131", CloneState.OFFLINE, unread = true),
        CloneRow("pega-we-142", "Fix login redirect", CloneState.WORKING),
        CloneRow("pega-we-142b", "Fix login redirect (fork)", CloneState.WORKING),
        CloneRow("pega-we-160", "Ledger tail for workflows", CloneState.WORKING),
        CloneRow("pega-we-161", "Usage reset banner", CloneState.WORKING),
        CloneRow("pega-we-120", "Board column drag and drop", CloneState.IDLE),
        CloneRow("pega-we-121", "Pixel Watch client", CloneState.IDLE),
        CloneRow("haoran-dev-1642", "haoran-dev-1642", CloneState.UNKNOWN),
        CloneRow("pega-we-099", "Old migration", CloneState.OFFLINE),
    )

    val summary = WatchSummary(attention = listOf("pega-we-150", "pega-we-131"), clones = clones)

    /** "Usage reset banner" stopped working: three need the operator now. */
    val summaryAfter = WatchSummary(
        attention = listOf("pega-we-161", "pega-we-150", "pega-we-131"),
        clones = clones.map { if (it.id == "pega-we-161") it.copy(state = CloneState.IDLE, unread = true) else it },
    )

    private val feed = listOf(
        FeedItem("pega-we-150", "Add retry to the invoice webhook", "Done. Tests pass.\nShall I open the PR?", NOW - 2 * 60_000, Agent.CLAUDE),
        FeedItem("pega-we-131", "pega-we-131", null, NOW - 14 * 60_000, offline = true),
        FeedItem("pega-we-142", "Fix login redirect", "The redirect now keeps the query string. I added a test for the SSO path.", NOW - 3 * 3_600_000, Agent.CODEX),
    )

    private val newEvent = FeedItem(
        "pega-we-161",
        "Usage reset banner",
        "The banner shows the resets left. Should it also show on the account card?",
        NOW - 1_000,
        Agent.CLAUDE,
    )

    val watch = Nodes.Found(listOf(NodeRow("Pixel Watch 5", "node-1", nearby = true)))

    val connected = SettingsUi(
        urlField = URL,
        savedUrl = URL,
        stream = StreamState.Connected(URL, NOW - (2 * 3_600_000 + 13 * 60_000), summary.counts()),
        test = Outcome.Done("Reached box.tail1234.ts.net in 180 ms: 10 clones, 2 need you, 4 working, 3 idle, 2 offline."),
        nodes = watch,
        notificationsAllowed = true,
        localNetworkAllowed = true,
        fleet = FleetSnapshot.of(summary, NOW),
        feed = feed,
    )

    val afterEvent = connected.copy(
        stream = StreamState.Connected(URL, NOW - (2 * 3_600_000 + 13 * 60_000), summaryAfter.counts()),
        fleet = FleetSnapshot.of(summaryAfter, NOW),
        feed = FeedItem.add(feed, newEvent),
    )

    val reconnecting = connected.copy(
        stream = StreamState.Retrying(URL, NOW + 4_000, "failed to connect to box.tail1234.ts.net/100.101.7.12 (port 443)"),
        test = Outcome.Failed("Failed: timeout"),
        nodes = Nodes.Found(emptyList()),
        fleet = FleetSnapshot.of(summary, NOW - 6 * 60_000),
        notificationsAllowed = false,
    )

    val empty = SettingsUi(
        urlField = "",
        savedUrl = null,
        stream = StreamState.NoServer,
        nodes = Nodes.Found(emptyList()),
        notificationsAllowed = false,
        localNetworkAllowed = false,
    )

    val testing = connected.copy(test = Outcome.Running)

    object NoActions : SettingsActions {
        override fun onUrlChange(text: String) = Unit
        override fun save() = Unit
        override fun test() = Unit
        override fun setHold(on: Boolean) = Unit
        override fun allowNotifications() = Unit
        override fun allowLocalNetwork() = Unit
        override fun refreshNodes() = Unit
        override fun syncToWatch() = Unit
    }
}
