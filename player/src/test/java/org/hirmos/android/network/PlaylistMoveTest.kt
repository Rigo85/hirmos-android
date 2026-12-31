package org.hirmos.android.network

import org.junit.Assert.*
import org.junit.Test

class PlaylistMoveTest {
    private val tracks = listOf("a", "b", "c", "d", "e")

    @Test fun preserveListOrderNotTapOrderAndRejectSelfOrNoOp() {
        val ids = linkedSetOf("d", "b")
        assertEquals(listOf("b", "d"), playlistMove(tracks, true, ids, "a", false)!!.ids.toList())
        assertEquals("a", playlistMove(tracks, true, ids, "a", false)!!.before)
        assertNull(playlistMove(tracks, true, ids, "d", true))
        assertNull(playlistMove(tracks, true, ids, "b", false))
        assertNull(playlistMove(tracks, true, setOf("b", "c"), "a", true))
        assertNull(playlistMove(tracks, true, ids, "removed", true))
        assertNull(playlistMove(tracks, true, setOf("removed"), "a", false))
        assertNull(playlistMove(tracks, true, emptySet(), "a", false))
    }

    @Test fun endOfLoadedPageIsNotEndOfPlaylist() {
        val ids = setOf("a")
        assertNull(playlistMove(tracks, false, ids, "e", true))
        assertEquals("e", playlistMove(tracks, false, ids, "e", false)!!.before)
        assertEquals(PlaylistMove(ids, null), playlistMove(tracks, true, ids, "e", true))
        assertNull(playlistMove(tracks, false, setOf("a", "e"), "d", true))
    }

    @Test fun everyLegalGapProducesTheExpectedReordering() {
        for (bits in 1 until (1 shl tracks.size)) for ((index, row) in tracks.withIndex()) {
            val ids = tracks.filterIndexed { i, _ -> bits and (1 shl i) != 0 }.toSet()
            if (row in ids) continue
            for (after in listOf(false, true)) {
                val gap = index + if (after) 1 else 0
                val expected = (tracks.take(gap) - ids) + ids + (tracks.drop(gap) - ids)
                val move = playlistMove(tracks, true, ids, row, after)
                if (expected == tracks) assertNull(move) else {
                    val result = (tracks - ids).toMutableList()
                    val before = move!!.before
                    result.addAll(if (before == null) result.size else result.indexOf(before), move.ids)
                    assertEquals(expected, result)
                }
            }
        }
    }
}
