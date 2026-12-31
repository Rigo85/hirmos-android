package org.hirmos.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.hirmos.android.data.AccessStore
import org.hirmos.android.network.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AccountTest {
    private val http = HirmosHttp(true)
    private val info = SessionInfo(Account(id(), "listener@example.test", "Listener", "user"),
        System.currentTimeMillis() + 3_600_000)
    private val access = AccessRecord("https://music.example.test", info, id())
    private val fixture get() = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
        .open("account-contract.json").bufferedReader().use { it.readText() })
    private val rows get() = fixture.getJSONObject("sessions")
    private val status get() = fixture.getJSONObject("status")
    private fun id() = UUID.randomUUID().toString()
    private val old = "x".repeat(43)
    private fun cookie(secret: String) = "hirmos_session=$secret; Path=/; HttpOnly; Max-Age=86400"
    private fun response(body: JSONObject, code: Int = 200) = MockResponse.Builder().code(code)
        .addHeader("Content-Type", "application/json").body(body.toString())
    private fun MockWebServer.reply(body: JSONObject) = enqueue(response(body).build())
    private fun MockWebServer.received(verb: String, resource: String): RecordedRequest {
        val request = takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(verb, request.method)
        assertEquals("/api/account/$resource", request.url.encodedPath)
        assertEquals("no-store", request.headers["Cache-Control"])
        assertTrue(request.headers["Cookie"] == "hirmos_session=$old")
        assertNull(request.headers["Authorization"])
        assertNull(request.headers["x-hirmos-account-id"])
        if (verb != "GET") assertNull(request.url.query)
        return request
    }

    private fun server(block: suspend MockWebServer.(AccessRecord) -> Unit) = runBlocking {
        MockWebServer().use { mock ->
            mock.startLoopback()
            mock.block(AccessRecord(mock.loopbackUrl.trimEnd('/'), info, cookie(old)))
        }
    }

    private suspend fun expect(kind: OnlineFailure.Kind, block: suspend () -> Any?) {
        try { block(); fail("Expected $kind") } catch (e: OnlineFailure) { assertEquals(kind, e.kind) }
    }

    @Test fun sessionResourcesUseTheAuthenticatedCookieAndRealVerbs() = server { user ->
        reply(rows)
        val page = http.sessions(user, 0)
        assertTrue(page.sessions.first().current)
        assertEquals("Hirmos para Android", page.sessions.first().client)
        assertEquals("Firefox · Linux", page.sessions.last().client)
        assertEquals("0", received("GET", "sessions").url.queryParameter("offset"))
        val other = page.sessions.last()
        enqueue(MockResponse.Builder().code(204).build())
        assertEquals(1, http.closeSessions(user, CloseSessions.One(other)))
        received("DELETE", "sessions/" + other.id)
        for ((target, wire) in listOf(CloseSessions.Others to "others", CloseSessions.All to "all")) {
            reply(JSONObject().put("revoked", 4))
            assertEquals(4, http.closeSessions(user, target))
            val posted = JSONObject(received("POST", "sessions/revoke").body!!.utf8())
            assertEquals(1, posted.length())
            assertEquals(wire, posted.getString("scope"))
        }
    }

    @Test fun rejectsAmbiguousOrMalformedSessionsBeforeTheyCanBeClosed() = server { user ->
        for (body in listOf(rows.apply { getJSONArray("sessions").getJSONObject(1).put("current", true) },
            rows.apply { getJSONArray("sessions").getJSONObject(1).put("id", "../me") },
            rows.apply { getJSONArray("sessions").getJSONObject(0).put("lastSeenAt", JSONObject.NULL) },
            rows.apply { getJSONArray("sessions").getJSONObject(1).put("id", getJSONArray("sessions").getJSONObject(0).get("id")) },
            rows.put("hasMore", "true"))) {
            reply(body)
            expect(OnlineFailure.Kind.RESPONSE) { http.sessions(user, 0) }
        }
        reply(rows)
        expect(OnlineFailure.Kind.RESPONSE) { http.sessions(user, 50) }
        expect(OnlineFailure.Kind.RESPONSE) { http.sessions(user, 10001) }
        assertEquals(6, requestCount)
    }

    @Test fun listenBrainzLifecycleUsesConsentAndReceiptsButNeverTheTokenInAUrl() = server { user ->
        val token = id()
        val requestId = id()
        reply(status)
        val account = http.listenBrainz(user)
        assertEquals(3, account.held)
        assertEquals(1, account.uncertain)
        assertEquals(19, account.sent)
        assertTrue(account.connected)
        assertNotNull(account.oldest)
        assertNotNull(account.problem)
        assertNull(received("GET", "listenbrainz").url.query)
        expect(OnlineFailure.Kind.RESPONSE) { http.editListening(user, ListeningChange.Connect(token, false)) }
        assertEquals(1, requestCount)
        reply(status)
        http.editListening(user, ListeningChange.Connect(token, true))
        val connect = JSONObject(received("POST", "listenbrainz").body!!.utf8())
        assertEquals(2, connect.length())
        assertTrue(connect.getBoolean("consent") && connect.getString("token") == token)
        reply(status)
        http.editListening(user, ListeningChange.Renew(token, requestId))
        val renew = JSONObject(received("POST", "listenbrainz/credential").body!!.utf8())
        assertEquals(2, renew.length())
        assertTrue(renew.getString("token") == token)
        assertEquals(requestId, renew.getString("requestId"))
        reply(JSONObject().put("recovered", 3).put("status", status.put("held", 0)))
        val retry = http.editListening(user, ListeningChange.Retry(requestId))
        assertEquals(3, retry.recovered)
        assertEquals(0, retry.account.held)
        val posted = JSONObject(received("POST", "listenbrainz/retry").body!!.utf8())
        assertEquals(1, posted.length())
        assertEquals(requestId, posted.getString("requestId"))
        enqueue(MockResponse.Builder().code(204).build())
        assertFalse(http.editListening(user, ListeningChange.Disconnect).account.connected)
        received("DELETE", "listenbrainz")
    }

    @Test fun malformedStatusesAndUnexpectedSuccessCodesCannotLookLikeASuccessfulEdit() = server { user ->
        for (json in listOf(status.put("connected", false), status.put("username", JSONObject.NULL),
            status.put("pending", -1), status.put("held", 1.5), status.put("connected", "true"))) {
            reply(json)
            expect(OnlineFailure.Kind.RESPONSE) { http.listenBrainz(user) }
        }
        reply(status)
        expect(OnlineFailure.Kind.RESPONSE) { http.editListening(user, ListeningChange.Disconnect) }
        enqueue(MockResponse.Builder().code(204).build())
        expect(OnlineFailure.Kind.RESPONSE) { http.editListening(user, ListeningChange.Renew(id(), id())) }
    }

    @Test fun invalidProviderTokenAndReauthenticationErrorsDifferFromExpiredHirmosCredentials() = server { user ->
        for ((code, statusCode, kind) in listOf(
            Triple("INVALID_TOKEN", 400, OnlineFailure.Kind.INVALID_TOKEN),
            Triple("ACCOUNT_MISMATCH", 409, OnlineFailure.Kind.TOKEN_OWNER),
            Triple("ALREADY_CONNECTED", 409, OnlineFailure.Kind.LISTENING_CHANGED),
            Triple("CONNECTION_INACTIVE", 409, OnlineFailure.Kind.LISTENING_CHANGED),
            Triple("UNAUTHORIZED", 401, OnlineFailure.Kind.SESSION))) {
            enqueue(response(JSONObject().put("code", code), statusCode).build())
            expect(kind) { http.editListening(user, ListeningChange.Renew(id(), id())) }
        }
        enqueue(response(JSONObject().put("code", "REAUTH_REQUIRED"), 403).build())
        expect(OnlineFailure.Kind.REAUTH) { http.password(user, id(), id()) }
        enqueue(response(JSONObject().put("code", "SESSION_NOT_FOUND"), 404).build())
        expect(OnlineFailure.Kind.SESSION_GONE) { http.closeSessions(user, CloseSessions.One(
            AccountJson.sessions(rows, 0).sessions.last())) }
        assertEquals(7, requestCount)
    }

    @Test fun passwordRequiresANewHostOnlyCookieForTheSameAccount() = server { user ->
        val rotated = "y".repeat(43)
        val session = OnlineJson.sessionJson(info)
        val current = id()
        val replacement = " " + id() + " "
        enqueue(response(session).addHeader("Set-Cookie", cookie(rotated)).build())
        val result = http.password(user, current, replacement)
        assertTrue(result.cookie!!.contains(rotated))
        val posted = JSONObject(received("POST", "password").body!!.utf8())
        assertEquals(2, posted.length())
        assertTrue(posted.getString("currentPassword") == current && posted.getString("newPassword") == replacement)
        for (header in listOf(null, cookie(old), cookie(rotated).replace("HttpOnly", "Secure"),
            cookie(rotated).replace("Path=/", "Path=/else"))) {
            val response = response(session)
            if (header != null) response.addHeader("Set-Cookie", header)
            enqueue(response.build())
            expect(OnlineFailure.Kind.RESPONSE) { http.password(user, current, replacement) }
        }
        enqueue(response(OnlineJson.sessionJson(info.copy(account = info.account.copy(id = id()))))
            .addHeader("Set-Cookie", cookie(rotated)).build())
        expect(OnlineFailure.Kind.ACCOUNT_CHANGED) { http.password(user, current, replacement) }
    }

    @Test fun offlineAndAmbiguousAccountWritesAreNeverAutomaticallyReplayed() = server { user ->
        val offline = HirmosHttp(true, hasNetwork = { false })
        expect(OnlineFailure.Kind.NETWORK) { offline.password(user, id(), id()) }
        assertEquals(0, requestCount)
        fun unavailable() = enqueue(response(JSONObject(), 503).addHeader("Retry-After", "0").build())
        unavailable()
        expect(OnlineFailure.Kind.UNAVAILABLE) { http.password(user, id(), id()) }
        unavailable()
        expect(OnlineFailure.Kind.UNAVAILABLE) { http.closeSessions(user, CloseSessions.All) }
        unavailable()
        expect(OnlineFailure.Kind.UNAVAILABLE) { http.editListening(user, ListeningChange.Disconnect) }
        enqueue(response(JSONObject(), 429).addHeader("Retry-After", "60").build())
        try { http.editListening(user, ListeningChange.Connect(id(), true)); fail("Expected cooldown") }
        catch (e: OnlineFailure) {
            assertEquals(OnlineFailure.Kind.RATE_LIMIT, e.kind)
            assertEquals(60_000L, e.retryAfterMs)
        }
        assertEquals(4, requestCount)
    }

    private inner class Local : OnlineGateway by http, AccessStore {
        var value: AccessRecord? = access
        var hold: CompletableDeferred<Unit>? = null
        var failure: OnlineFailure.Kind? = null
        var logouts = 0
        var rejectSave = false
        override fun read() = value
        override fun write(record: AccessRecord?) {
            if (rejectSave && record?.cookie != null) error("storage")
            value = record
        }
        override suspend fun session(access: AccessRecord) = info
        override suspend fun logout(access: AccessRecord) { logouts++ }
        override suspend fun sessions(access: AccessRecord, offset: Int): SessionPage {
            hold?.await()
            return AccountJson.sessions(rows, offset)
        }
        override suspend fun closeSessions(access: AccessRecord, target: CloseSessions) = 1
        override suspend fun listenBrainz(access: AccessRecord) = AccountJson.listening(status)
        override suspend fun editListening(access: AccessRecord, command: ListeningChange): ListeningResult {
            throw OnlineFailure(requireNotNull(failure))
        }
        override suspend fun password(access: AccessRecord, current: String, replacement: String): AccessRecord {
            hold?.await()
            failure?.let { throw OnlineFailure(it) }
            return AccessRecord(access.server, info, id())
        }
    }

    private fun repository(block: suspend OnlineRepository.(Local) -> Unit) = runBlocking {
        withTimeout(8_000) {
            val local = Local()
            val repository = OnlineRepository(local, local, this)
            repository.initialize()
            repository.state.first { it.phase == AccessPhase.READY && !it.busy }
            repository.settings.open()
            repository.block(local)
        }
    }
    private suspend fun OnlineRepository.idle() = state.first { !it.busy }
    private val OnlineRepository.panel get() = requireNotNull(state.value.settings)

    @Test fun localRotationSurvivesDismissalAndNeverPublishesAnUnstoredCredential() = repository { local ->
        settings.visit(AccountSection.PASSWORD, true)
        val lock = CompletableDeferred<Unit>()
        local.hold = lock
        val oldAccess = authenticatedAccess.value!!
        settings.changePassword(panel, id(), id(), "different")
        assertFalse(state.value.busy)
        val next = id()
        settings.changePassword(panel, id(), next, next)
        assertTrue(state.value.busy)
        assertFalse(cancelRead())
        settings.back()
        assertEquals(AccountSection.PASSWORD, panel.section)
        lock.complete(Unit)
        idle()
        assertNotEquals(oldAccess.cookie, authenticatedAccess.value!!.cookie)
        assertSame(local.value, authenticatedAccess.value)
        assertNotNull(panel.notice)
        settings.back()
        settings.back()
        assertNull(state.value.settings)
        assertEquals(AccessPhase.READY, state.value.phase)
        local.rejectSave = true
        settings.open()
        settings.visit(AccountSection.PASSWORD, true)
        settings.changePassword(panel, id(), next, next)
        assertEquals(AccessPhase.LOGIN, idle().phase)
        assertNull(authenticatedAccess.value)
        assertNull(local.value!!.cookie)
        assertEquals(info.account, local.value!!.session.account)
    }

    @Test fun revokingThisSessionKeepsTheProfileAndRequiresNoSecondLogout() = repository { local ->
        settings.visit(AccountSection.SESSIONS, true)
        idle()
        settings.close(panel, CloseSessions.One(panel.sessions!!.sessions.last()))
        assertEquals(AccessPhase.READY, idle().phase)
        assertNotNull(authenticatedAccess.value)
        settings.close(panel, CloseSessions.One(panel.sessions!!.sessions.single()))
        assertEquals(AccessPhase.LOGIN, idle().phase)
        assertNull(authenticatedAccess.value)
        assertNull(local.value!!.cookie)
        assertEquals(info.account, state.value.account)
        assertEquals(0, local.logouts)
    }

    @Test fun dismissingAReadAndLoggingOutDuringAWritingOperationDiscardsLateResponses() = repository { local ->
        val lock = CompletableDeferred<Unit>()
        local.hold = lock
        settings.visit(AccountSection.SESSIONS, true)
        yield()
        assertTrue(state.value.reading)
        assertTrue(back())
        settings.visit(AccountSection.PASSWORD, true)
        val replacement = id()
        settings.changePassword(panel, id(), replacement, replacement)
        yield()
        logout()
        lock.complete(Unit)
        assertEquals(AccessPhase.LOGIN, idle().phase)
        assertNull(local.value!!.cookie)
        assertNull(authenticatedAccess.value)
        assertNull(state.value.settings)
    }

    @Test fun incorrectPasswordAndProviderOwnerDoNotEndAnAuthorizedSession() = repository { local ->
        settings.visit(AccountSection.PASSWORD, true)
        local.failure = OnlineFailure.Kind.REAUTH
        val replacement = id()
        settings.changePassword(panel, id(), replacement, replacement)
        assertEquals(AccessPhase.READY, idle().phase)
        assertNotNull(panel.error)
        settings.back()
        settings.visit(AccountSection.LISTENING, true)
        idle()
        local.failure = OnlineFailure.Kind.TOKEN_OWNER
        settings.link(panel, id(), false)
        assertEquals(AccessPhase.READY, idle().phase)
        assertNotNull(panel.error)
        assertTrue(panel.listening!!.connected)
        local.failure = OnlineFailure.Kind.SESSION
        settings.link(panel, id(), false)
        assertEquals(AccessPhase.LOGIN, idle().phase)
        assertNull(authenticatedAccess.value)
    }
}
