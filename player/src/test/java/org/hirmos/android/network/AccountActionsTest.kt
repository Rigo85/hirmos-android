package org.hirmos.android.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AccountActionsTest {
    private val current = SessionRow(id(), true, "This device", 1, 2, 3)
    private val other = current.copy(id = id(), current = false, client = "Browser")
    private val disconnected = ListeningAccount(null, null, false, 0, 0, 0, null, 0, null)
    private val linked = disconnected.copy(username = "listener", enabledAt = 1, held = 3)
    private val token = id()
    private fun id() = UUID.randomUUID().toString()

    private inner class Fixture : AccountGateway {
        val profile = Account(id(), "example@example.test", "Test", "user")
        val access = AccessRecord("https://music.example.test", SessionInfo(profile, 42), id())
        val initial = OnlineState(phase = AccessPhase.READY, account = profile, destination = Destination.LIBRARY,
            section = LibrarySection.ARTISTS, searchTerm = "test", favoriteMarks = mapOf("a" to true),
            history = listOf(Detail.Saved(123, "album", true, null)))
        val state = MutableStateFlow(initial)
        var closed = false
        var rotated = false
        var now = 100L
        var status = linked
        var writes = 0
        var reads = 0
        var failure: OnlineFailure? = null
        val offsets = mutableListOf<Int>()
        val commands = mutableListOf<ListeningChange>()
        val actions = AccountActions(state, this, { false }, { now }, { closed = true },
            { old, updated -> assertSame(access, old); assertNotEquals(access.cookie, updated.cookie); rotated = true }
        ) { writing, block ->
            if (writing) writes++ else reads++
            runBlocking { block(access) }
        }
        val panel get() = requireNotNull(state.value.settings)
        fun enter(section: AccountSection, online: Boolean = true) {
            actions.open()
            actions.visit(section, online)
        }
        override suspend fun sessions(access: AccessRecord, offset: Int): SessionPage {
            offsets.add(offset)
            failure?.let { throw it }
            return if (offset == 0) SessionPage(listOf(current, other), true, 2)
                else SessionPage(listOf(other, other.copy(id = id())), false, 4)
        }
        override suspend fun closeSessions(access: AccessRecord, target: CloseSessions): Int {
            failure?.let { throw it }
            return 1
        }
        override suspend fun listenBrainz(access: AccessRecord) = status
        override suspend fun editListening(access: AccessRecord, command: ListeningChange): ListeningResult {
            commands.add(command)
            failure?.let { throw it }
            status = if (command == ListeningChange.Disconnect) disconnected else linked
            return ListeningResult(status, if (command is ListeningChange.Retry) 3 else null)
        }
        override suspend fun password(access: AccessRecord, current: String, replacement: String): AccessRecord {
            failure?.let { throw it }
            return AccessRecord(access.server, access.session, id())
        }
    }

    @Test fun onlyRecognizedAgentFamiliesAreDisplayed() {
        assertEquals("Hirmos para Android", sessionClient("Hirmos-Android"))
        assertEquals("Firefox · Android", sessionClient("Android Firefox/1"))
        assertEquals("Edge · Windows", sessionClient("Windows Chrome/1 Safari/1 Edg/1"))
        assertEquals("Chrome / Chromium · Linux", sessionClient("Linux Chrome/1 Safari/1"))
        assertEquals("Safari · iOS", sessionClient("iPhone Safari/1"))
        assertEquals("Cliente sin identificar", sessionClient(null))
        assertFalse(sessionClient(token).contains(token))
        assertFalse(deliveryProblem(token)!!.contains(token))
        assertFalse(ListeningChange.Connect(token, true).toString().contains(token))
        assertFalse(ListeningChange.Renew(token, id()).toString().contains(token))
    }

    @Test fun formBoundariesMatchTheApiAndDoNotTrimPasswords() {
        for (n in listOf(0, 1, 11, 12, 1024, 1025)) {
            val s = "a".repeat(n)
            assertEquals(n in 12..1024, validNewPassword("x", s, s))
            assertEquals(n in 1..1024, validNewPassword(s, token, token))
        }
        assertTrue(validNewPassword(" ", " abcdefghij ", " abcdefghij "))
        assertFalse(validNewPassword("x", token, " $token"))
        for (n in listOf(0, 15, 16, 256, 257)) assertEquals(n in 16..256, validUserToken("a".repeat(n)))
        assertTrue(validUserToken("  $token  "))
        assertFalse(validUserToken("$token/1"))
    }

    @Test fun returningPreservesTheWholeCatalogIncludingSavedDetail() = with(Fixture()) {
        enter(AccountSection.SESSIONS, online = false)
        assertEquals(0, reads)
        assertNull(panel.sessions)
        actions.refresh(panel)
        val first = panel
        actions.refresh(panel, more = true)
        assertEquals(listOf(0, 2), offsets)
        assertEquals(3, panel.sessions!!.sessions.size)
        actions.close(first, CloseSessions.All)
        actions.close(panel, CloseSessions.One(other.copy(id = id())))
        assertEquals(0, writes)
        actions.back()
        assertEquals(AccountSection.OVERVIEW, panel.section)
        actions.back()
        assertEquals(initial, state.value)
    }

    @Test fun closingAnotherClientNeverSignsOutTheCurrentDevice() {
        for (target in listOf(CloseSessions.One(other), CloseSessions.Others, CloseSessions.One(current), CloseSessions.All)) {
            with(Fixture()) {
                enter(AccountSection.SESSIONS)
                actions.close(panel, target)
                assertEquals(1, writes)
                assertEquals(target == CloseSessions.All || target == CloseSessions.One(current), closed)
                if (!closed) assertEquals(listOf(current), panel.sessions!!.sessions)
            }
        }
    }

    @Test fun anUnconfirmedCloseRequiresRefreshingAndIsNeverAutomaticallyReplayed() = with(Fixture()) {
        enter(AccountSection.SESSIONS)
        failure = OnlineFailure(OnlineFailure.Kind.NETWORK)
        actions.close(panel, CloseSessions.All)
        assertTrue(panel.refreshRequired)
        assertFalse(closed)
        failure = null
        actions.close(panel, CloseSessions.All)
        assertEquals(1, writes)
        actions.refresh(panel)
        assertFalse(panel.refreshRequired)
        assertEquals(1, writes)
    }

    @Test fun cooldownSurvivesNavigationButDoesNotBlockAnUnrelatedRead() = with(Fixture()) {
        enter(AccountSection.PASSWORD)
        failure = OnlineFailure(OnlineFailure.Kind.RATE_LIMIT, 3000)
        actions.changePassword(panel, "x", token, token)
        assertEquals(3100, panel.retryAt)
        actions.back()
        failure = null
        actions.visit(AccountSection.SESSIONS, true)
        assertEquals(1, reads)
        actions.back()
        actions.visit(AccountSection.PASSWORD, true)
        actions.changePassword(panel, "x", token, token)
        assertFalse(rotated)
        now = 3101
        actions.changePassword(panel, "x", token, "different")
        assertFalse(rotated)
        actions.changePassword(panel, "x", token, token)
        assertTrue(rotated)
        assertFalse(panel.toString().contains(token))
        assertEquals(2, writes)
    }

    @Test fun aNewLinkRequiresConsentAndAnExistingOneUsesRenewal() = with(Fixture()) {
        status = disconnected
        enter(AccountSection.LISTENING)
        actions.link(panel, token, false)
        actions.link(panel, "short", true)
        assertEquals(0, writes)
        actions.link(panel, "  $token ", true)
        assertTrue((commands.single() as ListeningChange.Connect).consent)
        assertTrue(panel.listening!!.connected)
        actions.link(panel, token, false)
        assertTrue(commands.last() is ListeningChange.Renew)
        assertFalse(state.value.toString().contains(token))
        actions.disconnect(panel)
        assertEquals(ListeningChange.Disconnect, commands.last())
        assertFalse(panel.listening!!.connected)
    }

    @Test fun aRelinkBetweenOpeningAndConfirmingAbortsTheDestructiveRequest() {
        for (retry in listOf(true, false)) with(Fixture()) {
            enter(AccountSection.LISTENING)
            status = linked.copy(enabledAt = 2)
            if (retry) actions.retryHeld(panel) else actions.disconnect(panel)
            assertTrue(commands.isEmpty())
            assertNotNull(panel.error)
            assertEquals(status, panel.listening)
        }
    }

    @Test fun manualRetryReusesTheReceiptAfterLostAcknowledgement() = with(Fixture()) {
        enter(AccountSection.LISTENING)
        failure = OnlineFailure(OnlineFailure.Kind.UNAVAILABLE)
        actions.retryHeld(panel)
        assertTrue(panel.refreshRequired)
        actions.retryHeld(panel)
        assertEquals(1, commands.size)
        failure = null
        actions.refresh(panel)
        actions.retryHeld(panel)
        val ids = commands.map { (it as ListeningChange.Retry).requestId }
        assertEquals(2, ids.size)
        assertEquals(ids.first(), ids.last())
        actions.retryHeld(panel)
        assertNotEquals(ids.first(), (commands.last() as ListeningChange.Retry).requestId)
    }

    @Test fun suspendedOrEmptyDeliveryQueuesCannotBeRetried() = with(Fixture()) {
        for (account in listOf(disconnected, linked.copy(suspended = true), linked.copy(held = 0))) {
            status = account
            enter(AccountSection.LISTENING)
            actions.retryHeld(panel)
            actions.back()
        }
        assertTrue(commands.isEmpty())
    }
}
