package org.hirmos.android.downloads

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.hirmos.android.network.*

/** Fetch every unfiltered page against the revision on which Download was tapped.
 * No journal write or transfer is allowed until the whole snapshot has been verified. */
internal suspend fun OnlineGateway.playlistPlan(access: AccessRecord, list: PlaylistSummary, current: () -> Boolean): SavePlan? {
    suspend fun checkAccount() {
        currentCoroutineContext().ensureActive()
        if (!current() || access.session.expiresAt <= System.currentTimeMillis()) throw OnlineFailure(OnlineFailure.Kind.SESSION)
    }
    checkAccount()
    if (list.count == 0) return null
    val songs = ArrayList<RemoteTrack>(list.count)
    val refs = HashSet<String>()
    val items = HashSet<String>()
    do {
        val page = playlist(access, list.id, list.revision, songs.size)
        checkAccount()
        if (page.summary.id != list.id || page.summary.revision != list.revision || page.summary.count != list.count)
            throw OnlineFailure(OnlineFailure.Kind.PLAYLIST_CHANGED)
        if (page.query.isNotEmpty() || page.entries.isEmpty() || page.entries.size > 100)
            throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
        for (row in page.entries) {
            if (row.availability != Availability.AVAILABLE) throw OnlineFailure(OnlineFailure.Kind.PLAYLIST_UNAVAILABLE)
            if (row.ordinal != songs.size || !refs.add(row.track.id) || !items.add(row.id) || songs.size >= list.count)
                throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            songs.add(row.track)
        }
        if (page.nextOffset != songs.size.takeIf { it < list.count }) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
    } while (songs.size < list.count)
    return SavePlan(SavePlan.playlist(list.id), list.name, "Playlist · versión " + list.revision, songs)
}
