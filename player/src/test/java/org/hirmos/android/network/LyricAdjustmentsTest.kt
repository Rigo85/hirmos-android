package org.hirmos.android.network

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class LyricAdjustmentsTest {
    private val sample = Lyrics(listOf(LyricLine("test", 50_000)), true, 0L, false)
    private suspend fun LyricAdjustments.waitFor(phase: SavePhase, track: String = "a") {
        withTimeout(3_000) { state.first { it[track]?.phase == phase } }
    }

    @Test fun allOffsetsAdvanceTextAndSeekBackByExactlyTheSameAmount() {
        for (ms in -30_000L..30_000L step 100) {
            val shifted = sample.withAdjustment(ms)
            assertEquals(-1, shifted.activeLine(49_999 - ms))
            assertEquals(0, shifted.activeLine(50_000 - ms))
            assertEquals(50_000 - ms, shifted.seekPosition(0))
        }
        assertEquals(0L, sample.adjustmentMs)
    }

    @Test fun rapidTapsAreCoalescedAndOlderWritesNeverOverrideANewerValue() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sent = mutableListOf<Pair<String, Long>>()
        val timing = LyricAdjustments(this, { 0L }, { sample }) { key, ms ->
            sent += key to ms
            if (sent.size == 1) { started.complete(Unit); release.await() }
        }
        repeat(4) { timing.step("a", sample, 100) }
        withTimeout(2_000) { started.await() }
        timing.step("a", sample, -100)
        timing.step("a", sample, -100)
        timing.step("b", sample, 100)
        assertEquals(200L, timing.state.value["a"]?.desired)
        release.complete(Unit)
        timing.waitFor(SavePhase.SAVED)
        timing.waitFor(SavePhase.SAVED, "b")
        assertEquals(listOf(400L, 200L), sent.filter { it.first == "a" }.map { it.second })
        assertEquals(100L, timing.state.value["b"]?.desired)
        timing.step("a", sample, 0)
        assertEquals(0L, timing.state.value["a"]?.desired)
        timing.close()
    }

    @Test fun uncertainSaveIsReadFirstAndNoWriteIsRepeatedIfAlreadySaved() = runBlocking {
        var time = 200L
        var writes = 0
        var reads = 0
        val timing = LyricAdjustments(this, { time }, { reads++; sample.withAdjustment(100) }) { _, _ ->
            writes++
            throw OnlineFailure(OnlineFailure.Kind.NETWORK, 900)
        }
        timing.step("a", sample, 100)
        timing.waitFor(SavePhase.FAILED)
        timing.retry("a")
        assertEquals(0, reads)
        time += 1_000
        timing.retry("a")
        timing.waitFor(SavePhase.SAVED)
        assertEquals(1, reads)
        assertEquals(1, writes)
        timing.close()
    }

    @Test fun adjustmentFromAnotherDeviceNeedsExplicitChoiceAfterAnUncertainWrite() = runBlocking {
        var target = -500L
        val timing = LyricAdjustments(this, { 0L }, { sample.withAdjustment(target) }) { _, ms ->
            if (ms == 100L) throw OnlineFailure(OnlineFailure.Kind.NETWORK)
            target = ms
        }
        timing.step("a", sample, 100)
        timing.waitFor(SavePhase.FAILED)
        timing.step("a", sample, 100)
        timing.retry("a")
        timing.waitFor(SavePhase.CHANGED)
        assertEquals(-500L, target)
        timing.retry("a")
        timing.waitFor(SavePhase.SAVED)
        assertEquals(200L, target)
        timing.close()
    }

    @Test fun staleProfilesPlainTextAndLimitsCannotWrite() = runBlocking {
        val timing = LyricAdjustments(this, { 0L }, { sample }) { _, _ -> fail("unexpected write") }
        timing.step("a", Lyrics(sample.lines, false, 0, false), 100)
        timing.step("a", sample.withAdjustment(30_000L), 100)
        assertTrue(timing.state.value.isEmpty())
        timing.step("a", sample, 100)
        timing.close()
        timing.step("b", sample, -100)
        assertTrue(timing.state.value.isEmpty())
    }
}
