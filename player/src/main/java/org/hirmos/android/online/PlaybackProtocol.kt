package org.hirmos.android.online

import org.json.JSONObject
import java.time.Instant
import java.util.UUID

const val PROTOCOL_VERSION = 6
data class PlaybackAnchor(val item: String?, val instance: String?, val epoch: Long, val attempt: Int) {
    fun json() = JSONObject().put("currentQueueItemId", item ?: JSONObject.NULL)
        .put("playbackInstanceId", instance ?: JSONObject.NULL).put("leaseEpoch", epoch).put("attempt", attempt)
}
data class QueueEntry(val id: String, val track: String)
data class PlaybackSnapshot(
    val session: String, val revision: Long, val queueRevision: Long, val queue: List<QueueEntry>,
    val anchor: PlaybackAnchor, val track: String?, val status: String, val phase: String,
    val position: Long, val owner: String?, val expiresAt: Long?, val repeat: String,
    val manuallyEdited: Boolean, val failureCode: String?, val retryAt: Long?,
    val observedAt: Long? = null,
) {
    val index get() = queue.indexOfFirst { it.id == anchor.item }
}

/** Captured at the tap. An occurrence, not a track, identifies a row in a live queue. */
data class QueueChoice(val session: String, val queueRevision: Long, val current: String?, val instance: String?,
    val epoch: Long, val attempt: Int, val status: String, val item: String) {
    constructor(snapshot: PlaybackSnapshot, item: String) : this(snapshot.session, snapshot.queueRevision,
        snapshot.anchor.item, snapshot.anchor.instance, snapshot.anchor.epoch, snapshot.anchor.attempt, snapshot.status, item)
    fun matches(state: PlaybackSnapshot) = session == state.session && queueRevision == state.queueRevision &&
        current == state.anchor.item && instance == state.anchor.instance && epoch == state.anchor.epoch &&
        attempt == state.anchor.attempt && status == state.status && item != current && state.queue.any { it.id == item }
}

/** Heartbeats and natural-end ACKs can reuse only the exact queue already known. */
class SnapshotReducer {
    var value: PlaybackSnapshot? = null; private set
    fun clear() { value = null }
    fun accept(json: JSONObject): PlaybackSnapshot? {
        require(json.getInt("protocolVersion") == PROTOCOL_VERSION)
        val session = uuid(json.getString("sessionId"))
        val revision = json.getLong("revision").also { require(it >= 0) }
        val qr = json.getLong("queueRevision").also { require(it >= 0) }
        val old = value
        // A session change requires a fresh full snapshot, never merge another session's queue.
        if (old?.session == session && revision < old.revision) return old
        val rows = json.optJSONArray("queue")
        if (rows == null && (old == null || old.session != session || old.queueRevision != qr)) return null
        val queue = if (rows == null) old!!.queue else {
            require(rows.length() <= 5000)
            List(rows.length()) { i -> rows.getJSONObject(i).let {
                QueueEntry(uuid(it.getString("id")), it.getString("trackRef").also { ref -> require(ref.length in 1..2048) })
            } }.also { require(it.map(QueueEntry::id).distinct().size == it.size) }
        }
        val anchor = PlaybackAnchor(nullableId(json, "currentQueueItemId"), nullableId(json, "playbackInstanceId"),
            json.getLong("leaseEpoch").also { require(it >= 0) }, json.optInt("attempt", 0).also { require(it >= 0) })
        val track = nullableText(json, "currentTrackRef")
        require(anchor.item == null || queue.any { it.id == anchor.item && it.track == track })
        val status = json.getString("status").also { require(it in setOf("paused", "playing", "stopped")) }
        val phase = json.getString("renderPhase").also { require(it in setOf("unknown", "loading", "buffering", "playing", "paused", "awaiting_interaction", "error", "blocked")) }
        val repeat = json.getString("repeatMode").also { require(it in setOf("off", "all", "one")) }
        val failures = json.optJSONArray("failures")
        val active = nullableText(json, "activeFailureId")
        val failure = (0 until (failures?.length() ?: 0)).map { failures!!.getJSONObject(it) }
            .lastOrNull { it.optString("id") == active }
        val retryAt = failure?.optLong("retryAfterMs", 0)?.takeIf { it > 0 }?.let {
            Instant.parse(failure.getString("occurredAt")).toEpochMilli() + it
        }
        return PlaybackSnapshot(session, revision, qr, queue, anchor, track, status, phase,
            json.getLong("positionMs").also { require(it in 0..86_400_000) }, nullableId(json, "activeDeviceId"),
            nullableText(json, "leaseExpiresAt")?.let { Instant.parse(it).toEpochMilli() }, repeat,
            json.optBoolean("queueManuallyEdited", false), failure?.optString("code"), retryAt,
            nullableText(json, "positionObservedAt")?.let { Instant.parse(it).toEpochMilli() }).also { value = it }
    }
    private fun nullableId(json: JSONObject, key: String) = nullableText(json, key)?.let(::uuid)
    private fun nullableText(json: JSONObject, key: String) = if (json.isNull(key)) null else json.getString(key)
    private fun uuid(value: String) = value.also { UUID.fromString(it) }
}

/** Captured once per logical operation, including across an ACK retry. */
data class PlaybackCommand(val event: String, val body: String) {
    companion object {
        fun selectItem(snapshot: PlaybackSnapshot, choice: QueueChoice): PlaybackCommand {
            require(choice.matches(snapshot))
            return create("queue-edit", snapshot) {
                put("expectedQueueRevision", choice.queueRevision)
                put("currentQueueItemId", choice.current ?: JSONObject.NULL)
                put("playbackInstanceId", choice.instance ?: JSONObject.NULL)
                put("expectedStatus", choice.status)
                put("operation", JSONObject().put("action", "select").put("itemId", choice.item))
            }
        }

        fun ended(snapshot: PlaybackSnapshot, positionMs: Long) = create("control", snapshot) {
            put("action", "next"); put("reason", "ended"); put("anchor", snapshot.anchor.json())
            put("positionMs", positionMs.coerceIn(0, 86_400_000))
            // Older v6 servers ignore this preference and still return a full snapshot.
            put("knownQueue", JSONObject().put("sessionId", snapshot.session).put("queueRevision", snapshot.queueRevision))
        }

        fun create(name: String, snapshot: PlaybackSnapshot, fill: JSONObject.() -> Unit = {}): PlaybackCommand {
            val body = JSONObject().put("commandId", UUID.randomUUID().toString()).put("expectedRevision", snapshot.revision).apply(fill)
            return PlaybackCommand("playback:$name", body.toString())
        }
    }
}
