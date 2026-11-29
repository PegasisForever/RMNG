package dev.rmng.watch.wear.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ListSubHeader
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import dev.rmng.watch.wear.core.QuickReplies
import dev.rmng.watch.wear.core.StatusText
import dev.rmng.watch.wear.core.TransportMode
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.rememberVoiceInput
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(onReplies: () -> Unit) {
    val graph = LocalContext.current.graph
    val prefs by graph.prefs.collectAsStateWithLifecycle()
    val serverUrl by graph.serverConfig.serverUrl.collectAsStateWithLifecycle(null)
    val status by graph.connection.status.collectAsStateWithLifecycle()
    val live by graph.fleet.live.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    // Typing a URL on the watch: the system input screen.
    val editServer = rememberVoiceInput("Server URL") { scope.launch { graph.serverConfig.save(it) } }
    val editDirect = rememberVoiceInput("Wi-Fi URL, for example http://192.168.1.20:9000") { scope.launch { graph.settings.setDirectUrl(it) } }

    ListScreen { spec ->
        item { Title("Settings", spec) }
        item { InfoLine(StatusText.linkLine(live, status, null, System.currentTimeMillis()), spec, maxLines = 2) }
        item {
            val fromPhone = serverUrl != null && serverUrl == prefs.phoneUrl
            Button(
                onClick = editServer::type,
                modifier = Modifier.listItem(this, spec),
                colors = ButtonDefaults.filledTonalButtonColors(),
                transformation = surface(spec),
                label = { Text("Server URL") },
                secondaryLabel = {
                    Text((serverUrl ?: "Not set") + if (fromPhone) " (phone)" else "", maxLines = 2, overflow = TextOverflow.Ellipsis)
                },
            )
        }
        item {
            Button(
                onClick = editDirect::type,
                modifier = Modifier.listItem(this, spec),
                colors = ButtonDefaults.filledTonalButtonColors(),
                transformation = surface(spec),
                label = { Text("Wi-Fi URL") },
                secondaryLabel = { Text(prefs.directUrl ?: "Same as the server URL", maxLines = 2, overflow = TextOverflow.Ellipsis) },
            )
        }
        if (prefs.directUrl != null) {
            item {
                Button(
                    onClick = { scope.launch { graph.settings.setDirectUrl(null) } },
                    modifier = Modifier.listItem(this, spec),
                    colors = ButtonDefaults.outlinedButtonColors(),
                    border = ButtonDefaults.outlinedButtonBorder(enabled = true),
                    transformation = surface(spec),
                    label = { Text("Use the server URL on Wi-Fi") },
                )
            }
        }
        item { ListSubHeader(modifier = Modifier.listItem(this, spec), transformation = surface(spec)) { Text("Transport") } }
        TransportMode.entries.forEach { mode ->
            item(key = "mode:" + mode.name) {
                RadioButton(
                    selected = prefs.mode == mode,
                    onSelect = { scope.launch { graph.settings.setMode(mode) } },
                    modifier = Modifier.listItem(this, spec),
                    transformation = surface(spec),
                    label = { Text(mode.label) },
                    secondaryLabel = {
                        Text(
                            when (mode) {
                                TransportMode.AUTO -> "Phone when near, else Wi-Fi"
                                TransportMode.PHONE -> "Through the phone app"
                                TransportMode.DIRECT -> "Wi-Fi to the server"
                            },
                            maxLines = 2,
                        )
                    },
                )
            }
        }
        item { ListSubHeader(modifier = Modifier.listItem(this, spec), transformation = surface(spec)) { Text("Voice and touch") } }
        item {
            Button(
                onClick = onReplies,
                modifier = Modifier.listItem(this, spec),
                colors = ButtonDefaults.filledTonalButtonColors(),
                transformation = surface(spec),
                label = { Text("Quick replies") },
                secondaryLabel = { Text("${prefs.quickReplies.size} replies") },
            )
        }
        item {
            SwitchButton(
                checked = prefs.autoRead,
                onCheckedChange = { on -> scope.launch { graph.settings.setAutoRead(on) } },
                modifier = Modifier.listItem(this, spec),
                transformation = surface(spec),
                label = { Text("Auto read aloud") },
                secondaryLabel = { Text("New replies on a session screen", maxLines = 2) },
            )
        }
        item {
            SwitchButton(
                checked = prefs.haptics,
                onCheckedChange = { on -> scope.launch { graph.settings.setHaptics(on) } },
                modifier = Modifier.listItem(this, spec),
                transformation = surface(spec),
                label = { Text("Haptics") },
            )
        }
    }
}

/** The quick replies list: tap one to edit it, or add one. */
@Composable
fun QuickRepliesScreen(onEdit: (Int) -> Unit) {
    val graph = LocalContext.current.graph
    val prefs by graph.prefs.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val add = rememberVoiceInput("New quick reply") { text ->
        scope.launch { graph.settings.setQuickReplies(QuickReplies.add(graph.prefs.value.quickReplies, text)) }
    }
    ListScreen { spec ->
        item { Title("Quick replies", spec) }
        itemsIndexed(prefs.quickReplies, key = { _, r -> r }) { i, reply ->
            Button(
                onClick = { onEdit(i) },
                modifier = Modifier.listItem(this, spec),
                colors = ButtonDefaults.filledTonalButtonColors(),
                transformation = surface(spec),
                label = { Text(reply, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            )
        }
        if (prefs.quickReplies.size < QuickReplies.MAX_COUNT) {
            item {
                Button(
                    onClick = add::type,
                    modifier = Modifier.listItem(this, spec),
                    transformation = surface(spec),
                    icon = { ButtonIcon(Icons.Add, null) },
                    label = { Text("Add") },
                )
            }
        }
        item {
            Button(
                onClick = { scope.launch { graph.settings.resetQuickReplies() } },
                modifier = Modifier.listItem(this, spec),
                colors = ButtonDefaults.outlinedButtonColors(),
                border = ButtonDefaults.outlinedButtonBorder(enabled = true),
                transformation = surface(spec),
                label = { Text("Reset to defaults") },
            )
        }
    }
}

/** One quick reply: edit, move up, delete. */
@Composable
fun QuickReplyEditScreen(index: Int, onDone: () -> Unit) {
    val graph = LocalContext.current.graph
    val prefs by graph.prefs.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val reply = prefs.quickReplies.getOrNull(index)
    val save = { list: List<String> -> scope.launch { graph.settings.setQuickReplies(list); onDone() } }
    val edit = rememberVoiceInput("Edit quick reply") { text -> save(QuickReplies.replace(graph.prefs.value.quickReplies, index, text)) }

    ListScreen { spec ->
        item { Title(reply ?: "Removed", spec) }
        if (reply != null) {
            item {
                Button(
                    onClick = edit::type,
                    modifier = Modifier.listItem(this, spec),
                    transformation = surface(spec),
                    icon = { ButtonIcon(Icons.Edit, null) },
                    label = { Text("Edit") },
                )
            }
            if (index > 0) {
                item {
                    Button(
                        onClick = { save(QuickReplies.moveUp(prefs.quickReplies, index)) },
                        modifier = Modifier.listItem(this, spec),
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        transformation = surface(spec),
                        icon = { ButtonIcon(Icons.Up, null) },
                        label = { Text("Move up") },
                    )
                }
            }
            item {
                Button(
                    onClick = { save(QuickReplies.remove(prefs.quickReplies, index)) },
                    modifier = Modifier.listItem(this, spec),
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    transformation = surface(spec),
                    icon = { ButtonIcon(Icons.Delete, null) },
                    label = { Text("Delete") },
                )
            }
        }
    }
}
