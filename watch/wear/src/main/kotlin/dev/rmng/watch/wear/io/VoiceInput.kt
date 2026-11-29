package dev.rmng.watch.wear.io

import android.Manifest
import android.app.Activity
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.wear.input.RemoteInputIntentHelper
import androidx.wear.input.wearableExtender

/** Starts voice or keyboard input. Results arrive in the callback given to [rememberVoiceInput]. */
class VoiceInput internal constructor(private val onSpeak: () -> Unit, private val onType: () -> Unit) {
    /** The system speech recognizer, or the system input screen when there is none. */
    fun speak() = onSpeak()

    /** The system input screen: keyboard, dictation and the [choices] as canned replies. */
    fun type() = onType()
}

/**
 * Voice in: `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` through an activity result launcher,
 * falling back to `RemoteInputIntentHelper` (keyboard, dictation) when no recognizer activity
 * exists. [onText] gets the trimmed text, never a blank one.
 */
@Composable
fun rememberVoiceInput(prompt: String, choices: List<String> = emptyList(), onText: (String) -> Unit): VoiceInput {
    val current by rememberUpdatedState(onText)
    val currentPrompt by rememberUpdatedState(prompt)
    val currentChoices by rememberUpdatedState(choices)

    val typeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val text = result.data?.let { RemoteInput.getResultsFromIntent(it) }?.getCharSequence(RESULT_KEY)?.toString()?.trim()
        if (!text.isNullOrEmpty()) current(text)
    }
    val speakLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        if (!text.isNullOrEmpty()) current(text)
    }

    return remember(typeLauncher, speakLauncher) {
        val type = { typeLauncher.launch(remoteInputIntent(currentPrompt, currentChoices)) }
        VoiceInput(
            onSpeak = {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, currentPrompt)
                try {
                    speakLauncher.launch(intent)
                } catch (_: ActivityNotFoundException) {
                    type()
                }
            },
            onType = type,
        )
    }
}

private const val RESULT_KEY = "rmng_text"

/** The orb is open: [now] for Interrupt, [from] the bounds of the button it grows from. */
data class OrbRequest(val now: Boolean, val from: Rect?)

/**
 * Voice in for the session and chat screens (`watch/design/DESIGN.md`, signature element 6). [speak] opens
 * the voice orb on the in-app recognizer ([capture]) when the watch has a recognition service
 * and the app has the microphone, asking for RECORD_AUDIO the first time. Without a service,
 * or once the permission was refused, it falls back to the system recognizer
 * (`RecognizerIntent`, no orb), and from there to the system input screen (`RemoteInput`).
 */
@Stable
class Voice internal constructor(
    val capture: SpeechCapture,
    private val context: Context,
    private val askMic: (OrbRequest) -> Unit,
    private val system: (Boolean) -> Unit,
    private val keyboard: (Boolean) -> Unit,
    private val refused: () -> Boolean,
) {
    /** Non-null while the orb is open. */
    var orb: OrbRequest? by mutableStateOf(null)
        internal set

    fun speak(now: Boolean = false, from: Rect? = null) {
        val request = OrbRequest(now, from)
        when {
            !SpeechCapture.available(context) -> system(now)
            hasMic(context) -> orb = request
            refused() -> system(now)
            else -> askMic(request)
        }
    }

    /** The system input screen: keyboard, dictation and the quick replies. */
    fun type(now: Boolean = false) = keyboard(now)

    /** Closes the orb and stops listening. */
    fun close() {
        capture.cancel()
        orb = null
    }

    internal fun granted(request: OrbRequest, ok: Boolean) {
        if (ok) orb = request else system(request.now)
    }

    companion object {
        fun hasMic(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * A [Voice] for one screen. [onText] gets the text from the system fallbacks, with `now` true
 * for Interrupt. The orb's own result goes through the orb overlay, which knows where the
 * orb is for the bubble's flight.
 */
@Composable
fun rememberVoice(prompt: String, choices: List<String> = emptyList(), onText: (text: String, now: Boolean) -> Unit): Voice {
    val context = LocalContext.current
    val current by rememberUpdatedState(onText)
    val currentPrompt by rememberUpdatedState(prompt)
    val currentChoices by rememberUpdatedState(choices)
    var interrupt by rememberSaveable { mutableStateOf(false) }
    var refused by rememberSaveable { mutableStateOf(false) }
    var waiting by remember { mutableStateOf<OrbRequest?>(null) }
    val capture = remember { SpeechCapture(context) }
    DisposableEffect(capture) { onDispose { capture.destroy() } }

    val typeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val text = result.data?.let { RemoteInput.getResultsFromIntent(it) }?.getCharSequence(RESULT_KEY)?.toString()?.trim()
        if (!text.isNullOrEmpty()) current(text, interrupt)
    }
    val speakLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        if (!text.isNullOrEmpty()) current(text, interrupt)
    }
    val voiceRef = remember { arrayOfNulls<Voice>(1) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) refused = true
        waiting?.let { voiceRef[0]?.granted(it, ok) }
        waiting = null
    }

    return remember(typeLauncher, speakLauncher, micLauncher) {
        val keyboard = { now: Boolean ->
            interrupt = now
            typeLauncher.launch(remoteInputIntent(currentPrompt, currentChoices))
        }
        Voice(
            capture = capture,
            context = context,
            askMic = { request ->
                waiting = request
                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
            system = { now ->
                interrupt = now
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, currentPrompt)
                try {
                    speakLauncher.launch(intent)
                } catch (_: ActivityNotFoundException) {
                    keyboard(now)
                }
            },
            keyboard = keyboard,
            refused = { refused },
        ).also { voiceRef[0] = it }
    }
}

private fun remoteInputIntent(prompt: String, choices: List<String>): Intent {
    val input = RemoteInput.Builder(RESULT_KEY)
        .setLabel(prompt)
        .apply { if (choices.isNotEmpty()) setChoices(choices.toTypedArray()) }
        .wearableExtender {
            setEmojisAllowed(false)
            setInputActionType(EditorInfo.IME_ACTION_SEND)
        }
        .build()
    return RemoteInputIntentHelper.createActionRemoteInputIntent().also {
        RemoteInputIntentHelper.putRemoteInputsExtra(it, listOf(input))
    }
}
