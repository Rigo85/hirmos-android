package org.hirmos.android.online

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.hirmos.android.network.PlaybackSelection
import org.hirmos.android.network.FavoriteSelection
import org.hirmos.android.network.PlaylistSelection
import org.hirmos.android.network.QueueSelection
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
    private class Prediction(val session: String, val revision: Long, val from: PlaybackAnchor,
        val repeat: String, val entry: QueueEntry) {
        var lookupJob: Job? = null
        var attempted = false
        fun compatible(state: PlaybackSnapshot) = state.session == session && state.queueRevision == revision &&
            state.repeat == repeat && state.anchor.epoch == from.epoch && state.status == "playing" &&
            state.phase !in setOf("error", "blocked")
        fun confirmed(state: PlaybackSnapshot) = compatible(state) && state.anchor.item == entry.id &&
            state.track == entry.track && state.anchor.instance != from.instance && state.anchor.attempt == 0 &&
            state.position == 0L
    }
    private var prediction: Prediction? = null
    private var ended: PlaybackAnchor? = null
    private data class PendingEnd(val state: PlaybackSnapshot, val deadline: Long, val timer: Job, val connection: Long?)
    private var pendingEnd: PendingEnd? = null
    private var synchronizedConnection: Long? = null
    private var refreshedLease: RemoteTarget? = null
    private var pauseRequested = false
    private var pendingPause = false
    private var pendingControl: Triple<PlaybackAnchor, String, Long?>? = null
    private var pendingRepeat: Pair<PlaybackSnapshot, String>? = null
    private var stopped = false
    private var blocked = false
    private var lastReport = 0L
    private var lastAdvance = 0L
    private var lastPosition = 0L
    private var failurePending: FailureDelivery? = null
    private var fullSerial = 0L
    private var checkingFailure = false
    private var failureBackoff: Job? = null
    private var pendingSelection: QueueSelection? = null
    private var replacementBasis: QueueBasis? = null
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
        val old = prediction
        prediction = null
        old?.lookupJob?.cancel()
        audio.cancelPreload()
    }

    // A manual Next can arrive at any position. Resolve one entry when playback
    // starts, but give the current audio first use of a slow connection.
    private fun anticipate(state: PlaybackSnapshot) {
        if (!connected || !owns(state) || loaded != state.anchor || state.status != "playing" || state.anchor == ended ||
            (work?.isActive == true && !projection.state.value.reporting) ||
            !audio.playing || audio.suppressed || pauseRequested || failurePending != null ||
            state.phase in setOf("error", "blocked")) return
        val plan = prediction ?: predict(state) ?: return
        if (plan.from != state.anchor || plan.attempted || !plan.compatible(state) ||
            (!audio.bufferedToEnd && audio.bufferedAheadMs < NEXT_AUDIO_MS)) return
        val track = metadata[plan.entry.track] ?: return
        plan.attempted = true
        try {
            audio.preload(track)
        } catch (_: Exception) {
            // No retry loop. The confirmed selection still has the ordinary loading path.
            audio.cancelPreload()
            Log.w("HirmosOnline", "preload=unavailable")
        }
    }

    private fun predict(state: PlaybackSnapshot): Prediction? {
        val index = state.index
        if (index < 0) return null
        val next = when (state.repeat) {
            "one" -> state.queue[index]
            "all" -> state.queue[(index + 1) % state.queue.size]
            else -> state.queue.getOrNull(index + 1) ?: return null
        }
        val plan = Prediction(state.session, state.queueRevision, state.anchor, state.repeat, next)
        prediction = plan
        if (metadata.containsKey(next.track)) return plan
        plan.lookupJob = scope.launch {
            try {
                val track = withTimeoutOrNull(4_000) { lookup(next.track) } ?: return@launch
                ensureActive()
                val latest = current ?: return@launch
                if (track.id != next.track || prediction !== plan || !owns(latest) || !plan.compatible(latest) ||
                    (latest.anchor != plan.from && !plan.confirmed(latest))) return@launch
                metadata[next.track] = track
                if (latest.anchor == plan.from) anticipate(latest)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Log.w("HirmosOnline", "preload=metadata_unavailable") }
        }
        return plan
    }
    fun owns(snapshot: PlaybackSnapshot? = current): Boolean = snapshot != null && !stopped && !blocked &&
        snapshot.owner == deviceId && permitEpoch == snapshot.anchor.epoch && clock.remaining(snapshot.expiresAt) > 0

    private fun hasRemoteLease(state: PlaybackSnapshot?): Boolean =
        active && state?.owner != null && state.owner != deviceId && clock.remaining(state.expiresAt) > 0

    private fun remoteTarget(state: PlaybackSnapshot? = current): RemoteTarget? {
        if (state?.track == null || !hasRemoteLease(state)) return null
        return RemoteTarget(state.session, state.anchor)
    }

    private fun displayPosition(state: PlaybackSnapshot?, remote: RemoteTarget?, connected: Boolean): Long {
        if (owns(state)) return failurePending?.position ?:
            if (state != null && (loaded != state.anchor || state.phase in setOf("blocked", "error"))) state.position
            else audio.position
        if (state == null) return 0
        if (!connected || remote == null || state.status != "playing" ||
            (state.phase != "playing" && state.phase != "unknown") || state.observedAt == null) return state.position
        return (state.position + clock.displayElapsed(state.observedAt)).coerceAtMost(86_400_000)
    }

    init {
        audio.clear()
        projection.mutable.value = OnlinePlaybackState(active = true, connecting = true)
        scope.launch {
            transport.status.collect { status ->
                metrics?.connection(status)
                if (status != SocketStatus.CONNECTED && prediction != null) discardPrediction()
                update()
            }
        }
        scope.launch { while (isActive) { delay(1000); tick() } }
    }

    // Selecting content is not a request to take audio from another player.
    private fun select(expected: PlaybackAnchor? = null, build: (PlaybackSnapshot) -> PlaybackCommand) {
        val target = projection.state.value.remote
        execute(userIntent = target == null, expected = expected, remote = target, build = build)
    }
    fun selectTrack(id: String, playNow: Boolean = false) {
        require(id.length in 1..2048)
        val basis = current
        if (playNow && (basis?.supportsPlayNow != true || !connected)) {
            update(message = "Vuelve a conectar antes de elegir la canción.")
            return
        }
        if (playNow && basis?.status != "stopped" && basis?.track == id) return
        if (work?.isActive == true) {
            update(message = "El reproductor sigue ocupado. Vuelve a elegir la canción.")
            return
        }
        keepQueue()
        cancelPendingEnd()
        discardPrediction()
        if (playNow) {
            // An empty queue can still belong to another renderer until its lease expires.
            val keepRemote = hasRemoteLease(basis)
            execute(userIntent = !keepRemote, expected = basis?.anchor, remote = remoteTarget(basis)) {
                PlaybackCommand.playNow(it, id, keepRemote)
            }
        } else select { PlaybackCommand.create("select", it) { put("trackRef", id) } }
    }
    fun selectQueueItem(choice: QueueChoice) {
        val basis = current
        if (basis == null || !connected || !choice.matches(basis) || work?.isActive == true) {
            update(message = "La cola cambió o sigue ocupada. Revisa la canción y vuelve a intentarlo.")
            return
        }
        keepQueue()
        cancelPendingEnd()
        discardPrediction()
        select(basis.anchor) { PlaybackCommand.selectItem(it, choice) }
    }

    private fun notifyQueue(text: String, problem: Boolean = false) {
        projection.queueNotice.value = QueueNotice(text, problem)
    }

    /** Only an in-flight position report can be waited out. No edit crosses a reconnect,
     * rebases itself onto a different queue or gives local audio permission to start. */
    internal suspend fun editQueue(edit: QueueEdit) {
        val connection = transport.connectionId
        if (!connected) return notifyQueue("Reconecta antes de editar la cola.", true)
        if (projection.state.value.reporting) work?.join()
        if (stopped) return
        val basis = current
        if (!connected || connection != transport.connectionId || basis == null || !edit.matches(basis)) {
            notifyQueue(CHANGED_QUEUE, true)
            return
        }
        if (work?.isActive == true || pendingEnd != null || replacementBasis != null) {
            notifyQueue("Hay otra operación en curso. Espera a que termine y revisa la cola.", true)
            return
        }
        if (edit.operation is QueueOperation.Undo && clock.remaining(basis.undo?.expiresAt) == 0L) {
            notifyQueue(queueError("UNDO_EXPIRED", null), true)
            return
        }
        projection.queueNotice.value = null
        execute(edit = edit) { PlaybackCommand.edit(it, edit) }
    }
    fun selectContext(selection: QueueSelection, replacement: Long? = null) {
        if (work?.isActive == true) {
            update(message = "El reproductor sigue ocupado. Vuelve a elegir la canción.")
            return
        }
        cancelPendingEnd()
        discardPrediction()
        if (selection is PlaybackSelection) selection.tracks.forEach { metadata[it.id] = it }
        pendingSelection = selection
        replacementBasis = null
        projection.mutable.value = projection.state.value.copy(replaceQueueRevision = null, canAppendInstead = false)
        select { before ->
            val event = when (selection) {
                is FavoriteSelection -> "select-favorites"
                is PlaylistSelection -> "select-playlist"
                is PlaybackSelection -> "select-context"
            }
            PlaybackCommand.create(event, before) {
                when (selection) {
                    is PlaylistSelection -> {
                        put("playlistId", selection.id)
                        put("playlistRevision", selection.revision)
                        put("itemId", selection.item ?: JSONObject.NULL)
                        put("shuffle", selection.shuffle)
                    }
                    is FavoriteSelection -> {
                        put("shuffle", selection.shuffle)
                        put("trackRef", selection.trackRef ?: JSONObject.NULL)
                    }
                    is PlaybackSelection -> {
                        put("trackRefs", JSONArray(selection.tracks.map { it.id }))
                        put("selectedIndex", selection.index)
                        put("contextType", selection.type)
                        put("contextRef", selection.reference)
                    }
                }
                if (replacement != null) put("replaceQueueRevision", replacement)
            }
        }
    }
    fun confirmReplace() {
        val selection = pendingSelection ?: return
        val revision = projection.state.value.replaceQueueRevision ?: return
        if (!connected || current?.queueBasis != replacementBasis) {
            keepQueue()
            notifyQueue(CHANGED_QUEUE, true)
            return
        }
        selectContext(selection, revision)
    }
    fun keepQueue() {
        pendingSelection = null
        replacementBasis = null
        projection.mutable.value = projection.state.value.copy(replaceQueueRevision = null, canAppendInstead = false, message = null)
    }
    internal suspend fun appendInstead() {
        val basis = replacementBasis ?: return
        val addition = pendingSelection?.asAddition() ?: return
        keepQueue()
        editQueue(QueueEdit(basis, addition))
    }
    // Never turn a delayed tap into a command for the renderer that happens to be active now.
    // Progress and revision-only heartbeats do not change a tap's destination.
    private fun matches(tap: PlaybackTap, state: PlaybackSnapshot? = current): Boolean =
        state != null && projection.state.value.copy(snapshot = state, connected = connected, ownsAudio = owns(state),
            remote = remoteTarget(state), recoverableLease = canRecover(state)).tap(projection.profile) == tap

    private fun canRecover(state: PlaybackSnapshot?) = state?.owner == deviceId && !owns(state) &&
        clock.remaining(state.expiresAt) > 0

    internal fun tapped(tap: PlaybackTap, action: String, position: Long? = null) {
        val localPause = tap.output == Output.LOCAL && action == "pause"
        if (!matches(tap) || !connected && !localPause ||
            (work?.isActive == true && tap.output != Output.LOCAL)) {
            update(message = "Cambió la reproducción o sigue ocupada. Revisa dónde está sonando.")
            return
        }
        when {
            action == "confirm-failure" -> if (tap.output == Output.LOCAL) confirmFailure()
            tap.output == Output.REFRESH && action == "claim" -> transport.sync()
            action == "claim" && tap.output in setOf(Output.REMOTE, Output.RECOVER) -> claim(tap)
            tap.output == Output.FREE && action == "play" -> {
                execute(userIntent = true, expected = tap.target.anchor, tap = tap) { before ->
                    PlaybackCommand.create("control", before) {
                        put("action", "play"); put("reason", "user"); put("anchor", before.anchor.json())
                    }
                }
            }
            action != "claim" && tap.output in setOf(Output.LOCAL, Output.REMOTE) ->
                control(action, position, tap.target.takeIf { tap.output == Output.REMOTE }, tap)
            else -> update(message = "Revisa la reproducción antes de continuar.")
        }
    }

    internal fun claim(tap: PlaybackTap? = null) {
        if (!connected) {
            metrics?.claim(PlaybackMetrics.Claim.UNAVAILABLE)
            if (!stopped) update(connected = false, message = "Vuelve a conectar antes de tomar el control.")
            return
        }
        if (owns() || work?.isActive == true) return
        execute(userIntent = true, tap = tap) { PlaybackCommand.create("claim", it) }
    }
    internal fun control(action: String, position: Long? = null, remote: RemoteTarget? = null, tap: PlaybackTap? = null) {
        require(action in setOf("play", "pause", "next", "previous", "seek", "retry"))
        if (remote != null) {
            if (!connected || remoteTarget() != remote || work?.isActive == true) {
                update(message = "El reproductor cambió o está ocupado. Revisa la reproducción.")
                return
            }
            if (action == "play" && current?.phase == "awaiting_interaction") {
                update(message = "El otro dispositivo necesita que autorices el audio allí.")
                return
            }
        } else if (!owns()) {
            update(message = "No hay reproducción local activa. Revisa el dispositivo de salida.")
            return
        }
        if (failurePending != null && action in setOf("play", "retry")) {
            update(message = "Confirma primero el fallo de audio."); return
        }
        if (action != "next") discardPrediction()
        cancelPendingEnd()
        if (action == "retry" && clock.waitRemaining(current?.retryAt) > 0L) {
            update(message = "El servidor pidió esperar antes de reintentar."); return
        }
        if (action == "pause" && remote == null) {
            cancelPendingSelection()
            pendingControl = null
            pauseRequested = true; audio.pause(); guard.release(); update()
            if (work?.isActive == true) { pendingPause = true; return }
            pendingPause = false
            if (connected) failurePending?.pauseSent = true
        }
        if (work?.isActive == true) {
            current?.let { pendingControl = Triple(it.anchor, action, position) }
            return
        }
        if (action == "next" && remote == null && connected) metrics?.manualNext()
        // A remote Play is a command to the current renderer. It never authorizes
        // this audio engine, even if the lease expires while the ACK is in flight.
        execute(userIntent = remote == null && action in setOf("play", "retry"), remote = remote, tap = tap) { before ->
            PlaybackCommand.create("control", before) {
                put("action", action); put("reason", "user"); put("anchor", before.anchor.json())
                val actual = when {
                    remote != null && action != "seek" -> null
                    action == "previous" && owns(before) -> failurePending?.position ?: audio.position
                    action == "pause" && owns(before) -> failurePending?.position
                        ?: audio.position.takeIf { loaded == before.anchor && before.status == "playing" }
                    action == "pause" -> null
                    else -> position
                }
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
        if (audio.buffering && loaded == state.anchor && prediction?.from == state.anchor &&
            prediction?.attempted == true) audio.cancelPreload()
        if (audio.playing) anticipate(state)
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
            }, transport.connectionId.takeIf { connected })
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
            // A live edit may change the successor while the same audio reaches its end.
            // Use the server's current order only on the same synchronized connection.
            (state.queueRevision != pending.state.queueRevision && (!connected || pending.connection != transport.connectionId)) ||
            state.repeat != pending.state.repeat ||
            state.status != "playing" || state.phase in setOf("error", "blocked") || loaded != state.anchor)
            return cancelPendingEnd()
        if (work?.isActive == true || transport.status.value != SocketStatus.CONNECTED ||
            synchronizedConnection != transport.connectionId) return
        pendingEnd = null
        pending.timer.cancel()
        execute(expected = state.anchor, transition = true, timeoutMs = remaining) { before ->
            PlaybackCommand.ended(before, audio.position)
        }
    }
    fun audioFailed(code: String, retryAfterMs: Long = 0, phase: String = "stream", source: String? = null) {
        val state = current ?: return
        if (!owns(state) || state.track == null || state.status == "stopped" || state.phase in setOf("blocked", "error") ||
            (phase != "metadata" && (loaded != state.anchor || !audio.acceptsFailure(source))) || failurePending != null) return
        val now = clock.monotonic()
        val position = if (phase == "metadata") state.position else maxOf(audio.position, lastPosition)
        val incident = FailureDelivery(state, code, phase, position.coerceIn(0, 86_400_000), now,
            lastAdvance, retryAfterMs, failureBudget(state))
        failurePending = incident
        cancelPendingEnd()
        discardPrediction()
        audio.pause()
        guard.acquire(incident.remaining(now))
        Log.d("HirmosOnline", "failure=captured phase=$phase cause=$code")
        update(message = null)
        scheduleFailure()
    }

    private fun failureBudget(state: PlaybackSnapshot) = minOf(12_000L, clock.remaining(state.expiresAt),
        state.recoveryDeadline?.let(clock::remaining) ?: Long.MAX_VALUE)

    private fun retireFailure() {
        if (failurePending == null) return
        failurePending = null
        failureBackoff?.cancel()
        guard.release()
    }

    private fun confirmFailure() {
        val state = current ?: return
        val pending = failurePending ?: return
        if (!connected || !owns(state) || work?.isActive == true || !pending.suspended ||
            pending.refused || !pending.live(state)) return
        failureBackoff?.cancel()
        // An explicit check can still report after the server's automatic skip deadline.
        // The server will pause instead of skipping when the consecutive failure limit is reached.
        val window = minOf(12_000L, clock.remaining(state.expiresAt))
        pending.confirm(state, clock.monotonic(), window, fullSerial)
        guard.acquire(window)
        update(message = null)
        transport.sync()
    }

    /** Run after reduction and any in-flight user action. A mere socket connection is not a sync. */
    private fun scheduleFailure() {
        if (!active || failurePending == null || checkingFailure) return
        checkingFailure = true
        scope.launch {
            yield()
            checkingFailure = false
            val incident = failurePending ?: return@launch
            val state = current ?: return@launch
            if (!owns(state) || !incident.live(state)) {
                retireFailure()
                update()
                return@launch
            }
            val now = clock.monotonic()
            val changed = incident.changedQueue
            incident.inspect(state, now, fullSerial)
            if (incident.suspended) {
                guard.release()
                if (!changed && incident.changedQueue && incident.check(fullSerial, connected)) transport.sync()
                update()
                return@launch
            }
            if (!connected || work?.isActive == true || !incident.ready()) return@launch
            if (pauseRequested) {
                if (state.status == "paused") pauseRequested = false
                else {
                    if (!incident.pauseSent) {
                        incident.pauseSent = true
                        control("pause")
                    } else {
                        incident.stop()
                        update()
                    }
                    return@launch
                }
            }
            deliverFailure(incident, state, now)
        }
    }

    private fun deliverFailure(incident: FailureDelivery, state: PlaybackSnapshot, now: Long) {
        val serial = fullSerial
        val window = minOf(incident.remaining(now), clock.remaining(state.expiresAt))
        if (window <= 0) { incident.stop(); update(); return }
        val command = incident.command(state, now)
        update(busy = true, message = null)
        work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                Log.d("HirmosOnline", "failure=send count=${incident.sends} elapsed=${now - incident.started}")
                val reply = withTimeoutOrNull(window) { transport.deliver(command) }
                if (failurePending !== incident || !active) return@launch
                if (reply == null) {
                    Log.d("HirmosOnline", "failure=unconfirmed")
                    // Reconnecting may have already supplied the required full snapshot.
                    if (fullSerial == serial && incident.check(serial, connected)) transport.sync()
                    if (incident.sends >= 2) incident.stop()
                    else {
                        incident.delayed = true
                        failureBackoff = scope.launch {
                            delay(250L + kotlin.random.Random.nextLong(250))
                            incident.delayed = false
                            scheduleFailure()
                        }
                    }
                    return@launch
                }
                val status = reply.getString("status")
                require(status in setOf("accepted", "duplicate", "conflict"))
                Log.d("HirmosOnline", "failure=$status")
                val next = accept(reply.getJSONObject("snapshot")) ?: run { incident.stop(); return@launch }
                if (failurePending !== incident) return@launch
                if (status == "conflict") {
                    incident.conflict(next, reply.optJSONObject("error") != null)
                } else {
                    // A success must have moved the occurrence or be reflected as a notice/error.
                    // Never start the failed source again because of an inconsistent reply.
                    incident.stop(refusal = true)
                    if (incident.check(fullSerial, connected)) transport.sync()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                incident.stop()
                if (failurePending === incident && incident.check(fullSerial, connected)) transport.sync()
            } finally { finishWork() }
        }
        work?.start()
    }
    fun systemPause() { if (owns()) control("pause") }

    private fun execute(userIntent: Boolean = false, expected: PlaybackAnchor? = null, transition: Boolean = false,
        timeoutMs: Long = 12_000, reporting: Boolean = false,
        remote: RemoteTarget? = null, tap: PlaybackTap? = null, edit: QueueEdit? = null,
        build: (PlaybackSnapshot) -> PlaybackCommand) {
        if (stopped || blocked || work?.isActive == true) { if (transition) guard.release(); return }
        val before = current
        if (before == null || !connected) {
            update(message = "Esperando conexión con el servidor."); if (transition) guard.release(); return
        }
        if (expected != null && before.anchor != expected) { if (transition) guard.release(); return }
        val connection = transport.connectionId
        if (userIntent) pauseRequested = false
        if (reporting) update(busy = true, reporting = true) else update(busy = true, message = null)
        work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withTimeout(timeoutMs) {
                    var basis: PlaybackSnapshot = before
                    for (logicalAttempt in 0..1) {
                        if (tap != null && (!connected || connection != transport.connectionId ||
                                !matches(tap) || !matches(tap, basis))) {
                            update(message = "La reproducción cambió. Vuelve a intentarlo.")
                            return@withTimeout
                        }
                        if (remote != null && (!connected || remoteTarget() != remote || remoteTarget(basis) != remote)) {
                            update(message = "Cambió la reproducción en el otro dispositivo.")
                            return@withTimeout
                        }
                        val command = if (edit == null) build(basis) else {
                            // Keep large album references and bulk moves off the audio dispatcher.
                            val prepared = withContext(Dispatchers.Default) { build(basis) }
                            if (!connected || connection != transport.connectionId || current?.queueBasis != edit.basis) {
                                notifyQueue(CHANGED_QUEUE, true)
                                return@withTimeout
                            }
                            prepared
                        }
                        if (command.event == "playback:claim") metrics?.claim(PlaybackMetrics.Claim.REQUEST)
                        if (transition) {
                            metrics?.requesting()
                            Log.d("HirmosOnline", "advance=request")
                        }
                        val reply = transport.deliver(command)
                        if (transition) Log.d("HirmosOnline", "advance=" + if (reply == null) "unconfirmed" else "reply")
                        if (reply == null) {
                            if (command.event == "playback:claim") metrics?.claim(PlaybackMetrics.Claim.FAILED)
                            if (edit != null) notifyQueue(UNKNOWN_EDIT, true)
                            else update(message = "No pudimos confirmar la orden. Conservamos el estado del servidor.")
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
                        val next = accept(acknowledged) ?: run {
                            if (edit != null && !stopped) notifyQueue(UNKNOWN_EDIT, true)
                            return@withTimeout
                        }
                        if (edit != null) {
                            val error = reply.optJSONObject("error")
                            if (status == "conflict" || error != null)
                                notifyQueue(queueError(error?.optString("code"), error?.opt("message")), true)
                            else notifyQueue(edit.operation.confirmed(before, reply))
                            // accept() already reconciled the server snapshot, including broadcasts
                            // that overtook this ACK. A structure-only edit cannot claim the lease.
                            return@withTimeout
                        }
                        if (status != "conflict") {
                            // This flag fences an in-flight command, not future remote controls.
                            // Once our pause was durably confirmed, a newer remote Play may resume.
                            val sent = JSONObject(command.body)
                            if (!pendingPause && acknowledged.getString("status") == "paused" &&
                                ((command.event == "playback:control" && sent.optString("action") == "pause") ||
                                    (command.event == "playback:update" && sent.optString("status") == "paused"))) pauseRequested = false
                            // Duplicate ACKs can contain a newer session snapshot. A free Play can
                            // grant exactly the next epoch for this occurrence, never another one.
                            val resumed = tap?.output != Output.FREE || (connected && connection == transport.connectionId &&
                                next.session == before.session && next.track == before.track &&
                                next.anchor == before.anchor.copy(epoch = before.anchor.epoch + 1) &&
                                next.status == "playing" && next.phase !in setOf("blocked", "error", "awaiting_interaction"))
                            if (userIntent && resumed && next.owner == deviceId && !pauseRequested &&
                                next.session == acknowledged.getString("sessionId") &&
                                next.anchor.epoch == acknowledged.getLong("leaseEpoch") &&
                                next.anchor.attempt == acknowledged.optInt("attempt", 0) &&
                                next.anchor.item == acknowledged.optString("currentQueueItemId") &&
                                next.anchor.instance == acknowledged.optString("playbackInstanceId")) permitEpoch = next.anchor.epoch
                            if (command.event in setOf("playback:select-context", "playback:select-favorites", "playback:select-playlist"))
                                pendingSelection = null
                            if (command.event == "playback:select-playlist" && reply.has("notice"))
                                update(message = "Se omitieron canciones repetidas o ausentes. La playlist se conserva.")
                            if (command.event == "playback:select-favorites" && reply.has("notice"))
                                update(message = "Hay favoritos que ya no están disponibles. Siguen en tu colección.")
                            if (pendingSelection == null) projection.mutable.value = projection.state.value.copy(replaceQueueRevision = null)
                            reconcile(); loading?.join()
                            return@withTimeout
                        }
                        val error = reply.optJSONObject("error")?.optString("code")
                        if (command.event == "playback:queue-edit") {
                            update(message = queueError(error, reply.optJSONObject("error")?.opt("message")))
                            return@withTimeout
                        }
                        if (error == "FAVORITES_NOT_READY" || error == "PLAYLIST_NOT_READY") {
                            keepQueue()
                            val detail = reply.optJSONObject("error")?.opt("message") as? String
                            update(message = detail?.takeIf { it.length in 1..200 }
                                ?: if (error == "PLAYLIST_NOT_READY") "Actualiza la playlist. Conservamos la cola anterior."
                                else "No pudimos reproducir Favoritos. Conservamos la cola anterior.")
                            return@withTimeout
                        }
                        if (error == "QUEUE_REPLACE_CONFIRMATION") {
                            if (next.queueRevision != acknowledged.getLong("queueRevision") ||
                                next.session != acknowledged.getString("sessionId")) {
                                keepQueue()
                                notifyQueue(CHANGED_QUEUE, true)
                                return@withTimeout
                            }
                            replacementBasis = next.queueBasis
                            projection.mutable.value = projection.state.value.copy(replaceQueueRevision = next.queueRevision,
                                canAppendInstead = pendingSelection is PlaybackSelection || pendingSelection is PlaylistSelection)
                            update(message = "La cola tiene cambios manuales. Confirma si quieres reemplazarla."); return@withTimeout
                        }
                        // Only a version-only conflict of the same execution/queue can be rebased once.
                        if (tap?.output != Output.FREE && command.event != "playback:queue-edit" && logicalAttempt == 0 && error.isNullOrEmpty() && next.session == before.session &&
                            next.anchor == before.anchor && next.queueRevision == before.queueRevision &&
                            (!transition || (owns(next) && !pauseRequested && next.status == "playing" &&
                                next.repeat == before.repeat && next.phase !in setOf("error", "blocked")))) { basis = next; continue }
                        update(message = if (error == "RETRY_LATER") "El servidor pidió esperar antes de reintentar."
                            else "El estado cambió en otro dispositivo. Revisa la cola y vuelve a intentar.")
                        return@withTimeout
                    }
                }
            } catch (_: TimeoutCancellationException) {
                if (!stopped) {
                    transport.sync()
                    if (edit != null) notifyQueue(UNKNOWN_EDIT, true)
                    else update(message = "No pudimos confirmar la orden a tiempo.")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { terminal("No pudimos interpretar la respuesta de reproducción.") }
            finally {
                if (transition) {
                    guard.release()
                    if (prediction?.from == expected) discardPrediction()
                }
                finishWork()
            }
        }
        work?.start()
    }

    private fun finishWork() {
        if (stopped) return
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
        scheduleFailure()
    }

    private suspend fun accept(wire: JSONObject, connection: Long? = null): PlaybackSnapshot? {
        if (stopped || blocked) return null
        val entered = metrics?.control?.entering()
        return try { reduction.withLock {
            if (!active || connection != null && connection != transport.connectionId) return@withLock null
            val next = withContext(Dispatchers.Default) { reducer.accept(wire) }
            if (!active || connection != null && connection != transport.connectionId) return@withLock null
            if (next == null) { transport.sync(); return@withLock null }
            if (connection != null && connection == transport.connectionId && transport.status.value == SocketStatus.CONNECTED &&
                wire.optJSONArray("queue") != null && wire.getLong("revision") == next.revision) {
                fullSerial++
                synchronizedConnection = connection
                transport.queueAccepted(connection)
            }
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
            // Ownership is fenced even while the metadata lookup has not loaded a player.
            // A later snapshot on the same epoch cannot undo a loss of permission.
            if (old?.session != null && old.session != next.session || !owns(next)) permitEpoch = null
            val finishPause = old?.status == "playing" && next.status == "paused" && next.phase == "paused" &&
                old.session == next.session && old.anchor == next.anchor && owns(next) &&
                loaded == next.anchor && !pauseRequested && failurePending == null && ended != next.anchor
            current = next
            resumePendingEnd()
            reconcile()
            if (finishPause) {
                // A remote pause carries no audio position. Do not wait for a full heartbeat.
                lastReport = clock.monotonic() - 5_000
                reportIfDue(next, clock.monotonic())
            }
            scheduleFailure()
            next
        } } catch (e: CancellationException) { throw e }
        catch (_: Exception) { terminal("El servidor envió un estado incompatible. Actualiza la aplicación."); null }
    }
    private fun reconcile() {
        val state = current ?: return
        prediction?.let { plan ->
            if (!owns(state) || pauseRequested || !plan.compatible(state) ||
                (state.anchor != plan.from && !plan.confirmed(state))) discardPrediction()
        }
        failurePending?.let { incident ->
            if (owns(state) && incident.live(state)) {
                audio.pause()
                update()
                return
            }
            Log.d("HirmosOnline", "failure=retired phase=${state.phase} elapsed=${clock.monotonic() - incident.started}")
            retireFailure()
        }
        if (!owns(state) || state.track == null || state.status == "stopped") {
            if (projection.state.value.track?.id != state.track) projection.mutable.value = projection.state.value.copy(track = null)
            loading?.cancel(); loading = null; loadingAnchor = null; loaded = null; guard.release(); audio.clear(); update(); return
        }
        if (state.phase in setOf("error", "blocked")) {
            loading?.cancel(); audio.pause(); update(message = null); return
        }
        if (loaded != state.anchor) {
            if (loadingAnchor == state.anchor && loading?.isActive == true) { update(); return }
            loading?.cancel(); loaded = null; audio.clear(); ended = null; lastAdvance = clock.monotonic()
            val anchor = state.anchor
            loadingAnchor = anchor
            projection.mutable.value = projection.state.value.copy(track = null)
            loading = scope.launch {
                try {
                    // Share a pending lookup only with the exact entry the server confirmed.
                    prediction?.takeIf { it.confirmed(state) }?.lookupJob?.join()
                    ensureActive()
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
        if (pauseRequested || state.status != "playing" || state.anchor == ended || state.phase in setOf("error", "blocked") || failurePending != null)
            audio.pause()
        else if (!audio.wantsPlayback) { lastAdvance = clock.monotonic(); lastPosition = audio.position; audio.play() }
    }
    private fun tick() {
        val state = current ?: return
        resumePendingEnd()
        if (!owns(state)) {
            permitEpoch = null
            if (failurePending != null) { retireFailure(); update() }
            if (state.retryAt != null && projection.state.value.retryWaitMs > 0) update()
            discardPrediction()
            if (connected && state.owner != null && clock.remaining(state.expiresAt) == 0L) {
                val expired = RemoteTarget(state.session, state.anchor)
                if (expired != refreshedLease) {
                    refreshedLease = expired
                    transport.sync()
                    update()
                }
            } else refreshedLease = null
            if (loaded != null || loadingAnchor != null) {
                loading?.cancel(); loading = null; loadingAnchor = null
                loaded = null; guard.release(); audio.clear()
                update(message = "El control local terminó. Puedes volver a tomarlo aquí.") }
            else {
                val displayed = projection.state.value
                val remote = displayed.remote ?: return
                if (clock.remaining(state.expiresAt) == 0L) update()
                else if (connected && state.status == "playing") {
                    // This is only a UI clock. Never refresh the local MediaSession on a remote tick.
                    val position = displayPosition(state, remote, true)
                    if (displayed.positionMs != position) projection.mutable.value = displayed.copy(positionMs = position)
                }
            }
            return
        }
        val now = clock.monotonic()
        if (failurePending != null) { scheduleFailure(); update(); return }
        val position = audio.position
        anticipate(state)
        if (audio.suppressed || state.status != "playing" || pauseRequested) lastAdvance = now
        if (audio.playing && position > lastPosition + 100) { lastAdvance = now; lastPosition = position }
        if (loaded == state.anchor && state.status == "playing" && state.phase !in setOf("error", "blocked") && !pauseRequested && !audio.suppressed &&
            !audio.ended && failurePending == null && now - lastAdvance > 25_000) audioFailed("service_unavailable")
        reportIfDue(state, now)
        update()
    }

    private fun reportIfDue(state: PlaybackSnapshot, now: Long) {
        // A background heartbeat has no user to warn. Once the new queue is authoritative,
        // send the current position on the next tick, never a report for the old connection.
        if (connected && owns(state) && now - lastReport >= 5000 && work?.isActive != true && loaded == state.anchor &&
            state.phase !in setOf("error", "blocked") && ended != state.anchor && failurePending == null) {
            lastReport = now
            execute(expected = state.anchor, reporting = true) { before -> PlaybackCommand.create("update", before) {
                put("anchor", before.anchor.json()); put("leaseEpoch", before.anchor.epoch)
                put("status", if (pauseRequested) "paused" else before.status)
                put("positionMs", audio.position.coerceIn(0, 86_400_000))
                put("renderPhase", when { audio.playing -> "playing"; audio.buffering -> "buffering"; else -> "paused" })
            } }
        }
    }
    private fun update(busy: Boolean = projection.state.value.busy, connected: Boolean = this.connected,
        message: String? = projection.state.value.message, reporting: Boolean = busy && projection.state.value.reporting) {
        if (stopped) return
        val remote = remoteTarget()
        projection.mutable.value = projection.state.value.copy(active = !stopped, busy = busy, connected = connected, reporting = reporting,
            connecting = active && !connected, recoverable = blocked && transport.recoverableClose,
            snapshot = current, ownsAudio = owns(), playing = owns() && audio.playing, recoverableLease = canRecover(current),
            remote = remote, positionMs = displayPosition(current, remote, connected), message = message,
            failureDelivery = failurePending?.let {
                when {
                    it.refused -> FailureStatus.REFUSED
                    it.changedQueue -> FailureStatus.QUEUE_CHANGED
                    it.suspended -> FailureStatus.UNCERTAIN
                    else -> FailureStatus.PENDING
                }
            },
            retryWaitMs = clock.waitRemaining(current?.retryAt),
            noticeTitles = current?.failures?.mapNotNull { row ->
                metadata[row.track]?.title?.let { row.track to it }
            }?.toMap().orEmpty(),
            undoDeadline = current?.undo?.let { clock.remaining(it.expiresAt) }?.takeIf { it > 0 }
                ?.let { clock.monotonic() + it })
        changed()
    }
    private fun terminal(message: String) {
        if (stopped || blocked) return
        blocked = true
        retireFailure()
        discardPrediction()
        cancelPendingEnd()
        permitEpoch = null; pendingPause = false; pendingControl = null; work?.cancel(); loading?.cancel(); loaded = null; guard.release(); audio.clear()
        releaseTransport()
        update(message = message, busy = false, connected = false)
        Log.w("HirmosOnline", "provider=hirmos outcome=terminal")
    }
    suspend fun detach() {
        retireFailure()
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
        retireFailure()
        stopped = true; permitEpoch = null
        // Disconnect the UI before any cleanup can fail or call back into the player.
        projection.clearEdits()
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
