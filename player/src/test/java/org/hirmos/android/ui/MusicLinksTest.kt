package org.hirmos.android.ui

import org.hirmos.android.downloads.*
import org.hirmos.android.offline.*
import org.junit.Assert.*
import org.junit.Test

class MusicLinksTest {
    private val source = SavedGroup("album", isAlbum = true)
    private val first = Original("owner", "a", "First", "Artist", "Album", "artist", "album",
        30000L, null, state = FileState.READY)
    private val second = first.copy(ref = "b", title = "Second", artistId = "guest", artist = "Guest")
    private val other = first.copy(ref = "c", albumId = "other")
    private val selection = LocalSelection(Selection("owner", "album:album", "Album", "Various"), listOf(first, second))
    private val inventory = Inventory("owner", listOf(second, other, first).associateBy { it.ref }, listOf(selection))

    @Test fun savedFavoritesPreserveSnapshotOrderAcrossAlbumsAndNeverIncludePendingSongs() {
        val pending = first.copy(ref = "p", state = FileState.PAUSED)
        val plan = LocalSelection(Selection("owner", SavePlan.FAVORITES, "Favoritos", ""), listOf(other, pending, second))
        val shelf = inventory.copy(songs = inventory.songs + (pending.ref to pending), selections = listOf(selection, plan))
        val playlist = shelf.rows(DownloadView.PLAYLISTS, "second").single()
        assertEquals(3, playlist.total)
        assertEquals(listOf(other, second), playlist.tracks)
        val playable = playlist.playable(DownloadView.PLAYLISTS, "owner")!!
        assertEquals(playable, shelf.rows(DownloadView.SAVES, "Favoritos").single().playable(DownloadView.SAVES, "owner"))
        assertEquals(1, playable.indexOf(second))
        assertNull(playable.indexOf(pending))
        assertNull(playlist.playable(DownloadView.PLAYLISTS, "unrelated"))
        assertTrue(shelf.rows(DownloadView.PLAYLISTS, "unknown").isEmpty())
        assertTrue(inventory.rows(DownloadView.PLAYLISTS, "").isEmpty())
    }

    @Test fun distinctListsAndFavoritesCanShareANameAndFilesWithoutSharingOrder() {
        val key = SavePlan.playlist("12345678-1234-4567-8abc-000000000001")
        val list = LocalSelection(Selection("owner", key, "Favoritos", ""), listOf(second, first))
        val likes = LocalSelection(Selection("owner", SavePlan.FAVORITES, "Favoritos", ""), listOf(first, second))
        val otherOwner = list.copy(info = list.info.copy(owner = "another",
            key = SavePlan.playlist("12345678-1234-4567-8abc-000000000003")))
        val stale = list.copy(info = list.info.copy(key = "playlist:bad"))
        val data = inventory.copy(selections = listOf(list, likes, otherOwner, stale))
        val rows = data.rows(DownloadView.PLAYLISTS, "")
        assertEquals(listOf(key, SavePlan.FAVORITES), rows.map { it.id })
        val play = rows.first().playable(DownloadView.PLAYLISTS, "owner")!!
        assertEquals(listOf(second, first), play.tracks)
        assertTrue(play.group.matches(data, listOf(second.ref, first.ref)))
        assertFalse(play.group.matches(data, listOf(first.ref, second.ref)))
        assertNull(rows.first().playable(DownloadView.PLAYLISTS, "another"))
    }

    @Test fun playlistSnapshotIsBoundToItsOwnerRequestAndReadySubset() {
        val key = SavePlan.playlist("12345678-1234-4567-8abc-000000000002")
        val list = LocalSelection(Selection("owner", key, "Mi lista", ""), listOf(first, second.copy(state = FileState.PAUSED)))
        val data = inventory.copy(selections = listOf(list))
        val row = data.rows(DownloadView.PLAYLISTS, "").single()
        assertEquals(2, row.total)
        val playable = row.playable(DownloadView.PLAYLISTS, "owner")!!
        assertEquals(listOf(first), playable.tracks)
        assertTrue(playable.group.matches(data, listOf(first.ref)))
        assertFalse(playable.group.copy(selectionRequest = "old").matches(data, listOf(first.ref)))
        assertFalse(playable.group.copy(id = SavePlan.FAVORITES).matches(data, listOf(first.ref)))
        assertFalse(playable.group.matches(data, listOf(first.ref, second.ref)))
    }

    @Test fun downloadedFavoritesRequireTheSameRequestOrderedMembersAndOwnerAtDelivery() {
        val plan = LocalSelection(Selection("owner", SavePlan.FAVORITES, "Favoritos", ""), listOf(other, second))
        val shelf = inventory.copy(selections = listOf(plan))
        val session = OfflineSession()
        session.show(LocalView(LocalPhase.STANDARD))
        val entry = SavedGroup(SavePlan.FAVORITES, false, selectionRequest = plan.info.requestId)
        assertNull(session.offerFromCatalog(shelf, listOf(first), 0, entry))
        assertNull(session.offerFromCatalog(shelf, plan.songs.reversed(), 0, entry))
        assertNull(session.offerFromCatalog(shelf, plan.songs, 0, entry.copy(selectionRequest = "old")))
        assertNull(session.offerFromCatalog(shelf, plan.songs, 0, entry.copy(isAlbum = true)))
        val token = session.offerFromCatalog(shelf, plan.songs, 1, entry)!!
        val choice = session.takeForEntry(token, "owner")!!
        assertEquals(listOf(other.ref, second.ref), choice.ids)
        assertEquals(1, choice.start)
        assertTrue(entry.matches(shelf, choice.ids))
        assertFalse(entry.matches(shelf.copy(owner = "other"), choice.ids))
        assertFalse(entry.matches(shelf.copy(selections = listOf(plan.copy(info = plan.info.copy(requestId = "new")))), choice.ids))
        assertFalse(entry.matches(shelf.copy(selections = emptyList()), choice.ids))
    }

    @Test fun savedPlaylistsWithTheSameMembersHaveIndependentOrderEvenDuringShuffle() {
        val tracks = listOf(first, second, other)
        val order = LocalOrder.start(tracks.map { it.ref }, 2, true)
        val queue = LocalQueueIndex(order.ids.map(inventory.songs::getValue), order.base)
        assertTrue(queue.controls(tracks, playlist = true))
        assertFalse(queue.controls(tracks.reversed(), playlist = true))
        assertFalse(queue.controls(order.ids.map(inventory.songs::getValue), playlist = true))
        assertFalse(LocalQueueIndex(listOf(first)).controls(tracks, playlist = true))
        assertTrue(LocalQueueIndex(listOf(first)).controls(listOf(first), playlist = true))
    }

    @Test fun activeRowsFollowThePlaybackOrderAcrossAlbumAndSongLists() {
        val queue = LocalQueueIndex(listOf(second, other, first), listOf(first.ref, second.ref, other.ref))
        assertTrue(queue.controls(listOf(first, second, other)))
        assertEquals(2, queue.position(first))
        assertEquals(0, queue.position(second))
        assertFalse(queue.controls(listOf(first, second)))
        assertFalse(queue.controls(listOf(first, second, other.copy(owner = "another"))))
        assertTrue(LocalQueueIndex(listOf(second)).controls(listOf(first, second)))
        assertFalse(LocalQueueIndex(listOf(other)).controls(listOf(first, second)))
    }

    @Test fun localReorderUsesOneTokenAndCannotBeReplayedOnAnotherQueue() {
        val session = OfflineSession()
        val local = LocalView(LocalPhase.LOCAL, inventory, listOf(first, second))
        session.show(local)
        val token = session.offer(local.queue, null, true)!!
        assertTrue(session.take(token)!!.shuffled)
        assertNull(session.take(token))
        val stale = session.offer(local.queue, null, true)!!
        session.show(local.copy(revision = 1))
        assertNull(session.take(stale))
        assertNull(session.offer(listOf(other.copy(owner = "someone-else")), null, true))
    }

    @Test fun downloadsOfferOnlyReadyLocalMembersAndKeepTheSelectedTrack() {
        val partial = first.copy(ref = "p", state = FileState.PAUSED)
        val list = listOf(partial, first, second, first.copy(owner = "other"))
        val album = LocalRow("album", "Album", "Artist", list)
        val selected = album.playable(DownloadView.ALBUMS, "owner")!!
        assertEquals(listOf(first, second), selected.tracks)
        assertEquals(1, selected.indexOf(second))
        assertNull(selected.indexOf(partial))
        assertEquals(source, selected.group)
        assertNull(album.playable(DownloadView.ALBUMS, "unrelated"))
        assertNull(album.copy(tracks = listOf(first, other)).playable(DownloadView.ALBUMS, "owner"))
        assertNull(album.copy(id = "artist").playable(DownloadView.ARTISTS, "owner"))
        val song = inventory.rows(DownloadView.SONGS, "Second").single().playable(DownloadView.SONGS, "owner")!!
        assertEquals(SavedGroup("b", false, single = true), song.group)
        assertEquals(listOf(second), song.tracks)
        assertEquals(source, inventory.rows(DownloadView.SAVES, "").single().playable(DownloadView.SAVES, "owner")!!.group)
    }

    @Test fun albumKeepsItsOrderAndGuestEvenIfAnIndividualTrackWasSavedFirst() {
        val album = inventory.linkedGroup(MusicEntity.ALBUM, "album")!!
        assertEquals(listOf(first, second), album.tracks)
        assertEquals(inventory.rows(DownloadView.ALBUMS, "").first { it.id == "album" }, album)
    }

    @Test fun previewOnlyStagesAnExplicitChoiceForTheSameAccountAndOneEntry() {
        val session = OfflineSession()
        val album = inventory.linkedGroup(MusicEntity.ALBUM, "album")!!
        assertNull(session.offerFromCatalog(inventory, album.tracks, 1, source))
        session.show(LocalView(LocalPhase.STANDARD))
        val token = session.offerFromCatalog(inventory, album.tracks, 1, source)!!
        assertNull(session.offerFromCatalog(inventory, album.tracks, 0, SavedGroup("other", true)))
        assertNull(session.offerFromCatalog(inventory, album.tracks, 0, SavedGroup("artist", false)))
        assertEquals(LocalPhase.STANDARD, session.state.value.phase)
        assertNull(session.take(token))
        assertNull(session.takeForEntry(token, "different"))
        val choice = session.takeForEntry(token, inventory.owner)!!
        assertEquals(1, choice.start)
        assertEquals(source, choice.entry)
        assertEquals(listOf(first.ref, second.ref), choice.ids)
        assertNull(session.takeForEntry(token, inventory.owner))
        val stale = session.offerFromCatalog(inventory, album.tracks, 0, source)!!
        session.show(LocalView(LocalPhase.ENTERING))
        session.show(LocalView(LocalPhase.LOCAL, inventory))
        assertNull(session.take(stale))
        assertNull(session.offerFromCatalog(inventory, album.tracks, 0, source))
    }

    @Test fun catalogCannotStartStalePartialDuplicateOrForeignFiles() {
        val session = OfflineSession()
        session.show(LocalView(LocalPhase.STANDARD))
        val otherOwner = first.copy(owner = "different")
        val paused = first.copy(state = FileState.PAUSED)
        for (row in listOf(otherOwner, paused)) {
            val inconsistent = inventory.copy(songs = mapOf(row.ref to row))
            assertNull(session.offerFromCatalog(inconsistent, listOf(row), 0, source))
        }
        assertNull(session.offerFromCatalog(inventory, listOf(first.copy(fileId = "stale")), 0, source))
        assertNull(session.offerFromCatalog(inventory, listOf(first, first), 0, source))
        assertNull(session.offerFromCatalog(inventory, listOf(first), 1, source))
        assertNull(session.offerFromCatalog(inventory, emptyList(), 0, source))
    }

    @Test fun artistOpensAllLocalAppearancesRegardlessOfFilterAndPreservesTheTwoCopies() {
        assertEquals(listOf(second), inventory.rows(DownloadView.SONGS, "Second").single().tracks)
        assertEquals(listOf(other, first), inventory.linkedGroup(MusicEntity.ARTIST, "artist")!!.tracks)
        assertEquals(listOf(second), inventory.linkedGroup(MusicEntity.ARTIST, "guest")!!.tracks)
    }

    @Test fun oneHitSelectsTheFullAlbumAndIgnoresAccentsOnlyDuringSearch() {
        val tagged = first.copy(artist = "Björk")
        val alt = other.copy(artist = "Bjork", artistId = "another")
        val plan = selection.copy(songs = listOf(tagged, second))
        val library = DeviceLibrary(Inventory("owner", listOf(second, alt, tagged).associateBy { it.ref }, listOf(plan)))
        val hit = library.rows(DownloadView.ALBUMS, "SECOND").single()
        assertEquals("1 coincidencia · 2 canciones", hit.subtitle)
        assertEquals(listOf(tagged, second), hit.tracks)
        assertEquals(hit.tracks, library.link(MusicEntity.ALBUM, hit.id)?.tracks)
        assertEquals(setOf("artist", "another"), library.rows(DownloadView.ARTISTS, "bjork").map { it.id }.toSet())
        assertEquals(listOf(tagged), library.link(MusicEntity.ARTIST, "artist")!!.tracks)
        assertEquals(listOf(second), library.rows(DownloadView.SONGS, "second").single().tracks)
    }

    @Test fun artistWithOnlyAlbumCreditOpensTheirReleasesWithoutClaimingGuests() {
        val plan = selection.copy(info = selection.info.copy(albumArtistId = "band"))
        val library = DeviceLibrary(inventory.copy(selections = listOf(plan)))
        val artist = library.link(MusicEntity.ARTIST, "band")!!
        assertEquals("Various", artist.title)
        assertTrue(artist.tracks.isEmpty())
        assertEquals(first, artist.image)
        assertEquals(listOf(first, second), artist.albums.single().tracks)
        assertEquals("band", library.rows(DownloadView.ALBUMS, "Various").single().albumCredit?.albumArtistId)
        assertTrue(library.link(MusicEntity.ARTIST, "guest")!!.albums.isEmpty())
        assertNull(inventory.linkedGroup(MusicEntity.ARTIST, "Various"))
        assertNull(inventory.linkedGroup(MusicEntity.ALBUM, "album")!!.albumCredit?.albumArtistId)
    }

    @Test fun totalsRequireTheSelectionAndNeverHideAnExtraCopy() {
        val paused = first.copy(state = FileState.PAUSED)
        val partial = inventory.copy(songs = mapOf(first.ref to paused, second.ref to second),
            selections = listOf(selection.copy(songs = listOf(paused, second))))
        assertEquals("1 de 2 canciones guardadas", partial.linkedGroup(MusicEntity.ALBUM, "album")!!.savedCount)
        val extra = other.copy(albumId = first.albumId)
        val changed = partial.copy(songs = partial.songs + (extra.ref to extra))
        val group = changed.linkedGroup(MusicEntity.ALBUM, "album")!!
        assertNull(group.total)
        assertEquals(listOf(second, extra), group.tracks)
        assertEquals("2 canciones guardadas", group.savedCount)
        val foreign = selection.copy(info = selection.info.copy(owner = "wrong", albumArtistId = "foreign"))
        val isolated = DeviceLibrary(inventory.copy(selections = listOf(foreign)))
        assertNull(isolated.link(MusicEntity.ARTIST, "foreign"))
        assertNull(isolated.link(MusicEntity.ALBUM, "album")!!.total)
        assertTrue(isolated.rows(DownloadView.SAVES, "").isEmpty())
    }

    @Test fun singleCopyNeedsTheExactOriginalAndItsProfile() {
        val session = OfflineSession()
        session.show(LocalView(LocalPhase.STANDARD))
        val single = SavedGroup(first.ref, isAlbum = false, single = true)
        assertNull(session.offerFromCatalog(inventory, listOf(first, second), 0, single))
        assertNull(session.offerFromCatalog(inventory, listOf(other), 0, single))
        val token = session.offerFromCatalog(inventory, listOf(first), 0, single)!!
        assertNull(session.takeForEntry(token, "other"))
        assertEquals(listOf(first.ref), session.takeForEntry(token, "owner")!!.ids)
        assertNull(session.takeForEntry(token, "owner"))
    }

    @Test fun missingIdsIdenticalNamesAndUnavailableFilesNeverResolveByText() {
        val rows = listOf(first.copy(albumId = null), first.copy(ref = "b", albumId = "other"),
            first.copy(ref = "c", state = FileState.FETCHING), first.copy(ref = "d", owner = "different"))
        val local = Inventory("owner", rows.associateBy { it.ref }, emptyList())
        for (id in listOf("album", "Album", "?", "", " ")) assertNull(local.linkedGroup(MusicEntity.ALBUM, id))
        assertNull(local.linkedGroup(MusicEntity.ARTIST, "other"))
    }
}
