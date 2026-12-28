package org.hirmos.android.offline

import kotlin.random.Random

/** A single delivery order for Media3, the queue panel, notification controls and recovery. */
internal data class LocalOrder(
    val ids: List<String>,
    val base: List<String> = ids,
    val shuffled: Boolean = false,
) {
    /** Keep the played prefix, including the current item. Never draw again on Next or restore. */
    fun changeShuffle(index: Int, enabled: Boolean, selection: List<String>,
        random: Random = Random.Default): LocalOrder? {
        if (index !in ids.indices || selection.size !in 2..5000) return null
        val requested = selection.toSet()
        if (requested.size != selection.size) return null
        // "Last song" enters Downloads with just that item. Only an explicit action on the
        // containing selection may extend it. Never steal a different album's active queue.
        val source = when {
            ids.size == 1 && enabled && ids.first() in requested -> selection
            ids.size == selection.size && ids.all { it in requested } -> base
            else -> return null
        }
        if (shuffled == enabled) return this
        val history = ids.take(index + 1)
        val played = history.toHashSet()
        val remaining = source.filterNot { it in played }
        return LocalOrder(history + if (enabled) remaining.shuffled(random) else remaining, source, enabled)
    }

    /** Drop missing originals from both orders. A v1 queue has no separate base. */
    fun available(ready: (String) -> Boolean): LocalOrder {
        val kept = ids.distinct().take(5000).filter(ready)
        val pending = kept.toMutableSet()
        val original = base.filter { pending.remove(it) }
        return LocalOrder(kept, if (pending.isEmpty()) original else kept, shuffled && kept.size > 1)
    }

    companion object {
        /** An explicit row wins over the random initial item. */
        fun start(ids: List<String>, selected: Int?, shuffled: Boolean, random: Random = Random.Default): LocalOrder {
            if (!shuffled || ids.size < 2) return LocalOrder(ids)
            val first = selected?.let { ids[it] }
            val order = if (first == null) ids.shuffled(random)
                else listOf(first) + ids.filterNot { it == first }.shuffled(random)
            return LocalOrder(order, ids, true)
        }
    }
}
