package org.hirmos.android.online

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hirmos.android.network.RemoteTrack

data class OnlinePlaybackState(val active: Boolean = false, val connected: Boolean = false, val busy: Boolean = false,
    val snapshot: PlaybackSnapshot? = null, val track: RemoteTrack? = null, val ownsAudio: Boolean = false,
    val playing: Boolean = false, val positionMs: Long = 0, val message: String? = null,
    val replaceQueueRevision: Long? = null, val reporting: Boolean = false) {
    val controlsBusy get() = busy && !reporting
}

/** Read-only UI projection; the service owns the coordinator and the audio. */
class OnlinePlaybackProjection {
    internal val mutable = MutableStateFlow(OnlinePlaybackState())
    val state = mutable.asStateFlow()
}

interface OnlineAudio {
    val position: Long
    val playing: Boolean
    val wantsPlayback: Boolean
    val buffering: Boolean
    val ended: Boolean
    val suppressed: Boolean
    /** Only speculate when the rest of the playing track is already buffered. */
    val bufferedToEnd: Boolean
    val duration: Long
    fun preload(track: RemoteTrack)
    fun cancelPreload()
    fun close() { cancelPreload(); clear() }
    fun load(track: RemoteTrack, attempt: Int, position: Long)
    fun play()
    fun pause()
    fun clear()
}
interface TransitionGuard { fun acquire(timeoutMs: Long); fun release() }
