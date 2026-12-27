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

    @Test fun missingIdsIdenticalNamesAndUnavailableFilesNeverResolveByText() {
        val rows = listOf(first.copy(albumId = null), first.copy(ref = "b", albumId = "other"),
            first.copy(ref = "c", state = FileState.FETCHING), first.copy(ref = "d", owner = "different"))
        val local = Inventory("owner", rows.associateBy { it.ref }, emptyList())
        for (id in listOf("album", "Album", "?", "", " ")) assertNull(local.linkedGroup(MusicEntity.ALBUM, id))
        assertNull(local.linkedGroup(MusicEntity.ARTIST, "other"))
    }
}
