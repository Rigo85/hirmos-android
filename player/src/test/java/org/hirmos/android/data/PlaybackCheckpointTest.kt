package org.hirmos.android.data

import org.junit.Assert.*
import org.junit.Test

class PlaybackCheckpointTest {
    @Test fun missingOrForeignCatalogEntryCannotRestoreAnArbitraryResource() {
        assertEquals(PlaybackCheckpoint(), normalizeCheckpoint(null))
        assertEquals(PlaybackCheckpoint(), normalizeCheckpoint(PlaybackCheckpoint(mediaId = "https://example.test/audio", positionMs = 8000)))
    }
    @Test fun malformedSavedPositionAndRepeatAreConstrained() {
        assertEquals(0L, normalizeCheckpoint(PlaybackCheckpoint(positionMs = -5)).positionMs)
        assertEquals(0L, normalizeCheckpoint(PlaybackCheckpoint(positionMs = Long.MAX_VALUE)).positionMs)
        assertEquals(0L, normalizeCheckpoint(PlaybackCheckpoint(positionMs = 18_000)).positionMs)
        assertEquals(0, normalizeCheckpoint(PlaybackCheckpoint(repeatMode = 100)).repeatMode)
    }
    @Test fun validPauseIsPreservedWithoutPersistingAutoplay() {
        val saved = PlaybackCheckpoint(mediaId = "signal-b", positionMs = 9876, repeatMode = 1)
        assertEquals(saved, normalizeCheckpoint(saved))
    }
}
