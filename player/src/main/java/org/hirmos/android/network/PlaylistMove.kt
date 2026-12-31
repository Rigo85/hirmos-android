package org.hirmos.android.network

/** The pointer targets an insertion gap. Page boundaries and duplicate track references are not gaps. */
internal data class PlaylistMove(val ids: Set<String>, val before: String?)

internal fun playlistMove(loaded: List<String>, complete: Boolean, chosen: Set<String>,
    row: String, after: Boolean): PlaylistMove? {
    if (chosen.isEmpty() || row in chosen) return null
    val index = loaded.indexOf(row)
    if (index < 0) return null
    val gap = index + if (after) 1 else 0
    if (!complete && gap == loaded.size) return null
    val ordered = linkedSetOf<String>()
    val rest = ArrayList<String>(loaded.size)
    var insertion = 0
    for ((position, id) in loaded.withIndex()) {
        if (id in chosen) ordered.add(id)
        else {
            if (position < gap) insertion++
            rest.add(id)
        }
    }
    if (chosen != ordered || (!complete && insertion == rest.size)) return null
    val before = rest.getOrNull(insertion)
    rest.addAll(insertion, ordered)
    if (rest == loaded) return null
    return PlaylistMove(ordered, before)
}

internal fun PlaylistPage.drag(chosen: Set<String>, row: String, after: Boolean): PlaylistMove? {
    if (query.isNotEmpty() || entries.withIndex().any { (index, entry) -> entry.ordinal != index }) return null
    return playlistMove(entries.map { it.id }, nextOffset == null && entries.size == summary.count, chosen, row, after)
}
