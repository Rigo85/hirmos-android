package org.hirmos.android.offline

import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import kotlinx.coroutines.*
import org.hirmos.android.online.SessionArtwork
import org.hirmos.android.downloads.Original
import org.hirmos.android.downloads.OriginalShelf

/** Owns neither a socket nor a session credential. Activity recreation leaves this service object alive. */
@UnstableApi
internal class OfflinePlayer(
    val owner: String,
    private val engine: ExoPlayer,
    private val resolver: OriginalResolver,
    private val shelf: OriginalShelf,
    private val ledger: ListeningStore,
    private val view: OfflineSession,
    private val fallback: (() -> ByteArray)? = null,
) : Player.Listener {
    private val clock = ListenClock()
    private val handler = Handler(engine.applicationLooper)
    private var replacing = false
    private var closed = false
    private var ended = false
    private var queue = emptyList<Original>()
    private var items = emptyList<MediaItem>()
    private val failed = mutableSetOf<String>()
    private val artworkScope = MainScope()
    private var art: Job? = null
    private var selected = -1

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (!closed && !replacing && mediaItem != null) selectArtwork()
    }

    /** Only the playing item carries a compact image through MediaSession, even for very long queues. */
    private fun selectArtwork() {
        val index = engine.currentMediaItemIndex
        val row = queue.getOrNull(index) ?: return
        if (selected == index || engine.currentMediaItem?.mediaId != row.ref) return
        val previous = selected
        selected = index
        art?.cancel()
        if (previous in items.indices) engine.replaceMediaItem(previous, items[previous])
        art = artworkScope.launch {
            val data = withContext(Dispatchers.Default) {
                val bytes = try {
                    shelf.assets.cover(row, 320)?.let { SessionArtwork.encode(it) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
                bytes ?: runCatching { fallback?.invoke() }.getOrNull()
            } ?: return@launch
            if (closed || selected != index || engine.currentMediaItemIndex != index ||
                engine.currentMediaItem?.mediaId != row.ref || queue.getOrNull(index) !== row) return@launch
            val base = items[index]
            val meta = base.mediaMetadata.buildUpon()
                .setArtworkData(data, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
            engine.replaceMediaItem(index, base.buildUpon().setMediaMetadata(meta).build())
        }
    }

    suspend fun open(entry: SavedGroup? = null) {
        shelf.recover(owner)
        val inventory = withContext(Dispatchers.IO) { shelf.inventory(owner) }
        val saved = ledger.restore(owner)
        val usable = saved.ids.distinct().take(5000).mapNotNull { inventory.songs[it]?.takeIf { row -> row.ready } }
        val old = saved.current
        val index = usable.indexOfFirst { it.ref == old?.current }
        resolver.activate(owner, shelf)
        engine.pause()
        engine.clearMediaItems()
        engine.setWakeMode(C.WAKE_MODE_LOCAL)
        engine.addListener(this)
        if (usable.isNotEmpty()) replace(usable, index.coerceAtLeast(0), old?.takeIf { index >= 0 })
        val message = if (usable.size != saved.ids.size) "Hay canciones de la cola que ya no están guardadas." else null
        view.show(LocalView(LocalPhase.LOCAL, inventory, queue, message, entry))
    }

    fun play(choice: OfflineSession.Choice) {
        val inventory = view.state.value.inventory ?: return
        if (closed || choice.owner != owner || inventory.owner != owner ||
            view.state.value.phase != LocalPhase.LOCAL) return
        val available = choice.ids.map { ref ->
            inventory.songs[ref]?.takeIf { it.owner == owner && it.ready && choice.entry?.contains(it) != false } ?: run {
                view.message("Alguna canción ya no está guardada. Revisa las descargas.")
                return
            }
        }
        if (available.size !in 1..5000 || choice.start !in available.indices ||
            choice.ids.toSet().size != available.size) return
        replace(available, choice.start, null)
        view.show(view.state.value.copy(queue = queue, message = null))
        engine.play()
    }

    private fun replace(rows: List<Original>, index: Int, saved: Checkpoint?) {
        val next = rows.map(resolver::item)
        engine.pause()
        checkpoint()
        replacing = true
        art?.cancel()
        selected = -1
        try {
            val keepRepeat = queue.isNotEmpty()
            queue = rows
            items = next
            failed.clear()
            ended = false
            clock.select(if (saved == null) Execution(rows[index].ref)
                else Execution(saved.current, saved.executionId, saved.startedAt))
            engine.repeatMode = saved?.repeatMode?.takeIf { it in 0..2 }
                ?: if (keepRepeat) engine.repeatMode else Player.REPEAT_MODE_OFF
            engine.setMediaItems(items, index, saved?.positionMs?.coerceAtLeast(0) ?: 0)
            engine.prepare()
        } finally { replacing = false }
        checkpoint(newOrder = rows.map { it.ref })
        selectArtwork()
    }

    private fun record(position: Long, playing: Boolean, order: List<String>? = null) {
        val pieces = clock.sample(position, playing, SystemClock.elapsedRealtime(), System.currentTimeMillis())
        val active = clock.execution ?: return
        if (pieces.isNotEmpty()) failed.clear()
        ledger.save(Checkpoint(owner, active.ref, position.coerceAtLeast(0), engine.repeatMode, active.id, active.startedAt),
            pieces, order)
    }

    fun checkpoint(newOrder: List<String>? = null) {
        if (closed || replacing || queue.isEmpty() || engine.currentMediaItem?.mediaId != clock.execution?.ref) return
        record(engine.currentPosition, engine.isPlaying, newOrder)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) = checkpoint()
    override fun onPlaybackStateChanged(playbackState: Int) {
        if (!replacing && playbackState == Player.STATE_ENDED) ended = true
    }
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (closed || replacing || queue.isEmpty()) return
        val next = newPosition.mediaItem?.mediaId ?: return
        if (oldPosition.mediaItem?.mediaId == clock.execution?.ref) record(oldPosition.positionMs, false)
        val transition = next != clock.execution?.ref || reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION ||
            ended && reason == Player.DISCONTINUITY_REASON_SEEK
        if (transition) clock.select(Execution(next)) else clock.resetPosition()
        ended = false
        record(newPosition.positionMs, engine.isPlaying)
    }

    override fun onPlayerError(error: PlaybackException) {
        val id = clock.execution?.id ?: return
        val item = queue.getOrNull(engine.currentMediaItemIndex) ?: return
        val missing = generateSequence(error.cause) { it.cause }.any { it is OriginalResolver.Missing }
        val broken = missing || error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
            error.errorCode in 3000..3999 || error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
        val message = when {
            missing -> "Falta el archivo de «" + item.title + "» o está incompleto."
            broken -> "No se puede reproducir la copia de «" + item.title + "»."
            else -> "Se interrumpió la lectura del dispositivo. Comprueba el almacenamiento."
        }
        // Media3 reports a failure before it has finished resetting the engine.
        handler.post {
            if (closed || clock.execution?.id != id || engine.playerError !== error) return@post
            failed.add(item.ref)
            val next = engine.currentMediaItemIndex + 1
            val target = if (next >= queue.size && engine.repeatMode == Player.REPEAT_MODE_ALL) 0 else next
            val skip = broken && engine.playWhenReady && failed.size < 3 && target in queue.indices &&
                queue[target].ref !in failed
            view.message(message + if (skip) " Pasamos a la siguiente." else "")
            if (skip) {
                engine.seekTo(target, 0)
                engine.prepare()
            } else engine.pause()
        }
    }

    fun resumable(): MediaSession.MediaItemsWithStartPosition {
        check(!closed && items.isNotEmpty())
        return MediaSession.MediaItemsWithStartPosition(items, engine.currentMediaItemIndex, engine.currentPosition)
    }

    fun close() {
        if (closed) return
        checkpoint()
        closed = true
        artworkScope.cancel()
        engine.removeListener(this)
        handler.removeCallbacksAndMessages(null)
        engine.pause()
        engine.clearMediaItems()
        resolver.deactivate()
    }
}
