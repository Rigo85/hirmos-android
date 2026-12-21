package org.hirmos.android.online

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.hirmos.android.network.RemoteAlbum
import org.hirmos.android.network.RemoteTrack
import org.json.JSONArray
import org.json.JSONObject

/** Runs on the service's main dispatcher. Audio never owns the online queue. */
class OnlineCoordinator(
    private val deviceId: String, private val clock: LeaseClock, private val audio: OnlineAudio,
    private val guard: TransitionGuard, private val projection: OnlinePlaybackProjection,
    private val lookup: suspend (String) -> RemoteTrack,
    transportFactory: (CoroutineScope, (JSONObject) -> Unit, (String) -> Unit) -> PlaybackTransport,
    private val changed: () -> Unit = {},
    private val cancelPendingSelection: () -> Unit = {},
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val metrics: PlaybackMetrics? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val reducer = SnapshotReducer()
    private val reduction = Mutex()
    private var current: PlaybackSnapshot? = null
    private var permitEpoch: Long? = null
    private var work: Job? = null
    private var loading: Job? = null
    private var loadingAnchor: PlaybackAnchor? = null
    private var loaded: PlaybackAnchor? = null
    private data class Prediction(val session: String, val revision: Long, val from: PlaybackAnchor,
        val repeat: String, val entry: QueueEntry) {
        fun compatible(state: PlaybackSnapshot) = state.session == session && state.queueRevision == revision &&
            state.repeat == repeat && state.anchor.epoch == from.epoch && state.status == "playing" &&
            state.phase !in setOf("error", "blocked")
        fun confirmed(state: PlaybackSnapshot) = compatible(state) && state.anchor.item == entry.id &&
            state.track == entry.track && state.anchor.instance != from.instance && state.anchor.attempt == 0 &&
            state.position == 0L
    }
    private var prediction: Prediction? = null
    private var preparing: Job? = null
    private var ended: PlaybackAnchor? = null
    private data class PendingEnd(val state: PlaybackSnapshot, val deadline: Long, val timer: Job)
    private var pendingEnd: PendingEnd? = null
    private var synchronizedConnection: Long? = null
    private var pauseRequested = false
    private var pendingPause = false
    private var pendingControl: Triple<PlaybackAnchor, String, Long?>? = null
    private var pendingRepeat: Pair<PlaybackSnapshot, String>? = null
    private var stopped = false
    private var blocked = false
    private var lastReport = 0L
    private var lastAdvance = 0L
    private var lastPosition = 0L
    private var failurePending: PlaybackAnchor? = null
    private var pendingAlbum: Pair<RemoteAlbum, Int>? = null
    private val metadata = object : LinkedHashMap<String, RemoteTrack>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RemoteTrack>?) = size > 128
    }
    private val transport = transportFactory(scope, ::receiveSnapshot, ::terminal)
    private fun receiveSnapshot(wire: JSONObject) {
        val connection = transport.connectionId
        scope.launch { accept(wire, connection) }
    }
    val snapshot get() = current
    val active get() = !stopped && !blocked
    val connected get() = active && transport.status.value == SocketStatus.CONNECTED &&
        current != null && synchronizedConnection == transport.connectionId
    private fun discardPrediction() {
        prediction = null
        preparing?.cancel()
        preparing = null
        audio.cancelPreload()
    }

    // A hint about one queue entry, never a local decision to advance or report playback.
    private fun anticipate(state: PlaybackSnapshot) {
        if (prediction != null || loaded != state.anchor || state.status != "playing" || state.anchor == ended ||
            (work?.isActive == true && !projection.state.value.reporting) ||
            !audio.playing || audio.suppressed || pauseRequested || failurePending != null ||
            audio.duration - audio.position !in 1L..15_000L || !audio.bufferedToEnd ||
            transport.status.value != SocketStatus.CONNECTED || synchronizedConnection != transport.connectionId) return
        val index = state.index
        if (index < 0) return
        val next = when (state.repeat) {
            "one" -> state.queue[index]
            "all" -> state.queue[(index + 1) % state.queue.size]
            else -> state.queue.getOrNull(index + 1) ?: return
        }
        val plan = Prediction(state.session, state.queueRevision, state.anchor, state.repeat, next)
        prediction = plan
        preparing = scope.launch {
            try {
                val track = metadata[next.track] ?: withTimeoutOrNull(4_000) { lookup(next.track) } ?: return@launch
                ensureActive()
                if (track.id != next.track || prediction !== plan || !owns() || !audio.playing ||
                    current?.anchor != plan.from || pauseRequested || !audio.bufferedToEnd ||
                    transport.status.value != SocketStatus.CONNECTED || synchronizedConnection != transport.connectionId ||
                    audio.duration - audio.position !in 1L..15_000L) return@launch
                metadata[next.track] = track
                audio.preload(track)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // Keep the prediction as an attempt marker. Normal playback can still load on demand.
                audio.cancelPreload()
                Log.w("HirmosOnline", "preload=unavailable")
            }
        }
    }
    fun owns(snapshot: PlaybackSnapshot? = current): Boolean = snapshot != null && !stopped && !blocked &&
        snapshot.owner == deviceId && permitEpoch == snapshot.anchor.epoch && clock.remaining(snapshot.expiresAt) > 0

    init {
        audio.clear()
        projection.mutable.value = OnlinePlaybackState(active = true)
        scope.launch {
            transport.status.collect { status ->
                metrics?.connection(status)
                update()
            }
        }
        scope.launch { while (isActive) { delay(1000); tick() } }
    }

    fun selectTrack(id: String) {
        require(id.length in 1..2048)
        if (work?.isActive == true) {
            update(message = "El reproductor sigue ocupado. Vuelve a elegir la canción.")
            return
        }
        pendingAlbum = null
        cancelPendingEnd()
        discardPrediction()
        execute(userIntent = true) { PlaybackCommand.create("select", it) { put("trackRef", id) } }
    }
    fun selectAlbum(album: RemoteAlbum, index: Int = 0, replacement: Long? = null) {
        if (work?.isActive == true || album.tracks.isEmpty() || album.tracks.size > 5000 || index !in album.tracks.indices) return
        cancelPendingEnd()
        discardPrediction()
        album.tracks.forEach { metadata[it.id] = it }
        pendingAlbum = album to index
        execute(userIntent = true) { before ->
            PlaybackCommand.create("select-context", before) {
                put("trackRefs", JSONArray(album.tracks.map { it.id })); put("selectedIndex", index)
                put("contextType", "album"); put("contextRef", album.id)
                if (replacement != null) put("replaceQueueRevision", replacement)
            }
        }
    }
    fun confirmReplace() { pendingAlbum?.let { (album, index) ->
        projection.state.value.replaceQueueRevision?.let { selectAlbum(album, index, it) }
    } }
    fun claim() {
        if (!connected) {
            metrics?.claim(PlaybackMetrics.Claim.UNAVAILABLE)
            if (!stopped) update(connected = false, message = "Vuelve a conectar antes de tomar el control.")
            return
        }
        if (owns() || work?.isActive == true) return
        execute(userIntent = true) { PlaybackCommand.create("claim", it) }
    }
    fun control(action: String, position: Long? = null) {
        require(action in setOf("play", "pause", "next", "previous", "seek", "retry"))
        if (action != "next") discardPrediction()
        cancelPendingEnd()
        if (action == "retry" && current?.retryAt?.let { clock.remaining(it) > 0 } == true) {
            update(message = "El servidor pidió esperar antes de reintentar."); return
        }
        if (action == "pause") {
            cancelPendingSelection()
            pendingControl = null
            pauseRequested = true; audio.pause(); guard.release(); update()
            if (work?.isActive == true) { pendingPause = true; return }
            pendingPause = false
        }
        if (work?.isActive == true) {
            current?.let { pendingControl = Triple(it.anchor, action, position) }
            return
        }
        execute(userIntent = action in setOf("play", "retry")) { before ->
            PlaybackCommand.create("control", before) {
                put("action", action); put("reason", "user"); put("anchor", before.anchor.json())
                val actual = position ?: if (action == "previous" && owns(before)) audio.position else null
                actual?.let { put("positionMs", it.coerceIn(0, 86_400_000)) }
            }
        }
    }
    fun repeat(mode: String) {
        require(mode in setOf("off", "all", "one"))
        if (projection.state.value.reporting) {
            current?.let { pendingRepeat = it to mode }
            return
        }
        execute { before -> PlaybackCommand.create("repeat", before) {
            put("expectedQueueRevision", before.queueRevision); put("expectedRepeatMode", before.repeat); put("mode", mode)
        } }
    }
    fun retryConnection() { transport.sync() }

    fun audioChanged() {
        if (stopped) return
        val state = current ?: return
        if (audio.ended && owns(state) && loaded == state.anchor && state.status == "playing" &&
            !pauseRequested && ended != state.anchor && failurePending == null) {
            ended = state.anchor
            // Acquired synchronously from ExoPlayer's end callback, before any coroutine/ACK wait.
            val budget = minOf(12_000L, clock.remaining(state.expiresAt))
            val deadline = clock.monotonic() + budget
            guard.acquire(budget)
            metrics?.end()
            pendingEnd = PendingEnd(state, deadline, scope.launch {
                delay(budget.coerceAtLeast(1))
                cancelPendingEnd()
                discardPrediction()
                update(message = "No pudimos avanzar a tiempo. Revisa la conexión y pulsa Siguiente.")
            })
            resumePendingEnd()
        }
        update()
    }
    private fun cancelPendingEnd() {
        metrics?.cancel()
        val pending = pendingEnd ?: return
        pendingEnd = null
        pending.timer.cancel()
        guard.release()
    }

    // Only unsent ends wait here. Once handed off, the transport owns retries with the same UUID.
    private fun resumePendingEnd() {
        val pending = pendingEnd ?: return
        val state = current ?: return cancelPendingEnd()
        val remaining = minOf(pending.deadline - clock.monotonic(), clock.remaining(state.expiresAt))
        if (remaining <= 0 || !owns(state) || pauseRequested || failurePending != null ||
            state.session != pending.state.session || state.anchor != pending.state.anchor ||
            state.queueRevision != pending.state.queueRevision || state.repeat != pending.state.repeat ||
            state.status != "playing" || state.phase in setOf("error", "blocked") || loaded != state.anchor)
            return cancelPendingEnd()
        if (work?.isActive == true || transport.status.value != SocketStatus.CONNECTED ||
            synchronizedConnection != transport.connectionId) return
        pendingEnd = null
        pending.timer.cancel()
        execute(expected = state.anchor, transition = true, timeoutMs = remaining) { before -> PlaybackCommand.create("control", before) {
            put("action", "next"); put("reason", "ended"); put("anchor", before.anchor.json())
            put("positionMs", audio.position.coerceIn(0, 86_400_000))
        } }
    }
    fun audioFailed(code: String, retryAfterMs: Long = 0, phase: String = "stream") {
        val state = current ?: return
        if (!owns() || (phase != "metadata" && loaded != state.anchor) || failurePending == state.anchor) return
        cancelPendingEnd()
        failurePending = state.anchor
        discardPrediction()
        audio.pause()
        scope.launch {
            work?.join()
            if (current?.anchor != state.anchor || !owns()) return@launch
            execute(expected = state.anchor) { before -> PlaybackCommand.create("failure", before) {
                put("anchor", before.anchor.json()); put("failure", JSONObject().put("code", code)
                    .put("phase", phase).put("positionMs", (if (phase == "metadata") state.position else audio.position).coerceIn(0, 86_400_000))
                    .put("elapsedMs", (clock.monotonic() - lastAdvance).coerceIn(0, 120_000))
                    .put("retryAfterMs", retryAfterMs.coerceIn(0, 86_400_000)))
            } }
        }
    }
    fun systemPause() { if (owns()) control("pause") }

    private fun execute(userIntent: Boolean = false, expected: PlaybackAnchor? = null, transition: Boolean = false,
        timeoutMs: Long = 12_000, reporting: Boolean = false,
        build: (PlaybackSnapshot) -> PlaybackCommand) {
        if (stopped || blocked || work?.isActive == true) { if (transition) guard.release(); return }
        val before = current
        if (before == null || !connected) {
            update(message = "Esperando conexión con el servidor."); if (transition) guard.release(); return
        }
        if (expected != null && before.anchor != expected) { if (transition) guard.release(); return }
        if (userIntent) pauseRequested = false
        if (reporting) update(busy = true, reporting = true) else update(busy = true, message = null)
        work = scope.launch {
            try {
                withTimeout(timeoutMs) {
                    var basis: PlaybackSnapshot = before
                    for (logicalAttempt in 0..1) {
                        val command = build(basis)
                        if (command.event == "playback:claim") metrics?.claim(PlaybackMetrics.Claim.REQUEST)
                        if (transition) {
                            metrics?.requesting()
                            Log.d("HirmosOnline", "advance=request")
                        }
                        val reply = transport.deliver(command)
                        if (transition) Log.d("HirmosOnline", "advance=" + if (reply == null) "unconfirmed" else "reply")
                        if (reply == null) {
                            if (command.event == "playback:claim") metrics?.claim(PlaybackMetrics.Claim.FAILED)
                            update(message = "No pudimos confirmar la orden. Conservamos el estado del servidor.")
                            return@withTimeout
                        }
                        val status = reply.getString("status")
                        require(status in setOf("accepted", "duplicate", "conflict"))
                        if (command.event == "playback:claim") metrics?.claim(when (status) {
                            "accepted" -> PlaybackMetrics.Claim.ACCEPTED
                            "duplicate" -> PlaybackMetrics.Claim.DUPLICATE
                            else -> PlaybackMetrics.Claim.CONFLICT
                        })
                        val acknowledged = reply.getJSONObject("snapshot")
                        val next = accept(acknowledged) ?: return@withTimeout
                        if (status != "conflict") {
                            // This flag fences an in-flight command, not future remote controls.
                            // Once our pause was durably confirmed, a newer remote Play may resume.
                            val sent = JSONObject(command.body)
                            if (!pendingPause && acknowledged.getString("status") == "paused" &&
                                ((command.event == "playback:control" && sent.optString("action") == "pause") ||
                                    (command.event == "playback:update" && sent.optString("status") == "paused"))) pauseRequested = false
                            if (userIntent && next.owner == deviceId && !pauseRequested &&
                                next.session == acknowledged.getString("sessionId") &&
                                next.anchor.epoch == acknowledged.getLong("leaseEpoch") &&
                                next.anchor.item == acknowledged.optString("currentQueueItemId") &&
                                next.anchor.instance == acknowledged.optString("playbackInstanceId")) permitEpoch = next.anchor.epoch
                            projection.mutable.value = projection.state.value.copy(replaceQueueRevision = null)
                            reconcile(); loading?.join()
                            return@withTimeout
                        }
                        val error = reply.optJSONObject("error")?.optString("code")
                        if (error == "QUEUE_REPLACE_CONFIRMATION") {
                            projection.mutable.value = projection.state.value.copy(replaceQueueRevision = next.queueRevision)
                            update(message = "La cola tiene cambios manuales. Confirma si quieres reemplazarla."); return@withTimeout
                        }
                        // Only a version-only conflict of the same execution/queue can be rebased once.
                        if (logicalAttempt == 0 && error.isNullOrEmpty() && next.session == before.session &&
                            next.anchor == before.anchor && next.queueRevision == before.queueRevision &&
                            (!transition || (owns(next) && !pauseRequested && next.status == "playing" &&
                                next.repeat == before.repeat && next.phase !in setOf("error", "blocked")))) { basis = next; continue }
                        update(message = if (error == "RETRY_LATER") "El servidor pidió esperar antes de reintentar."
                            else "El estado cambió en otro dispositivo. Revisa la cola y vuelve a intentar.")
                    }
                }
            } catch (_: TimeoutCancellationException) {
                if (!stopped) { transport.sync(); update(message = "No pudimos confirmar la orden a tiempo.") }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { terminal("No pudimos interpretar la respuesta de reproducción.") }
            finally {
                if (transition) {
                    guard.release()
                    if (prediction?.from == expected) discardPrediction()
                }
                if (!stopped) {
                    work = null; update(busy = false)
                    if (pendingPause && !blocked) { pendingPause = false; control("pause") }
                    else pendingControl?.let { (anchor, action, position) ->
                        pendingControl = null
                        if (!blocked && current?.anchor == anchor) control(action, position)
                        else update(message = "La pista cambió mientras llegaba la orden. Revisa la reproducción.")
                    }
                    if (!blocked && work == null) pendingRepeat?.let { (basis, mode) ->
                        pendingRepeat = null
                        val latest = current
                        if (latest?.session == basis.session && latest.anchor == basis.anchor &&
                            latest.queueRevision == basis.queueRevision && latest.repeat == basis.repeat) repeat(mode)
                    }
                    resumePendingEnd()
                }
            }
        }
    }

    private suspend fun accept(wire: JSONObject, connection: Long? = null): PlaybackSnapshot? {
        if (stopped || blocked) return null
        val entered = metrics?.control?.entering()
        return try { reduction.withLock {
            val next = withContext(Dispatchers.Default) { reducer.accept(wire) }
            if (next == null) { transport.sync(); return@withLock null }
            if (connection == transport.connectionId && wire.has("queue") && wire.getLong("revision") == next.revision)
                synchronizedConnection = connection
            // The socket can deliver the authoritative change before the command reply.
            // Time only uninterrupted advances. Ignore delayed replies after starting the next item.
            val old = current
            if (metrics != null && old != null) {
                if (!owns(next) || next.session != old.session || next.queueRevision != old.queueRevision ||
                    next.anchor.epoch != old.anchor.epoch || pauseRequested ||
                    next.phase in setOf("error", "blocked")) metrics.cancel()
                else if (next.status != "playing") metrics.cancel(stopped = next.status == "stopped")
                else if (next.anchor != old.anchor) {
                    if (old.anchor == ended && next.anchor.instance != old.anchor.instance &&
                        next.anchor.attempt == 0 && next.position == 0L) metrics.confirmed(wire, entered, next.queue.size)
                    else metrics.cancel()
                }
            }
            current = next
            resumePendingEnd()
            reconcile(); next
        } } catch (e: CancellationException) { throw e }
        catch (_: Exception) { terminal("El servidor envió un estado incompatible. Actualiza la aplicación."); null }
    }
    private fun reconcile() {
        val state = current ?: return
        prediction?.let { plan ->
            if (!owns(state) || pauseRequested || !plan.compatible(state) ||
                (state.anchor != plan.from && !plan.confirmed(state))) discardPrediction()
            else if (state.anchor != plan.from) preparing?.cancel()
        }
        if (!owns(state) || state.track == null || state.status == "stopped") {
            if (projection.state.value.track?.id != state.track) projection.mutable.value = projection.state.value.copy(track = null)
            loading?.cancel(); loading = null; loadingAnchor = null; loaded = null; guard.release(); audio.clear(); update(); return
        }
        if (state.phase in setOf("error", "blocked")) {
            loading?.cancel(); audio.pause(); update(message = "No pudimos continuar esta pista. Puedes reintentar o elegir otra."); return
        }
        if (loaded != state.anchor) {
            if (loadingAnchor == state.anchor && loading?.isActive == true) { update(); return }
            loading?.cancel(); loaded = null; audio.clear(); ended = null; failurePending = null
            val anchor = state.anchor
            loadingAnchor = anchor
            projection.mutable.value = projection.state.value.copy(track = null)
            loading = scope.launch {
                try {
                    val track = metadata[state.track] ?: (withTimeoutOrNull(8000) { lookup(state.track) }
                        ?: throw org.hirmos.android.network.OnlineFailure(org.hirmos.android.network.OnlineFailure.Kind.NETWORK))
                        .also { metadata[it.id] = it }
                    ensureActive()
                    if (!owns() || current?.anchor != anchor) return@launch
                    loaded = anchor; lastAdvance = clock.monotonic(); lastPosition = state.position
                    audio.load(track, state.anchor.attempt, state.position)
                    discardPrediction()
                    projection.mutable.value = projection.state.value.copy(track = track)
                    applyIntention(); update()
                } catch (e: CancellationException) { throw e }
                catch (error: Exception) { if (current?.anchor == anchor) {
                    audio.pause(); update(message = "No pudimos cargar esta canción. Reintenta cuando se recupere la conexión.")
                    val failure = error as? org.hirmos.android.network.OnlineFailure
                    audioFailed(if (failure?.kind == org.hirmos.android.network.OnlineFailure.Kind.SESSION) "authentication" else "service_unavailable",
                        failure?.retryAfterMs ?: 0, "metadata")
                } }
            }
        } else applyIntention()
        update()
    }
    private fun applyIntention() {
        val state = current ?: return
        if (!owns() || loaded != state.anchor) { audio.pause(); return }
        if (pauseRequested || state.status != "playing" || state.anchor == ended || state.phase in setOf("error", "blocked") || failurePending == state.anchor)
            audio.pause()
        else if (!audio.wantsPlayback) { lastAdvance = clock.monotonic(); lastPosition = audio.position; audio.play() }
    }
    private fun tick() {
        val state = current ?: return
        resumePendingEnd()
        if (!owns(state)) {
            discardPrediction()
            if (loaded != null) { permitEpoch = null; loading?.cancel(); loaded = null; guard.release(); audio.clear()
                update(message = "El control local terminó. Puedes volver a tomarlo aquí.") }
            return
        }
        val now = clock.monotonic()
        val position = audio.position
        if (!audio.ended && audio.duration - position > 15_000 && prediction != null) discardPrediction()
        anticipate(state)
        if (audio.suppressed || state.status != "playing" || pauseRequested) lastAdvance = now
        if (audio.playing && position > lastPosition + 100) { lastAdvance = now; lastPosition = position }
        if (loaded == state.anchor && state.status == "playing" && !pauseRequested && !audio.suppressed &&
            !audio.ended && failurePending == null && now - lastAdvance > 25_000) audioFailed("service_unavailable")
        if (now - lastReport >= 5000 && work?.isActive != true && loaded == state.anchor &&
            state.phase !in setOf("error", "blocked") && ended != state.anchor && failurePending == null) {
            lastReport = now
            execute(expected = state.anchor, reporting = true) { before -> PlaybackCommand.create("update", before) {
                put("anchor", before.anchor.json()); put("leaseEpoch", before.anchor.epoch)
                put("status", if (pauseRequested) "paused" else before.status)
                put("positionMs", audio.position.coerceIn(0, 86_400_000))
                put("renderPhase", when { audio.playing -> "playing"; audio.buffering -> "buffering"; else -> "paused" })
            } }
        }
        update()
    }
    private fun update(busy: Boolean = projection.state.value.busy, connected: Boolean = this.connected,
        message: String? = projection.state.value.message, reporting: Boolean = busy && projection.state.value.reporting) {
        if (stopped) return
        projection.mutable.value = projection.state.value.copy(active = !stopped, busy = busy, connected = connected, reporting = reporting,
            snapshot = current, ownsAudio = owns(), playing = owns() && audio.playing,
            positionMs = if (owns()) audio.position else current?.position ?: 0, message = message)
        changed()
    }
    private fun terminal(message: String) {
        if (stopped || blocked) return
        blocked = true
        discardPrediction()
        cancelPendingEnd()
        permitEpoch = null; pendingPause = false; pendingControl = null; work?.cancel(); loading?.cancel(); loaded = null; guard.release(); audio.clear()
        releaseTransport()
        update(message = message, busy = false, connected = false)
        Log.w("HirmosOnline", "provider=hirmos outcome=terminal")
    }
    suspend fun detach() {
        pendingRepeat = null
        discardPrediction()
        cancelPendingEnd()
        pauseRequested = true; audio.pause(); guard.release()
        work?.cancelAndJoin()
        val state = current
        if (state != null && owns(state)) withTimeoutOrNull(4000) {
            transport.deliver(PlaybackCommand.create("control", state) {
                put("action", "detach"); put("anchor", state.anchor.json()); put("positionMs", audio.position.coerceIn(0, 86_400_000))
            })
        }
        close()
    }
    fun close() {
        if (stopped) return
        stopped = true; permitEpoch = null
        // Disconnect the UI before any cleanup can fail or call back into the player.
        projection.mutable.value = OnlinePlaybackState()
        scope.cancel()
        try {
            guard.release()
            audio.close()
        } finally {
            releaseTransport()
            changed()
        }
    }
    private fun releaseTransport() {
        try { transport.close() }
        catch (_: RuntimeException) { Log.w("HirmosOnline", "provider=hirmos outcome=close_failed") }
    }
}
