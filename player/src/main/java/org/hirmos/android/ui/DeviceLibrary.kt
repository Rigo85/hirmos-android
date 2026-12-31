package org.hirmos.android.ui

import org.hirmos.android.downloads.*
import org.hirmos.android.offline.SavedGroup
import java.text.Normalizer
import java.util.Locale

internal enum class DownloadView(val label: String) {
    SAVES("Transferencias"), ALBUMS("Álbumes"), ARTISTS("Artistas"), PLAYLISTS("Playlists"), SONGS("Canciones")
}

internal data class LocalRow(
    val id: String, val title: String, val subtitle: String, val tracks: List<Original>,
    val saved: LocalSelection? = null, val albums: List<LocalRow> = emptyList(),
    val albumCredit: Selection? = null, val total: Int? = null,
) {
    val image get() = tracks.firstOrNull() ?: albums.firstOrNull()?.tracks?.firstOrNull()
    val reference get() = id.takeUnless { it == UNKNOWN }
    val savedCount get() = when {
        total != null && tracks.size < total -> "${tracks.size} de $total canciones guardadas"
        tracks.size == 1 -> "1 canción guardada"
        else -> "${tracks.size} canciones guardadas"
    }
}

/** A filtered list and a shuffled queue need not have the same indices. */
internal class LocalQueueIndex(queue: List<Original>, private val base: List<String> = queue.map { it.ref },
    private val allowSingleShortcut: Boolean = true) {
    private val owner = queue.firstOrNull()?.owner
    private val positions = queue.withIndex().associate { it.value.ref to it.index }
    fun position(song: Original) = positions[song.ref]?.takeIf { song.owner == owner }

    // Compare the chosen order, even when shuffled. Two playlists can contain the same
    // songs in different orders. Keep the "Last song" shortcut outside saved playlists.
    fun controls(tracks: List<Original>, playlist: Boolean = false): Boolean = when {
        positions.isEmpty() -> false
        positions.size == 1 && !playlist && allowSingleShortcut -> tracks.any { position(it) != null }
        else -> tracks.size == positions.size && tracks.size == base.size &&
            tracks.indices.all { tracks[it].ref == base[it] && position(tracks[it]) != null }
    }
}

/** A tap in Downloads must play only ready members, in the order of this group, for this account. */
internal data class SavedPlayback(val group: SavedGroup, val tracks: List<Original>) {
    fun indexOf(song: Original): Int? = tracks.indexOf(song).takeIf { it >= 0 }
}

internal fun LocalRow.playable(view: DownloadView, owner: String): SavedPlayback? {
    val ready = tracks.filter { it.ready && it.owner == owner }
    if (ready.isEmpty()) return null
    val info = saved?.info?.takeIf { it.owner == owner }
    val album = info?.albumId
    if ((view == DownloadView.SAVES || view == DownloadView.PLAYLISTS) && SavePlan.snapshot(id)) {
        if (info == null || info.key != id || saved.songs.filter { it.ready } != ready) return null
        return SavedPlayback(SavedGroup(id, false, selectionRequest = info.requestId), ready)
    }
    val group = when {
        view == DownloadView.ALBUMS && reference != null -> SavedGroup(id, true)
        view == DownloadView.ARTISTS && reference != null -> SavedGroup(id, false)
        view == DownloadView.SAVES && album != null -> SavedGroup(album, true)
        ready.size == 1 -> SavedGroup(ready.single().ref, false, single = true)
        else -> return null
    }
    return SavedPlayback(group, ready).takeIf { ready.all(group::contains) }
}

private const val UNKNOWN = "?"
private val accents = Regex("[\\u0300-\\u036f]")
internal fun String.searchKey(): String =
    Normalizer.normalize(this, Normalizer.Form.NFD).replace(accents, "").lowercase(Locale.ROOT)

/** Project only complete originals from this profile. The query selects groups, never their members. */
internal class DeviceLibrary(private val inventory: Inventory) {
    private val ready = inventory.songs.values.filter { it.ready && it.owner == inventory.owner }
    private val plans = inventory.selections.filter { it.info.owner == inventory.owner }
    private val labels by lazy {
        (ready + plans.flatMap { it.songs }).associate { it.ref to listOf(it.title, it.artist, it.album).joinToString(" ").searchKey() }
    }
    private val albums by lazy {
        ready.groupBy { it.albumId?.takeIf(String::isNotBlank) ?: UNKNOWN }.mapValues { (id, songs) ->
            val plan = inventory.byKey["album:$id"]?.takeIf { it.info.owner == inventory.owner && it.info.albumId == id }
            val order = plan?.songs?.mapIndexed { index, song -> song.ref to index }?.toMap()
            val sorted = if (order == null) songs else songs.sortedBy { order[it.ref] ?: Int.MAX_VALUE }
            val total = order?.size?.takeIf { songs.all { it.ref in order } }
            val title = plan?.info?.title ?: songs.first().album
            LocalRow(id, title.takeIf { id != UNKNOWN && it.isNotBlank() } ?: "Sin identificar",
                if (total != null && sorted.size < total) "${sorted.size} de $total guardadas" else songCount(sorted.size),
                sorted, albumCredit = plan?.info, total = total)
        }
    }
    private val artists by lazy {
        val credited = ready.groupBy { it.artistId?.takeIf(String::isNotBlank) ?: UNKNOWN }
        val releases = albums.values.filter { !it.albumCredit?.albumArtistId.isNullOrBlank() }
            .groupBy { it.albumCredit!!.albumArtistId!! }
        (credited.keys + releases.keys).associateWith { id ->
            val songs = credited[id].orEmpty()
            val discs = releases[id].orEmpty().sortedBy { it.title.lowercase() }
            val name = discs.firstOrNull()?.albumCredit?.subtitle?.takeIf { it.isNotBlank() } ?: songs.firstOrNull()?.artist
            val summary = listOfNotNull(albumCount(discs.size).takeIf { discs.isNotEmpty() },
                songCount(songs.size).takeIf { songs.isNotEmpty() }).joinToString(" · ")
            LocalRow(id, name?.takeIf { id != UNKNOWN && it.isNotBlank() } ?: "Sin identificar",
                summary, songs, albums = discs)
        }
    }

    fun link(kind: MusicEntity, id: String): LocalRow? {
        if (id.isBlank() || id == UNKNOWN) return null
        return if (kind == MusicEntity.ALBUM) albums[id] else artists[id]
    }

    fun rows(view: DownloadView, term: String): List<LocalRow> {
        val query = term.trim().searchKey()
        fun Original.matches() = query.isEmpty() || labels[ref]?.contains(query) == true
        if (view == DownloadView.SAVES) return plans.filter { plan ->
            query.isEmpty() || plan.info.title.searchKey().contains(query) ||
                plan.info.subtitle.searchKey().contains(query) || plan.songs.any { it.matches() }
        }.map { LocalRow(it.info.key, it.info.title, it.info.subtitle, it.songs, it) }
        if (view == DownloadView.PLAYLISTS) return plans.filter { SavePlan.snapshot(it.info.key) }.mapNotNull { plan ->
            val songs = plan.songs.filter { it.ready && it.owner == inventory.owner }
            if (songs.isEmpty() || !plan.info.title.searchKey().contains(query) && songs.none { it.matches() })
                return@mapNotNull null
            val count = if (songs.size == plan.songs.size) songCount(songs.size)
                else "${songs.size} de ${plan.songs.size} guardadas"
            LocalRow(plan.info.key, plan.info.title, count, songs, saved = plan, total = plan.songs.size)
        }
        if (view == DownloadView.SONGS) return ready.filter { it.matches() }
            .map { LocalRow(it.ref, it.title, it.artist, listOf(it)) }.sortedBy { it.title.lowercase() }
        val groups = if (view == DownloadView.ALBUMS) albums else artists
        return groups.values.mapNotNull { group ->
            if (query.isEmpty() || group.title.searchKey().contains(query) ||
                group.albumCredit?.subtitle?.searchKey()?.contains(query) == true) return@mapNotNull group
            val count = group.tracks.count { it.matches() }
            when {
                count > 0 && count < group.tracks.size -> group.copy(subtitle =
                    (if (count == 1) "1 coincidencia" else "$count coincidencias") + " · " + group.subtitle)
                count > 0 || group.albums.any { it.title.searchKey().contains(query) || it.tracks.any { song -> song.matches() } } -> group
                else -> null
            }
        }.sortedBy { it.title.lowercase() }
    }
}

internal fun Inventory.linkedGroup(kind: MusicEntity, id: String) = DeviceLibrary(this).link(kind, id)
internal fun Inventory.rows(view: DownloadView, term: String) = DeviceLibrary(this).rows(view, term)
