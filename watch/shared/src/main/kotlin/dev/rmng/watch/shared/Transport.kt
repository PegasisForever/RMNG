package dev.rmng.watch.shared

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** One HTTP reply, whichever transport carried it. */
class TransportResponse(
    val status: Int,
    /** The Content-Type header, or null. */
    val contentType: String?,
    val body: ByteArray,
    /**
     * True when the phone relay dropped the body because it was too large to carry: [status]
     * is still the server's, and [body] is empty.
     */
    val truncated: Boolean = false,
) {
    val ok: Boolean get() = status in 200..299
    fun text(): String = body.decodeToString()
}

/** A non-2xx reply. [body] is the reply text, cut to 2000 chars. */
class RmngHttpException(val status: Int, val body: String, val path: String) :
    IOException("HTTP $status for $path: ${body.take(200)}")

/**
 * How [RmngApi] reaches the control server. [HttpTransport] goes straight to the server.
 * [RelayTransport] goes through the phone companion over the Wearable Data Layer.
 */
interface Transport {
    /** [path] starts with "/" and may carry a query. [body] is JSON text or null. */
    suspend fun request(method: String, path: String, body: String? = null): TransportResponse

    /**
     * GETs [path] as an event stream and emits its lines without terminators. The flow
     * completes when the connection ends and throws [RmngHttpException] on a non-2xx reply.
     * Collect it again (see [reconnecting]) to reconnect.
     */
    fun stream(path: String): Flow<String>
}

/** Talks to the control server at [baseUrl] (for example `https://box.tail1234.ts.net`) with OkHttp. */
class HttpTransport(
    baseUrl: String,
    private val client: OkHttpClient = defaultClient(),
    private val streamClient: OkHttpClient = streamClientOf(client),
) : Transport {
    val baseUrl: String = baseUrl.trim().trimEnd('/')

    override suspend fun request(method: String, path: String, body: String?): TransportResponse {
        val request = Request.Builder()
            .url(baseUrl + path)
            .method(method, requestBody(method, body))
            .build()
        return client.newCall(request).await()
    }

    override fun stream(path: String): Flow<String> {
        return blockingLines(onCancel = { it.cancel() }, open = { streamClient.newCall(streamRequest(path)) }) { call, send ->
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw resp.toException(path)
                val source = resp.body.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    send(line)
                }
            }
        }
    }

    /**
     * Copies the raw event stream at [path] into [out], flushing after each read, until the
     * server ends it or the caller is cancelled. Throws [RmngHttpException] on a non-2xx reply.
     */
    suspend fun pipe(path: String, out: OutputStream) {
        val call = streamClient.newCall(streamRequest(path))
        runBlockingIo(onCancel = { call.cancel() }) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw resp.toException(path)
                val input = resp.body.byteStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    out.write(chunk, 0, n)
                    out.flush()
                }
            }
        }
    }

    /** This transport with each request call cut off after [seconds]. Shares the connection pool. */
    fun withCallTimeout(seconds: Long): HttpTransport =
        HttpTransport(baseUrl, client.newBuilder().callTimeout(seconds, TimeUnit.SECONDS).build(), streamClient)

    private fun streamRequest(path: String): Request = Request.Builder()
        .url(baseUrl + path)
        .header("Accept", "text/event-stream")
        .header("Cache-Control", "no-cache")
        .build()

    companion object {
        /** Connect 10 s, read 30 s, whole call 60 s. */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

        /**
         * No call timeout, and a 60 s read timeout: every stream the server sends pings at
         * least every 25 s, so 60 s of silence means the connection is dead.
         */
        fun streamClientOf(client: OkHttpClient): OkHttpClient = client.newBuilder()
            .callTimeout(0, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * Runs the blocking [block] on the IO dispatcher. A blocked socket read ignores coroutine
 * cancellation, so on cancellation [onCancel] closes the resource the read waits on.
 */
internal suspend fun <T> runBlockingIo(onCancel: () -> Unit, block: () -> T): T = coroutineScope {
    val cancelled = AtomicBoolean(false)
    val work = async(Dispatchers.IO) {
        try {
            block()
        } catch (e: Exception) {
            // The read failed because onCancel closed its socket: that is the cancellation.
            if (cancelled.get()) throw CancellationException("cancelled").apply { initCause(e) }
            throw e
        }
    }
    try {
        work.await()
    } finally {
        if (!work.isCompleted) {
            cancelled.set(true)
            onCancel()
        }
    }
}

/**
 * A flow of lines read by blocking code. [open] makes the resource, [read] reads it on [readOn]
 * and hands each line to `send`. [onCancel] runs once the flow ends, however it ends, so it must
 * be harmless on a resource that is already closed. When the collector stops early, it closes
 * the resource so the blocked read returns.
 */
internal fun <R> blockingLines(
    onCancel: (R) -> Unit,
    open: suspend () -> R,
    readOn: CoroutineDispatcher = Dispatchers.IO,
    read: suspend (R, suspend (String) -> Unit) -> Unit,
): Flow<String> = channelFlow {
    val resource = open()
    val cancelled = AtomicBoolean(false)
    val reader = launch(readOn) {
        try {
            read(resource) { send(it) }
        } catch (e: Exception) {
            // The read failed because onCancel closed the resource: that is the cancellation.
            if (!cancelled.get()) throw e
        }
    }
    try {
        reader.join()
    } finally {
        // Also when the reader has completed: a reader cancelled before it started never read,
        // and nothing else closes the resource it was handed.
        cancelled.set(true)
        onCancel(resource)
    }
}

private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

private fun requestBody(method: String, body: String?) = when {
    body != null -> body.toRequestBody(JSON_MEDIA)
    method == "GET" || method == "HEAD" -> null
    else -> ByteArray(0).toRequestBody(null)
}

private fun Response.toException(path: String): RmngHttpException {
    val text = runCatching { body.string() }.getOrDefault("")
    return RmngHttpException(code, text.take(2000), path)
}

/** Enqueues the call and reads the whole body on OkHttp's thread, never the caller's. */
private suspend fun Call.await(): TransportResponse = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            val result = runCatching {
                response.use { TransportResponse(it.code, it.header("Content-Type"), it.body.bytes()) }
            }
            result.fold({ cont.resume(it) { _, _, _ -> } }, { cont.resumeWithException(it) })
        }

        override fun onFailure(call: Call, e: IOException) {
            cont.resumeWithException(e)
        }
    })
}

/**
 * Re-collects this flow forever: after it completes or fails, waits and starts over. The wait
 * starts at [initialDelayMs], doubles up to [maxDelayMs], and drops back to [initialDelayMs]
 * once a collection has emitted anything. [onError] sees each failure, and null for a clean end.
 */
fun <T> Flow<T>.reconnecting(
    initialDelayMs: Long = 1_000,
    maxDelayMs: Long = 30_000,
    onError: suspend (Throwable?) -> Unit = {},
): Flow<T> {
    val upstream = this
    return flow {
        var wait = initialDelayMs
        while (true) {
            var emitted = false
            var failure: Throwable? = null
            upstream
                .catch { failure = it }
                .collect {
                    emitted = true
                    emit(it)
                }
            onError(failure)
            if (emitted) wait = initialDelayMs
            delay(wait)
            wait = (wait * 2).coerceAtMost(maxDelayMs)
        }
    }
}
