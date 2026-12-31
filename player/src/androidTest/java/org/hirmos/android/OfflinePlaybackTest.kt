package org.hirmos.android

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.hirmos.android.downloads.*
import org.hirmos.android.network.*
import org.hirmos.android.offline.*
import org.hirmos.android.online.AuthenticatedMediaSource
import org.hirmos.android.ui.DownloadView
import org.hirmos.android.ui.rows
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Device-local only. Each test has its own private files and in-memory stores. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class OfflinePlaybackTest {
    private val context = DeviceTest.context
    private val account = Account(UUID.randomUUID().toString(), "listener@example.test", "Listener", "user")
    private val expired = AccessRecord("https://music.example.test", SessionInfo(account, 1), null)
    private val owner = expired.ownerKey()
    private val rows = (1..4).map { n -> RemoteTrack("example-$n","Entry $n","Test",18000,"Set","album") }
    private val album = RemoteAlbum("album","Set","Test",4,null,rows)
    private class Scene(val shelf: OriginalShelf, val ledger: ListeningStore, val player: ExoPlayer,
        val resolver: OriginalResolver, val local: OfflinePlayer, val view: OfflineSession) {
        val snapshot get() = checkNotNull(view.state.value.inventory)
        suspend fun play(index: Int = 0, shuffled: Boolean = false) {
            val selection = snapshot.rows(DownloadView.ALBUMS,"").single().tracks
            withContext(Dispatchers.Main) {
                val key = requireNotNull(view.offer(selection, index, shuffled))
                local.play(checkNotNull(view.take(key)))
                assertNull(view.take(key))
            }
        }
        suspend fun shuffle(enabled: Boolean, selection: List<Original> = view.state.value.queue) {
            withContext(Dispatchers.Main) {
                val token = requireNotNull(view.offer(selection, null, enabled))
                local.shuffle(requireNotNull(view.take(token)))
            }
        }
        suspend fun pauseAndCheckpoint(): SavedQueue {
            main { pause() }
            // pause() updates playWhenReady immediately. The audio thread may still acknowledge
            // a final few milliseconds. Compare against the stopped engine before changing order.
            var previous = -1L
            await {
                val position = currentPosition
                val stopped = !playWhenReady && !isPlaying && playbackState == Player.STATE_READY && position == previous
                previous = position
                stopped
            }
            main { local.checkpoint() }
            return ledger.restore(local.owner).also { assertEquals(previous, it.current!!.positionMs) }
        }
        suspend fun main(action: ExoPlayer.() -> Unit) = withContext(Dispatchers.Main) { player.action() }
        suspend fun await(condition: ExoPlayer.() -> Boolean) {
            withTimeout(12000) { while (!withContext(Dispatchers.Main) { player.condition() }) delay(60) }
        }
    }
    private fun lab(work: suspend Scene.() -> Unit) = runBlocking {
        val root = File(context.cacheDir,"offline-test-" + UUID.randomUUID())
        val index = Room.inMemoryDatabaseBuilder(context,OriginalIndex::class.java).build()
        val ledger = ListeningStore(Room.inMemoryDatabaseBuilder(context,OfflineLedger::class.java).build())
        val shelf = OriginalShelf(index, root, OriginalReader { _, ref, target, _ ->
            TestAlbum.copyWave(ref == rows[1].id, target)
        })
        val source = AuthenticatedMediaSource(context, false)
        val player = withContext(Dispatchers.Main) {
            ExoPlayer.Builder(context).setMediaSourceFactory(source.factory).build().apply { volume = 0f }
        }
        val view = OfflineSession()
        val local = OfflinePlayer(owner, player, source.originals, shelf, ledger, view)
        try {
            shelf.keep(owner, SavePlan.track(rows.last()))
            shelf.keep(owner, SavePlan.album(album))
            while (shelf.next(expired, { true }) { _,_,_ -> }) { /* drain the isolated fixture */ }
            withContext(Dispatchers.Main) { local.open() }
            assertEquals(rows.map { it.id }, view.state.value.inventory!!.rows(DownloadView.ALBUMS, "")
                .single().tracks.map { it.ref })
            Scene(shelf, ledger, player, source.originals, local, view).work()
        } finally {
            withContext(Dispatchers.Main) { local.close(); player.release(); source.close() }
            ledger.refresh(owner)
            ledger.closeForTest()
            ledger.db.close()
            index.close()
            root.deleteRecursively()
        }
    }

    @Test fun fileOnlyResolverChecksOwnerPathsExpiredAccessAndSizeAtOpen() = lab {
        val row = snapshot.songs.getValue(rows.first().id)
        val uri = resolver.item(row).localConfiguration!!.uri
        val input = DataSpec(uri)
        assertEquals("file", resolver.resolveDataSpec(input).uri.scheme)
        assertTrue(runCatching { resolver.item(row.copy(owner = "someone-else")) }.isFailure)
        assertTrue(runCatching { resolver.resolveDataSpec(DataSpec(android.net.Uri.parse("https://example.test/audio"))) }.isFailure)
        assertTrue(runCatching { resolver.resolveDataSpec(input.withUri(android.net.Uri.fromFile(File("/unrelated")))) }.isFailure)
        requireNotNull(shelf.localFile(owner,row.ref)).writeBytes(byteArrayOf(1))
        assertTrue(runCatching { resolver.resolveDataSpec(input) }.exceptionOrNull() is OriginalResolver.Missing)
        assertFalse(shelf.inventory(owner).songs.getValue(row.ref).ready)
        resolver.activate(owner,shelf)
        assertTrue(runCatching { resolver.resolveDataSpec(input) }.exceptionOrNull() is OriginalResolver.Unavailable)
    }

    @Test fun onlyCurrentItemCarriesAnImageAndTimeDoesNotRestartWhileItArrives() = lab {
        val image = context.resources.openRawResource(R.raw.hirmos_cover).use { it.readBytes() }
        val first = snapshot.songs.getValue(rows.first().id)
        assertTrue(shelf.saveAsset(first, DownloadAsset.COVER, image) { true })
        play()
        await { isPlaying && currentPosition > 300 && mediaMetadata.artworkData != null }
        val id = ledger.restore(owner).current!!.executionId
        main {
            assertNull(mediaMetadata.artworkUri)
            assertEquals(rows.first().id, currentMediaItem?.mediaId)
            assertTrue(mediaMetadata.artworkData!!.size in 1..131072)
            seekToNextMediaItem()
        }
        await { isPlaying && currentMediaItemIndex == 1 && currentPosition > 300 }
        main {
            assertNull(getMediaItemAt(0).mediaMetadata.artworkData)
            assertNull(mediaMetadata.artworkData)
            pause()
        }
        val saved = ledger.restore(owner)
        assertNotEquals(id, saved.current!!.executionId)
        assertEquals(2, ledger.db.rows().batch(owner, Long.MAX_VALUE).map { it.executionId }.toSet().size)
    }

    @Test fun realSeekPauseAndRepeatCreateOnlyActualTimeAndDistinctExecutions() = lab {
        play()
        await { isPlaying && currentPosition > 500 }
        main { pause() }
        val marker = ledger.restore(owner)
        assertEquals(rows.map { it.id }, marker.order.ids)
        val initial = requireNotNull(marker.current)
        assertTrue(initial.positionMs in 350..5000)
        main { seekTo(16000); repeatMode = Player.REPEAT_MODE_ONE }
        await { currentPosition >= 15900 && !isPlaying }
        assertEquals(initial.executionId, ledger.restore(owner).current!!.executionId)
        main { this.play() }
        await { isPlaying && currentMediaItemIndex == 0 && currentPosition in 350..6000 }
        main { pause() }
        val next = ledger.restore(owner).current!!
        assertNotEquals(initial.executionId, next.executionId)
        assertEquals(Player.REPEAT_MODE_ONE, next.repeatMode)
        val reports = ledger.db.rows().batch(owner, Long.MAX_VALUE)
        assertEquals(setOf(initial.executionId, next.executionId), reports.map { it.executionId }.toSet())
        assertTrue(reports.sumOf { it.heardMs } in 1900..8500)
    }

    @Test fun upcomingEditsPreserveMedia3CursorExecutionHistoryAndOriginals() = lab {
        play(1)
        await { isPlaying && currentPosition > 200 }
        val start = pauseAndCheckpoint()
        val references = rows.map { it.id }
        suspend fun edit(change: LocalChange): SavedQueue {
            withContext(Dispatchers.Main) {
                val cursor = requireNotNull(view.state.value.cursor(player.currentMediaItemIndex))
                val key = requireNotNull(view.offerEdit(LocalEdit(cursor, change)))
                local.edit(requireNotNull(view.takeEdit(key)))
                assertNull(view.takeEdit(key))
                assertFalse(view.state.value.savingOrder)
                assertNull(view.state.value.message)
            }
            val result = ledger.restore(owner)
            assertEquals(start.current, result.current)
            assertEquals(view.state.value.queue.map { it.ref }, result.order.ids)
            main {
                assertEquals(1, currentMediaItemIndex)
                assertEquals(start.current!!.positionMs, currentPosition)
                assertEquals(result.order.ids, List(mediaItemCount) { getMediaItemAt(it).mediaId })
                assertFalse(playWhenReady)
            }
            return result
        }
        val moved = edit(LocalChange.Move(setOf(references[3]), references[2]))
        assertEquals(listOf(references[0], references[1], references[3], references[2]), moved.order.ids)
        assertEquals(3, edit(LocalChange.Remove(setOf(references[3]))).order.ids.size)
        assertEquals(references.take(2), edit(LocalChange.Clear).order.ids)
        assertEquals(references, edit(LocalChange.Add(references.drop(2))).order.ids)
        assertEquals(4, withContext(Dispatchers.IO) { shelf.inventory(owner).ready })
    }

    @Test fun staleOrderEditAfterNextCannotRemoveTheNewCurrentItem() = lab {
        play()
        await { isPlaying }
        pauseAndCheckpoint()
        withContext(Dispatchers.Main) {
            val captured = LocalEdit(view.state.value.cursor(0)!!, LocalChange.Clear)
            val token = requireNotNull(view.offerEdit(captured))
            player.seekTo(1, 0L)
            assertNull(view.takeEdit(token))
            local.edit(captured)
            assertEquals(4, player.mediaItemCount)
            assertEquals(rows[1].id, player.currentMediaItem!!.mediaId)
        }
        assertEquals(4, ledger.restore(owner).order.ids.size)
    }

    @Test fun failedSqlEditLeavesRecoverableOrderAndDoesNotRetryItOnCheckpoint() = lab {
        play()
        await { isPlaying }
        val before = pauseAndCheckpoint()
        ledger.db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_order BEFORE INSERT ON queue_entries BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        withContext(Dispatchers.Main) {
            local.edit(LocalEdit(view.state.value.cursor(0)!!, LocalChange.Clear))
            assertEquals(4, player.mediaItemCount)
            assertNotNull(view.state.value.message)
        }
        ledger.db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_order")
        main { local.checkpoint() }
        assertEquals(before, ledger.restore(owner))
    }

    @Test fun shuffleKeepsExecutionPositionAndHistoryThroughManualAndNaturalAdvance() = lab {
        play()
        await { isPlaying && currentPosition > 500 }
        val initial = ledger.restore(owner).current!!
        shuffle(true)
        val mixed = ledger.restore(owner)
        assertTrue(view.state.value.shuffled)
        assertTrue(mixed.order.shuffled)
        assertEquals(rows.map { it.id }, mixed.order.base)
        assertEquals(mixed.order.ids, view.state.value.queue.map { it.ref })
        assertEquals(initial.executionId, mixed.current!!.executionId)
        assertTrue(mixed.current.positionMs >= 500)
        main {
            assertTrue(isPlaying)
            assertEquals(mixed.order.ids, List(mediaItemCount) { getMediaItemAt(it).mediaId })
            assertEquals(rows.first().id, currentMediaItem?.mediaId)
            seekToNextMediaItem()
        }
        await { currentMediaItem?.mediaId == mixed.order.ids[1] && isPlaying && currentPosition > 300 }
        main { seekTo(16_700) }
        await { currentMediaItem?.mediaId == mixed.order.ids[2] && isPlaying && currentPosition > 250 }
        val paused = pauseAndCheckpoint()
        shuffle(false)
        val normal = ledger.restore(owner)
        assertFalse(view.state.value.shuffled)
        assertFalse(normal.order.shuffled)
        assertEquals(paused.current!!.copy(shuffled = false), normal.current)
        assertEquals(mixed.order.ids.take(3), normal.order.ids.take(3))
        main {
            assertFalse(playWhenReady)
            assertEquals(normal.order.ids[2], currentMediaItem?.mediaId)
            assertEquals(paused.current.positionMs, currentPosition)
        }
        assertEquals(3, ledger.db.rows().batch(owner, Long.MAX_VALUE).map { it.executionId }.distinct().size)
    }

    @Test fun shuffleFromLastSongAddsOnlyTheOtherTracksWithoutRestartingOrAutoPlaying() = lab {
        val tracks = snapshot.rows(DownloadView.ALBUMS, "").single().tracks
        main {
            val token = requireNotNull(view.offer(listOf(tracks[2]), 0))
            local.play(requireNotNull(view.take(token)))
        }
        await { isPlaying && currentPosition > 400 }
        main { repeatMode = Player.REPEAT_MODE_ALL }
        val before = pauseAndCheckpoint().current!!
        shuffle(true, tracks)
        val mixed = ledger.restore(owner)
        assertEquals(before.copy(shuffled = true), mixed.current)
        assertEquals(tracks[2].ref, mixed.order.ids.first())
        assertEquals(4, mixed.order.ids.distinct().size)
        shuffle(false)
        val normal = ledger.restore(owner)
        assertEquals(before, normal.current)
        assertEquals(listOf(2, 0, 1, 3).map { tracks[it].ref }, normal.order.ids)
        main {
            assertFalse(playWhenReady)
            assertEquals(Player.REPEAT_MODE_ALL, repeatMode)
            assertEquals(before.positionMs, currentPosition)
            assertEquals(normal.order.ids, List(mediaItemCount) { getMediaItemAt(it).mediaId })
        }
    }

    @Test fun shuffleRestoreKeepsExactlyTheSameUpcomingItemsAndPosition() = lab {
        play(1)
        await { isPlaying && currentPosition > 400 }
        val before = pauseAndCheckpoint()
        shuffle(true)
        val saved = ledger.restore(owner)
        assertEquals(before.current!!.copy(shuffled = true), saved.current)
        assertTrue(saved.order.shuffled)
        main { local.close() }
        val recovered = OfflinePlayer(owner, player, resolver, shelf, ledger, view)
        try {
            withContext(Dispatchers.Main) { recovered.open() }
            await { playbackState == Player.STATE_READY && !playWhenReady }
            assertEquals(saved, ledger.restore(owner))
            assertTrue(view.state.value.shuffled)
            assertEquals(saved.order.ids, view.state.value.queue.map { it.ref })
            main {
                assertEquals(saved.current!!.positionMs, currentPosition)
                assertEquals(saved.order.ids, List(mediaItemCount) { getMediaItemAt(it).mediaId })
                val token = requireNotNull(view.offer(view.state.value.queue, null, false))
                recovered.shuffle(requireNotNull(view.take(token)))
            }
            assertEquals(rows.map { it.id }, ledger.restore(owner).order.ids)
        } finally { main { recovered.close() } }
    }

    @Test fun missingSelectionSkipsToTheActualShuffledSuccessor() = lab {
        val missing = rows[2].id
        assertTrue(shelf.localFile(owner, missing)!!.delete())
        play(2, shuffled = true)
        val mixed = view.state.value
        assertTrue(mixed.shuffled)
        assertEquals(missing, mixed.queue.first().ref)
        val successor = mixed.queue[1].ref
        await { isPlaying && currentPosition > 300 && currentMediaItemIndex == 1 }
        main { pause(); assertEquals(successor, currentMediaItem?.mediaId) }
        shuffle(false)
        val saved = ledger.restore(owner)
        assertEquals(successor, saved.current!!.current)
        val history = listOf(missing, successor)
        assertEquals(history + (rows.map { it.id } - history.toSet()), saved.order.ids)
        assertEquals(listOf(successor), ledger.db.rows().batch(owner, Long.MAX_VALUE).map { it.reference }.distinct())
    }

    @Test fun skipMissingCopyEvenOnRepeatOneAndStopAfterThreeBrokenTracks() = lab {
        for (track in rows.take(3)) assertTrue(shelf.localFile(owner,track.id)!!.delete())
        play()
        await { playerError != null && !playWhenReady && currentMediaItemIndex == 2 }
        assertTrue(view.state.value.message.orEmpty().contains("Entry 3"))
        assertEquals(0, ledger.db.rows().pending(owner))
        play(3)
        await { isPlaying && currentMediaItemIndex == 3 && currentPosition > 200 }
    }

    @Test fun losingACopyNeverMakesANetworkRequestOrLoopsOnRepeat() = lab {
        assertTrue(shelf.localFile(owner,rows[0].id)!!.delete())
        play()
        main { repeatMode = Player.REPEAT_MODE_ONE }
        await { isPlaying && currentMediaItemIndex == 1 && currentPosition > 300 }
        main { pause() }
        val saved = ledger.restore(owner)
        assertEquals(rows[1].id, saved.current?.current)
        assertEquals(listOf(rows[1].id), ledger.db.rows().batch(owner, Long.MAX_VALUE).map { it.reference }.distinct())
        assertTrue(view.state.value.message.orEmpty().contains("Entry 1"))
    }
}
