package dev.rmng.watch.phone

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.rmng.watch.phone.ui.AttentionFeed
import dev.rmng.watch.phone.ui.ConnectionDot
import dev.rmng.watch.phone.ui.FleetRing
import dev.rmng.watch.phone.ui.Icons
import dev.rmng.watch.phone.ui.Link
import dev.rmng.watch.phone.ui.LocalNow
import dev.rmng.watch.phone.ui.Motion
import dev.rmng.watch.phone.ui.RmngColors
import dev.rmng.watch.phone.ui.RmngTheme
import dev.rmng.watch.phone.ui.RollingNumber
import dev.rmng.watch.phone.ui.TestButton
import dev.rmng.watch.phone.ui.WatchGlyph
import dev.rmng.watch.phone.ui.rememberTestPhase
import dev.rmng.watch.shared.FleetCounts
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay

/** What the settings screen can ask for. [MainActivity] wires it to the view model and Android. */
interface SettingsActions {
    fun onUrlChange(text: String)
    fun save()
    fun test()
    fun setHold(on: Boolean)
    fun allowNotifications()
    fun allowLocalNetwork()
    fun refreshNodes()
    fun syncToWatch()
}

/**
 * The companion's one screen: the hero card (the live fleet ring, the stream's connection and
 * the watch's), the server URL with Test, the stream switch, the feed of recent attention
 * events, then permissions and the watch. Pure: everything comes from [ui] and goes to [actions].
 */
@Composable
fun SettingsScreen(ui: SettingsUi, actions: SettingsActions) {
    val now = rememberNow()
    // The Surface sets the content color, so plain Text reads light on the dark background.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Content(ui, actions, now)
    }
}

@Composable
private fun Content(ui: SettingsUi, actions: SettingsActions, now: Long) {
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Header(ui)
        HeroCard(ui, now)
        ServerCard(ui, actions)
        StreamCard(ui, actions)
        SectionTitle("Recent attention")
        AttentionFeed(ui.feed, ui.fleet?.attention?.toSet().orEmpty(), now)
        PermissionsCard(ui, actions)
        WatchCard(ui, actions)
        Spacer(Modifier.height(24.dp))
    }
}

/** The wall clock, once a second. */
@Composable
private fun rememberNow(): Long {
    val clock = LocalNow.current
    val now by produceState(clock(), clock) {
        while (true) {
            value = clock()
            delay(1_000)
        }
    }
    return now
}

@Composable
private fun Header(ui: SettingsUi) {
    Column(Modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp)) {
        Text("RMNG Watch", style = MaterialTheme.typography.headlineSmall)
        Text(
            ui.savedUrl?.let(AttentionText::host) ?: "Not set up yet",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// The hero card
// ---------------------------------------------------------------------------------------------

@Composable
private fun HeroCard(ui: SettingsUi, now: Long) {
    val fleet = ui.fleet
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(32.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FleetRing(
            fleet?.clones,
            live = ui.live,
            diameter = 264.dp,
            modifier = Modifier.semantics { contentDescription = ringDescription(ui) },
        ) {
            RingCenter(ui, now)
        }
        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            LinkStatus(ui.stream, now, Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            WatchStatus(ui.nodes)
        }
    }
}

private fun ringDescription(ui: SettingsUi): String {
    val counts = ui.fleet?.counts ?: return "No fleet yet"
    return "Fleet: ${AttentionText.counts(counts)}" + if (ui.live) "" else ", from the last summary"
}

@Composable
private fun RingCenter(ui: SettingsUi, now: Long) {
    val counts = ui.fleet?.counts
    val needs = counts?.attention ?: 0
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (counts == null && ui.savedUrl == null) {
            Icon(Icons.Watch, contentDescription = null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(52.dp).padding(bottom = 8.dp))
        } else {
            RollingNumber(
                counts?.attention,
                style = MaterialTheme.typography.displayLarge.copy(fontSize = 72.sp, lineHeight = 72.sp, fontWeight = FontWeight.Bold),
                color = if (needs > 0) RmngColors.AttnHi else MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            when {
                counts != null -> "need you"
                ui.savedUrl == null -> "Not set up"
                else -> "No summary yet"
            },
            style = MaterialTheme.typography.labelLarge,
            color = if (needs > 0) RmngColors.AttnTx else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        if (counts != null) {
            CountsLine(counts)
            if (!ui.live) {
                val at = ui.fleet.savedAt
                Text(
                    if (at != null) "as of ${AttentionText.ago(at, now).let { if (it == "now") "just now" else "$it ago" }}" else "cached",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        } else {
            Text(
                if (ui.savedUrl == null) "Add your server below" else "Waiting for the stream",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * "4 working · 2 idle · 1 offline", each count rolling on its own, in its phrase's color and
 * heavier than the words, as on the watch. The watch sets the counts at 650. The platform face
 * draws 650 no heavier than 500 under Robolectric, so the counts are Bold.
 */
@Composable
private fun CountsLine(counts: FleetCounts) {
    val style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium)
    val count = style.copy(fontWeight = FontWeight.Bold)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically) {
        RollingNumber(counts.working, style = count, color = RmngColors.WorkTx)
        Text(" working", style = style, color = RmngColors.WorkTx)
        Text(" · ", style = style, color = muted)
        RollingNumber(counts.idle, style = count, color = muted)
        Text(" idle", style = style, color = muted)
        if (counts.offline > 0) {
            Text(" · ", style = style, color = muted)
            RollingNumber(counts.offline, style = count, color = RmngColors.OffTx)
            Text(" offline", style = style, color = RmngColors.OffTx)
        }
    }
}

@Composable
private fun LinkStatus(stream: StreamState, now: Long, modifier: Modifier) {
    val link = when (stream) {
        is StreamState.Connected -> Link.CONNECTED
        is StreamState.Connecting, is StreamState.Retrying -> Link.RECONNECTING
        else -> Link.OFF
    }
    val (title, detail) = when (stream) {
        StreamState.Off -> "Stream off" to "Hold the attention stream is off"
        StreamState.NoServer -> "No server" to "Enter the server URL below"
        is StreamState.Connecting -> "Connecting" to AttentionText.host(stream.url)
        is StreamState.Connected -> "Connected" to "Up ${AttentionText.uptime(stream.since, now)}"
        is StreamState.Retrying -> {
            val secs = ((stream.at - now + 999) / 1000).coerceAtLeast(0)
            "Reconnecting" to (if (secs > 0) "Next try in $secs s: ${stream.error}" else stream.error)
        }
        is StreamState.Paused -> "Stopped by Android" to stream.reason
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        ConnectionDot(link)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            AnimatedContent(
                targetState = title,
                transitionSpec = { fadeIn(tween(Motion.SHORT_MS)) togetherWith fadeOut(tween(Motion.MICRO_MS)) },
                label = "link title",
            ) { t -> Text(t, style = MaterialTheme.typography.titleSmall, maxLines = 1) }
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun WatchStatus(nodes: Nodes) {
    val found = (nodes as? Nodes.Found)?.nodes.orEmpty()
    val first = found.firstOrNull()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(112.dp)) {
            Text(
                when {
                    first != null && found.size > 1 -> "${found.size} watches"
                    first != null -> first.name
                    nodes is Nodes.Loading -> "Looking"
                    else -> "No watch"
                },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                when {
                    first != null -> if (first.nearby) "Nearby" else "Through the cloud"
                    nodes is Nodes.Failed -> "No Wearable API"
                    nodes is Nodes.Loading -> "for a watch"
                    else -> "Not connected"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (first != null) RmngColors.MineTx else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(4.dp))
        WatchGlyph(connected = first != null)
    }
}

// ---------------------------------------------------------------------------------------------
// Cards
// ---------------------------------------------------------------------------------------------

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
    )
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(title)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(16.dp)
                .animateContentSize(Motion.settle()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun OutcomeLine(outcome: Outcome?) {
    AnimatedVisibility(
        visible = outcome != null,
        enter = expandVertically(Motion.settle()) + fadeIn(tween(Motion.SHORT_MS)),
        exit = shrinkVertically(Motion.settle()) + fadeOut(tween(Motion.MICRO_MS)),
    ) {
        when (outcome) {
            null -> Unit
            Outcome.Running -> Hint("Working…")
            is Outcome.Done -> Text(outcome.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            is Outcome.Failed -> Text(outcome.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ServerCard(ui: SettingsUi, actions: SettingsActions) {
    Section("Server") {
        OutlinedTextField(
            value = ui.urlField,
            onValueChange = actions::onUrlChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Server URL") },
            placeholder = { Text("https://<machine>.<tailnet>.ts.net") },
            supportingText = if (ui.unsaved) ({ Text("Not saved yet") }) else null,
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = MaterialTheme.colorScheme.outline),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onDone = { actions.save() }),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = actions::save,
                enabled = ui.unsaved,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.height(48.dp),
            ) { Text("Save") }
            TestButton(rememberTestPhase(ui.test), onClick = actions::test)
        }
        OutcomeLine(ui.test)
        Hint("The phone reaches the server through its Tailscale. The watch goes through the phone.")
    }
}

@Composable
private fun StreamCard(ui: SettingsUi, actions: SettingsActions) {
    Section("Attention stream") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Hold the attention stream", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Notifies you when a clone stops working and keeps the watch tile current",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = ui.hold,
                onCheckedChange = actions::setHold,
                thumbContent = {
                    Icon(
                        if (ui.hold) Icons.Check else Icons.Close,
                        contentDescription = null,
                        modifier = Modifier.size(SwitchDefaults.IconSize),
                    )
                },
            )
        }
        Hint(
            "Reply, Mark seen and Mute work from the watch. After a phone restart, open this app " +
                "once if no watch was connected then. With no watch connected, Android allows 6 hours " +
                "of background data sync a day, and opening the app resets that.",
        )
    }
}

@Composable
private fun PermissionsCard(ui: SettingsUi, actions: SettingsActions) {
    Section("Permissions") {
        PermissionRow(Icons.Bell, "Notifications", ui.notificationsAllowed, actions::allowNotifications)
        ui.localNetworkAllowed?.let { allowed ->
            PermissionRow(Icons.Wifi, "Local network (a server on your LAN)", allowed, actions::allowLocalNetwork)
        }
    }
}

@Composable
private fun PermissionRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, allowed: Boolean, allow: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (allowed) "Allowed" else "Not allowed",
                style = MaterialTheme.typography.bodySmall,
                color = if (allowed) RmngColors.MineTx else MaterialTheme.colorScheme.error,
            )
        }
        if (!allowed) FilledTonalButton(onClick = allow) { Text("Allow") }
    }
}

@Composable
private fun WatchCard(ui: SettingsUi, actions: SettingsActions) {
    Section("Watch") {
        when (val nodes = ui.nodes) {
            Nodes.Loading -> Hint("Looking for connected watches…")
            is Nodes.Failed -> Text(nodes.text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            is Nodes.Found ->
                if (nodes.nodes.isEmpty()) {
                    Text("No watch connected. Pair one in the Wear OS app.", style = MaterialTheme.typography.bodyMedium)
                } else {
                    nodes.nodes.forEach { node ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Watch, contentDescription = null, tint = RmngColors.Mine, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(node.name, style = MaterialTheme.typography.bodyLarge)
                                Hint(if (node.nearby) "Connected over Bluetooth or Wi-Fi" else "Connected through the cloud")
                            }
                        }
                    }
                }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilledTonalButton(onClick = actions::syncToWatch, enabled = ui.savedUrl != null && ui.sync != Outcome.Running) {
                Icon(Icons.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Sync to watch")
            }
            OutlinedButton(onClick = actions::refreshNodes) {
                Icon(Icons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Refresh")
            }
        }
        OutcomeLine(ui.sync)
        Hint("Sync to watch sends the server URL, for when the watch talks to the server over its own Wi-Fi.")
    }
}

// ---------------------------------------------------------------------------------------------
// Preview
// ---------------------------------------------------------------------------------------------

@Preview(showBackground = true, backgroundColor = 0xFF000000, heightDp = 1600)
@Composable
private fun SettingsScreenPreview() {
    val url = "https://box.tail1234.ts.net"
    val summary = dev.rmng.watch.shared.WatchSummary(
        attention = listOf("a", "b"),
        clones = listOf(
            dev.rmng.watch.shared.CloneRow("a", "Add retry to the invoice webhook", dev.rmng.watch.shared.CloneState.IDLE, unread = true),
            dev.rmng.watch.shared.CloneRow("b", "pega-we-131", dev.rmng.watch.shared.CloneState.OFFLINE, unread = true),
            dev.rmng.watch.shared.CloneRow("c", "Fix login redirect", dev.rmng.watch.shared.CloneState.WORKING),
            dev.rmng.watch.shared.CloneRow("d", "Ledger tail", dev.rmng.watch.shared.CloneState.WORKING),
            dev.rmng.watch.shared.CloneRow("e", "Board drag and drop", dev.rmng.watch.shared.CloneState.IDLE),
        ),
    )
    RmngTheme {
        SettingsScreen(
            SettingsUi(
                urlField = url,
                savedUrl = url,
                stream = StreamState.Connected(url, System.currentTimeMillis() - 4_000_000, summary.counts()),
                test = Outcome.Done("Reached box.tail1234.ts.net in 180 ms: 5 clones, 2 need you, 2 working, 1 idle."),
                nodes = Nodes.Found(listOf(NodeRow("Pixel Watch 5", "abc", true))),
                notificationsAllowed = true,
                localNetworkAllowed = true,
                fleet = FleetSnapshot.of(summary),
                feed = listOf(FeedItem("a", "Add retry to the invoice webhook", "Done. Tests pass.\nShall I open the PR?", System.currentTimeMillis() - 120_000, dev.rmng.watch.shared.Agent.CLAUDE)),
            ),
            object : SettingsActions {
                override fun onUrlChange(text: String) = Unit
                override fun save() = Unit
                override fun test() = Unit
                override fun setHold(on: Boolean) = Unit
                override fun allowNotifications() = Unit
                override fun allowLocalNetwork() = Unit
                override fun refreshNodes() = Unit
                override fun syncToWatch() = Unit
            },
        )
    }
}
