package org.hirmos.android.online

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hirmos.android.network.RemoteTrack

enum class FailureStatus { PENDING, UNCERTAIN, QUEUE_CHANGED, REFUSED }

data class OnlinePlaybackState(val active: Boolean = false, val connected: Boolean = false, val busy: Boolean = false,
    val snapshot: PlaybackSnapshot? = null, val track: RemoteTrack? = null, val ownsAudio: Boolean = false,
    val playing: Boolean = false, val positionMs: Long = 0, val message: String? = null,
    val replaceQueueRevision: Long? = null, val reporting: Boolean = false,
    val connecting: Boolean = false, val recoverable: Boolean = false,
    val remote: RemoteTarget? = null, val recoverableLease: Boolean = false,
    val undoDeadline: Long? = null, val canAppendInstead: Boolean = false,
    val failureDelivery: FailureStatus? = null, val retryWaitMs: Long = 0L,
    val noticeTitles: Map<String, String> = emptyMap()) {
    val controlsBusy get() = busy && !reporting
    val manualReconnect get() = active && !connected && !connecting
    val automaticReconnect get() = manualReconnect && recoverable
    val hasPlayer get() = ownsAudio || remote != null
    val canControl get() = connected && hasPlayer && !controlsBusy
    val wantsPlay get() = hasPlayer && snapshot?.status == "playing"
    // A paused lease can outlive the network. It must not hide a playable copy on this device.
    // Keep the live pause action available while the engine still has authorized audio.
    val showSavedAction get() = !connected && !(ownsAudio && (wantsPlay || playing))
    val needsInteraction get() = remote != null && snapshot?.phase == "awaiting_interaction"
    // A missing remote can also mean an expired clock estimate or an old lease on this phone.
    // Only a synchronized, explicitly unowned pause can use Play without an existing renderer.
    val canResumeHere get() = connected && snapshot?.freePause == true && !hasPlayer
    val showToggle get() = hasPlayer || canResumeHere
    internal val output: Output? get() = when {
        snapshot?.track == null || snapshot.status == "stopped" -> null
        ownsAudio -> Output.LOCAL
        !connected -> null
        remote != null -> Output.REMOTE
        canResumeHere -> Output.FREE
        recoverableLease || snapshot.owner == null && snapshot.phase in attention -> Output.RECOVER
        else -> Output.REFRESH
    }
    internal fun tap(profile: String?): PlaybackTap? {
        val source = output ?: return null
        val state = snapshot ?: return null
        return PlaybackTap(profile ?: return null, RemoteTarget(state.session, state.anchor),
            state.track ?: return null, state.status, state.owner, source,
            state.position.takeIf { source == Output.FREE }, state.activeFailureId,
            state.queueRevision.takeIf { failureDelivery != null }, state.repeat.takeIf { failureDelivery != null })
    }
    // A local pause must still be possible during a heartbeat or transport outage.
    val canToggle get() = snapshot?.track != null &&
        ((failureDelivery == null && canControl && !needsInteraction && snapshot.status != "stopped" &&
            snapshot.phase !in setOf("error", "blocked")) ||
            (canResumeHere && !controlsBusy) || (ownsAudio && wantsPlay))
}

private val attention = setOf("error", "blocked", "awaiting_interaction")
internal val PlaybackSnapshot.freePause get() = status == "paused" && owner == null && expiresAt == null &&
    track != null && anchor.item != null && anchor.instance != null && phase !in attention && failureCode == null

internal enum class Output { LOCAL, REMOTE, FREE, RECOVER, REFRESH }
internal data class PlaybackTap(val profile: String, val target: RemoteTarget, val track: String, val status: String,
    val owner: String?, val output: Output, val pausedAt: Long?, val activeFailure: String? = null,
    val failureQueue: Long? = null, val failureRepeat: String? = null)

/** The recipient of a tap. Heartbeats can change the revision without changing this target. */
data class RemoteTarget(val session: String, val anchor: PlaybackAnchor)

/** Read-only UI projection; the service owns the coordinator and the audio. */
class OnlinePlaybackProjection {
    internal var profile: String? = null
    internal val edits = QueueInbox()
    internal val queueNotice = MutableStateFlow<QueueNotice?>(null)
    internal fun clearEdits() {
        edits.clear()
        queueNotice.value = null
    }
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
    fun acceptsFailure(source: String?): Boolean = true
    fun preload(track: RemoteTrack)
    fun cancelPreload()
    fun close() { cancelPreload(); clear() }
    fun load(track: RemoteTrack, attempt: Int, position: Long)
    fun play()
    fun pause()
    fun clear()
}
interface TransitionGuard { fun acquire(timeoutMs: Long); fun release() }
