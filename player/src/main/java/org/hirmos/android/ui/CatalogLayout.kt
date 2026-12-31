package org.hirmos.android.ui

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize

internal data class GenreLayout(val positions: List<IntOffset>, val height: Int)

/** Keep catalog order. A wrapped label can increase its row, never displace its neighbours vertically. */
internal fun genreLayout(sizes: List<IntSize>, width: Int, horizontalGap: Int, verticalGap: Int): GenreLayout {
    val positions = ArrayList<IntOffset>(sizes.size)
    var y = 0
    while (positions.size < sizes.size) {
        val start = positions.size
        var end = start
        var rowHeight = 0
        var used = 0
        while (end < sizes.size) {
            val item = sizes[end]
            if (end > start && used + item.width > width) break
            rowHeight = maxOf(rowHeight, item.height)
            used += item.width + horizontalGap
            end++
        }
        if (start > 0) y += verticalGap
        var x = 0
        for (i in start until end) {
            positions.add(IntOffset(x, y + (rowHeight - sizes[i].height) / 2))
            x += sizes[i].width + horizontalGap
        }
        y += rowHeight
    }
    return GenreLayout(positions, y)
}

/** Moving the tags below a large portrait may cost more height even if it saves a row. */
internal fun genresBelow(art: Int, copy: Int, gap: Int, beside: Int, below: Int): Boolean =
    maxOf(art, copy) + gap + below < maxOf(art, copy + gap + beside)

/** Keep destinations in order, and split only if their real labels and touch targets cannot fit. */
internal fun navigationRows(width: Int, desired: List<Int>, minimum: Int): List<List<Int>> {
    val needs = desired.map { maxOf(it, minimum) }
    if (needs.size < 4 || needs.sum() <= width) return listOf(navigationWidths(width, needs, minimum))
    val split = (2..(needs.size - 2)).minBy { maxOf(needs.take(it).sum(), needs.drop(it).sum()) }
    return listOf(needs.take(split), needs.drop(split)).map { navigationWidths(width, it, minimum) }
}

/** Give every tab its touch target, then distribute scarce pixels in proportion to label needs. */
internal fun navigationWidths(width: Int, desired: List<Int>, minimum: Int): List<Int> {
    if (desired.isEmpty()) return emptyList()
    val base = minOf(minimum, width / desired.size)
    val available = width - base * desired.size
    val needs = desired.map { (it - base).coerceAtLeast(0) }
    val total = needs.sum()
    var used = 0
    var sum = 0
    return needs.mapIndexed { index, extra ->
        sum += extra
        val end = if (total > available) (sum.toLong() * available / total).toInt()
            else sum + (available - total) * (index + 1) / needs.size
        val share = end - used
        used = end
        base + share
    }
}

/** Null places the credits on separate lines. Never compress a target to force a pair. */
internal fun creditSplit(available: Int, minimum: Int, artist: Int, album: Int, mini: Boolean,
    artistWord: Int = minimum, albumWord: Int = minimum, fits: (Int, Int) -> Boolean): Int? {
    if (available < minimum * 2) return null
    val left = maxOf(artist, minimum)
    val right = maxOf(album, minimum)
    if (left + right <= available) return left
    val half = available / 2
    if (mini) return minOf(left, maxOf(half, available - right))
    // Respect the unbreakable portions of both labels. Shrinking “Queensrÿche”
    // into two fragments to leave more room for an edition is worse than stacking.
    val low = maxOf(minimum, artistWord)
    val high = available - maxOf(minimum, albumWord)
    if (low > high) return null
    val preferred = left.coerceIn(low, high)
    if (fits(preferred, available - preferred)) return preferred
    val balanced = (available.toLong() * left / (left + right)).toInt().coerceIn(low, high)
    if (balanced != preferred && fits(balanced, available - balanced)) return balanced
    val other = (available - right).coerceIn(low, high)
    return other.takeIf { it != preferred && it != balanced && fits(it, available - it) }
}
