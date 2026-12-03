package dev.rmng.watch.wear.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.talk.VoiceProbe
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Settings, Voice test: runs [VoiceProbe] and lists what it found. Every line is also in
 * `adb logcat -s RmngVoiceProbe`. Leaving the screen stops the run and releases the mic.
 *
 * Under the results sits Talk's full duplex switch, off by default, kept here because the
 * test's echo canceler line is what decides it.
 */
@Composable
fun VoiceProbeScreen() {
    val context = LocalContext.current
    val graph = context.graph
    val scope = rememberCoroutineScope()
    val lines = remember { mutableStateListOf<String>() }
    var job by remember { mutableStateOf<Job?>(null) }
    var wifi by remember { mutableStateOf(false) }

    fun start(onWifi: Boolean) {
        if (job?.isActive == true) return
        lines.clear()
        job = scope.launch { VoiceProbe(context, graph.api).run(onWifi) { line -> scope.launch { lines += line } } }
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start(wifi) else lines += "The microphone permission was refused"
    }
    fun begin(onWifi: Boolean) {
        wifi = onWifi
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            start(onWifi)
        } else {
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    DisposableEffect(Unit) { onDispose { job?.cancel() } }

    val running = job?.isActive == true
    val prefs by graph.prefs.collectAsStateWithLifecycle()
    ListScreen { spec ->
        item { Title("Voice test", spec) }
        item {
            InfoLine(
                "Opens one Gemini Live call about a live session for about 30 seconds. It talks, and the mic sends 6 seconds of sound.",
                spec,
                maxLines = 5,
            )
        }
        item {
            Button(
                onClick = { begin(onWifi = false) },
                enabled = !running,
                modifier = Modifier.listItem(this, spec),
                transformation = surface(spec),
                label = { Text(if (running) "Running" else "Run") },
                secondaryLabel = { Text("Default network") },
            )
        }
        item {
            Button(
                onClick = { begin(onWifi = true) },
                enabled = !running,
                modifier = Modifier.listItem(this, spec),
                colors = ButtonDefaults.filledTonalButtonColors(),
                transformation = surface(spec),
                label = { Text("Run on Wi-Fi") },
                secondaryLabel = { Text("Asks for Wi-Fi first") },
            )
        }
        items(lines) { line -> InfoLine(line, spec, maxLines = 8) }
        if (lines.isNotEmpty()) item { InfoLine("All lines: adb logcat -s ${VoiceProbe.TAG}", spec) }
        item {
            SwitchButton(
                checked = prefs.talkFullDuplex,
                onCheckedChange = { on -> scope.launch { graph.settings.setTalkFullDuplex(on) } },
                modifier = Modifier.listItem(this, spec),
                transformation = surface(spec),
                label = { Text("Talk full duplex") },
                secondaryLabel = { Text("Mic open while Gemini talks. Only with the echo canceler on", maxLines = 3) },
            )
        }
    }
}
