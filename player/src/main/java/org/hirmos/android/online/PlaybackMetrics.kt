package org.hirmos.android.online

/** One volatile, bounded diagnostic trace per online connection. No server or media identifiers. */
class PlaybackMetrics(private val now: () -> Long) {
    internal val control = ControlTiming(now)
    private val origin = now()
    private val rows = ArrayDeque<String>()
    private var nextNumber = 0
    private var dropped = 0
    private var transition: Transition? = null

    private class Transition(val end: Long) {
        var request: Long? = null
        var confirmation: Long? = null
        var delivery: String? = null
        var loaded: Long? = null
        var reused = false
    }

    @Synchronized private fun record(event: String, at: Long = now()) {
        if (rows.size == 512) { rows.removeFirst(); dropped++ }
        rows.addLast("ms=${at - origin} $event")
    }

    @Synchronized internal fun snapshot(): List<String> =
        listOf("hirmosPlayback=1 elapsedMs=${now() - origin} dropped=$dropped") + rows.toList()

    @Synchronized internal fun end() {
        val at = now()
        control.clear()
        transition = Transition(at)
        record("event=end", at)
    }

    @Synchronized internal fun requesting() {
        val pending = transition ?: return
        val at = now()
        if (pending.request == null) pending.request = at
        control.begin(at)
    }

    @Synchronized internal fun confirmed(snapshot: Any? = null, entered: Long? = null, entries: Int = 0) {
        val pending = transition ?: return
        if (pending.request == null || pending.confirmation != null) cancel()
        else {
            val at = now()
            pending.confirmation = at
            pending.delivery = control.finish(snapshot, entered, at, entries)
        }
    }

    @Synchronized internal fun loading(reused: Boolean) {
        val pending = transition ?: return
        if (pending.confirmation == null || pending.loaded != null) return cancel()
        pending.loaded = now()
        pending.reused = reused
    }

    @Synchronized internal fun cancel(stopped: Boolean = false) {
        if (transition != null) record(if (stopped) "event=stopped" else "event=interrupted")
        control.clear()
        transition = null
    }

    @Synchronized internal fun playing(active: Boolean) {
        val at = now()
        record("event=playing active=$active", at)
        if (!active) return
        val pending = transition ?: return
        control.clear()
        transition = null
        val sent = pending.request ?: return
        val confirmed = pending.confirmation ?: return
        val loaded = pending.loaded ?: return
        pending.delivery?.let { record(it, at) }
        record("event=advance reused=${pending.reused} totalMs=${at - pending.end} " +
            "waitMs=${sent - pending.end} controlMs=${confirmed - sent} " +
            "lookupMs=${loaded - confirmed} playerMs=${at - loaded}", at)
    }

    @Synchronized internal fun stream(): Stream = Stream(++nextNumber)
    internal fun manualNext() = record("event=next")

    internal enum class Claim { REQUEST, ACCEPTED, DUPLICATE, CONFLICT, UNAVAILABLE, FAILED }
    internal fun claim(step: Claim) = record("event=claim state=${step.name.lowercase()}")
    internal fun connection(step: SocketStatus) = record("event=connection state=${step.name.lowercase()}")
    internal enum class Channel { TRANSPORT, HEARTBEAT, SERVER, AUTH, TLS, CONFIGURATION, RETRY, EXHAUSTED, TIMEOUT, OTHER }
    internal fun channel(step: Channel) = record("event=channel state=${step.name.lowercase()}")

    internal fun resources(cpuMs: Long, pssKiB: Long, received: Long, charge: Int, charging: Boolean, screen: Boolean) {
        record("event=resources cpuMs=$cpuMs pssKiB=$pssKiB rxBytes=$received " +
            "chargeUah=${charge.takeIf { it >= 0 } ?: -1} charging=$charging interactive=$screen")
    }

    internal inner class Stream(private val number: Int) {
        fun headers(code: Int, http2: Boolean, length: Long, elapsed: Long) =
            record("event=headers n=$number code=$code h2=$http2 length=$length headersMs=$elapsed")
        fun first(position: Long) = record("event=first n=$number offset=$position")
        fun closed(position: Long, bytes: Long) =
            record("event=read n=$number offset=$position bytes=$bytes")
        fun failure(cancelled: Boolean, timeout: Boolean) =
            record("event=io n=$number cancelled=$cancelled timeout=$timeout")
        fun ready() = record("event=ready n=$number")
        fun selected(reused: Boolean) = record("event=selected n=$number reused=$reused")
    }
}
