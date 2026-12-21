package org.hirmos.android.online

import org.junit.Assert.*
import org.junit.Test

class ControlTimingTest {
    private var time = 0L
    private val metrics = PlaybackMetrics { time }
    private val timing = metrics.control
    private val socket = Any()
    private val control = """4212["playback:control",{"command":"private"}]"""
    private val ack = """4312[{"snapshot":{"title":"ä😄"}}]"""
    private val broadcast = """42["playback:snapshot",{"title":"private"}]"""

    @Test fun stagesCoverTheOriginalIntervalWithoutRecordingPayloadOrIdentifiers() {
        val state = Any()
        metrics.end()
        time = 10
        metrics.requesting()
        timing.sending(socket, """4211["playback:update",{}]""")
        time = 13
        timing.sending(socket, control)
        timing.received(socket, """4311[{}]""")
        timing.received(Any(), ack)
        timing.received(socket, """42["playback:state",{}]""")
        time = 53
        timing.received(socket, ack)
        time = 58
        timing.decoded(state, ack = true)
        time = 60
        val entered = timing.entering()
        time = 71
        metrics.confirmed(state, entered, 51)
        metrics.loading(true)
        time = 80
        metrics.playing(true)
        val trace = metrics.snapshot()
        assertEquals("ms=80 event=delivery via=ack entries=51 bytes=" + ack.toByteArray().size +
            " submitMs=3 roundTripMs=40 decodeMs=5 dispatchMs=2 reduceMs=11", trace.single { "event=delivery " in it })
        assertTrue("controlMs=61 " in trace.single { "event=advance " in it })
        assertTrue(trace.none { "private" in it || "title" in it || "4312" in it })
    }

    @Test fun selectsTheSnapshotActuallyAppliedEvenIfTheAckArrivedFirst() {
        val reply = listOf(1)
        val state = listOf(1)
        timing.begin(0)
        timing.sending(socket, control)
        time = 2
        timing.received(socket, ack)
        timing.decoded(reply, ack = true)
        time = 4
        timing.received(socket, broadcast)
        timing.decoded(state, ack = false)
        val event = timing.finish(state, timing.entering(), 6, 4)
        assertTrue(event.contains("via=snapshot entries=4 bytes=" + broadcast.toByteArray().size))
        assertTrue("roundTripMs=4" in event)
        assertNull(timing.entering())
    }

    @Test fun unknownFramesRetriesAndReconnectionsCannotManufactureIntervals() {
        val state = Any()
        fun checkUnknown(inject: () -> Unit) {
            timing.begin(0)
            timing.sending(socket, control)
            inject()
            timing.decoded(state, ack = true)
            assertEquals("event=delivery via=unknown entries=4", timing.finish(state, 0, 0, 4))
        }
        checkUnknown { timing.received(socket, "4312"); timing.received(socket, "4312345678901234[]") }
        checkUnknown { timing.received(Any(), ack) }
        checkUnknown { timing.sending(socket, control); timing.received(socket, ack) }
        checkUnknown { timing.received(socket, ack); timing.received(socket, ack) }
        checkUnknown { timing.received(socket, ack); timing.begin(1) }
        checkUnknown { time = 1; timing.received(socket, ack) }
    }

    @Test fun interruptedTransitionDropsItsDeliveryAndResetsTheProbe() {
        val state = Any()
        repeat(2) { attempt ->
            metrics.end()
            metrics.requesting()
            timing.sending(socket, control)
            timing.received(socket, broadcast)
            timing.decoded(state, ack = false)
            metrics.confirmed(state, timing.entering(), 4)
            metrics.loading(true)
            if (attempt == 0) metrics.cancel()
            metrics.playing(true)
        }
        assertTrue("via=snapshot" in metrics.snapshot().single { "event=delivery" in it })
    }
}
