package org.hirmos.android.online

import android.os.SystemClock
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Server Date is rounded to seconds. Bias early; wall-clock changes cannot extend a lease. */
class LeaseClock(private val now: () -> Long = { SystemClock.elapsedRealtime() }) {
    @Volatile private var basis: Pair<Long, Long>? = null
    @Volatile private var lowerBound: Pair<Long, Long>? = null
    private val displayOrigin = java.util.concurrent.atomic.AtomicReference<Pair<Long, Long>?>(null)
    fun observe(date: String?, requestStarted: Long) {
        val received = now()
        // A long-poll response may have waited for an event. Do not mistake that
        // wait for clock uncertainty and prematurely exhaust a healthy lease.
        if (received < requestStarted || (basis != null && received - requestStarted > 2000)) return
        val server = runCatching { ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull() ?: return
        // Approximate the midpoint of the HTTP date for the remote slider only.
        // Never grant playback time from this estimate.
        displayOrigin.compareAndSet(null, (server + 500 + (received - requestStarted) / 2) to received)
        // The early clock that protects a lease must not shorten a server's minimum retry wait.
        lowerBound = maxOf(lowerBound?.let { it.first + received - it.second } ?: 0L, server) to received
        val previous = basis?.let { it.first + received - it.second } ?: 0
        basis = maxOf(previous, server + 1000 + (received - requestStarted).coerceAtLeast(0)) to received
    }
    fun remaining(expiresAt: Long?): Long {
        val base = basis ?: return 0
        return ((expiresAt ?: 0) - base.first - (now() - base.second)).coerceAtLeast(0)
    }
    fun waitRemaining(until: Long?): Long {
        if (until == null) return 0L
        val lower = lowerBound ?: return 1_000L
        return (until - lower.first - (now() - lower.second)).coerceAtLeast(0L)
    }
    fun monotonic() = now()
    fun displayElapsed(observedAt: Long): Long {
        val base = displayOrigin.get() ?: return 0
        return (base.first + (now() - base.second) - observedAt).coerceIn(0, 86_400_000)
    }
}
