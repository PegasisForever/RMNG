package dev.rmng.watch.wear.net

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import dev.rmng.watch.shared.RelayCodec
import dev.rmng.watch.shared.RelayLink
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.Executor
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [RelayLink] over the Wearable Data Layer to the phone node [nodeId]: `MessageClient.sendRequest`
 * for requests and `ChannelClient` for event streams. Data Layer failures become IOException,
 * the failure type the API layer documents. A request the phone does not answer in time fails
 * with InterruptedIOException: the phone may still have made it.
 */
class DataLayerLink(context: Context, val nodeId: String) : RelayLink {
    private val messages = Wearable.getMessageClient(context.applicationContext)
    private val channels = Wearable.getChannelClient(context.applicationContext)

    override suspend fun sendRequest(path: String, data: ByteArray): ByteArray = io("request $path") {
        withTimeoutOrNull(REQUEST_TIMEOUT_MS) { messages.sendRequest(nodeId, path, data).await() }
            ?: throw InterruptedIOException("The phone did not answer in ${REQUEST_TIMEOUT_MS / 1000} s")
    }

    override suspend fun openChannel(path: String): InputStream = io("channel $path") {
        // The phone starts piping the server stream as soon as the channel opens, so a channel
        // that opens after this call gave up must be closed then.
        val channel = awaitOrClose(channels.openChannel(nodeId, path), OPEN_TIMEOUT_MS) { channels.close(it) }
            ?: throw IOException("The phone did not open the stream in ${OPEN_TIMEOUT_MS / 1000} s")
        val input = try {
            channels.getInputStream(channel).await()
        } catch (e: Exception) {
            channels.close(channel)
            throw e
        }
        ChannelInput(input, channels, channel)
    }

    private class ChannelInput(input: InputStream, private val client: ChannelClient, private val channel: ChannelClient.Channel) :
        FilterInputStream(input) {
        override fun close() {
            try {
                super.close()
            } finally {
                client.close(channel)
            }
        }
    }

    private inline fun <T> io(what: String, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException("Phone relay $what failed: ${e.message ?: e.javaClass.simpleName}", e)
    }

    companion object {
        /**
         * Longer than the phone's own limit on the server call ([RelayCodec.CALL_TIMEOUT_S]), so
         * a slow server ends as the phone's 504 reply, and this fires only when the phone itself
         * went quiet.
         */
        const val REQUEST_TIMEOUT_MS = 25_000L
        const val OPEN_TIMEOUT_MS = 20_000L
    }
}

/**
 * Waits up to [timeoutMs] for [task], which opens something that must be closed, and returns
 * what it opened, or null when the time ran out. A task keeps running after its caller stops
 * waiting. So when the wait ends without the result, because the time ran out or the caller
 * was cancelled, [close] gets the result whenever the task completes.
 */
internal suspend fun <T : Any> awaitOrClose(task: Task<T>, timeoutMs: Long, close: (T) -> Unit): T? {
    val result = try {
        withTimeoutOrNull(timeoutMs) { task.await() }
    } catch (e: CancellationException) {
        // Also covers a task that completed just as the caller was cancelled: the listener of a
        // completed task runs at once.
        task.addOnSuccessListener(DIRECT) { close(it) }
        throw e
    }
    if (result == null) task.addOnSuccessListener(DIRECT) { close(it) }
    return result
}

/** Runs a task listener on the thread that completes the task, not on the main thread. */
private val DIRECT = Executor { it.run() }
