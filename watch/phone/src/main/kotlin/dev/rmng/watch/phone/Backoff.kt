package dev.rmng.watch.phone

/**
 * Reconnect waits for the attention stream. The wait starts at [initialMs] and doubles after
 * each failed attempt up to [maxMs]. A connection that stayed up for [stableMs] or longer
 * counts as healthy, so the wait after it starts over at [initialMs]. A server that accepts
 * the stream and drops it at once is retried less and less often, like one that is down.
 */
class Backoff(
    private val initialMs: Long = 1_000,
    private val maxMs: Long = 30_000,
    private val stableMs: Long = 30_000,
) {
    /** Attempts since the last healthy connection. */
    var failures: Int = 0
        private set

    /** The wait before the next attempt, after a connection that stayed up [upMs] (0: never connected). */
    fun next(upMs: Long = 0): Long {
        if (upMs >= stableMs) failures = 0
        val wait = (initialMs shl failures.coerceAtMost(MAX_SHIFT)).coerceAtMost(maxMs)
        failures++
        return wait
    }

    private companion object {
        /** 1 s shifted 20 times is 12 days: far past any max, and no Long overflow. */
        const val MAX_SHIFT = 20
    }
}
