package org.hirmos.android.online

import org.hirmos.android.network.RemoteTrack
import org.junit.Assert.*
import org.junit.Test

class LastSongTest {
    private val anchor = PlaybackAnchor("item", "instance", 2, 0)
    private val song = RemoteTrack("track", "One", "Band", 190000, "Album", "album", artistId = "artist")
    private val snapshot = PlaybackSnapshot("session", 9, 2, listOf(QueueEntry("item", "track")),
        anchor, song.id, "playing", "playing", 25300, "desktop", 50000, "off", false, null, null)
    private val live = OnlinePlaybackState(active = true, connected = true, snapshot = snapshot, positionMs = 26500,
        remote = RemoteTarget("session", anchor))
    private val previous = lastSong("owner", null, live, live.songKey("owner")!! to song)!!

    @Test fun losesControlAndFreezesTheDisplayedPositionThroughReconnection() {
        val lost = live.copy(connected = false, remote = null, positionMs = 25300)
        val frozen = lastSong("owner", previous, lost)
        assertEquals(previous, frozen)
        assertTrue(frozen!!.remote)
        assertEquals(previous, lastSong("owner", frozen, OnlinePlaybackState(active = true, connecting = true)))
        assertNull(lastSong("other", previous, OnlinePlaybackState()))
        assertNull(lastSong("owner", previous, live.copy(snapshot = snapshot.copy(revision = 10, track = null))))
    }

    @Test fun delayedPreviewAndOlderRevisionNeverOverwriteANewerOccurrence() {
        val next = live.copy(snapshot = snapshot.copy(revision = 10, anchor = anchor.copy(instance = "second")))
        val changed = lastSong("owner", previous, next, previous.key to song)!!
        assertNull(changed.track)
        assertEquals(changed, lastSong("owner", changed, live, previous.key to song))
        assertNull(lastSong("owner", previous, next, saved = song.copy(id = "different"))!!.track)
        assertEquals(song, lastSong("owner", previous, next, saved = song)!!.track)
        assertNull(lastSong("owner", previous, next.copy(snapshot = snapshot.copy(session = "new")), previous.key to song)!!.track)
    }

    @Test fun delayedInventoryCanCompleteOnlyTheSameUnreadLabel() {
        val pending = lastSong("owner", null, live)!!
        val lost = OnlinePlaybackState(active = true)
        assertNull(pending.track)
        assertEquals(previous, lastSong("owner", pending, lost, saved = song))
        assertEquals(pending, lastSong("owner", pending, lost, saved = song.copy(id = "other")))
        assertNull(lastSong("other", pending, lost, saved = song))
        assertNull(lastSong("owner", pending, lost.copy(connected = true), saved = song))
    }

    @Test fun pausedLeaseCannotDisableTheOfflinePlayAction() {
        val paused = live.copy(connected = false, remote = null, ownsAudio = true, snapshot = snapshot.copy(status = "paused"))
        assertFalse(paused.canToggle)
        assertTrue(paused.showSavedAction)
        assertFalse(paused.copy(connected = true).showSavedAction)
        assertFalse(paused.copy(playing = true).showSavedAction)
        assertFalse(paused.copy(snapshot = snapshot).showSavedAction)
        assertTrue(live.copy(connected = false, remote = null).showSavedAction)
    }

    @Test fun audioStillOwnedLocallyCanReportAnUpdatedPosition() {
        val state = live.copy(connected = false, ownsAudio = true, remote = null, positionMs = 28200)
        val label = lastSong("owner", previous, state)!!
        assertEquals(28200L, label.position)
        assertFalse(label.remote)
    }
}
