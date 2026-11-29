package dev.rmng.watch.wear.net

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.takeWhile

/**
 * Collects the flow [open] makes, and opens it again after it ends or fails, waiting 1 s
 * doubling to 30 s between tries (back to 1 s after a try that delivered anything).
 *
 * [onItem] sees each item and returns false to stop for good. [onFailure] sees each failure, or
 * null for a clean end, and returns false to stop for good.
 */
suspend fun <T> follow(
    open: () -> Flow<T>,
    onItem: suspend (T) -> Boolean,
    onFailure: suspend (Throwable?) -> Boolean,
) {
    var wait = FIRST_WAIT_MS
    while (true) {
        var delivered = false
        var stopped = false
        var failure: Throwable? = null
        try {
            open().takeWhile {
                delivered = true
                onItem(it).also { go -> stopped = !go }
            }.collect()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
        if (stopped) return
        if (!onFailure(failure)) return
        if (delivered) wait = FIRST_WAIT_MS
        delay(wait)
        wait = (wait * 2).coerceAtMost(MAX_WAIT_MS)
    }
}

/**
 * [follow], started over each time [routes] changes, so an open stream moves to the new path
 * as soon as the transport setting or the server URL changes ([Connection.routeEpoch]).
 * Returns when [follow] stops for good.
 */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun <T> followRoute(
    routes: Flow<Int>,
    open: () -> Flow<T>,
    onItem: suspend (T) -> Boolean,
    onFailure: suspend (Throwable?) -> Boolean,
) {
    routes.distinctUntilChanged().mapLatest { follow(open, onItem, onFailure) }.first()
}

private const val FIRST_WAIT_MS = 1_000L
private const val MAX_WAIT_MS = 30_000L

/** A one line reason for a failure, for status lines. */
fun Throwable?.reason(): String = when (this) {
    null -> "Stream ended, reconnecting"
    is dev.rmng.watch.shared.RmngHttpException -> "HTTP $status" + (body.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() }?.let { ": " + it.take(80) } ?: "")
    else -> message?.take(100) ?: javaClass.simpleName
}
