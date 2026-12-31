package org.hirmos.android

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.hirmos.android.data.AccessStore
import org.hirmos.android.downloads.*
import org.hirmos.android.network.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class FavoritesTest {
    private val user = Account(UUID.randomUUID().toString(), "listener@example.test", "Listener", "user")
    private val info = SessionInfo(user, System.currentTimeMillis() + 3_600_000)
    private val access = AccessRecord("https://music.example.test", info, "test")
    private val http = HirmosHttp(true)
    private fun song(id: String) = RemoteTrack(id, "Title $id", "Band", 210_000)
    private fun mockAccess(server: MockWebServer) = AccessRecord(
        server.loopbackUrl.trimEnd('/'), info,
        "hirmos_session=" + "x".repeat(43) + "; Path=/; HttpOnly; Max-Age=86400")
    private fun reply(body: String, status: Int = 200) = MockResponse.Builder().code(status)
        .addHeader("Content-Type", "application/json").body(body)
    private suspend fun expect(kind: OnlineFailure.Kind, run: suspend () -> Unit) {
        try { run(); fail("Expected $kind") } catch (e: OnlineFailure) { assertEquals(kind, e.kind) }
    }

    @Test fun writesRequireExactBooleanAndReferenceAndNeverRetryAutomatically() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val source = mockAccess(server)
            server.enqueue(reply("""{"reference":"one","favorite":true}""").build())
            http.setFavorite(source, "one", true)
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("PUT", request.method)
            assertEquals("/api/library/tracks/one/favorite", request.url.encodedPath)
            assertNotNull(request.headers["Cookie"])
            assertEquals("""{"favorite":true}""", request.body!!.utf8())
            for (bad in listOf("""{"reference":"two","favorite":false}""",
                """{"reference":"one","favorite":"false"}""", """{"reference":"one","favorite":true}""")) {
                server.enqueue(reply(bad).build())
                expect(OnlineFailure.Kind.RESPONSE) { http.setFavorite(source, "one", false) }
            }
            server.enqueue(reply("{}", 503).build())
            expect(OnlineFailure.Kind.UNAVAILABLE) { http.setFavorite(source, "one", false) }
            expect(OnlineFailure.Kind.RESPONSE) { http.setFavorite(source, "../two", true) }
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun snapshotRequiresOwnerEchoAndUniqueReferencesAndRejectsOverflow() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val source = mockAccess(server)
            val payload = """{"references":["two","one"]}"""
            server.enqueue(reply(payload).addHeader("x-hirmos-account-id", user.id).build())
            assertEquals(listOf("two", "one"), http.favoriteReferences(source))
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/api/library/favorites/download-selection", request.url.encodedPath)
            assertEquals(user.id, request.headers["x-hirmos-account-id"])
            server.enqueue(reply(payload).addHeader("x-hirmos-account-id", "other").build())
            expect(OnlineFailure.Kind.ACCOUNT_CHANGED) { http.favoriteReferences(source) }
            server.enqueue(reply(payload).build())
            expect(OnlineFailure.Kind.ACCOUNT_CHANGED) { http.favoriteReferences(source) }
            server.enqueue(reply("{}", 413).build())
            expect(OnlineFailure.Kind.FAVORITES_LIMIT) { http.favoriteReferences(source) }
            for (ids in listOf(listOf("one", "one"), listOf("one", "../wrong"), listOf(""))) {
                val response = JSONObject().put("references", JSONArray(ids))
                server.enqueue(reply(response.toString()).addHeader("x-hirmos-account-id", user.id).build())
                expect(OnlineFailure.Kind.RESPONSE) { http.favoriteReferences(source) }
            }
        }
    }

    @Test fun pagesReadFavoriteAndRejectStaleOffsets() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val source = mockAccess(server)
            val row = JSONObject("""{"id":"one","title":"Song","artist":"Band","durationMs":99,"favorite":true}""")
            assertTrue(OnlineJson.track(row).favorite)
            assertFalse(OnlineJson.track(row.put("favorite", false)).favorite)
            val data = JSONObject().put("tracks", JSONArray().put(row)).put("nextCursor", "100")
            server.enqueue(reply(data.toString()).build())
            val page = http.favorites(source, "50")
            assertTrue(page.tracks.single().favorite)
            assertEquals("100", page.nextCursor)
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/api/library/favorites", request.url.encodedPath)
            assertEquals("50", request.url.queryParameter("limit"))
            assertEquals("50", request.url.queryParameter("cursor"))
            server.enqueue(reply(data.toString()).build())
            expect(OnlineFailure.Kind.RESPONSE) { http.favorites(source, "100") }
        }
    }

    private inner class Gateway : OnlineGateway by http {
        var ids = List(53) { "ref-$it" }
        val batches = mutableListOf<List<String>>()
        val offsets = mutableListOf<String?>()
        val writes = mutableListOf<Pair<String, Boolean>>()
        var missing: String? = null
        var failure: OnlineFailure? = null
        var hold: CompletableDeferred<Unit>? = null
        val started = CompletableDeferred<Unit>()
        override suspend fun session(access: AccessRecord) = info
        override suspend fun logout(access: AccessRecord) {}
        override suspend fun favorites(access: AccessRecord, cursor: String?): SongPage {
            offsets += cursor
            val offset = cursor?.toInt() ?: 0
            return SongPage(ids.drop(offset).take(50).map { song(it).copy(favorite = true) },
                (offset + 50).takeIf { it < ids.size }?.toString())
        }
        override suspend fun setFavorite(access: AccessRecord, id: String, favorite: Boolean) {
            writes += id to favorite
            started.complete(Unit)
            hold?.await()
            failure?.let { throw it }
            ids = if (favorite) listOf(id) + ids else ids - id
        }
        override suspend fun favoriteReferences(access: AccessRecord) = ids
        override suspend fun lookup(access: AccessRecord, ids: List<String>): TrackLookup {
            batches.add(ids)
            started.complete(Unit)
            hold?.await()
            return TrackLookup(ids.reversed().filterNot { it == missing }.associateWith { song(it) },
                ids.filter { it == missing }.toSet())
        }
    }

    private fun repository(test: suspend OnlineRepository.(Gateway) -> Unit) = runBlocking {
        withTimeout(10_000) {
            val store = object : AccessStore {
                var value: AccessRecord? = access
                override fun read() = value
                override fun write(record: AccessRecord?) { value = record }
            }
            val gateway = Gateway()
            val repo = OnlineRepository(gateway, store, this)
            repo.initialize()
            repo.state.first { it.phase == AccessPhase.READY && !it.busy }
            repo.navigate(Destination.FAVORITES)
            repo.loadPage()
            repo.state.first { it.favorites != null && !it.busy }
            repo.test(gateway)
        }
    }

    @Test fun removingInFirstPageKeepsTheNextTrackAndHeartChangesFollowTheTrackId() = repository { gateway ->
        val first = state.value.favorites!!.tracks.first()
        setFavorite(first, false, state.value)
        val removed = state.first { !it.busy }
        assertFalse(removed.isFavorite(first))
        assertEquals("49", removed.favorites!!.nextCursor)
        loadPage(more = true)
        val full = state.first { !it.busy }
        assertEquals(listOf(null, "49"), gateway.offsets)
        assertEquals(gateway.ids, full.favorites!!.tracks.map { it.id })
        assertTrue(full.favorites!!.tracks.any { it.id == "ref-50" })
        navigate(Destination.SEARCH)
        setFavorite(first, true, state.value)
        assertTrue(state.first { !it.busy }.isFavorite(first.copy(favorite = false)))
        assertEquals(first.id, state.value.favorites!!.tracks.first().id)
        assertEquals(2, gateway.writes.size)
    }

    @Test fun pendingDoubleTapAndFailedWriteCannotChangeMembershipOrEscapeToANewAccount() = repository { gateway ->
        val original = state.value
        val first = original.favorites!!.tracks.first()
        gateway.hold = CompletableDeferred()
        gateway.failure = OnlineFailure(OnlineFailure.Kind.NETWORK)
        setFavorite(first, false, original)
        gateway.started.await()
        assertFalse(cancelRead())
        setFavorite(first, false, original)
        gateway.hold!!.complete(Unit)
        val failed = state.first { !it.busy }
        assertEquals(original.favorites, failed.favorites)
        assertTrue(failed.isFavorite(first))
        assertEquals(OnlineFailure.Kind.NETWORK, failed.failure)
        assertEquals(gateway.failure!!.userMessage, failed.favoriteError)
        assertNull(failed.message)
        dismissFavoriteError()
        assertNull(state.value.favoriteError)
        assertNull(state.value.failure)
        assertTrue(state.value.isFavorite(first))
        logout()
        val signedOut = state.first { !it.busy }
        assertNull(signedOut.favorites)
        assertTrue(signedOut.favoriteMarks.isEmpty())
        setFavorite(first, false, original)
        assertEquals(1, gateway.writes.size)
    }

    @Test fun refreshRespectsChangesFromAnotherClientWithoutClearingUnseenPages() = repository { gateway ->
        val first = state.value.favorites!!.tracks.first()
        loadPage(more = true)
        val last = state.first { !it.busy }.favorites!!.tracks.last()
        navigate(Destination.HOME)
        gateway.ids = listOf("added-on-web") + gateway.ids.drop(1)
        navigate(Destination.FAVORITES)
        val partial = state.first { !it.busy }
        assertEquals("50", partial.favorites!!.nextCursor)
        assertTrue(partial.isFavorite(last.copy(favorite = false)))
        assertTrue(partial.isFavorite(song("added-on-web")))
        loadPage(more = true)
        val refreshed = state.first { !it.busy }
        assertEquals(gateway.ids, refreshed.favorites!!.tracks.map { it.id })
        assertFalse(refreshed.isFavorite(first))
        assertTrue(refreshed.isFavorite(last))
        assertTrue(gateway.writes.isEmpty())
    }

    @Test fun resolvesFiveThousandInFiftySongBatchesPreservingMembershipOrder() = runBlocking {
        val gateway = Gateway()
        gateway.ids = List(5000) { "ref_$it" }
        val plan = gateway.favoritePlan(access) { true }!!
        assertEquals(SavePlan.FAVORITES, plan.key)
        assertEquals(gateway.ids, plan.songs.map { it.id })
        assertEquals(100, gateway.batches.size)
        assertTrue(gateway.batches.all { it.size == 50 })
        gateway.ids = gateway.ids + "overflow"
        expect(OnlineFailure.Kind.FAVORITES_LIMIT) { gateway.favoritePlan(access) { true } }
        assertEquals(100, gateway.batches.size)
    }

    private fun download(test: suspend (Gateway, DownloadController, MutableStateFlow<AccessRecord?>, OriginalShelf) -> Unit) =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<Application>()
            val root = File(app.cacheDir, "favorites-" + UUID.randomUUID())
            val db = Room.inMemoryDatabaseBuilder(app, OriginalIndex::class.java).build()
            val shelf = OriginalShelf(db, root, OriginalReader { _, _, _, _ -> error("Unexpected download") })
            val auth = MutableStateFlow<AccessRecord?>(access)
            val gateway = Gateway()
            val job = SupervisorJob()
            try {
                withTimeout(12_000) {
                    val control = DownloadController(app, auth, CoroutineScope(job + Dispatchers.Main.immediate),
                        { false }, {}, shelf, selectionReader = gateway)
                    control.state.first { it.enabled }
                    test(gateway, control, auth, shelf)
                }
            } finally { job.cancelAndJoin(); db.close(); root.deleteRecursively() }
        }

    @Test fun missingSongAndEmptyListLeaveTheLastCompletePlanAlone() = download { gateway, control, _, shelf ->
        val owner = access.ownerKey()
        val plan = SavePlan(SavePlan.FAVORITES, "Favoritos", "", listOf(song("kept")))
        shelf.keep(owner, plan)
        shelf.pause(owner)
        val original = shelf.inventory(owner)
        gateway.missing = gateway.ids.last()
        withContext(Dispatchers.Main) { control.saveFavorites(owner) }
        assertTrue(control.state.first { it.enabled }.notice.orEmpty().contains("todos"))
        assertEquals(original, shelf.inventory(owner))
        gateway.ids = emptyList()
        withContext(Dispatchers.Main) { control.saveFavorites(owner) }
        assertTrue(control.state.first { it.enabled }.notice.orEmpty().contains("vacío"))
        assertEquals(original, shelf.inventory(owner))
    }

    @Test fun cancellingAndSwitchingAccountsDuringResolutionLeaveNothingOnDisk() = download { gateway, control, auth, shelf ->
        val owner = access.ownerKey()
        gateway.hold = CompletableDeferred()
        withContext(Dispatchers.Main) { control.saveFavorites(owner); control.saveFavorites(owner) }
        gateway.started.await()
        withContext(Dispatchers.Main) { control.cancelSelection() }
        assertEquals(1, gateway.batches.size)
        assertTrue(control.state.first { it.enabled }.notice.orEmpty().contains("cancelada"))
        withContext(Dispatchers.Main) { control.saveFavorites(owner) }
        val other = AccessRecord(access.server, info.copy(account = user.copy(id = UUID.randomUUID().toString())), access.cookie)
        auth.value = other
        control.state.first { it.owner == other.ownerKey() && it.enabled }
        gateway.hold!!.complete(Unit)
        control.quiesce()
        assertTrue(shelf.inventory(owner).songs.isEmpty())
        assertTrue(shelf.inventory(other.ownerKey()).songs.isEmpty())
    }

    @Test fun updatePreservesIndividualAndSharedSongsAndStaleGuardsRollBackTheWholeTransaction() =
        download { _, _, _, shelf ->
            val owner = access.ownerKey()
            val a = song("a").copy(albumId = "album")
            val b = song("b")
            val plan = SavePlan(SavePlan.FAVORITES, "Favoritos", "", listOf(a, b))
            shelf.keep(owner, SavePlan.album(RemoteAlbum("album", "Album", "Band", 1, null, listOf(a))))
            shelf.keep(owner, SavePlan.track(b))
            shelf.keep(owner, plan)
            val previous = shelf.inventory(owner)
            val request = previous.byKey.getValue(plan.key).info.requestId
            val next = plan.copy(songs = listOf(song("new")))
            var checks = 0
            assertTrue(runCatching { shelf.keep(owner, next) { ++checks == 1 } }.isFailure)
            assertEquals(2, checks)
            assertEquals(previous, shelf.inventory(owner))
            shelf.keep(owner, next) { it == request }
            assertTrue(runCatching { shelf.keep(owner, plan) { it == request } }.isFailure)
            val result = shelf.inventory(owner)
            assertEquals(listOf("new"), result.byKey.getValue(plan.key).songs.map { it.ref })
            assertEquals(previous.byKey.getValue("track:b"), result.byKey.getValue("track:b"))
            assertEquals(previous.songs.getValue("a").fileId, result.byKey.getValue("track:a").songs.single().fileId)
            shelf.pause(owner)
            shelf.remove(result.byKey.getValue("album:album").info)
            assertTrue("a" in shelf.inventory(owner).songs)
        }
}
