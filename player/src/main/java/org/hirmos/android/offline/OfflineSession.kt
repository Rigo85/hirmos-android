package org.hirmos.android.offline

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hirmos.android.downloads.Inventory
import org.hirmos.android.downloads.Original
import org.hirmos.android.downloads.SavePlan
import java.util.UUID

internal enum class LocalPhase { OPENING, STANDARD, ENTERING, LOCAL, RETURNING, COMMITTING, UNAVAILABLE }

internal data class SavedGroup(val id: String, val isAlbum: Boolean, val single: Boolean = false,
    val selectionRequest: String? = null) {
    fun contains(song: Original) = when {
        selectionRequest != null -> false // Membership requires the whole snapshot, not a matching credit.
        single -> !isAlbum && song.ref == id
        isAlbum -> song.albumId == id
        else -> song.artistId == id
    }
    fun matches(inventory: Inventory, ids: List<String>): Boolean {
        if (selectionRequest == null) return ids.all { ref -> inventory.songs[ref]?.let(::contains) == true }
        if (single || isAlbum || !SavePlan.snapshot(id)) return false
        val selection = inventory.byKey[id] ?: return false
        return selection.info.owner == inventory.owner && selection.info.requestId == selectionRequest &&
            selection.songs.filter { it.ready && it.owner == inventory.owner }.map { it.ref } == ids
    }
}

internal data class LocalView(
    val phase: LocalPhase = LocalPhase.OPENING,
    val inventory: Inventory? = null,
    val queue: List<Original> = emptyList(),
    val message: String? = null,
    val entry: SavedGroup? = null,
    val shuffled: Boolean = false,
    val revision: Long = 0,
    val baseOrder: List<String> = queue.map { it.ref },
    val executionId: String? = null,
    val savingOrder: Boolean = false,
)

/** Only the service changes the mode. Send a short single-use key over Binder, never thousands of rows. */
internal class OfflineSession {
    private val mutable = MutableStateFlow(LocalView())
    val state = mutable.asStateFlow()
    private var offered: Choice? = null
    private var pendingEdit: Pair<String, LocalEdit>? = null
    fun offerEdit(edit: LocalEdit): String? {
        val cursor = edit.cursor
        if (state.value.savingOrder || cursor != state.value.cursor(cursor.index)) return null
        val token = UUID.randomUUID().toString()
        pendingEdit = token to edit
        return token
    }
    fun takeEdit(token: String?): LocalEdit? {
        val pending = pendingEdit?.takeIf { it.first == token } ?: return null
        pendingEdit = null
        return pending.second.takeIf { !state.value.savingOrder && state.value.cursor(it.cursor.index) == it.cursor }
    }
    internal data class Choice(val owner: String, val ids: List<String>, val start: Int?,
        val shuffled: Boolean = false, val revision: Long? = null,
        val token: String = UUID.randomUUID().toString(), val entry: SavedGroup? = null)

    fun show(value: LocalView) {
        if (value.phase != LocalPhase.LOCAL || value.inventory !== state.value.inventory) offered = null
        if (value.phase != LocalPhase.LOCAL || value.inventory !== state.value.inventory ||
            state.value.executionId != value.executionId || state.value.revision != value.revision) pendingEdit = null
        mutable.value = value
    }
    fun message(text: String?) { mutable.value = state.value.copy(message = text) }
    fun offer(entries: List<Original>, index: Int?, shuffled: Boolean = false): String? {
        val current = state.value
        if (current.phase != LocalPhase.LOCAL) return null
        return stage(current.inventory ?: return null, entries, index, shuffled = shuffled, revision = current.revision)
    }
    fun offerFromCatalog(inventory: Inventory, entries: List<Original>, index: Int, entry: SavedGroup): String? {
        if (state.value.phase != LocalPhase.STANDARD || entry.id.isBlank() ||
            !entry.matches(inventory, entries.map { it.ref })) return null
        return stage(inventory, entries, index, entry)
    }
    private fun stage(inventory: Inventory, entries: List<Original>, index: Int?, entry: SavedGroup? = null,
        shuffled: Boolean = false, revision: Long? = null): String? {
        if (entries.size !in 1..5000 || (index != null && index !in entries.indices) ||
            entries.any { it.owner != inventory.owner || !it.ready || inventory.songs[it.ref] != it } ||
            entries.distinctBy { it.ref }.size != entries.size)
            return null
        val choice = Choice(inventory.owner, entries.map { it.ref }, index, shuffled, revision, entry = entry)
        offered = choice
        return choice.token
    }
    fun take(token: String?): Choice? {
        if (state.value.phase != LocalPhase.LOCAL) return null
        return consume(token, state.value.inventory?.owner ?: return null)?.takeIf { it.revision == state.value.revision }
    }
    fun takeForEntry(token: String?, owner: String): Choice? {
        if (state.value.phase != LocalPhase.STANDARD) return null
        return consume(token, owner)
    }
    private fun consume(token: String?, owner: String): Choice? {
        val choice = offered?.takeIf { it.token == token && it.owner == owner } ?: return null
        offered = null
        return choice
    }
}
