package org.hirmos.android.online

import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** Same MediaSession for local samples and online audio; no independent Next in ExoPlayer online. */
@UnstableApi
class CoordinatedPlayer(private val engine: Player, private val onlineMode: () -> Boolean,
    private val coordinator: () -> OnlineCoordinator?, private val projection: OnlinePlaybackProjection,
) : ForwardingSimpleBasePlayer(engine) {
    private var playlistKey: String? = null
    private var playlist: List<MediaItemData> = emptyList()
    fun refresh() = invalidateState()
    override fun getState(): State {
        if (!onlineMode()) return super.getState()
        val view = projection.state.value
        val snapshot = view.snapshot
        val commands = Player.Commands.Builder().addAll(Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_AUDIO_ATTRIBUTES,
            Player.COMMAND_GET_VOLUME, Player.COMMAND_GET_DEVICE_VOLUME)
        val base = State.Builder().setAudioAttributes(engine.audioAttributes)
            .setVolume(engine.volume).setDeviceInfo(engine.deviceInfo).setDeviceVolume(engine.deviceVolume)
        if (!view.ownsAudio || snapshot == null || snapshot.index < 0) return base.setAvailableCommands(commands.build()).build()
        commands.addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_PREPARE,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SET_REPEAT_MODE)
        if (snapshot.index < snapshot.queue.lastIndex || snapshot.repeat == "all")
            commands.addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        val key = "${snapshot.session}:${snapshot.queueRevision}:${view.track?.id}"
        if (key != playlistKey) {
            playlistKey = key
            playlist = snapshot.queue.map { entry ->
                val track = view.track?.takeIf { it.id == entry.track }
                val metadata = MediaMetadata.Builder().setTitle(track?.title ?: "Canción de la cola")
                    .setArtist(track?.artist).setAlbumTitle(track?.album).setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()
                MediaItemData.Builder(entry.id).setMediaItem(MediaItem.Builder().setMediaId(entry.track)
                    .setMediaMetadata(metadata).build()).setMediaMetadata(metadata).setIsSeekable(true)
                    .setDurationUs(track?.durationMs?.times(1000) ?: C.TIME_UNSET).build()
            }
        }
        return base.setAvailableCommands(commands.build()).setPlaylist(playlist)
            .setCurrentMediaItemIndex(snapshot.index).setContentPositionMs(PositionSupplier { engine.currentPosition })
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
