package dev.rmng.watch.shared

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.Base64
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.timeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * Wearable Data Layer paths and keys shared by the watch and the phone.
 *
 * - [HTTP]: the watch sends `MessageClient.sendRequest(phoneNode, HTTP, RelayRequest JSON)` and
 *   the phone answers with RelayResponse JSON.
 * - [SSE_PREFIX]: the watch opens `ChannelClient.openChannel(phoneNode, SSE_PREFIX + apiPath)`
 *   and the phone writes the server's event stream bytes into it.
 * - [CONFIG]: a `DataClient` item holding [KEY_SERVER_URL].
 * - [SUMMARY]: a `DataClient` item holding the latest WatchSummary JSON under [KEY_SUMMARY_JSON].
 */
object RelayPaths {
    const val HTTP = "/rmng/http"
    const val SSE_PREFIX = "/rmng/sse"
    const val CONFIG = "/rmng/config"
    const val SUMMARY = "/rmng/summary"

    const val KEY_SERVER_URL = "serverUrl"
    const val KEY_SUMMARY_JSON = "json"

    /** The capability the phone app declares in res/values/wear.xml, so the watch finds it. */
    const val CAPABILITY = "rmng_relay"

    /** Named SSE event the phone writes into a channel when the server refused the stream. */
    const val ERROR_EVENT = "relayError"

    /** The channel path for the server path [apiPath], for example "/api/watch/events". */
    fun sseChannel(apiPath: String): String = SSE_PREFIX + apiPath

    /** The server path a channel path carries, or null when it is not an SSE relay channel. */
    fun apiPathOfChannel(channelPath: String): String? =
        if (channelPath.startsWith("$SSE_PREFIX/")) channelPath.removePrefix(SSE_PREFIX) else null
}

/** Watch to phone: one HTTP request for the phone to make. [body] is JSON text. */
@Serializable
data class RelayRequest(
    val method: String,
    val path: String,
    val body: String? = null,
)

/**
 * Phone to watch: the server's reply. A text reply (JSON, text) is in [body], a binary reply
 * (a JPEG) is base64 in [bodyB64]. [type] is the Content-Type. [truncated] is true when the
 * body was too large to carry and was left out: [status] is still the server's.
 */
@Serializable
data class RelayResponse(
    val status: Int,
    val type: String? = null,
    val body: String? = null,
    val bodyB64: String? = null,
    val truncated: Boolean? = null,
) {
    fun bytes(): ByteArray = when {
        bodyB64 != null -> Base64.getDecoder().decode(bodyB64)
        body != null -> body.encodeToByteArray()
        else -> ByteArray(0)
    }

    fun toTransportResponse(): TransportResponse = TransportResponse(status, type, bytes(), truncated = truncated == true)
}

object RelayCodec {
    /** MessageClient payloads must stay under 100 KB. A reply over this travels without its body. */
    const val MAX_REPLY_BYTES = 90_000

    /** Status of a reply the phone could not get from the server (network error). */
    const val STATUS_RELAY_ERROR = 502

    /**
     * Status of a request the server did not answer within [CALL_TIMEOUT_S]. The server may
     * still have acted on it, so a send that ends this way may have been delivered.
     */
    const val STATUS_RELAY_TIMEOUT = 504

    /**
     * The phone's time limit for one relayed request, in seconds. It is under the watch's own
     * limit, so a slow request ends as a [STATUS_RELAY_TIMEOUT] reply the watch can read.
     */
    const val CALL_TIMEOUT_S = 15L

    fun encodeRequest(request: RelayRequest): ByteArray =
        RmngJson.encodeToString(RelayRequest.serializer(), request).encodeToByteArray()

    fun decodeRequest(bytes: ByteArray): RelayRequest =
        RmngJson.decodeFromString(RelayRequest.serializer(), bytes.decodeToString())

    fun encodeResponse(response: RelayResponse): ByteArray =
        RmngJson.encodeToString(RelayResponse.serializer(), response).encodeToByteArray()

    fun decodeResponse(bytes: ByteArray): RelayResponse =
        RmngJson.decodeFromString(RelayResponse.serializer(), bytes.decodeToString())

    /** True for JSON, text, XML and event streams, which travel as text. */
    fun isTextType(contentType: String?): Boolean {
        val t = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return true
        return t.startsWith("text/") || t.endsWith("json") || t.endsWith("+json") || t.endsWith("xml")
    }

    /** Wraps a server reply, text in `body` and anything else as base64 in `bodyB64`. */
    fun responseOf(status: Int, contentType: String?, body: ByteArray): RelayResponse = when {
        body.isEmpty() -> RelayResponse(status, contentType)
        isTextType(contentType) -> RelayResponse(status, contentType, body = body.decodeToString())
        else -> RelayResponse(status, contentType, bodyB64 = Base64.getEncoder().encodeToString(body))
    }

    fun errorResponse(message: String, status: Int = STATUS_RELAY_ERROR): RelayResponse =
        RelayResponse(status, "text/plain", body = "relay: $message")

    /**
     * Encodes a reply. One that would exceed [MAX_REPLY_BYTES] keeps its status and type and
     * drops its body ([RelayResponse.truncated]): a caller that needs no body (activate, seen)
     * still sees the server's answer.
     */
    fun encodeCapped(response: RelayResponse): ByteArray {
        val bytes = encodeResponse(response)
        if (bytes.size <= MAX_REPLY_BYTES) return bytes
        return encodeResponse(RelayResponse(response.status, response.type, truncated = true))
    }

    /** The SSE frame the phone writes into a channel when the server refused the stream. */
    fun streamErrorFrame(status: Int, body: String): String {
        val json = RmngJson.encodeToString(StreamError.serializer(), StreamError(status, body.take(2000)))
        return "event: ${RelayPaths.ERROR_EVENT}\ndata: $json\n\n"
    }

    fun decodeStreamError(data: String, path: String = "relay stream"): RmngHttpException {
        val e = runCatching { RmngJson.decodeFromString(StreamError.serializer(), data) }
            .getOrDefault(StreamError(STATUS_RELAY_ERROR, data))
        return RmngHttpException(e.status, e.body, path)
    }

    @Serializable
    private data class StreamError(val status: Int, val body: String = "")
}

/**
 * The Data Layer side of [RelayTransport], implemented by the watch app over
 * `MessageClient` and `ChannelClient` with the phone node it picked.
 */
interface RelayLink {
    /**
     * `MessageClient.sendRequest(phoneNode, path, data)`, awaited. Throws when no phone node is
     * reachable or the request fails.
     */
    suspend fun sendRequest(path: String, data: ByteArray): ByteArray

    /**
     * `ChannelClient.openChannel(phoneNode, path)` and its input stream. Closing the returned
     * stream must close the channel too.
     */
    suspend fun openChannel(path: String): InputStream
}

/**
 * A [Transport] that asks the phone companion to make each request.
 *
 * A Data Layer channel has no read timeout of its own, so a stream that stays silent for
 * [idleTimeoutMs] fails with [StreamIdleException] and closes its channel. Every stream the
 * server sends a `: ping` comment at least every 20 s, so that much silence means the phone's
 * pipe or the channel is dead.
 */
class RelayTransport(
    private val link: RelayLink,
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
) : Transport {
    override suspend fun request(method: String, path: String, body: String?): TransportResponse {
        val payload = RelayCodec.encodeRequest(RelayRequest(method, path, body))
        val reply = link.sendRequest(RelayPaths.HTTP, payload)
        return RelayCodec.decodeResponse(reply).toTransportResponse()
    }

    @OptIn(FlowPreview::class)
    override fun stream(path: String): Flow<String> =
        blockingLines(
            onCancel = { runCatching { it.close() } },
            open = { link.openChannel(RelayPaths.sseChannel(path)) },
        ) { input, send ->
            input.use { readLines(it) { line -> send(line) } }
        }
            .timeout(idleTimeoutMs.milliseconds)
            .catch { e ->
                // The timeout cancelled the read, which closed the channel. To the caller it is a
                // dead stream, not a cancellation: it reconnects.
                if (e is TimeoutCancellationException) throw StreamIdleException(path, idleTimeoutMs)
                throw e
            }

    companion object {
        /** Over two of the server's 20 s keep-alive comments. */
        const val IDLE_TIMEOUT_MS = 45_000L
    }
}

/** A relayed event stream at [path] that sent nothing for [timeoutMs]. */
class StreamIdleException(val path: String, val timeoutMs: Long) :
    IOException("No data from the phone in ${timeoutMs / 1000} s")

/** The phone side of the relay: answers watch requests with [transport] (an [HttpTransport]). */
class RelayServer(private val transport: Transport) {
    /** Answers one `/rmng/http` request. Never throws except on cancellation. */
    suspend fun answer(request: ByteArray): ByteArray {
        val response = try {
            val req = RelayCodec.decodeRequest(request)
            val res = transport.request(req.method, req.path, req.body)
            RelayCodec.responseOf(res.status, res.contentType, res.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedIOException) {
            // OkHttp's call or read timeout. A timed out connect never reached the server.
            if (e is SocketTimeoutException && e.message?.startsWith("failed to connect") == true) {
                RelayCodec.errorResponse(e.message ?: "connect timed out")
            } else {
                RelayCodec.errorResponse("the server did not answer in time", RelayCodec.STATUS_RELAY_TIMEOUT)
            }
        } catch (e: Exception) {
            RelayCodec.errorResponse(e.message ?: e.javaClass.simpleName)
        }
        return RelayCodec.encodeCapped(response)
    }

    /**
     * Writes the event stream for the channel at [channelPath] into [out] until the server ends
     * it or the caller is cancelled. A non-2xx reply becomes one [RelayPaths.ERROR_EVENT] frame.
     * A network error ends the stream quietly, and the watch reconnects. Does not close [out].
     */
    suspend fun pipe(channelPath: String, out: OutputStream) {
        val apiPath = RelayPaths.apiPathOfChannel(channelPath)
        if (apiPath == null) {
            writeFrame(out, RelayCodec.streamErrorFrame(404, "not a relay channel: $channelPath"))
            return
        }
        try {
            if (transport is HttpTransport) {
                transport.pipe(apiPath, out)
            } else {
                transport.stream(apiPath).collect { line ->
                    withContext(Dispatchers.IO) {
                        out.write((line + "\n").encodeToByteArray())
                        if (line.isEmpty() || line.startsWith(":")) out.flush()
                    }
                }
            }
        } catch (e: RmngHttpException) {
            writeFrame(out, RelayCodec.streamErrorFrame(e.status, e.body))
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            // The server or the channel went away. The watch sees the end of the stream.
        }
    }

    private suspend fun writeFrame(out: OutputStream, frame: String) = withContext(Dispatchers.IO) {
        runCatching {
            out.write(frame.encodeToByteArray())
            out.flush()
        }
    }
}
