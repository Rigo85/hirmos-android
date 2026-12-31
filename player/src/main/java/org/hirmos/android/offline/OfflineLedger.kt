package org.hirmos.android.offline

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/** Scoped to an origin and account. Removing an original must not remove facts already heard. */
@Entity(tableName = "queue_entries", primaryKeys = ["owner", "position"])
internal data class QueueEntry(val owner: String, val position: Int, val reference: String,
    @ColumnInfo(defaultValue = "-1") val basePosition: Int = -1)

@Entity(tableName = "checkpoints")
internal data class Checkpoint(@PrimaryKey val owner: String, val current: String,
    val positionMs: Long, val repeatMode: Int, val executionId: String, val startedAt: Long?,
    @ColumnInfo(defaultValue = "0") val shuffled: Boolean = false)

@Entity(tableName = "listens", primaryKeys = ["owner", "id"], indices = [Index("owner", "held", "retryAt")])
internal data class PendingListen(val owner: String, val id: String, val executionId: String, val reference: String,
    val startedAt: Long, val at: Long, val heardMs: Long, val retryAt: Long = 0, val held: String? = null) {
    fun report() = Heard(id, executionId, reference, startedAt, at, heardMs)
    companion object {
        fun from(owner: String, heard: Heard) = PendingListen(owner, heard.id, heard.executionId, heard.reference,
            heard.startedAt, heard.at, heard.heardMs)
    }
}

@Entity(tableName = "delivery_limits")
internal data class DeliveryLimit(@PrimaryKey val owner: String, val until: Long)

@Dao
internal interface LedgerDao {
    @Query("SELECT * FROM checkpoints WHERE owner = :owner") fun cursor(owner: String): Checkpoint?
    @Query("SELECT * FROM queue_entries WHERE owner = :owner ORDER BY position") fun queue(owner: String): List<QueueEntry>
    @Upsert fun write(point: Checkpoint)
    @Query("DELETE FROM queue_entries WHERE owner = :owner") fun clearQueue(owner: String)
    @Insert fun insert(items: List<QueueEntry>)
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun save(rows: List<PendingListen>)
    @Query("SELECT * FROM listens WHERE owner = :owner AND held IS NULL AND retryAt <= :now ORDER BY rowid LIMIT 50")
    fun batch(owner: String, now: Long): List<PendingListen>
    @Query("SELECT MIN(retryAt) FROM listens WHERE owner = :owner AND held IS NULL")
    fun earliest(owner: String): Long?
    @Query("DELETE FROM listens WHERE owner = :owner AND id IN (:ids)")
    fun accepted(owner: String, ids: List<String>)
    @Query("UPDATE listens SET retryAt = :after, held = :reason WHERE owner = :owner AND id = :id")
    fun mark(owner: String, id: String, after: Long, reason: String?)
    @Query("SELECT `until` FROM delivery_limits WHERE owner = :owner")
    fun cooldown(owner: String): Long?
    @Upsert fun delayDelivery(limit: DeliveryLimit)
    @Query("SELECT count(*) FROM listens WHERE owner = :owner AND held IS NULL") fun pending(owner: String): Int
    @Query("SELECT count(*) FROM listens WHERE owner = :owner AND held IS NOT NULL") fun held(owner: String): Int
}

@Database(entities = [QueueEntry::class, Checkpoint::class, PendingListen::class, DeliveryLimit::class], version = 2, exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)])
internal abstract class OfflineLedger : RoomDatabase() {
    abstract fun rows(): LedgerDao
    companion object {
        fun open(context: Context) = Room.databaseBuilder(context.applicationContext, OfflineLedger::class.java,
            "hirmos-offline-playback.db").build()
    }
}

internal data class SavedQueue(val order: LocalOrder, val current: Checkpoint?)
internal data class ReportStatus(val owner: String, val pending: Int, val held: Int, val warning: String? = null)

/** Single process-long writer. A service restart always observes the previous service's pending writes. */
internal class ListeningStore(internal val db: OfflineLedger) {
    private val io = Executors.newSingleThreadExecutor { task -> Thread(task, "hirmos-offline-store") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val reports = MutableStateFlow<ReportStatus?>(null)
    val status = reports.asStateFlow()
    private val rows get() = db.rows()
    private val waiting = LinkedHashMap<String, PendingListen>()
    private val pendingOrder = mutableMapOf<String, LocalOrder>()
    private val pendingPoints = mutableMapOf<String, Checkpoint>()
    private val overflow = mutableSetOf<String>()

    private fun sync(owner: String, warning: String? = null) {
        reports.value = ReportStatus(owner, rows.pending(owner) + waiting.values.count { it.owner == owner }, rows.held(owner),
            warning ?: if (owner in overflow) "Faltó espacio para registrar algunas escuchas." else null)
    }
    private fun writeOrder(owner: String, order: LocalOrder) {
        rows.clearQueue(owner)
        val positions = order.base.withIndex().associate { it.value to it.index }
        rows.insert(order.ids.mapIndexed { i, id -> QueueEntry(owner, i, id, positions.getValue(id)) })
    }

    /** Serialize with ordinary samples. Failed edits are not staged for a surprise later retry. */
    suspend fun commitOrder(cursor: LocalCursor, layout: LocalOrder): Boolean = withContext(io) {
        val owner = cursor.owner
        persist(owner)
        if (owner in pendingOrder || owner in pendingPoints) return@withContext false
        try {
            db.runInTransaction(java.util.concurrent.Callable {
                val point = rows.cursor(owner)
                if (point == null || point.current != cursor.current || point.executionId != cursor.execution)
                    return@Callable false
                writeOrder(owner, layout)
                rows.write(point.copy(shuffled = layout.shuffled))
                true
            })
        } catch (_: Exception) { false }
    }

    // Playback can advance during IO. Keep the newer execution, reverting only the rejected edit.
    suspend fun restoreOrder(owner: String, layout: LocalOrder) = withContext(io) {
        pendingOrder[owner] = layout
        (pendingPoints[owner] ?: rows.cursor(owner))?.let { pendingPoints[owner] = it.copy(shuffled = layout.shuffled) }
        persist(owner)
    }

    private fun persist(owner: String) {
        try {
            val staged = waiting.values.filter { it.owner == owner }
            val point = pendingPoints[owner]
            val order = pendingOrder[owner]
            if (staged.isNotEmpty() || point != null || order != null) {
                db.runInTransaction {
                    if (order != null) writeOrder(owner, order)
                    if (point != null) rows.write(point)
                    if (staged.isNotEmpty()) rows.save(staged)
                }
                staged.forEach { waiting.remove(it.id) }
                pendingPoints.remove(owner)
                pendingOrder.remove(owner)
            }
            sync(owner)
        } catch (_: Exception) {
            reports.value = ReportStatus(owner, waiting.values.count { it.owner == owner }, 0,
                "No pudimos guardar la última posición o escucha. Revisa el espacio disponible.")
        }
    }

    fun save(point: Checkpoint, reports: List<Heard>, newOrder: LocalOrder? = null) {
        scope.launch {
            pendingPoints[point.owner] = point
            if (newOrder != null) pendingOrder[point.owner] = newOrder
            for (piece in reports) {
                if (waiting.size >= 720) overflow.add(point.owner)
                else waiting[piece.id] = PendingListen.from(point.owner, piece)
            }
            persist(point.owner)
        }
    }
    suspend fun restore(owner: String): SavedQueue = withContext(io) {
        persist(owner)
        val cursor = pendingPoints[owner] ?: rows.cursor(owner)
        val order = pendingOrder[owner] ?: run {
            val entries = rows.queue(owner)
            val ids = entries.map { it.reference }
            // Rows migrated from v1 have -1, so the actual stored order is their only known base.
            val indexed = entries.sortedBy { it.basePosition }
            val base = if (indexed.indices.all { indexed[it].basePosition == it })
                indexed.map { it.reference } else ids
            LocalOrder(ids, base, cursor?.shuffled == true)
        }
        SavedQueue(order, cursor)
    }
    suspend fun refresh(owner: String) = withContext(io) { persist(owner) }
    suspend fun warn(owner: String, message: String) = withContext(io) {
        try { sync(owner, message) }
        catch (_: Exception) { reports.value = ReportStatus(owner, 0, 0, message) }
    }
    suspend fun closeForTest() {
        scope.coroutineContext.job.cancelAndJoin()
        io.close()
    }
}
