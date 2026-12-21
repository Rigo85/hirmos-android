package org.hirmos.android.online

import org.junit.Assert.*
import org.junit.Test

class PlaybackMetricsTest {
    private var elapsed = 100L
    private val metrics = PlaybackMetrics { elapsed }

    @Test fun timesTheSnapshotThatUnlocksPlaybackRatherThanTheReply() {
        metrics.end()
        elapsed += 32
        metrics.requesting()
        elapsed += 20
        metrics.requesting() // Rebase or retry of the same end.
        elapsed += 55
        metrics.confirmed()
        elapsed += 4
        metrics.loading(true)
        elapsed += 33
        metrics.playing(true)
        metrics.playing(false)
        metrics.playing(true)
        assertEquals(listOf("ms=144 event=advance reused=true totalMs=144 waitMs=32 controlMs=75 lookupMs=4 playerMs=33"),
            metrics.snapshot().filter { "event=advance" in it })
    }

    @Test fun doesNotCountSeeksInterruptionsOrUnconfirmedChangesAsAdvances() {
        metrics.loading(false)
        metrics.playing(true)
        metrics.end()
        metrics.confirmed()
        metrics.loading(false)
        metrics.playing(true)
        metrics.end()
        metrics.requesting()
        metrics.confirmed()
        metrics.loading(true)
        metrics.cancel()
        metrics.playing(true)
        assertTrue(metrics.snapshot().none { "event=advance" in it })
    }

    @Test fun concurrentLoadersKeepDistinctNumbersAndOffsets() {
        val first = metrics.stream()
        val next = metrics.stream()
        first.first(0)
        next.first(0)
        first.closed(0, 7000)
        next.ready()
        first.first(7000)
        first.closed(7000, 50)
        next.closed(0, 22)
        val reads = metrics.snapshot().filter { "event=read " in it }
        assertEquals(listOf("ms=0 event=read n=1 offset=0 bytes=7000",
            "ms=0 event=read n=1 offset=7000 bytes=50", "ms=0 event=read n=2 offset=0 bytes=22"), reads)
    }

    @Test fun boundedSnapshotDoesNotChangeWithLaterActivity() {
        repeat(513) { metrics.stream().first(0) }
        val before = metrics.snapshot()
        metrics.stream().first(22)
        assertEquals(513, before.size)
        assertTrue("dropped=1" in before.first())
        assertTrue("n=2 " in before[1])
        assertTrue("n=513 " in before.last())
        assertTrue("dropped=2" in metrics.snapshot().first())
    }
}
