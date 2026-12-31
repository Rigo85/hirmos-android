package org.hirmos.android.ui

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.*
import org.junit.Test

class CatalogLayoutTest {
    @Test fun tagsKeepOrderAndCenterOnTheTallestItemInEachRow() {
        val sizes = listOf(IntSize(48, 48), IntSize(56, 66), IntSize(70, 48), IntSize(48, 48))
        val layout = genreLayout(sizes, 120, horizontalGap = 2, verticalGap = 0)
        assertEquals(listOf(IntOffset(0, 9), IntOffset(50, 0), IntOffset(0, 66), IntOffset(72, 66)), layout.positions)
        assertEquals(114, layout.height)
        assertEquals(162, genreLayout(sizes, 119, 2, 0).height)
    }

    @Test fun keepWholeNamesWhenSplittingCredits() {
        assertNull(creditSplit(160, 48, 75, 240, false, 75, 90) { _, _ -> error("No split fits") })
        assertEquals(75, creditSplit(180, 48, 75, 240, false, 75, 90) { a, b -> a >= 75 && b >= 90 })
        assertEquals(110, creditSplit(200, 48, 170, 205, false, 66, 90) { a, _ -> a >= 110 })
        assertNull(creditSplit(212, 48, 76, 289, false, 76, 65) { a, _ -> a < 76 })
    }

    @Test fun informationalRowsShareOneGapWithNoOuterMargins() {
        assertEquals(GenreLayout(emptyList(), 0), genreLayout(emptyList(), 90, 2, 6))
        val layout = genreLayout(List(3) { IntSize(44, 34) }, 90, 2, 6)
        assertEquals(listOf(IntOffset.Zero, IntOffset(46, 0), IntOffset(0, 40)), layout.positions)
        assertEquals(74, layout.height)
    }

    @Test fun fewerRowsDoNotAlwaysMeanAShorterHeading() {
        assertFalse(genresBelow(180, 81, 5, 96, 48))
        assertFalse(genresBelow(114, 69, 5, 96, 96))
        assertTrue(genresBelow(98, 69, 5, 144, 96))
    }

    @Test fun mixedWidthsKeepEveryTouchRectangleWithinItsRow() {
        val sizes = listOf(IntSize(48, 48), IntSize(48, 48), IntSize(74, 48), IntSize(49, 48), IntSize(67, 48))
        for (width in 74..480) {
            val (offsets, height) = genreLayout(sizes, width, 2, 0)
            assertEquals(sizes.size, offsets.size)
            for ((index, p) in offsets.withIndex()) {
                assertTrue(p.x >= 0 && p.x + sizes[index].width <= width)
                assertTrue(p.y >= 0 && p.y + sizes[index].height <= height)
                if (index > 0) {
                    val last = offsets[index - 1]
                    if (last.y == p.y) assertEquals(last.x + sizes[index - 1].width + 2, p.x)
                    else assertTrue(p.x == 0 && last.y + sizes[index - 1].height <= p.y)
                }
            }
        }
    }

    @Test fun navigationWrapsOnlyWhenNecessaryAndKeepsNamesAndOrder() {
        val widths = listOf(54, 68, 106, 99, 44)
        assertEquals(1, navigationRows(375, widths, 48).size)
        for (w in 240..374) {
            val rows = navigationRows(w, widths, 48)
            assertEquals(listOf(3, 2), rows.map { it.size })
            assertTrue(rows.all { it.sum() == w })
            rows.flatten().forEachIndexed { i, size -> assertTrue(size >= maxOf(48, widths[i])) }
        }
        assertEquals(listOf(2, 2), navigationRows(300, widths.take(4), 48).map { it.size })
    }

    @Test fun navigationUsesAllPixelsAndPrioritizesLongLabels() {
        for (labels in listOf(listOf(49, 55, 86, 78), listOf(49, 55, 86, 78, 40))) {
            for (width in 240..800) {
                val sizes = navigationWidths(width, labels, 48)
                assertEquals(width, sizes.sum())
                assertTrue(sizes.all { it >= 48 })
                if (labels.sumOf { maxOf(48, it) } <= width) {
                    assertTrue(sizes.indices.all { sizes[it] >= labels[it] })
                }
            }
        }
        assertEquals(listOf(80, 80, 81), navigationWidths(241, listOf(32, 28, 31), 48))
        assertEquals(133, navigationWidths(133, listOf(55, 70, 40), 48).sum())
    }

    @Test fun creditsShareSpaceOnlyIfBothDestinationsFit() {
        assertEquals(64, creditSplit(180, 48, 64, 110, false) { _, _ -> error("Fits on one line") })
        assertEquals(64, creditSplit(156, 48, 64, 161, false) { a, b -> a == 64 && b == 92 })
        assertEquals(80, creditSplit(160, 48, 120, 120, false) { a, b -> a == 80 && b == 80 })
        assertNull(creditSplit(160, 48, 120, 300, false) { _, _ -> false })
        assertNull(creditSplit(95, 48, 15, 15, true) { _, _ -> true })
    }

    @Test fun creditTargetsStayDisjointAtDifferentDensitiesAndTextSizes() {
        for (minimum in listOf(48, 96, 156)) for (space in 0..960 step 3) {
            for (a in listOf(10, 55, 275, 1001)) for (b in listOf(12, 68, 379, 1106)) {
                for (bar in listOf(true, false)) {
                    val split = creditSplit(space, minimum, a, b, bar) { x, y ->
                        assertTrue(x >= minimum && y >= minimum && x + y == space)
                        x * 2 >= a && y * 2 >= b
                    }
                    if (space < 2 * minimum) assertNull(split)
                    else if (bar) assertNotNull(split)
                    if (split != null) assertTrue(split in minimum..(space - minimum))
                }
            }
        }
    }
}
