package org.hirmos.android.network

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class SavePhase { SAVING, SAVED, FAILED, CHECKING, CHANGED }
internal data class LyricAdjustment(val desired: Long, val phase: SavePhase, val retryAt: Long = 0)

/** One main-dispatcher writer per (authenticated profile, exact track). Never edits downloaded lyrics. */
internal class LyricAdjustments(
    private val scope: CoroutineScope, private val now: () -> Long,
    private val read: suspend (String) -> Lyrics,
    private val write: suspend (String, Long) -> Unit,
) {
    private val values = MutableStateFlow<Map<String, LyricAdjustment>>(emptyMap())
    val state = values.asStateFlow()
    private val workers = mutableMapOf<String, Job>()
    private val confirmed = mutableMapOf<String, Long>()
    private val issued = mutableMapOf<String, Long>()
    private var closed = false

    fun close() {
        closed = true
        workers.values.toList().forEach { it.cancel() }
        workers.clear()
        values.value = emptyMap()
        confirmed.clear()
        issued.clear()
    }
    // A later explicit opening should also pick up adjustments made on the web.
    suspend fun load(track: String): Lyrics {
        if (closed) throw OnlineFailure(OnlineFailure.Kind.ACCOUNT_CHANGED)
        val before = values.value[track]
        val doc = read(track)
        if (closed) throw OnlineFailure(OnlineFailure.Kind.ACCOUNT_CHANGED)
        if (before === values.value[track] && before?.phase == SavePhase.SAVED) {
            values.value -= track
            confirmed.remove(track)
        }
        return doc
    }
    fun step(track: String, doc: Lyrics, delta: Long) {
        if (closed || !doc.synced || delta !in setOf(-100L, 0L, 100L)) return
        val existing = values.value[track]
        val previous = existing?.desired ?: doc.adjustmentMs
        val desired = if (delta == 0L) 0L else (previous + delta).coerceIn(-30_000L, 30_000L)
        if (desired == previous) return
        confirmed.putIfAbsent(track, doc.adjustmentMs)
        if (existing != null && existing.phase in setOf(SavePhase.FAILED, SavePhase.CHECKING, SavePhase.CHANGED)) {
            put(track, existing.copy(desired = desired))
            return
        }
        put(track, LyricAdjustment(desired, SavePhase.SAVING))
        if (track !in workers) start(track, check = false)
    }
    fun retry(track: String) {
        val value = values.value[track] ?: return
        if (closed || track in workers || now() < value.retryAt ||
            value.phase !in setOf(SavePhase.FAILED, SavePhase.CHANGED)) return
        start(track, check = value.phase == SavePhase.FAILED)
    }
    private fun put(track: String, value: LyricAdjustment) {
        // Keep only recent successful previews. Unconfirmed user edits survive navigation.
        val snapshot = values.value.toMutableMap()
        snapshot[track] = value
        if (snapshot.size > 32) snapshot.entries.firstOrNull {
            it.key != track && it.value.phase == SavePhase.SAVED
        }?.key?.let { snapshot.remove(it); confirmed.remove(it) }
        values.value = snapshot
    }
    private fun start(track: String, check: Boolean) {
        val worker = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (check) {
                    put(track, values.value.getValue(track).copy(phase = SavePhase.CHECKING))
                    val after = read(track)
                    ensureActive()
                    if (!after.synced || after.temporary) throw OnlineFailure(OnlineFailure.Kind.UNAVAILABLE)
                    val pending = values.value.getValue(track)
                    if (after.adjustmentMs == pending.desired) {
                        saved(track, pending.desired)
                        return@launch
                    }
                    if (after.adjustmentMs != confirmed[track] && after.adjustmentMs != issued[track]) {
                        put(track, pending.copy(phase = SavePhase.CHANGED))
                        return@launch
                    }
                }
                while (isActive) {
                    put(track, values.value.getValue(track).copy(phase = SavePhase.SAVING))
                    delay(200)
                    val wanted = values.value.getValue(track).desired
                    issued[track] = wanted
                    write(track, wanted)
                    ensureActive()
                    confirmed[track] = wanted
                    if (values.value[track]?.desired == wanted) {
                        saved(track, wanted)
                        break
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                if (!closed) {
                    val wait = (failure as? OnlineFailure)?.retryAfterMs ?: 0L
                    put(track, values.value.getValue(track).copy(phase = SavePhase.FAILED, retryAt = now() + wait))
                }
            } finally { workers.remove(track) }
        }
        workers[track] = worker
        worker.start()
    }
    private fun saved(track: String, value: Long) {
        confirmed[track] = value
        issued.remove(track)
        put(track, LyricAdjustment(value, SavePhase.SAVED))
    }
}
