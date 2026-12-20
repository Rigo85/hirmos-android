package org.hirmos.android.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "lab_checkpoint")
data class PlaybackCheckpoint(
    @PrimaryKey val id: Int = 1,
    val mediaId: String = "signal-a",
    val positionMs: Long = 0,
    val repeatMode: Int = 0,
)

/** Validate even persisted input. This fixed catalog belongs only to the technical lab. */
fun normalizeCheckpoint(value: PlaybackCheckpoint?): PlaybackCheckpoint {
    if (value == null || value.mediaId !in listOf("signal-a", "signal-b")) return PlaybackCheckpoint()
    // An already completed item must be playable again after a cold process start.
    val position = value.positionMs.coerceAtLeast(0).takeIf { it < 18_000 } ?: 0
    return value.copy(id = 1, positionMs = position,
        repeatMode = value.repeatMode.takeIf { it in 0..2 } ?: 0)
}
