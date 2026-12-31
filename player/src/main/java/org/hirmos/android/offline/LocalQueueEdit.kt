package org.hirmos.android.offline

internal data class LocalCursor(val owner: String, val revision: Long, val execution: String,
    val index: Int, val current: String)

internal fun LocalView.cursor(index: Int): LocalCursor? {
    if (phase != LocalPhase.LOCAL) return null
    val song = queue.getOrNull(index) ?: return null
    if (inventory?.owner != song.owner || !song.ready) return null
    return LocalCursor(song.owner, revision, executionId ?: return null, index, song.ref)
}

internal sealed interface LocalChange {
    data class Add(val refs: List<String>) : LocalChange
    data class Remove(val refs: Set<String>) : LocalChange
    data class Move(val refs: Set<String>, val before: String?) : LocalChange
    data object Clear : LocalChange
}

internal data class LocalEdit(val cursor: LocalCursor, val change: LocalChange)

/** Only following entries can move. A manual arrangement becomes the base for turning shuffle off. */
internal fun LocalOrder.edited(cursor: LocalCursor, change: LocalChange): LocalOrder? {
    val first = cursor.index + 1
    if (ids.size !in 1..5000 || ids.getOrNull(cursor.index) != cursor.current ||
        ids.size != base.size || ids.toSet().size != ids.size || ids.toSet() != base.toSet()) return null
    val prefix = ids.take(first)
    val future = ids.drop(first)
    val after = future.toHashSet()
    val next = when (change) {
        is LocalChange.Add -> {
            val refs = change.refs
            if (refs.isEmpty() || refs.size > 5000 - ids.size || refs.toSet().size != refs.size ||
                refs.any { it.isBlank() || it.length > 2048 } || ids.toSet().intersect(refs.toSet()).isNotEmpty()) return null
            LocalOrder(ids + refs, base + refs, shuffled)
        }
        is LocalChange.Remove -> {
            if (change.refs.isEmpty() || !after.containsAll(change.refs)) return null
            val kept = ids.filterNot { it in change.refs }
            LocalOrder(kept, base.filterNot { it in change.refs }, shuffled && kept.size > 1)
        }
        is LocalChange.Move -> {
            if (change.refs.isEmpty() || !after.containsAll(change.refs) || change.before != null &&
                (change.before !in after || change.before in change.refs)) return null
            val (moving, rest) = future.partition { it in change.refs }
            val to = change.before?.let(rest::indexOf) ?: rest.size
            val arranged = prefix + rest.take(to) + moving + rest.drop(to)
            if (arranged == ids) return null
            LocalOrder(arranged, arranged, shuffled)
        }
        LocalChange.Clear -> LocalOrder(prefix, base.filterNot { it in after }, shuffled && prefix.size > 1)
    }
    return next.takeUnless { it == this }
}
