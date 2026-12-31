package org.hirmos.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.hirmos.android.network.*
import org.hirmos.android.downloads.playlistPlan
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit test-only endpoint/account; never contacts any server by default. */
@RunWith(AndroidJUnit4::class)
class OnlineApiIntegrationTest {
    @Test fun realApiLoginLibraryAndRevocation() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val server = arguments.getString("hirmosTestServer")
        assumeTrue("Requires an explicit isolated API fixture", server != null)
        require(BuildConfig.ALLOW_LAB_HTTP)
        val origin = ServerAddress.parse(server!!, true)
        require(origin.url.host in setOf("10.0.2.2", "127.0.0.1"))
        val email = requireNotNull(arguments.getString("hirmosTestEmail"))
        require(email.endsWith("@example.test"))
        val http = HirmosHttp(true)
        val access = http.login(origin, email, requireNotNull(arguments.getString("hirmosTestPassword")), null)
        try {
            assertEquals(email, http.session(access).account.email)
            val page = http.albums(access, null)
            assertTrue(page.albums.isNotEmpty())
            val album = http.album(access, page.albums.first().id)
            assertTrue(album.tracks.isNotEmpty())
            album.year?.takeIf { it in 1..9999 }?.let { year ->
                val filtered = http.albums(access, null, year)
                assertTrue(filtered.albums.isNotEmpty() && filtered.albums.all { it.year == year })
            }
            assertEquals(album.songCount, album.tracks.size)
            assertTrue(requireNotNull(http.stats(access)).tracks >= album.songCount)
            assertTrue(http.home(access).added.isNotEmpty())
            http.recent(access, null)
            for (kind in HabitKind.entries) {
                val query = HabitQuery(kind)
                assertEquals(query, http.habits(access, query, null).query)
            }
            assertTrue(http.songs(access, null).tracks.isNotEmpty())
            val artists = http.artists(access, null, withAlbums = true)
            assertTrue(artists.artists.isNotEmpty() && artists.artists.all { it.albumCount > 0 })
            val artist = http.artist(access, artists.artists.first().id)
            assertTrue(artist.albums.isNotEmpty())
            assertTrue(http.artistTracks(access, artist.artist.id, null).tracks.isNotEmpty())
            http.genres(access).firstOrNull()?.let { assertEquals(it.name, http.genre(access, it.name).name) }
            val refs = album.tracks.map { it.id }.take(10)
            assertEquals(refs.toSet(), http.lookup(access, refs).found.keys)
            val selected = refs.first()
            verifyPlaylists(http, access, http.songs(access, null).tracks.distinctBy { it.id }.take(3))
            val previous = http.favoriteReferences(access)
            if (selected !in previous) {
                http.setFavorite(access, selected, true)
                try {
                    assertEquals(listOf(selected) + previous, http.favoriteReferences(access))
                    assertTrue(http.favorites(access, null).tracks.first().let { it.id == selected && it.favorite })
                    assertTrue(http.lookup(access, listOf(selected)).found.getValue(selected).favorite)
                } finally {
                    http.setFavorite(access, selected, false)
                }
                assertEquals(previous, http.favoriteReferences(access))
            }
            assertTrue(http.lyrics(access, refs.first()).lines.isNotEmpty())
        } finally { http.logout(access) }
        try { http.session(access); fail("Revoked session was accepted") }
        catch (error: OnlineFailure) { assertEquals(OnlineFailure.Kind.SESSION, error.kind) }
    }

    private suspend fun verifyPlaylists(http: HirmosHttp, access: AccessRecord, tracks: List<RemoteTrack>) {
        require(tracks.size >= 2)
        val before = http.playlists(access)
        val create = PlaylistCommand.create(" Android ", "First")
        val receipt = http.editPlaylist(access, create)
        assertEquals(receipt, http.editPlaylist(access, create))
        val created = http.playlists(access).single { it.id == receipt.playlistId }
        assertEquals("Android", created.name)
        val refs = tracks.map { it.id }
        val add = PlaylistCommand.add(created, refs + refs.first())
        val result = http.editPlaylist(access, add)
        assertEquals(refs.size, result.added)
        assertEquals(1, result.skipped)
        assertEquals(result, http.editPlaylist(access, add))
        val page = http.playlist(access, created.id, result.revision)
        assertEquals(refs, page.entries.map { it.track.id })
        assertEquals(refs, http.playlistPlan(access, page.summary) { true }!!.songs.map { it.id })
        assertTrue(http.playlist(access, created.id, result.revision, query = tracks.last().title.take(100))
            .entries.any { it.id == page.entries.last().id })
        val already = http.editPlaylist(access, PlaylistCommand.add(page.summary, refs))
        assertEquals(0, already.added)
        assertEquals(result.revision, already.revision)
        try { http.editPlaylist(access, PlaylistCommand.delete(created)); fail("Accepted stale deletion") }
        catch (failure: OnlineFailure) { assertEquals(OnlineFailure.Kind.PLAYLIST_CHANGED, failure.kind) }
        assertEquals(access.session.account.id, http.session(access).account.id)
        val last = page.entries.last().id
        val moved = http.editPlaylist(access, PlaylistCommand.move(page.summary, setOf(last), page.entries.first().id))
        val afterMove = http.playlist(access, created.id, moved.revision)
        assertEquals(listOf(refs.last()) + refs.dropLast(1), afterMove.entries.map { it.track.id })
        val renamed = http.editPlaylist(access, PlaylistCommand.rename(afterMove.summary, "Road", "Second"))
        val changed = http.playlist(access, created.id, renamed.revision).summary
        assertEquals("Second", changed.description)
        val copy = http.editPlaylist(access, PlaylistCommand.duplicate(changed, "Copy"))
        val copied = http.playlist(access, copy.playlistId)
        assertNotEquals(created.id, copied.summary.id)
        assertEquals(afterMove.entries.map { it.track.id }, copied.entries.map { it.track.id })
        assertNotEquals(last, copied.entries.first().id)
        val smaller = http.editPlaylist(access, PlaylistCommand.remove(changed, setOf(last)))
        val remaining = http.playlist(access, created.id, smaller.revision)
        assertEquals(refs.dropLast(1), remaining.entries.map { it.track.id })
        http.editPlaylist(access, PlaylistCommand.delete(remaining.summary))
        assertEquals(copied, http.playlist(access, copy.playlistId))
        http.editPlaylist(access, PlaylistCommand.delete(copied.summary))
        assertEquals(before, http.playlists(access))
        try { http.playlist(access, created.id); fail("Deleted playlist still readable") }
        catch (failure: OnlineFailure) { assertEquals(OnlineFailure.Kind.PLAYLIST_GONE, failure.kind) }
    }
}
