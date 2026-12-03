package dev.rmng.watch.wear.talk

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.SendFailure
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * The device probe for Talk (design step 1): what this watch's audio and network can do, and
 * one real Gemini Live session opened with a token from `POST /api/voice/session`.
 *
 * Each finding is one line, passed to `report` and written to the log under [TAG], so
 * `adb logcat -s RmngVoiceProbe` shows them all. It holds the mic, the speaker and the network
 * only while [run] runs, and releases all of them when it returns or is cancelled.
 */
class VoiceProbe(private val context: Context, private val api: RmngApi) {
    /** @param wifi asks for a Wi-Fi network and binds the Live socket to it, else the default network. */
    @SuppressLint("MissingPermission") // The screen asks for RECORD_AUDIO before it runs this.
    suspend fun run(wifi: Boolean, report: (String) -> Unit) = withContext(Dispatchers.IO) {
        val say = { line: String ->
            Log.i(TAG, line)
            report(line)
        }
        say("device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        val record = openCapture(say)
        val track = openPlayback(say)
        var network: Network? = null
        var callback: ConnectivityManager.NetworkCallback? = null
        val cm = context.getSystemService(ConnectivityManager::class.java)
        try {
            if (record != null) captureCheck(record, say)
            if (track != null) toneCheck(track, say)
            if (wifi) {
                val started = System.currentTimeMillis()
                val got = requestWifi(cm)
                callback = got?.second
                network = got?.first
                say(if (network != null) "wifi: up after ${System.currentTimeMillis() - started} ms" else "wifi: no network within ${WIFI_WAIT_MS / 1000} s, using the default")
            }
            describeNetwork(cm, network ?: cm.activeNetwork, say)
            liveCheck(network, record, track, say)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            say("probe failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            record?.let {
                runCatching { it.stop() }
                it.release()
            }
            track?.let {
                runCatching { it.stop() }
                it.release()
            }
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
            say("done: mic, speaker and network released")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCapture(say: (String) -> Unit): AudioRecord? {
        say("aec: AcousticEchoCanceler.isAvailable=${AcousticEchoCanceler.isAvailable()}, NoiseSuppressor.isAvailable=${NoiseSuppressor.isAvailable()}")
        val min = AudioRecord.getMinBufferSize(LiveProtocol.INPUT_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) {
            say("capture: 16 kHz mono is not supported (getMinBufferSize=$min)")
            return null
        }
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, LiveProtocol.INPUT_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, FRAME_BYTES * 4))
        } catch (e: Exception) {
            say("capture: AudioRecord failed: ${e.message}")
            return null
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            say("capture: 16 kHz VOICE_COMMUNICATION did not initialize")
            record.release()
            return null
        }
        say("capture: 16 kHz VOICE_COMMUNICATION initialized, minBuffer=$min bytes")
        if (AcousticEchoCanceler.isAvailable()) {
            AcousticEchoCanceler.create(record.audioSessionId)?.let { aec ->
                val before = aec.enabled
                aec.enabled = true
                say("aec: attached, enabled before=$before after=${aec.enabled}")
            } ?: say("aec: create returned null")
        }
        if (NoiseSuppressor.isAvailable()) {
            NoiseSuppressor.create(record.audioSessionId)?.let { ns ->
                ns.enabled = true
                say("ns: attached, enabled=${ns.enabled}")
            }
        }
        return record
    }

    private fun captureCheck(record: AudioRecord, say: (String) -> Unit) {
        record.startRecording()
        val buf = ByteArray(FRAME_BYTES)
        var bytes = 0
        var sumSquares = 0.0
        val started = System.nanoTime()
        while (bytes < LiveProtocol.INPUT_BYTES_PER_MS * 1000) {
            val n = record.read(buf, 0, buf.size)
            if (n <= 0) {
                say("capture: read returned $n")
                break
            }
            for (i in 0 until n - 1 step 2) {
                val s = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
                sumSquares += s.toDouble() * s
            }
            bytes += n
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        val rms = if (bytes > 0) sqrt(sumSquares / (bytes / 2)) else 0.0
        say("capture: read ${bytes / 2} samples in $ms ms, level rms=${rms.toInt()} of 32767, routed to ${record.routedDevice?.productName ?: "unknown"}")
        record.stop()
    }

    private fun openPlayback(say: (String) -> Unit): AudioTrack? {
        val min = AudioTrack.getMinBufferSize(LiveProtocol.OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(LiveProtocol.OUTPUT_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min, LiveProtocol.OUTPUT_RATE * 2 / 5))
                .build()
            say("playback: 24 kHz VOICE_COMMUNICATION track state=${track.state}, minBuffer=$min bytes")
            track
        } catch (e: Exception) {
            say("playback: AudioTrack failed: ${e.message}")
            null
        }
    }

    private fun toneCheck(track: AudioTrack, say: (String) -> Unit) {
        val samples = LiveProtocol.OUTPUT_RATE * 4 / 10
        val pcm = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (sin(2 * PI * 440 * i / LiveProtocol.OUTPUT_RATE) * 6000).toInt()
            pcm[2 * i] = v.toByte()
            pcm[2 * i + 1] = (v shr 8).toByte()
        }
        track.play()
        val written = track.write(pcm, 0, pcm.size)
        Thread.sleep(500)
        say("playback: wrote $written bytes of a 440 Hz tone, head at ${track.playbackHeadPosition} of $samples frames, routed to ${track.routedDevice?.productName ?: "unknown"} (type ${track.routedDevice?.type})")
        track.pause()
        track.flush()
    }

    private suspend fun requestWifi(cm: ConnectivityManager): Pair<Network, ConnectivityManager.NetworkCallback>? =
        withTimeoutOrNull(WIFI_WAIT_MS) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) cont.resume(network to this)
                    }
                }
                cm.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
                cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(cb) } }
            }
        }

    private fun describeNetwork(cm: ConnectivityManager, network: Network?, say: (String) -> Unit) {
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        if (caps == null) {
            say("network: none")
            return
        }
        val transports = listOf(
            NetworkCapabilities.TRANSPORT_WIFI to "wifi",
            NetworkCapabilities.TRANSPORT_BLUETOOTH to "bluetooth",
            NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet",
            NetworkCapabilities.TRANSPORT_VPN to "vpn",
        ).filter { caps.hasTransport(it.first) }.joinToString("+") { it.second }.ifEmpty { "other" }
        val unconstrained = if (Build.VERSION.SDK_INT >= 36) {
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED).toString()
        } else {
            "n/a (API ${Build.VERSION.SDK_INT})"
        }
        say("network: $transports, down ${caps.linkDownstreamBandwidthKbps} kbps, up ${caps.linkUpstreamBandwidthKbps} kbps, not bandwidth constrained=$unconstrained")
    }

    private suspend fun liveCheck(network: Network?, record: AudioRecord?, track: AudioTrack?, say: (String) -> Unit) {
        val target = findSession() ?: run {
            say("live: no live agent session in the fleet to open a call about. Start one and run again")
            return
        }
        say("live: session ${target.second.take(8)} on ${target.first}")
        val minted = System.currentTimeMillis()
        val voice = try {
            api.voiceSession(target.first, target.second, TalkTools.NAMES)
        } catch (e: Exception) {
            say("live: POST /api/voice/session failed: ${SendFailure.of(e).reason}")
            return
        }
        say("live: token in ${System.currentTimeMillis() - minted} ms, model ${voice.model}, ${voice.tools.size} tools, expires ${voice.expiresAt}")
        val http = OkHttpClient.Builder()
            .apply { network?.let { socketFactory(it.socketFactory) } }
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        coroutineScope {
            val client = LiveClient(OkHttpLiveConnector(http), this, mint = { api.voiceSession(target.first, target.second, TalkTools.NAMES) })
            var firstAudioAt = 0L
            var audioBytes = 0L
            var tokens = 0
            var heard = ""
            val events = launch {
                client.events.collect { e ->
                    when (e) {
                        is LiveEvent.Audio -> {
                            if (firstAudioAt == 0L) firstAudioAt = System.currentTimeMillis()
                            audioBytes += e.pcm.size
                            track?.let {
                                if (it.playState != AudioTrack.PLAYSTATE_PLAYING) it.play()
                                it.write(e.pcm, 0, e.pcm.size)
                            }
                        }
                        is LiveEvent.Usage -> tokens = maxOf(tokens, e.totalTokens)
                        is LiveEvent.OutputTranscript -> heard += e.text
                        else -> {}
                    }
                }
            }
            try {
                val opened = System.currentTimeMillis()
                client.start(voice)
                val ready = withTimeoutOrNull(LIVE_WAIT_MS) { client.state.first { it is LiveClient.State.Ready || it is LiveClient.State.Closed } }
                if (ready !is LiveClient.State.Ready) {
                    say("live: no setupComplete within ${LIVE_WAIT_MS / 1000} s, state ${client.state.value}")
                    return@coroutineScope
                }
                val readyAt = System.currentTimeMillis()
                say("live: setupComplete ${readyAt - opened} ms after connect")
                withTimeoutOrNull(LIVE_WAIT_MS) { while (firstAudioAt == 0L) kotlinx.coroutines.delay(20) }
                if (firstAudioAt == 0L) {
                    say("live: no audio within ${LIVE_WAIT_MS / 1000} s of the opening turn")
                } else {
                    say("live: time to first audio ${firstAudioAt - readyAt} ms after the opening turn")
                }
                if (record != null) {
                    streamMic(record, client, say)
                }
                kotlinx.coroutines.delay(1_000)
                say("live: received ${audioBytes / (LiveProtocol.OUTPUT_RATE * 2 / 1000)} ms of model audio, $tokens tokens so far, captions: ${heard.take(160)}")
            } finally {
                client.close()
                events.cancel()
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    /** Streams [STREAM_MS] of mic audio in 40 ms frames and reports the send queue. */
    private suspend fun streamMic(record: AudioRecord, client: LiveClient, say: (String) -> Unit) = coroutineScope {
        val encoder = AudioFrameEncoder(FRAME_BYTES)
        val buf = ByteArray(FRAME_BYTES)
        var slowFrames = 0
        record.startRecording()
        val started = System.currentTimeMillis()
        while (isActive && System.currentTimeMillis() - started < STREAM_MS) {
            val n = record.read(buf, 0, buf.size)
            if (n <= 0) break
            client.sendAudio(encoder.encode(buf, n))
            if (client.link.value != LiveClient.Link.NORMAL) slowFrames++
        }
        record.stop()
        client.audioStreamEnd()
        val maxMs = client.queuedMs(client.maxQueueBytes.get())
        say("send queue: ${client.framesSent.get()} frames sent, ${client.framesDropped.get()} dropped, max queue ${client.maxQueueBytes.get()} bytes (about $maxMs ms of audio), $slowFrames frames while slow or stalled")
    }

    /** The first live session in the fleet, waiting ones first. */
    private suspend fun findSession(): Pair<String, String>? {
        val summary = api.summary()
        val clones = summary.clones.filter { (it.sessions?.let { s -> s.busy + s.waiting + s.idle } ?: 0) > 0 }
        for (clone in clones) {
            val sessions = runCatching { api.sessions(clone.id) }.getOrNull() ?: continue
            val pick = sessions.firstOrNull { it.status == SessionStatus.WAITING } ?: sessions.firstOrNull() ?: continue
            return clone.id to pick.id
        }
        return null
    }

    companion object {
        const val TAG = "RmngVoiceProbe"
        /** 40 ms of 16 kHz mono 16-bit audio. */
        const val FRAME_BYTES = LiveProtocol.INPUT_BYTES_PER_MS * 40
        private const val WIFI_WAIT_MS = 10_000L
        private const val LIVE_WAIT_MS = 15_000L
        private const val STREAM_MS = 6_000L
    }
}
