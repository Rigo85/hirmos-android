package org.hirmos.android.online

import org.json.JSONObject

/** One occurrence, scoped to the authenticated coordinator. Never persist or transfer it between players. */
internal class FailureDelivery(
    state: PlaybackSnapshot, val code: String, val phase: String, val position: Long,
    val started: Long, private val progressAt: Long, retryAfterMs: Long, window: Long,
) {
    private val session = state.session
    private val anchor = state.anchor
    private val track = state.track
    private val owner = state.owner
    private val retryAt = started + retryAfterMs.coerceIn(0, 86_400_000)
    private var queueRevision = state.queueRevision
    private var repeat = state.repeat
    private var deadline = started + window
    private var frozen: PlaybackCommand? = null
    private var receipt: String? = null
    private var sentRevision = -1L
    private var rebased = false
    private var checkUsed = false
    private var waitForFull: Long? = null
    var sends = 0; private set
    var pauseSent = false
    var suspended = false; private set
    var changedQueue = false; private set
    var refused = false; private set
    var delayed = false
    fun live(state: PlaybackSnapshot): Boolean = state.session == session && state.anchor == anchor &&
        state.track == track && state.owner == owner && state.status != "stopped" &&
        state.phase !in setOf("error", "blocked") &&
        (receipt == null || state.activeFailureId != receipt && state.failures.none { it.id == receipt })

    fun remaining(now: Long) = (deadline - now).coerceAtLeast(0)
    fun inspect(state: PlaybackSnapshot, now: Long, full: Long) {
        if (queueRevision != state.queueRevision || repeat != state.repeat) changedQueue = true
        if (changedQueue || now >= deadline) suspended = true
        if (waitForFull?.let { full > it } == true) waitForFull = null
    }
    fun ready() = !suspended && !delayed && waitForFull == null && sends < 2
    fun stop(refusal: Boolean = false) {
        refused = refused || refusal
        suspended = true
    }
    /** Require authoritative evidence after uncertainty. At most one explicit sync per round. */
    fun check(serial: Long, connected: Boolean): Boolean {
        waitForFull = serial
        if (!connected || checkUsed) return false
        checkUsed = true
        return true
    }
    fun confirm(state: PlaybackSnapshot, now: Long, window: Long, serial: Long) {
        require(live(state) && suspended && !refused)
        queueRevision = state.queueRevision
        repeat = state.repeat
        deadline = now + window
        sends = 0
        changedQueue = false
        suspended = false
        delayed = false
        pauseSent = false
        checkUsed = true
        waitForFull = serial
        // A prior uncertain delivery retains its identity even across a manual confirmation.
    }
    fun command(state: PlaybackSnapshot, now: Long): PlaybackCommand {
        require(live(state) && ready() && remaining(now) > 0L)
        sends++
        frozen?.let { return it }
        return PlaybackCommand.create("failure", state) {
            put("anchor", anchor.json())
            put("failure", JSONObject().put("code", code).put("phase", phase)
                .put("positionMs", position).put("elapsedMs", (now - progressAt).coerceIn(0, 120_000))
                .put("retryAfterMs", (retryAt - now).coerceAtLeast(0)))
        }.also {
            sentRevision = state.revision
            receipt = JSONObject(it.body).getString("commandId")
            frozen = it
        }
    }
    fun conflict(state: PlaybackSnapshot, businessError: Boolean) {
        // Only an explicit rejection proves that it is safe to change the command body.
        frozen = null
        receipt = null
        if (businessError || rebased || sends >= 2 || state.revision <= sentRevision || changedQueue) {
            stop(businessError)
        } else rebased = true
    }
}
