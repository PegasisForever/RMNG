package dev.rmng.watch.wear.talk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import dev.rmng.watch.shared.VoiceSession
import dev.rmng.watch.wear.MainActivity
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.graph
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * Holds the app in the foreground during a Talk call, so the mic keeps working with the screen
 * off: a `microphone` foreground service. It runs only while a call does.
 *
 * Its notification is one silent, low-importance line, "Talking about <session>", with End. It
 * asks for no Live Update or Ongoing Activity. The service also holds the call's audio focus
 * ([TalkController.focus] hears when a phone call takes it) and a partial wake lock, and lets
 * go of both when it stops.
 */
class TalkService : Service() {
    private var focus: AudioFocusRequest? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val talk = graph.talk
        if (intent?.action == ACTION_END) {
            talk.end()
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty()
        try {
            startForeground(NOTIFICATION_ID, notification(title), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            // Started from the background, or without RECORD_AUDIO: the call cannot hold the mic.
            Log.w(TAG, "foreground start refused", e)
            talk.serviceFailed(e.message ?: e.javaClass.simpleName)
            stopSelf()
            return START_NOT_STICKY
        }
        started = true
        // The call may have ended while the service started.
        if (!talk.busy) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (focus == null) requestFocus(talk)
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rmng:talk")
                ?.apply { acquire(WAKE_LIMIT_MS) }
        }
        return START_NOT_STICKY
    }

    private fun requestFocus(talk: TalkController) {
        val audio = getSystemService(AudioManager::class.java) ?: return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> talk.focus(lost = false)
                    AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> talk.focus(lost = true)
                }
            }
            .build()
        focus = request
        // Delayed while a phone call holds the audio: the call pauses, resumes on the later
        // AUDIOFOCUS_GAIN, and ends if that does not come within TalkConfig.focusEndMs. A
        // refusal pauses it the same way, and no gain follows.
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) talk.focus(lost = true)
    }

    override fun onDestroy() {
        started = false
        focus?.let { getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(it) }
        focus = null
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun notification(title: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Talk", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown only during a Talk call"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val end = PendingIntent.getService(this, 1, Intent(this, TalkService::class.java).setAction(ACTION_END), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Talking about ${title.ifBlank { "a session" }}")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "End", end).build())
            .build()
    }

    companion object {
        private const val TAG = "RmngTalk"
        private const val CHANNEL = "talk"
        private const val NOTIFICATION_ID = 7
        private const val ACTION_END = "dev.rmng.watch.TALK_END"
        private const val EXTRA_TITLE = "title"
        /** A bound on the wake lock, should the service outlive its call. */
        private val WAKE_LIMIT_MS = TimeUnit.HOURS.toMillis(2)

        /**
         * True once the service called startForeground, until it is destroyed. Main thread only.
         * A service the call ends before then stops itself in [onStartCommand]: stopping it
         * earlier would break the foreground start's promise.
         */
        internal var started = false

        fun intent(context: Context, title: String): Intent =
            Intent(context, TalkService::class.java).putExtra(EXTRA_TITLE, title)
    }
}

/** [TalkHost] over [TalkService]. */
class ServiceTalkHost(private val context: Context) : TalkHost {
    override fun start(title: String) {
        try {
            context.startForegroundService(TalkService.intent(context, title))
        } catch (e: Exception) {
            Log.w("RmngTalk", "service not started", e)
            context.graph.talk.serviceFailed(e.message ?: e.javaClass.simpleName)
        }
    }

    override fun stop() {
        main.post { if (TalkService.started) context.stopService(Intent(context, TalkService::class.java)) }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
}

/**
 * [TalkPlatform] on the watch. The Gemini socket gets an OkHttp client of its own, bound to the
 * call's network with `Network.socketFactory` (design 6.1): Wi-Fi when it is up or comes up
 * within [WIFI_WAIT_MS], else the default network. The RMNG transport keeps its own path.
 *
 * The call holds its own Wi-Fi request for as long as it uses Wi-Fi, so the watch keeps Wi-Fi
 * up with the screen off. Each connection, a reconnect too, binds to the Wi-Fi network the
 * request has now. When there is none, it goes over the default network.
 */
class AndroidTalkPlatform(context: Context) : TalkPlatform {
    private val app = context.applicationContext
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    /** The Wi-Fi network the call's request has now, or null. Set from the callback's thread. */
    @Volatile private var network: Network? = null
    /** The request is held for the call, past [prepareNetwork]'s wait. */
    @Volatile private var holding = false
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var http: OkHttpClient? = null

    override suspend fun prepareNetwork() {
        // Asked even when Wi-Fi is up already: the request is what keeps it up during the call.
        val first = withTimeoutOrNull(WIFI_WAIT_MS) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(n: Network) {
                        if (cont.isActive) cont.resume(n) else if (holding) network = n
                    }

                    override fun onLost(n: Network) {
                        if (network == n) network = null
                    }
                }
                callback = cb
                cm.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
            }
        }
        if (first == null) {
            unregister()
            return
        }
        network = first
        holding = true
    }

    override fun link(scope: CoroutineScope, mint: suspend () -> VoiceSession): LiveLink {
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        http = client
        // Picked at each connect, so a reconnect after Wi-Fi went uses the network there is.
        val connector = LiveConnector { url, headers, listener ->
            val wifi = network
            val bound = if (wifi != null) client.newBuilder().socketFactory(wifi.socketFactory).build() else client
            OkHttpLiveConnector(bound).connect(url, headers, listener)
        }
        return LiveClient(connector, scope, mint)
    }

    override fun audio(sink: AudioSink, fullDuplex: Boolean): CallAudio {
        val mic = AndroidMic.open()
        val out = try {
            AndroidVoiceOutput.open()
        } catch (e: Exception) {
            mic.release()
            throw e
        }
        return AudioEngine(mic, out, sink, fullDuplex)
    }

    override fun screenOn(): Boolean = app.getSystemService(PowerManager::class.java)?.isInteractive != false

    override fun release() {
        holding = false
        unregister()
        network = null
        http?.let {
            it.dispatcher.executorService.shutdown()
            it.connectionPool.evictAll()
        }
        http = null
    }

    private fun unregister() {
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
    }

    private companion object {
        /** A tuning value: the Voice test measures how long Wi-Fi takes to come up. */
        const val WIFI_WAIT_MS = 3_000L
    }
}
