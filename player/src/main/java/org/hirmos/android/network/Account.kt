package org.hirmos.android.network

import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** All requests use the cookie of the signed-in profile. IDs only identify resources. */
interface AccountGateway {
    suspend fun sessions(access: AccessRecord, offset: Int): SessionPage
    suspend fun closeSessions(access: AccessRecord, target: CloseSessions): Int
    suspend fun password(access: AccessRecord, current: String, replacement: String): AccessRecord
    suspend fun listenBrainz(access: AccessRecord): ListeningAccount
    suspend fun editListening(access: AccessRecord, command: ListeningChange): ListeningResult
}

data class SessionRow(val id: String, val current: Boolean, val client: String,
    val started: Long, val seen: Long, val expires: Long)

data class SessionPage(val sessions: List<SessionRow>, val hasMore: Boolean, val next: Int) {
    internal fun append(page: SessionPage): SessionPage {
        require(page.next > next || !page.hasMore)
        require(page.sessions.none { it.current })
        // A newly opened session can shift the offset. Keep resource IDs unique.
        return page.copy(sessions = (sessions + page.sessions).distinctBy { it.id })
    }
}

sealed interface CloseSessions {
    data class One(val session: SessionRow) : CloseSessions
    data object Others : CloseSessions
    data object All : CloseSessions
}

data class ListeningAccount(val username: String?, val enabledAt: Long?, val suspended: Boolean,
    val pending: Int, val sent: Int, val held: Int, val oldest: Long?, val uncertain: Int, val problem: String?) {
    val connected get() = username != null
    internal fun sameConnection(other: ListeningAccount) =
        connected && username == other.username && enabledAt == other.enabledAt
    override fun toString() = "ListeningAccount(redacted)"
}

data class ListeningResult(val account: ListeningAccount, val recovered: Int? = null)

// Ephemeral arguments, never part of UI state, SavedState or diagnostics.
sealed interface ListeningChange {
    class Connect(val token: String, val consent: Boolean) : ListeningChange
    class Renew(val token: String, val requestId: String) : ListeningChange
    class Retry(val requestId: String) : ListeningChange
    data object Disconnect : ListeningChange
}

internal fun validUserToken(text: String) = userToken.matches(text.trim())
private val userToken = Regex("[a-zA-Z0-9-]{16,256}")
internal fun validNewPassword(current: String, replacement: String, repeat: String) =
    current.length in 1..1024 && replacement.length in 12..1024 && replacement == repeat

internal fun sessionClient(agent: String?): String {
    val ua = agent.orEmpty()
    if (ua == HIRMOS_USER_AGENT || ua.startsWith("$HIRMOS_USER_AGENT/")) return "Hirmos para Android"
    val client = when {
        "Edg/" in ua || "EdgA/" in ua -> "Edge"
        "Firefox/" in ua || "FxiOS/" in ua -> "Firefox"
        "Chrome/" in ua || "CriOS/" in ua -> "Chrome / Chromium"
        "Safari/" in ua -> "Safari"
        else -> "Cliente sin identificar"
    }
    val platform = when {
        "Android" in ua -> "Android"
        "iPhone" in ua || "iPad" in ua -> "iOS"
        "Windows" in ua -> "Windows"
        "Macintosh" in ua -> "macOS"
        "Linux" in ua -> "Linux"
        else -> return client
    }
    return "$client · $platform"
}

internal fun deliveryProblem(code: String?): String? = when {
    code.isNullOrBlank() -> null
    code.startsWith("database_") || code == "gate_wait" -> "Esperando a que se recupere la base de datos."
    code == "gate_cooldown" -> "Esperando el turno de envío."
    code == "gate_recovery_required" -> "El administrador debe revisar un envío interrumpido."
    code == "metadata_wait" -> "Esperando la identificación de la canción."
    code == "authorization" -> "ListenBrainz rechazó el token."
    code == "delivery_uncertain" -> "Se agotaron los intentos sin confirmar la respuesta."
    code == "retry_exhausted" -> "Se agotaron los intentos de envío."
    code == "invalid_response" -> "La respuesta de ListenBrainz no se pudo validar."
    else -> "La escucha sigue guardada. No se confirmó su entrega."
}

internal object AccountJson {
    fun id(value: String): String {
        require(UUID.fromString(value).toString().equals(value, ignoreCase = true))
        return value
    }

    private fun JSONObject.flag(key: String) = get(key) as Boolean
    private fun JSONObject.text(key: String): String? =
        if (get(key) === JSONObject.NULL) null else get(key) as String
    private fun JSONObject.time(key: String) = text(key)?.let { Instant.parse(it).toEpochMilli() }
    fun count(json: JSONObject, key: String) = (json.get(key) as Int).also { require(it >= 0) }

    fun sessions(json: JSONObject, offset: Int): SessionPage {
        val array = json.getJSONArray("sessions")
        val more = json.flag("hasMore")
        require(array.length() <= 50 && (!more || array.length() > 0))
        val rows = List(array.length()) { index ->
            val item = array.getJSONObject(index)
            SessionRow(id(item.get("id") as String), item.flag("current"), sessionClient(item.text("userAgent")),
                requireNotNull(item.time("createdAt")), requireNotNull(item.time("lastSeenAt")),
                requireNotNull(item.time("expiresAt")))
        }
        require(rows.distinctBy { it.id }.size == rows.size)
        require(rows.count { it.current } <= 1 && (offset == 0 || rows.none { it.current }))
        return SessionPage(rows, more, offset + rows.size)
    }

    fun listening(json: JSONObject): ListeningAccount {
        val connected = json.flag("connected")
        val user = json.text("username")
        val since = json.time("enabledAt")
        require(if (connected) !user.isNullOrBlank() && user.length <= 256 && since != null else user == null && since == null)
        val value = ListeningAccount(user, since, json.flag("suspended"), count(json, "pending"),
            count(json, "sent"), count(json, "held"), if (json.has("oldestPendingAt")) json.time("oldestPendingAt") else null,
            if (json.has("uncertain")) count(json, "uncertain") else 0, deliveryProblem(json.text("lastError")))
        require(connected || (!value.suspended && value.held == 0 && value.pending == 0 && value.uncertain == 0))
        return value
    }
}
