package org.hirmos.android.network

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class ServerReachabilityTest {
    private val access = AccessRecord("https://music.example.test", SessionInfo(
        Account("one", "listener@example.test", "Test", "user"), 1), null)
    private val wifi = NetworkPath(1, validated = true, transports = 1)
    private val vpn = NetworkPath(2, vpn = true, validated = true, transports = 1)
    private val live = HealthResult(Health.LIVE)
    private val down = HealthResult(Health.TEMPORARY)

    private fun exercise(body: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(4_000) {
            try { body() } finally { coroutineContext.cancelChildren() }
        }
    }

    @Test fun staleVpnWithUnchangedHandleGoesLocalAndHasABoundedRecovery() = exercise {
        var requests = 0
        val monitor = ServerReachability(this, vpn, { host ->
            assertEquals(access.server, host)
            if (++requests <= 2) down else live
        }, settleMs = 0, backoff = { 20L })
        monitor.bind(access)
        monitor.radiosChanged()
        monitor.route.first { it == null }
        assertFalse(monitor.state.value.noRoute)
        assertEquals(Health.TEMPORARY, monitor.state.value.failure)
        delay(100)
        repeat(20) { monitor.suspect(access) }
        assertEquals(2, requests)
        monitor.retry()
        monitor.route.first { it == vpn.handle }
        assertEquals(3, requests)
        assertNull(monitor.state.value.failure)
    }

    @Test fun offlineNeverCallsServerAndNoProbeWhenProfileIsParked() = exercise {
        var requests = 0
        val monitor = ServerReachability(this, wifi, { requests++; live }, settleMs = 0)
        monitor.bind(access)
        monitor.foreground()
        monitor.change(NetworkPath(null))
        monitor.radiosChanged()
        monitor.suspect(access)
        monitor.retry()
        monitor.route.first { it == null }
        assertTrue(monitor.state.value.noRoute)
        monitor.bind(null)
        monitor.change(vpn)
        monitor.foreground()
        monitor.radiosChanged()
        delay(10)
        assertEquals(0, requests)
    }

    @Test fun lanWithoutInternetValidationAndWifiInAirplaneModeCanStillReachHirmos() = exercise {
        var requests = 0
        val monitor = ServerReachability(this, wifi, { requests++; live }, settleMs = 1)
        monitor.bind(access)
        monitor.change(wifi.copy(validated = false))
        monitor.radiosChanged()
        monitor.foreground()
        delay(50)
        assertEquals(1, requests)
        assertEquals(wifi.handle, monitor.state.value.route)
    }

    @Test fun returningVpnDoesNotOfferOnlineControlsBeforeTheNewPathAnswers() = exercise {
        val reply = CompletableDeferred<HealthResult>()
        val monitor = ServerReachability(this, vpn, { reply.await() }, settleMs = 1)
        monitor.bind(access)
        monitor.change(NetworkPath(null))
        monitor.route.first { it == null }
        monitor.change(vpn)
        assertNull(monitor.state.value.route)
        assertTrue(monitor.state.value.restoring)
        // The second Android callback can arrive while the first check is pending.
        monitor.change(vpn.copy(validated = false))
        monitor.state.first { it.checking }
        assertNull(monitor.route.value)
        reply.complete(live)
        monitor.route.first { it == vpn.handle }
        assertFalse(monitor.state.value.restoring)
    }

    @Test fun delayedResultCannotDisableANewNetworkOrAnotherAccount() = exercise {
        val sent = CompletableDeferred<Unit>()
        val wait = CompletableDeferred<Unit>()
        var count = 0
        val monitor = ServerReachability(this, vpn, {
            count++
            if (count == 1) {
                sent.complete(Unit)
                withContext(NonCancellable) { wait.await() }
                down
            } else live
        }, settleMs = 0)
        monitor.bind(access)
        monitor.foreground()
        sent.await()
        monitor.change(wifi)
        monitor.route.first { it == wifi.handle }
        wait.complete(Unit)
        yield()
        assertEquals(wifi.handle, monitor.state.value.route)
        monitor.bind(access.withoutToken())
        monitor.suspect(access)
        yield()
        assertEquals(2, count)
    }

    @Test fun coalescesConcurrentFailuresAndCancelsRecoveryWhenNetworkIsGone() = exercise {
        var requests = 0
        val monitor = ServerReachability(this, vpn, { requests++; down }, settleMs = 1, backoff = { 75L })
        monitor.bind(access)
        repeat(30) { monitor.suspect(access) }
        monitor.route.first { it == null }
        monitor.change(NetworkPath(null))
        delay(120)
        assertEquals(1, requests)
        assertTrue(monitor.state.value.noRoute)
    }

    @Test fun changeDuringRetryAfterKeepsOneScheduledCheckOnTheLatestPath() = exercise {
        val calls = mutableListOf<Long>()
        val monitor = ServerReachability(this, wifi, {
            calls += System.nanoTime()
            if (calls.size == 1) HealthResult(Health.TEMPORARY, 180) else live
        }, settleMs = 1, backoff = { 10L })
        monitor.bind(access)
        monitor.suspect()
        val wait = monitor.state.first { it.failure == Health.TEMPORARY }.retryAt
        monitor.change(NetworkPath(null))
        monitor.change(vpn)
        monitor.change(vpn.copy(validated = false))
        monitor.radiosChanged()
        monitor.retry()
        assertEquals(wait, monitor.state.value.retryAt)
        assertNull(monitor.state.value.route)
        monitor.state.first { it.route == vpn.handle }
        assertEquals(2, calls.size)
        assertTrue(calls.last() / 1_000_000 >= wait)
        assertFalse(monitor.state.value.restoring)
    }

    @Test fun replacingTheWaitCannotGrantAnExtraRetryOrLeakItToAnotherProfile() = exercise {
        var calls = 0
        val monitor = ServerReachability(this, wifi, { calls++; down }, settleMs = 1, backoff = { 60L })
        monitor.bind(access)
        monitor.suspect()
        monitor.state.first { it.failure == Health.TEMPORARY }
        monitor.change(vpn)
        monitor.state.first { it.failure == Health.TEMPORARY && it.retryAt == 0L }
        delay(100)
        assertEquals(2, calls)
        assertFalse(monitor.state.value.restoring)
        monitor.retry()
        monitor.state.first { it.retryAt != 0L }
        monitor.change(wifi)
        monitor.bind(null)
        monitor.bind(access.withoutToken())
        delay(100)
        assertEquals(3, calls)
        assertEquals(0L, monitor.state.value.retryAt)
        assertEquals(wifi.handle, monitor.state.value.route)
    }

    @Test fun serverWaitAndPermanentFailuresCannotCauseAnAutomaticLoop() = exercise {
        var time = 5_000L
        var count = 0
        val monitor = ServerReachability(this, vpn, {
            if (++count == 1) HealthResult(Health.TEMPORARY, 30_000) else HealthResult(Health.TLS)
        }, now = { time }, settleMs = 0, backoff = { 1L })
        monitor.bind(access)
        monitor.radiosChanged()
        monitor.state.first { it.failure == Health.TEMPORARY }
        assertEquals(35_000L, monitor.state.value.retryAt)
        monitor.retry()
        monitor.radiosChanged()
        monitor.change(NetworkPath(null))
        monitor.change(wifi)
        delay(20)
        assertEquals(1, count)
        assertEquals(35_000L, monitor.state.value.retryAt)
        assertFalse(monitor.state.value.restoring)
        assertEquals(Health.TEMPORARY, monitor.state.value.failure)
        assertNull(monitor.state.value.route)
        time += 30_000
        monitor.retry()
        monitor.state.first { it.failure == Health.TLS }
        assertEquals(0L, monitor.state.value.retryAt)
        delay(20)
        assertEquals(2, count)
        assertNull(monitor.state.value.route)
    }
}
