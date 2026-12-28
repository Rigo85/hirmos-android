package org.hirmos.android.offline

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class LocalOrderTest {
    private val tracks = List(14) { "song-$it" }

    @Test fun changeModeKeepsHistoryAndRestoresOnlyUnplayedItemsAfterAdvancing() {
        val original = LocalOrder(tracks)
        for (index in tracks.indices) repeat(25) { seed ->
            val mixed = original.changeShuffle(index, true, tracks, Random(seed))!!
            assertTrue(mixed.shuffled)
            assertEquals(tracks.take(index + 1), mixed.ids.take(index + 1))
            assertEquals(tracks, mixed.base)
            assertEquals(tracks.size, mixed.ids.size)
            assertEquals(tracks.toSet(), mixed.ids.toSet())
            assertSame(mixed, mixed.changeShuffle(index, true, tracks))
            val advanced = (index + 3).coerceAtMost(tracks.lastIndex)
            val played = mixed.ids.take(advanced + 1)
            // Toggling from the queue panel supplies the displayed permutation, not the base.
            val normal = mixed.changeShuffle(advanced, false, mixed.ids)!!
            assertFalse(normal.shuffled)
            assertEquals(played + tracks.filterNot { it in played }, normal.ids)
            assertSame(normal, normal.changeShuffle(advanced, false, tracks))
            assertEquals(played, normal.changeShuffle(advanced, true, tracks)!!.ids.take(advanced + 1))
        }
    }

    @Test fun lastSongExtendsOnlyOnExplicitShuffleOfAContainingList() {
        val current = tracks[5]
        val single = LocalOrder(listOf(current))
        assertNull(single.changeShuffle(0, true, tracks - current))
        assertNull(single.changeShuffle(0, false, tracks))
        val mixed = single.changeShuffle(0, true, tracks, Random(13))!!
        assertEquals(current, mixed.ids.first())
        assertEquals(tracks.toSet(), mixed.ids.toSet())
        assertEquals(listOf(current) + (tracks - current), mixed.changeShuffle(0, false, tracks)!!.ids)
    }

    @Test fun refusesUnrelatedDuplicateEmptyOversizeAndInvalidChoices() {
        val order = LocalOrder(tracks)
        assertNull(order.changeShuffle(-1, true, tracks))
        assertNull(order.changeShuffle(tracks.size, true, tracks))
        assertNull(order.changeShuffle(0, true, tracks.dropLast(1) + "another"))
        assertNull(order.changeShuffle(0, true, tracks.drop(1)))
        assertNull(order.changeShuffle(0, true, tracks + tracks[0]))
        assertNull(order.changeShuffle(0, true, emptyList()))
        assertNull(LocalOrder(listOf("0")).changeShuffle(0, true, List(5001) { it.toString() }))
    }

    @Test fun newSelectionUsesItsOwnModeAndHonorsAnExplicitStartingRow() {
        val first = LocalOrder.start(tracks, 7, true, Random(42))
        assertEquals(tracks[7], first.ids.first())
        assertEquals(tracks.size, first.ids.size)
        assertEquals(tracks.toSet(), first.ids.toSet())
        val starts = (0..50).map { LocalOrder.start(tracks, null, true, Random(it)).ids.first() }
        assertTrue(starts.distinct().size > 1)
        assertEquals(LocalOrder(tracks), LocalOrder.start(tracks, null, false))
        assertFalse(LocalOrder.start(tracks.take(1), null, true).shuffled)
    }

    @Test fun restoreFiltersMissingCopiesInBothOrdersWithoutDrawingAgain() {
        val mixed = LocalOrder.start(tracks, null, true, Random(75))
        assertEquals(mixed, mixed.available { true })
        val missing = setOf(tracks[6], tracks.last())
        val kept = mixed.available { it !in missing }
        assertEquals(mixed.ids - missing, kept.ids)
        assertEquals(tracks - missing, kept.base)
        assertTrue(kept.shuffled)
        assertFalse(kept.available { it == tracks[3] }.shuffled)
        assertEquals(LocalOrder(emptyList()), kept.available { false })
    }

    @Test fun fullQueueRetainsEveryEntryAcrossSeveralChanges() {
        val full = List(5000) { it.toString() }
        var order = LocalOrder(full)
        for (n in 1..8) {
            val prefix = order.ids.take(n * 500 + 1)
            order = order.changeShuffle(n * 500, n % 2 == 1, full, Random(n))!!
            assertEquals(prefix, order.ids.take(prefix.size))
            assertEquals(5000, order.ids.distinct().size)
        }
    }
}
