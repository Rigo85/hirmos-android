package org.hirmos.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.hirmos.android.data.*
import org.hirmos.android.network.*
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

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
    }
    private val account = Account("11111111-1111-4111-8111-111111111111", "listener@example.test", "Prueba", "user")
    private fun info() = SessionInfo(account, System.currentTimeMillis() + 86_400_000)
    private fun record() = AccessRecord("https://music.example.test", info(), "redacted-test-cookie")
    private fun json() = OnlineJson.sessionJson(info()).toString()
    private fun reply(code: Int, body: String = "{}") = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body)

    @Test fun loginCookieRenewalAndLogoutUseTheExistingContract() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.url("/").toString().replace("localhost", "127.0.0.1"), true)
            val cookie = "hirmos_session=" + "a".repeat(43) + "; Path=/; HttpOnly; Max-Age=86400; SameSite=Strict"
            server.enqueue(reply(200, json()).addHeader("Set-Cookie", cookie).build())
            val access = http.login(origin, account.email, "test-only-password", null)
            assertNotNull(access.cookie)
            val login = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", login.method)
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
    @Test fun safeRetryAndAuthFailureClassification() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.url("/").toString().replace("localhost", "127.0.0.1"), true)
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
    @Test fun redirectCannotLeakSessionAndCancellationDoesNotRetry() = runBlocking {
        MockWebServer().use { server -> MockWebServer().use { other ->
            server.start(); other.start()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.url("/").toString().replace("localhost", "127.0.0.1"), true)
            val access = AccessRecord(origin.origin, info(), "hirmos_session=${"c".repeat(43)}; Path=/; HttpOnly; Max-Age=86400")
            server.enqueue(reply(302).addHeader("Location", other.url("/")).build())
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
            server.start()
            val http = HirmosHttp(true)
            val origin = ServerAddress.parse(server.url("/").toString().replace("localhost", "127.0.0.1"), true)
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
    @Test fun rejectsUnsafeCookie() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val origin = ServerAddress.parse(server.url("/").toString().replace("localhost", "127.0.0.1"), true)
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
            withContext(Dispatchers.Main) { repository.closeAlbum(); repository.closeResults() }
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
        var sessionCalls = 0
        var fail: OnlineFailure? = null
        var gate: CompletableDeferred<Unit>? = null
        val started = CompletableDeferred<Unit>()
        override suspend fun login(server: ServerAddress, email: String, password: String, previous: AccessRecord?): AccessRecord {
            started.complete(Unit); gate?.await(); return record()
        }
        override suspend fun session(access: AccessRecord): SessionInfo { sessionCalls++; fail?.let { throw it }; return info() }
        override suspend fun logout(access: AccessRecord) {}
        override suspend fun albums(access: AccessRecord, cursor: String?) = AlbumPage(emptyList(), null)
        override suspend fun album(access: AccessRecord, id: String) =
            RemoteAlbum(id, "Test", "Test", 1, null, listOf(track(access, "chosen")))
        override suspend fun track(access: AccessRecord, id: String) = RemoteTrack(id, "Test", "Test", 1000, "Test", "album")
        override suspend fun search(access: AccessRecord, term: String, cursor: String?): SearchPage {
            fail?.let { throw it }
            gate?.let { started.complete(Unit); it.await() }
            return SearchPage(listOf(ArtistCard("artist", "Test", 1)), emptyList(), listOf(track(access, "chosen")), null)
        }
        override suspend fun artistTracks(access: AccessRecord, id: String, cursor: String?) =
            SearchPage(emptyList(), emptyList(), listOf(track(access, "chosen")), null)
    }
}
