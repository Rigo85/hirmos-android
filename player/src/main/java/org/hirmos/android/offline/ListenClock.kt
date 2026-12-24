package org.hirmos.android.offline

import java.util.UUID
import kotlin.math.abs

/** A play survives pause and process recovery. New occurrences and repeat loops start a new play. */
internal data class Execution(val ref: String, val id: String = UUID.randomUUID().toString(), val startedAt: Long? = null)
internal data class Heard(val id: String, val executionId: String, val reference: String, val startedAt: Long,
    val at: Long, val heardMs: Long)

/** No Android, storage or network dependency. Positions on opposite sides of a seek are never subtracted. */
internal class ListenClock {
    private data class Point(val position: Long, val monotonic: Long, val wall: Long)
    private var anchor: Point? = null
    var execution: Execution? = null
        private set

    fun select(value: Execution?) {
        execution = value
        anchor = null
    }

    fun resetPosition() { anchor = null }

    fun sample(positionMs: Long, playing: Boolean, monotonic: Long, wall: Long): List<Heard> {
        val previous = anchor
        anchor = if (playing && positionMs >= 0) Point(positionMs, monotonic, wall) else null
        val current = execution ?: return emptyList()
        if (previous == null || positionMs < 0) return emptyList()
        val elapsed = monotonic - previous.monotonic
        val position = positionMs - previous.position
        val delta = wall - previous.wall
        if (elapsed !in 1..DAY || delta <= 0 || abs(delta - elapsed) > 1000 || position !in 1..(elapsed + 1000))
            return emptyList()
        var cursor = wall - minOf(position, elapsed, delta)
        val first = current.startedAt ?: cursor
        if (first < 946684800000L || cursor < first) return emptyList()
        if (current.startedAt == null) execution = current.copy(startedAt = first)
        return buildList {
            while (cursor < wall) {
                val midnight = (cursor / DAY + 1) * DAY
                val end = minOf(cursor + 60_000, midnight, wall)
                add(Heard(UUID.randomUUID().toString(), current.id, current.ref, first,
                    if (end == midnight) end - 1 else end, end - cursor))
                cursor = end
            }
        }
    }
    private companion object { const val DAY = 86_400_000L }
}
