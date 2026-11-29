package dev.rmng.watch.phone

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import dev.rmng.watch.shared.RelayCodec
import dev.rmng.watch.shared.RelayPaths
import dev.rmng.watch.shared.RelayServer
import dev.rmng.watch.shared.ServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * The watch's way to the server through the phone. Answers `/rmng/http` requests and pipes
 * `/rmng/sse...` channels, both with the [HttpTransport][dev.rmng.watch.shared.HttpTransport]
 * at the saved server URL. The work runs in [RelayHub], outside this service's lifetime:
 * Play services unbinds a listener service between events, and an open stream must outlive that.
 * While a stream is open, [RelayStreamService] keeps the process in the foreground.
 */
class RelayService : WearableListenerService() {
    override fun onRequest(nodeId: String, path: String, request: ByteArray): Task<ByteArray> =
        if (path == RelayPaths.HTTP) {
            RelayHub.answer(applicationContext, request)
        } else {
            Tasks.forResult(RelayCodec.encodeResponse(RelayCodec.errorResponse("unknown path $path", 404)))
        }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path.startsWith(RelayPaths.SSE_PREFIX)) RelayHub.open(applicationContext, channel)
    }

    override fun onChannelClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) {
        RelayHub.close(channel)
    }
}

/** The relay's work, in a process-wide scope. */
object RelayHub {
    private const val TAG = "RmngRelay"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pipes = Pipes<ChannelClient.Channel>()

    /** How many event streams the watch has open through the phone. */
    val open: StateFlow<Int> = pipes.open

    /** Answers one `/rmng/http` request. The task always completes with a reply. */
    fun answer(context: Context, request: ByteArray): Task<ByteArray> {
        val reply = TaskCompletionSource<ByteArray>()
        scope.launch {
            val bytes = try {
                val url = ServerConfig(context).load()
                if (url == null) {
                    RelayCodec.encodeResponse(RelayCodec.errorResponse(Backend.NO_SERVER, 503))
                } else {
                    RelayServer(Backend.relayTransport(url)).answer(request)
                }
            } catch (e: Exception) {
                RelayCodec.encodeResponse(RelayCodec.errorResponse(e.message ?: e.javaClass.simpleName))
            }
            reply.trySetResult(bytes)
        }
        return reply.task
    }

    /** Writes the server's event stream into [channel] until either side ends it. */
    fun open(context: Context, channel: ChannelClient.Channel) {
        val channels = Wearable.getChannelClient(context)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val out = channels.getOutputStream(channel).await()
                try {
                    val url = ServerConfig(context).load()
                    if (url == null) {
                        out.write(RelayCodec.streamErrorFrame(503, Backend.NO_SERVER).encodeToByteArray())
                        out.flush()
                    } else {
                        RelayServer(Backend.transport(url)).pipe(channel.path, out)
                    }
                } finally {
                    runCatching { out.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "pipe ${channel.path} failed", e)
            } finally {
                pipes.ended(channel, coroutineContext.job)
                withContext(NonCancellable) { runCatching { channels.close(channel).await() } }
            }
        }
        pipes.start(channel, job)
        // A pipe that runs while the app is in the background could be frozen by Android with
        // the watch showing "live". The attention stream's service already holds the foreground.
        if (!StreamStatus.state.value.running) RelayStreamService.start(context)
    }

    /** The watch closed [channel] (or it dropped): stops its pipe. */
    fun close(channel: ChannelClient.Channel) {
        pipes.close(channel)
    }
}

/**
 * The running pipes of [RelayHub] by key, and their count in [open]. A pipe leaves when it ends,
 * when [close] stops it, or when a second [start] for its key replaces it. Each change and its
 * count happen under one lock, so [open] never shows a stale count.
 */
internal class Pipes<K : Any> {
    private val jobs = HashMap<K, Job>()
    private val _open = MutableStateFlow(0)
    val open: StateFlow<Int> = _open

    /** Starts [job], a lazily started pipe for [key], and cancels the pipe it replaces. */
    fun start(key: K, job: Job) {
        synchronized(this) {
            jobs.put(key, job)?.cancel()
            _open.value = jobs.size
        }
        job.start()
    }

    /** The pipe [job] of [key] ended. A newer pipe for the same key stays. */
    @Synchronized
    fun ended(key: K, job: Job) {
        jobs.remove(key, job)
        _open.value = jobs.size
    }

    /** Stops the pipe of [key]. */
    @Synchronized
    fun close(key: K) {
        jobs.remove(key)?.cancel()
        _open.value = jobs.size
    }
}

/**
 * Holds the foreground (as `connectedDevice`: a watch streams through the phone) while
 * [RelayHub] has a pipe open, so Android does not freeze the process under a live watch screen.
 * It stops itself once no pipe has been open for [LINGER_MS], which also covers a stream that
 * reconnects. Started only when the attention stream's service is not running.
 *
 * Android may refuse the start while the app is in the background. The pipes then run as
 * before, and the watch's idle timeout reopens a stream that froze.
 */
class RelayStreamService : LifecycleService() {
    private var watcher: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val notifier = Notifier(this)
        notifier.ensureChannels()
        // Every startForegroundService call wants a startForeground call, even on a running service.
        try {
            ServiceCompat.startForeground(this, Notifier.ID_RELAY, notifier.relay(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground refused", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (watcher == null) {
            watcher = lifecycleScope.launch {
                RelayHub.open.collectLatest { n ->
                    if (n > 0) return@collectLatest
                    delay(LINGER_MS)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        running = true
    }

    override fun onDestroy() {
        running = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RmngRelay"
        private const val LINGER_MS = 10_000L

        @Volatile
        private var running = false

        /** Starts the service unless it runs. A refusal is logged: the pipes run without it. */
        fun start(context: Context) {
            if (running) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, RelayStreamService::class.java))
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException: the app is in the background.
                Log.w(TAG, "start refused", e)
            }
        }
    }
}
