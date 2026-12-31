package org.hirmos.android.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

enum class AccountSection { OVERVIEW, SESSIONS, LISTENING, PASSWORD }

data class AccountPanel(
    val section: AccountSection = AccountSection.OVERVIEW,
    val sessions: SessionPage? = null, val listening: ListeningAccount? = null,
    val notice: String? = null, val error: String? = null,
    val retryAt: Long = 0, val refreshRequired: Boolean = false,
)

/** Serialized with the repository's authenticated writes. Holds no token or password. */
class AccountActions internal constructor(
    private val state: MutableStateFlow<OnlineState>,
    private val gateway: AccountGateway,
    private val cancelRead: () -> Boolean,
    private val now: () -> Long,
    private val endAccess: suspend () -> Unit,
    private val rotate: suspend (AccessRecord, AccessRecord) -> Unit,
    private val submit: (Boolean, suspend (AccessRecord) -> Unit) -> Unit,
) {
    private val panel get() = state.value.settings
    private val waits = mutableMapOf<AccountSection, Long>()
    private var retry: Pair<ListeningAccount, String>? = null

    internal fun reset() {
        waits.clear()
        retry = null
    }

    fun open() {
        if (!state.value.canNavigate || state.value.playlistDialog != null || panel != null) return
        cancelRead()
        state.value = state.value.copy(settings = AccountPanel())
    }

    fun back() {
        val current = panel ?: return
        if (!state.value.canNavigate) return
        cancelRead()
        state.value = state.value.copy(settings = if (current.section == AccountSection.OVERVIEW) null else AccountPanel())
    }

    fun visit(section: AccountSection, online: Boolean) {
        if (state.value.busy || panel?.section != AccountSection.OVERVIEW || section == AccountSection.OVERVIEW) return
        val next = AccountPanel(section = section, retryAt = waits[section] ?: 0)
        state.value = state.value.copy(settings = next)
        if (online && section != AccountSection.PASSWORD) refresh(next)
    }

    private fun perform(expected: AccountPanel, writing: Boolean,
        block: suspend (AccessRecord) -> AccountPanel?) {
        val before = state.value
        if (panel !== expected || before.phase != AccessPhase.READY || before.busy ||
            before.retryAt > now() || expected.retryAt > now() || writing && expected.refreshRequired) return
        submit(writing) { access ->
            val next = try {
                block(access)
            } catch (error: OnlineFailure) {
                currentCoroutineContext().ensureActive()
                if (error.kind == OnlineFailure.Kind.SESSION || error.kind == OnlineFailure.Kind.ACCOUNT_CHANGED ||
                    error.kind == OnlineFailure.Kind.STORAGE) throw error
                val deadline = if (error.retryAfterMs > 0) now() + error.retryAfterMs else 0L
                waits[expected.section] = deadline
                val uncertain = writing && error.kind in setOf(OnlineFailure.Kind.NETWORK,
                    OnlineFailure.Kind.UNAVAILABLE, OnlineFailure.Kind.RESPONSE)
                val message = when {
                    uncertain && expected.section == AccountSection.PASSWORD ->
                        "No pudimos confirmar el cambio. Si tienes que volver a entrar, prueba la nueva contraseña antes de repetirlo."
                    uncertain && expected.section == AccountSection.SESSIONS ->
                        "No pudimos confirmar el cierre. Actualiza las sesiones antes de repetirlo."
                    uncertain -> "No pudimos confirmar el cambio. Actualiza el estado de ListenBrainz."
                    else -> error.userMessage
                }
                expected.copy(error = message, notice = null, retryAt = deadline,
                    refreshRequired = expected.refreshRequired || (uncertain && expected.section != AccountSection.PASSWORD) ||
                        error.kind == OnlineFailure.Kind.LISTENING_CHANGED || error.kind == OnlineFailure.Kind.SESSION_GONE)
            }
            currentCoroutineContext().ensureActive()
            if (next != null && panel === expected) state.value = state.value.copy(settings = next)
        }
    }

    fun refresh(expected: AccountPanel, more: Boolean = false) {
        if (more && (expected.sessions?.hasMore != true || expected.sessions.next > 10000 || expected.refreshRequired)) return
        perform(expected, writing = false) { access ->
            when (expected.section) {
                AccountSection.SESSIONS -> {
                    val old = expected.sessions?.takeIf { more }
                    val page = gateway.sessions(access, old?.next ?: 0)
                    AccountPanel(AccountSection.SESSIONS, sessions = old?.append(page) ?: page)
                }
                AccountSection.LISTENING -> AccountPanel(AccountSection.LISTENING, listening = gateway.listenBrainz(access))
                else -> expected
            }
        }
    }

    fun close(expected: AccountPanel, target: CloseSessions) {
        val page = expected.sessions ?: return
        if (target is CloseSessions.One && target.session !in page.sessions) return
        perform(expected, writing = true) { access ->
            val count = gateway.closeSessions(access, target)
            currentCoroutineContext().ensureActive()
            if (target == CloseSessions.All || target is CloseSessions.One && target.session.current) {
                // The server already revoked this session. Do not send a second logout.
                endAccess()
                null
            } else {
                val remaining = if (target is CloseSessions.One) page.sessions.filterNot { it.id == target.session.id }
                    else page.sessions.filter { it.current }
                val notice = when (count) {
                    0 -> "No había otras sesiones abiertas."
                    1 -> "Se cerró una sesión."
                    else -> "Se cerraron $count sesiones."
                }
                AccountPanel(AccountSection.SESSIONS,
                    sessions = SessionPage(remaining, page.hasMore && target is CloseSessions.One, remaining.size),
                    notice = notice)
            }
        }
    }

    fun changePassword(expected: AccountPanel, current: String, replacement: String, repeat: String) {
        if (expected.section != AccountSection.PASSWORD || !validNewPassword(current, replacement, repeat)) return
        perform(expected, writing = true) { access ->
            val next = gateway.password(access, current, replacement)
            currentCoroutineContext().ensureActive()
            rotate(access, next)
            AccountPanel(AccountSection.PASSWORD, notice =
                "Contraseña actualizada. Las demás sesiones se cerraron. Si se pausó la música, pulsa Reproducir.")
        }
    }

    fun link(expected: AccountPanel, token: String, consent: Boolean) {
        val status = expected.listening ?: return
        if (!validUserToken(token) || !status.connected && !consent) return
        val command = if (status.connected) ListeningChange.Renew(token.trim(), UUID.randomUUID().toString())
            else ListeningChange.Connect(token.trim(), consent)
        changeListening(expected, command)
    }

    fun retryHeld(expected: AccountPanel) {
        val status = expected.listening ?: return
        if (!status.connected || status.suspended || status.held < 1 || panel !== expected || state.value.busy) return
        // If a reply was lost, a manual retry for this connection uses the original receipt.
        val id = retry?.takeIf { status.sameConnection(it.first) }?.second ?: UUID.randomUUID().toString()
        retry = status to id
        changeListening(expected, ListeningChange.Retry(id))
    }

    fun disconnect(expected: AccountPanel) {
        if (expected.listening?.connected == true) changeListening(expected, ListeningChange.Disconnect)
    }

    private fun changeListening(expected: AccountPanel, command: ListeningChange) {
        perform(expected, writing = true) { access ->
            val previous = requireNotNull(expected.listening)
            if (command == ListeningChange.Disconnect || command is ListeningChange.Retry) {
                // A different client may have changed the link since the confirmation was shown.
                val latest = gateway.listenBrainz(access)
                currentCoroutineContext().ensureActive()
                if (!previous.sameConnection(latest) || command is ListeningChange.Retry && latest.suspended)
                    return@perform AccountPanel(AccountSection.LISTENING, listening = latest,
                        error = "Cambió el estado de ListenBrainz. Revisa la conexión antes de continuar.")
            }
            val result = gateway.editListening(access, command)
            currentCoroutineContext().ensureActive()
            if (command is ListeningChange.Retry || command == ListeningChange.Disconnect) retry = null
            val message = when (command) {
                is ListeningChange.Connect -> "Cuenta vinculada. Se enviarán solo las escuchas nuevas."
                is ListeningChange.Renew -> "Token renovado. Los envíos pendientes se conservan."
                is ListeningChange.Retry -> when (result.recovered) {
                    0 -> "Ya no había escuchas retenidas."
                    1 -> "Se preparó una escucha para reintentar el envío."
                    else -> "Se prepararon ${result.recovered} escuchas para reintentar el envío."
                }
                ListeningChange.Disconnect -> "Cuenta desvinculada. Se detuvieron los envíos nuevos."
            }
            AccountPanel(AccountSection.LISTENING, listening = result.account, notice = message)
        }
    }
}
