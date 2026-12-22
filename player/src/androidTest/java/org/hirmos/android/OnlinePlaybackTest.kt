package org.hirmos.android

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
    @androidx.media3.common.util.UnstableApi
    @Test fun diagnosticReadsAreBoundedToTheAuthorizedStreamAndHaveNoIdentifiers() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Range", "bytes 9-11/12")
                .body("end").build())
            server.start()
            val origin = server.url("/").toString().replace("localhost", "127.0.0.1")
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

    @Test fun peerCloseReachesEngineWithoutWaitingForTcpTimeout() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("before-close")
                    webSocket.close(1001, "leaving")
                }
            }).build())
            server.start()
            val message = CompletableDeferred<String>()
            val closed = CompletableDeferred<Int>()
            val request = HttpRequest.Builder().url(server.url("/").toString().replace("localhost", "127.0.0.1")).build()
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
    @Test fun restoredOwnershipDoesNotAutoplay() = trial { h ->
        h.emit(wire(owner = DEVICE)); delay(100)
        assertFalse(h.audio.wantsPlayback)
        assertFalse(h.view.state.value.ownsAudio)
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

    private fun trial(holdLookup: Boolean = false, action: suspend (Harness) -> Unit) = runBlocking {
        val harness = onMain { Harness(holdLookup) }
        try { withTimeout(12_000) { action(harness) } } finally { onMain { harness.coordinator.close() } }
    }
    private class Harness(holdLookup: Boolean) {
        var elapsed = 0L
        val metrics = PlaybackMetrics { elapsed }
        val audio = Audio(metrics); val guard = Guard(); val view = OnlinePlaybackProjection()
        val transport = Transport()
        val lookup = CompletableDeferred<RemoteTrack>()
        var lookupStarted = false
        var holdNext = false
        var nextLookupStarted = false
        lateinit var receive: (JSONObject) -> Unit
        val coordinator = OnlineCoordinator(DEVICE, LeaseClock { elapsed }.apply { observe(DATE, 0) }, audio, guard, view,
            { ref ->
                lookupStarted = true
                if (ref == "b") nextLookupStarted = true
                if (holdLookup || (holdNext && ref == "b")) lookup.await() else RemoteTrack(ref, ref.uppercase(), "Artist", 180_000)
            },
            { _, snapshot, _ -> receive = snapshot; transport }, metrics = metrics)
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
        override var connectionId = 1L
        fun reconnect() { connectionId++; status.value = SocketStatus.CONNECTED }
        override val status = MutableStateFlow(SocketStatus.CONNECTED)
        val requests = Channel<Request>(Channel.UNLIMITED)
        override suspend fun deliver(command: PlaybackCommand): JSONObject? {
            val ack = CompletableDeferred<JSONObject?>(); requests.send(Request(command, ack)); return ack.await()
        }
        var syncs = 0
        override fun sync() { syncs++ }
        override fun close() {
            status.value = SocketStatus.CLOSED
            if (failClose) throw IllegalStateException("failure closing a socket")
        }
    }
    private class Audio(private val metrics: PlaybackMetrics) : OnlineAudio {
        override var position = 0L
        override val playing get() = wantsPlayback && !end
        override var wantsPlayback = false
        override val buffering = false
        var end = false
        override val ended get() = end
        override val suppressed = false
        var track: String? = null
        override val duration = 180_000L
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
