package org.hirmos.android.network

import org.json.JSONObject
import java.time.Instant
import java.util.UUID

data class Account(val id: String, val email: String, val name: String, val role: String)
data class SessionInfo(val account: Account, val expiresAt: Long)
class AccessRecord(val server: String, val session: SessionInfo, val cookie: String?) {
    override fun toString() = "AccessRecord(redacted)"
    fun withoutToken() = AccessRecord(server, session, null)
}
data class RemoteTrack(val id: String, val title: String, val artist: String, val durationMs: Long, val album: String = "")
data class RemoteAlbum(val id: String, val name: String, val artist: String, val songCount: Int,
    val year: Int?, val tracks: List<RemoteTrack> = emptyList())
data class AlbumPage(val albums: List<RemoteAlbum>, val nextCursor: String?)

object OnlineJson {
    fun session(json: JSONObject): SessionInfo {
        val user = json.getJSONObject("user")
        val id = user.getString("id"); UUID.fromString(id)
        val role = user.getString("role"); require(role in setOf("user", "admin"))
        return SessionInfo(Account(id, user.getString("email"), user.getString("displayName"), role),
            Instant.parse(json.getString("expiresAt")).toEpochMilli())
    }
    fun sessionJson(session: SessionInfo) = JSONObject().put("user", JSONObject()
        .put("id", session.account.id).put("email", session.account.email)
        .put("displayName", session.account.name).put("role", session.account.role))
        .put("expiresAt", Instant.ofEpochMilli(session.expiresAt).toString())

    fun album(json: JSONObject): RemoteAlbum {
        val tracks = json.optJSONArray("tracks")
        require((tracks?.length() ?: 0) <= 5000)
        return RemoteAlbum(json.getString("id"), json.getString("name"), json.getString("artist"),
            json.getInt("songCount").also { require(it >= 0) },
            if (json.isNull("year")) null else json.getInt("year"),
            List(tracks?.length() ?: 0) { index ->
                val track = tracks!!.getJSONObject(index)
                RemoteTrack(track.getString("id"), track.getString("title"), track.getString("artist"),
                    track.getLong("durationMs").also { require(it >= 0) }, track.optString("album"))
            })
    }
    fun albums(json: JSONObject): AlbumPage {
        val rows = json.getJSONArray("albums"); require(rows.length() <= 100)
        return AlbumPage(List(rows.length()) { album(rows.getJSONObject(it)) },
            if (json.isNull("nextCursor")) null else json.getString("nextCursor"))
    }
}

class OnlineFailure(val kind: Kind, val retryAfterMs: Long = 0, val requestId: String? = null) : Exception(kind.name) {
    enum class Kind { CREDENTIALS, SESSION, FORBIDDEN, ACCOUNT_CHANGED, RATE_LIMIT, UNAVAILABLE, NETWORK, TLS, RESPONSE, STORAGE }
    val userMessage: String get() = when (kind) {
        Kind.CREDENTIALS -> "El correo o la contraseña no son válidos."
        Kind.SESSION -> "Tu acceso online terminó. Puedes renovarlo aquí."
        Kind.FORBIDDEN -> "Esta cuenta no tiene permiso para consultar este recurso."
        Kind.ACCOUNT_CHANGED -> "La cuenta recibida no corresponde al acceso que intentabas renovar."
        Kind.RATE_LIMIT -> "El servidor pidió esperar antes de volver a intentar."
        Kind.UNAVAILABLE -> "Hirmos no está disponible por el momento. Intenta nuevamente más tarde."
        Kind.NETWORK -> "No pudimos conectar con Hirmos. Revisa la conexión y vuelve a intentar."
        Kind.TLS -> "No pudimos verificar la conexión segura con este servidor."
        Kind.RESPONSE -> "El servidor no devolvió una respuesta compatible con Hirmos."
        Kind.STORAGE -> "No pudimos guardar el acceso de forma segura en este dispositivo."
    }
}
