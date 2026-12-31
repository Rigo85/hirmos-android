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
    private var order = LocalOrder(emptyList())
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
        val kept = saved.order.available { id ->
            inventory.songs[id]?.let { it.ready && it.owner == owner } == true
        }
        val usable = kept.ids.map(inventory.songs::getValue)
        val old = saved.current
        val index = usable.indexOfFirst { it.ref == old?.current }
        resolver.activate(owner, shelf)
        engine.pause()
        engine.clearMediaItems()
        engine.setWakeMode(C.WAKE_MODE_LOCAL)
        engine.addListener(this)
        if (usable.isNotEmpty()) replace(usable, kept, index.coerceAtLeast(0), old?.takeIf { index >= 0 })
        val message = if (usable.size != saved.order.ids.size) "Hay canciones de la cola que ya no están guardadas." else null
        view.show(LocalView(LocalPhase.LOCAL, inventory, queue, message, entry, order.shuffled, baseOrder = order.base,
            executionId = clock.execution?.id))
    }

    private fun available(choice: OfflineSession.Choice): Map<String, Original>? {
        val current = view.state.value
        val inventory = current.inventory ?: return null
        if (closed || current.phase != LocalPhase.LOCAL || choice.owner != owner || inventory.owner != owner ||
            (choice.revision != null && choice.revision != current.revision) || choice.ids.size !in 1..5000 ||
            (choice.start != null && choice.start !in choice.ids.indices) || choice.ids.toSet().size != choice.ids.size)
            return null
        if (choice.entry?.matches(inventory, choice.ids) == false || choice.ids.any { ref ->
            val row = inventory.songs[ref]
            row == null || row.owner != owner || !row.ready
        }) {
            view.message("Alguna canción ya no está guardada. Revisa las descargas.")
            return null
        }
        return inventory.songs
    }

    private fun publish(clearEntry: Boolean = false) {
        val current = view.state.value
        view.show(current.copy(queue = queue, shuffled = order.shuffled, baseOrder = order.base,
            revision = current.revision + 1, message = null, executionId = clock.execution?.id,
            entry = current.entry.takeUnless { clearEntry }, savingOrder = false))
    }

    fun play(choice: OfflineSession.Choice) {
        val songs = available(choice) ?: return
        val next = LocalOrder.start(choice.ids, choice.start, choice.shuffled)
        replace(next.ids.map(songs::getValue), next, if (next.shuffled) 0 else choice.start ?: 0, null)
        publish(clearEntry = choice.entry == null)
        engine.play()
    }

    /** Only change future items. Media3 keeps the current source, buffered audio, artwork and transport. */
    fun shuffle(choice: OfflineSession.Choice) {
        val songs = available(choice) ?: return
        val index = engine.currentMediaItemIndex
        if (choice.revision == null || engine.currentMediaItem?.mediaId != order.ids.getOrNull(index)) return
        val next = order.changeShuffle(index, choice.shuffled, choice.ids) ?: return
        if (next == order) return
        if (next.ids != order.ids) {
            val first = index + 1
            val upcoming = next.ids.drop(first).map(songs::getValue)
            val existing = items.associateBy { it.mediaId }
            val tail = upcoming.map { existing[it.ref] ?: resolver.item(it) }
            engine.replaceMediaItems(first, items.size, tail)
            queue = queue.take(first) + upcoming
            items = items.take(first) + tail
        }
        order = next
        checkpoint(newOrder = order)
        publish()
    }

    private fun stillPlaying(cursor: LocalCursor) = !closed && cursor.owner == owner &&
        view.state.value.cursor(engine.currentMediaItemIndex) == cursor &&
        clock.execution?.id == cursor.execution && engine.currentMediaItem?.mediaId == cursor.current

    suspend fun edit(edit: LocalEdit) {
        val cursor = edit.cursor
        val original = order
        val next = original.edited(cursor, edit.change)
        val shown = view.state.value
        val inventory = shown.inventory ?: return
        val stale = "La cola o la canción cambió. Revisa las siguientes."
        if (next == null || !stillPlaying(cursor) || shown.savingOrder) { view.message(stale); return }
        val rows = next.ids.mapNotNull(inventory.songs::get)
        view.show(shown.copy(savingOrder = true, message = null))
        try {
            if (rows.size != next.ids.size || !withContext(Dispatchers.IO) { shelf.availableForQueue(owner, rows) }) {
                view.message("Hay canciones que ya no están guardadas. Revisa las descargas.")
                return
            }
            if (!stillPlaying(cursor)) { view.message(stale); return }
            val first = cursor.index + 1
            val existing = items.associateBy { it.mediaId }
            val tail = rows.drop(first).map { existing[it.ref] ?: resolver.item(it) }
            checkpoint()
            withContext(NonCancellable) {
                if (!ledger.commitOrder(cursor, next)) {
                    view.message(if (!stillPlaying(cursor)) stale else "No se guardó la cola. Revisa el espacio disponible.")
                    return@withContext
                }
                if (!stillPlaying(cursor)) {
                    ledger.restoreOrder(owner, original)
                    if (!closed) view.message(stale)
                    return@withContext
                }
                val position = engine.currentPosition
                try {
                    engine.replaceMediaItems(first, items.size, tail)
                    check(stillPlaying(cursor) && engine.currentPosition >= position - 100)
                } catch (_: Exception) {
                    if (stillPlaying(cursor)) runCatching {
                        engine.replaceMediaItems(first, engine.mediaItemCount, items.drop(first))
                    }
                    ledger.restoreOrder(owner, original)
                    view.message("No se pudo aplicar el cambio. Revisa la cola.")
                    return@withContext
                }
                queue = rows
                items = items.take(first) + tail
                order = next
                failed.retainAll(next.ids.toSet())
                publish(clearEntry = true)
                checkpoint()
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { view.message("No se guardó la cola. Revisa las descargas.") }
        finally {
            val latest = view.state.value
            if (!closed && latest.savingOrder) view.show(latest.copy(savingOrder = false))
        }
    }

    private fun replace(rows: List<Original>, layout: LocalOrder, index: Int, saved: Checkpoint?) {
        val next = rows.map(resolver::item)
        engine.pause()
        checkpoint()
        replacing = true
        art?.cancel()
        selected = -1
        try {
            val keepRepeat = queue.isNotEmpty()
            queue = rows
            order = layout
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
        checkpoint(newOrder = order)
        selectArtwork()
    }

    private fun record(position: Long, playing: Boolean, newOrder: LocalOrder? = null) {
        val pieces = clock.sample(position, playing, SystemClock.elapsedRealtime(), System.currentTimeMillis())
        val active = clock.execution ?: return
        if (pieces.isNotEmpty()) failed.clear()
        ledger.save(Checkpoint(owner, active.ref, position.coerceAtLeast(0), engine.repeatMode, active.id, active.startedAt,
            order.shuffled), pieces, newOrder)
    }

    fun checkpoint(newOrder: LocalOrder? = null) {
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
        if (transition) {
            clock.select(Execution(next))
            val shown = view.state.value
            if (shown.phase == LocalPhase.LOCAL) view.show(shown.copy(executionId = clock.execution?.id))
        } else clock.resetPosition()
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
