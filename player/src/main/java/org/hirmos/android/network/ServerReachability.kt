package org.hirmos.android.network

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.random.Random

/** Only changes that can affect routing are relevant, never signal strength or bandwidth. */
internal data class NetworkPath(val handle: Long?, val vpn: Boolean = false, val validated: Boolean = false,
    val transports: Int = 0, val blocked: Boolean = false)

internal data class ServerLink(val path: NetworkPath, val failure: Health? = null, val checking: Boolean = false,
    val retryAt: Long = 0, val restoring: Boolean = false) {
    val route get() = path.handle.takeIf { failure == null && !restoring }
    val noRoute get() = path.handle == null
}

/**
 * A hint from Android is not a verdict about the configured server. On the main dispatcher,
 * coalesce hints into one cancellable check and at most one retry. Never send a user command here.
 */
internal class ServerReachability(
    private val scope: CoroutineScope,
    initial: NetworkPath,
    private val probe: suspend (String) -> HealthResult,
    private val observe: (Health, Long) -> Unit = { _, _ -> },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val settleMs: Long = 200,
    private val backoff: () -> Long = { 2_000L + Random.nextLong(500) },
) {
    private val mutable = MutableStateFlow(ServerLink(initial))
    val state = mutable.asStateFlow()
    val route = state.map { it.route }.stateIn(scope, SharingStarted.Eagerly, initial.handle)
    private var access: AccessRecord? = null
    private var work: Job? = null
    private var generation = 0L
    private var lastCheck: Long? = null
    // A change of default network cancels the job, not the server's deadline or the retry budget.
    private var retryPending = false

    fun bind(current: AccessRecord?) {
        if (access === current) return
        cancel()
        access = current
        retryPending = false
        mutable.value = ServerLink(state.value.path)
        lastCheck = null
        // The successful session request already proved the server is there.
    }

    fun change(next: NetworkPath) {
        val prior = state.value
        if (next == prior.path) return
        cancel()
        // A VPN may immediately republish a network after onLost, while its radios are still off.
        // Keep this profile on its saved music until the new path has answered.
        val restoring = prior.route == null && next.handle != null && access != null &&
            (retryPending || now() >= prior.retryAt)
        mutable.value = ServerLink(next, prior.failure,
            retryAt = prior.retryAt, restoring = restoring)
        if (next.handle != null && access != null) start()
    }

    /** Covers VPNs which retain their handle AND their capabilities after the radios are disabled. */
    fun radiosChanged() {
        cancel()
        start()
    }

    fun foreground() {
        val current = state.value
        if (current.restoring && work?.isActive != true) retry()
        else if (current.failure == Health.TEMPORARY && lastCheck?.let { now() - it >= 5_000 } == true) retry()
        else if (current.path.vpn || !current.path.validated || current.path.blocked) suspect()
    }

    /** Authenticated reads, ACK deadlines and socket events may fail together on the same path. */
    fun suspect(source: AccessRecord? = access) {
        if (source !== access || work?.isActive == true || state.value.failure != null) return
        if (lastCheck?.let { now() - it < 1_500 } == true) return
        start()
    }

    fun retry() {
        if (work?.isActive == true || now() < state.value.retryAt) return
        cancel()
        start()
    }

    private fun cancel() {
        generation++
        work?.cancel()
        work = null
        mutable.value = state.value.copy(checking = false)
    }

    private fun start() {
        val profile = access ?: return
        if (state.value.noRoute || (!retryPending && now() < state.value.retryAt)) return
        val epoch = ++generation
        work = scope.launch {
            delay(settleMs)
            val firstAttempt = if (retryPending) 1 else 0
            for (attempt in firstAttempt..1) {
                if (attempt == 1) delay((state.value.retryAt - now()).coerceAtLeast(0))
                if (generation != epoch || profile !== access) return@launch
                retryPending = false
                mutable.value = state.value.copy(checking = true)
                val began = now()
                val reply = probe(profile.server)
                ensureActive()
                if (generation != epoch || profile !== access) return@launch
                val finished = now()
                lastCheck = finished
                observe(reply.health, finished - began)
                val failure = when (reply.health) {
                    Health.LIVE, Health.UNSUPPORTED -> null
                    else -> reply.health
                }
                retryPending = reply.health == Health.TEMPORARY && attempt == 0 && reply.retryAfterMs <= 3_000
                val wait = if (retryPending) maxOf(backoff(), reply.retryAfterMs) else reply.retryAfterMs
                mutable.value = state.value.copy(failure = failure, checking = false, restoring = false,
                    retryAt = if (wait > 0) finished + wait else 0)
                if (!retryPending) return@launch
            }
        }
    }
}
