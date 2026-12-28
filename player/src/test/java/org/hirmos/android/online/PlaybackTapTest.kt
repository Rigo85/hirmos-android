package org.hirmos.android.online

import org.hirmos.android.ui.transferLabel
import org.junit.Assert.*
import org.junit.Test

class PlaybackTapTest {
    private val anchor = PlaybackAnchor("item", "instance", 8, 1)
    private val paused = PlaybackSnapshot("session", 15, 2, listOf(QueueEntry("item", "song")),
        anchor, "song", "paused", "paused", 58_660L, null, null, "off", false, null, null)
    private val view = OnlinePlaybackState(active = true, connected = true, snapshot = paused)

    @Test fun freePauseHasJustPlayAndNoTransportOrTransfer() {
        // After expiry the render phase can still be that of the last heartbeat.
        for (phase in listOf("playing", "paused", "unknown", "buffering")) {
            val state = view.copy(snapshot = paused.copy(phase = phase))
            assertTrue(state.canToggle && state.showToggle && state.canResumeHere)
            assertFalse(state.hasPlayer || state.canControl || state.wantsPlay)
            assertNull(state.transferLabel())
            assertEquals(Output.FREE, state.tap("user")?.output)
        }
        assertFalse(view.copy(busy = true).canToggle)
        assertNull(view.tap(null))
    }

    @Test fun onlyAnAuthoritativeSelectionWithoutErrorsCanResumeOnThisPhone() {
        for (snapshot in listOf(null, paused.copy(owner = "old"), paused.copy(expiresAt = 1),
            paused.copy(phase = "awaiting_interaction"), paused.copy(phase = "error"),
            paused.copy(phase = "blocked"), paused.copy(failureCode = "locked"),
            paused.copy(status = "playing"), paused.copy(status = "stopped"),
            paused.copy(track = null), paused.copy(anchor = anchor.copy(item = null)),
            paused.copy(anchor = anchor.copy(instance = null)))) {
            val state = view.copy(snapshot = snapshot)
            assertFalse(state.canToggle || state.canResumeHere)
            assertNotEquals(Output.FREE, state.tap("user")?.output)
        }
        assertNull(view.copy(connected = false).tap("user"))
        val prior = view.copy(snapshot = paused.copy(owner = "phone", expiresAt = 10))
        assertEquals("Recuperar control", prior.copy(recoverableLease = true).transferLabel())
        assertEquals("Actualizar estado", prior.transferLabel())
    }

    @Test fun destinationAndOccurrenceAreStableAcrossHeartbeatsButNotTransfers() {
        val remote = view.copy(snapshot = paused.copy(owner = "desktop", expiresAt = 7),
            remote = RemoteTarget("session", anchor))
        assertEquals("Traer aquí en pausa", remote.transferLabel())
        assertTrue(remote.canToggle && remote.canControl && !remote.canResumeHere)
        val active = remote.copy(snapshot = remote.snapshot!!.copy(status = "playing"))
        assertEquals("Reproducir aquí", active.transferLabel())
        assertEquals(active.tap("user"), active.copy(snapshot = active.snapshot!!.copy(
            revision = 20, position = 67_000L, expiresAt = 99)).tap("user"))
        assertNotEquals(view.tap("user"), remote.tap("user"))
        assertNotEquals(view.tap("user"), view.tap("other"))
        assertNotEquals(view.tap("user"), view.copy(snapshot = paused.copy(position = 0)).tap("user"))
        assertNotEquals(view.tap("user"), view.copy(snapshot = paused.copy(anchor = anchor.copy(attempt = 2))).tap("user"))
    }
}
