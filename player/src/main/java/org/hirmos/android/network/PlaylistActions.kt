package org.hirmos.android.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import org.hirmos.android.downloads.referencePattern

sealed interface PlaylistEditor {
    data class Form(val list: PlaylistSummary? = null, val duplicate: Boolean = false,
        val queue: QueueToSave? = null, val thenAdd: List<String> = emptyList()) : PlaylistEditor
    data class Picker(val refs: List<String>, val source: String = "") : PlaylistEditor
    data class Search(val list: PlaylistSummary) : PlaylistEditor
    data class Arrange(val list: PlaylistSummary, val ids: Set<String>, val move: Boolean) : PlaylistEditor
    data class Delete(val list: PlaylistSummary) : PlaylistEditor
}

data class PlaylistDialog(val editor: PlaylistEditor, val choices: List<PlaylistSummary>? = null,
    val matches: LibraryResults? = null, val problem: OnlineFailure.Kind? = null,
    val retry: PlaylistCommand? = null, val created: Boolean = false, val fromDrag: Boolean = false)

/** All reads and commands use the same serialized account lifetime as the rest of the catalogue.
 * A read may yield to navigation. A write is not a screen job and is never replayed at a new revision. */
class PlaylistActions internal constructor(
    private val state: MutableStateFlow<OnlineState>, private val api: OnlineGateway,
    private val ready: () -> Boolean, private val cancelRead: () -> Boolean,
    private val now: () -> Long,
    private val submit: (Boolean, suspend (AccessRecord, Long) -> Unit) -> Unit,
) {
    private val detail get() = state.value.detail as? Detail.Playlist
    private val dialog get() = state.value.playlistDialog

    private suspend fun publish(change: (OnlineState) -> OnlineState) {
        currentCoroutineContext().ensureActive()
        state.value = change(state.value)
    }

    private suspend fun readPage(access: AccessRecord, id: String, revision: Int? = null, offset: Int = 0,
        query: String = "") = try {
        api.playlist(access, id, revision, offset, query)
    } catch (e: OnlineFailure) {
        if (e.kind == OnlineFailure.Kind.PLAYLIST_GONE) publish { current ->
            current.copy(playlists = current.playlists?.filterNot { it.id == id }, history = emptyList())
        }
        throw e
    }

    fun open(id: String) {
        val before = state.value
        if (!ready() || dialog != null || before.detail != null || before.destination != Destination.PLAYLISTS ||
            before.playlists?.none { it.id == id } != false) return
        submit(false) { access, key ->
            val page = readPage(access, id)
            publish { it.push(Detail.Playlist(key, page)).withSummary(page.summary) }
        }
    }

    fun refresh(query: String = detail?.page?.query.orEmpty(), more: Boolean = false) {
        val before = detail ?: return
        if (!ready() || dialog != null || query.length > 200) return
        val page = before.page
        val offset = if (more) page.nextOffset?.takeIf { query == page.query } ?: return else 0
        submit(false) { access, key ->
            val data = readPage(access, page.summary.id, if (more) page.summary.revision else null, offset, query)
            val next = if (more) before.copy(page = page.append(data)) else Detail.Playlist(key, data)
            publish { it.copy(history = it.history.dropLast(1) + next).withSummary(data.summary) }
        }
    }

    fun show(editor: PlaylistEditor) {
        if (!ready()) return
        val prior = dialog?.editor
        if (prior != null && !(prior is PlaylistEditor.Picker && editor is PlaylistEditor.Form &&
                editor.thenAdd == prior.refs && editor.list == null)) return
        when (editor) {
            is PlaylistEditor.Arrange -> {
                val page = detail?.page ?: return
                if (page.summary != editor.list || editor.ids.isEmpty() ||
                    !page.entries.mapTo(hashSetOf()) { it.id }.containsAll(editor.ids)) return
            }
            is PlaylistEditor.Picker -> if (editor.refs.size !in 1..PLAYLIST_LIMIT || !editor.refs.all(referencePattern::matches)) return
            is PlaylistEditor.Form -> if (editor.list != null && detail?.page?.summary != editor.list) return
            is PlaylistEditor.Search -> if (detail?.page?.summary != editor.list) return
            is PlaylistEditor.Delete -> if (detail?.page?.summary != editor.list) return
        }
        state.value = state.value.copy(playlistDialog = PlaylistDialog(editor), message = null, failure = null, playlistNotice = null)
        if (editor is PlaylistEditor.Picker) choices()
    }

    internal fun drop(page: PlaylistPage, chosen: Set<String>, row: String, after: Boolean) {
        if (!ready() || dialog != null || detail?.page !== page) return
        val move = page.drag(chosen, row, after) ?: return
        val request = PlaylistCommand.move(page.summary, move.ids, move.before)
        val prepared = PlaylistDialog(PlaylistEditor.Arrange(page.summary, move.ids, true), fromDrag = true)
        state.value = state.value.copy(playlistDialog = prepared, message = null, failure = null, playlistNotice = null)
        save(prepared, request)
    }

    fun choices() {
        val active = dialog ?: return
        if (!ready() || active.editor !is PlaylistEditor.Picker) return
        state.value = state.value.copy(playlistDialog = active.copy(choices = null, problem = null, retry = null))
        submit(false) { access, _ ->
            val index = api.playlists(access)
            publish { it.copy(playlistDialog = PlaylistDialog(active.editor, choices = index), playlists = index) }
        }
    }

    fun search(term: String, more: Boolean = false) {
        val active = dialog ?: return
        val query = term.trim()
        if (!ready() || active.editor !is PlaylistEditor.Search || query.length !in 1..200) return
        val previous = if (more) active.matches?.takeIf { it.term == query }?.page else null
        val cursor = if (more) previous?.nextCursor ?: return else null
        state.value = state.value.copy(playlistDialog = active.copy(problem = null))
        submit(false) { access, _ ->
            val page = api.search(access, query, cursor)
            if (page.nextCursor != null && (page.nextCursor.isBlank() || page.nextCursor == cursor))
                throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            val results = LibraryResults(query, previous?.append(page) ?: page)
            publish { it.copy(playlistDialog = active.copy(matches = results, problem = null)) }
        }
    }

    fun dismiss() {
        if (!state.value.canNavigate || dialog == null) return
        cancelRead()
        state.value = state.value.copy(playlistDialog = null, failure = null)
    }

    fun clearNotice() { state.value = state.value.copy(playlistNotice = null) }

    fun reload() {
        val active = dialog ?: return
        if (!ready()) return
        if (active.editor is PlaylistEditor.Picker) return choices()
        dismiss()
        if (active.problem == OnlineFailure.Kind.PLAYLIST_GONE) {
            state.value = state.value.copy(history = emptyList(), playlists = null)
        } else refresh()
    }

    /** Reject a double tap or a late callback belonging to another account, dialog or revision. */
    fun save(expected: PlaylistDialog, command: PlaylistCommand) {
        if (!ready() || dialog !== expected || expected.retry != null && expected.retry !== command) return
        if (!expected.created && command.target != null && command.target != detail?.page?.summary &&
            expected.choices?.contains(command.target) != true) return
        state.value = state.value.copy(playlistDialog = expected.copy(problem = null))
        submit(true) { access, key ->
            var active = expected
            var request = command
            val receipt = try {
                val first = api.editPlaylist(access, command)
                val form = expected.editor as? PlaylistEditor.Form
                if (command.action == "create" && form != null && form.thenAdd.isNotEmpty()) {
                    // Creation and membership are separate commands. Never recreate a confirmed list.
                    val fields = org.json.JSONObject(command.body)
                    val list = PlaylistSummary(first.playlistId, fields.getString("name"), fields.getString("description"),
                        first.revision, 0, 0, emptyList())
                    active = expected.copy(created = true, retry = null, problem = null)
                    request = PlaylistCommand.add(list, form.thenAdd)
                    publish { it.withSummary(list).copy(playlistDialog = active) }
                    api.editPlaylist(access, request)
                } else first
            } catch (e: OnlineFailure) {
                if (active.fromDrag && e.kind == OnlineFailure.Kind.PLAYLIST_CHANGED) {
                    // A conflict invalidates the gesture. Refresh once without repeating it on a new revision.
                    val current = detail ?: throw e
                    val data = readPage(access, current.page.summary.id)
                    publish {
                        it.copy(playlistDialog = null, history = it.history.dropLast(1),
                            playlistNotice = "La playlist cambió. Actualizamos el orden sin mover tu selección.")
                            .push(Detail.Playlist(key, data)).withSummary(data.summary)
                    }
                    return@submit
                }
                val uncertain = e.kind in setOf(OnlineFailure.Kind.UNAVAILABLE, OnlineFailure.Kind.RATE_LIMIT,
                    OnlineFailure.Kind.NETWORK, OnlineFailure.Kind.RESPONSE, OnlineFailure.Kind.TLS)
                publish { it.copy(playlistDialog = active.copy(retry = request.takeIf { uncertain })) }
                throw e
            }
            val target = receipt.playlistId
            val isPicker = expected.editor is PlaylistEditor.Picker || active.created
            val deleted = request.action == "delete"
            val note = receipt.explain(request.action)
            // A confirmed mutation stays confirmed even when the following GET fails or the network disappears.
            publish { current ->
                val history = if (deleted) emptyList() else current.history
                current.copy(playlistDialog = null, playlistNotice = note, history = history,
                    playlists = current.playlists?.filterNot { it.id == target })
            }
            if (deleted) return@submit
            val current = detail
            val editing = current?.page?.summary?.id == target
            val showPage = editing || !isPicker
            val query = if (editing && request.action in setOf("rename", "remove", "move")) current.page.query else ""
            try {
                if (!showPage) {
                    val index = api.playlists(access)
                    publish { it.copy(playlists = index) }
                } else {
                    val page = api.playlist(access, target, query = query)
                    publish {
                        val base = if (current == null) it else it.copy(history = it.history.dropLast(1))
                        base.push(Detail.Playlist(key, page)).withSummary(page.summary)
                    }
                }
            } catch (e: OnlineFailure) {
                if (e.kind == OnlineFailure.Kind.SESSION || e.kind == OnlineFailure.Kind.ACCOUNT_CHANGED) throw e
                publish { it.copy(playlists = null, history = if (editing) it.history.dropLast(1) else it.history,
                    failure = e.kind, retryAt = now() + e.retryAfterMs,
                    message = "Cambio guardado. Actualiza las playlists para ver el resultado. " + e.userMessage) }
            }
        }
    }

    private fun OnlineState.withSummary(list: PlaylistSummary) =
        copy(playlists = playlists?.let { index ->
            if (index.any { it.id == list.id }) index.map { if (it.id == list.id) list else it } else listOf(list) + index
        })

    private fun PlaylistReceipt.explain(action: String) = when (action) {
        "delete" -> "Playlist eliminada. Las descargas se conservan."
        "rename" -> "Datos guardados."
        "duplicate" -> "Playlist duplicada."
        "remove" -> "Selección quitada de la playlist."
        "move" -> "Orden guardado."
        "create" -> "Playlist creada."
        else -> {
            val saved = when {
                action == "from-queue" -> "Cola guardada como playlist."
                added == 0 -> "Ya estaba en la playlist."
                added == 1 -> "Se añadió una canción."
                else -> "Se añadieron $added canciones."
            }
            if (skipped == 0 || added == 0) saved
            else saved + if (skipped == 1) " Se omitió una repetida." else " Se omitieron $skipped repetidas."
        }
    }
}
