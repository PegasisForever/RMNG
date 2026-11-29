package dev.rmng.watch.wear.io

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dev.rmng.watch.wear.core.SpeechText
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What is being read aloud: the screen row [key] (null for text with no row), the text the
 * engine says ([spoken], [SpeechText] of the row), and the range of the word it is on.
 */
data class Reading(val key: String?, val spoken: String, val start: Int = -1, val end: Int = -1)

/**
 * Text to speech with the assistant audio usage, so it plays on the watch speaker as a spoken
 * answer, not as media. The engine takes a few seconds to start after boot, so the app
 * creates this when it starts. Text spoken before the engine is ready waits for it.
 *
 * [reading] follows the engine word by word (`onRangeStart`) for the karaoke highlight.
 */
class Speaker(context: Context) : TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(context.applicationContext, this)
    private val ids = AtomicInteger()

    @Volatile private var ready = false
    @Volatile private var failed = false
    private val waiting = ArrayList<Pair<String?, String>>()
    private val utterances = ConcurrentHashMap<String, Pair<String?, String>>()

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking

    private val _reading = MutableStateFlow<Reading?>(null)
    val reading: StateFlow<Reading?> = _reading

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            failed = true
            return
        }
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _speaking.value = true
                utterances[utteranceId]?.let { (key, spoken) -> _reading.value = Reading(key, spoken) }
            }

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                val (key, spoken) = utterances[utteranceId] ?: return
                _reading.value = Reading(key, spoken, start, end)
            }

            override fun onDone(utteranceId: String?) {
                utterances.remove(utteranceId)
                if (!tts.isSpeaking) {
                    _speaking.value = false
                    _reading.value = null
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                utterances.remove(utteranceId)
                _speaking.value = false
                _reading.value = null
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                utterances.remove(utteranceId)
                _speaking.value = false
                _reading.value = null
            }
        })
        val queued = synchronized(waiting) { waiting.toList().also { waiting.clear() } }
        ready = true
        queued.forEachIndexed { i, (key, t) -> say(key, t, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD) }
    }

    /** False when the engine failed to start. */
    val available: Boolean get() = !failed

    /** Speaks [text] now, cutting off whatever is playing. [key] names the row it reads, for the highlight. */
    fun speak(text: String, key: String? = null) = enqueue(text, key, flush = true)

    /** Speaks [text] after whatever is playing. */
    fun enqueue(text: String, key: String? = null, flush: Boolean = false) {
        val clean = SpeechText.of(text)
        if (clean.isBlank() || failed) return
        if (!ready) {
            synchronized(waiting) {
                if (flush) waiting.clear()
                waiting += key to clean
            }
            return
        }
        say(key, clean, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD)
    }

    fun stop() {
        synchronized(waiting) { waiting.clear() }
        if (ready) tts.stop()
        utterances.clear()
        _speaking.value = false
        _reading.value = null
    }

    private fun say(key: String?, text: String, mode: Int) {
        val id = "rmng-${ids.incrementAndGet()}"
        utterances[id] = key to text
        tts.speak(text, mode, null, id)
    }
}
