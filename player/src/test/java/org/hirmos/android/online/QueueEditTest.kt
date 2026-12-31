package org.hirmos.android.online

import org.hirmos.android.network.FavoriteSelection
import org.hirmos.android.network.PlaybackSelection
import org.hirmos.android.network.PlaylistSelection
import org.hirmos.android.network.RemoteTrack
import org.junit.Assert.*
import org.junit.Test

class QueueEditTest {
    private val list = "10000000-0000-4000-8000-000000000001"
    private val entries = listOf("past", "current", "p1", "p2", "x", "y").map {
        QueueEntry(it, "track-$it", priority = it == "p1" || it == "p2")
    }
    private val anchor = PlaybackAnchor("current", "play", 2, 1)
    private val state = PlaybackSnapshot("session", 40, 3, entries, anchor, "track-current",
        "playing", "playing", 34_870, "desktop", 20_000, "off", true, null, null)
    private fun valid(op: QueueOperation, now: PlaybackSnapshot = state) = QueueEdit(now.queueBasis, op).matches(now)
    private val free = state.copy(anchor = PlaybackAnchor(null, null, 3, 0), track = null,
        status = "stopped", owner = null, pastCount = 2)

    @Test fun heartbeatCanChangeProgressWithoutRebasingAnEdit() {
        val tap = QueueEdit(state.queueBasis, QueueOperation.Clear)
        assertTrue(tap.matches(state.copy(revision = 42, position = 95_050, expiresAt = 31_000)))
        listOf(state.copy(session = "other"), state.copy(queueRevision = 4), state.copy(owner = "phone"),
            state.copy(anchor = anchor.copy(epoch = 3)), state.copy(anchor = anchor.copy(instance = "new")),
            state.copy(anchor = anchor.copy(item = "x")), state.copy(anchor = anchor.copy(attempt = 2)),
            state.copy(status = "paused"), state.copy(status = "stopped")).forEach { assertFalse(tap.matches(it)) }
    }

    @Test fun noImplicitPlaybackOfHistoryAfterTheCurrentTrackIsRemoved() {
        assertNull(state.prepared)
        assertEquals(2, free.upcomingStart)
        assertEquals("p1", free.prepared?.id)
        val history = free.copy(pastCount = entries.size)
        assertNull(history.prepared)
        assertFalse(valid(QueueOperation.Clear, history))
        assertTrue(valid(QueueOperation.Remove(listOf("y")), history))
        assertFalse(valid(QueueOperation.Move(listOf("past"), null, false), free))
        assertEquals("p1", free.moveNext(setOf("y")).before)
        assertNull(free.copy(queue = emptyList(), pastCount = 0).prepared)
    }

    @Test fun moveNextSkipsTheSelectedPrefixAndNeverLosesIds() {
        val order = linkedSetOf("y", "p1")
        val action = state.moveNext(order)
        assertEquals("p2", action.before)
        assertTrue(action.priority)
        assertTrue(valid(action))
        assertEquals(order, action.items.toSet())
        assertNull(state.moveNext(setOf("p1", "p2", "x", "y")).before)
        assertTrue(valid(QueueOperation.Move(listOf("p1"), null, false)))
    }

    @Test fun illegalMovesCannotBeTurnedIntoAnAppend() {
        for (id in listOf("past", "current", "gone")) {
            assertFalse(valid(QueueOperation.Move(listOf(id), null, false)))
            assertFalse(valid(QueueOperation.Move(listOf("p2"), id, true)))
        }
        assertFalse(valid(QueueOperation.Move(listOf("p2"), "p2", true)))
        assertFalse(valid(QueueOperation.Move(listOf("p2", "p2"), null, false)))
        assertFalse(valid(QueueOperation.Move(emptyList(), "p2", false)))
    }

    @Test fun currentRemovalIsAlwaysSeparateAndUndoUsesTheSpecificReceipt() {
        assertFalse(valid(QueueOperation.Remove(listOf("current", "x"))))
        assertFalse(valid(QueueOperation.Remove(listOf("gone"))))
        assertFalse(valid(QueueOperation.Remove(listOf("p2", "p2"))))
        assertTrue(valid(QueueOperation.Remove(listOf("current"))))
        assertTrue(valid(QueueOperation.Remove(listOf("past"))))
        assertFalse(valid(QueueOperation.Undo("gone")))
        val receipt = free.copy(queue = emptyList(), pastCount = 0, undo = QueueUndo("undo", 4000))
        assertTrue(valid(QueueOperation.Undo("undo"), receipt))
        assertFalse(valid(QueueOperation.Undo("old"), receipt))
    }

    @Test fun rejectedReferencesAndLargeSelectionsAreNeverTruncated() {
        fun add(refs: List<String>) = valid(QueueOperation.Add(refs, Placement.END))
        assertFalse(add(emptyList()))
        assertFalse(add(listOf("a", "")))
        assertFalse(add(listOf("invalid/ref")))
        assertFalse(add(listOf("a".repeat(2049))))
        val full = List(5000) { "track-$it" }
        assertTrue(add(full))
        assertFalse(add(full + "track-5000"))
        assertTrue(add(listOf(entries.first().track, entries.first().track))) // Server filters before checking capacity.
    }

    @Test fun binderReceivesOnlyOneUseTokensScopedToTheAccount() {
        val inbox = QueueInbox()
        val edit = QueueEdit(state.queueBasis, QueueOperation.Add(List(5000) { "track-$it" }, Placement.QUEUE))
        val first = inbox.offer("a", edit)!!
        assertNull(inbox.offer("a", edit))
        assertNull(inbox.take(first, "b"))
        assertNull(inbox.take(first, "a"))
        val next = inbox.offer("a", edit)!!
        assertNotEquals(first, next)
        inbox.discard(first)
        assertNull(inbox.take(first, "a"))
        assertSame(edit, inbox.take(next, "a"))
        assertNull(inbox.take(next, "a"))
        val final = inbox.offer("a", edit)!!
        inbox.clear()
        assertNull(inbox.take(final, "a"))
    }

    @Test fun groupOperationsUseIdsAndTheWholePlaylistRevisionRegardlessOfFilter() {
        val a = RemoteTrack("a", "Same title", "Artist", 10_000)
        val b = a.copy(id = "b")
        val album = PlaybackSelection("album", "one", listOf(b, a), 1)
        assertEquals(QueueOperation.Add(listOf("b", "a"), Placement.QUEUE), album.asAddition())
        val playlist = PlaylistSelection(list, 7, list, true)
        assertEquals(QueueOperation.Playlist(list, 7, Placement.QUEUE), playlist.asAddition())
        assertTrue(valid(playlist.asAddition()!!))
        assertFalse(valid(QueueOperation.Playlist("invalid", 1, Placement.END)))
        assertFalse(valid(QueueOperation.Playlist(list, -1, Placement.END)))
        assertNull(FavoriteSelection(false, "a").asAddition())
    }
}
