package org.hirmos.android.online

import okio.utf8Size
import java.lang.ref.WeakReference

/**
 * Passive timing of one natural advance. Socket.IO may publish the authoritative
 * snapshot before its ACK. Attribute the interval to the object the reducer
 * actually used. Do not keep a frame, a command body or a strong snapshot reference.
 */
internal class ControlTiming(private val now: () -> Long) {
    private class Frame(val received: Long, val bytes: Long) {
        var decoded: Long? = null
        var snapshot: WeakReference<Any>? = null
        var ambiguous = false
    }

    private class Request(val started: Long) {
        var sent: Long? = null
        var channel: Any? = null
        var ackNumber: Int? = null
        var repeated = false
        var ack: Frame? = null
        var broadcast: Frame? = null
    }

    private var current: Request? = null

    @Synchronized fun begin(at: Long) {
        val prior = current
        if (prior == null) current = Request(at) else prior.repeated = true
    }

    @Synchronized fun clear() { current = null }

    // Root namespace text frames only. Ignore handshakes, progress reports and
    // unknown packet formats. This observer never decides whether to send or play.
    @Synchronized fun sending(channel: Any, text: String) {
        val request = current ?: return
        if (!text.startsWith("42")) return
        val end = numberEnd(text)
        if (!text.startsWith("[\"playback:control\",", end)) return
        val id = text.substring(2, end).toIntOrNull() ?: return
        if (request.sent != null) { request.repeated = true; return }
        request.sent = now()
        request.channel = channel
        request.ackNumber = id
    }

    @Synchronized fun received(channel: Any, text: String) {
        val request = current ?: return
        if (channel !== request.channel || request.repeated) return
        val at = now()
        when {
            text.startsWith("43") -> {
                val end = numberEnd(text)
                if (text.getOrNull(end) != '[' || text.substring(2, end).toIntOrNull() != request.ackNumber) return
                val previous = request.ack
                if (previous == null) request.ack = Frame(at, text.utf8Size()) else previous.ambiguous = true
            }
            text.startsWith("42[\"playback:snapshot\",") -> {
                val previous = request.broadcast
                if (previous == null) request.broadcast = Frame(at, text.utf8Size()) else previous.ambiguous = true
            }
        }
    }

    private fun numberEnd(text: String): Int {
        var end = 2
        while (end < minOf(text.length, 12) && text[end] in '0'..'9') end++
        return end
    }

    @Synchronized fun decoded(snapshot: Any, ack: Boolean) {
        val request = current ?: return
        val frame = (if (ack) request.ack else request.broadcast) ?: return
        if (frame.decoded != null) { frame.ambiguous = true; return }
        frame.decoded = now()
        frame.snapshot = WeakReference(snapshot)
    }

    @Synchronized fun entering(): Long? = if (current != null) now() else null

    @Synchronized fun finish(snapshot: Any?, entered: Long?, at: Long, entries: Int): String {
        val request = current
        current = null
        val unknown = "event=delivery via=unknown entries=$entries"
        if (request == null || request.repeated || snapshot == null || entered == null) return unknown
        val sent = request.sent ?: return unknown
        val ack = request.ack?.snapshot?.get() === snapshot
        val frame = (if (ack) request.ack else request.broadcast) ?: return unknown
        if (frame.ambiguous || frame.snapshot?.get() !== snapshot) return unknown
        val decoded = frame.decoded ?: return unknown
        if (sent < request.started || frame.received < sent || decoded < frame.received ||
            entered < decoded || at < entered) return unknown
        val via = if (ack) "ack" else "snapshot"
        return "event=delivery via=$via entries=$entries bytes=${frame.bytes} " +
            "submitMs=${sent - request.started} roundTripMs=${frame.received - sent} " +
            "decodeMs=${decoded - frame.received} dispatchMs=${entered - decoded} reduceMs=${at - entered}"
    }
}
