package org.hirmos.android.offline

import kotlinx.coroutines.*
import org.hirmos.android.downloads.ownerKey
import org.hirmos.android.network.AccessRecord
import org.hirmos.android.network.OnlineFailure
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.random.Random

internal class BatchAck(val accepted: List<String>, val rejected: Map<String, String>) {
    companion object {
        fun parse(body: JSONObject, batch: List<Heard>): BatchAck {
            val ids = batch.map { it.id }.toSet()
            require(ids.size == batch.size && ids.size in 1..50)
            val seen = HashSet<String>()
            val ok = body.getJSONArray("accepted")
            val bad = body.getJSONArray("rejected")
            require(ok.length() + bad.length() == ids.size)
            val accepted = List(ok.length()) { i -> ok.getString(i).also { require(seen.add(it)) } }
            val rejected = buildMap {
                for (i in 0 until bad.length()) {
                    val entry = bad.getJSONObject(i)
                    val id = entry.getString("id")
                    val reason = entry.getString("code")
                    require(seen.add(id) && reason in setOf("UNKNOWN_TRACK","INVALID_TIME","ID_CONFLICT","INVALID_REFERENCE"))
                    put(id, reason)
                }
            }
            require(seen == ids)
            return BatchAck(accepted, rejected)
        }
    }
}

internal fun encodeReports(batch: List<Heard>): JSONObject {
    require(batch.size in 1..50)
    return JSONObject().put("reports", JSONArray().apply {
        for (report in batch) put(JSONObject().put("id", report.id)
            .put("executionId", report.executionId).put("reference", report.reference)
            .put("startedAt", Instant.ofEpochMilli(report.startedAt).toString())
            .put("at", Instant.ofEpochMilli(report.at).toString()).put("heardMs", report.heardMs))
    })
}

/** Called only after explicit online activation. Never accepts an account supplied by a UI action. */
internal class ListenDelivery(private val store: ListeningStore,
    private val send: suspend (AccessRecord, List<Heard>) -> BatchAck,
    private val now: () -> Long = System::currentTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) }) {
    private val rows get() = store.db.rows()

    private val sender = kotlinx.coroutines.sync.Mutex()

    suspend fun deliver(access: AccessRecord, valid: () -> Boolean) = withContext(Dispatchers.IO) {
        if (!sender.tryLock()) return@withContext
        val owner = access.ownerKey()
        try {
            store.refresh(owner)
            sendReady(owner, access, valid)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { store.warn(owner, "No pudimos comprobar los informes de escucha guardados.") }
        finally { sender.unlock() }
    }

    private suspend fun sendReady(owner: String, access: AccessRecord, valid: () -> Boolean) {
        var failures = 0
        var sent = 0
        var revisited = false
        while (valid() && access.cookie != null && access.session.expiresAt > now()) {
            currentCoroutineContext().ensureActive()
            val earliest = rows.earliest(owner) ?: return
            val limit = rows.cooldown(owner) ?: 0L
            if (earliest > now()) {
                // Unknown tracks may appear in a subsequent catalog scan. Only one delayed pass per activation.
                if (revisited) return
                revisited = true
                wait((earliest - now()).coerceIn(1, 3_600_000))
                continue
            }
            if (limit > now()) {
                if (limit - now() > 3_600_000) return
                wait((limit - now()).coerceAtLeast(1))
                continue
            }
            if (sent == 10) {
                sent = 0
                wait(60_000)
                continue
            }
            val batch = rows.batch(owner, now()).map { it.report() }
            if (batch.isEmpty() || !valid()) return
            sent++
            try {
                val ack = send(access, batch)
                currentCoroutineContext().ensureActive()
                if (!valid()) return
                store.db.runInTransaction {
                    if (ack.accepted.isNotEmpty()) rows.accepted(owner, ack.accepted)
                    for ((id, reason) in ack.rejected) {
                        if (reason == "UNKNOWN_TRACK") rows.mark(owner, id, now() + 3_600_000, null)
                        else rows.mark(owner, id, 0, reason)
                    }
                }
                store.refresh(owner)
            } catch (failure: OnlineFailure) {
                currentCoroutineContext().ensureActive()
                if (!valid()) return
                if (failure.kind !in setOf(OnlineFailure.Kind.NETWORK, OnlineFailure.Kind.UNAVAILABLE,
                        OnlineFailure.Kind.RATE_LIMIT)) {
                    store.warn(owner, "Las escuchas siguen guardadas. " + failure.userMessage)
                    return
                }
                failures++
                val delayMs = maxOf(failure.retryAfterMs, (15_000L shl (failures - 1)) + Random.nextLong(5000))
                rows.delayDelivery(DeliveryLimit(owner, now() + delayMs))
                if (failures >= 3) {
                    store.warn(owner, "Quedan escuchas por enviar. Se conservan para la próxima conexión.")
                    return
                }
            }
        }
    }
}
