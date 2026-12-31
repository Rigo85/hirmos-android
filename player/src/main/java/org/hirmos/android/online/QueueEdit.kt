package org.hirmos.android.online

import org.hirmos.android.downloads.referencePattern
import org.hirmos.android.network.FavoriteSelection
import org.hirmos.android.network.PlaybackSelection
import org.hirmos.android.network.PlaylistSelection
import org.hirmos.android.network.QueueSelection
import org.hirmos.android.network.validPlaylistId
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A progress report can advance the general revision while a menu is open. */
internal data class QueueBasis(val session: String, val revision: Long, val anchor: PlaybackAnchor,
    val status: String, val owner: String?)

internal val PlaybackSnapshot.queueBasis get() = QueueBasis(session, queueRevision, anchor, status, owner)
internal enum class Placement(val wire: String) { QUEUE("queue"), NEXT("next"), END("end") }

internal sealed interface QueueOperation {
    data class Add(val refs: List<String>, val placement: Placement) : QueueOperation
    data class Playlist(val id: String, val revision: Int, val placement: Placement) : QueueOperation
    data class Move(val items: List<String>, val before: String?, val priority: Boolean) : QueueOperation
    data class Remove(val items: List<String>) : QueueOperation
    data object Clear : QueueOperation
    data class Undo(val id: String) : QueueOperation
}

internal fun QueueSelection.asAddition(): QueueOperation? = when (this) {
    is PlaybackSelection -> QueueOperation.Add(tracks.map { it.id }, Placement.QUEUE)
    is PlaylistSelection -> QueueOperation.Playlist(id, revision, Placement.QUEUE)
    is FavoriteSelection -> null // No add-favorites command in protocol 6.
}

/** Keep the visible order when a selection spans pages or the user checked rows in reverse. */
internal fun PlaybackSnapshot.moveNext(ids: Set<String>): QueueOperation.Move {
    val target = queue.subList(upcomingStart, queue.size).firstOrNull { it.id !in ids }
    return QueueOperation.Move(ids.toList(), target?.id, true)
}

internal data class QueueEdit(val basis: QueueBasis, val operation: QueueOperation) {
    fun matches(state: PlaybackSnapshot): Boolean {
        if (basis != state.queueBasis) return false
        fun entries(items: List<String>, from: Int): Boolean {
            if (items.isEmpty() || items.size > state.queue.size - from) return false
            val ids = items.toHashSet()
            return ids.size == items.size && state.queue.subList(from, state.queue.size).count { it.id in ids } == items.size
        }
        return when (val op = operation) {
            is QueueOperation.Add -> op.refs.size in 1..5000 && op.refs.all(referencePattern::matches)
            is QueueOperation.Playlist -> validPlaylistId(op.id) && op.revision >= 0
            is QueueOperation.Remove -> entries(op.items, 0) &&
                (op.items.size == 1 || state.anchor.item !in op.items)
            is QueueOperation.Move -> entries(op.items, state.upcomingStart) &&
                (op.before == null || op.before !in op.items &&
                    state.queue.subList(state.upcomingStart, state.queue.size).any { it.id == op.before })
            QueueOperation.Clear -> state.upcomingStart < state.queue.size
            is QueueOperation.Undo -> state.undo?.id == op.id
        }
    }
}

internal fun QueueOperation.json(): JSONObject = when (this) {
    is QueueOperation.Add -> JSONObject().put("action", "add").put("placement", placement.wire)
        .put("trackRefs", JSONArray(refs))
    is QueueOperation.Playlist -> JSONObject().put("action", "add-playlist").put("placement", placement.wire)
        .put("playlistId", id).put("playlistRevision", revision)
    is QueueOperation.Move -> JSONObject().put("action", "move").put("itemIds", JSONArray(items))
        .put("beforeId", before ?: JSONObject.NULL).put("priority", priority)
    is QueueOperation.Remove -> JSONObject().put("action", "remove").put("itemIds", JSONArray(items))
    QueueOperation.Clear -> JSONObject().put("action", "clear-upcoming")
    is QueueOperation.Undo -> JSONObject().put("action", "undo").put("undoId", id)
}

/** Single-use, in-process hand-off. Binder carries only the ticket, even for 5000 entries.
 * Both sides run on the main dispatcher. Closing the coordinator retires any unclaimed ticket. */
internal class QueueInbox {
    private class Ticket(val id: String, val profile: String, val edit: QueueEdit)
    private var pending: Ticket? = null
    fun offer(profile: String, edit: QueueEdit): String? {
        if (pending != null) return null
        val id = UUID.randomUUID().toString()
        pending = Ticket(id, profile, edit)
        return id
    }
    fun take(id: String?, profile: String): QueueEdit? {
        val item = pending?.takeIf { it.id == id } ?: return null
        pending = null
        return item.edit.takeIf { item.profile == profile }
    }
    fun discard(id: String) { if (pending?.id == id) pending = null }
    fun clear() { pending = null }
}

internal class QueueNotice(val text: String, val problem: Boolean = false)
internal const val CHANGED_QUEUE = "La cola o la reproducción cambió. Revisa el orden antes de volver a intentarlo."
internal const val UNKNOWN_EDIT = "No pudimos confirmar el cambio. Comprueba la cola antes de volver a intentarlo."

internal fun QueueOperation.confirmed(before: PlaybackSnapshot, reply: JSONObject): String {
    if (reply.optString("status") == "duplicate") return "La orden ya se había procesado. Revisa la cola actual."
    return when (this) {
        is QueueOperation.Add, is QueueOperation.Playlist -> {
            val info = reply.opt("notice") as? String
            val after = reply.optJSONObject("snapshot")?.optJSONArray("queue")?.length()
            val added = after?.minus(before.queue.size)
            when {
                this is QueueOperation.Add && refs.size == 1 && added == 0 -> "Esta canción ya está en la cola."
                this is QueueOperation.Add && refs.size == 1 && added == 1 -> when (this.placement) {
                    Placement.QUEUE -> "Canción añadida a la cola."
                    Placement.NEXT -> "Canción añadida a continuación."
                    Placement.END -> "Canción añadida al final."
                }
                else -> info?.takeIf { it.length in 1..350 } ?: "Cola actualizada."
            }
        }
        is QueueOperation.Move -> if (items.size == 1) "Canción movida." else "Canciones movidas."
        is QueueOperation.Remove -> if (items.size == 1) "Canción quitada de la cola." else "Selección quitada de la cola."
        QueueOperation.Clear -> "Se quitaron las siguientes canciones."
        is QueueOperation.Undo -> "Eliminación deshecha."
    }
}

internal fun queueError(code: String?, message: Any?): String = when (code) {
    "UNDO_EXPIRED" -> "Ya no se puede deshacer. Cambió la cola o pasaron 30 segundos."
    "QUEUE_LIMIT" -> "La cola admite hasta 5.000 canciones. No se añadió ninguna."
    "QUEUE_CHANGED", "INVALID_TRACK", "EMPTY_QUEUE", "TRACK_UNAVAILABLE" ->
        (message as? String)?.takeIf { it.length in 1..220 } ?: CHANGED_QUEUE
    else -> CHANGED_QUEUE
}
