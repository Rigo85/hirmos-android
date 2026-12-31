package org.hirmos.android.network

import org.hirmos.android.downloads.referencePattern
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

const val PLAYLIST_LIMIT = 5000

internal fun validPlaylistId(value: String) =
    value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

data class PlaylistSummary(val id: String, val name: String, val description: String, val revision: Int,
    val count: Int, val durationMs: Long, val covers: List<ArtworkRef>) {
    init {
        require(validPlaylistId(id) && name.isNotBlank() && name.length <= 120 && description.length <= 2000)
        require(revision >= 0 && count in 0..PLAYLIST_LIMIT && durationMs >= 0 && covers.size <= 4)
    }
}

enum class Availability { AVAILABLE, MISSING, UNKNOWN, SOURCE_UNAVAILABLE }

data class PlaylistEntry(val id: String, val ordinal: Int, val track: RemoteTrack, val availability: Availability) {
    init { require(validPlaylistId(id) && ordinal in 0 until PLAYLIST_LIMIT && referencePattern.matches(track.id)) }
}

data class PlaylistPage(val summary: PlaylistSummary, val entries: List<PlaylistEntry>, val nextOffset: Int?,
    val query: String = "") {
    /** Pages are offsets into one filtered revision. Never concatenate two revisions or renumber search results. */
    fun append(page: PlaylistPage): PlaylistPage {
        if (page.summary.id != summary.id || page.summary.revision != summary.revision)
            throw OnlineFailure(OnlineFailure.Kind.PLAYLIST_CHANGED)
        if (page.query != query || nextOffset != entries.size || page.summary.count != summary.count ||
            page.entries.isEmpty() || page.entries.first().ordinal <= entries.last().ordinal)
            throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
        val merged = entries + page.entries
        if (merged.size > summary.count || merged.distinctBy { it.id }.size != merged.size ||
            merged.distinctBy { it.track.id }.size != merged.size)
            throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
        return copy(entries = merged, nextOffset = page.nextOffset)
    }
}

data class PlaylistReceipt(val playlistId: String, val revision: Int, val added: Int, val skipped: Int)

/** Immutable body and command ID. Even a retry after a lost receipt must send exactly this request. */
class PlaylistCommand private constructor(val action: String, val target: PlaylistSummary?, encode: JSONObject.() -> Unit) {
    internal val body = JSONObject().put("commandId", UUID.randomUUID().toString()).put("action", action).apply {
        if (target != null) put("playlistId", target.id).put("expectedRevision", target.revision)
        encode()
    }.toString()

    companion object {
        private fun JSONObject.title(name: String, description: String? = null) {
            require(name.trim().length in 1..120 && (description == null || description.length <= 2000))
            put("name", name.trim())
            if (description != null) put("description", description)
        }
        fun create(name: String, description: String) = PlaylistCommand("create", null) { title(name, description) }
        fun fromQueue(name: String, description: String, queue: QueueToSave, remaining: Boolean) =
            PlaylistCommand("from-queue", null) {
                title(name, description)
                put("scope", if (remaining) "remaining" else "all")
                put("expectedQueueRevision", queue.revision)
                put("currentQueueItemId", queue.current ?: JSONObject.NULL)
            }
        fun rename(list: PlaylistSummary, name: String, description: String) =
            PlaylistCommand("rename", list) { title(name, description) }
        fun duplicate(list: PlaylistSummary, name: String) = PlaylistCommand("duplicate", list) { title(name) }
        fun delete(list: PlaylistSummary) = PlaylistCommand("delete", list) {}
        fun add(list: PlaylistSummary, refs: List<String>) = PlaylistCommand("add", list) {
            require(refs.size in 1..PLAYLIST_LIMIT && refs.all(referencePattern::matches))
            put("trackRefs", JSONArray(refs)).put("duplicates", "skip")
        }
        private fun JSONObject.items(ids: Set<String>) {
            require(ids.size in 1..PLAYLIST_LIMIT && ids.all(::validPlaylistId))
            put("itemIds", JSONArray(ids.toList()))
        }
        fun remove(list: PlaylistSummary, ids: Set<String>) = PlaylistCommand("remove", list) { items(ids) }
        fun move(list: PlaylistSummary, ids: Set<String>, before: String?) = PlaylistCommand("move", list) {
            require(before == null || validPlaylistId(before) && before !in ids)
            items(ids)
            put("beforeId", before ?: JSONObject.NULL)
        }
    }
}

data class QueueToSave(val revision: Long, val current: String?) {
    init { require(revision >= 0 && (current == null || validPlaylistId(current))) }
}

internal object PlaylistJson {
    private fun JSONObject.number(key: String): Long {
        val value = get(key)
        require(value is Int || value is Long)
        return (value as Number).toLong().also { require(it >= 0) }
    }
    private fun JSONObject.integer(key: String) = number(key).also { require(it <= Int.MAX_VALUE) }.toInt()
    private fun summary(json: JSONObject): PlaylistSummary {
        val covers = json.getJSONArray("covers")
        require(covers.length() <= 4)
        return PlaylistSummary(json.get("id") as String, json.get("name") as String, json.get("description") as String,
            json.integer("revision"), json.integer("count"), json.number("durationMs"),
            List(covers.length()) { ArtworkRef.parse(covers.getString(it)) }.filterNotNull().filterNot { it.portrait })
    }
    fun index(json: JSONObject): List<PlaylistSummary> {
        val lists = json.getJSONArray("playlists")
        return List(lists.length()) { summary(lists.getJSONObject(it)) }.also { require(it.distinctBy { p -> p.id }.size == it.size) }
    }
    fun page(json: JSONObject, id: String, revision: Int?, offset: Int, query: String): PlaylistPage {
        val list = summary(json.getJSONObject("playlist"))
        require(list.id == id)
        if (revision != null && list.revision != revision) throw OnlineFailure(OnlineFailure.Kind.PLAYLIST_CHANGED)
        val rows = json.getJSONArray("items")
        require(rows.length() <= 100 && offset + rows.length() <= list.count && json.has("nextOffset"))
        val entries = List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val entry = PlaylistEntry(row.get("id") as String, row.integer("ordinal"),
                OnlineJson.track(row.getJSONObject("track")), when (row.getString("availability")) {
                    "available" -> Availability.AVAILABLE
                    "missing" -> Availability.MISSING
                    "unknown" -> Availability.UNKNOWN
                    "source_unavailable" -> Availability.SOURCE_UNAVAILABLE
                    else -> error("availability")
                })
            require(entry.ordinal in (offset + index) until list.count && (query.isNotEmpty() || entry.ordinal == offset + index))
            entry
        }
        require(entries.zipWithNext().all { (a, b) -> a.ordinal < b.ordinal })
        require(entries.distinctBy { it.id }.size == entries.size && entries.distinctBy { it.track.id }.size == entries.size)
        val next = if (json.isNull("nextOffset")) null else json.integer("nextOffset")
        if (next != null) require(entries.isNotEmpty() && next == offset + entries.size && next < list.count)
        else if (query.isEmpty()) require(offset + entries.size == list.count)
        return PlaylistPage(list, entries, next, query)
    }
    fun receipt(json: JSONObject, command: PlaylistCommand): PlaylistReceipt {
        val receipt = PlaylistReceipt(json.get("playlistId") as String, json.integer("revision"),
            json.integer("added"), json.integer("skipped"))
        val target = command.target
        require(validPlaylistId(receipt.playlistId) && receipt.added in 0..PLAYLIST_LIMIT && receipt.skipped in 0..PLAYLIST_LIMIT)
        if (target == null || command.action == "duplicate") {
            require(receipt.playlistId != target?.id && receipt.revision == 0)
        } else {
            val delta = if (command.action == "add" && receipt.added == 0) 0 else 1
            require(receipt.playlistId == target.id && receipt.revision == target.revision + delta)
        }
        if (command.action == "add") require(receipt.added + receipt.skipped == JSONObject(command.body).getJSONArray("trackRefs").length())
        return receipt
    }
}
