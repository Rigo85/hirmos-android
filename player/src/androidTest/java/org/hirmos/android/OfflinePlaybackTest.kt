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
import java.security.MessageDigest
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
        suspend fun play(index: Int = 0) {
            val selection = snapshot.rows(DownloadView.ALBUMS,"").single().tracks
            withContext(Dispatchers.Main) {
                val key = requireNotNull(view.offer(selection, index))
                local.play(checkNotNull(view.take(key)))
                assertNull(view.take(key))
            }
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
            val sample = if (ref == rows[1].id) R.raw.signal_b else R.raw.signal_a
            val bytes = context.resources.openRawResource(sample).use { it.readBytes() }
            target.writeBytes(bytes)
            Received(target.length(), MessageDigest.getInstance("SHA-256").digest(bytes).hexDigest(), "audio/wav")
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
        assertEquals(rows.map { it.id }, marker.ids)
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
