package org.hirmos.android.offline

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ListenClockTest {
    private val now = Instant.parse("2025-04-30T23:59:57Z").toEpochMilli()

    @Test fun splitAtMidnightAndLimitEachAcknowledgementToOneMinute() {
        val clock = ListenClock()
        clock.select(Execution("a"))
        assertTrue(clock.sample(0, true, 0, now).isEmpty())
        val reports = clock.sample(127000, true, 127000, now + 127000)
        assertEquals(listOf(3000L, 60000L, 60000L, 4000L), reports.map { it.heardMs })
        assertEquals(now + 2999, reports.first().at)
        assertEquals(4, reports.map { it.id }.distinct().size)
        assertEquals(listOf(now), reports.map { it.startedAt }.distinct())
        assertEquals(listOf(clock.execution!!.id), reports.map { it.executionId }.distinct())
    }

    @Test fun pausesSeeksAndReopenPreserveAPlayButNeverAddSilentTime() {
        val clock = ListenClock()
        clock.select(Execution("a"))
        clock.sample(1000, true, 0, now)
        val initial = clock.sample(3000, false, 2000, now + 2000).single()
        assertTrue(clock.sample(3000, true, 42000, now + 42000).isEmpty())
        clock.resetPosition()
        assertTrue(clock.sample(197000, true, 42002, now + 42002).isEmpty())
        val afterSeek = clock.sample(198000, false, 43002, now + 43002).single()
        val second = ListenClock()
        second.select(clock.execution)
        second.sample(198000, true, 0, now + 55000)
        val afterResume = second.sample(199000, false, 1000, now + 56000).single()
        val reports = listOf(initial, afterSeek, afterResume)
        assertEquals(4000L, reports.sumOf { it.heardMs })
        assertEquals(1, reports.map { it.executionId }.distinct().size)
        assertEquals(1, reports.map { it.startedAt }.distinct().size)
        second.select(Execution("a"))
        assertNotEquals(initial.executionId, second.execution!!.id)
    }

    @Test fun noInventedPlaybackOnClockChangePositionJumpOrBuffering() {
        val clock = ListenClock()
        clock.select(Execution("a"))
        clock.sample(0, true, 0, now)
        assertTrue(clock.sample(0, true, 200, now + 200).isEmpty())
        assertTrue(clock.sample(100000, true, 300, now + 300).isEmpty())
        assertTrue(clock.sample(102000, true, 2300, now - 60000).isEmpty())
        assertTrue(clock.sample(104000, false, 4300, now + 4300).isEmpty())
        assertTrue(clock.sample(104000, false, 5400, now + 5400).isEmpty())
        assertNull(clock.execution!!.startedAt)
    }
}
