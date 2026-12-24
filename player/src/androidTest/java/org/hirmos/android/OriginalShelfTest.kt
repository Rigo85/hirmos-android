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
        ServerAddress.parse(server.url("/").toString().replace("localhost", "127.0.0.1"), true).origin,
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
                server.start()
                withTimeout(20_000) { Lab(dir, db, server, session(server)).body() }
            }
        } finally { db.close(); dir.deleteRecursively() }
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
            assertNull(sent.headers["Range"])
            assertEquals("identity", sent.headers["Accept-Encoding"])
            assertNotNull(sent.headers["Cookie"])
        }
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
