package org.hirmos.android

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request as HttpRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.hirmos.android.network.*
import org.hirmos.android.online.*
import org.hirmos.android.playback.playbackTap
import org.hirmos.android.playback.toBundle
import org.hirmos.android.ui.miniMessage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@RunWith(AndroidJUnit4::class)
class OnlinePlaybackTest {
    @Test fun connectingAndRecoveringAreNotManualReconnectionPrompts() = trial { h ->
        h.await { h.view.state.value.connecting }
        assertFalse(h.view.state.value.manualReconnect)
        h.start()
        assertFalse(h.view.state.value.connecting)
        onMain { h.transport.status.value = SocketStatus.DISCONNECTED }
        h.await { h.view.state.value.connecting }
        assertTrue(h.audio.playing)
        assertFalse(h.view.state.value.manualReconnect)
        onMain { h.transport.reconnect() }
        assertFalse(h.view.state.value.connected)
        assertEquals(1L, h.transport.accepted)
        onMain { h.receive(wire(1, owner = DEVICE)) }
        h.emit(wire(3, owner = DEVICE).also { it.remove("queue") })
        assertFalse(h.view.state.value.connected)
        assertEquals(1L, h.transport.accepted)
        h.emit(wire(4, owner = DEVICE))
        h.await { h.view.state.value.connected }
        assertEquals(2L, h.transport.accepted)
        assertFalse(h.view.state.value.manualReconnect)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun timeoutAllowsFreshForegroundConnectionWithoutClaimOrPlayback() = trial { h ->
        h.start()
        onMain {
            h.transport.recoverableClose = true
            h.terminal("No pudimos reconectar.")
        }
        val state = h.view.state.value
        assertTrue(state.automaticReconnect)
        assertFalse(state.playing || state.ownsAudio || state.connected)
        assertFalse(h.audio.playing)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun authorizationOrProtocolFailureNeedsUserAction() = trial { h ->
        h.start()
        onMain { h.terminal("Acceso rechazado") }
        assertTrue(h.view.state.value.manualReconnect)
        assertFalse(h.view.state.value.automaticReconnect)
        assertEquals(PlaybackMetrics.Channel.AUTH, failureCategory(JSONObject().put("message", "Authentication required")))
        assertEquals(PlaybackMetrics.Channel.AUTH, failureCategory(Exception("Device unavailable")))
        assertEquals(PlaybackMetrics.Channel.CONFIGURATION, failureCategory("Playback client update required"))
        assertEquals(PlaybackMetrics.Channel.TLS, failureCategory(Exception(javax.net.ssl.SSLHandshakeException("tls"))))
        assertNull(failureCategory(JSONObject().put("message", "Service unavailable")))
        assertNull(failureCategory(java.net.SocketTimeoutException()))
    }

    @androidx.media3.common.util.UnstableApi
    @Test fun diagnosticReadsAreBoundedToTheAuthorizedStreamAndHaveNoIdentifiers() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Range", "bytes 9-11/12")
                .body("end").build())
            server.startLoopback()
            val origin = server.loopbackUrl
            val url = origin + "api/music/tracks/private-track/stream?playbackRequest=private-request"
            val access = AccessRecord(origin, SessionInfo(Account("id", "private@example.test", "name", "user"),
                Long.MAX_VALUE), "auth=private-cookie; Path=/")
            val metrics = PlaybackMetrics { 0L }
            val media = AuthenticatedMediaSource(androidx.test.core.app.ApplicationProvider.getApplicationContext(), true)
            val item = androidx.media3.common.MediaItem.fromUri(url)
            val spec = androidx.media3.datasource.DataSpec.Builder().setUri(url).setPosition(9).build()
            val source = media.streams.createDataSource()
            try {
                media.authorize(url, access, metrics.stream())
                assertEquals(3L, source.open(spec))
                val data = ByteArray(3)
                assertEquals(3, source.read(data, 0, data.size))
                assertEquals("end", data.decodeToString())
                media.retire(item)
                source.close()
                val sent = server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals("bytes=9-", sent?.headers?.get("Range"))
                assertEquals("auth=private-cookie", sent?.headers?.get("Cookie"))
                assertEquals("close", sent?.headers?.get("Connection"))
                val rows = metrics.snapshot()
                assertTrue(rows.any { "event=headers n=1 code=206 h2=false length=3" in it })
                assertTrue(rows.any { "event=first n=1 offset=9" in it })
                assertTrue(rows.any { "event=read n=1 offset=9 bytes=3" in it })
                assertTrue(rows.none { "private" in it || "http:" in it || "auth=" in it })
                try { source.open(spec); fail("Retired stream was allowed") } catch (_: java.io.IOException) {}
                assertEquals(1, server.requestCount)
            } finally { source.close(); media.close() }
        }
    }

    @androidx.media3.common.util.UnstableApi
    @Test fun speculativeReadClosesAtThePrefixAndPromotionContinuesAtTheNextByte() =
        checkPromotion(null)

    @androidx.media3.common.util.UnstableApi
    @Test fun promotionDuringTheFirstRangeExposesCachedBytesBeforeTheResponseEnds() =
        checkPromotion(64 * 1024)

    @androidx.media3.common.util.UnstableApi
    @Test fun promotionAtHeadersStreamsTheEntireOpenRangeWithoutAnotherRequest() =
        checkPromotion(0)

    @androidx.media3.common.util.UnstableApi
    private fun checkPromotion(promoteAt: Int?) {
        MockWebServer().use { server ->
            val n = 2 * 1024 * 1024
            val prefix = "0123456789abcdefghijk".repeat(n / 21 + 1).take(n)
            server.enqueue(MockResponse.Builder().code(206)
                .addHeader("Content-Range", "bytes 0-${n - 1}/${n + 3}").body(prefix).build())
            server.enqueue(MockResponse.Builder().code(206)
                .addHeader("Content-Range", "bytes $n-${n + 2}/${n + 3}").body("bcd").build())
            server.startLoopback()
            val origin = server.loopbackUrl
            val url = origin + "api/music/tracks/example/stream?playbackRequest=request"
            val access = AccessRecord(origin, SessionInfo(Account("id", "private@example.test", "name", "user"),
                Long.MAX_VALUE), "auth=private-cookie; Path=/")
            val metrics = PlaybackMetrics { 0L }
            val media = AuthenticatedMediaSource(androidx.test.core.app.ApplicationProvider.getApplicationContext(), true)
            val item = androidx.media3.common.MediaItem.fromUri(url)
            val spec = androidx.media3.datasource.DataSpec.Builder().setUri(url).build()
            val source = media.streams.createDataSource()
            try {
                media.authorize(url, access, metrics.stream(), speculative = true)
                var received = 0
                if (promoteAt != null) {
                    // Trigger on an exact transfer boundary without relying on thread timing.
                    source.addTransferListener(object : TransferListener {
                        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                            if (promoteAt == 0) media.promote(item)
                        }
                        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean,
                            bytesTransferred: Int) {
                            val before = received
                            received += bytesTransferred
                            if (before < promoteAt && received >= promoteAt) media.promote(item)
                        }
                    })
                }
                assertEquals(n + 3L, source.open(spec))
                assertEquals(1, server.requestCount)
                if (promoteAt == null) {
                    assertTrue(metrics.snapshot().any { "event=read n=1 offset=0 bytes=$n" in it })
                } else {
                    assertTrue(received in promoteAt until n)
                    assertFalse(metrics.snapshot().any { "event=read" in it })
                }
                val bytes = ByteArray(n + 3)
                val beforeRead = received
                var read = source.read(bytes, 0, 128)
                assertTrue(read in 1..128)
                if (beforeRead > 0) assertEquals(beforeRead, received)
                if (promoteAt == null) media.promote(item)
                assertEquals(1, server.requestCount)
                while (read < bytes.size) {
                    val count = source.read(bytes, read, bytes.size - read)
                    assertTrue(count > 0)
                    read += count
                }
                assertEquals(-1, source.read(bytes, 0, 1))
                assertEquals(1, metrics.snapshot().count { "event=read n=1 offset=0 bytes=$n" in it })
                assertEquals(prefix + "bcd", bytes.decodeToString())
                assertEquals(2, server.requestCount)
                for (range in listOf("bytes=0-${n - 1}", "bytes=$n-")) {
                    val request = server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)
                    assertEquals(range, request?.headers?.get("Range"))
                    assertEquals("auth=private-cookie", request?.headers?.get("Cookie"))
                }
            } finally { source.close(); media.close() }
        }
    }

    @androidx.media3.common.util.UnstableApi
    @Test fun unexpectedPreloadRangeCanNeverReplaceTheBeginningOfATrack() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Range", "bytes 1-3/4").body("bad").build())
            server.enqueue(MockResponse.Builder().code(200).body("ignored").build())
            server.enqueue(MockResponse.Builder().code(200).body("play").build())
            server.startLoopback()
            val origin = server.loopbackUrl
            val url = origin + "api/music/tracks/example/stream"
            val access = AccessRecord(origin, SessionInfo(Account("id", "private@example.test", "name", "user"),
                Long.MAX_VALUE), "auth=private-cookie; Path=/")
            val metrics = PlaybackMetrics { 0L }
            val media = AuthenticatedMediaSource(androidx.test.core.app.ApplicationProvider.getApplicationContext(), true)
            val item = androidx.media3.common.MediaItem.fromUri(url)
            val spec = androidx.media3.datasource.DataSpec.Builder().setUri(url).build()
            val source = media.streams.createDataSource()
            try {
                media.authorize(url, access, metrics.stream(), speculative = true)
                repeat(2) {
                    try { source.open(spec); fail("Invalid prefix was accepted") }
                    catch (_: PreloadDataSource.InvalidPreload) {}
                    finally { source.close() }
                }
                media.retire(item)
                media.authorize(url, access, metrics.stream())
                assertEquals(4L, source.open(spec))
                val data = ByteArray(4)
                assertEquals(4, source.read(data, 0, 4))
                assertEquals("play", data.decodeToString())
                assertEquals(3, server.requestCount)
            } finally { source.close(); media.close() }
        }
    }

    @Test fun peerCloseReachesEngineWithoutWaitingForTcpTimeout() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("before-close")
                    webSocket.close(1001, "leaving")
                }
            }).build())
            server.startLoopback()
            val message = CompletableDeferred<String>()
            val closed = CompletableDeferred<Int>()
            val request = HttpRequest.Builder().url(server.loopbackUrl).build()
            val socket = PlaybackWebSockets(OkHttpClient()).newWebSocket(request, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { message.complete(text) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(code) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    closed.completeExceptionally(t)
                }
            })
            try {
                assertEquals(1001, withTimeout(4000) { closed.await() })
                assertEquals("before-close", withTimeout(1000) { message.await() })
            } finally { socket.cancel() }
        }
    }
    @Test fun partialQueueRevisionAndStaleSnapshots() {
        val reducer = SnapshotReducer()
        val original = reducer.accept(wire())!!
        assertEquals(1L, reducer.accept(wire(0))!!.revision)
        val partial = wire(2).apply { remove("queue") }
        assertSame(original.queue, reducer.accept(partial)!!.queue)
        assertNull(reducer.accept(wire(3).apply { remove("queue"); put("queueRevision", 2) }))
        assertNull(reducer.accept(wire(3).apply { remove("queue"); put("sessionId", OTHER) }))
        assertEquals(2L, reducer.value!!.revision)
        reducer.clear()
        assertNull(reducer.accept(partial))
    }
    @Test fun rejectsProtocolAndMismatchedCurrentEntry() {
        for (bad in listOf(wire().put("protocolVersion", 5), wire().put("currentTrackRef", "unexpected"))) {
            try { SnapshotReducer().accept(bad); fail("Invalid wire accepted") } catch (_: IllegalArgumentException) {}
        }
    }
    @Test fun leaseUsesMonotonicTimeAndIgnoresLongPollDelay() {
        var elapsed = 0L
        val clock = LeaseClock { elapsed }
        assertEquals(0L, clock.remaining(EPOCH + 30_000))
        clock.observe(DATE, 0)
        assertEquals(29_000L, clock.remaining(EPOCH + 30_000))
        elapsed = 20_000; clock.observe(DATE, 0)
        assertEquals(9000L, clock.remaining(EPOCH + 30_000))
        elapsed = 31_000
        assertEquals(0L, clock.remaining(EPOCH + 30_000))
    }
    @Test fun playFromFreePauseUsesOneControlAndWaitsForAckEvenIfTheEventWon() = trial { h ->
        h.emit(freePause())
        val view = h.view.state.value
        assertTrue(view.canToggle && !view.canControl)
        val tap = requireNotNull(view.tap(h.view.profile))
        assertEquals(tap, tap.toBundle().playbackTap())
        assertFalse(h.audio.wantsPlayback)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain {
            h.coordinator.tapped(tap, "play")
            h.coordinator.tapped(tap, "play")
        }
        val request = h.next()
        assertEquals("playback:control", request.command.event)
        val sent = JSONObject(request.command.body)
        assertEquals("play", sent.getString("action"))
        assertEquals("user", sent.getString("reason"))
        assertFalse(sent.has("positionMs"))
        assertEquals(ITEM_A, sent.getJSONObject("anchor").getString("currentQueueItemId"))
        val resumed = wire(2, DEVICE).put("leaseEpoch", 2).put("positionMs", 58_660)
        h.emit(resumed)
        assertFalse(h.audio.wantsPlayback || h.coordinator.owns())
        request.ack.complete(reply(resumed, "duplicate"))
        h.await { h.audio.wantsPlayback && !h.view.state.value.busy }
        assertEquals(58_660L, h.audio.position)
        assertEquals(1, h.audio.loads)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.coordinator.tapped(tap, "play") }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun noPlayOnChangedDestinationProfileAttemptOrDelayedConfirmation() = trial { h ->
        h.emit(freePause())
        val original = requireNotNull(h.view.state.value.tap(h.view.profile))
        onMain {
            h.coordinator.tapped(original.copy(profile = "another"), "play")
            h.coordinator.tapped(original, "claim")
            h.coordinator.tapped(original, "next")
        }
        h.emit(wire(2, OTHER).put("status", "paused"))
        val desktop = requireNotNull(h.view.state.value.tap(h.view.profile))
        onMain { h.coordinator.tapped(original, "play") }
        h.emit(freePause(3).put("attempt", 2))
        onMain {
            h.coordinator.tapped(desktop, "play")
            h.coordinator.tapped(desktop, "claim")
            h.coordinator.tapped(original, "play")
        }
        assertTrue(h.transport.requests.tryReceive().isFailure)
        val latest = requireNotNull(h.view.state.value.tap(h.view.profile))
        onMain { h.coordinator.tapped(latest, "play") }
        val request = h.next()
        // A duplicate can describe the same phone with a different execution.
        request.ack.complete(reply(wire(4, DEVICE, second = true).put("leaseEpoch", 2), "duplicate"))
        h.await { !h.view.state.value.busy }
        assertFalse(h.coordinator.owns() || h.audio.wantsPlayback)
        assertEquals(0, h.audio.loads)
    }

    @Test fun conflictFromFreePauseNeverRebasesOntoAPausedDesktop() = trial { h ->
        h.emit(freePause())
        val tap = requireNotNull(h.view.state.value.tap(h.view.profile))
        onMain { h.coordinator.tapped(tap, "play") }
        val request = h.next()
        request.ack.complete(reply(wire(2, OTHER).put("status", "paused"), "conflict"))
        h.await { !h.view.state.value.busy }
        assertTrue(h.transport.requests.tryReceive().isFailure)
        val remote = requireNotNull(h.view.state.value.tap(h.view.profile))
        assertEquals(Output.REMOTE, remote.output)
        h.emit(wire(3, OTHER).put("status", "paused").put("positionMs", 15_000))
        onMain { h.coordinator.tapped(remote, "play") }
        val play = h.next()
        assertEquals("playback:control", play.command.event)
        play.ack.complete(reply(wire(4, OTHER)))
        h.await { !h.view.state.value.busy }
        assertEquals(0, h.audio.loads)
    }

    @Test fun expiredLeaseResyncsOnceWithoutImplicitClaimOrPlay() = trial { h ->
        h.emit(wire(1, OTHER).put("status", "paused"))
        h.elapsed = 62_000
        h.await { h.transport.syncs == 1 && h.view.state.value.remote == null }
        delay(1_150)
        assertEquals(1, h.transport.syncs)
        assertFalse(h.view.state.value.canToggle)
        h.emit(freePause(2))
        assertTrue(h.view.state.value.canResumeHere)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        assertFalse(h.audio.wantsPlayback)
    }

    @Test fun restoredOwnershipDoesNotAutoplay() = trial { h ->
        h.emit(wire(owner = DEVICE)); delay(100)
        assertFalse(h.audio.wantsPlayback)
        assertFalse(h.view.state.value.ownsAudio)
        assertNull(h.view.state.value.remote)
        assertFalse(h.view.state.value.canToggle)
    }
    @Test fun remotePausePlayAndNavigationNeverLoadAudioOrSendProgress() = trial { h ->
        h.emit(wire(owner = OTHER))
        var revision = 1
        suspend fun act(action: String, second: Boolean, paused: Boolean = false, ms: Long? = null) {
            val live = h.view.state.value
            assertTrue(live.canToggle && live.canControl && !live.ownsAudio)
            val target = requireNotNull(live.remote)
            onMain { h.coordinator.control(action, ms, target) }
            val req = h.next()
            val body = JSONObject(req.command.body)
            assertEquals("playback:control", req.command.event)
            assertEquals(action, body.getString("action"))
            assertEquals("user", body.getString("reason"))
            assertEquals(target.anchor.item, body.getJSONObject("anchor").getString("currentQueueItemId"))
            if (action == "seek") assertEquals(ms!!, body.getLong("positionMs")) else assertFalse(body.has("positionMs"))
            val next = wire(++revision, OTHER, second)
            if (paused) next.put("status", "paused").put("renderPhase", "paused")
            req.ack.complete(reply(next))
            h.await { !h.view.state.value.busy && h.view.state.value.snapshot?.revision == revision.toLong() }
            assertEquals(!paused, h.view.state.value.wantsPlay)
            assertEquals(OTHER, h.view.state.value.snapshot!!.owner)
        }
        act("pause", false, paused = true)
        act("play", false)
        act("seek", false, ms = 35_000L)
        act("next", true)
        act("previous", false, ms = 999L)
        h.elapsed = 6000
        delay(1100)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        assertEquals(0, h.audio.loads)
        assertEquals(0, h.audio.starts)
        assertFalse(h.audio.wantsPlayback)
    }
    @Test fun remoteProgressIsDisplayOnlyAndStopsOnPauseBufferingOrExpiry() = trial { h ->
        fun remote(rev: Int) = wire(rev, OTHER).put("positionMs", 15_000)
            .put("positionObservedAt", Instant.ofEpochMilli(EPOCH + 500).toString())
        h.emit(remote(1))
        h.elapsed = 2_000
        h.await { h.view.state.value.positionMs == 17_000L }
        h.emit(remote(2).put("renderPhase", "buffering"))
        assertEquals(15_000L, h.view.state.value.positionMs)
        h.emit(remote(3).put("status", "paused"))
        assertEquals(15_000L, h.view.state.value.positionMs)
        val target = requireNotNull(h.view.state.value.remote)
        h.elapsed = 62_000
        onMain { h.coordinator.control("play", remote = target) }
        h.await { h.view.state.value.remote == null }
        assertFalse(h.view.state.value.canToggle)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }
    @Test fun staleRemoteTapCannotActOnAnotherTrackOrAnotherRenderer() = trial { h ->
        h.emit(wire(1, OTHER))
        val old = requireNotNull(h.view.state.value.remote)
        h.emit(wire(2, OTHER, second = true))
        onMain { h.coordinator.control("seek", 50_000, old) }
        h.emit(wire(3, OTHER).put("leaseEpoch", 2))
        onMain { h.coordinator.control("pause", remote = old) }
        val latest = requireNotNull(h.view.state.value.remote)
        h.transport.status.value = SocketStatus.DISCONNECTED
        h.await { !h.view.state.value.connected }
        onMain { h.coordinator.control("next", remote = latest) }
        assertFalse(h.view.state.value.canToggle)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        assertFalse(h.audio.wantsPlayback)
    }
    @Test fun lateRemotePlayReplyCannotAuthorizeLocalAudio() = trial { h ->
        h.emit(wire(1, OTHER).put("status", "paused"))
        val target = requireNotNull(h.view.state.value.remote)
        onMain { h.coordinator.control("play", remote = target) }
        val play = h.next()
        play.ack.complete(reply(wire(2, DEVICE).put("leaseEpoch", 2)))
        h.await { h.view.state.value.snapshot?.revision == 2L && !h.view.state.value.busy }
        assertFalse(h.view.state.value.ownsAudio || h.view.state.value.canControl || h.audio.wantsPlayback)
        assertEquals(0, h.audio.loads)
    }
    @Test fun selectingMusicRemotelyCannotOpenAudioOnLateLeaseChange() = trial { h ->
        val song = RemoteTrack("b", "B", "Artist", 180_000)
        for (kind in 0..2) {
            val rev = 2 * kind + 1
            h.emit(wire(rev, OTHER).put("leaseEpoch", rev))
            val before = requireNotNull(h.view.state.value.snapshot)
            onMain {
                when (kind) {
                    0 -> h.coordinator.selectQueueItem(QueueChoice(before, ITEM_B))
                    1 -> h.coordinator.selectTrack(song.id)
                    else -> h.coordinator.selectContext(PlaybackSelection("artist", "artist", listOf(song), 0))
                }
            }
            val request = h.next()
            assertEquals(listOf("playback:queue-edit", "playback:select", "playback:select-context")[kind], request.command.event)
            request.ack.complete(reply(wire(rev + 1, DEVICE, second = true).put("leaseEpoch", rev + 1)))
            h.await { !h.view.state.value.busy && h.view.state.value.snapshot?.revision == rev + 1L }
            assertFalse(h.view.state.value.ownsAudio)
            assertEquals(0, h.audio.loads)
        }
    }
    @Test fun remoteBrowserInteractionNeedsExplicitTransfer() = trial { h ->
        h.emit(wire(1, OTHER).put("renderPhase", "awaiting_interaction"))
        assertFalse(h.view.state.value.canToggle)
        onMain { h.coordinator.control("play", remote = requireNotNull(h.view.state.value.remote)) }
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.coordinator.claim() }
        val req = h.next()
        assertEquals("playback:claim", req.command.event)
        req.ack.complete(reply(wire(2, DEVICE).put("leaseEpoch", 2)))
        h.await { h.view.state.value.ownsAudio && h.audio.wantsPlayback }
        assertNull(h.view.state.value.remote)
    }
    @Test fun pausedTransferKeepsPositionAndDoesNotSendPlayOrReplaceQueue() = trial { h ->
        fun paused(rev: Int, owner: String, epoch: Int) = wire(rev, owner, second = true)
            .put("leaseEpoch", epoch).put("status", "paused").put("renderPhase", "paused").put("positionMs", 24759)
        h.emit(paused(1, OTHER, 1))
        onMain { h.coordinator.claim() }
        val request = h.next()
        assertEquals("playback:claim", request.command.event)
        request.ack.complete(reply(paused(2, DEVICE, 2)))
        h.await { h.view.state.value.ownsAudio && !h.view.state.value.busy && h.audio.track == "b" }
        assertEquals(24759L, h.audio.position)
        assertFalse(h.audio.wantsPlayback)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.coordinator.control("play") }
        val play = h.next()
        assertEquals("play", JSONObject(play.command.body).getString("action"))
        play.ack.complete(reply(paused(3, DEVICE, 2).put("status", "playing")))
        h.await { h.audio.wantsPlayback }
        assertEquals(24759L, h.audio.position)
    }
    @Test fun aBrokenTransportCloseCannotLeaveAnActiveRemotePanelOrAudio() = trial { h ->
        h.start()
        h.transport.failClose = true
        onMain { h.coordinator.close() }
        assertFalse(h.view.state.value.connected)
        assertFalse(h.view.state.value.active)
        assertFalse(h.audio.wantsPlayback)
        assertNull(h.audio.track)
    }
    @Test fun naturalEndWaitsForAckThenChangesTrack() = trial { h ->
        h.start()
        onMain { h.audio.end = true; h.audio.position = 180_000; h.coordinator.audioChanged() }
        val request = h.next()
        assertEquals("ended", JSONObject(request.command.body).getString("reason"))
        assertTrue(h.guard.held)
        assertEquals("a", h.audio.track)
        request.ack.complete(reply(wire(3, owner = DEVICE, second = true)))
        h.await { h.audio.track == "b" && h.audio.wantsPlayback && !h.guard.held }
    }
    @Test fun compactEndAndFollowingFullBroadcastLoadTheSuccessorOnlyOnce() = trial { h ->
        h.start()
        val before = h.coordinator.snapshot!!
        onMain { h.audio.end = true; h.coordinator.audioChanged() }
        val request = h.next()
        val base = JSONObject(request.command.body).getJSONObject("knownQueue")
        assertEquals(before.session, base.getString("sessionId"))
        assertEquals(before.queueRevision, base.getLong("queueRevision"))
        assertEquals("a", h.audio.track)
        request.ack.complete(reply(wire(3, DEVICE, true).apply { remove("queue") }))
        h.await { h.audio.track == "b" && h.audio.playing && !h.guard.held }
        assertSame(before.queue, h.coordinator.snapshot!!.queue)
        h.emit(wire(3, DEVICE, true))
        h.emit(wire(4, DEVICE, true))
        assertEquals(2, h.audio.loads)
        assertEquals(0, h.transport.syncs)
    }
    @Test fun compactEndWithoutMatchingBaseRequestsFullStateBeforePlaying() = trial { h ->
        h.start()
        onMain { h.audio.end = true; h.coordinator.audioChanged() }
        h.next().ack.complete(reply(wire(3, DEVICE, true).apply { remove("queue"); put("queueRevision", 2) }))
        h.await { h.transport.syncs == 1 && !h.guard.held }
        assertEquals("a", h.audio.track)
        assertFalse(h.audio.playing)
        assertEquals(2L, h.coordinator.snapshot!!.revision)
        h.emit(wire(3, DEVICE, true).put("queueRevision", 2))
        h.await { h.audio.track == "b" && h.audio.playing }
        assertEquals(2, h.audio.loads)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }
    @Test fun lateCompactEndCannotUndoANewerTransferAndQueueEdit() = trial { h ->
        h.start()
        onMain { h.audio.end = true; h.coordinator.audioChanged() }
        val request = h.next()
        h.emit(wire(4, OTHER).put("leaseEpoch", 2).put("queueRevision", 2))
        request.ack.complete(reply(wire(3, DEVICE, true).apply { remove("queue") }))
        h.await { !h.view.state.value.busy }
        assertEquals(4L, h.coordinator.snapshot!!.revision)
        assertFalse(h.audio.playing)
        assertEquals(1, h.audio.loads)
        assertEquals(0, h.transport.syncs)
    }
    @Test fun compactRepeatCreatesANewExecutionOfTheSameTrack() = trial { h ->
        h.start()
        h.emit(wire(3, DEVICE).put("repeatMode", "one"))
        onMain { h.audio.end = true; h.coordinator.audioChanged() }
        val repeated = wire(4, DEVICE).put("repeatMode", "one")
            .put("playbackInstanceId", "40000000-0000-4000-8000-000000000003")
        h.next().ack.complete(reply(repeated.apply { remove("queue") }))
        h.await { h.audio.loads == 2 && h.audio.playing }
        assertEquals("a", h.audio.track)
        assertEquals(repeated.getString("playbackInstanceId"), h.coordinator.snapshot!!.anchor.instance)
    }
    @Test fun manualNextDoesNotRequestCompactAcknowledgement() = trial { h ->
        h.start()
        onMain { h.coordinator.control("next") }
        val request = h.next()
        assertFalse(JSONObject(request.command.body).has("knownQueue"))
        request.ack.complete(reply(wire(3, DEVICE, true)))
        h.await { h.audio.track == "b" && h.audio.playing }
    }
    @Test fun reconnectAfterBufferedEndAdvancesOnceAfterFreshSnapshot() = trial { h ->
        h.start()
        h.finishDisconnected()
        h.transport.reconnect()
        assertFalse(onMain { h.view.state.value.connected })
        assertTrue(h.transport.requests.tryReceive().isFailure)
        h.emit(wire(3, owner = DEVICE).apply { remove("queue") })
        assertFalse(h.view.state.value.connected)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        h.emit(wire(3, owner = DEVICE))
        val end = h.next()
        assertEquals("ended", JSONObject(end.command.body).getString("reason"))
        assertEquals(3L, JSONObject(end.command.body).getLong("expectedRevision"))
        h.emit(wire(4, owner = DEVICE))
        end.ack.complete(reply(wire(5, owner = DEVICE, second = true)))
        h.await { h.audio.track == "b" && h.audio.playing && !h.guard.held }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }
    @Test fun reconnectNeverAdvancesAfterRemoteChanges() {
        val alternatives = listOf(
            wire(3, owner = DEVICE).put("status", "paused"),
            wire(3, owner = OTHER).put("leaseEpoch", 2),
            wire(3, owner = DEVICE).put("queueRevision", 2),
            wire(3, owner = DEVICE).put("attempt", 2),
            wire(3, owner = DEVICE).put("repeatMode", "one"),
            wire(3, owner = DEVICE, second = true)
        )
        for (state in alternatives) trial { h ->
            h.start(); h.finishDisconnected()
            assertTrue(h.guard.held)
            h.transport.reconnect()
            h.emit(state)
            h.await { !h.guard.held }
            assertTrue(h.transport.requests.tryReceive().isFailure)
        }
    }
    @Test fun transferNeedsCurrentQueueAndDoesNotReplayOnReconnect() = trial { h ->
        h.emit(wire(1, OTHER))
        onMain {
            h.transport.status.value = SocketStatus.DISCONNECTED
            h.transport.reconnect()
            h.coordinator.claim()
        }
        assertFalse(h.view.state.value.connected)
        h.emit(wire(2, OTHER).apply { remove("queue") })
        assertFalse(h.view.state.value.connected)
        h.emit(wire(3, OTHER, second = true))
        assertTrue(h.view.state.value.connected)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.coordinator.claim(); h.coordinator.claim() }
        val request = h.next()
        assertEquals(3L, JSONObject(request.command.body).getLong("expectedRevision"))
        assertTrue(h.transport.requests.tryReceive().isFailure)
        request.ack.complete(reply(wire(4, DEVICE, second = true)))
        h.await { h.audio.playing && !h.view.state.value.busy }
        assertEquals("b", h.audio.track)
        assertTrue(h.metrics.snapshot().any { it.endsWith("event=claim state=accepted") })
    }
    @Test fun localPauseCancelsUnsentEndEvenAfterReconnect() = trial { h ->
        h.start(); h.finishDisconnected()
        onMain { h.coordinator.control("pause") }
        h.transport.reconnect()
        h.emit(wire(3, owner = DEVICE))
        assertFalse(h.guard.held)
        assertFalse(h.audio.playing)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }
    @Test fun endCannotOutliveOriginalBudgetOrLease() {
        for (elapsed in listOf(12_001L, 61_000L)) trial { h ->
            h.start(); h.finishDisconnected()
            h.elapsed = elapsed
            h.transport.reconnect()
            h.emit(wire(3, owner = DEVICE))
            h.await { !h.guard.held }
            assertTrue(h.transport.requests.tryReceive().isFailure)
        }
    }
    @Test fun endWhileHeartbeatInFlightUsesNewStateExactlyOnce() = trial { h ->
        h.start()
        h.elapsed = 5000
        val heartbeat = h.next()
        h.finishDisconnected()
        h.transport.reconnect()
        heartbeat.ack.complete(reply(wire(3, owner = DEVICE)))
        h.await { !h.view.state.value.busy }
        assertTrue(h.transport.requests.tryReceive().isFailure)
        h.emit(wire(4, owner = DEVICE))
        val end = h.next()
        assertEquals(4L, JSONObject(end.command.body).getLong("expectedRevision"))
        h.emit(wire(5, owner = DEVICE, second = true))
        end.ack.complete(null)
        h.await { h.audio.track == "b" && !h.guard.held }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }
    @Test fun pauseDuringEndAckKeepsNewTrackSilent() = trial { h ->
        h.start()
        onMain { h.audio.end = true; h.coordinator.audioChanged() }
        val end = h.next()
        onMain { h.coordinator.control("pause") }
        end.ack.complete(reply(wire(3, owner = DEVICE, second = true)))
        val pause = h.next()
        assertEquals("pause", JSONObject(pause.command.body).getString("action"))
        assertFalse(h.audio.wantsPlayback)
        pause.ack.complete(reply(wire(4, owner = DEVICE, second = true).put("status", "paused")))
        h.await { !h.view.state.value.busy }
        assertFalse(h.audio.wantsPlayback)
        assertTrue(h.metrics.snapshot().none { "event=advance" in it })
    }
    @Test fun transferFencesAudioAndLateAckCannotReacquire() = trial { h ->
        h.start()
        onMain { h.coordinator.control("play") }
        val request = h.next()
        h.emit(wire(5, owner = OTHER).put("leaseEpoch", 2))
        h.await { !h.audio.wantsPlayback }
        request.ack.complete(reply(wire(3, owner = DEVICE)))
        h.await { !h.view.state.value.busy }
        assertFalse(h.view.state.value.ownsAudio)
        assertNull(h.audio.track)
    }
    @Test fun confirmedPauseStillAllowsLaterRemotePlay() = trial { h ->
        h.start()
        onMain { h.coordinator.control("pause") }
        h.next().ack.complete(reply(wire(3, owner = DEVICE).put("status", "paused")))
        h.await { !h.view.state.value.busy }
        assertFalse(h.audio.wantsPlayback)
        h.emit(wire(4, owner = DEVICE))
        h.await { h.audio.wantsPlayback }
    }
    @Test fun manualNextIsNotLostWhileProgressReportAwaitsAck() = trial { h ->
        h.start()
        h.elapsed = 5000
        val heartbeat = h.next()
        assertEquals("playback:update", heartbeat.command.event)
        onMain { h.coordinator.control("next") }
        heartbeat.ack.complete(reply(wire(3, owner = DEVICE)))
        val next = h.next()
        assertEquals("next", JSONObject(next.command.body).getString("action"))
        next.ack.complete(reply(wire(4, owner = DEVICE, second = true)))
        h.await { h.audio.track == "b" && h.audio.wantsPlayback && !h.view.state.value.busy }
    }
    @Test fun disconnectKeepsBufferedAudioOnlyUntilLeaseExpires() = trial { h ->
        h.start()
        h.transport.status.value = SocketStatus.DISCONNECTED
        delay(100)
        assertTrue(h.audio.wantsPlayback)
        h.elapsed = 61_000
        h.await { !h.audio.wantsPlayback }
        assertFalse(h.view.state.value.ownsAudio)
    }
    @Test fun metadataThatArrivesAfterTransferCannotStartAudio() = trial(holdLookup = true) { h ->
        h.emit(wire(owner = DEVICE))
        onMain { h.coordinator.claim() }
        h.next().ack.complete(reply(wire(2, owner = DEVICE)))
        h.await { h.lookupStarted }
        h.emit(wire(3, owner = OTHER).put("leaseEpoch", 2))
        h.lookup.complete(RemoteTrack("a", "A", "Artist", 180_000))
        delay(200)
        assertNull(h.audio.track)
        assertFalse(h.audio.wantsPlayback)
    }
    @Test fun endVersionConflictRebasesOnceButNotAfterChangedAnchor() = trial { h ->
        h.start()
        onMain { h.audio.end = true; h.coordinator.audioChanged() }
        val first = h.next()
        first.ack.complete(reply(wire(3, owner = DEVICE), "conflict"))
        val second = h.next()
        assertNotEquals(JSONObject(first.command.body).getString("commandId"), JSONObject(second.command.body).getString("commandId"))
        second.ack.complete(reply(wire(4, owner = OTHER).put("leaseEpoch", 2), "conflict"))
        h.await { !h.view.state.value.busy }
        assertFalse(h.guard.held)
        assertFalse(h.audio.wantsPlayback)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }
    @Test fun publicFixtureMatchesNativeProtocolParser() {
        val fixture = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
            .open("online-contract.json").bufferedReader().use { JSONObject(it.readText()) }
        val state = SnapshotReducer().accept(fixture.getJSONObject("playback"))!!
        assertEquals(fixture.getJSONObject("album").getJSONArray("tracks").getJSONObject(0).getString("id"), state.track)
        assertEquals(0, state.index)
        val expected = fixture.getJSONObject("ended")
        val actual = JSONObject(PlaybackCommand.ended(state, expected.getLong("positionMs")).body)
        fun compare(left: JSONObject, right: JSONObject) {
            assertEquals(left.length(), right.length())
            for (key in left.keys()) {
                if (left.get(key) is JSONObject) compare(left.getJSONObject(key), right.getJSONObject(key))
                else assertEquals(left.get(key), right.get(key))
            }
        }
        compare(expected, actual.put("commandId", expected.getString("commandId")))
    }
    @Test fun boundedHistoryKeepsActiveWaitAcrossCompactsAndClearsOnSessionChange() {
        val rows = JSONArray()
        for (i in 0..12) rows.put(JSONObject().put("id", "notice-$i").put("trackRef", "a")
            .put("code", "service_unavailable").put("phase", "stream").put("outcome", "blocked")
            .put("occurredAt", Instant.ofEpochMilli(EPOCH).toString()).put("retryAfterMs", 10_000))
        val parser = SnapshotReducer()
        parser.accept(wire(2, DEVICE).put("renderPhase", "blocked").put("failures", rows).put("activeFailureId", "notice-12"))
        val compact = parser.accept(wire(3, DEVICE).put("renderPhase", "blocked").apply { remove("queue") })!!
        assertEquals(10, compact.failures.size)
        assertEquals("notice-3", compact.failures.first().id)
        assertEquals(EPOCH + 10_000, compact.retryAt)
        assertTrue(parser.accept(wire(1).put("sessionId", OTHER))!!.failures.isEmpty())
    }

    @Test fun aMiniPlayerHintFollowsTheLiveFailureAndExpiresWithIt() {
        val wait = OnlinePlaybackState(connected = true, ownsAudio = true, retryWaitMs = 4_001,
            snapshot = SnapshotReducer().accept(wire(3, DEVICE).put("renderPhase", "blocked")
                .put("status", "paused").put("activeFailureId", ITEM_A).put("failures", JSONArray().put(
                    JSONObject().put("id", ITEM_A).put("code", "service_unavailable")
                        .put("outcome", "blocked").put("trackRef", "a")))))
        val blocked = requireNotNull(wait.snapshot)
        assertTrue(wait.miniMessage()!!.endsWith("en 5 s."))
        assertTrue(wait.copy(retryWaitMs = 0).miniMessage()!!.contains("Abre el reproductor"))
        assertTrue(wait.copy(snapshot = blocked.copy(failureCode = "authentication"))
            .miniMessage()!!.startsWith("Acceso al audio rechazado"))
        assertNull(wait.copy(snapshot = blocked.copy(phase = "playing", activeFailureId = null)).miniMessage())
        assertNull(wait.copy(connected = false).miniMessage())
        assertEquals("Otro aviso", wait.copy(message = "Otro aviso").miniMessage())
    }

    @Test fun pressedRetryBeforeTheServerWaitEndsIsNeverSent() = trial { h ->
        h.start()
        val notice = JSONObject().put("id", ITEM_A).put("trackRef", "a").put("code", "service_unavailable")
            .put("occurredAt", Instant.ofEpochMilli(EPOCH).toString()).put("retryAfterMs", 10_000)
        h.emit(wire(3, DEVICE).put("renderPhase", "blocked").put("status", "paused")
            .put("failures", JSONArray().put(notice)).put("activeFailureId", ITEM_A))
        onMain {
            h.elapsed = 9_900
            h.coordinator.control("retry")
        }
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain {
            h.elapsed = 10_000
            h.coordinator.control("retry")
        }
        val request = h.next()
        assertEquals("retry", JSONObject(request.command.body).getString("action"))
        request.ack.complete(reply(wire(4, DEVICE).put("attempt", 2)))
        h.await { h.audio.loads == 2 && h.audio.playing }
    }

    @Test fun disconnectedFailureWaitsForANewFullQueueAndPreservesItsFirstPosition() = trial { h ->
        h.start()
        onMain {
            h.transport.status.value = SocketStatus.DISCONNECTED
            h.audio.position = 8_500
            h.coordinator.audioFailed("service_unavailable", 10_000)
            h.audio.position = 0
            h.coordinator.audioFailed("decode")
            h.elapsed = 3_350
            h.transport.reconnect()
        }
        h.emit(wire(3, DEVICE).apply { remove("queue") })
        assertFalse(h.view.state.value.connected)
        assertEquals(8_500L, h.view.state.value.positionMs)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        h.emit(wire(4, DEVICE))
        val request = h.next()
        val event = JSONObject(request.command.body)
        assertEquals(4, event.getInt("expectedRevision"))
        val cause = event.getJSONObject("failure")
        assertEquals("service_unavailable", cause.getString("code"))
        assertEquals(8_500, cause.getInt("positionMs"))
        assertEquals(6_650, cause.getInt("retryAfterMs"))
        h.emit(wire(5, DEVICE).put("status", "paused").put("renderPhase", "blocked").put("positionMs", 8_500))
        request.ack.complete(null)
        h.await { !h.view.state.value.busy }
        assertEquals(null, h.view.state.value.failureDelivery)
        assertFalse(h.guard.held)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun lostReplyNeedsSyncAndReplaysExactlyOneFrozenCommand() = trial { h ->
        h.start()
        onMain { h.coordinator.audioFailed("decode") }
        val first = h.next()
        first.ack.complete(null)
        h.await { h.transport.syncs == 1 }
        delay(550)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        h.emit(wire(3, DEVICE))
        val last = h.next()
        assertEquals(first.command, last.command)
        last.ack.complete(null)
        h.await { h.view.state.value.failureDelivery == FailureStatus.UNCERTAIN && !h.guard.held }
        h.emit(wire(4, DEVICE))
        assertEquals(1, h.transport.syncs)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.coordinator.tapped(h.view.state.value.tap("fixture")!!, "confirm-failure") }
        h.await { h.transport.syncs == 2 }
        h.emit(wire(5, DEVICE, true))
        h.await { h.audio.track == "b" && h.audio.playing }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun failedTrackDoesNotAdvanceAgainAfterTheBroadcastOvertakesTheAck() = trial { h ->
        h.start()
        onMain { h.coordinator.audioFailed("not_found") }
        val pending = h.next()
        h.emit(wire(4, DEVICE, true))
        h.await { h.audio.track == "b" && h.audio.playing }
        pending.ack.complete(reply(wire(3, DEVICE), "conflict"))
        h.await { !h.view.state.value.busy }
        assertEquals("b", h.audio.track)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun onConflictOnlyAnUnchangedOccurrenceCanRebase() = trial { h ->
        h.start()
        onMain { h.coordinator.audioFailed("decode") }
        val first = h.next()
        first.ack.complete(reply(wire(3, DEVICE), "conflict"))
        val second = h.next()
        val rebased = JSONObject(second.command.body)
        assertNotEquals(JSONObject(first.command.body).getString("commandId"), rebased.getString("commandId"))
        assertEquals(3, rebased.getInt("expectedRevision"))
        second.ack.complete(reply(wire(4, DEVICE), "conflict"))
        h.await { !h.view.state.value.busy && h.view.state.value.failureDelivery == FailureStatus.UNCERTAIN }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun localPauseDuringTheOutagePrecedesFailure() = trial { h ->
        h.start()
        onMain {
            h.transport.status.value = SocketStatus.DISCONNECTED
            h.coordinator.audioFailed("decode")
            h.coordinator.systemPause()
            h.transport.reconnect()
        }
        h.emit(wire(3, DEVICE))
        val pause = h.next()
        assertEquals("pause", JSONObject(pause.command.body).getString("action"))
        pause.ack.complete(reply(wire(4, DEVICE).put("status", "paused")))
        val failure = h.next()
        assertEquals("playback:failure", failure.command.event)
        assertEquals(4, JSONObject(failure.command.body).getInt("expectedRevision"))
        failure.ack.complete(reply(wire(5, DEVICE).put("status", "paused").put("renderPhase", "error")))
        h.await { !h.view.state.value.busy }
        assertFalse(h.audio.playing)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun changedQueueNeedsExplicitConfirmationAndAnotherSync() = trial { h ->
        h.start()
        onMain { h.coordinator.audioFailed("unsupported") }
        val first = h.next()
        first.ack.complete(reply(wire(3, DEVICE).put("queueRevision", 2), "conflict"))
        h.await { h.view.state.value.failureDelivery == FailureStatus.QUEUE_CHANGED && h.transport.syncs == 1 }
        h.emit(wire(4, DEVICE).put("queueRevision", 2))
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.coordinator.tapped(h.view.state.value.tap("fixture")!!, "confirm-failure") }
        h.await { h.transport.syncs == 2 }
        h.emit(wire(5, DEVICE).put("queueRevision", 2))
        val authorized = h.next()
        assertEquals(5, JSONObject(authorized.command.body).getInt("expectedRevision"))
        authorized.ack.complete(reply(wire(6, DEVICE, true).put("queueRevision", 2)))
        h.await { h.audio.track == "b" && h.audio.playing }
    }

    @Test fun aNewAttemptTransferOrExpiredLeaseRetiresTheLocalFailure() {
        for (state in listOf(wire(3, OTHER), wire(3, DEVICE).put("attempt", 2), wire(3, DEVICE, true),
            wire(3, DEVICE).put("leaseExpiresAt", Instant.ofEpochMilli(EPOCH + 500).toString()))) trial { h ->
            h.start()
            onMain {
                h.transport.status.value = SocketStatus.DISCONNECTED
                h.coordinator.audioFailed("not_found")
                h.transport.reconnect()
            }
            h.emit(state)
            h.await { h.view.state.value.failureDelivery == null && !h.guard.held }
            assertTrue(h.transport.requests.tryReceive().isFailure)
        }
    }

    @Test fun leaseLossDuringFailedLookupCannotBeUndoneByALateRenewal() = trial(holdLookup = true) { h ->
        h.emit(wire())
        onMain { h.coordinator.claim() }
        h.next().ack.complete(reply(wire(2, DEVICE)))
        h.await { h.lookupStarted }
        onMain {
            h.transport.status.value = SocketStatus.DISCONNECTED
            h.lookup.completeExceptionally(java.io.IOException())
        }
        h.await { h.view.state.value.failureDelivery == FailureStatus.PENDING }
        onMain { h.elapsed = 61_000 }
        h.await { !h.view.state.value.ownsAudio && h.view.state.value.failureDelivery == null }
        onMain { h.transport.reconnect() }
        h.emit(wire(3, DEVICE).put("leaseExpiresAt", Instant.ofEpochMilli(EPOCH + 100_000).toString()))
        assertFalse(h.view.state.value.ownsAudio)
        assertEquals(1, h.lookups)
        assertFalse(h.audio.wantsPlayback)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun timeoutDuringOutageKeepsAnExplicitActionAndNeverResetsTheBudget() = trial { h ->
        h.start()
        onMain {
            h.transport.status.value = SocketStatus.DISCONNECTED
            h.coordinator.audioFailed("service_unavailable")
            h.elapsed = 12_001
            h.transport.reconnect()
        }
        h.emit(wire(3, DEVICE))
        h.await { h.view.state.value.failureDelivery == FailureStatus.UNCERTAIN }
        h.emit(wire(4, DEVICE))
        assertTrue(h.transport.requests.tryReceive().isFailure)
        assertFalse(h.audio.wantsPlayback)
    }

    @Test fun metadataFailureCannotRestartLookupOnEverySnapshot() = trial(holdLookup = true) { h ->
        h.emit(wire())
        onMain { h.coordinator.claim() }
        h.next().ack.complete(reply(wire(2, DEVICE)))
        h.await { h.lookupStarted }
        onMain {
            h.transport.status.value = SocketStatus.DISCONNECTED
            h.lookup.completeExceptionally(java.io.IOException())
        }
        h.await { h.view.state.value.failureDelivery == FailureStatus.PENDING }
        onMain { h.transport.reconnect() }
        h.emit(wire(3, DEVICE))
        val pending = h.next()
        assertEquals("metadata", JSONObject(pending.command.body).getJSONObject("failure").getString("phase"))
        h.emit(wire(4, DEVICE))
        assertEquals(1, h.lookups)
        pending.ack.complete(reply(wire(5, DEVICE).put("status", "paused").put("renderPhase", "blocked")))
        h.await { !h.view.state.value.busy }
        assertEquals(1, h.lookups)
    }

    @Test fun businessConflictIsNotRetriedAsIfItWereARevisionRace() = trial { h ->
        h.start()
        onMain { h.coordinator.audioFailed("service_unavailable") }
        h.next().ack.complete(reply(wire(3, DEVICE), "conflict").put("error", JSONObject().put("code", "RETRY_LATER")))
        h.await { h.view.state.value.failureDelivery == FailureStatus.REFUSED }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun failureIsReportedOnceAndRetryAfterIsPreserved() = trial { h ->
        h.start()
        onMain { h.coordinator.audioFailed("service_unavailable", 10_000); h.coordinator.audioFailed("service_unavailable", 10_000) }
        val request = h.next()
        assertEquals(10_000, JSONObject(request.command.body).getJSONObject("failure").getInt("retryAfterMs"))
        request.ack.complete(reply(wire(3, owner = DEVICE).put("status", "paused").put("renderPhase", "error")))
        h.await { !h.view.state.value.busy }
        assertFalse(h.audio.wantsPlayback)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun earlyManualNextUsesOnePreparedSourceOnlyAfterServerConfirmation() = trial { h ->
        h.start()
        onMain {
            h.audio.bufferedToEnd = false
            h.audio.bufferedAheadMs = NEXT_AUDIO_MS
            h.coordinator.audioChanged()
        }
        h.await { h.audio.pending == "b" }
        assertEquals(0L, h.audio.position)
        delay(1150) // An ordinary tick far from the end must keep the preparation.
        onMain {
            h.coordinator.audioChanged()
            h.coordinator.control("next")
        }
        val request = h.next()
        assertEquals("playback:control", request.command.event)
        assertEquals("a", h.audio.track)
        assertEquals(1, h.audio.starts)
        assertEquals(0, h.audio.hits)
        request.ack.complete(reply(wire(3, DEVICE, true).put("attempt", 0)))
        h.await { h.audio.track == "b" && h.audio.playing }
        assertEquals(1, h.audio.hits)
        assertEquals(1, h.nextLookups)
        assertEquals(1, h.metrics.snapshot().count { "event=next" in it })
        assertTrue(h.metrics.snapshot().none { "event=advance" in it })
    }

    @Test fun lowBufferCanFetchDetailsButNeverCompetesForAudioUntilRecovered() = trial { h ->
        h.start()
        onMain {
            h.audio.bufferedToEnd = false
            h.audio.bufferedAheadMs = NEXT_AUDIO_MS - 1
            h.coordinator.audioChanged()
        }
        h.await { h.nextLookupStarted }
        assertEquals(0, h.audio.starts)
        onMain { h.audio.bufferedAheadMs = NEXT_AUDIO_MS }
        h.await { h.audio.pending == "b" }
        onMain {
            h.audio.bufferedAheadMs = 0
            h.audio.buffering = true
            h.coordinator.audioChanged()
        }
        assertNull(h.audio.pending)
        onMain {
            h.audio.buffering = false
            h.audio.bufferedAheadMs = NEXT_AUDIO_MS * 2
            h.coordinator.audioChanged()
        }
        assertEquals(1, h.audio.starts)
        assertEquals(1, h.nextLookups)
        assertEquals("a", h.audio.track)
    }

    @Test fun nextWhileLookingUpDetailsSharesTheRequestWithoutStartingAnotherPlayer() = trial { h ->
        h.start()
        onMain {
            h.holdNext = true
            h.coordinator.audioChanged()
        }
        h.await { h.nextLookupStarted }
        onMain { h.coordinator.control("next") }
        h.next().ack.complete(reply(wire(3, DEVICE, true).put("attempt", 0)))
        h.await { h.coordinator.snapshot?.revision == 3L && h.audio.track == null }
        h.lookup.complete(RemoteTrack("b", "B", "Artist", 180_000))
        h.await { h.audio.track == "b" && h.audio.playing }
        assertEquals(1, h.nextLookups)
        assertEquals(0, h.audio.starts)
        assertEquals(2, h.audio.loads)
    }

    @Test fun interruptedConnectionClearsAudioUntilTheFreshQueueArrives() = trial { h ->
        h.start()
        onMain { h.coordinator.audioChanged() }
        h.await { h.audio.pending == "b" }
        onMain { h.transport.status.value = SocketStatus.DISCONNECTED }
        h.await { h.audio.pending == null }
        onMain { h.transport.reconnect(); h.coordinator.audioChanged() }
        assertEquals(1, h.audio.starts)
        h.emit(wire(3, DEVICE).put("queueRevision", 2))
        h.await { h.audio.pending == "b" }
        assertEquals(2, h.audio.starts)
        assertTrue(h.audio.playing)
    }

    @Test fun manualNextCannotAdoptADifferentAttemptOrOffset() = trial { h ->
        h.start()
        onMain { h.coordinator.audioChanged() }
        h.await { h.audio.pending == "b" }
        h.emit(wire(3, DEVICE, true).put("positionMs", 9000))
        h.await { h.audio.track == "b" }
        assertEquals(0, h.audio.hits)
        assertEquals(9000L, h.audio.position)
    }

    @Test fun warmupNeverPlaysOrAdvancesBeforeConfirmation() = trial { h ->
        h.start()
        onMain { h.audio.position = 166_000 }
        h.await { h.audio.pending == "b" }
        delay(1100)
        assertEquals(1, h.audio.starts)
        assertEquals("a", h.audio.track)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.audio.end = true; h.coordinator.audioChanged() }
        val request = h.next()
        assertEquals("a", h.audio.track)
        request.ack.complete(reply(wire(3, DEVICE, true).put("attempt", 0)))
        h.await { h.audio.track == "b" && h.audio.playing }
        assertEquals(1, h.audio.hits)
        assertEquals(1, h.metrics.snapshot().count { "event=advance reused=true" in it })
    }
    @Test fun replacementOfEntryEvenForSameTrackCannotReusePrediction() = trial { h ->
        h.start()
        onMain { h.audio.position = 171_000 }
        h.await { h.audio.pending == "b" }
        h.emit(wire(3, DEVICE, true).put("attempt", 0).put("queueRevision", 2))
        h.await { h.audio.track == "b" }
        assertNull(h.audio.pending)
        assertEquals(0, h.audio.hits)
    }
    @Test fun warmupNeedsBufferedTailAndStopsOnTransfer() = trial { h ->
        h.start()
        onMain { h.audio.bufferedToEnd = false; h.audio.position = 171_000 }
        delay(1200)
        assertEquals(0, h.audio.starts)
        onMain { h.audio.bufferedToEnd = true }
        h.await { h.audio.pending == "b" }
        h.emit(wire(3, OTHER).put("leaseEpoch", 2))
        assertNull(h.audio.pending)
        assertFalse(h.audio.playing)
    }
    @Test fun repeatChangeReplansAndPauseDiscards() = trial { h ->
        h.start()
        onMain { h.audio.position = 171_000 }
        h.await { h.audio.pending == "b" }
        h.emit(wire(3, DEVICE).put("repeatMode", "one"))
        h.await { h.audio.pending == "a" }
        onMain { h.coordinator.control("pause") }
        assertNull(h.audio.pending)
        assertFalse(h.audio.playing)
    }
    @Test fun speculativeFailureDoesNotFailTheCurrentOrNextTrack() = trial { h ->
        h.start()
        onMain { h.audio.failPrediction = true; h.audio.position = 171_000 }
        h.await { h.audio.starts == 1 }
        delay(1100)
        assertTrue(h.audio.playing)
        assertEquals(1, h.audio.starts)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        h.emit(wire(3, DEVICE, true).put("attempt", 0))
        h.await { h.audio.track == "b" && h.audio.playing }
        assertEquals(0, h.audio.hits)
    }
    @Test fun serverStoppingAtQueueEndIsNeitherAnInterruptionNorAnAdvance() = trial { h ->
        h.start()
        h.emit(wire(3, DEVICE, true).put("attempt", 0))
        h.await { h.audio.track == "b" && h.audio.playing }
        onMain { h.audio.end = true; h.coordinator.audioChanged() }
        h.next().ack.complete(reply(wire(4, DEVICE, true).put("attempt", 0)
            .put("status", "stopped").put("renderPhase", "paused")))
        h.await { !h.view.state.value.busy && h.audio.track == null }
        val trace = h.metrics.snapshot()
        assertEquals(1, trace.count { "event=stopped" in it })
        assertTrue(trace.none { "event=advance" in it || "event=interrupted" in it })
    }
    @Test fun lastEntryOnlyWrapsWhenRepeatingQueueAndSeekDiscards() = trial { h ->
        h.start()
        h.emit(wire(3, DEVICE, true).put("attempt", 0))
        h.await { h.audio.track == "b" }
        onMain { h.audio.position = 171_000 }
        delay(1200)
        assertEquals(0, h.audio.starts)
        h.emit(wire(4, DEVICE, true).put("attempt", 0).put("repeatMode", "all"))
        h.await { h.audio.pending == "a" }
        onMain { h.coordinator.control("seek", 5_000) }
        assertNull(h.audio.pending)
    }
    @Test fun staleMetadataAfterTransferCannotEvenStartPreload() = trial { h ->
        h.start()
        onMain { h.holdNext = true; h.audio.position = 171_000 }
        h.await { h.nextLookupStarted }
        h.emit(wire(3, OTHER).put("leaseEpoch", 2))
        h.lookup.complete(RemoteTrack("b", "B", "Artist", 180_000))
        delay(150)
        assertEquals(0, h.audio.starts)
        assertNull(h.audio.track)
    }
    @Test fun progressDuringOutageWaitsForQueueAndDoesNotLeaveAnError() = trial { h ->
        h.start()
        onMain {
            h.transport.status.value = SocketStatus.DISCONNECTED
            h.elapsed = 5_100
            h.audio.position = 5_100
        }
        h.await { h.view.state.value.positionMs == 5_100L }
        assertNull(h.view.state.value.message)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.transport.reconnect() }
        h.emit(wire(3, DEVICE))
        val report = h.next()
        assertEquals("playback:update", report.command.event)
        assertNull(h.view.state.value.message)
        report.ack.complete(reply(wire(4, DEVICE)))
    }
    @Test fun progressDoesNotDimControlsOrDropRepeat() = trial { h ->
        h.start()
        onMain { h.elapsed = 5100 }
        val report = h.next()
        assertTrue(h.view.state.value.reporting)
        assertFalse(h.view.state.value.controlsBusy)
        onMain { h.coordinator.repeat("all") }
        report.ack.complete(reply(wire(3, DEVICE)))
        val repeat = h.next()
        assertEquals("playback:repeat", repeat.command.event)
        assertTrue(h.view.state.value.controlsBusy)
        repeat.ack.complete(reply(wire(4, DEVICE).put("repeatMode", "all")))
        h.await { !h.view.state.value.busy }
    }

    @Test fun artistAndGenreSelectionsKeepTheirOwnOrderedIdsAndRefuseAnOldPage() {
        val a = RemoteTrack("a", "A", "Artist", 1000, "First", "one")
        val b = RemoteTrack("b", "B", "Artist", 1000, "Second", "two")
        val info = ArtistDetail(ArtistCard("preferred", "Artist", 2), 2, emptyList(), listOf(b, a),
            emptyList(), emptyList(), null, null, emptyList())
        val artist = Detail.Artist(4, info, SongPage(listOf(a, b), null))
        val style = Detail.Style(8, GenreDetail("Rock", emptyList(), listOf(a, b)))
        val popular = SongChoice(4, SongSection.POPULAR, 1, "a", 2)
        val library = SongChoice(4, SongSection.ARTIST, 0, "a", 2)
        assertEquals(PlaybackSelection("artist", "preferred", listOf(b, a), 1), popular.resolve(artist))
        assertEquals(PlaybackSelection("artist", "preferred", listOf(a, b), 0), library.resolve(artist))
        assertEquals(PlaybackSelection("genre", "Rock", listOf(a, b), 1),
            SongChoice(8, SongSection.GENRE, 1, "b", 2).resolve(style))
        assertNull(popular.resolve(artist.copy(key = 5)))
        assertNull(popular.copy(id = "b").resolve(artist))
        assertNull(library.copy(count = 3).resolve(artist))
        assertNull(popular.resolve(style))
        assertNull(library.resolve(null))
    }

    @Test fun favoritesCommandDelegatesTheEntireCollectionAndKeepsTheSelectedReferenceOnConfirmation() = trial { h ->
        h.start()
        onMain { h.coordinator.selectContext(FavoriteSelection(false, "ref-62")) }
        val first = h.next()
        val sent = JSONObject(first.command.body)
        assertEquals("playback:select-favorites", first.command.event)
        assertEquals("ref-62", sent.getString("trackRef"))
        assertFalse(sent.getBoolean("shuffle"))
        assertFalse(sent.has("replaceQueueRevision"))
        assertFalse(sent.has("trackRefs"))
        assertEquals(4, sent.length())
        first.ack.complete(reply(wire(3, DEVICE), "conflict").put("error", JSONObject().put("code", "QUEUE_REPLACE_CONFIRMATION")))
        h.await { h.view.state.value.replaceQueueRevision == 1L && !h.view.state.value.busy }
        onMain { h.coordinator.confirmReplace() }
        val confirmed = h.next()
        assertEquals(first.command.event, confirmed.command.event)
        val body = JSONObject(confirmed.command.body)
        assertEquals("ref-62", body.getString("trackRef"))
        assertNotEquals(sent.getString("commandId"), body.getString("commandId"))
        assertEquals(1L, body.getLong("replaceQueueRevision"))
        confirmed.ack.complete(reply(wire(4, DEVICE)).put("notice", "missing"))
        h.await { !h.view.state.value.busy && h.view.state.value.replaceQueueRevision == null }
        assertTrue(h.view.state.value.message.orEmpty().contains("favoritos"))
    }

    @Test fun shuffleFavoritesUsesExplicitNullAndNeverSubstitutesTheVisiblePageOnConflict() = trial { h ->
        h.start()
        onMain { h.coordinator.selectContext(FavoriteSelection(true, null)) }
        val first = h.next()
        val sent = JSONObject(first.command.body)
        assertEquals("playback:select-favorites", first.command.event)
        assertTrue(sent.has("trackRef") && sent.isNull("trackRef"))
        assertTrue(sent.getBoolean("shuffle"))
        first.ack.complete(reply(wire(3, DEVICE), "conflict").put("error", JSONObject().put("code", "FAVORITES_NOT_READY")))
        h.await { !h.view.state.value.busy }
        assertTrue(h.view.state.value.message.orEmpty().contains("cola anterior"))
        onMain { h.coordinator.confirmReplace() }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun playlistSelectionKeepsTheExactEntryAndPlaylistRevisionAcrossReplacementConsent() = trial { h ->
        h.start()
        val list = java.util.UUID.randomUUID().toString()
        val item = java.util.UUID.randomUUID().toString()
        onMain { h.coordinator.selectContext(PlaylistSelection(list, 17, item, false)) }
        val first = h.next()
        assertEquals("playback:select-playlist", first.command.event)
        val sent = JSONObject(first.command.body)
        assertEquals(6, sent.length())
        assertEquals(list, sent.getString("playlistId"))
        assertEquals(item, sent.getString("itemId"))
        assertEquals(17, sent.getInt("playlistRevision"))
        assertFalse(sent.getBoolean("shuffle"))
        assertFalse(sent.has("trackRefs"))
        first.ack.complete(reply(wire(3, DEVICE), "conflict").put("error", JSONObject().put("code", "QUEUE_REPLACE_CONFIRMATION")))
        h.await { h.view.state.value.replaceQueueRevision == 1L && !h.view.state.value.busy }
        onMain { h.coordinator.confirmReplace() }
        val confirmed = h.next()
        val command = JSONObject(confirmed.command.body)
        assertEquals(first.command.event, confirmed.command.event)
        assertEquals(1L, command.getLong("replaceQueueRevision"))
        assertEquals(item, command.getString("itemId"))
        assertEquals(17, command.getInt("playlistRevision"))
        val accepted = wire(4, DEVICE)
        accepted.getJSONArray("queue").getJSONObject(0).put("playlistItemId", item)
        confirmed.ack.complete(reply(accepted).put("notice", "missing"))
        h.await { !h.view.state.value.busy && h.view.state.value.replaceQueueRevision == null }
        assertEquals(item, h.view.state.value.snapshot!!.queue.first().playlistItem)
        assertTrue(h.view.state.value.message.orEmpty().contains("omitieron"))
    }

    @Test fun staleShuffledPlaylistKeepsTheExistingQueueAndDoesNotFallbackToTheVisiblePage() = trial { h ->
        h.start()
        val list = java.util.UUID.randomUUID().toString()
        onMain { h.coordinator.selectContext(PlaylistSelection(list, 0, null, true)) }
        val first = h.next()
        val sent = JSONObject(first.command.body)
        assertEquals("playback:select-playlist", first.command.event)
        assertTrue(sent.has("itemId") && sent.isNull("itemId") && sent.getBoolean("shuffle"))
        first.ack.complete(reply(wire(3, DEVICE), "conflict").put("error", JSONObject().put("code", "PLAYLIST_NOT_READY")))
        h.await { !h.view.state.value.busy }
        assertTrue(h.view.state.value.message.orEmpty().contains("cola anterior"))
        onMain { h.coordinator.confirmReplace() }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun replacingAnEditedQueueRequiresConsentAndRetainsTheExactSelectedOrder() = trial { h ->
        h.start()
        val rows = listOf(RemoteTrack("b", "B", "Artist", 180_000), RemoteTrack("a", "A", "Artist", 180_000))
        val context = PlaybackSelection("artist", "artist-id", rows, 1)
        fun conflict() = reply(wire(3, DEVICE), "conflict").put("error", JSONObject().put("code", "QUEUE_REPLACE_CONFIRMATION"))
        onMain { h.coordinator.selectContext(context) }
        val first = h.next()
        assertEquals("playback:select-context", first.command.event)
        assertFalse(JSONObject(first.command.body).has("replaceQueueRevision"))
        first.ack.complete(conflict())
        h.await { h.view.state.value.replaceQueueRevision == 1L && !h.view.state.value.busy }
        onMain { h.coordinator.keepQueue(); h.coordinator.confirmReplace() }
        assertNull(h.view.state.value.replaceQueueRevision)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.coordinator.selectContext(context) }
        h.next().ack.complete(conflict())
        h.await { h.view.state.value.replaceQueueRevision == 1L && !h.view.state.value.busy }
        onMain { h.coordinator.confirmReplace() }
        val confirmed = h.next()
        val command = JSONObject(confirmed.command.body)
        assertEquals("artist", command.getString("contextType"))
        assertEquals("artist-id", command.getString("contextRef"))
        assertEquals(1L, command.getLong("replaceQueueRevision"))
        assertEquals(1, command.getInt("selectedIndex"))
        assertEquals(listOf("b", "a"), (0..1).map { command.getJSONArray("trackRefs").getString(it) })
        confirmed.ack.complete(reply(wire(4, DEVICE)))
        h.await { h.view.state.value.replaceQueueRevision == null && !h.view.state.value.busy }
    }

    @Test fun searchUsesOneAnchoredCommandAndNeverStealsTheOutput() = trial { h ->
        h.emit(wire(1, OTHER))
        onMain { h.coordinator.selectTrack("b", playNow = true) }
        assertTrue(h.transport.requests.tryReceive().isFailure)
        h.emit(wire(2, OTHER).put("supportsPlayNow", true))
        onMain { h.coordinator.selectTrack("b", playNow = true) }
        val request = h.next()
        assertEquals("playback:queue-edit", request.command.event)
        val operation = JSONObject(request.command.body).getJSONObject("operation")
        assertEquals("play-now", operation.getString("action"))
        assertEquals("b", operation.getString("trackRef"))
        assertTrue(operation.getBoolean("keepRemote"))
        request.ack.complete(reply(wire(3, OTHER, second = true).put("supportsPlayNow", true)))
        h.await { !h.view.state.value.busy }
        assertFalse(h.audio.wantsPlayback)
        assertEquals(0, h.audio.loads)
        onMain { h.coordinator.selectTrack("b", playNow = true) }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun searchKeepsTheLeaseOfAnEmptyRemoteQueue() = trial { h ->
        h.emit(wire(1, OTHER).put("supportsPlayNow", true)
            .put("currentQueueItemId", JSONObject.NULL).put("currentTrackRef", JSONObject.NULL)
            .put("playbackInstanceId", JSONObject.NULL).put("status", "stopped")
            .put("renderPhase", "paused").put("queue", JSONArray()))
        assertNull(h.view.state.value.remote)
        onMain { h.coordinator.selectTrack("a", playNow = true) }
        val request = h.next()
        val body = JSONObject(request.command.body)
        assertTrue(body.isNull("currentQueueItemId"))
        assertTrue(body.getJSONObject("operation").getBoolean("keepRemote"))
        request.ack.complete(reply(wire(2, OTHER).put("queueRevision", 2).put("supportsPlayNow", true)))
        h.await { !h.view.state.value.busy }
        assertEquals(0, h.audio.loads)
    }

    @Test fun localPauseFreezesTheActualPositionAndRemotePauseGetsAnImmediateReport() = trial { h ->
        h.start()
        onMain { h.audio.position = 4000; h.coordinator.control("pause") }
        val pause = h.next()
        assertEquals(4000L, JSONObject(pause.command.body).getLong("positionMs"))
        assertFalse(h.audio.wantsPlayback)
        fun paused(revision: Int, ms: Long) = wire(revision, DEVICE).put("status", "paused")
            .put("renderPhase", "paused").put("positionMs", ms)
        pause.ack.complete(reply(paused(3, 4000)))
        h.await { !h.view.state.value.busy }
        h.emit(wire(4, DEVICE).put("positionMs", 4000))
        h.await { h.audio.wantsPlayback }
        onMain { h.audio.position = 5500 }
        h.emit(paused(5, 4000))
        val last = h.next()
        assertEquals("playback:update", last.command.event)
        val body = JSONObject(last.command.body)
        assertEquals("paused", body.getString("status"))
        assertEquals(5500L, body.getLong("positionMs"))
        assertEquals(5L, body.getLong("expectedRevision"))
        assertFalse(h.audio.wantsPlayback)
        last.ack.complete(reply(paused(6, 5500)))
        h.await { !h.view.state.value.busy }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun nativeQueueSelectionMatchesThePublicContract() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context
        val fixture = JSONObject(context.assets.open("online-contract.json").bufferedReader().use { it.readText() })
        val snapshot = requireNotNull(SnapshotReducer().accept(fixture.getJSONObject("playback")))
        val withRepeat = snapshot.copy(queue = snapshot.queue.take(1) + QueueEntry(ITEM_B, snapshot.track!!))
        val actual = JSONObject(PlaybackCommand.selectItem(withRepeat, QueueChoice(withRepeat, ITEM_B)).body)
        val now = JSONObject(PlaybackCommand.playNow(snapshot, "search-reference", true).body)
        val sample = fixture.getJSONObject("playNow")
        assertEquals(sample.keys().asSequence().toSet(), now.keys().asSequence().toSet())
        for (name in sample.keys()) if (name != "commandId") assertEquals(sample[name].toString(), now[name].toString())
        assertTrue(runCatching { PlaybackCommand.playNow(snapshot, snapshot.track, true) }.isFailure)
        val legacy = requireNotNull(SnapshotReducer().accept(fixture.getJSONObject("playback").apply { remove("supportsPlayNow") }))
        assertFalse(legacy.supportsPlayNow)
        val expected = fixture.getJSONObject("selectItem")
        assertEquals(expected.keys().asSequence().toSet(), actual.keys().asSequence().toSet())
        for (name in expected.keys()) if (name != "commandId") assertEquals(expected[name].toString(), actual[name].toString())
    }

    @Test fun queueChoiceAddressesTheOccurrenceAndRejectsStaleViews() = trial { h ->
        h.start()
        val before = requireNotNull(h.view.state.value.snapshot)
        val repeated = before.copy(queue = listOf(QueueEntry(ITEM_A, "a"), QueueEntry(ITEM_B, "a")))
        val choice = QueueChoice(repeated, ITEM_B)
        assertTrue(choice.matches(repeated))
        assertFalse(choice.matches(repeated.copy(queueRevision = 2)))
        assertFalse(choice.matches(repeated.copy(session = OTHER)))
        assertFalse(choice.matches(repeated.copy(status = "paused")))
        assertFalse(choice.matches(repeated.copy(anchor = repeated.anchor.copy(epoch = 2))))
        assertFalse(choice.matches(repeated.copy(anchor = repeated.anchor.copy(attempt = 2))))
        assertFalse(choice.matches(repeated.copy(queue = repeated.queue.take(1))))
        assertFalse(QueueChoice(repeated, ITEM_A).matches(repeated))
        val body = JSONObject(PlaybackCommand.selectItem(repeated, choice).body)
        assertEquals(ITEM_B, body.getJSONObject("operation").getString("itemId"))
        assertFalse(body.has("trackRefs"))
        onMain { h.coordinator.selectQueueItem(QueueChoice(before.copy(queueRevision = 4), ITEM_B)) }
        assertTrue(h.transport.requests.tryReceive().isFailure)
        onMain { h.coordinator.selectQueueItem(QueueChoice(before, ITEM_B)) }
        val request = h.next()
        assertEquals("playback:queue-edit", request.command.event)
        val sent = JSONObject(request.command.body)
        assertEquals(ITEM_A, sent.getString("currentQueueItemId"))
        assertEquals(before.queueRevision, sent.getLong("expectedQueueRevision"))
        assertEquals("select", sent.getJSONObject("operation").getString("action"))
        assertEquals(ITEM_B, sent.getJSONObject("operation").getString("itemId"))
        request.ack.complete(reply(wire(3, DEVICE, second = true)))
        h.await { h.audio.track == "b" && h.audio.playing && !h.view.state.value.busy }
        onMain { h.coordinator.selectQueueItem(QueueChoice(before, ITEM_B)) }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun nativeQueueOperationsMatchTheServerFixtures() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context
        val fixture = JSONObject(context.assets.open("online-contract.json").bufferedReader().use { it.readText() })
        val snapshot = requireNotNull(SnapshotReducer().accept(fixture.getJSONObject("playback")))
        val state = snapshot.copy(queue = snapshot.queue + QueueEntry(ITEM_B, "b"), undo = QueueUndo(ITEM_A, EPOCH))
        val operations = listOf(
            QueueOperation.Add(listOf("track-reference"), Placement.QUEUE),
            QueueOperation.Add(listOf("second-reference"), Placement.NEXT),
            QueueOperation.Add(listOf("track-reference", "other"), Placement.END),
            QueueOperation.Playlist(ITEM_A, 7, Placement.QUEUE),
            QueueOperation.Move(listOf(ITEM_B), null, false),
            QueueOperation.Remove(listOf(ITEM_B)),
            QueueOperation.Clear, QueueOperation.Undo(ITEM_A))
        val expected = fixture.getJSONArray("queueOperations")
        assertEquals(operations.size, expected.length())
        val commands = operations.mapIndexed { i, op ->
            val edit = QueueEdit(state.queueBasis, op)
            val command = PlaybackCommand.edit(state, edit)
            assertEquals("playback:queue-edit", command.event)
            val actual = JSONObject(command.body)
            assertEquals(expected.getJSONObject(i).toString(), actual.getJSONObject("operation").toString())
            val select = fixture.getJSONObject("selectItem")
            assertEquals(select.keys().asSequence().toSet(), actual.keys().asSequence().toSet())
            for (name in select.keys()) if (name != "commandId" && name != "operation") assertEquals(select[name], actual[name])
            actual.getString("commandId")
        }
        assertEquals(operations.size, commands.toSet().size)
    }

    @Test fun priorityPastBoundaryAndUndoSurviveCompactReportsAndAnEmptyQueue() {
        val reducer = SnapshotReducer()
        fun prepared(rev: Int) = wire(rev).put("currentQueueItemId", JSONObject.NULL)
            .put("playbackInstanceId", JSONObject.NULL).put("currentTrackRef", JSONObject.NULL)
            .put("queuePastCount", 1).put("status", "stopped").put("queueUndo",
                JSONObject().put("id", ITEM_A).put("expiresAt", Instant.ofEpochMilli(EPOCH).toString()))
        val full = prepared(2)
        full.getJSONArray("queue").getJSONObject(1).put("priority", true)
        val state = reducer.accept(full)!!
        assertEquals(ITEM_B, state.prepared?.id)
        assertTrue(state.prepared!!.priority)
        assertEquals(QueueUndo(ITEM_A, EPOCH), state.undo)
        val compact = prepared(3).also { it.remove("queue") }
        val report = reducer.accept(compact)!!
        assertSame(state.queue, report.queue)
        assertEquals(ITEM_B, report.prepared?.id)
        val empty = reducer.accept(prepared(4).put("queuePastCount", 0).put("queueRevision", 2)
            .put("queue", JSONArray()))!!
        assertNull(empty.prepared)
        assertNotNull(empty.undo)
        assertTrue(runCatching { reducer.accept(prepared(5).put("queuePastCount", 9)) }.isFailure)
        assertEquals(empty, reducer.value)
    }

    @Test fun structuralEditOnRemoteAudioKeepsRendererAndIgnoresLateDuplicate() = trial { h ->
        h.emit(wire(1, OTHER).put("positionMs", 24_520))
        val base = h.view.state.value.snapshot!!
        withContext(Dispatchers.Main) {
            h.coordinator.editQueue(QueueEdit(base.queueBasis, QueueOperation.Remove(listOf(ITEM_B))))
        }
        val request = h.next()
        val after = wire(2, OTHER).put("queueRevision", 2).put("positionMs", 24_520)
        after.getJSONArray("queue").remove(1)
        h.emit(after)
        val latest = JSONObject(after.toString()).put("revision", 3).put("positionMs", 27_000)
        h.emit(latest)
        request.ack.complete(reply(after, "duplicate"))
        h.await { !h.view.state.value.busy }
        assertEquals(3L, h.view.state.value.snapshot!!.revision)
        assertEquals(OTHER, h.view.state.value.snapshot!!.owner)
        assertEquals(27_000L, h.view.state.value.snapshot!!.position)
        assertEquals(base.anchor, h.view.state.value.snapshot!!.anchor)
        assertFalse(h.view.state.value.ownsAudio)
        assertNull(h.audio.track)
        assertTrue(h.view.queueNotice.value!!.text.contains("procesado"))
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun confirmationCannotDeleteAnotherOccurrenceOrCrossAnOfflinePeriod() = trial { h ->
        h.start()
        val base = h.view.state.value.snapshot!!
        val clear = QueueEdit(base.queueBasis, QueueOperation.Clear)
        val remove = QueueEdit(base.queueBasis, QueueOperation.Remove(listOf(ITEM_A)))
        onMain { h.transport.status.value = SocketStatus.DISCONNECTED }
        withContext(Dispatchers.Main) { h.coordinator.editQueue(clear) }
        onMain { h.transport.reconnect() }
        h.emit(wire(3, DEVICE, second = true))
        withContext(Dispatchers.Main) {
            h.coordinator.editQueue(clear)
            h.coordinator.editQueue(remove)
        }
        assertEquals(CHANGED_QUEUE, h.view.queueNotice.value?.text)
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun conflictIsReportedOnceWithoutStructuralRebaseOrLosingLocalAudio() = trial { h ->
        h.start()
        val base = h.view.state.value.snapshot!!
        withContext(Dispatchers.Main) {
            h.coordinator.editQueue(QueueEdit(base.queueBasis, QueueOperation.Add(listOf("x"), Placement.END)))
        }
        h.next().ack.complete(reply(wire(3, DEVICE), "conflict").put("error", JSONObject().put("code", "QUEUE_LIMIT")))
        h.await { !h.view.state.value.busy }
        assertTrue(h.view.queueNotice.value!!.problem)
        assertTrue("5.000" in h.view.queueNotice.value!!.text)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        assertTrue(h.audio.playing)
        assertEquals(1, h.audio.loads)
    }

    @Test fun editWaitsForTheProgressReportWithoutLosingTheTapOrClaimingAudio() = trial { h ->
        h.start()
        val base = h.view.state.value.snapshot!!
        val edit = QueueEdit(base.queueBasis, QueueOperation.Add(listOf("b"), Placement.QUEUE))
        onMain { h.elapsed = 5100; h.audio.position = 5100 }
        val report = h.next()
        assertEquals("playback:update", report.command.event)
        coroutineScope {
            val tap = launch(Dispatchers.Main) { h.coordinator.editQueue(edit) }
            delay(50)
            assertTrue(h.transport.requests.tryReceive().isFailure)
            report.ack.complete(reply(wire(3, DEVICE).put("positionMs", 5100)))
            tap.join()
        }
        val added = h.next()
        assertEquals("playback:queue-edit", added.command.event)
        assertEquals(3L, JSONObject(added.command.body).getLong("expectedRevision"))
        added.ack.complete(reply(wire(3, DEVICE).put("positionMs", 5100)).put("notice", "Duplicate"))
        h.await { !h.view.state.value.busy }
        assertTrue(h.view.queueNotice.value!!.text.contains("ya está"))
        assertEquals(5100L, h.audio.position)
        assertTrue(h.audio.playing)
        assertEquals(1, h.audio.loads)
    }

    @Test fun changingUpcomingInvalidatesTheOldPreloadAndKeepsTheCurrentAudio() = trial { h ->
        h.start()
        h.await { h.audio.pending == "b" }
        val base = h.view.state.value.snapshot!!
        val addition = QueueEdit(base.queueBasis, QueueOperation.Add(listOf("c"), Placement.NEXT))
        withContext(Dispatchers.Main) { h.coordinator.editQueue(addition) }
        val sent = h.next()
        val rows = wire().getJSONArray("queue")
        val after = wire(3, DEVICE).put("queueRevision", 2).put("queue", JSONArray().put(rows[0])
            .put(JSONObject().put("id", OTHER).put("trackRef", "c").put("priority", true)).put(rows[1]))
        sent.ack.complete(reply(after))
        h.await { h.audio.pending == "c" && !h.view.state.value.busy }
        assertEquals("a", h.audio.track)
        assertTrue(h.audio.playing)
        assertEquals(1, h.audio.loads)
    }

    @Test fun endDuringLiveEditWaitsForConfirmedOrderAndAdvancesExactlyOnce() = trial { h ->
        h.start()
        val base = h.view.state.value.snapshot!!
        val edit = QueueEdit(base.queueBasis, QueueOperation.Add(listOf("c"), Placement.END))
        withContext(Dispatchers.Main) { h.coordinator.editQueue(edit) }
        val sent = h.next()
        onMain { h.audio.end = true; h.audio.position = 180_000; h.coordinator.audioChanged() }
        assertTrue(h.guard.held)
        val after = wire(3, DEVICE).put("queueRevision", 2)
        after.getJSONArray("queue").put(JSONObject().put("id", OTHER).put("trackRef", "c"))
        h.emit(after)
        assertTrue(h.transport.requests.tryReceive().isFailure)
        sent.ack.complete(reply(after))
        val next = h.next()
        val body = JSONObject(next.command.body)
        assertEquals("ended", body.getString("reason"))
        assertEquals(2L, body.getJSONObject("knownQueue").getLong("queueRevision"))
        next.ack.complete(reply(wire(4, DEVICE, true).put("queueRevision", 2).put("queue", after.getJSONArray("queue"))))
        h.await { h.audio.track == "b" && !h.guard.held && !h.view.state.value.busy }
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun undoReceiptExpiresLocallyAndCannotBeReused() = trial { h ->
        h.start()
        h.emit(wire(3, DEVICE).put("queueUndo", JSONObject().put("id", ITEM_A)
            .put("expiresAt", Instant.ofEpochMilli(EPOCH + 30_000).toString())))
        val state = h.view.state.value.snapshot!!
        assertEquals(29_000L, h.view.state.value.undoDeadline)
        withContext(Dispatchers.Main) {
            h.elapsed = 30_001
            h.coordinator.editQueue(QueueEdit(state.queueBasis, QueueOperation.Undo(ITEM_A)))
        }
        assertTrue(h.view.queueNotice.value!!.text.contains("deshacer"))
        assertTrue(h.transport.requests.tryReceive().isFailure)
    }

    @Test fun replacementCanAppendTheWholePlaylistInsteadOfStartingIt() = trial { h ->
        h.start()
        val selection = PlaylistSelection(ITEM_B, 4, ITEM_A, false)
        onMain { h.coordinator.selectContext(selection) }
        h.next().ack.complete(reply(wire(3, DEVICE), "conflict").put("error",
            JSONObject().put("code", "QUEUE_REPLACE_CONFIRMATION")))
        h.await { h.view.state.value.canAppendInstead && !h.view.state.value.busy }
        withContext(Dispatchers.Main) { h.coordinator.appendInstead() }
        val request = h.next()
        val op = JSONObject(request.command.body).getJSONObject("operation")
        assertEquals("add-playlist", op.getString("action"))
        assertEquals(4, op.getInt("playlistRevision"))
        assertEquals(ITEM_B, op.getString("playlistId"))
        assertFalse(op.has("itemId"))
        request.ack.complete(reply(wire(4, DEVICE)))
        h.await { !h.view.state.value.busy }
        assertNull(h.view.state.value.replaceQueueRevision)
        assertEquals("a", h.audio.track)
        assertEquals(1, h.audio.loads)
    }

    private fun trial(holdLookup: Boolean = false, action: suspend (Harness) -> Unit) = runBlocking {
        val harness = onMain { Harness(holdLookup) }
        try { withTimeout(12_000) { action(harness) } } finally { onMain { harness.coordinator.close() } }
    }
    private class Harness(holdLookup: Boolean) {
        var elapsed = 0L
        val metrics = PlaybackMetrics { elapsed }
        val audio = Audio(metrics); val guard = Guard(); val view = OnlinePlaybackProjection().apply { profile = "fixture" }
        val transport = Transport()
        val lookup = CompletableDeferred<RemoteTrack>()
        var lookupStarted = false
        var lookups = 0
        var holdNext = false
        var nextLookups = 0
        val nextLookupStarted get() = nextLookups > 0
        lateinit var receive: (JSONObject) -> Unit
        lateinit var terminal: (String) -> Unit
        val coordinator = OnlineCoordinator(DEVICE, LeaseClock { elapsed }.apply { observe(DATE, 0) }, audio, guard, view,
            { ref ->
                lookups++
                lookupStarted = true
                if (ref == "b") nextLookups++
                if (holdLookup || (holdNext && ref == "b")) lookup.await() else RemoteTrack(ref, ref.uppercase(), "Artist", 180_000)
            },
            { _, snapshot, error -> receive = snapshot; terminal = error; transport }, metrics = metrics)
        suspend fun emit(value: JSONObject) { onMain { receive(value) }; await { view.state.value.snapshot?.revision == value.getLong("revision") } }
        suspend fun next() = withTimeout(3000) { transport.requests.receive() }
        suspend fun await(condition: () -> Boolean) { withTimeout(4000) { while (!onMain(condition)) delay(20) } }
        suspend fun finishDisconnected() {
            onMain {
                transport.status.value = SocketStatus.DISCONNECTED
                audio.end = true; audio.position = 180_000
                coordinator.audioChanged()
            }
            await { !view.state.value.connected }
            assertTrue(transport.requests.tryReceive().isFailure)
        }
        suspend fun start() {
            emit(wire())
            onMain { coordinator.claim() }
            next().ack.complete(reply(wire(2, owner = DEVICE)))
            await { audio.wantsPlayback && !view.state.value.busy }
        }
    }
    private class Request(val command: PlaybackCommand, val ack: CompletableDeferred<JSONObject?>)
    private class Transport : PlaybackTransport {
        var failClose = false
        override var recoverableClose = false
        override var connectionId = 1L
        fun reconnect() { connectionId++; status.value = SocketStatus.CONNECTED }
        override val status = MutableStateFlow(SocketStatus.CONNECTED)
        val requests = Channel<Request>(Channel.UNLIMITED)
        override suspend fun deliver(command: PlaybackCommand): JSONObject? {
            val ack = CompletableDeferred<JSONObject?>(); requests.send(Request(command, ack)); return ack.await()
        }
        var syncs = 0
        var accepted = 0L
        override fun queueAccepted(connection: Long) { accepted = connection }
        override fun sync() { syncs++ }
        override fun close() {
            status.value = SocketStatus.CLOSED
            if (failClose) throw IllegalStateException("failure closing a socket")
        }
    }
    private class Audio(private val metrics: PlaybackMetrics) : OnlineAudio {
        override var position = 0L
        override val playing get() = wantsPlayback && !end && !buffering
        override var wantsPlayback = false
        override var buffering = false
        var end = false
        override val ended get() = end
        override val suppressed = false
        var track: String? = null
        override var bufferedAheadMs = 0L
        override var bufferedToEnd = true
        var pending: String? = null
        var failPrediction = false
        var starts = 0
        var hits = 0
        var loads = 0
        override fun preload(track: RemoteTrack) {
            starts++
            if (failPrediction) throw java.io.IOException()
            pending = track.id
        }
        override fun cancelPreload() { pending = null }
        override fun load(track: RemoteTrack, attempt: Int, position: Long) {
            loads++
            metrics.loading(pending == track.id)
            if (pending == track.id) hits++
            this.track = track.id; this.position = position; end = false
        }
        override fun play() { wantsPlayback = true; metrics.playing(true) }
        override fun pause() { wantsPlayback = false }
        override fun clear() { pause(); track = null; end = false; position = 0 }
    }
    private class Guard : TransitionGuard {
        var held = false
        override fun acquire(timeoutMs: Long) { held = true }
        override fun release() { held = false }
    }
    companion object {
        private const val DEVICE = "10000000-0000-4000-8000-000000000001"
        private const val OTHER = "10000000-0000-4000-8000-000000000002"
        private const val ITEM_A = "20000000-0000-4000-8000-000000000001"
        private const val ITEM_B = "20000000-0000-4000-8000-000000000002"
        private const val EPOCH = 1_800_000_000_000L
        private val DATE = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(EPOCH).atZone(ZoneOffset.UTC))
        private suspend fun <T> onMain(action: () -> T): T = withContext(Dispatchers.Main) { action() }
        private fun reply(wire: JSONObject, status: String = "accepted") = JSONObject().put("status", status).put("snapshot", wire)
        private fun freePause(revision: Int = 1) = wire(revision).put("leaseExpiresAt", JSONObject.NULL)
            .put("status", "paused").put("positionMs", 58_660)
        private fun wire(revision: Int = 1, owner: String? = null, second: Boolean = false): JSONObject = JSONObject()
            .put("protocolVersion", 6).put("sessionId", "30000000-0000-4000-8000-000000000001")
            .put("revision", revision).put("queueRevision", 1).put("leaseEpoch", 1).put("attempt", 1)
            .put("currentQueueItemId", if (second) ITEM_B else ITEM_A).put("currentTrackRef", if (second) "b" else "a")
            .put("playbackInstanceId", if (second) "40000000-0000-4000-8000-000000000002" else "40000000-0000-4000-8000-000000000001")
            .put("activeDeviceId", owner ?: JSONObject.NULL).put("leaseExpiresAt", Instant.ofEpochMilli(EPOCH + 60_000).toString())
            .put("status", "playing").put("renderPhase", "playing").put("repeatMode", "off").put("positionMs", 0)
            .put("queue", JSONArray().put(JSONObject().put("id", ITEM_A).put("trackRef", "a"))
                .put(JSONObject().put("id", ITEM_B).put("trackRef", "b")))
    }
}
