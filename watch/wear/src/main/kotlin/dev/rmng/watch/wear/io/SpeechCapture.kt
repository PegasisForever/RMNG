package dev.rmng.watch.wear.io

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** What the in-app recognizer is doing. */
sealed interface Hearing {
    data object Idle : Hearing

    /** Opening the microphone. */
    data object Starting : Hearing

    /** Hearing the operator. [words] is the partial transcript so far. */
    data class Listening(val words: String) : Hearing

    /** The operator stopped speaking: waiting for the final words. */
    data class Thinking(val words: String) : Hearing

    /** The final transcript. */
    data class Heard(val text: String) : Hearing

    /** Nothing usable. [again] is true when trying again may work (no match, a timeout). */
    data class Missed(val reason: String, val again: Boolean) : Hearing
}

/**
 * The in-app speech recognizer behind the voice orb: `SpeechRecognizer` with partial
 * results, so the orb can show the words as they come and swell with the voice
 * ([level], from `onRmsChanged`). Needs RECORD_AUDIO. Create, use and destroy it on the main
 * thread: the recognizer calls back there.
 */
@Stable
class SpeechCapture(private val context: Context) {
    var hearing: Hearing by mutableStateOf(Hearing.Idle)
        private set

    /** The voice level, 0 to 1, lightly smoothed. Read it in the draw phase. */
    var level: Float by mutableFloatStateOf(0f)
        private set

    private var recognizer: SpeechRecognizer? = null
    private var cancelled = false

    /** Starts listening, or starts over. */
    fun start() {
        cancelled = false
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        hearing = Hearing.Starting
        level = 0f
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName),
        )
    }

    /** Stops listening and takes what was said so far ("Send now"). */
    fun finish() {
        val words = (hearing as? Hearing.Listening)?.words.orEmpty()
        hearing = Hearing.Thinking(words)
        recognizer?.stopListening()
    }

    fun cancel() {
        cancelled = true
        recognizer?.cancel()
        hearing = Hearing.Idle
        level = 0f
    }

    fun destroy() {
        cancelled = true
        recognizer?.destroy()
        recognizer = null
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!cancelled) hearing = Hearing.Listening("")
        }

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) {
            // About -2 dB in silence to 10 dB for a raised voice.
            val target = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            level += (target - level) * if (target > level) 0.6f else 0.25f
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            level = 0f
            val h = hearing
            if (h is Hearing.Listening) hearing = Hearing.Thinking(h.words)
        }

        override fun onError(error: Int) {
            level = 0f
            if (cancelled) return
            // What was heard so far still counts when the recognizer gives up at the end.
            val partial = when (val h = hearing) {
                is Hearing.Listening -> h.words
                is Hearing.Thinking -> h.words
                else -> ""
            }
            if (partial.isNotBlank() && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_CLIENT)) {
                hearing = Hearing.Heard(partial.trim())
                return
            }
            hearing = missed(error)
        }

        override fun onResults(results: Bundle?) {
            level = 0f
            if (cancelled) return
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            val partial = (hearing as? Hearing.Thinking)?.words ?: (hearing as? Hearing.Listening)?.words
            val best = text.ifEmpty { partial?.trim().orEmpty() }
            hearing = if (best.isEmpty()) Hearing.Missed(NO_MATCH, again = true) else Hearing.Heard(best)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (cancelled) return
            val words = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: return
            if (words.isEmpty()) return
            hearing = when (hearing) {
                is Hearing.Thinking -> Hearing.Thinking(words)
                else -> Hearing.Listening(words)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    companion object {
        const val NO_MATCH = "Didn't catch that"

        /** True when the watch has a speech recognition service the app can bind. */
        fun available(context: Context): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

        fun missed(error: Int): Hearing.Missed = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Hearing.Missed(NO_MATCH, again = true)
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> Hearing.Missed("No connection for speech", again = true)
            SpeechRecognizer.ERROR_AUDIO -> Hearing.Missed("The microphone failed", again = true)
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> Hearing.Missed("No microphone permission", again = false)
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> Hearing.Missed("Speech is busy", again = true)
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> Hearing.Missed("Too many tries, wait a moment", again = true)
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                Hearing.Missed("Speech is not available in this language", again = false)
            else -> Hearing.Missed("Speech stopped", again = true)
        }
    }
}
