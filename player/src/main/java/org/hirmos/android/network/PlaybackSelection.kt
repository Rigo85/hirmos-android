package org.hirmos.android.network

import org.hirmos.android.downloads.referencePattern

sealed interface QueueSelection

/** The server materializes the whole collection at play time, independently of the visible page. */
data class FavoriteSelection(val shuffle: Boolean, val trackRef: String?) : QueueSelection {
    init { require(trackRef == null || referencePattern.matches(trackRef)) }
}

data class PlaylistSelection(val id: String, val revision: Int, val item: String?, val shuffle: Boolean) : QueueSelection {
    init { require(validPlaylistId(id) && revision >= 0 && (item == null || validPlaylistId(item))) }
    fun matches(page: PlaylistPage) = page.summary.id == id && page.summary.revision == revision && page.summary.count > 0 &&
        (item == null || page.entries.any { it.id == item && it.availability == Availability.AVAILABLE })
}

/** A local list in server order, with the selected occurrence captured once per user action. */
data class PlaybackSelection(val type: String, val reference: String, val tracks: List<RemoteTrack>, val index: Int) : QueueSelection {
    init {
        require(type in setOf("album", "artist", "genre", "home"))
        require(reference.length in 1..2048 && tracks.size in 1..5000 && index in tracks.indices)
    }
}

enum class SongSection { POPULAR, ARTIST, GENRE, RECENT, HABITS }

/** Never pass thousands of rows through a controller Bundle. Recheck the exact page and track at delivery. */
data class SongChoice(val page: Long, val section: SongSection, val index: Int, val id: String, val count: Int) {
    fun resolve(detail: Detail?): PlaybackSelection? {
        if (detail == null || detail.key != page || count !in 1..5000) return null
        val (type, reference, tracks) = when (detail) {
            is Detail.Style -> if (section == SongSection.GENRE)
                Triple("genre", detail.genre.name, detail.genre.tracks) else return null
            is Detail.Artist -> Triple("artist", detail.info.artist.id, when (section) {
                SongSection.POPULAR -> detail.info.popular
                SongSection.ARTIST -> detail.songs?.tracks ?: return null
                else -> return null
            })
            is Detail.Recent -> if (section == SongSection.RECENT)
                Triple("home", "activity:recent", detail.page.tracks) else return null
            is Detail.Listening -> if (section == SongSection.HABITS && detail.page.query.kind == HabitKind.TRACKS)
                Triple("home", "habits:" + detail.page.query.period.wire, detail.page.tracks.map { it.item }) else return null
            is Detail.Album, is Detail.Year, is Detail.Saved, is Detail.Playlist -> return null
        }
        if (tracks.size != count || tracks.getOrNull(index)?.id != id) return null
        return PlaybackSelection(type, reference, tracks, index)
    }
}
