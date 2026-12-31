package org.hirmos.android

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.hirmos.android.downloads.*
import org.hirmos.android.network.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class OriginalShelfTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val account = Account(UUID.randomUUID().toString(), "listener@example.test", "Listener", "user")
    private val track = RemoteTrack("track-a", "One", "Test", 1000, "Album", "album")
    private val second = track.copy(id = "track-b", title = "Two")
    private val album = RemoteAlbum("album", "Album", "Test", 2, null, listOf(track, second))
    private val payload = "original bytes"
    private val response = MockResponse.Builder().addHeader("x-hirmos-account-id", account.id)
        .addHeader("Content-Type", "audio/flac").body(payload).build()
    private fun session(server: MockWebServer) = AccessRecord(
        ServerAddress.parse(server.loopbackUrl, true).origin,
        SessionInfo(account, System.currentTimeMillis() + 60_000), "hirmos_session=test; Path=/; HttpOnly")
    private class Lab(val root: File, val db: OriginalIndex, val server: MockWebServer, val access: AccessRecord) {
        val owner = access.ownerKey()
        val shelf = OriginalShelf(db, root, OriginalTransport(true))
        val snapshot get() = shelf.inventory(owner)
        suspend fun next(): Boolean = shelf.next(access, { true }) { _, _, _ -> }
    }
    private fun test(body: suspend Lab.() -> Unit) = runBlocking {
        val dir = File(context.cacheDir, "original-test-" + UUID.randomUUID())
        val db = Room.inMemoryDatabaseBuilder(context, OriginalIndex::class.java).build()
        try {
            MockWebServer().use { server ->
                server.startLoopback()
                withTimeout(20_000) { Lab(dir, db, server, session(server)).body() }
            }
        } finally { db.close(); dir.deleteRecursively() }
    }

    @Test fun onlyTheCurrentOwnersMatchingSelectionCanGainACredit() = test {
        shelf.keep(owner, SavePlan.album(album))
        val first = snapshot.selections.single().info
        val credited = album.copy(artistId = "artist")
        assertTrue(first.needsCredit)
        assertFalse(shelf.fillCredit("other", first, credited))
        assertFalse(shelf.fillCredit(owner, first, album))
        assertFalse(shelf.fillCredit(owner, first, credited.copy(id = "different")))
        assertFalse(shelf.fillCredit(owner, first, credited.copy(artist = "Another artist")))
        assertFalse(shelf.fillCredit(owner, first, credited.copy(artistId = "bad/id")))
        shelf.keep(owner, SavePlan.album(album))
        val before = snapshot
        assertFalse(shelf.fillCredit(owner, first, credited))
        val current = before.selections.single().info
        assertTrue(shelf.fillCredit(owner, current, credited))
        assertFalse(shelf.fillCredit(owner, current, credited.copy(artistId = "wrong")))
        val after = snapshot
        assertEquals(before.songs, after.songs)
        assertEquals(before.selections.single().songs, after.selections.single().songs)
        assertEquals(current.copy(albumArtistId = "artist"), after.selections.single().info)
        shelf.pause(owner)
        shelf.remove(after.selections.single().info)
        assertFalse(shelf.fillCredit(owner, current, credited))
        assertTrue(snapshot.selections.isEmpty())
        shelf.keep(owner, SavePlan.album(credited))
        assertEquals("artist", snapshot.selections.single().info.albumArtistId)
        assertEquals(0, server.requestCount)
    }

    private fun lines(level: Int, offset: Long = 0): ByteArray {
        val word = if (level < 3) "" else ""","words":[{"text":"OK","startMs":1200,"endMs":1400}]"""
        val time = if (level < 2) "null" else "1200"
        return """{"availability":"available","adjustmentMs":$offset,"lyrics":[
            {"synced":${level > 1},"lines":[{"text":"OK","startMs":$time$word}]}]}""".toByteArray()
    }
    private val illustrated = track.copy(cover = ArtworkRef.parse("/api/music/covers/sample"))
    private fun art() = context.resources.openRawResource(R.raw.hirmos_cover).use { it.readBytes() }
    private suspend fun Lab.keepIllustrated(): Original {
        shelf.keep(owner, SavePlan.track(illustrated))
        server.enqueue(response)
        assertTrue(next())
        return snapshot.songs.getValue(track.id)
    }

    @Test fun coverAndLyricsNeedSameAccountAndValidBodiesAndNeverAffectTheAudio() = test {
        val file = keepIllustrated()
        val http = HirmosHttp(true)
        fun reply(mime: String, payload: ByteArray, asId: String = account.id) = MockResponse.Builder()
            .addHeader("x-hirmos-account-id", asId).addHeader("Content-Type", mime)
            .body(okio.Buffer().write(payload)).build()
        val reader = AssetReader(http::downloadAsset)
        val assets = shelf.assets
        for (bad in listOf(reply("image/jpeg", art(), "other"), reply("image/svg+xml", "<svg/>".toByteArray()),
            reply("image/jpeg", "<html>".toByteArray()), reply("image/jpeg", ByteArray(2_097_153)),
            MockResponse.Builder().code(302).addHeader("Location", server.loopbackUrl + "redirect").build())) {
            server.enqueue(bad)
            assertTrue(runCatching { assets.prepare(access, file, reader) { true } }.isFailure)
            assertNull(assets.cover(file, 128))
        }
        server.enqueue(reply("image/png", art()))
        server.enqueue(reply("application/json", lines(1), "other"))
        assertTrue(runCatching { assets.prepare(access, file, reader) { true } }.isFailure)
        assertNotNull(assets.cover(file, 128))
        assertNull(assets.lyrics(file))
        server.enqueue(reply("application/json", ByteArray(1_048_577)))
        assertTrue(runCatching { assets.prepare(access, file, reader) { true } }.isFailure)
        server.enqueue(reply("application/json", lines(3)))
        assets.prepare(access, file, reader) { true }
        assertEquals("OK", assets.lyrics(file)!!.lines.single().words.single().text)
        assertEquals(10, server.requestCount)
        assertEquals(payload, shelf.localFile(owner, track.id)!!.readText())
        assertEquals(1, snapshot.ready)
        assertNull(assets.cover(file.copy(owner = "e".repeat(64)), 320))
        assertNull(assets.lyrics(file.copy(fileId = UUID.randomUUID().toString())))
    }

    @Test fun lyricPromotionPreservesLatestLocalOffsetAndNeverDowngradesOrRetriesTopQuality() = test {
        val file = keepIllustrated()
        val assets = shelf.assets
        var hits = 0
        suspend fun offer(level: Int, onReading: suspend () -> Unit = {}) {
            assets.prepare(access, file, AssetReader { _, _, part ->
                hits++
                if (part == DownloadAsset.COVER) art() else { onReading(); lines(level, 200) }
            }) { true }
        }
        offer(1)
        assertFalse(assets.lyrics(file)!!.synced)
        offer(2)
        assertEquals(1000, assets.lyrics(file)!!.seekPosition(0)!!)
        offer(1)
        assertTrue(assets.lyrics(file)!!.synced)
        offer(3) { assets.adjust(file, -500) }
        offer(1) { fail("Word-timed document must not be replaced") }
        assertEquals(5, hits)
        assertEquals(1700, assets.lyrics(file)!!.seekPosition(0)!!)
        assertEquals("OK", assets.lyrics(file)!!.lines.first().words.single().text)
        assertTrue(runCatching { assets.adjust(file, 30_001) }.isFailure)
    }

    @Test fun lateOrCancelledAttachmentsCannotRecreateOrReplaceAnOriginal() = test {
        val first = keepIllustrated()
        var valid = true
        val assets = shelf.assets
        assets.prepare(access, first, AssetReader { _, _, _ -> valid = false; art() }) { valid }
        assertEquals(1, root.walk().count { it.isFile })
        assets.prepare(access, first, AssetReader { _, _, part ->
            if (part == DownloadAsset.COVER) art() else {
                shelf.remove(snapshot.selections.single().info)
                assertEquals(0, root.walk().count { it.isFile })
                val second = keepIllustrated()
                assertNotEquals(first.fileId, second.fileId)
                lines(2)
            }
        }) { true }
        assertEquals(1, root.walk().count { it.isFile })
        assertNull(assets.lyrics(snapshot.songs.getValue(first.ref)))
    }

    @Test fun sharedSelectionsRetainBothDetailsAndAReadFailureCannotLoseTheSong() = test {
        val row = keepIllustrated()
        shelf.keep(owner, SavePlan.album(album.copy(tracks = listOf(illustrated, second))))
        val assets = shelf.assets
        assets.prepare(access, row, AssetReader { _, _, part ->
            if (part == DownloadAsset.COVER) art() else lines(2)
        }) { true }
        val active = snapshot
        val albumSelection = active.byKey.getValue("album:album").info
        // A second song is still queued. Reject the removal until the transfer is paused.
        assertTrue(runCatching { shelf.remove(albumSelection) }.exceptionOrNull() is SelectionChanged)
        assertEquals(active.selections, snapshot.selections)
        assertEquals(active.songs, snapshot.songs)
        shelf.pause(owner)
        shelf.remove(albumSelection)
        assertEquals(3, root.walk().count { it.isFile })
        assertNotNull(assets.cover(row, 640))
        assertTrue(assets.lyrics(row)!!.synced)
        root.walk().single { it.name.endsWith(".lyrics.json") }.writeText("bad")
        assertTrue(runCatching { assets.lyrics(row) }.isFailure)
        shelf.recover(owner, verify = true)
        assertEquals(1, snapshot.ready)
        assertEquals(row.digest, snapshot.songs.getValue(row.ref).digest)
        shelf.remove(snapshot.selections.single().info)
        assertEquals(0, root.walk().count { it.isFile })
    }

    @Test fun sharedSongSurvivesRemovingItsAlbumAndHasExactlyTheOriginalBytes() = test {
        shelf.keep(owner, SavePlan.album(album))
        shelf.keep(owner, SavePlan.track(track))
        repeat(2) { server.enqueue(response); assertTrue(next()) }
        assertFalse(next())
        val entry = snapshot.songs.getValue(track.id)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()).hexDigest(), entry.digest)
        assertEquals(2, snapshot.ready)
        shelf.remove(snapshot.byKey.getValue("album:album").info)
        assertEquals(listOf(track.id), snapshot.songs.keys.toList())
        assertEquals(payload, shelf.localFile(owner, track.id)?.readText())
        assertNull(shelf.localFile(owner, second.id))
        assertEquals(1, root.walk().count { it.isFile })
        shelf.remove(snapshot.selections.single().info)
        assertTrue(snapshot.songs.isEmpty())
        assertFalse(root.walk().any { it.isFile })
        repeat(2) {
            val sent = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("Hirmos-Android", sent.headers["User-Agent"])
            assertNull(sent.headers["Range"])
            assertEquals("identity", sent.headers["Accept-Encoding"])
            assertNotNull(sent.headers["Cookie"])
        }
    }

    @Test fun removalPreviewsUseExplicitGroupsAndStaleMembershipsAbortTheWholeBatch() = test {
        shelf.keep(owner, SavePlan.album(album))
        val pending = snapshot.removal(setOf("album:album"))!!
        assertTrue(pending.inProgress)
        assertTrue(runCatching { shelf.remove(pending) }.isFailure)
        repeat(2) { server.enqueue(response); assertTrue(next()) }
        val pair = setOf("album:album", SavePlan.FAVORITES)
        shelf.keep(owner, SavePlan(SavePlan.FAVORITES, "Favorites", "Local", listOf(track)))
        val earlier = snapshot.removal(pair)!!
        assertEquals(2L * payload.length, earlier.bytes)
        assertEquals(0L, snapshot.removal(setOf(SavePlan.FAVORITES))!!.bytes)
        shelf.keep(owner, SavePlan.track(track))
        val now = snapshot
        assertTrue(runCatching { shelf.remove(earlier) }.exceptionOrNull() is SelectionChanged)
        assertEquals(now, snapshot)
        val current = now.removal(pair)!!
        assertEquals(1L * payload.length, current.bytes)
        assertEquals(1, current.shared)
        var checks = 0
        assertTrue(runCatching { shelf.remove(current) { ++checks == 1 } }.isFailure)
        assertEquals(2, checks)
        assertEquals(now, snapshot)
        assertEquals(payload, shelf.localFile(owner, second.id)?.readText())
        val other = ownerKey(access.server, UUID.randomUUID().toString())
        shelf.keep(other, SavePlan.album(album))
        val elsewhere = shelf.inventory(other)
        val after = shelf.remove(current)
        assertEquals(listOf("track:track-a"), after.byKey.keys.toList())
        assertEquals(payload, shelf.localFile(owner, track.id)?.readText())
        assertNull(shelf.localFile(owner, second.id))
        assertEquals(elsewhere, shelf.inventory(other))
        assertTrue(current.complete(after))
    }

    @Test fun replacementWithIdenticalByteCountOrMissingOriginalRequiresNewReview() = test {
        shelf.keep(owner, SavePlan.album(album))
        repeat(2) { server.enqueue(response); assertTrue(next()) }
        val keys = setOf("album:album")
        val first = snapshot.removal(keys)!!
        shelf.keep(owner, SavePlan.album(album))
        val recent = snapshot.removal(keys)!!
        assertNotEquals(first, recent)
        assertEquals(first.bytes, recent.bytes)
        assertTrue(runCatching { shelf.remove(first) }.exceptionOrNull() is SelectionChanged)
        val before = snapshot
        shelf.localFile(owner, second.id)!!.delete()
        assertTrue(runCatching { shelf.remove(recent) }.exceptionOrNull() is SelectionChanged)
        assertEquals(before, snapshot)
        assertEquals(payload, shelf.localFile(owner, track.id)?.readText())
        shelf.recover(owner, true)
        assertEquals(FileState.FAILED, snapshot.songs[second.id]?.state)
        assertTrue(runCatching { shelf.remove(recent) }.exceptionOrNull() is SelectionChanged)
        assertTrue(shelf.remove(snapshot.removal(keys)!!).songs.isEmpty())
    }

    @Test fun failedFileRemovalCanBeReconciledAndDoesNotAdvertiseSuccess() = test {
        shelf.keep(owner, SavePlan.track(track))
        server.enqueue(response)
        assertTrue(next())
        val audio = shelf.localFile(owner, track.id)!!
        val part = File(audio.parentFile, audio.nameWithoutExtension + ".part")
        assertTrue(part.mkdir())
        val obstruction = File(part, "file").also { it.writeText("local") }
        val target = snapshot.removal(setOf("track:track-a"))!!
        assertTrue(runCatching { shelf.remove(target) }.isFailure)
        assertTrue(audio.isFile)
        assertNull(shelf.localFile(owner, track.id))
        assertTrue(obstruction.delete())
        shelf.recover(owner, true)
        assertFalse(audio.exists())
        assertTrue(snapshot.selections.isEmpty())
        assertTrue(snapshot.songs.isEmpty())
    }

    @Test fun guardAgainstOtherAccountsServersAndStaleSelections() = test {
        shelf.keep(owner, SavePlan.album(album))
        val initial = snapshot.selections.single().info
        val foreign = ownerKey(access.server, UUID.randomUUID().toString())
        val elsewhere = ownerKey("https://other.example.test", access.session.account.id)
        server.enqueue(response)
        assertTrue(next())
        for (key in listOf(foreign, elsewhere)) {
            assertTrue(shelf.inventory(key).songs.isEmpty())
            assertNull(shelf.localFile(key, track.id))
        }
        shelf.keep(owner, SavePlan.album(album.copy(songCount = 1, tracks = listOf(second))))
        assertTrue(runCatching { shelf.remove(initial) }.isFailure)
        assertTrue(runCatching { shelf.resume(initial) }.isFailure)
        assertEquals(1, snapshot.ready)
        assertEquals(track.id, snapshot.byKey.getValue("track:track-a").songs.single().ref)
        assertTrue(runCatching { SavePlan.album(album.copy(songCount = 5)) }.isFailure)
        assertTrue(runCatching { SavePlan.track(track.copy(id = "../")) }.isFailure)
    }

    @Test fun badResponsesAndRedirectsNeverPublishOrRetry() = test {
        val bad = listOf(
            MockResponse.Builder().code(302).addHeader("Location", "/other").build(),
            MockResponse.Builder().code(206).body("partial").build(),
            MockResponse.Builder().code(403).build(),
            MockResponse.Builder().addHeader("Content-Type", "audio/mpeg").body(payload).build(),
            MockResponse.Builder().addHeader("x-hirmos-account-id", "wrong").body(payload).build(),
            MockResponse.Builder().addHeader("x-hirmos-account-id", account.id).addHeader("Content-Type","text/html").body(payload).build(),
            MockResponse.Builder().addHeader("x-hirmos-account-id", account.id).addHeader("Content-Range","bytes 0-2/99").body("bad").build(),
            MockResponse.Builder().addHeader("x-hirmos-account-id", account.id).body("").build()
        )
        bad.forEachIndexed { i, item ->
            server.enqueue(item)
            shelf.keep(owner, SavePlan.track(track))
            assertTrue(runCatching { next() }.exceptionOrNull() is TransferFailure)
            assertEquals(i + 1, server.requestCount)
            assertEquals(0, snapshot.ready)
            assertFalse(root.walk().any { it.isFile })
        }
    }

    @Test fun oneRetryForUnavailableHeadersAndNoReplayBeforeRetryAfter() = test {
        shelf.keep(owner, SavePlan.album(album))
        server.enqueue(MockResponse.Builder().code(502).build())
        server.enqueue(MockResponse.Builder().addHeader("x-hirmos-account-id", account.id)
            .addHeader("Content-Type", "application/ogg").chunkedBody(payload, 3).build())
        assertTrue(next())
        assertEquals(payload, shelf.localFile(owner, track.id)?.readText())
        server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "180").build())
        val failure = runCatching { next() }.exceptionOrNull() as TransferFailure
        assertEquals(180000L, failure.retryMs)
        shelf.resume(snapshot.selections.single().info)
        assertFalse(next())
        assertEquals(3, server.requestCount)
    }

    @Test fun cancelledStreamReleasesTheWriterAndKeepsOnlyTheSelection() = test {
        shelf.keep(owner, SavePlan.track(track))
        server.enqueue(MockResponse.Builder().addHeader("x-hirmos-account-id", account.id)
            .body("ab".repeat(40000)).throttleBody(4096, 2, TimeUnit.SECONDS).build())
        coroutineScope {
            val first = CompletableDeferred<Unit>()
            val task = launch { shelf.next(access, { true }) { _, bytes, _ -> if (bytes > 0) first.complete(Unit) } }
            first.await()
            withTimeout(1400) { task.cancelAndJoin() }
        }
        assertFalse(root.walk().any { it.isFile })
        assertEquals(FileState.PAUSED, snapshot.songs.getValue(track.id).state)
        assertFalse(next())
        assertEquals(1, server.requestCount)
    }

    @Test fun commitIsFencedAgainstLateAccountChange() = test {
        shelf.keep(owner, SavePlan.track(track))
        server.enqueue(response)
        var current = true
        val failure = runCatching {
            shelf.next(access, { current }) { _, bytes, _ -> if (bytes > 0) current = false }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(0, snapshot.ready)
        assertFalse(root.walk().any { it.isFile })
    }

    @Test fun restartAfterRenameVerifiesBytesAndCorruptionStaysLocal() = test {
        server.enqueue(response)
        shelf.keep(owner, SavePlan.track(track))
        assertTrue(next())
        val row = snapshot.songs.getValue(track.id)
        val file = requireNotNull(shelf.localFile(owner, track.id))
        db.rows().write(row.copy(state = FileState.PUBLISHING))
        shelf.recover(owner)
        assertEquals(1, snapshot.ready)
        file.writeText("z".repeat(payload.length))
        shelf.recover(owner, verify = true)
        assertEquals(0, snapshot.ready)
        assertEquals(Problem.MISSING, snapshot.songs.getValue(track.id).problem)
        assertNull(shelf.localFile(owner, track.id))
        assertEquals(1, server.requestCount)
    }

    @Test fun serverFailureWithZeroWaitNeverExceedsTwoHttpRequests() = test {
        shelf.keep(owner, SavePlan.track(track))
        repeat(2) { server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After","0").build()) }
        server.enqueue(response)
        val error = runCatching { next() }.exceptionOrNull()
        assertEquals(2, server.requestCount)
        assertEquals(Problem.UNAVAILABLE, (error as? TransferFailure)?.problem)
        assertEquals(0, snapshot.ready)
    }

    @Test fun expiredAccessCannotDownloadAndForbiddenDoesNotLogOut() = test {
        shelf.keep(owner, SavePlan.track(track))
        val old = AccessRecord(access.server, access.session.copy(expiresAt = 0L), access.cookie)
        val expired = runCatching { shelf.next(old, { true }) { _, _, _ -> } }.exceptionOrNull()
        assertEquals(Problem.ACCESS, (expired as? TransferFailure)?.problem)
        assertEquals(0, server.requestCount)
        shelf.resume(snapshot.selections.single().info)
        server.enqueue(MockResponse.Builder().code(403).build())
        assertEquals(Problem.FORBIDDEN, (runCatching { next() }.exceptionOrNull() as? TransferFailure)?.problem)
        assertEquals(1, server.requestCount)
        assertFalse(root.walk().any { it.isFile })
    }

    @Test fun failedWriteLeavesThePreviousCompletedTracksAndCanBeResumed() = test {
        shelf.keep(owner, SavePlan.album(album))
        server.enqueue(response)
        assertTrue(next())
        val failing = OriginalShelf(db, root, OriginalReader { _, _, part, _ ->
            part.writeText("incomplete")
            throw java.io.IOException("storage full")
        })
        val problem = runCatching { failing.next(access, { true }) { _, _, _ -> } }.exceptionOrNull()
        assertEquals(Problem.STORAGE, (problem as? TransferFailure)?.problem)
        assertEquals(1, snapshot.ready)
        assertEquals(1, root.walk().count { it.isFile })
        shelf.resume(snapshot.selections.single().info)
        server.enqueue(response)
        assertTrue(next())
        assertFalse(next())
        assertEquals(2, snapshot.ready)
        assertEquals(2, server.requestCount)
    }

    @Test fun restartBeforeRenameNeverTreatsAPartAsPlayable() = test {
        server.enqueue(response)
        shelf.keep(owner, SavePlan.album(album))
        assertTrue(next())
        val row = snapshot.songs.getValue(track.id)
        val file = requireNotNull(shelf.localFile(owner, track.id))
        assertTrue(file.renameTo(File(file.parentFile, row.fileId + ".part")))
        db.rows().write(row.copy(state = FileState.PUBLISHING))
        shelf.recover(owner)
        assertEquals(0, snapshot.ready)
        assertFalse(root.walk().any { it.isFile })
        assertEquals(FileState.PAUSED, snapshot.songs.getValue(second.id).state)
        assertFalse(next())
    }
}
