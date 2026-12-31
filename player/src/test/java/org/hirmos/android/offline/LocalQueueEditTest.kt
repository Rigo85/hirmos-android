package org.hirmos.android.offline

import org.junit.Assert.*
import org.junit.Test

class LocalQueueEditTest {
    private val list = listOf("a", "b", "c", "d", "e", "f")
    private val cursor = LocalCursor("profile", 10, "execution", 1, "b")
    private val normal = LocalOrder(list)

    @Test fun selectedBlockUsesTheVisibleOrderAndTheTargetId() {
        val mixed = LocalOrder(listOf("a", "b", "f", "c", "e", "d"), list, true)
        val moved = mixed.edited(cursor, LocalChange.Move(linkedSetOf("e", "f"), "d"))!!
        assertEquals(listOf("a", "b", "c", "f", "e", "d"), moved.ids)
        assertEquals(moved.ids, moved.base)
        assertEquals(moved.ids, moved.changeShuffle(1, false, moved.ids)!!.ids)
        val tail = normal.edited(cursor, LocalChange.Move(setOf("c", "f"), null))!!
        assertEquals(listOf("a", "b", "d", "e", "c", "f"), tail.ids)
    }

    @Test fun addAndRemoveKeepBothOrdersAndDoNotTouchHistory() {
        val mixed = LocalOrder(listOf("a", "b", "f", "c", "e", "d"), list, true)
        val next = mixed.edited(cursor, LocalChange.Remove(setOf("f", "d")))!!.edited(cursor, LocalChange.Add(listOf("x", "y")))!!
        assertEquals(listOf("a", "b", "c", "e", "x", "y"), next.ids)
        assertEquals(next.ids, next.base)
        assertEquals(listOf("a", "b"), next.edited(cursor, LocalChange.Clear)!!.ids)
        for (invalid in listOf(LocalChange.Remove(setOf("b")), LocalChange.Remove(setOf("a")),
            LocalChange.Move(setOf("c"), "b"), LocalChange.Move(setOf("c"), "c"),
            LocalChange.Move(setOf("q"), null), LocalChange.Add(listOf("a")),
            LocalChange.Add(listOf("x", "x")), LocalChange.Add((1..5000).map { it.toString() }))) {
            assertNull(mixed.edited(cursor, invalid))
        }
        assertNull(mixed.edited(cursor.copy(current = "c"), LocalChange.Clear))
    }

    @Test fun permutationsMaintainPrefixAndOnlyKeepUniqueReadyReferences() {
        for (n in listOf(2, 7, 51, 5000)) {
            val ids = List(n) { "song-$it" }
            for (i in listOf(0, n / 2, n - 1)) {
                val start = LocalOrder(ids).changeShuffle(i, true, ids, kotlin.random.Random(n + i))!!
                val cursor = cursor.copy(index = i, current = start.ids[i])
                val future = start.ids.drop(i + 1)
                val refs = future.filterIndexed { index, _ -> index % 2 == 0 }.toSet()
                for (action in listOf(LocalChange.Remove(refs), LocalChange.Clear, LocalChange.Move(refs, null))) {
                    val next = start.edited(cursor, action) ?: continue
                    assertEquals(start.ids.take(i + 1), next.ids.take(i + 1))
                    assertEquals(next.ids.size, next.ids.distinct().size)
                    assertEquals(next.base.size, next.ids.size)
                    assertEquals(next.base.toSet(), next.ids.toSet())
                }
            }
        }
    }
}
