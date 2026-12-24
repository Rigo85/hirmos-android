package org.hirmos.android.online

import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.hirmos.android.network.ArtworkPool
import org.hirmos.android.network.RemoteTrack

/** Same MediaSession for local samples and online audio; no independent Next in ExoPlayer online. */
@UnstableApi
internal class CoordinatedPlayer(private val engine: Player, private val onlineMode: () -> Boolean,
    private val coordinator: () -> OnlineCoordinator?, private val projection: OnlinePlaybackProjection,
    private val pool: () -> ArtworkPool?, private val artwork: SessionArtwork,
) : ForwardingSimpleBasePlayer(engine) {
    private data class QueueKey(val session: String, val revision: Long)
    private var playlistKey: QueueKey? = null
    private var playlist: List<MediaItemData> = emptyList()
    private var shownIndex = -1
    private var shownTrack: RemoteTrack? = null
    private var shownPicture: ByteArray? = null

    private fun OnlinePlaybackState.localTrack(): RemoteTrack? {
        if (!ownsAudio || snapshot == null || snapshot.status == "stopped") return null
        return track?.takeIf { it.id == snapshot.track }
    }

    fun refresh() {
        val track = if (onlineMode()) projection.state.value.localTrack() else null
        val source = pool()
        if (track != null && source != null) artwork.select(source, track.cover) { invalidateState() }
        else artwork.clear()
        if (track == null) {
            playlistKey = null
            playlist = emptyList()
            shownTrack = null
            shownPicture = null
            shownIndex = -1
        }
        invalidateState()
    }

    private fun row(entry: QueueEntry, track: RemoteTrack? = null, picture: ByteArray? = null): MediaItemData {
        val metadata = MediaMetadata.Builder().setTitle(track?.title ?: "Canción de la cola")
            .setArtist(track?.artist).setAlbumTitle(track?.album).setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .apply { if (picture != null) setArtworkData(picture, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
            .build()
        return MediaItemData.Builder(entry.id).setMediaItem(MediaItem.Builder().setMediaId(entry.track)
            .setMediaMetadata(metadata).build()).setMediaMetadata(metadata).setIsSeekable(true)
            .setDurationUs(track?.durationMs?.times(1000) ?: C.TIME_UNSET).build()
    }

    override fun getState(): State {
        if (!onlineMode()) return super.getState()
        val view = projection.state.value
        val snapshot = view.snapshot
        val commands = Player.Commands.Builder().addAll(Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_AUDIO_ATTRIBUTES,
            Player.COMMAND_GET_VOLUME, Player.COMMAND_GET_DEVICE_VOLUME)
        val base = State.Builder().setAudioAttributes(engine.audioAttributes)
            .setVolume(engine.volume).setDeviceInfo(engine.deviceInfo).setDeviceVolume(engine.deviceVolume)
        val index = snapshot?.index ?: -1
        if (!view.ownsAudio || snapshot == null || index < 0) return base.setAvailableCommands(commands.build()).build()
        commands.addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_PREPARE,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SET_REPEAT_MODE)
        if (index < snapshot.queue.lastIndex || snapshot.repeat == "all")
            commands.addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        val key = QueueKey(snapshot.session, snapshot.queueRevision)
        val track = view.localTrack()?.takeIf { it.id == snapshot.queue[index].track }
        val picture = track?.let { current -> pool()?.let { artwork.bytesFor(it, current.cover) } }
        if (key != playlistKey) {
            playlistKey = key
            playlist = snapshot.queue.mapIndexed { i, entry ->
                if (i == index) row(entry, track, picture) else row(entry)
            }
        } else if (index != shownIndex || track != shownTrack || picture !== shownPicture) {
            // Keep exactly one picture even if the same song occurs many times in the queue.
            playlist = playlist.toMutableList().apply {
                if (index != shownIndex && shownIndex in indices) this[shownIndex] = row(snapshot.queue[shownIndex])
                this[index] = row(snapshot.queue[index], track, picture)
            }
        }
        shownIndex = index
        shownTrack = track
        shownPicture = picture
        return base.setAvailableCommands(commands.build()).setPlaylist(playlist)
            .setSeekBackIncrementMs(10_000L).setSeekForwardIncrementMs(10_000L)
            .setCurrentMediaItemIndex(index).setContentPositionMs(PositionSupplier { engine.currentPosition })
            .setContentBufferedPositionMs(PositionSupplier { engine.bufferedPosition })
            .setTotalBufferedDurationMs(PositionSupplier { engine.totalBufferedDuration })
            .setPlaybackState(engine.playbackState).setPlayWhenReady(engine.playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(engine.playbackSuppressionReason).setPlayerError(engine.playerError)
            .setRepeatMode(when (snapshot.repeat) { "one" -> Player.REPEAT_MODE_ONE; "all" -> Player.REPEAT_MODE_ALL; else -> Player.REPEAT_MODE_OFF })
            .build()
    }
    // No optimistic seek/play state before a server acknowledgement or broadcast.
    override fun getPlaceholderState(suggestedPlaceholderState: State): State = if (onlineMode()) getState() else super.getPlaceholderState(suggestedPlaceholderState)
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> =
        if (!onlineMode()) super.handleSetPlayWhenReady(playWhenReady) else done { coordinator()?.control(if (playWhenReady) "play" else "pause") }
    override fun handlePrepare(): ListenableFuture<*> = if (!onlineMode()) super.handlePrepare() else Futures.immediateVoidFuture()
    override fun handleStop(): ListenableFuture<*> = if (!onlineMode()) super.handleStop() else done { coordinator()?.control("pause") }
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> = if (!onlineMode()) super.handleSetRepeatMode(repeatMode)
        else done { coordinator()?.repeat(when (repeatMode) { Player.REPEAT_MODE_ONE -> "one"; Player.REPEAT_MODE_ALL -> "all"; else -> "off" }) }
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (!onlineMode()) return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
        return done {
            when (seekCommand) {
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> coordinator()?.control("next")
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> coordinator()?.control("previous", engine.currentPosition)
                else -> coordinator()?.control("seek", positionMs.takeIf { it != C.TIME_UNSET } ?: 0)
            }
        }
    }
    private fun done(action: () -> Unit): ListenableFuture<*> { action(); return Futures.immediateVoidFuture() }
}
