package org.hirmos.android.data

import android.content.Context
import android.util.Log
import androidx.room.*
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@Dao
interface CheckpointDao {
    @Query("SELECT * FROM lab_checkpoint WHERE id = 1") fun read(): PlaybackCheckpoint?
    @Upsert fun write(value: PlaybackCheckpoint)
}

@Database(entities = [PlaybackCheckpoint::class], version = 1, exportSchema = true)
abstract class PlaybackDatabase : RoomDatabase() { abstract fun checkpoints(): CheckpointDao }

/** One app-owned IO executor: bounded pending snapshot, ordered writes and reads across services. */
class CheckpointRepository(context: Context) {
    private val database = Room.databaseBuilder(context.applicationContext, PlaybackDatabase::class.java,
        "hirmos-lab.db").build()
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "hirmos-checkpoint") }
    private val pending = AtomicReference<PlaybackCheckpoint?>(null)
    private val scheduled = AtomicBoolean(false)
    private val mutableWarning = MutableStateFlow<String?>(null)
    val warning = mutableWarning.asStateFlow()

    fun load(): ListenableFuture<PlaybackCheckpoint> {
        val result = SettableFuture.create<PlaybackCheckpoint>()
        executor.execute {
            try { result.set(normalizeCheckpoint(database.checkpoints().read())) }
            catch (error: Exception) {
                report("No pudimos recuperar el punto guardado.", error)
                result.setException(error)
            }
        }
        return result
    }

    fun save(value: PlaybackCheckpoint) {
        pending.set(normalizeCheckpoint(value))
        scheduleWrite()
    }

    private fun scheduleWrite() {
        if (!scheduled.compareAndSet(false, true)) return
        executor.execute {
            try {
                while (true) {
                    val value = pending.getAndSet(null) ?: break
                    try {
                        database.checkpoints().write(value)
                        mutableWarning.value = null
                    } catch (error: Exception) { report("No pudimos guardar el último punto de reproducción.", error) }
                }
            } finally {
                scheduled.set(false)
                if (pending.get() != null) scheduleWrite()
            }
        }
    }

    private fun report(message: String, error: Exception) {
        mutableWarning.value = message
        Log.e("HirmosCheckpoint", "checkpoint_io_failed type=${error.javaClass.simpleName}")
    }
}
