package dev.rmng.watch.wear.core

/** Allows one action per [intervalMs]. The clock is passed in, so tests need no waiting. */
class RateLimiter(private val intervalMs: Long) {
    private var last: Long? = null

    /** 0 when the action may run now (and records it), else the ms left until it may. */
    @Synchronized
    fun tryAcquire(nowMs: Long): Long {
        val l = last
        if (l == null || nowMs - l >= intervalMs || nowMs < l) {
            last = nowMs
            return 0
        }
        return intervalMs - (nowMs - l)
    }
}
