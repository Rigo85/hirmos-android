package org.hirmos.android.ui

import org.hirmos.android.downloads.*
import org.junit.Assert.*
import org.junit.Test

class DeviceOrderTest {
    private fun song(id: String, title: String, artist: String, album: String) =
        Original("user", id, title, artist, album, null, album, 1000, null, state = FileState.READY, bytes = 6_000_000)
    private val b = song("b", "Tándem", "Z", "Álbum A")
    private val a = song("a", "Tandem", "A", "Álbum Z")
    private val c = song("c", "Una", "B", "Álbum B")

    private fun group(key: String, vararg tracks: Original) =
        LocalSelection(Selection("user", key, key, "Album"), tracks.toList())
    private val album = group("album:a", b, a)
    private val single = group("track:a", a)
    private val favorites = group(SavePlan.FAVORITES, b, a, c)
    private val inventory = Inventory("user", listOf(b, c, a).associateBy { it.ref }, listOf(album, single, favorites))

    @Test fun sortingBreaksTiesByReferenceAndNeverRewritesTheGroup() {
        val items = inventory.rows(DownloadView.SONGS, "")
        fun order(mode: DeviceOrder) = items.arrange(DownloadView.SONGS, mode, DeviceFilter.ALL).map { it.id }
        assertEquals(listOf("a", "b", "c"), order(DeviceOrder.TITLE))
        assertEquals(listOf("a", "c", "b"), order(DeviceOrder.ARTIST))
        assertEquals(listOf("b", "c", "a"), order(DeviceOrder.ALBUM))
        val projected = inventory.rows(DownloadView.SAVES, "tandem")
            .arrange(DownloadView.SAVES, DeviceOrder.TITLE, DeviceFilter.READY)
        assertEquals(favorites.songs, projected.single { it.id == SavePlan.FAVORITES }.tracks)
        assertEquals(listOf(b, a), inventory.byKey.getValue(album.info.key).songs)
        assertEquals(listOf("b","c","a"), inventory.songs.keys.toList())
    }

    @Test fun filterDoesNotHideOrReorderTracksWithinAPartialList() {
        val missing = c.copy(state = FileState.FAILED)
        val partial = group(SavePlan.FAVORITES, b, missing, a)
        val data = inventory.copy(songs = inventory.songs + ("c" to missing), selections = listOf(album, partial))
        val filtered = data.rows(DownloadView.PLAYLISTS, "").arrange(DownloadView.PLAYLISTS,
            DeviceOrder.STATUS, DeviceFilter.FAILED)
        assertEquals(listOf(b, a), filtered.single().tracks)
        assertTrue(data.rows(DownloadView.PLAYLISTS, "").arrange(DownloadView.PLAYLISTS,
            DeviceOrder.TITLE, DeviceFilter.READY).isEmpty())
    }

    @Test fun overlappingDownloadsNeedExplicitGroupKeysAndCountOnlyLastReferences() {
        val two = setOf(album.info.key, favorites.info.key)
        val preview = inventory.removal(two)!!
        assertEquals(12_000_000L, preview.bytes)
        assertEquals(1, preview.shared)
        assertEquals(listOf("track:a"), preview.keepers)
        assertEquals(0L, inventory.removal(setOf(album.info.key))!!.bytes)
        assertEquals(18_000_000L, inventory.removal(two + single.info.key)!!.bytes)
        assertNull(inventory.removal(setOf("track:b")))
        assertNull(inventory.removal(setOf("b")))
        assertNull(inventory.removal(emptySet()))
        assertNull(inventory.copy(owner = "other").removal(two))
        assertFalse(preview.complete(inventory))
        assertTrue(preview.complete(Inventory("user", mapOf("a" to a), listOf(single))))
    }
}
