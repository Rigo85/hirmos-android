package org.hirmos.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SongIntentTest {
    private val live = CatalogPlayback("disc-a", true, true, null, null, true, true)

    @Test fun theSameFileFromAnyCollectionControlsTheExistingPlayer() {
        for (state in listOf(live, live.copy(playlistItem = "item"), live.copy(transfer = "Reproducir aquí"))) {
            assertEquals(SongIntent.PAUSE, state.intent("disc-a", false))
            assertEquals(SongIntent.RESUME, state.copy(playing = false).intent("disc-a", false))
            assertEquals(SongIntent.SELECT, state.intent("disc-b", false))
            assertEquals(SongIntent.SELECT, state.copy(stopped = true).intent("disc-a", false))
        }
    }

    @Test fun interruptedControlNeverSilentlyRestartsAFileOrClaimsRemoteAudio() {
        val recovering = live.copy(canToggle = false, showToggle = false, transfer = "Recuperar control")
        assertEquals(SongIntent.INSPECT, recovering.intent("disc-a", false))
        assertEquals(SongIntent.PREVIEW, recovering.intent("disc-a", true))
        assertEquals(SongIntent.PAUSE, live.copy(canPlay = false).intent("disc-a", true))
    }
}
