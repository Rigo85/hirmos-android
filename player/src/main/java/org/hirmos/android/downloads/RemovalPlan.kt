package org.hirmos.android.downloads

/** Snapshot of the exact memberships the owner reviewed. Never treat a track reference as
 * permission to remove an album, or count a shared original more than once. */
internal data class RemovalPlan(
    val owner: String,
    val selected: Map<String, Selection>,
    val originals: Map<String, Original>,
    val memberships: Map<String, Set<Selection>>,
) {
    val released = originals.filterKeys { ref -> memberships.getValue(ref).all { it.key in selected } }
    val bytes = released.values.sumOf { if (it.ready) it.bytes else 0L }
    val shared = originals.size - released.size
    val keepers = memberships.values.asSequence().flatten().filter { it.key !in selected }
        .distinctBy { it.key }.map { it.title }.toList()
    val inProgress = originals.values.any {
        it.state == FileState.QUEUED || it.state == FileState.FETCHING ||
            it.state == FileState.PUBLISHING || it.state == FileState.REMOVING
    }

    fun complete(after: Inventory): Boolean =
        after.owner == owner && selected.keys.none(after.byKey::containsKey) &&
            originals.all { (ref, row) -> if (ref in released) ref !in after.songs else after.songs[ref] == row }
}

internal fun Inventory.removal(keys: Set<String>): RemovalPlan? {
    if (keys.isEmpty()) return null
    val selected = keys.associateWith { key -> byKey[key]?.info ?: return null }
    val songsByRef = linkedMapOf<String, Original>()
    for (key in keys) {
        val group = byKey.getValue(key)
        if (group.info.owner != owner || group.songs.isEmpty()) return null
        for (song in group.songs) {
            if (song.owner != owner || songs[song.ref] != song) return null
            songsByRef[song.ref] = song
        }
    }
    val references = mutableMapOf<String, MutableSet<Selection>>()
    for (group in selections) for (song in group.songs) {
        if (song.ref !in songsByRef) continue
        if (group.info.owner != owner || songsByRef[song.ref] != song) return null
        references.getOrPut(song.ref) { linkedSetOf() }.add(group.info)
    }
    return RemovalPlan(owner, selected, songsByRef, references)
}

internal class SelectionChanged : IllegalStateException()
