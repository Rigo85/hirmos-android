package org.hirmos.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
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
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PlaylistsTest {
    private val http = HirmosHttp(true)
    private val account = Account(newId(), "playlist@example.test", "Listener", "user")
    private val info = SessionInfo(account, System.currentTimeMillis() + 3_600_000)
    private val access = AccessRecord("https://music.example.test", info, "test")
    private val list = PlaylistSummary(newId(), "Road", "Description", 7, 3, 200_000, emptyList())
    private val songs = List(3) { index ->
        PlaylistEntry(newId(), index, RemoteTrack("ref-$index", "Same title", "Artist", 100_000,
            album = "Album $index"), Availability.AVAILABLE)
    }
    private fun newId() = UUID.randomUUID().toString()
    private fun session(mock: MockWebServer) = AccessRecord(mock.loopbackUrl.trimEnd('/'), info,
        "hirmos_session=" + "x".repeat(43) + "; Path=/; HttpOnly; Max-Age=86400")
    private fun response(json: String, code: Int = 200) = MockResponse.Builder().code(code)
        .addHeader("Content-Type", "application/json").body(json).build()
    private fun summary() = JSONObject().put("id", list.id).put("name", list.name).put("description", list.description)
        .put("count", 3).put("revision", 7).put("durationMs", 200_000)
        .put("covers", JSONArray(listOf("/api/music/covers/sample", "https://example.test/external")))
    private fun entry(index: Int) = JSONObject().put("id", songs[index].id).put("ordinal", index)
        .put("availability", "available").put("track", JSONObject().put("id", songs[index].track.id)
            .put("title", "Title").put("artist", "Artist").put("durationMs", 100_000))
    private fun page(indices: List<Int>, next: Int? = null) = JSONObject().put("playlist", summary())
        .put("items", JSONArray(indices.map(::entry))).put("nextOffset", next ?: JSONObject.NULL)
    private suspend fun expect(kind: OnlineFailure.Kind, test: suspend () -> Unit) {
        try { test(); fail("Expected $kind") } catch (e: OnlineFailure) { assertEquals(kind, e.kind) }
    }

    @Test fun indexAndFilterUseTheSessionAndKeepAbsolutePositionsAndUniqueItems() = runBlocking {
        MockWebServer().use { mock ->
            mock.startLoopback()
            val user = session(mock)
            mock.enqueue(response(JSONObject().put("playlists", JSONArray().put(summary())).toString()))
            val found = http.playlists(user).single()
            assertEquals(list, found.copy(covers = emptyList()))
            assertEquals(1, found.covers.size)
            val index = mock.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/api/playlists", index.url.encodedPath)
            assertNotNull(index.headers["Cookie"])
            mock.enqueue(response(page(listOf(0), 1).toString()))
            mock.enqueue(response(page(listOf(2)).toString()))
            val query = "part & re"
            val a = http.playlist(user, list.id, query = query)
            val b = http.playlist(user, list.id, 7, a.nextOffset!!, query)
            assertEquals(listOf(0, 2), a.append(b).entries.map { it.ordinal })
            assertNull(mock.takeRequest(2, TimeUnit.SECONDS)!!.url.queryParameter("revision"))
            val url = mock.takeRequest(2, TimeUnit.SECONDS)!!.url
            assertEquals("/api/playlists/" + list.id, url.encodedPath)
            assertEquals("7", url.queryParameter("revision"))
            assertEquals(query, url.queryParameter("q"))
            assertEquals("1", url.queryParameter("offset"))
        }
    }

    @Test fun invalidOrPartialPagesNeverReplaceACompleteList() = runBlocking {
        MockWebServer().use { mock ->
            mock.startLoopback()
            val user = session(mock)
            for (bad in listOf(page(listOf(0, 1)), page(listOf(0), 0), page(listOf(0, 1, 2), 3),
                page(listOf(0, 2, 1)), page(listOf(0, 1, 2)).put("playlist", summary().put("id", newId())),
                page(listOf(0, 1, 2)).apply { getJSONArray("items").getJSONObject(1).put("id", songs[0].id) },
                page(listOf(0, 1, 2)).apply { getJSONArray("items").getJSONObject(2).put("availability", "other") })) {
                mock.enqueue(response(bad.toString()))
                expect(OnlineFailure.Kind.RESPONSE) { http.playlist(user, list.id) }
            }
            mock.enqueue(response(page(listOf(0, 1, 2)).toString()))
            expect(OnlineFailure.Kind.PLAYLIST_CHANGED) { http.playlist(user, list.id, 6) }
            expect(OnlineFailure.Kind.RESPONSE) { http.playlist(user, "../wrong") }
            expect(OnlineFailure.Kind.RESPONSE) { http.playlist(user, list.id, offset = 1) }
            assertEquals(8, mock.requestCount)
        }
    }

    @Test fun commandRetryUsesSameBodyAndAcceptsNoOpWithoutAdvancingRevision() = runBlocking {
        MockWebServer().use { mock ->
            mock.startLoopback()
            val user = session(mock)
            val add = PlaylistCommand.add(list, listOf("ref-0", "ref-1"))
            val ack = JSONObject().put("playlistId", list.id).put("added", 0).put("skipped", 2).put("revision", 7)
            mock.enqueue(response("{}", 503))
            mock.enqueue(response(ack.toString()))
            assertEquals(PlaylistReceipt(list.id, 7, 0, 2), http.editPlaylist(user, add))
            val original = mock.takeRequest(2, TimeUnit.SECONDS)!!
            val retry = mock.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", original.method)
            assertEquals("/api/playlists/commands", original.url.encodedPath)
            assertEquals(original.body, retry.body)
            val sent = JSONObject(original.body!!.utf8())
            assertEquals(7, sent.getInt("expectedRevision"))
            assertEquals("skip", sent.getString("duplicates"))
            assertFalse(sent.has("userId"))
            assertEquals(add.body, sent.toString())
            for (bad in listOf(JSONObject(ack.toString()).put("revision", 8), JSONObject(ack.toString()).put("skipped", 1),
                JSONObject(ack.toString()).put("playlistId", newId()))) {
                mock.enqueue(response(bad.toString()))
                expect(OnlineFailure.Kind.RESPONSE) { http.editPlaylist(user, add) }
            }
        }
    }

    @Test fun playlistConflictsNeverInvalidateAnAccountOrRetryARejectedChange() = runBlocking {
        MockWebServer().use { mock ->
            mock.startLoopback()
            val user = session(mock)
            val cases = listOf(
                Triple("PLAYLIST_CHANGED", 409, OnlineFailure.Kind.PLAYLIST_CHANGED),
                Triple("PLAYLIST_NOT_FOUND", 404, OnlineFailure.Kind.PLAYLIST_GONE),
                Triple("QUEUE_CHANGED", 409, OnlineFailure.Kind.QUEUE_CHANGED),
                Triple("PLAYLIST_LIMIT", 409, OnlineFailure.Kind.PLAYLIST_LIMIT),
                Triple("TRACK_UNAVAILABLE", 503, OnlineFailure.Kind.PLAYLIST_UNAVAILABLE),
                Triple("COMMAND_ID_REUSED", 409, OnlineFailure.Kind.PLAYLIST_INVALID),
                Triple("OTHER", 409, OnlineFailure.Kind.RESPONSE),
                Triple("UNAUTHORIZED", 401, OnlineFailure.Kind.SESSION))
            for ((code, status, kind) in cases) {
                mock.enqueue(response(JSONObject().put("code", code).toString(), status))
                expect(kind) { http.editPlaylist(user, PlaylistCommand.rename(list, "New", "")) }
            }
            assertEquals(cases.size, mock.requestCount)
        }
    }

    @Test fun mutationsCarryTheDisplayedRevisionAndEntryIdsNotTrackIds() {
        val one = songs[1].id
        val commands = listOf(PlaylistCommand.create("  Road  ", "a"), PlaylistCommand.rename(list, "Road", "b"),
            PlaylistCommand.duplicate(list, "Copy"), PlaylistCommand.delete(list),
            PlaylistCommand.move(list, setOf(one), songs[0].id), PlaylistCommand.remove(list, setOf(one)),
            PlaylistCommand.move(list, setOf(one), null),
            PlaylistCommand.fromQueue("Road", "", QueueToSave(33, one), true))
        val bodies = commands.map { JSONObject(it.body) }
        assertEquals(commands.size, bodies.map { it.getString("commandId") }.distinct().size)
        assertEquals("Road", bodies.first().getString("name"))
        for (body in bodies.subList(1, 7)) {
            assertEquals(list.id, body.getString("playlistId"))
            assertEquals(7, body.getInt("expectedRevision"))
        }
        assertEquals(songs[0].id, bodies[4].getString("beforeId"))
        assertEquals(one, bodies[5].getJSONArray("itemIds").getString(0))
        assertTrue(bodies[6].has("beforeId") && bodies[6].isNull("beforeId"))
        assertEquals(33L, bodies.last().getLong("expectedQueueRevision"))
        assertEquals(one, bodies.last().getString("currentQueueItemId"))
        assertEquals("remaining", bodies.last().getString("scope"))
        assertThrows(IllegalArgumentException::class.java) { PlaylistCommand.move(list, setOf(one), one) }
        assertThrows(IllegalArgumentException::class.java) { PlaylistCommand.create("  ", "") }
        assertThrows(IllegalArgumentException::class.java) { PlaylistCommand.create("a".repeat(121), "") }
        assertThrows(IllegalArgumentException::class.java) { PlaylistCommand.add(list, listOf("../ref")) }
    }

    private inner class Gateway : OnlineGateway by http {
        val reads = mutableListOf<Pair<Int?, Int>>()
        val writes = mutableListOf<PlaylistCommand>()
        var hold: CompletableDeferred<Unit>? = null
        var error: OnlineFailure.Kind? = null
        var target = list
        var published = listOf(list)
        var fetch: (Int) -> PlaylistPage = { start ->
            PlaylistPage(target, songs.drop(start).take(2), if (start == 0) 2 else null)
        }
        override suspend fun session(access: AccessRecord) = info
        override suspend fun logout(access: AccessRecord) {}
        override suspend fun playlists(access: AccessRecord) = published
        override suspend fun playlist(access: AccessRecord, id: String, revision: Int?, offset: Int, query: String): PlaylistPage {
            reads.add(revision to offset)
            return fetch(offset)
        }
        override suspend fun editPlaylist(access: AccessRecord, command: PlaylistCommand): PlaylistReceipt {
            writes.add(command)
            hold?.await()
            error?.let { throw OnlineFailure(it) }
            return when (command.action) {
                "create" -> PlaylistReceipt(target.id, 0, 0, 0)
                "add" -> {
                    if (writes.size == 2) throw OnlineFailure(OnlineFailure.Kind.NETWORK)
                    PlaylistReceipt(target.id, 1, 1, 0)
                }
                else -> PlaylistReceipt(target.id, target.revision + 1, 0, 0)
            }
        }
    }
    private fun repository(test: suspend OnlineRepository.(Gateway) -> Unit) = runBlocking {
        withTimeout(10_000) {
            val store = object : AccessStore {
                private var value: AccessRecord? = access
                override fun read() = value
                override fun write(record: AccessRecord?) { value = record }
            }
            val gateway = Gateway()
            val repo = OnlineRepository(gateway, store, this)
            repo.initialize()
            repo.state.first { it.phase == AccessPhase.READY && !it.busy }
            repo.navigate(Destination.PLAYLISTS)
            repo.loadPage()
            repo.state.first { it.playlists != null && !it.busy }
            repo.test(gateway)
        }
    }

    @Test fun pinsPaginationAndRejectsMergingAnotherRevision() = repository { api ->
        lists.open(list.id)
        state.first { !it.busy }
        api.target = list.copy(revision = 8)
        lists.refresh(more = true)
        val result = state.first { !it.busy }
        assertEquals(OnlineFailure.Kind.PLAYLIST_CHANGED, result.failure)
        assertEquals(listOf(null to 0, 7 to 2), api.reads)
        assertEquals(songs.take(2), (result.detail as Detail.Playlist).page.entries)
        lists.refresh()
        val updated = state.first { !it.busy }
        assertEquals(8, (updated.detail as Detail.Playlist).page.summary.revision)
        lists.refresh(more = true)
        assertEquals(songs, (state.first { !it.busy }.detail as Detail.Playlist).page.entries)
    }

    @Test fun writeIsSerializedAgainstDoubleTapNavigationAndStaleCallbacks() = repository { api ->
        lists.open(list.id)
        state.first { !it.busy }
        lists.show(PlaylistEditor.Delete(list))
        val dialog = state.value.playlistDialog!!
        api.hold = CompletableDeferred()
        val delete = PlaylistCommand.delete(list)
        lists.save(dialog, delete)
        lists.save(dialog, delete)
        assertFalse(cancelRead())
        assertTrue(back())
        navigate(Destination.SEARCH)
        assertEquals(Destination.PLAYLISTS, state.value.destination)
        api.hold!!.complete(Unit)
        val result = state.first { !it.busy }
        assertTrue(result.playlists!!.isEmpty())
        assertNull(result.playlistDialog)
        assertNull(result.detail)
        lists.save(dialog, delete)
        assertEquals(listOf(delete), api.writes)
    }

    @Test fun removingOnDesktopEvictsTheStaleListWhenRefreshingOrOpening() = repository { api ->
        lists.open(list.id)
        state.first { !it.busy }
        api.fetch = { throw OnlineFailure(OnlineFailure.Kind.PLAYLIST_GONE) }
        lists.refresh()
        val result = state.first { !it.busy }
        assertEquals(OnlineFailure.Kind.PLAYLIST_GONE, result.failure)
        assertNull(result.detail)
        assertTrue(result.playlists!!.isEmpty())
        assertEquals(AccessPhase.READY, result.phase)
        loadPage()
        state.first { !it.busy }
        lists.open(list.id)
        val missing = state.first { !it.busy }
        assertTrue(missing.playlists!!.isEmpty())
        assertNull(missing.detail)
    }

    @Test fun confirmedWriteSurvivesAThrottledRefreshWithoutAnotherMutation() = repository { api ->
        lists.open(list.id)
        state.first { !it.busy }
        lists.show(PlaylistEditor.Form(list))
        val dialog = state.value.playlistDialog!!
        val command = PlaylistCommand.rename(list, "Changed", "")
        api.fetch = { throw OnlineFailure(OnlineFailure.Kind.RATE_LIMIT, 30_000) }
        val before = System.nanoTime() / 1_000_000
        lists.save(dialog, command)
        val result = state.first { !it.busy }
        assertNull(result.playlistDialog)
        assertNull(result.detail)
        assertNull(result.playlists)
        assertTrue(result.message!!.startsWith("Cambio guardado."))
        assertEquals(OnlineFailure.Kind.RATE_LIMIT, result.failure)
        assertTrue(result.retryAt >= before + 30_000)
        lists.save(dialog, command)
        assertEquals(listOf(command), api.writes)
    }

    @Test fun dropValidatesViewportAndEmitsOneOrderedMoveOnConflictThenRefreshes() = repository { api ->
        lists.open(list.id)
        val initial = (state.first { !it.busy }.detail as Detail.Playlist).page
        val first = setOf(songs.first().id)
        lists.drop(initial, first, songs[1].id, true)
        assertTrue(api.writes.isEmpty())
        assertNull(initial.copy(query = "song").drag(first, songs[1].id, false))
        lists.refresh(more = true)
        val complete = (state.first { !it.busy }.detail as Detail.Playlist).page
        val ids = linkedSetOf(songs[2].id, songs[0].id)
        lists.drop(initial, first, songs[1].id, true)
        assertTrue(api.writes.isEmpty())
        api.error = OnlineFailure.Kind.PLAYLIST_CHANGED
        api.target = list.copy(revision = 9)
        val hold = CompletableDeferred<Unit>()
        api.hold = hold
        lists.drop(complete, ids, songs[1].id, false)
        lists.drop(complete, ids, songs[1].id, false)
        hold.complete(Unit)
        val result = state.first { !it.busy }
        assertEquals(9, (result.detail as Detail.Playlist).page.summary.revision)
        assertNull(result.playlistDialog)
        assertTrue(result.playlistNotice!!.contains("cambió"))
        lists.drop(complete, ids, songs[1].id, false)
        val write = api.writes.single()
        assertEquals("move", write.action)
        assertEquals(7, write.target!!.revision)
        val body = JSONObject(write.body)
        assertEquals(songs[1].id, body.getString("beforeId"))
        assertEquals(songs[0].id, body.getJSONArray("itemIds").getString(0))
        assertEquals(songs[2].id, body.getJSONArray("itemIds").getString(1))
        assertEquals(3, api.reads.size)
    }

    @Test fun conflictWithDesktopRequiresReviewInsteadOfMutatingAtANewRevision() = repository { api ->
        lists.open(list.id)
        state.first { !it.busy }
        lists.show(PlaylistEditor.Arrange(list, setOf(songs.first().id), false))
        api.error = OnlineFailure.Kind.PLAYLIST_CHANGED
        val dialog = state.value.playlistDialog!!
        val removal = PlaylistCommand.remove(list, setOf(songs.first().id))
        lists.save(dialog, removal)
        val result = state.first { !it.busy }
        assertEquals(OnlineFailure.Kind.PLAYLIST_CHANGED, result.playlistDialog!!.problem)
        assertEquals(AccessPhase.READY, result.phase)
        assertNull(result.playlistDialog.retry)
        api.target = list.copy(revision = 9)
        lists.reload()
        assertEquals(9, (state.first { !it.busy }.detail as Detail.Playlist).page.summary.revision)
        lists.save(dialog, removal)
        assertEquals(1, api.writes.size)
    }

    @Test fun backFromADialogKeepsThePlaylistThenReturnsToItsIndexAndLibrary() = repository {
        lists.open(list.id)
        state.first { !it.busy }
        lists.show(PlaylistEditor.Form(list))
        assertTrue(back())
        assertNull(state.value.playlistDialog)
        assertTrue(state.value.detail is Detail.Playlist)
        assertTrue(back())
        assertNull(state.value.detail)
        assertEquals(Destination.PLAYLISTS, state.value.destination)
        assertTrue(back())
        assertEquals(Destination.LIBRARY, state.value.destination)
    }

    @Test fun creatingFromPickerRecoversLostMembershipReceiptWithoutRecreatingList() = repository { api ->
        val refs = listOf("ref-0")
        lists.show(PlaylistEditor.Picker(refs))
        state.first { !it.busy }
        lists.show(PlaylistEditor.Form(thenAdd = refs))
        api.target = list.copy(id = newId(), revision = 0, count = 0)
        lists.save(state.value.playlistDialog!!, PlaylistCommand.create("List", ""))
        val pending = state.first { !it.busy }.playlistDialog!!
        assertTrue(pending.created)
        assertEquals(OnlineFailure.Kind.NETWORK, pending.problem)
        assertEquals("add", pending.retry!!.action)
        api.published = listOf(api.target.copy(count = 1, revision = 1))
        lists.save(pending, pending.retry)
        val done = state.first { !it.busy }
        assertEquals(listOf("create", "add", "add"), api.writes.map { it.action })
        assertSame(api.writes[1], api.writes[2])
        assertEquals(api.published, done.playlists)
        assertNull(done.playlistDialog)
    }

    @Test fun logoutCancelsCommandWithoutShowingThePreviousOwnersListsOrNotices() = repository { api ->
        lists.show(PlaylistEditor.Form())
        api.hold = CompletableDeferred()
        lists.save(state.value.playlistDialog!!, PlaylistCommand.create("List", ""))
        yield()
        logout(true)
        api.hold!!.complete(Unit)
        val gone = state.first { !it.busy }
        assertEquals(AccessPhase.LOGIN, gone.phase)
        assertNull(gone.playlists)
        assertNull(gone.playlistDialog)
        assertNull(gone.playlistNotice)
    }

    @Test fun successfulWriteIsNotRepeatedIfItsRefreshFails() = repository { api ->
        lists.show(PlaylistEditor.Form())
        api.fetch = { throw OnlineFailure(OnlineFailure.Kind.NETWORK) }
        lists.save(state.value.playlistDialog!!, PlaylistCommand.create("New", ""))
        val result = state.first { !it.busy }
        assertNull(result.playlistDialog)
        assertNotNull(result.playlistNotice)
        assertTrue(result.message!!.contains("guardado"))
        assertEquals(1, api.writes.size)
    }

    @Test fun downloadPinsEveryOffsetAndChecksIdentityEvenDuringTheLastPage() = runBlocking {
        val api = Gateway()
        val plan = api.playlistPlan(access, list) { true }!!
        assertEquals(listOf(7 to 0, 7 to 2), api.reads)
        assertEquals(SavePlan.playlist(list.id), plan.key)
        assertEquals(songs.map { it.track }, plan.songs)
        assertNull(api.playlistPlan(access, list.copy(count = 0)) { true })
        var count = 0
        expect(OnlineFailure.Kind.SESSION) { api.playlistPlan(access, list) { ++count < 3 } }
        api.target = list.copy(revision = 8)
        expect(OnlineFailure.Kind.PLAYLIST_CHANGED) { api.playlistPlan(access, list) { true } }
    }

    @Test fun incompleteOrUnavailableSnapshotCannotStartATransfer() = runBlocking {
        val api = Gateway()
        for (availability in Availability.entries.filterNot { it == Availability.AVAILABLE }) {
            api.fetch = { PlaylistPage(list, songs.map { it.copy(availability = availability) }, null) }
            expect(OnlineFailure.Kind.PLAYLIST_UNAVAILABLE) { api.playlistPlan(access, list) { true } }
        }
        for (bad in listOf(PlaylistPage(list, songs.take(2), null), PlaylistPage(list, songs, 1),
            PlaylistPage(list, songs.reversed(), null), PlaylistPage(list, songs, null, query = "filtered"),
            PlaylistPage(list, songs.take(2) + songs.last().copy(track = songs.first().track), null))) {
            api.fetch = { bad }
            expect(OnlineFailure.Kind.RESPONSE) { api.playlistPlan(access, list) { true } }
        }
    }

    @Test fun playlistPlaybackRequiresSameDisplayedOccurrenceAndServerRevision() {
        val filtered = PlaylistPage(list, listOf(songs[1]), null, "same")
        val selected = PlaylistSelection(list.id, list.revision, songs[1].id, false)
        assertTrue(selected.matches(filtered))
        assertFalse(selected.copy(revision = 10).matches(filtered))
        assertFalse(selected.copy(item = songs[0].id).matches(filtered))
        assertFalse(selected.matches(filtered.copy(entries = listOf(songs[1].copy(availability = Availability.MISSING)))))
        assertTrue(selected.copy(item = null, shuffle = true).matches(filtered.copy(entries = emptyList())))
        assertFalse(selected.copy(item = null).matches(filtered.copy(summary = list.copy(count = 0))))
    }
}
