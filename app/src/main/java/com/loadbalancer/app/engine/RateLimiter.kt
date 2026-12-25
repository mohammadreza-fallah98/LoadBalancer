package com.loadbalancer.app.engine

/** Token bucket: at most [bytesPerSecond] on average, with a short burst after an idle moment. */
class RateLimiter(
    val bytesPerSecond: Long,
    private val clock: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val burst = maxOf(MIN_BURST, bytesPerSecond / 20).toDouble()
    private var tokens = burst
    private var last = clock()

    /** Waits until [bytes] may pass. */
    fun take(bytes: Int) {
        val waitNanos = reserve(bytes)
        if (waitNanos > 0) sleep((waitNanos + 999_999) / 1_000_000)
    }

    /** Takes [bytes] only if they may pass right now, for callers that must not block. */
    @Synchronized
    fun tryTake(bytes: Int): Boolean {
        refill()
        if (tokens < bytes) return false
        tokens -= bytes
        return true
    }

    @Synchronized
    private fun reserve(bytes: Int): Long {
        refill()
        // Going below zero is a debt that the next callers wait for.
        tokens -= bytes
        return if (tokens >= 0) 0 else (-tokens / bytesPerSecond * 1e9).toLong()
    }

    private fun refill() {
        val now = clock()
        tokens = minOf(burst, tokens + (now - last).coerceAtLeast(0) / 1e9 * bytesPerSecond)
        last = now
    }

    private companion object {
        const val MIN_BURST = 16L * 1024
    }
}

/** A speed cap of one network, separately for each direction. */
class LinkLimiter(val mbps: Int) {
    val bytesPerSecond = mbps * 125_000L
    val down = RateLimiter(bytesPerSecond)
    val up = RateLimiter(bytesPerSecond)
}
