package org.hirmos.android.ui

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import androidx.lifecycle.AndroidViewModel
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hirmos.android.HirmosApplication
import org.hirmos.android.online.QueueChoice
import org.hirmos.android.online.PlaybackTap
import org.hirmos.android.network.SongChoice
import org.hirmos.android.playback.PlaybackService
import org.hirmos.android.playback.toBundle
import org.hirmos.android.downloads.Inventory
import org.hirmos.android.offline.SavedGroup
import org.hirmos.android.downloads.Original

data class PlaybackUiState(
    val connected: Boolean = false, val loaded: Boolean = false, val index: Int = 0,
    val playing: Boolean = false, val wantsPlayback: Boolean = false,
    val positionMs: Long = 0, val durationMs: Long = 0,
    val repeatMode: Int = Player.REPEAT_MODE_OFF, val canNext: Boolean = false, val canSeek: Boolean = false,
    val status: String = "Preparando reproductor…", val error: String? = null,
    val binding: Boolean = false, val ended: Boolean = false,
)

@UnstableApi
class PlaybackViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(PlaybackUiState())
    val state = mutableState.asStateFlow()
    val online = (application as HirmosApplication).onlinePlayback.state
    internal val offline = (application as HirmosApplication).offline
    private var controller: MediaController? = null
    private var connection: ListenableFuture<MediaController>? = null
    private var cleared = false
    private var reconnectWhenBound = false
    private val commandFailure = MutableStateFlow<String?>(null)
    val commandMessage = commandFailure.asStateFlow()
    internal fun dismissError() { commandFailure.value = null }
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) { refresh() }
    }

    init { connect() }

    fun connect() {
        if (cleared || controller != null || connection?.isDone == false) return
        connection?.let(MediaController::releaseFuture)
        mutableState.value = PlaybackUiState(binding = true)
        val context = getApplication<Application>()
        val future = MediaController.Builder(context,
            SessionToken(context, ComponentName(context, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (!cleared && this@PlaybackViewModel.controller === controller) {
                        this@PlaybackViewModel.controller = null
                        mutableState.value = mutableState.value.copy(connected = false, loaded = false,
                            playing = false, wantsPlayback = false, status = "Reproductor desconectado")
                    }
                }
            }).buildAsync()
        connection = future
        future.addListener({
            if (!cleared && connection === future) {
                try {
                    controller = future.get().also { it.addListener(listener) }
                    refresh()
                    if (reconnectWhenBound) {
                        reconnectWhenBound = false
                        command(PlaybackService.CONNECT_ONLINE)
                    }
                } catch (_: Exception) {
                    reconnectWhenBound = false
                    mutableState.value = PlaybackUiState(status = "No pudimos abrir el reproductor.")
                }
            }
        }, context.mainExecutor)
    }

    fun refresh() {
        val player = controller ?: return
        val loaded = player.mediaItemCount > 0
        mutableState.value = PlaybackUiState(
            connected = true, loaded = loaded, index = player.currentMediaItemIndex.coerceAtLeast(0),
            ended = player.playbackState == Player.STATE_ENDED,
            playing = player.isPlaying, wantsPlayback = player.playWhenReady && player.playbackState != Player.STATE_ENDED,
            positionMs = player.currentPosition.coerceAtLeast(0),
            durationMs = player.duration.takeIf { it > 0 } ?: offline.state.value.queue
                .getOrNull(player.currentMediaItemIndex)?.takeIf { it.ref == player.currentMediaItem?.mediaId }
                ?.durationMs?.coerceAtLeast(0) ?: 0,
            repeatMode = player.repeatMode, canNext = player.hasNextMediaItem(),
            canSeek = player.duration > 0 && player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM),
            status = when {
                !loaded -> "Recuperando tu último punto…"
                player.playerError != null -> "No se pudo reproducir esta pista"
                player.playbackState == Player.STATE_BUFFERING -> "Preparando audio…"
                player.isPlaying -> "En reproducción"
                player.playbackState == Player.STATE_ENDED -> "Cola terminada"
                player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "Audio en espera del sistema"
                else -> "En pausa"
            },
            error = player.playerError?.let { "Fallo de audio: ${it.errorCodeName}. Puedes reintentar con Reproducir." },
        )
    }

    fun toggle() {
        val player = controller ?: return
        if (!state.value.loaded) return
        if (state.value.wantsPlayback) player.pause() else start(player)
    }
    fun select(index: Int) {
        val player = controller ?: return
        if (index !in 0 until player.mediaItemCount) return
        if (index == player.currentMediaItemIndex) toggle()
        else { player.seekTo(index, 0); start(player) }
    }
    private fun start(player: MediaController) {
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }
    fun previous() { controller?.seekToPrevious() }
    fun next() { controller?.seekToNextMediaItem() }
    fun seek(position: Long) { controller?.seekTo(position.coerceIn(0, state.value.durationMs)) }
    fun cycleRepeat() {
        controller?.repeatMode = when (state.value.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }
    private fun command(name: String, args: Bundle = Bundle.EMPTY) {
        val target = controller
        if (target == null || !target.isConnected) {
            controller = null
            mutableState.value = PlaybackUiState(status = "Reproductor desconectado")
            // Rebind the control channel only. A late connection must never replay an action.
            reconnectWhenBound = name == PlaybackService.CONNECT_ONLINE
            if (reconnectWhenBound) connect()
            return
        }
        commandFailure.value = null
        fun rejected() {
            if (!cleared && controller === target && online.value.message == null)
                commandFailure.value = "El reproductor no recibió la orden. Inténtalo de nuevo."
        }
        val future = try { target.sendCustomCommand(SessionCommand(name, Bundle.EMPTY), args) }
            catch (_: RuntimeException) { rejected(); return }
        future.addListener({
            if (runCatching { future.get().resultCode }.getOrNull() != SessionResult.RESULT_SUCCESS) rejected()
        }, getApplication<Application>().mainExecutor)
    }
    fun connectOnline() = command(PlaybackService.CONNECT_ONLINE)
    fun recoverOnline() {
        if (online.value.automaticReconnect && state.value.connected)
            command(PlaybackService.CONNECT_ONLINE, Bundle().apply { putBoolean("restoreControl", true) })
    }
    internal fun enterLocal(owner: String) = command(PlaybackService.OPEN_DOWNLOADS, Bundle().apply { putString("owner", owner) })
    internal fun playDownloaded(inventory: Inventory, tracks: List<Original>, index: Int, entry: SavedGroup) {
        val token = offline.offerFromCatalog(inventory, tracks, index, entry)
        if (token == null) {
            commandFailure.value = if (tracks.size > 5000) "Elige hasta 5000 canciones." else "Revisa las canciones guardadas."
            return
        }
        command(PlaybackService.OPEN_DOWNLOADS, Bundle().apply {
            putString("owner", inventory.owner)
            putString("choice", token)
        })
    }
    internal fun playLocal(tracks: List<Original>, index: Int? = null, shuffled: Boolean = false) =
        localCommand(PlaybackService.PLAY_DOWNLOADS, tracks, index, shuffled)
    internal fun shuffleLocal(tracks: List<Original>, enabled: Boolean) =
        localCommand(PlaybackService.SHUFFLE_DOWNLOADS, tracks, null, enabled)
    private fun localCommand(action: String, tracks: List<Original>, index: Int?, shuffled: Boolean) {
        val token = offline.offer(tracks, index, shuffled)
        if (token == null) {
            offline.message(if (tracks.size > 5000) "Elige hasta 5000 canciones." else "Revisa las canciones guardadas.")
            return
        }
        command(action, Bundle().apply { putString("choice", token) })
    }
    internal fun requestOnline() = command(PlaybackService.REQUEST_ONLINE)
    internal fun leaveLogin() = command(PlaybackService.CANCEL_RETURN)
    internal fun finishReturn() = command(PlaybackService.FINISH_RETURN)
    internal fun changeProfile() = command(PlaybackService.CHANGE_PROFILE)
    internal fun resetMode() = command(PlaybackService.RESET_MODE)
    fun onlineSingle(id: String) = command(PlaybackService.SELECT_TRACK, Bundle().apply { putString("trackId", id) })
    fun onlineQueueItem(choice: QueueChoice) = command(PlaybackService.SELECT_QUEUE_ITEM, choice.toBundle())
    fun onlineSongList(choice: SongChoice) = command(PlaybackService.SELECT_LIST, choice.toBundle())
    fun onlineAlbum(id: String, trackId: String? = null, shuffle: Boolean = false) = command(PlaybackService.SELECT_ALBUM,
        Bundle().apply {
            putString("albumId", id)
            trackId?.let { putString("trackId", it) }
            putBoolean("shuffle", shuffle)
        })
    internal fun onlineControl(action: String, position: Long? = null, tap: PlaybackTap?) {
        if (tap == null) return
        command(PlaybackService.ONLINE_CONTROL, tap.toBundle().apply {
            putString("action", action)
            position?.let { putLong("position", it) }
        })
    }
    internal fun claimOnline(tap: PlaybackTap?) {
        if (tap != null) command(PlaybackService.ONLINE_CLAIM, tap.toBundle())
    }
    fun repeatOnline() = command(PlaybackService.ONLINE_REPEAT, Bundle().apply {
        putString("mode", when (online.value.snapshot?.repeat) { "off" -> "all"; "all" -> "one"; else -> "off" })
    })
    fun keepOnlineQueue() = command(PlaybackService.KEEP_QUEUE)
    fun confirmOnlineReplacement() = command(PlaybackService.CONFIRM_REPLACE)
    override fun onCleared() {
        cleared = true
        controller?.removeListener(listener)
        connection?.let(MediaController::releaseFuture)
        controller = null
    }
}
