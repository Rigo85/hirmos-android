package org.hirmos.android.online

import org.hirmos.android.network.RemoteTrack

/** A label for navigation only. It carries neither a queue nor the right to send a control. */
internal data class SongKey(val profile: String, val session: String, val anchor: PlaybackAnchor, val id: String)
internal data class LastSong(val key: SongKey, val revision: Long, val track: RemoteTrack?,
    val position: Long, val remote: Boolean)

internal fun OnlinePlaybackState.songKey(profile: String): SongKey? {
    val current = snapshot ?: return null
    return SongKey(profile, current.session, current.anchor, current.track ?: return null)
}

internal fun lastSong(profile: String, previous: LastSong?, state: OnlinePlaybackState,
    preview: Pair<SongKey, RemoteTrack>? = null, saved: RemoteTrack? = null): LastSong? {
    val prior = previous?.takeIf { it.key.profile == profile }
    val current = state.snapshot ?: run {
        if (state.connected || prior == null) return null
        // Inventory loading may finish after the socket has already dropped the snapshot.
        return if (prior.track == null && saved?.id == prior.key.id) prior.copy(track = saved) else prior
    }
    if (prior?.key?.session == current.session && prior.revision > current.revision) return prior
    val key = state.songKey(profile) ?: return null
    val matching = prior?.takeIf { it.key == key }
    val info = state.track?.takeIf { it.id == key.id }
        ?: preview?.takeIf { it.first == key && it.second.id == key.id }?.second
        ?: matching?.track ?: saved?.takeIf { it.id == key.id }
    val position = when {
        state.connected || state.ownsAudio -> state.positionMs
        matching != null -> matching.position
        else -> current.position
    }
    val remote = if (state.connected || state.ownsAudio) state.remote != null
        else matching?.remote ?: (current.owner != null)
    return LastSong(key, current.revision, info, position, remote)
}
