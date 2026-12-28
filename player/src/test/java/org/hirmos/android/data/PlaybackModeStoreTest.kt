package org.hirmos.android.data

import org.junit.Assert.*
import org.junit.Test

class PlaybackModeStoreTest {
    @Test fun newInstallAndRetiredModeStartWithoutLocalAudio() {
        for (marker in listOf(null, "lab")) {
            val mode = PlaybackModeStore.decode(marker)
            assertFalse(mode.online)
            assertNull(mode.owner)
        }
    }

    @Test fun realModesKeepTheirScope() {
        val owner = "ab".repeat(32)
        assertEquals(PlaybackModeStore.Mode(online = true), PlaybackModeStore.decode("online"))
        assertEquals(PlaybackModeStore.Mode(owner = owner), PlaybackModeStore.decode("offline/$owner"))
    }

    @Test fun corruptProfilesNeverFallThroughToAnotherAccount() {
        for (marker in listOf("", "offline/", "offline/guest", "online/abc", "lab/abc", "offline/" + "a".repeat(65))) {
            assertTrue(runCatching { PlaybackModeStore.decode(marker) }.isFailure)
        }
    }
}
