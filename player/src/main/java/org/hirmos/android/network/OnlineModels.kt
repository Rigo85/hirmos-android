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
data class RemoteTrack(val id: String, val title: String, val artist: String, val durationMs: Long,
    val album: String = "", val albumId: String? = null, val cover: ArtworkRef? = null,
    val versionLabel: String? = null, val artistId: String? = null, val favorite: Boolean = false)
data class RemoteAlbum(val id: String, val name: String, val artist: String, val songCount: Int,
    val year: Int?, val tracks: List<RemoteTrack> = emptyList(), val cover: ArtworkRef? = null,
    val genres: List<String> = emptyList(), val artistId: String? = null) {
    fun startIndex(trackId: String?, fallback: Int = 0): Int? =
        if (trackId == null) fallback.takeIf { it in tracks.indices }
        else tracks.indices.singleOrNull { tracks[it].id == trackId }
}
data class AlbumPage(val albums: List<RemoteAlbum>, val nextCursor: String?)
data class ArtistCard(val id: String, val name: String, val albumCount: Int, val cover: ArtworkRef? = null)
data class ArtistPage(val artists: List<ArtistCard>, val nextCursor: String?, val total: Int?)
data class SongPage(val tracks: List<RemoteTrack>, val nextCursor: String?)
data class Genre(val name: String, val albumCount: Int, val songCount: Int)
data class GenreDetail(val name: String, val albums: List<RemoteAlbum>, val tracks: List<RemoteTrack>)
data class LibraryHome(val recent: List<RemoteTrack>, val artists: List<Habit<ArtistCard>>,
    val added: List<RemoteAlbum>, val rediscover: List<RemoteAlbum>)
data class ListeningTotals(val plays: Int, val starts: Int, val listenedMs: Long, val trackCount: Int,
    val estimated: Boolean, val imported: Int)
data class Habit<T>(val item: T, val totals: ListeningTotals)
enum class HabitKind(val wire: String) { ARTISTS("artists"), ALBUMS("albums"), TRACKS("tracks") }
enum class HabitPeriod(val wire: String) { WEEK("7d"), MONTH("30d"), YEAR("12m"), ALL("all") }
data class HabitQuery(val kind: HabitKind = HabitKind.ARTISTS, val period: HabitPeriod = HabitPeriod.MONTH)
data class Habits(val query: HabitQuery, val since: Instant?, val artists: List<Habit<ArtistCard>>,
    val albums: List<Habit<RemoteAlbum>>, val tracks: List<Habit<RemoteTrack>>, val nextCursor: String?) {
    fun append(next: Habits): Habits {
        require(next.query == query)
        return copy(artists = (artists + next.artists).distinctBy { it.item.id },
            albums = (albums + next.albums).distinctBy { it.item.id },
            tracks = (tracks + next.tracks).distinctBy { it.item.id }, nextCursor = next.nextCursor)
    }
}
data class LibraryStats(val albums: Int, val artists: Int, val tracks: Int, val genres: Int)
data class Credit(val name: String, val url: String?)
data class BiographyTranslation(val language: String, val provider: String, val name: String, val link: String)
data class ArtistDetail(val artist: ArtistCard, val songCount: Int?, val genres: List<String>,
    val popular: List<RemoteTrack>, val albums: List<RemoteAlbum>, val related: List<ArtistCard>,
    val biography: String?, val externalUrl: String?, val credits: List<Credit>,
    val translation: BiographyTranslation? = null, val genreLinks: Map<String, String> = emptyMap())
data class SearchPage(val artists: List<ArtistCard>, val albums: List<RemoteAlbum>,
    val tracks: List<RemoteTrack>, val nextCursor: String?) {
    val empty get() = artists.isEmpty() && albums.isEmpty() && tracks.isEmpty()
    fun append(page: SearchPage) = SearchPage((artists + page.artists).distinctBy { it.id },
        (albums + page.albums).distinctBy { it.id }, (tracks + page.tracks).distinctBy { it.id }, page.nextCursor)
}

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

    private fun JSONObject.ref(name: String = "id") =
        (get(name) as String).also { require(it.length in 1..2048) }
    private fun <T> JSONObject.rows(key: String, max: Int = 100, parse: (JSONObject) -> T): List<T> {
        val rows = getJSONArray(key)
        require(rows.length() <= max)
        return List(rows.length()) { parse(rows.getJSONObject(it)) }
    }
    fun track(json: JSONObject) = RemoteTrack(json.ref(), json.getString("title"), json.getString("artist"),
        json.getLong("durationMs").also { require(it in 0..86_400_000) }, json.optString("album"),
        json.optionalRef("albumId"), json.artwork(), json.textOrNull("versionLabel"), json.optionalRef("artistId"),
        if (json.has("favorite")) json.get("favorite") as Boolean else false)
    fun search(json: JSONObject, artistTracks: Boolean = false): SearchPage {
        val artists = if (artistTracks) emptyList() else json.rows("artists", parse = ::artist)
        val albums = if (artistTracks) emptyList() else json.rows("albums", parse = ::album)
        return SearchPage(artists.distinctBy { it.id }, albums.distinctBy { it.id },
            json.rows("tracks", parse = ::track).distinctBy { it.id },
            if (json.isNull("nextCursor")) null else json.ref("nextCursor"))
    }
    fun album(json: JSONObject): RemoteAlbum {
        val tracks = json.optJSONArray("tracks")
        require((tracks?.length() ?: 0) <= 5000)
        return RemoteAlbum(json.ref(), json.getString("name"), json.getString("artist"),
            json.getInt("songCount").also { require(it >= 0) },
            if (json.isNull("year")) null else json.getInt("year"),
            List(tracks?.length() ?: 0) { index -> track(tracks!!.getJSONObject(index)) },
            json.artwork(), json.optJSONArray("genres")?.let { tags ->
                List(tags.length().coerceAtMost(30)) { tags.getString(it) }
            }.orEmpty(), json.optionalRef("artistId"))
    }
    private fun JSONObject.count(key: String) = getInt(key).also { require(it >= 0) }
    private fun JSONObject.optionalRef(key: String) = if (isNull(key)) null else ref(key)
    private fun JSONObject.textOrNull(key: String) = (opt(key) as? String)?.takeIf(String::isNotBlank)
    private fun JSONObject.artwork() = ArtworkRef.parse(textOrNull("coverUrl"))
    private fun artist(json: JSONObject) = ArtistCard(json.ref(), json.getString("name"), json.count("albumCount"), json.artwork())

    fun albums(json: JSONObject) = AlbumPage(json.rows("albums", parse = ::album), json.optionalRef("nextCursor"))
    fun artists(json: JSONObject) = ArtistPage(json.rows("artists", parse = ::artist),
        json.optionalRef("nextCursor"), if (json.isNull("total")) null else json.count("total"))
    fun songs(json: JSONObject) = SongPage(json.rows("tracks", parse = ::track), json.optionalRef("nextCursor"))
    fun genres(json: JSONObject) = json.rows("genres", 5000) {
        Genre(it.getString("name"), it.count("albumCount"), it.count("songCount"))
    }
    fun genre(json: JSONObject) = GenreDetail(json.getString("genre"), json.rows("albums", parse = ::album),
        json.rows("tracks", 500, ::track))
    private fun totals(row: JSONObject) = ListeningTotals(row.count("qualifiedPlays"), row.count("playStarts"),
        row.getLong("listenedMs").also { require(it >= 0) }, row.count("trackCount"),
        row.getBoolean("estimated"), row.count("importedPlays"))
    private fun habitArtist(row: JSONObject) = Habit(artist(row), totals(row))
    fun home(json: JSONObject) = LibraryHome(json.rows("recentlyPlayed", parse = ::track),
        json.rows("topArtists", parse = ::habitArtist), json.rows("recentlyAdded", parse = ::album),
        json.rows("rediscover", parse = ::album))
    fun habits(json: JSONObject, query: HabitQuery): Habits {
        require(json.getString("kind") == query.kind.wire && json.getString("period") == query.period.wire)
        return Habits(query, json.textOrNull("dataSince")?.let { Instant.parse(it) },
            json.rows("artists", parse = ::habitArtist),
            json.rows("albums") { Habit(album(it), totals(it)) },
            json.rows("tracks") { Habit(track(it), totals(it)) }, json.optionalRef("nextCursor"))
    }
    fun stats(json: JSONObject) = if (json.getBoolean("ready")) LibraryStats(json.count("albums"),
        json.count("artists"), json.count("tracks"), json.count("genres")) else null

    fun artistDetail(json: JSONObject): ArtistDetail {
        val translation = json.optJSONObject("biographyTranslation")?.let {
            BiographyTranslation(it.getString("sourceLanguage"), it.getString("provider"),
                it.getString("providerName"), it.getString("providerUrl"))
        }
        val links = mutableMapOf<String, String>()
        val genres = if (json.isNull("genres")) emptyList() else json.rows("genres") { tag ->
            val name = tag.getString("name")
            if (tag.optBoolean("browsable")) tag.textOrNull("reference")?.let { links[name] = it }
            name
        }
        val credits = buildList {
            if (!json.isNull("metadataAttribution")) json.rows("metadataAttribution") { item ->
                val field = when (item.optString("field")) {
                    "biography" -> "Biografía"
                    "image" -> "Foto"
                    "genres" -> "Géneros"
                    "related" -> "Relacionados"
                    "popular" -> "Populares"
                    else -> "Metadatos"
                }
                item.rows("sources") {
                    val license = it.textOrNull("license")?.let { name -> " · $name" }.orEmpty()
                    add(Credit("$field · " + it.getString("name") + license, it.textOrNull("url")))
                }
            }
        }
        return ArtistDetail(artist(json), if (json.isNull("songCount")) null else json.count("songCount"),
            genres,
            json.rows("topTracks", 500, ::track), json.rows("albums", 5000, ::album),
            json.rows("similarArtists", parse = ::artist), json.textOrNull("biography"),
            json.textOrNull("externalUrl"), credits.distinct(), translation, links)
    }
}

class OnlineFailure(val kind: Kind, val retryAfterMs: Long = 0, val requestId: String? = null) : Exception(kind.name) {
    enum class Kind { CREDENTIALS, SESSION, FORBIDDEN, ACCOUNT_CHANGED, RATE_LIMIT, UNAVAILABLE, NETWORK, TLS, RESPONSE, STORAGE, FAVORITES_LIMIT,
        PLAYLIST_CHANGED, PLAYLIST_GONE, PLAYLIST_LIMIT, PLAYLIST_UNAVAILABLE, QUEUE_CHANGED, QUEUE_LIMIT, PLAYLIST_INVALID,
        REAUTH, SESSION_GONE, INVALID_TOKEN, LISTENING_CHANGED, TOKEN_OWNER, INVALID_INPUT }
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
        Kind.FAVORITES_LIMIT -> "Puedes descargar hasta 5.000 favoritos juntos. La copia del dispositivo no cambió."
        Kind.PLAYLIST_CHANGED -> "La playlist cambió. Actualízala para revisar la última versión antes de editar."
        Kind.PLAYLIST_GONE -> "Esta playlist ya no está disponible."
        Kind.PLAYLIST_LIMIT -> "La playlist admite hasta 5.000 canciones. No se añadió ninguna."
        Kind.PLAYLIST_UNAVAILABLE -> "Hay canciones que no se pudieron confirmar. La selección se conserva sin cambios."
        Kind.QUEUE_CHANGED -> "La cola cambió. Revisa el nuevo orden antes de guardarla."
        Kind.QUEUE_LIMIT -> "Para guardarla, la selección de la cola debe tener entre 1 y 5.000 canciones."
        Kind.PLAYLIST_INVALID -> "Revisa el nombre, la descripción y las canciones elegidas."
        Kind.REAUTH -> "Comprueba tu contraseña actual. Si la sesión cambió, vuelve a entrar."
        Kind.SESSION_GONE -> "Esa sesión ya no está disponible. Actualiza la lista."
        Kind.INVALID_TOKEN -> "ListenBrainz rechazó el token. Copia el User Token de tus ajustes."
        Kind.LISTENING_CHANGED -> "Cambió la vinculación con ListenBrainz. Actualiza el estado antes de continuar."
        Kind.TOKEN_OWNER -> "El token pertenece a otra cuenta de ListenBrainz. La cola de envíos se conserva."
        Kind.INVALID_INPUT -> "Revisa los datos ingresados."
    }
}
