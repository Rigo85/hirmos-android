package org.hirmos.android.offline

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hirmos.android.downloads.Inventory
import org.hirmos.android.downloads.Original
import java.util.UUID

internal enum class LocalPhase { OPENING, STANDARD, ENTERING, LOCAL, RETURNING, COMMITTING, UNAVAILABLE }

internal data class SavedGroup(val id: String, val isAlbum: Boolean, val single: Boolean = false) {
    fun contains(song: Original) = when {
        single -> !isAlbum && song.ref == id
        isAlbum -> song.albumId == id
        else -> song.artistId == id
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
)

/** Only the service changes the mode. Send a short single-use key over Binder, never thousands of rows. */
internal class OfflineSession {
    private val mutable = MutableStateFlow(LocalView())
    val state = mutable.asStateFlow()
    private var offered: Choice? = null
    internal data class Choice(val owner: String, val ids: List<String>, val start: Int?,
        val shuffled: Boolean = false, val revision: Long? = null,
        val token: String = UUID.randomUUID().toString(), val entry: SavedGroup? = null)

    fun show(value: LocalView) {
        if (value.phase != LocalPhase.LOCAL || value.inventory !== state.value.inventory) offered = null
        mutable.value = value
    }
    fun message(text: String?) { mutable.value = state.value.copy(message = text) }
    fun offer(entries: List<Original>, index: Int?, shuffled: Boolean = false): String? {
        val current = state.value
        if (current.phase != LocalPhase.LOCAL) return null
        return stage(current.inventory ?: return null, entries, index, shuffled = shuffled, revision = current.revision)
    }
    fun offerFromCatalog(inventory: Inventory, entries: List<Original>, index: Int, entry: SavedGroup): String? {
        if (state.value.phase != LocalPhase.STANDARD || entry.id.isBlank() || !entries.all(entry::contains)) return null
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
