package org.hirmos.android

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.hirmos.android.downloads.*
import org.hirmos.android.network.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DownloadControllerTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val session = SessionInfo(Account("owner", "listener@example.test", "Listener", "user"), Long.MAX_VALUE)
    private val access = AccessRecord("https://server.example.test", session, "cookie")
    private val owner = access.ownerKey()
    private val track = RemoteTrack("ref-a", "Song", "Artist", 1000)
    private val plan = SavePlan.track(track)

    private inner class Lab(root: File, db: OriginalIndex) {
        val auth = MutableStateFlow<AccessRecord?>(access)
        val requests = mutableListOf<String>()
        var accepted = true
        var unscheduled = 0
        var reads = 0
        var blocked = false
        val reading = CompletableDeferred<Unit>()
        val job = SupervisorJob()
        private val shelf = OriginalShelf(db, root, OriginalReader { _, _, part, progress ->
            reads++
            val payload = "test body".toByteArray()
            part.writeBytes(payload)
            progress(9, 9)
            reading.complete(Unit)
            if (blocked) awaitCancellation()
            Received(9, MessageDigest.getInstance("SHA-256").digest(payload).hexDigest(), "audio/flac")
        })
        var assets: AssetReader? = null
        var lookup: suspend (AccessRecord, String) -> RemoteAlbum = { _, _ -> error("Unexpected lookup") }
        val control = DownloadController(app, auth, CoroutineScope(job + Dispatchers.Main.immediate),
            { requests.add(it); accepted }, { unscheduled++ }, shelf,
            AssetReader { access, row, part -> assets?.load(access, row, part) },
            albumReader = { record, id -> lookup(record, id) })
        suspend fun idle(id: String = owner) = control.state.first { it.enabled && it.owner == id }
        suspend fun scheduled() = control.state.first { it.scheduled }
        fun start(token: String, signal: CompletableDeferred<Unit>) =
            control.execute(token, {}, { signal.complete(Unit) })
    }

    private fun test(body: suspend Lab.() -> Unit) = runBlocking {
        val root = File(app.cacheDir, "dispatch-test-" + UUID.randomUUID())
        val db = Room.inMemoryDatabaseBuilder(app, OriginalIndex::class.java).build()
        try {
            withTimeout(15000) {
                withContext(Dispatchers.Main) {
                    val lab = Lab(root, db)
                    try { lab.idle(); lab.body() } finally { lab.job.cancelAndJoin() }
                }
            }
        } finally { db.close(); root.deleteRecursively() }
    }

    @Test fun creditRepairIsExplicitRetainsFilesAndCannotFinishUnderAnotherLogin() = test {
        val album = RemoteAlbum("disc", "Album", "Band", 1, 2000, listOf(track.copy(albumId = "disc")))
        val result = album.copy(artistId = "band")
        control.save(owner, SavePlan.album(album))
        scheduled()
        val done = CompletableDeferred<Unit>()
        assertTrue(start(requests.single(), done))
        done.await()
        val before = control.state.first { it.enabled && !it.preparing }.inventory!!
        assertTrue(before.selections.single().info.needsCredit)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        lookup = { _, _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { finish.await() }
            result
        }
        control.updateCredits()
        entered.await()
        val other = AccessRecord("https://other.example.test", session, "another-cookie")
        auth.value = other
        val different = idle(other.ownerKey())
        assertTrue(different.inventory!!.songs.isEmpty())
        finish.complete(Unit)
        auth.value = access
        assertTrue(idle().inventory!!.selections.single().info.needsCredit)
        lookup = { record, id ->
            assertSame(access, record)
            assertEquals("disc", id)
            result
        }
        control.updateCredits()
        val after = idle().inventory!!
        assertEquals(before.songs, after.songs)
        assertEquals("band", after.selections.single().info.albumArtistId)
        assertEquals(1, reads)
        assertEquals(1, requests.size)
    }

    @Test fun newAudioAndAccountChangesAlwaysPreemptOptionalPreparation() = test {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        var started = 0
        var cancelled = 0
        assets = AssetReader { _, _, _ ->
            if (++started == 1) first.complete(Unit) else second.complete(Unit)
            try { awaitCancellation() } finally { cancelled++ }
        }
        control.save(owner, plan)
        scheduled()
        val one = CompletableDeferred<Unit>()
        assertTrue(start(requests.single(), one))
        first.await()
        one.await()
        assertTrue(idle().preparing)
        control.save(owner, SavePlan.track(track.copy(id = "ref-b")))
        scheduled()
        val two = CompletableDeferred<Unit>()
        assertTrue(start(requests.last(), two))
        second.await()
        two.await()
        assertEquals(1, cancelled)
        assertEquals(2, idle().inventory!!.ready)
        auth.value = null
        control.state.first { it.owner == null }
        control.quiesce()
        assertEquals(2, cancelled)
        auth.value = access
        assertEquals(2, idle().inventory!!.ready)
        assertEquals(2, started)
        assertEquals(2, reads)
    }

    @Test fun optionalFailureStopsTheBatchWithoutTouchingOriginalsOrRetryingDuringCooldown() = test {
        var attempts = 0
        assets = AssetReader { _, _, _ -> attempts++; throw OnlineFailure(OnlineFailure.Kind.RATE_LIMIT, 120_000) }
        control.save(owner, SavePlan("album:demo", "Demo", "Test", listOf(track, track.copy(id = "ref-b"))))
        scheduled()
        val done = CompletableDeferred<Unit>()
        assertTrue(start(requests.single(), done))
        done.await()
        val state = control.state.first { it.enabled && it.assetNote != null && !it.preparing }
        assertEquals(2, state.inventory!!.ready)
        assertEquals(2, reads)
        assertEquals(1, attempts)
        control.prepareAll()
        assertTrue(control.state.value.assetNote!!.startsWith("Espera"))
        assertEquals(1, attempts)
        assertEquals(1, requests.size)
    }

    @Test fun rejectedJobIsPausedAndAnOldTokenCannotStartItsReplacement() = test {
        accepted = false
        control.save(owner, plan)
        val failed = idle()
        assertTrue(failed.notice.orEmpty().contains("Continuar"))
        assertEquals(FileState.PAUSED, failed.inventory!!.songs.getValue(track.id).state)
        accepted = true
        control.resume(failed.inventory.selections.single().info)
        scheduled()
        assertEquals(2, requests.size)
        val finished = CompletableDeferred<Unit>()
        assertFalse(start(requests.first(), finished))
        assertTrue(start(requests.last(), finished))
        assertFalse(start(requests.last(), finished))
        finished.await()
        assertEquals(1, idle().inventory!!.ready)
        control.save(owner, plan)
        assertEquals(1, idle().inventory!!.ready)
        assertEquals(1, reads)
        assertEquals(2, requests.size)
    }

    @Test fun pauseBeforeLaunchDoesNotWakeAnotherJobOrRedownloadOnLogin() = test {
        control.save(owner, plan)
        scheduled()
        control.pause("other")
        assertTrue(control.state.value.scheduled)
        control.pause()
        val paused = idle()
        assertEquals(1, unscheduled)
        assertFalse(start(requests.single(), CompletableDeferred()))
        assertEquals(0, reads)
        auth.value = null
        control.state.first { it.owner == null }
        auth.value = AccessRecord(access.server, session, "renewed")
        val after = idle()
        assertEquals(paused.inventory, after.inventory)
        assertEquals(1, requests.size)
        assertEquals(0, reads)
    }

    @Test fun changingAccessStopsAnActiveWriterAndHidesTheOldInventory() = test {
        blocked = true
        control.save(owner, plan)
        scheduled()
        val finished = CompletableDeferred<Unit>()
        assertTrue(start(requests.single(), finished))
        reading.await()
        val other = AccessRecord("https://elsewhere.example.test", session, "new")
        auth.value = other
        finished.await()
        val current = idle(other.ownerKey())
        assertTrue(current.inventory!!.songs.isEmpty())
        assertNull(current.progress)
        control.save(owner, plan)
        assertFalse(control.state.value.busy)
        auth.value = access
        val previous = idle()
        assertEquals(0, previous.inventory!!.ready)
        assertEquals(FileState.PAUSED, previous.inventory.songs.getValue(track.id).state)
        assertEquals(1, requests.size)
        assertEquals(1, reads)
    }
}
