package org.hirmos.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.hirmos.android.data.*
import org.hirmos.android.network.*
import org.hirmos.android.online.SessionArtwork
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class OnlineAccessTest {
    @Test fun sharedFixtureMatchesNativeParser() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context
        val fixture = JSONObject(context.assets.open("online-contract.json").bufferedReader().use { it.readText() })
        assertEquals("Prueba", OnlineJson.session(fixture.getJSONObject("session")).account.name)
        assertEquals(18000L, OnlineJson.album(fixture.getJSONObject("album")).tracks.single().durationMs)
        val page = JSONObject().put("albums", org.json.JSONArray().put(fixture.getJSONObject("album"))).put("nextCursor", JSONObject.NULL)
        assertEquals(1, OnlineJson.albums(page).albums.size)
        val search = OnlineJson.search(page.put("tracks", fixture.getJSONObject("album").getJSONArray("tracks"))
            .put("artists", JSONArray().put(fixture.getJSONObject("artist"))))
        assertEquals(search.albums.single().id, search.tracks.single().albumId)
        assertEquals("artist-reference", search.artists.single().id)
        assertEquals("artist-reference", search.tracks.single().artistId)
    }
    @Test fun homeAndHabitsReadTheSameActivityFromTheContract() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context
        val fixture = JSONObject(context.assets.open("online-contract.json").bufferedReader().use { it.readText() })
        val artist = fixture.getJSONObject("artist")
        val metrics = fixture.getJSONObject("habitMetrics")
        for (key in metrics.keys()) artist.put(key, metrics.get(key))
        val artists = JSONArray().put(artist)
        val home = OnlineJson.home(JSONObject().put("recentlyPlayed", fixture.getJSONObject("album").getJSONArray("tracks"))
            .put("topArtists", artists).put("recentlyAdded", JSONArray()).put("rediscover", JSONArray()))
        assertEquals("artist-reference", home.recent.single().artistId)
        assertEquals(ListeningTotals(2, 3, 90000, 1, false, 1), home.artists.single().totals)
        val page = JSONObject().put("kind", "artists").put("period", "30d").put("artists", artists)
            .put("dataSince", JSONObject.NULL).put("albums", JSONArray()).put("tracks", JSONArray()).put("nextCursor", JSONObject.NULL)
        assertEquals(home.artists, OnlineJson.habits(page, HabitQuery()).artists)
        assertTrue(runCatching { OnlineJson.habits(page, HabitQuery(period = HabitPeriod.ALL)) }.isFailure)
        artist.put("listenedMs", -1)
        assertTrue(runCatching { OnlineJson.habits(page, HabitQuery()) }.isFailure)
    }
    @Test fun lyricsPreferTimedLinesAndApplyTheSameOffsetInBothDirections() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context
        val fixture = JSONObject(context.assets.open("online-contract.json").bufferedReader().use { it.readText() })
        assertEquals(1, OnlineJson.stats(fixture.getJSONObject("stats"))?.tracks)
        val json = fixture.getJSONObject("lyrics")
        val lyric = Lyrics.parse(json)
        assertTrue(lyric.synced)
        assertEquals(0, lyric.activeLine(1249))
        assertEquals(1, lyric.activeLine(1250))
        assertEquals(1250L, lyric.seekPosition(1))
        assertEquals(0L, lyric.seekPosition(0))
        assertNull(lyric.seekPosition(2))
        assertEquals("señal", lyric.lines[1].words.last().text)
        val delayed = Lyrics.parse(json.put("adjustmentMs", -250))
        assertEquals(-1, delayed.activeLine(0))
        assertEquals(1750L, delayed.seekPosition(1))
        json.getJSONArray("lyrics").remove(1)
        val plain = Lyrics.parse(json)
        assertEquals("Primera señal", plain.lines.single().text)
        assertNull(plain.seekPosition(0))
        assertEquals(-1, plain.activeLine(0))
        json.put("lyrics", JSONArray())
        assertTrue(Lyrics.parse(json.put("availability", "temporarily_unavailable")).temporary)
        assertFalse(Lyrics.parse(json.put("availability", "not_found")).temporary)
    }

    @Test fun queueLookupPreservesPartialResultsAndNeverTreatsTimeoutAsAbsence() = runBlocking {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context
        val fixture = JSONObject(context.assets.open("online-contract.json").bufferedReader().use { it.readText() })
        MockWebServer().use { server ->
            server.startLoopback()
            val http = HirmosHttp(true)
            val origin = server.loopbackUrl
            val access = AccessRecord(origin.trimEnd('/'), info(), "hirmos_session=" + "x".repeat(43) + "; Path=/; HttpOnly; Max-Age=86400")
            val response = JSONObject().put("tracks", fixture.getJSONObject("album").getJSONArray("tracks"))
                .put("failures", JSONArray().put(JSONObject().put("reference", "gone").put("code", "not_found"))
                    .put(JSONObject().put("reference", "later").put("code", "timeout").put("retryAfterMs", 3000)))
            server.enqueue(reply(200, response.toString()).build())
            val refs = listOf("track-reference", "gone", "later")
            val result = http.lookup(access, refs)
            assertEquals(setOf("gone"), result.missing)
            assertEquals("Primera señal", result.found["track-reference"]?.title)
            assertEquals(3000L, result.retryAfterMs)
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals("/api/music/tracks/resolve", request.url.encodedPath)
            assertNotNull(request.headers["Cookie"])
            assertTrue(runCatching { TrackLookup.parse(response, listOf("other")) }.isFailure)
            assertTrue(runCatching { http.lookup(access, List(51) { it.toString() }) }.isFailure)
            server.enqueue(reply(200, fixture.getJSONObject("lyrics").toString()).build())
            assertTrue(http.lyrics(access, "track-reference").synced)
            assertEquals("/api/music/tracks/track-reference/lyrics", server.takeRequest(2, TimeUnit.SECONDS)!!.url.encodedPath)
            server.enqueue(reply(200, """{"adjustmentMs":-200}""").build())
            http.adjustLyrics(access, "track-reference", -200)
            val change = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("PUT", change.method)
            assertEquals("/api/music/tracks/track-reference/lyrics-adjustment", change.url.encodedPath)
            assertNotNull(change.headers["Cookie"])
            assertEquals(-200, JSONObject(requireNotNull(change.body).utf8()).getInt("adjustmentMs"))
            assertTrue(runCatching { http.adjustLyrics(access, "track-reference", 30_001) }.isFailure)
            assertTrue(runCatching { http.adjustLyrics(access, "../two", 0) }.isFailure)
            server.enqueue(reply(200, """{"adjustmentMs":500}""").build())
            assertTrue(runCatching { http.adjustLyrics(access, "track-reference", 0) }.isFailure)
            assertEquals(4, server.requestCount)
        }
    }
    private val account = Account("11111111-1111-4111-8111-111111111111", "listener@example.test", "Prueba", "user")
    private fun info() = SessionInfo(account, System.currentTimeMillis() + 86_400_000)
    private fun record() = AccessRecord("https://music.example.test", info(), "redacted-test-cookie")
    private fun json() = OnlineJson.sessionJson(info()).toString()
    private fun reply(code: Int, body: String = "{}") = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body)

    @Test fun healthCheckConstructsOnAndroidAndValidatesTheActualReply() = runBlocking {
        // Android and the desktop JVM differ in regular expression syntax.
        // This must run on Android, including the cold initialization of ServerProbe.
        val probe = ServerProbe(true)
        MockWebServer().use { server ->
            server.startLoopback()
            val origin = server.loopbackUrl
            server.enqueue(reply(200, """{"status":"ok"}""").build())
            server.enqueue(reply(200, """{"status":"o k"}""").build())
            assertEquals(Health.LIVE, probe.check(origin).health)
            assertEquals(Health.INVALID, probe.check(origin).health)
            assertEquals(2, server.requestCount)
            assertEquals("Hirmos-Android", server.takeRequest(2, TimeUnit.SECONDS)!!.headers["User-Agent"])
        }
    }

    @Test fun loginCookieRenewalAndLogoutUseTheExistingContract() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.loopbackUrl, true)
            val cookie = "hirmos_session=" + "a".repeat(43) + "; Path=/; HttpOnly; Max-Age=86400; SameSite=Strict"
            server.enqueue(reply(200, json()).addHeader("Set-Cookie", cookie).build())
            val access = http.login(origin, account.email, "test-only-password", null)
            assertNotNull(access.cookie)
            val login = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", login.method)
            assertEquals("Hirmos-Android", login.headers["User-Agent"])
            assertNull(login.headers["Cookie"])
            server.enqueue(reply(200, json()).build())
            assertEquals(account, http.session(access).account)
            assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.headers["Cookie"]!!.startsWith("hirmos_session="))
            server.enqueue(reply(200, json()).addHeader("Set-Cookie", cookie).build())
            http.login(origin, account.email, "test-only-password", access.withoutToken())
            val renew = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertNull(renew.headers["Cookie"])
            assertEquals(account.id, JSONObject(renew.body!!.utf8()).getString("expectedUserId"))
            server.enqueue(MockResponse.Builder().code(204).build())
            http.logout(access)
            assertEquals(account.id, JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body!!.utf8()).getString("expectedUserId"))
        }
    }
    @Test fun offlineLaunchKeepsTheProfileAndAlbumAndArtistLinksMakeZeroRequests() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val origin = ServerAddress.parse(server.loopbackUrl, true)
            val access = AccessRecord(origin.origin, info(), "hirmos_session=${"b".repeat(43)}; Path=/; HttpOnly; Max-Age=86400")
            val available = java.util.concurrent.atomic.AtomicBoolean(false)
            val store = MemoryStore(access)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val repository = OnlineRepository(HirmosHttp(true, available::get), store, scope, true)
                server.enqueue(reply(200, json()).build())
                withContext(Dispatchers.Main) { repository.initialize() }
                assertEquals(account, await(repository) { it.phase == AccessPhase.UNREACHABLE }.account)
                assertNotNull(store.value?.cookie)
                assertNull(repository.authenticatedAccess.value)
                assertEquals(0, server.requestCount)
                available.set(true)
                withContext(Dispatchers.Main) { repository.retrySession() }
                await(repository) { it.phase == AccessPhase.READY }
                available.set(false)
                withContext(Dispatchers.Main) { repository.openAlbum("record", "song") }
                val saved = await(repository) { it.detail is Detail.Saved }
                val page = saved.detail as Detail.Saved
                assertTrue(page.isAlbum)
                assertEquals("record", page.id)
                assertEquals("song", page.focus)
                assertNull(saved.album)
                assertNull(SongChoice(page.key, SongSection.POPULAR, 0, "song", 1).resolve(page))
                withContext(Dispatchers.Main) { repository.openArtist("guest") }
                val artist = await(repository) { it.history.size == 2 }.detail as Detail.Saved
                assertFalse(artist.isAlbum)
                assertEquals("guest", artist.id)
                withContext(Dispatchers.Main) { assertTrue(repository.back()) }
                assertEquals(page, repository.state.value.detail)
                assertEquals(1, server.requestCount)
            } finally { scope.cancel() }
        }
    }

    @Test fun onlyTransientDetailFailuresOfferTheDeviceCopyAndBackKeepsTheArtist() = runBlocking {
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store = MemoryStore(record())
        try {
            val repository = OnlineRepository(gateway, store, scope)
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            withContext(Dispatchers.Main) { repository.openArtist("artist") }
            val artist = await(repository) { it.artistResults != null }.detail
            for (kind in listOf(OnlineFailure.Kind.NETWORK, OnlineFailure.Kind.UNAVAILABLE,
                OnlineFailure.Kind.FORBIDDEN, OnlineFailure.Kind.RATE_LIMIT, OnlineFailure.Kind.RESPONSE,
                OnlineFailure.Kind.TLS, OnlineFailure.Kind.STORAGE)) {
                gateway.albumFailure = OnlineFailure(kind)
                withContext(Dispatchers.Main) { repository.openAlbum("album", "chosen") }
                val state = await(repository) { it.detail is Detail.Saved || it.message != null }
                if (kind == OnlineFailure.Kind.NETWORK || kind == OnlineFailure.Kind.UNAVAILABLE) {
                    val saved = state.detail as Detail.Saved
                    assertEquals(kind, saved.reason)
                    assertNull(state.message)
                    withContext(Dispatchers.Main) { repository.openAlbum("album", "chosen") }
                    val retry = await(repository) { !it.busy }
                    assertEquals(state.history, retry.history)
                    gateway.albumFailure = OnlineFailure(OnlineFailure.Kind.FORBIDDEN)
                    withContext(Dispatchers.Main) { repository.openAlbum("album", "chosen") }
                    val denied = await(repository) { it.failure == OnlineFailure.Kind.FORBIDDEN }
                    assertEquals(saved, denied.detail)
                    assertEquals(gateway.albumFailure!!.userMessage, denied.message)
                    withContext(Dispatchers.Main) { assertTrue(repository.back()) }
                    assertNull(repository.state.value.failure)
                } else assertEquals(OnlineFailure(kind).userMessage, state.message)
                assertEquals(artist, repository.state.value.detail)
            }
            gateway.albumFailure = null
            withContext(Dispatchers.Main) { repository.openAlbum("album", "chosen") }
            assertEquals("chosen", await(repository) { it.album != null }.focusTrackId)
            gateway.albumFailure = OnlineFailure(OnlineFailure.Kind.SESSION)
            withContext(Dispatchers.Main) { repository.openAlbum("album") }
            assertNull(await(repository) { it.phase == AccessPhase.LOGIN }.detail)
            assertNull(store.value?.cookie)
        } finally { scope.cancel() }
    }

    @Test fun safeRetryAndAuthFailureClassification() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.loopbackUrl, true)
            val access = AccessRecord(origin.origin, info(), "hirmos_session=${"b".repeat(43)}; Path=/; HttpOnly; Max-Age=86400")
            server.enqueue(reply(503).build()); server.enqueue(reply(200, json()).build())
            assertEquals(account, http.session(access).account)
            assertEquals(2, server.requestCount)
            server.enqueue(reply(401).build())
            assertEquals(OnlineFailure.Kind.SESSION, failure { http.session(access) }.kind)
            assertEquals(3, server.requestCount)
            server.enqueue(reply(503).build())
            assertEquals(OnlineFailure.Kind.UNAVAILABLE, failure { http.login(origin, account.email, "test", null) }.kind)
            assertEquals(4, server.requestCount)
            server.enqueue(reply(429).addHeader("Retry-After", "60").build())
            assertEquals(60_000L, failure { http.session(access) }.retryAfterMs)
            assertEquals(5, server.requestCount)
            server.enqueue(reply(200, "<html>wrong server</html>").build())
            assertEquals(OnlineFailure.Kind.RESPONSE, failure { http.session(access) }.kind)
            assertEquals(6, server.requestCount)
        }
    }
    @Test fun sessionReturnsAfterTwoPooledConnectionsExpiredTogether() = runBlocking {
        MockWebServer().use { server ->
            // Simulate concurrent catalogue reads. Both replies are valid, but the
            // server closes both HTTP/1.1 connections without a Connection header.
            val simultaneous = CountDownLatch(2)
            val received = AtomicInteger()
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val response = reply(200, json())
                    if (received.incrementAndGet() <= 2) {
                        simultaneous.countDown()
                        if (!simultaneous.await(3, TimeUnit.SECONDS)) return reply(409).build()
                        response.onResponseEnd(SocketEffect.CloseSocket())
                    }
                    return response.build()
                }
            }
            server.startLoopback()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.loopbackUrl, true)
            val access = AccessRecord(origin.origin, info(), "hirmos_session=${"b".repeat(43)}; Path=/; HttpOnly; Max-Age=86400")
            List(2) { async { http.session(access) } }.awaitAll().forEach { assertEquals(account, it.account) }
            assertEquals(account, http.session(access).account)
            assertEquals(3, server.requestCount)
            val requests = List(3) { server.takeRequest(2, TimeUnit.SECONDS)!! }
            assertEquals(3, requests.map { it.connectionIndex }.distinct().size)
        }
    }
    @Test fun redirectCannotLeakSessionAndCancellationDoesNotRetry() = runBlocking {
        MockWebServer().use { server -> MockWebServer().use { other ->
            server.startLoopback(); other.startLoopback()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.loopbackUrl, true)
            val access = AccessRecord(origin.origin, info(), "hirmos_session=${"c".repeat(43)}; Path=/; HttpOnly; Max-Age=86400")
            server.enqueue(reply(302).addHeader("Location", other.loopbackUrl).build())
            assertEquals(OnlineFailure.Kind.RESPONSE, failure { http.session(access) }.kind)
            assertEquals(0, other.requestCount)
            server.takeRequest()
            server.enqueue(reply(200, json()).headersDelay(5, TimeUnit.SECONDS).build())
            val task = launch { http.session(access) }
            withContext(Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }
            task.cancelAndJoin(); delay(700)
            assertEquals(2, server.requestCount)
        } }
    }
    @Test fun searchEscapesQueryAndKeepsTheAlbumReference() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.loopbackUrl, true)
            val access = AccessRecord(origin.origin, info(), "hirmos_session=${"b".repeat(43)}; Path=/; HttpOnly; Max-Age=86400")
            val term = "Señal & +? /テスト"
            val result = JSONObject().put("artists", JSONArray()).put("albums", JSONArray())
                .put("tracks", JSONArray().put(JSONObject().put("title", term).put("id", "t")
                    .put("albumId", "record").put("artist", "Test").put("durationMs", 1234)))
                .put("nextCursor", "next")
            server.enqueue(reply(200, result.toString()).build())
            val page = http.search(access, term, null)
            val first = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("GET", first.method)
            assertEquals("/api/music/search", first.url.encodedPath)
            assertEquals(term, first.url.queryParameter("q"))
            assertNotNull(first.headers["Cookie"])
            assertEquals("record", page.tracks.single().albumId)
            server.enqueue(reply(200, result.put("nextCursor", JSONObject.NULL).toString()).build())
            val more = http.search(access, term, page.nextCursor)
            assertEquals("next", server.takeRequest(2, TimeUnit.SECONDS)!!.url.queryParameter("cursor"))
            assertEquals(1, page.append(more).tracks.size)
            server.enqueue(reply(200).build())
            assertEquals(OnlineFailure.Kind.RESPONSE, failure { http.search(access, term, null) }.kind)
            server.enqueue(reply(200, result.toString()).build())
            assertEquals("t", http.artistTracks(access, "abc", null).tracks.single().id)
            server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/api/library/artists/abc/tracks", server.takeRequest(2, TimeUnit.SECONDS)!!.url.encodedPath)
        }
    }
    @Test fun acceptsOnlyHirmosArtworkReferences() {
        val base = "/api/music/covers/"
        val ref = requireNotNull(ArtworkRef.parse(base + "Ab_-01"))
        assertFalse(ref.portrait)
        assertTrue(ArtworkRef.parse("/api/library/artists/Ab_-01/image")!!.portrait)
        listOf(null, base, base + "a?size=12", base + "a/..", base + "%2F", "//other.example.test" + base + "a",
            "https://other.example.test" + base + "a", base + "x".repeat(2049),
            "/api/library/artists/abc/image#x", "/api/music/tracks/s/stream").forEach { assertNull(ArtworkRef.parse(it)) }
        assertTrue(runCatching { ArtworkKey(ref, 9999) }.isFailure)
    }
    @Test fun picturesCheckAccountMimeAndConditionalGet() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.loopbackUrl, true)
            val access = AccessRecord(origin.origin, info(), "hirmos_session=" + "x".repeat(43) + "; Path=/; HttpOnly; Max-Age=86400")
            val key = ArtworkKey(ArtworkRef.parse("/api/music/covers/abc")!!, 128)
            val portrait = ArtworkKey(ArtworkRef.parse("/api/library/artists/abc/image")!!, 320)
            val bitmap = android.graphics.Bitmap.createBitmap(680, 680, android.graphics.Bitmap.Config.ARGB_8888)
            val buffer = okio.Buffer()
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, buffer.outputStream()))
            fun imageReply(user: String) = MockResponse.Builder().addHeader("x-hirmos-account-id", user)
                .addHeader("Content-Type", "image/png").addHeader("ETag", "\"photo\"")
            server.enqueue(imageReply(account.id).body(buffer.clone()).build())
            val result = http.artwork(access, key, null) as ArtworkReply.Image
            assertTrue(result.bitmap.width in 1..192)
            assertEquals("\"photo\"", result.tag)
            val first = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertNotNull(first.headers["Cookie"])
            assertEquals("/api/music/covers/abc", first.url.encodedPath)
            assertEquals("128", first.url.queryParameter("size"))
            server.enqueue(imageReply(account.id).code(304).build())
            assertEquals(ArtworkReply.Unchanged, http.artwork(access, key, result.tag))
            assertEquals(result.tag, server.takeRequest(2, TimeUnit.SECONDS)!!.headers["If-None-Match"])
            server.enqueue(imageReply(account.id).code(404).build())
            assertEquals(ArtworkReply.Absent, http.artwork(access, portrait, null))
            assertEquals("/api/library/artists/abc/image", server.takeRequest(2, TimeUnit.SECONDS)!!.url.encodedPath)
            server.enqueue(imageReply("other").body(buffer).build())
            assertEquals(OnlineFailure.Kind.ACCOUNT_CHANGED, failure { http.artwork(access, portrait, null) }.kind)
            server.enqueue(imageReply(account.id).body("<html/>").build())
            assertEquals(OnlineFailure.Kind.RESPONSE, failure { http.artwork(access, key, null) }.kind)
            assertEquals(5, server.requestCount)
        }
    }
    @Test fun picturesShareConcurrentReadsRevalidateAndDiscardOnAbsence() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val key = ArtworkKey(ArtworkRef.parse("/api/music/covers/xyz")!!, 320)
            val bitmap = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
            var requests = 0
            val gate = CompletableDeferred<Unit>()
            val pool = ArtworkPool(scope) { _, tag ->
                requests++
                gate.await()
                when (requests) {
                    1 -> ArtworkReply.Image(bitmap, "v1")
                    2 -> { assertEquals("v1", tag); ArtworkReply.Unchanged }
                    3 -> throw OnlineFailure(OnlineFailure.Kind.UNAVAILABLE)
                    else -> ArtworkReply.Absent
                }
            }
            withContext(Dispatchers.Main) {
                val first = async(start = CoroutineStart.UNDISPATCHED) { pool.load(key) }
                val second = async(start = CoroutineStart.UNDISPATCHED) { pool.load(key) }
                first.cancelAndJoin()
                gate.complete(Unit)
                assertSame(bitmap, second.await())
            }
            assertEquals(1, requests)
            assertSame(bitmap, pool.load(key))
            assertSame(bitmap, pool.load(key))
            assertNull(pool.load(key))
            assertNull(pool.cached(key))
            assertEquals(4, requests)
        } finally { scope.cancel() }
    }
    @Test fun serviceSharesCoverAndRejectsLateImagesEvenWhenThereIsAnotherViewer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            withTimeout(10_000) { withContext(Dispatchers.Main) {
                val a = requireNotNull(ArtworkRef.parse("/api/music/covers/first"))
                val b = requireNotNull(ArtworkRef.parse("/api/music/covers/second"))
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val published = CompletableDeferred<Unit>()
                val loads = mutableListOf<ArtworkKey>()
                val pool = ArtworkPool(scope) { key, _ ->
                    loads.add(key)
                    if (key.ref == a) { started.complete(Unit); release.await() }
                    val bitmap = android.graphics.Bitmap.createBitmap(450, 225, android.graphics.Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(if (key.ref == a) android.graphics.Color.RED else android.graphics.Color.BLUE)
                    ArtworkReply.Image(bitmap, null)
                }
                val artwork = SessionArtwork(scope) { error("Unexpected fallback") }
                var callbacks = 0
                artwork.select(pool, a) { callbacks++ }
                started.await()
                assertNull(artwork.bytesFor(pool, a))
                val row = async(start = CoroutineStart.UNDISPATCHED) { pool.load(ArtworkKey(a, 320)) }
                artwork.select(pool, b) { callbacks++; published.complete(Unit) }
                published.await()
                val bytes = requireNotNull(artwork.bytesFor(pool, b))
                assertTrue(bytes.size in 1..128 * 1024)
                val cover = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                assertEquals(320, cover.width)
                assertEquals(160, cover.height)
                assertTrue(android.graphics.Color.blue(cover.getPixel(1, 1)) > 240)
                release.complete(Unit)
                assertNotNull(row.await())
                repeat(25) { artwork.select(pool, b) { callbacks++ } }
                assertEquals(1, callbacks)
                assertSame(bytes, artwork.bytesFor(pool, b))
                assertNull(artwork.bytesFor(pool, a))
                assertEquals(listOf(ArtworkKey(a, 320), ArtworkKey(b, 320)), loads)
                val other = ArtworkPool(scope) { _, _ -> ArtworkReply.Absent }
                assertNull(artwork.bytesFor(other, b))
                artwork.clear()
                assertNull(artwork.bytesFor(pool, b))
                pool.close()
                assertNull(pool.cached(ArtworkKey(b, 320)))
                assertNull(pool.load(ArtworkKey(b, 320)))
            } }
        } finally { scope.cancel() }
    }
    @Test fun serviceUsesBundledPictureForMissingAndUnavailableCoversOnlyWhileSelected() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            withTimeout(10_000) { withContext(Dispatchers.Main) {
                val local = ApplicationProvider.getApplicationContext<Context>().resources
                    .openRawResource(R.raw.hirmos_cover).use { it.readBytes() }
                val artwork = SessionArtwork(scope) { local }
                var requests = 0
                val loading = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val pool = ArtworkPool(scope) { key, _ ->
                    requests++
                    if (key.ref.id != "missing") throw OnlineFailure(OnlineFailure.Kind.NETWORK)
                    loading.complete(Unit)
                    resume.await()
                    ArtworkReply.Absent
                }
                for (ref in listOf(null, ArtworkRef.parse("/api/music/covers/missing"),
                        ArtworkRef.parse("/api/music/covers/unavailable"), ArtworkRef.parse("/api/library/artists/a/image"))) {
                    val published = CompletableDeferred<Unit>()
                    artwork.select(pool, ref) { published.complete(Unit) }
                    // A bundled fallback may finish immediately. Only assert the intermediate
                    // empty state when we control completion of the new request.
                    if (ref?.id == "missing") {
                        loading.await()
                        assertNull(artwork.bytesFor(pool, null))
                        assertNull(artwork.bytesFor(pool, ref))
                        resume.complete(Unit)
                    }
                    published.await()
                    assertArrayEquals(local, artwork.bytesFor(pool, ref))
                }
                assertEquals(2, requests)
                pool.close()
                assertNull(artwork.bytesFor(pool, ArtworkRef.parse("/api/library/artists/a/image")))
            } }
        } finally { scope.cancel() }
    }
    @Test fun homeKeepsNavigationAndValidatesVisibleActivityBeforePlaying() = runBlocking {
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            assertEquals(Destination.HOME, await(repository) { it.phase == AccessPhase.READY }.destination)
            withContext(Dispatchers.Main) { repository.loadPage() }
            await(repository) { it.home != null }
            withContext(Dispatchers.Main) { repository.openRecent() }
            val recent = await(repository) { it.detail is Detail.Recent }.detail as Detail.Recent
            val earlier = SongChoice(recent.key, SongSection.RECENT, 0, "first", 1)
            assertEquals("activity:recent", earlier.resolve(recent)?.reference)
            withContext(Dispatchers.Main) { repository.openRecent(more = true) }
            val all = await(repository) { (it.detail as? Detail.Recent)?.page?.tracks?.size == 2 }.detail
            assertNull(earlier.resolve(all))
            assertEquals(listOf("first", "second"), earlier.copy(count = 2).resolve(all)?.tracks?.map { it.id })
            val tracks = HabitQuery(HabitKind.TRACKS, HabitPeriod.YEAR)
            withContext(Dispatchers.Main) {
                assertTrue(repository.back())
                repository.openHabits(tracks)
            }
            val habits = await(repository) { it.detail is Detail.Listening }.detail as Detail.Listening
            val song = SongChoice(habits.key, SongSection.HABITS, 0, "first", 1)
            assertEquals("habits:12m", song.resolve(habits)?.reference)
            assertNull(song.copy(section = SongSection.RECENT).resolve(habits))
            gateway.fail = OnlineFailure(OnlineFailure.Kind.NETWORK)
            withContext(Dispatchers.Main) { repository.openHabits() }
            assertEquals(habits, await(repository) { it.message != null }.detail)
            gateway.fail = null
            withContext(Dispatchers.Main) { repository.openHabits(tracks, more = true) }
            val more = await(repository) { (it.detail as? Detail.Listening)?.page?.tracks?.size == 2 }.detail
            assertNull(song.resolve(more))
            assertEquals(1, song.copy(index = 1, id = "second", count = 2).resolve(more)?.index)
            withContext(Dispatchers.Main) { repository.openHabits(tracks.copy(period = HabitPeriod.WEEK)) }
            val changed = await(repository) { (it.detail as? Detail.Listening)?.page?.query?.period == HabitPeriod.WEEK }
            assertNull(song.resolve(changed.detail))
            assertEquals(1, changed.history.size)
            withContext(Dispatchers.Main) {
                assertTrue(repository.back())
                assertNull(repository.state.value.detail)
                repository.navigate(Destination.LIBRARY)
                assertTrue(repository.back())
                assertEquals(Destination.HOME, repository.state.value.destination)
                assertFalse(repository.back())
            }
        } finally { scope.cancel() }
    }
    @Test fun libraryUsesServerFilterAcrossPagesAndKeepsDataOnFailure() = runBlocking {
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            withContext(Dispatchers.Main) {
                repository.navigate(Destination.LIBRARY, LibrarySection.ARTISTS)
                repository.loadPage()
            }
            val first = await(repository) { it.artists != null }
            assertEquals(2, first.artists!!.artists.size)
            gateway.fail = OnlineFailure(OnlineFailure.Kind.NETWORK)
            withContext(Dispatchers.Main) { repository.loadPage(filter = true) }
            val error = await(repository) { it.message != null }
            assertEquals(first.artists, error.artists)
            assertFalse(error.withAlbums)
            gateway.fail = null
            withContext(Dispatchers.Main) { repository.loadPage(filter = true) }
            val filtered = await(repository) { it.withAlbums }
            assertEquals(1, filtered.artists!!.artists.size)
            withContext(Dispatchers.Main) { repository.loadPage(more = true) }
            val all = await(repository) { it.artists?.nextCursor == null }
            assertEquals(listOf("main", "next"), all.artists!!.artists.map { it.id })
            assertEquals("2" to true, gateway.artistRequests.last())
            withContext(Dispatchers.Main) { repository.logout(true) }
            val empty = await(repository) { it.phase == AccessPhase.LOGIN }
            assertNull(empty.artists)
            assertFalse(empty.withAlbums)
        } finally { scope.cancel() }
    }
    @Test fun albumLinksValidateGenreAndKeepTheYearWhilePagingAndGoingBack() = runBlocking {
        val gateway = FakeGateway()
        gateway.savedAlbum = RemoteAlbum("record", "Record", "Band", 1, 2001, genres = listOf("Jazz"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            withContext(Dispatchers.Main) { repository.openAlbum("record") }
            val album = await(repository) { it.album != null }.detail
            withContext(Dispatchers.Main) {
                repository.openDetailGenre("Unrelated")
                assertEquals(album, repository.state.value.detail)
                repository.openDetailGenre("Jazz")
            }
            val genre = await(repository) { it.detail is Detail.Style }.detail as Detail.Style
            assertEquals("Jazz", genre.genre.name)
            withContext(Dispatchers.Main) {
                assertTrue(repository.back())
                repository.openAlbumYear()
            }
            val first = await(repository) { it.detail is Detail.Year }.detail as Detail.Year
            assertEquals(2001, first.year)
            assertEquals("next", first.page.nextCursor)
            withContext(Dispatchers.Main) { repository.openAlbumYear(more = true) }
            val result = await(repository) { (it.detail as? Detail.Year)?.page?.albums?.size == 2 }
            val page = result.detail as Detail.Year
            assertEquals(listOf("record", "second"), page.page.albums.map { it.id })
            assertEquals(first.key, page.key)
            assertTrue(result.albums.isEmpty())
            assertEquals(listOf(null to 2001, "next" to 2001), gateway.years)
            withContext(Dispatchers.Main) {
                repository.openAlbumYear(more = true)
                assertTrue(repository.back())
                assertEquals(album, repository.state.value.detail)
            }
            assertEquals(2, gateway.years.size)
        } finally { scope.cancel() }
    }
    @Test fun savedAlbumFollowsItsOwnCreditOrShowsTheCurrentAlbum() = runBlocking {
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            val guest = RemoteTrack("one", "Song", "Guest", 1000, "Record", "album", artistId = "guest")
            val album = RemoteAlbum("album", "Record", "Band", 1, null, listOf(guest), artistId = "variant")
            gateway.savedAlbum = album
            withContext(Dispatchers.Main) { repository.openAlbumArtist("album", "Band") }
            val result = await(repository) { it.artistResults != null }
            assertEquals("preferred", result.artistResults!!.info.artist.id)
            assertEquals("preferred", gateway.songsFor)
            assertEquals(1, result.history.size)
            gateway.songsFor = null
            for (updated in listOf(album.copy(artistId = null), album.copy(artist = "New credit"))) {
                gateway.savedAlbum = updated
                withContext(Dispatchers.Main) {
                    assertTrue(repository.back())
                    repository.openAlbumArtist("album", "Band")
                }
                val fallback = await(repository) { it.message != null }
                assertEquals(updated, fallback.album)
                assertNull(gateway.songsFor)
            }
            gateway.savedAlbum = album.copy(id = "unrelated")
            withContext(Dispatchers.Main) {
                assertTrue(repository.back())
                repository.openAlbumArtist("album", "Band")
            }
            assertNull(await(repository) { it.message != null }.detail)
            assertNull(gateway.songsFor)
        } finally { scope.cancel() }
    }
    @Test fun canonicalArtistKeepsDetailsWhenSongsFailAndReturnsToPreviousPage() = runBlocking {
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            gateway.fail = OnlineFailure(OnlineFailure.Kind.UNAVAILABLE)
            withContext(Dispatchers.Main) { repository.openArtist("variant") }
            val detail = await(repository) { it.artistResults != null }.artistResults!!
            assertEquals("preferred", detail.info.artist.id)
            assertNotNull(detail.songError)
            assertNull(detail.songs)
            gateway.fail = null
            withContext(Dispatchers.Main) { repository.moreArtistSongs() }
            val recovered = await(repository) { it.artistResults?.songs != null }.artistResults!!
            assertEquals("preferred", gateway.songsFor)
            assertNull(recovered.songError)
            withContext(Dispatchers.Main) { repository.openAlbum("album") }
            await(repository) { it.album != null }
            withContext(Dispatchers.Main) { repository.openArtist("another") }
            await(repository) { it.history.size == 3 }
            withContext(Dispatchers.Main) {
                assertTrue(repository.back())
                assertEquals("album", repository.state.value.album!!.id)
                assertTrue(repository.back())
                assertEquals(recovered, repository.state.value.artistResults)
                assertTrue(repository.back())
                assertFalse(repository.back())
            }
        } finally { scope.cancel() }
    }
    @Test fun rejectsUnsafeCookie() = runBlocking {
        MockWebServer().use { server ->
            server.startLoopback()
            val origin = ServerAddress.parse(server.loopbackUrl, true)
            server.enqueue(reply(200, json()).addHeader("Set-Cookie", "hirmos_session=${"a".repeat(43)}; Path=/").build())
            assertEquals(OnlineFailure.Kind.RESPONSE, failure { HirmosHttp(true).login(origin, account.email, "test", null) }.kind)
        }
    }
    @Test fun keystoreRoundTripAndCorruptionDoNotExposeToken() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "hirmos-test-" + UUID.randomUUID()
        val file = File(context.noBackupFilesDir, "$name.bin")
        val store = KeystoreAccessStore(context, name)
        try {
            val access = record()
            store.write(access)
            val bytes = file.readBytes()
            assertFalse(bytes.toString(Charsets.UTF_8).contains(access.cookie!!))
            assertEquals(access.cookie, KeystoreAccessStore(context, name).read()!!.cookie)
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte(); file.writeBytes(bytes)
            assertTrue(runCatching { store.read() }.isFailure)
            store.write(null); assertNull(store.read())
        } finally { file.delete(); java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(name) } }
    }
    @Test fun transientFailurePreservesSessionButUnauthorizedRequiresRenewal() = runBlocking {
        val store = MemoryStore(record())
        val gateway = FakeGateway().apply { fail = OnlineFailure(OnlineFailure.Kind.NETWORK) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repository = OnlineRepository(gateway, store, scope)
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.UNREACHABLE }
            assertNotNull(store.value!!.cookie)
            gateway.fail = OnlineFailure(OnlineFailure.Kind.SESSION)
            withContext(Dispatchers.Main) { repository.retrySession() }
            await(repository) { it.phase == AccessPhase.LOGIN }
            assertNull(store.value!!.cookie); assertEquals(account.id, repository.state.value.account!!.id)
        } finally { scope.cancel() }
    }
    @Test fun albumSelectionMatchesByIdEvenAfterReorderingAndNeverGuesses() {
        val a = RemoteTrack("a", "Same", "Test", 1000)
        val b = a.copy(id = "b")
        val album = RemoteAlbum("record", "Test", "Test", 2, null, listOf(a, b))
        assertEquals(1, album.startIndex("b"))
        assertEquals(0, album.copy(tracks = listOf(b, a)).startIndex("b"))
        assertNull(album.copy(tracks = listOf(a)).startIndex("b"))
        assertNull(album.copy(tracks = listOf(b, b)).startIndex("b"))
        assertNull(album.startIndex(null, 2))
    }
    @Test fun searchNavigationAndLateLogoutProtectTheAccount() = runBlocking {
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            withContext(Dispatchers.Main) { repository.search("  Album  ") }
            val found = await(repository) { it.results != null }.results!!
            assertEquals("Album", found.term)
            withContext(Dispatchers.Main) { repository.openArtist(found.page.artists.single()) }
            await(repository) { it.artistResults != null }
            withContext(Dispatchers.Main) { repository.openAlbum("album", "chosen") }
            assertEquals("chosen", await(repository) { it.album != null }.focusTrackId)
            withContext(Dispatchers.Main) { repository.back(); repository.back() }
            assertEquals(found, repository.state.value.results)
            assertNull(repository.state.value.artistResults)
            withContext(Dispatchers.Main) { repository.openAlbum("album", "gone") }
            assertNull(await(repository) { it.message != null }.album)
            gateway.fail = OnlineFailure(OnlineFailure.Kind.UNAVAILABLE)
            withContext(Dispatchers.Main) { repository.search("other") }
            assertEquals(found, await(repository) { it.message != null }.results)
            gateway.fail = null
            gateway.gate = CompletableDeferred()
            withContext(Dispatchers.Main) { repository.search("later") }
            gateway.started.await()
            withContext(Dispatchers.Main) { repository.logout(true) }
            gateway.gate!!.complete(Unit)
            val loggedOut = await(repository) { it.phase == AccessPhase.LOGIN }
            assertNull(loggedOut.results)
            assertNull(loggedOut.artistResults)
            assertNull(repository.previewTrack("chosen"))
        } finally { scope.cancel() }
    }
    @Test fun logoutFencesLateLogin() = runBlocking {
        val store = MemoryStore(null)
        val gateway = FakeGateway().apply { gate = CompletableDeferred() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repository = OnlineRepository(gateway, store, scope)
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.LOGIN }
            withContext(Dispatchers.Main) { repository.login("https://music.example.test", account.email, "test") }
            gateway.started.await()
            withContext(Dispatchers.Main) { repository.logout(true) }
            gateway.gate!!.complete(Unit)
            await(repository) { it.phase == AccessPhase.LOGIN }
            assertNull(store.value); assertNull(repository.state.value.account); assertNull(repository.authenticatedAccess.value)
        } finally { scope.cancel() }
    }
    @Test fun previouslyAllowedOriginCanBeForgottenWithoutNetworkAccess() = runBlocking {
        val saved = AccessRecord("http://127.0.0.1:3313", info(), "test-only-cookie")
        val store = MemoryStore(saved)
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repository = OnlineRepository(gateway, store, scope, allowLabHttp = false)
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.LOGIN && it.message != null }
            assertEquals(account, repository.state.value.account)
            assertEquals(saved.server, repository.state.value.server)
            assertEquals(0, gateway.sessionCalls)
            withContext(Dispatchers.Main) { repository.logout(forgetAccount = true) }
            await(repository) { it.phase == AccessPhase.LOGIN && it.account == null }
            assertNull(store.value)
        } finally { scope.cancel() }
    }
    @Test fun routeLossDoesNotReplaceVisiblePagesOrTheirHistory() = runBlocking {
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
        suspend fun checkPage() {
            val before = repository.state.value
            assertFalse(before.browsingSaved(true))
            withContext(Dispatchers.Main) { repeat(3) { repository.useDevice() } }
            assertSame(before, repository.state.value)
            assertFalse(before.browsingSaved(false))
            assertFalse(before.browsingSaved(true))
        }
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            assertTrue(repository.state.value.browsingSaved(false))
            withContext(Dispatchers.Main) { repository.loadPage() }
            await(repository) { it.home != null }
            checkPage()
            withContext(Dispatchers.Main) {
                repository.navigate(Destination.LIBRARY, LibrarySection.ARTISTS)
                repository.loadPage()
            }
            await(repository) { it.artists != null }
            checkPage()
            withContext(Dispatchers.Main) { repository.search("First") }
            await(repository) { it.results != null }
            checkPage()
            withContext(Dispatchers.Main) { repository.openArtist("variant") }
            await(repository) { it.artistResults != null }
            checkPage()
            val artist = repository.state.value.detail
            withContext(Dispatchers.Main) { repository.openAlbum("record", "chosen") }
            await(repository) { it.album != null }
            checkPage()
            val album = repository.state.value.detail
            withContext(Dispatchers.Main) {
                repository.openSaved("record", true, "chosen")
                assertTrue(repository.state.value.browsingSaved(false))
                assertTrue(repository.state.value.browsingSaved(true))
                assertTrue(repository.back())
                assertSame(album, repository.state.value.detail)
                assertTrue(repository.back())
                assertSame(artist, repository.state.value.detail)
                assertTrue(repository.back())
                assertEquals("First", repository.state.value.results?.term)
                assertEquals(Destination.SEARCH, repository.state.value.destination)
            }
            assertEquals(1, gateway.albumCalls)
        } finally { scope.cancel() }
    }

    @Test fun onlyAUserChoicePersistsTheDeviceFilterAcrossRecovery() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(FakeGateway(), MemoryStore(record()), scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            withContext(Dispatchers.Main) {
                repository.useDevice()
                assertTrue(repository.state.value.browsingSaved(false))
                assertFalse(repository.state.value.browsingSaved(true))
                repository.navigate(Destination.LIBRARY, LibrarySection.ALBUMS, device = true)
                assertTrue(repository.state.value.browsingSaved(true))
                repository.search("Local", device = true)
                assertTrue(repository.state.value.browsingSaved(true))
                repository.openSaved("album", true)
                repository.useDevice()
                assertTrue(repository.back())
                assertEquals("Local", repository.state.value.searchTerm)
                assertTrue(repository.state.value.browsingSaved(true))
                repository.selectDeviceRoot(false)
                assertFalse(repository.state.value.browsingSaved(true))
            }
        } finally { scope.cancel() }
    }

    @Test fun lossOrBackReplacesOnlyThePendingReadAndIgnoresLateReplies() = runBlocking {
        for (goBack in listOf(false, true)) {
            val gateway = FakeGateway()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
            val latch = CompletableDeferred<Unit>()
            try {
                withContext(Dispatchers.Main) { repository.initialize() }
                await(repository) { it.phase == AccessPhase.READY }
                gateway.waitingAlbum = latch
                withContext(Dispatchers.Main) {
                    repository.search("First", device = true)
                    repository.openAlbum("record", "chosen")
                }
                withTimeout(2000) { gateway.started.await() }
                val loading = repository.state.value
                assertTrue(loading.reading && loading.canNavigate)
                assertEquals("record", loading.pending?.id)
                withContext(Dispatchers.Main) {
                    if (goBack) assertTrue(repository.back()) else repository.useDevice()
                }
                val local = repository.state.value
                assertFalse(local.busy)
                assertEquals("First", local.searchTerm)
                if (goBack) assertNull(local.detail) else {
                    val detail = local.detail as Detail.Saved
                    assertEquals("record", detail.id)
                    assertEquals("chosen", detail.focus)
                }
                latch.complete(Unit)
                withContext(Dispatchers.Main) { yield() }
                assertEquals(local, repository.state.value)
                assertEquals(1, gateway.albumCalls)
                assertEquals(1, gateway.sessionCalls)
                withContext(Dispatchers.Main) {
                    repository.navigate(Destination.HOME, device = true)
                    repository.openSaved("band", false)
                    repository.openSaved("record", true)
                    assertTrue(repository.back())
                    assertEquals("band", (repository.state.value.detail as Detail.Saved).id)
                    assertTrue(repository.back())
                    assertFalse(repository.back())
                }
                assertEquals(1, gateway.albumCalls)
            } finally { latch.complete(Unit); scope.cancel() }
        }
    }

    @Test fun downloadsCanInterruptASlowSessionCheckWithoutForgettingTheProfile() = runBlocking {
        val gateway = FakeGateway()
        val gate = CompletableDeferred<Unit>()
        gateway.sessionWait = gate
        val saved = record()
        val store = MemoryStore(saved)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, store, scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            val checking = withTimeout(2_000) { repository.state.first { it.validatingSession } }
            assertEquals(saved.session.account, checking.account)
            assertTrue(checking.busy)
            val parked = withTimeout(2_000) { withContext(Dispatchers.Main) { repository.park() } }
            gate.complete(Unit)
            assertSame(saved, parked)
            assertSame(saved, store.value)
            assertNull(repository.authenticatedAccess.value)
            assertFalse(repository.state.value.validatingSession)
            assertEquals(1, gateway.sessionCalls)
            withContext(Dispatchers.Main) { repository.requestReturn() }
            await(repository) { it.phase == AccessPhase.READY }
            assertEquals(2, gateway.sessionCalls)
            assertEquals(saved.session.account, repository.state.value.account)
        } finally { gate.complete(Unit); scope.cancel() }
    }

    @Test fun offlineSearchReplacesANetworkLookupEvenDuringCooldown() = runBlocking {
        val gateway = FakeGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repository = OnlineRepository(gateway, MemoryStore(record()), scope)
        try {
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.READY }
            gateway.fail = OnlineFailure(OnlineFailure.Kind.RATE_LIMIT, retryAfterMs = 30_000)
            withContext(Dispatchers.Main) { repository.search("server") }
            val failed = await(repository) { it.failure == OnlineFailure.Kind.RATE_LIMIT }
            withContext(Dispatchers.Main) {
                repository.search("local", device = true)
                repository.openSaved("album", true)
                repository.openAlbum("forbidden")
            }
            val state = repository.state.value
            assertEquals("local", state.searchTerm)
            assertEquals(failed.retryAt, state.retryAt)
            assertEquals("album", (state.detail as Detail.Saved).id)
            assertEquals(0, gateway.albumCalls)
        } finally { scope.cancel() }
    }

    @Test fun storageFailureCannotPublishAuthenticatedState() = runBlocking {
        val store = MemoryStore(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repository = OnlineRepository(FakeGateway(), store, scope)
            withContext(Dispatchers.Main) { repository.initialize() }
            await(repository) { it.phase == AccessPhase.LOGIN }
            store.failWrite = true
            withContext(Dispatchers.Main) { repository.login("https://music.example.test", account.email, "test") }
            await(repository) { it.message != null }
            assertNotEquals(AccessPhase.READY, repository.state.value.phase); assertNull(store.value)
        } finally { scope.cancel() }
    }
    private suspend fun failure(block: suspend () -> Any?): OnlineFailure {
        try { block(); error("Expected failure") } catch (e: OnlineFailure) { return e }
    }
    private suspend fun await(repository: OnlineRepository, predicate: (OnlineState) -> Boolean) =
        withTimeout(5000) { repository.state.first { !it.busy && predicate(it) } }
    private class MemoryStore(var value: AccessRecord?) : AccessStore {
        var failWrite = false
        override fun read() = value
        override fun write(record: AccessRecord?) { if (failWrite) throw java.io.IOException("test"); value = record }
    }
    private inner class FakeGateway : OnlineGateway {
        override suspend fun sessions(access: AccessRecord, offset: Int) = error("unexpected request")
        override suspend fun closeSessions(access: AccessRecord, target: CloseSessions) = error("unexpected request")
        override suspend fun password(access: AccessRecord, current: String, replacement: String) = error("unexpected request")
        override suspend fun listenBrainz(access: AccessRecord) = error("unexpected request")
        override suspend fun editListening(access: AccessRecord, command: ListeningChange) = error("unexpected request")
        var sessionCalls = 0
        val artistRequests = mutableListOf<Pair<String?, Boolean>>()
        var songsFor: String? = null
        var savedAlbum: RemoteAlbum? = null
        var albumFailure: OnlineFailure? = null
        var waitingAlbum: CompletableDeferred<Unit>? = null
        var albumCalls = 0
        val years = mutableListOf<Pair<String?, Int>>()
        var fail: OnlineFailure? = null
        var gate: CompletableDeferred<Unit>? = null
        val started = CompletableDeferred<Unit>()
        override suspend fun login(server: ServerAddress, email: String, password: String, previous: AccessRecord?): AccessRecord {
            started.complete(Unit); gate?.await(); return record()
        }
        var sessionWait: CompletableDeferred<Unit>? = null
        override suspend fun session(access: AccessRecord): SessionInfo {
            sessionCalls++
            sessionWait?.await()
            fail?.let { throw it }
            return info()
        }
        override suspend fun logout(access: AccessRecord) {}
        override suspend fun favorites(access: AccessRecord, cursor: String?): SongPage = error("Unexpected favorites request")
        override suspend fun playlists(access: AccessRecord): List<PlaylistSummary> = error("Unexpected playlists request")
        override suspend fun playlist(access: AccessRecord, id: String, revision: Int?, offset: Int, query: String): PlaylistPage =
            error("Unexpected playlist request")
        override suspend fun editPlaylist(access: AccessRecord, command: PlaylistCommand): PlaylistReceipt =
            error("Unexpected playlist change")
        override suspend fun setFavorite(access: AccessRecord, id: String, favorite: Boolean) = error("Unexpected favorite change")
        override suspend fun favoriteReferences(access: AccessRecord): List<String> = error("Unexpected snapshot")
        override suspend fun lyrics(access: AccessRecord, track: String) = Lyrics(emptyList(), false, 0, false)
        override suspend fun adjustLyrics(access: AccessRecord, track: String, ms: Long) = error("Unexpected adjustment")
        override suspend fun lookup(access: AccessRecord, ids: List<String>) = TrackLookup(emptyMap(), emptySet())
        override suspend fun artwork(access: AccessRecord, key: ArtworkKey, tag: String?) = ArtworkReply.Absent
        override suspend fun stats(access: AccessRecord): LibraryStats? = null
        override suspend fun home(access: AccessRecord) = LibraryHome(emptyList(), emptyList(), emptyList(), emptyList())
        override suspend fun recent(access: AccessRecord, cursor: String?) =
            SongPage(listOf(track(access, cursor ?: "first")), if (cursor == null) "second" else null)
        override suspend fun habits(access: AccessRecord, query: HabitQuery, cursor: String?): Habits {
            fail?.let { throw it }
            val rows = if (query.kind == HabitKind.TRACKS)
                listOf(Habit(track(access, cursor ?: "first"), ListeningTotals(1, 1, 61_000, 1, false, 0)))
                else emptyList()
            return Habits(query, null, emptyList(), emptyList(), rows, if (cursor == null) "second" else null)
        }
        override suspend fun genres(access: AccessRecord) = emptyList<Genre>()
        override suspend fun genre(access: AccessRecord, name: String) = GenreDetail(name, emptyList(), emptyList())
        override suspend fun artist(access: AccessRecord, id: String) =
            ArtistDetail(ArtistCard(if (id == "variant") "preferred" else id, "Test", 1), 1, emptyList(), emptyList(), emptyList(), emptyList(), null, null, emptyList())
        override suspend fun artists(access: AccessRecord, cursor: String?, withAlbums: Boolean): ArtistPage {
            fail?.let { throw it }
            artistRequests.add(cursor to withAlbums)
            val main = ArtistCard("main", "Test", 1)
            val extra = ArtistCard("guest", "Guest", 0)
            return if (cursor == null) ArtistPage(if (withAlbums) listOf(main) else listOf(main, extra), "2", null)
                else ArtistPage(listOf(main, ArtistCard("next", "Other", 3)), null, null)
        }
        override suspend fun songs(access: AccessRecord, cursor: String?) = SongPage(emptyList(), null)
        override suspend fun albums(access: AccessRecord, cursor: String?, year: Int?): AlbumPage {
            if (year == null) return AlbumPage(emptyList(), null)
            years.add(cursor to year)
            val album = requireNotNull(savedAlbum)
            return if (cursor == null) AlbumPage(listOf(album), "next")
            else AlbumPage(listOf(album, album.copy(id = "second")), null)
        }
        override suspend fun album(access: AccessRecord, id: String): RemoteAlbum {
            albumCalls++
            waitingAlbum?.let { started.complete(Unit); withContext(NonCancellable) { it.await() } }
            albumFailure?.let { throw it }
            return savedAlbum ?: RemoteAlbum(id, "Test", "Test", 1, null, listOf(track(access, "chosen")))
        }
        override suspend fun track(access: AccessRecord, id: String) = RemoteTrack(id, "Test", "Test", 1000, "Test", "album")
        override suspend fun search(access: AccessRecord, term: String, cursor: String?): SearchPage {
            fail?.let { throw it }
            gate?.let { started.complete(Unit); it.await() }
            return SearchPage(listOf(ArtistCard("artist", "Test", 1)), emptyList(), listOf(track(access, "chosen")), null)
        }
        override suspend fun artistTracks(access: AccessRecord, id: String, cursor: String?): SearchPage {
            songsFor = id
            fail?.let { throw it }
            return SearchPage(emptyList(), emptyList(), listOf(track(access, "chosen")), null)
        }
    }
}
