package org.hirmos.android.online

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hirmos.android.network.RemoteTrack

data class OnlinePlaybackState(val active: Boolean = false, val connected: Boolean = false, val busy: Boolean = false,
    val snapshot: PlaybackSnapshot? = null, val track: RemoteTrack? = null, val ownsAudio: Boolean = false,
    val playing: Boolean = false, val positionMs: Long = 0, val message: String? = null,
    val replaceQueueRevision: Long? = null, val reporting: Boolean = false,
    val connecting: Boolean = false, val recoverable: Boolean = false,
    val remote: RemoteTarget? = null) {
    val controlsBusy get() = busy && !reporting
    val manualReconnect get() = active && !connected && !connecting
    val automaticReconnect get() = manualReconnect && recoverable
    val hasPlayer get() = ownsAudio || remote != null
    val canControl get() = connected && hasPlayer && !controlsBusy
    val wantsPlay get() = hasPlayer && snapshot?.status == "playing"
    val needsInteraction get() = remote != null && snapshot?.phase == "awaiting_interaction"
    // A local pause must still be possible during a heartbeat or transport outage.
    val canToggle get() = snapshot?.track != null &&
        ((canControl && !needsInteraction) || (ownsAudio && wantsPlay))
}

/** The recipient of a tap. Heartbeats can change the revision without changing this target. */
data class RemoteTarget(val session: String, val anchor: PlaybackAnchor)

/** Read-only UI projection; the service owns the coordinator and the audio. */
class OnlinePlaybackProjection {
    internal val mutable = MutableStateFlow(OnlinePlaybackState())
    val state = mutable.asStateFlow()
}

internal const val NEXT_AUDIO_MS = 6_000L

interface OnlineAudio {
    val position: Long
    val playing: Boolean
    val wantsPlayback: Boolean
    val buffering: Boolean
    val ended: Boolean
    val suppressed: Boolean
    /** Playable audio ahead of the current position, independent of time elapsed. */
    val bufferedAheadMs: Long
    val bufferedToEnd: Boolean
    fun preload(track: RemoteTrack)
    fun cancelPreload()
    fun close() { cancelPreload(); clear() }
    fun load(track: RemoteTrack, attempt: Int, position: Long)
    fun play()
    fun pause()
    fun clear()
}
interface TransitionGuard { fun acquire(timeoutMs: Long); fun release() }
