package dev.rmng.watch.wear.talk

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** What [AudioEngine] tells its call. Called from the audio threads: hand work off quickly. */
interface AudioSink {
    /** One encoded 40 ms frame of mic audio, for [LiveLink.sendAudio]. */
    fun frame(json: String)

    /** The mic gate closed while the model speaks or the call is paused, for [LiveLink.audioStreamEnd]. */
    fun micClosed()

    /** The mic gate opened again after the model's audio played out (half duplex). */
    fun micOpened()

    /** The model's audio for a finished turn played out. */
    fun drained()

    /** The mic stopped working during the call. */
    fun failed(reason: String)
}

/** The call's audio as [TalkCall] uses it: [AudioEngine] in the app, a fake in tests. */
interface CallAudio {
    /** Starts capture and playback. Before this nothing reads the mic. */
    fun start()

    /** Queues 24 kHz PCM from the model. */
    fun play(pcm: ByteArray)

    /** The model's turn ended (`generationComplete`, `turnComplete`): what is queued plays out. */
    fun modelTurnEnded()

    /** The server interrupted the model: drops what is queued, and the mic opens. */
    fun flush()

    /**
     * The operator tapped to interrupt: drops what is queued, opens the mic at once, and drops
     * the rest of the model's open turn until the server ends it.
     */
    fun interrupt()

    /** True while the model's turn is open or its audio still plays. */
    val modelSpeaking: Boolean

    /** The mic level, 0 to 1. Read it at draw time. */
    fun micLevel(): Float

    /** The playback level, 0 to 1. */
    fun outLevel(): Float

    /** Audio focus lost: the mic sends nothing, and playback stops and drops new audio until resumed. */
    fun pause(paused: Boolean)

    /** Stops both threads, which release the mic and the speaker on their way out. */
    fun release()
}

/** The mic: [AudioRecord] on the watch, a fake in tests. */
interface MicInput {
    fun start()

    /** Blocks until up to [size] bytes are read. Negative on an error. */
    fun read(buf: ByteArray, size: Int): Int

    /** Stops recording. Unblocks a [read] in progress. */
    fun stop()
    fun release()
}

/** The speaker: [AudioTrack] on the watch, a fake in tests. */
interface VoiceOutput {
    fun play()

    /** Pauses. Unblocks a [write] in progress, which returns short. */
    fun pause()

    /** Drops what was written and not played, and sets [playedFrames] back to 0. Call it paused. */
    fun flush()

    /** Blocks until written, or until [pause]. Returns the bytes written, negative on an error. */
    fun write(pcm: ByteArray, offset: Int, size: Int): Int

    /** Frames played since the last [flush]. */
    fun playedFrames(): Long
    fun release()
}

/**
 * The half-duplex gate (design 6.3): the mic stays closed while the model's audio plays, and
 * opens [tailMs] after the last of it played out. A tap opens it at once. In full duplex only
 * [paused] closes it. Pure and thread safe.
 */
class DuplexGate(private val fullDuplex: Boolean, private val tailMs: Long = TAIL_MS) {
    private var speaking = false
    private var quietFrom = Long.MIN_VALUE / 2
    private var paused = false

    /** The model's audio started. */
    @Synchronized
    fun modelStarted() {
        speaking = true
    }

    /** The model's audio played out at [now]. */
    @Synchronized
    fun modelDone(now: Long) {
        if (!speaking) return
        speaking = false
        quietFrom = now
    }

    /** The model was cut off: the mic opens at once. */
    @Synchronized
    fun interrupted() {
        speaking = false
        quietFrom = Long.MIN_VALUE / 2
    }

    @Synchronized
    fun pause(on: Boolean) {
        paused = on
    }

    /** True when the model's audio holds the gate closed, rather than a pause. */
    @Synchronized
    fun heldByModel(): Boolean = !fullDuplex && speaking

    /** Whether mic audio goes out at [now]. */
    @Synchronized
    fun open(now: Long): Boolean = !paused && (fullDuplex || (!speaking && now - quietFrom >= tailMs))

    companion object {
        /** The mic opens this long after the model's audio played out. A tuning value. */
        const val TAIL_MS = 250L
    }
}

/**
 * Capture and playback for one Talk call, as light as the watch needs (design 6.2):
 *
 * - The mic is read in 40 ms frames of 16 kHz PCM into one reused buffer on a thread of its
 *   own. Each open frame is encoded into one String ([AudioFrameEncoder]) and handed to
 *   [AudioSink.frame]. No resampling and no processing beyond the platform's echo canceler and
 *   noise suppressor, which [AndroidMic] attaches.
 * - The model's 24 kHz PCM is queued and written to the speaker on a second thread. Playback
 *   starts once [prebufferMs] is queued or the turn ends, and stops (paused and flushed) once
 *   the turn played out, so an idle call holds no running track.
 * - [DuplexGate] decides whether mic audio goes out. The level of each side is a mean of a
 *   quarter of the samples, for the orb.
 *
 * Neither thread spins: the mic thread blocks on the mic, and the playback thread blocks on
 * its queue, polling every [POLL_MS] only while audio waits to play out. [release] ends both,
 * and each releases its own device.
 */
class AudioEngine(
    private val mic: MicInput,
    private val out: VoiceOutput,
    private val sink: AudioSink,
    fullDuplex: Boolean,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    prebufferMs: Long = PREBUFFER_MS,
    /** False in tests, which run [captureStep] and [playStep] themselves. */
    private val threads: Boolean = true,
) : CallAudio {
    val gate = DuplexGate(fullDuplex)

    private val frame = ByteArray(FRAME_BYTES)
    private val encoder = AudioFrameEncoder(FRAME_BYTES)
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val prebufferFrames = LiveProtocol.OUTPUT_RATE * prebufferMs / 1000

    @Volatile private var running = false
    /** Focus is lost: model audio is dropped as it arrives. */
    @Volatile private var paused = false
    @Volatile private var mic01 = 0f
    @Volatile private var out01 = 0f

    // Playback state, under [lock].
    private val lock = Any()
    /** Frames written since the last flush. */
    private var written = 0L
    private var playing = false
    private var turnOpen = false
    /** Model audio is queued or plays. */
    private var speaking = false
    /** A tap cut the model off: the rest of its open turn is dropped. */
    private var dropTurn = false
    /** Bumped by every flush, so a write in progress drops the rest of its chunk. */
    private var flushes = 0

    // Mic thread state.
    private var gateWasOpen = true
    private var closedForModel = false
    private var readErrors = 0

    private var micThread: Thread? = null
    private var playThread: Thread? = null

    override val modelSpeaking: Boolean get() = synchronized(lock) { speaking }

    override fun micLevel(): Float = mic01

    override fun outLevel(): Float = out01

    override fun start() {
        if (running) return
        running = true
        mic.start()
        if (!threads) return
        micThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                while (running && captureStep()) Unit
            } finally {
                runCatching { mic.stop() }
                runCatching { mic.release() }
            }
        }, "talk-mic").apply { start() }
        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                while (running && playStep()) Unit
            } finally {
                runCatching { out.pause() }
                runCatching { out.flush() }
                runCatching { out.release() }
            }
        }, "talk-speaker").apply { start() }
    }

    override fun play(pcm: ByteArray) {
        if (paused) return
        synchronized(lock) {
            if (dropTurn) return
            turnOpen = true
            speaking = true
        }
        gate.modelStarted()
        queue.offer(pcm)
    }

    override fun modelTurnEnded() {
        synchronized(lock) {
            turnOpen = false
            dropTurn = false
        }
        queue.offer(WAKE)
    }

    override fun flush() {
        drop(keepTurn = false)
    }

    override fun interrupt() {
        drop(keepTurn = true)
    }

    private fun drop(keepTurn: Boolean) {
        synchronized(lock) {
            queue.clear()
            flushes++
            runCatching { out.pause() }
            runCatching { out.flush() }
            written = 0
            playing = false
            speaking = false
            dropTurn = keepTurn && turnOpen
            turnOpen = false
        }
        out01 = 0f
        gate.interrupted()
    }

    override fun pause(paused: Boolean) {
        this.paused = paused
        gate.pause(paused)
        if (paused) drop(keepTurn = true)
    }

    override fun release() {
        if (!running) {
            // Never started: the devices were opened, so release them here.
            runCatching { mic.release() }
            runCatching { out.release() }
            return
        }
        running = false
        queue.offer(WAKE)
        runCatching { out.pause() }
        runCatching { mic.stop() }
        if (!threads) {
            runCatching { mic.release() }
            runCatching { out.release() }
        }
    }

    /** Reads and handles one mic frame. False ends the mic thread. Internal for tests. */
    internal fun captureStep(): Boolean {
        val n = mic.read(frame, FRAME_BYTES)
        if (!running) return false
        if (n < 0) {
            if (++readErrors >= MAX_READ_ERRORS) {
                sink.failed("the microphone stopped (error $n)")
                return false
            }
            return true
        }
        readErrors = 0
        mic01 = level(frame, n)
        val open = gate.open(clock())
        if (open != gateWasOpen) {
            gateWasOpen = open
            if (open) {
                if (closedForModel) sink.micOpened()
            } else {
                closedForModel = gate.heldByModel()
                sink.micClosed()
            }
        }
        if (open && n > 0) sink.frame(encoder.encode(frame, n))
        return true
    }

    /** Plays one queued chunk, or checks whether playback drained. False ends the thread. Internal for tests. */
    internal fun playStep(waitMs: Long = POLL_MS): Boolean {
        val waiting = synchronized(lock) { speaking }
        val chunk = if (waiting) queue.poll(waitMs, TimeUnit.MILLISECONDS) else queue.take()
        if (!running) return false
        if (chunk != null && chunk !== WAKE) write(chunk)
        checkDrained()
        return true
    }

    private fun write(chunk: ByteArray) {
        val frames = chunk.size / 2L
        val mine = synchronized(lock) {
            if (!playing && written + frames > prebufferFrames) {
                out.play()
                playing = true
            }
            flushes
        }
        out01 = level(chunk, chunk.size)
        var off = 0
        while (off < chunk.size && running) {
            val n = out.write(chunk, off, chunk.size - off)
            if (n <= 0 || synchronized(lock) { flushes != mine }) break
            off += n
        }
        synchronized(lock) {
            if (flushes == mine) {
                written += off / 2
            } else {
                // A flush landed while the write ran, and the write may have put the rest of the
                // chunk into the flushed track. Only this thread writes, so drop it again.
                runCatching { out.flush() }
            }
        }
    }

    private fun checkDrained() {
        val done = synchronized(lock) {
            if (!speaking || turnOpen || queue.isNotEmpty()) return
            if (!playing && written > 0) {
                // A turn shorter than the prebuffer.
                out.play()
                playing = true
            }
            if (out.playedFrames() < written) return
            runCatching { out.pause() }
            runCatching { out.flush() }
            written = 0
            playing = false
            speaking = false
            true
        }
        if (done) {
            out01 = 0f
            gate.modelDone(clock())
            sink.drained()
        }
    }

    companion object {
        /** 40 ms of 16 kHz mono 16-bit audio. */
        const val FRAME_BYTES = LiveProtocol.INPUT_BYTES_PER_MS * 40
        /** Model audio queued before playback starts. A tuning value (design 6.2: about 200 ms). */
        const val PREBUFFER_MS = 200L
        /** How often the playback thread checks the speaker while audio plays out. */
        const val POLL_MS = 20L
        private const val MAX_READ_ERRORS = 3
        /** Wakes the playback thread with nothing to play. */
        private val WAKE = ByteArray(0)

        /** The mean magnitude of every fourth sample of [pcm]'s first [n] bytes, 0 to 1. */
        fun level(pcm: ByteArray, n: Int): Float {
            var sum = 0L
            var count = 0
            var i = 0
            while (i + 1 < n) {
                val s = (pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)
                sum += abs(s)
                count++
                i += 8
            }
            if (count == 0) return 0f
            return (sum.toFloat() / count / LEVEL_FULL).coerceIn(0f, 1f)
        }

        /** The mean magnitude that fills the orb: loud speech close to the watch. A guess to tune. */
        private const val LEVEL_FULL = 6_000f
    }
}

/** The mic could not be opened: the call does not start. */
class MicUnavailable(message: String) : Exception(message)

/**
 * The watch's mic for Talk: [AudioRecord] from `VOICE_COMMUNICATION` at 16 kHz mono, with the
 * platform's echo canceler and noise suppressor when the watch has them.
 */
class AndroidMic private constructor(private val record: AudioRecord) : MicInput {
    private val effects = mutableListOf<android.media.audiofx.AudioEffect>()

    override fun start() = record.startRecording()
    override fun read(buf: ByteArray, size: Int): Int = record.read(buf, 0, size)
    override fun stop() = record.stop()
    override fun release() {
        effects.forEach { runCatching { it.release() } }
        record.release()
    }

    companion object {
        private const val TAG = "RmngTalk"

        /** Opens the mic. Throws [MicUnavailable] when the watch cannot record. */
        @SuppressLint("MissingPermission") // The session screen asks for RECORD_AUDIO before a call starts.
        fun open(): AndroidMic {
            val rate = LiveProtocol.INPUT_RATE
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) throw MicUnavailable("16 kHz capture is not supported")
            val record = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, AudioEngine.FRAME_BYTES * 4))
            } catch (e: Exception) {
                throw MicUnavailable(e.message ?: "the microphone did not open")
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw MicUnavailable("the microphone is busy")
            }
            val mic = AndroidMic(record)
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(record.audioSessionId)?.let {
                    it.enabled = true
                    mic.effects += it
                    Log.i(TAG, "echo canceler on: ${it.enabled}")
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(record.audioSessionId)?.let {
                    it.enabled = true
                    mic.effects += it
                }
            }
            return mic
        }
    }
}

/** The watch's speaker for Talk: a 24 kHz mono [AudioTrack] for voice, in streaming mode. */
class AndroidVoiceOutput private constructor(private val track: AudioTrack) : VoiceOutput {
    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun flush() = track.flush()
    override fun write(pcm: ByteArray, offset: Int, size: Int): Int = track.write(pcm, offset, size)
    override fun playedFrames(): Long = track.playbackHeadPosition.toLong() and 0xffffffffL
    override fun release() = track.release()

    companion object {
        /** Holds 500 ms, more than the prebuffer, so the first write never blocks before play. */
        private const val BUFFER_MS = 500

        fun open(): AndroidVoiceOutput {
            val rate = LiveProtocol.OUTPUT_RATE
            val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(min, rate * 2 * BUFFER_MS / 1000))
                    .build()
            } catch (e: Exception) {
                throw MicUnavailable("the speaker did not open: ${e.message}")
            }
            return AndroidVoiceOutput(track)
        }
    }
}
