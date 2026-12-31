package org.hirmos.android.network

import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.hirmos.android.offline.BatchAck
import org.hirmos.android.offline.Heard
import org.hirmos.android.offline.encodeReports
import org.hirmos.android.downloads.DownloadAsset
import org.hirmos.android.downloads.Original
import org.hirmos.android.downloads.ownerKey
import org.hirmos.android.downloads.referencePattern
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

internal const val HIRMOS_USER_AGENT = "Hirmos-Android"

interface OnlineGateway : AccountGateway {
    suspend fun login(server: ServerAddress, email: String, password: String, previous: AccessRecord?): AccessRecord
    suspend fun session(access: AccessRecord): SessionInfo
    suspend fun logout(access: AccessRecord)
    suspend fun lyrics(access: AccessRecord, track: String): Lyrics
    suspend fun adjustLyrics(access: AccessRecord, track: String, ms: Long)
    suspend fun lookup(access: AccessRecord, ids: List<String>): TrackLookup
    suspend fun artwork(access: AccessRecord, key: ArtworkKey, tag: String?): ArtworkReply
    suspend fun home(access: AccessRecord): LibraryHome
    suspend fun recent(access: AccessRecord, cursor: String?): SongPage
    suspend fun habits(access: AccessRecord, query: HabitQuery, cursor: String?): Habits
    suspend fun stats(access: AccessRecord): LibraryStats?
    suspend fun artist(access: AccessRecord, id: String): ArtistDetail
    suspend fun artists(access: AccessRecord, cursor: String?, withAlbums: Boolean): ArtistPage
    suspend fun songs(access: AccessRecord, cursor: String?): SongPage
    suspend fun favorites(access: AccessRecord, cursor: String?): SongPage
    suspend fun setFavorite(access: AccessRecord, id: String, favorite: Boolean)
    suspend fun favoriteReferences(access: AccessRecord): List<String>
    suspend fun playlists(access: AccessRecord): List<PlaylistSummary>
    suspend fun playlist(access: AccessRecord, id: String, revision: Int? = null, offset: Int = 0, query: String = ""): PlaylistPage
    suspend fun editPlaylist(access: AccessRecord, command: PlaylistCommand): PlaylistReceipt
    suspend fun genres(access: AccessRecord): List<Genre>
    suspend fun genre(access: AccessRecord, name: String): GenreDetail
    suspend fun albums(access: AccessRecord, cursor: String?, year: Int? = null): AlbumPage
    suspend fun album(access: AccessRecord, id: String): RemoteAlbum
    suspend fun track(access: AccessRecord, id: String): RemoteTrack
    suspend fun search(access: AccessRecord, term: String, cursor: String?): SearchPage
    suspend fun artistTracks(access: AccessRecord, id: String, cursor: String?): SearchPage
}

/** Credentials are immutable request inputs, not a process-wide cookie jar. */
class HirmosHttp(private val allowLabHttp: Boolean = false,
    private val hasNetwork: () -> Boolean = { true },
    private val failedRead: (AccessRecord) -> Unit = {}) : OnlineGateway {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // Let the caller budget a retry. OkHttp would immediately replay a 503 with a zero wait.
            if (response.code == 503 && response.header("Retry-After")?.toLongOrNull() == 0L)
                response.newBuilder().removeHeader("Retry-After").build()
            else response
        }
        .retryOnConnectionFailure(false).connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS).callTimeout(7, TimeUnit.SECONDS).build()

    override suspend fun login(server: ServerAddress, email: String, password: String, previous: AccessRecord?): AccessRecord {
        val renew = previous != null
        val body = JSONObject().put("email", email.trim()).put("password", password)
        if (renew) body.put("expectedUserId", previous.session.account.id)
        val response = request(server, if (renew) "renew" else "login", "POST", listOf("api", "auth", if (renew) "renew" else "login"),
            body = body, access = previous)
        return authenticated(server, previous, response)
    }

    private suspend fun authenticated(server: ServerAddress, previous: AccessRecord?, response: Result): AccessRecord =
        parse {
            val session = OnlineJson.session(JSONObject(response.text))
            require(session.expiresAt > System.currentTimeMillis())
            if (previous != null && previous.session.account.id != session.account.id)
                throw OnlineFailure(OnlineFailure.Kind.ACCOUNT_CHANGED)
            val expectedName = if (server.url.isHttps) "__Host-hirmos_session" else "hirmos_session"
            val cookie = response.cookies.singleOrNull { it.name == expectedName && it.hostOnly && it.domain == server.url.host &&
                it.path == "/" && it.httpOnly && (!server.url.isHttps || it.secure) && it.expiresAt > System.currentTimeMillis() }
                ?: throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            require(cookie.value.length in 32..256)
            AccessRecord(server.origin, session, cookie.toString())
        }
    override suspend fun session(access: AccessRecord): SessionInfo = parse {
        OnlineJson.session(JSONObject(request(address(access), "session", "GET", listOf("api", "auth", "session"), access).text))
    }
    internal suspend fun offline(access: AccessRecord, batch: List<Heard>): BatchAck = parse {
        val body = encodeReports(batch)
        require(body.toString().toByteArray().size <= 128 * 1024)
        BatchAck.parse(JSONObject(request(address(access), "offline", "POST",
            listOf("api", "activity", "offline"), access, body).text), batch)
    }
    override suspend fun logout(access: AccessRecord) {
        request(address(access), "logout", "POST", listOf("api", "auth", "logout"), access,
            JSONObject().put("expectedUserId", access.session.account.id))
    }

    override suspend fun sessions(access: AccessRecord, offset: Int) = parse {
        require(offset in 0..10000)
        val reply = request(address(access), "sessions", "GET", listOf("api", "account", "sessions"), access,
            query = mapOf("offset" to offset.toString()))
        AccountJson.sessions(JSONObject(reply.text), offset)
    }

    override suspend fun closeSessions(access: AccessRecord, target: CloseSessions) = parse {
        val base = listOf("api", "account", "sessions")
        if (target is CloseSessions.One) {
            request(address(access), "close_session", "DELETE", base + AccountJson.id(target.session.id), access)
            1
        } else {
            val body = JSONObject().put("scope", if (target == CloseSessions.All) "all" else "others")
            val reply = request(address(access), "close_sessions", "POST", base + "revoke", access, body)
            AccountJson.count(JSONObject(reply.text), "revoked")
        }
    }

    override suspend fun password(access: AccessRecord, current: String, replacement: String): AccessRecord {
        require(current.length in 1..1024 && replacement.length in 12..1024)
        val server = address(access)
        val payload = JSONObject().put("currentPassword", current).put("newPassword", replacement)
        val response = request(server, "change_password", "POST", listOf("api", "account", "password"), access, payload)
        val rotated = authenticated(server, access, response)
        if (Cookie.parse(server.url, requireNotNull(rotated.cookie))?.value ==
            access.cookie?.let { Cookie.parse(server.url, it) }?.value) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
        return rotated
    }

    override suspend fun listenBrainz(access: AccessRecord) = parse {
        val reply = request(address(access), "listening_status", "GET", listOf("api", "account", "listenbrainz"), access)
        AccountJson.listening(JSONObject(reply.text))
    }

    override suspend fun editListening(access: AccessRecord, command: ListeningChange): ListeningResult = parse {
        val base = listOf("api", "account", "listenbrainz")
        fun token(value: String): JSONObject {
            require(validUserToken(value))
            return JSONObject().put("token", value.trim())
        }
        val response = when (command) {
            is ListeningChange.Connect -> {
                require(command.consent)
                request(address(access), "listening_connect", "POST", base, access,
                    token(command.token).put("consent", true))
            }
            is ListeningChange.Renew -> request(address(access), "listening_renew", "POST", base + "credential",
                access, token(command.token).put("requestId", AccountJson.id(command.requestId)))
            is ListeningChange.Retry -> request(address(access), "listening_retry", "POST", base + "retry", access,
                JSONObject().put("requestId", AccountJson.id(command.requestId)))
            ListeningChange.Disconnect -> {
                request(address(access), "listening_disconnect", "DELETE", base, access)
                return@parse ListeningResult(ListeningAccount(null, null, false, 0, 0, 0, null, 0, null))
            }
        }
        val json = JSONObject(response.text)
        val result = if (command is ListeningChange.Retry) ListeningResult(
            AccountJson.listening(json.getJSONObject("status")), AccountJson.count(json, "recovered"))
            else ListeningResult(AccountJson.listening(json))
        require(result.account.connected)
        result
    }

    // 409 here can mean a different ListenBrainz user, not a revoked Hirmos credential.
    private fun accountFailure(response: Response): OnlineFailure.Kind? {
        if (response.code !in setOf(400, 403, 404, 409)) return null
        val code = runCatching { JSONObject(response.peekBody(8192).string()).optString("code") }.getOrDefault("")
        return when (code) {
            "REAUTH_REQUIRED" -> OnlineFailure.Kind.REAUTH
            "SESSION_NOT_FOUND" -> OnlineFailure.Kind.SESSION_GONE
            "INVALID_TOKEN" -> OnlineFailure.Kind.INVALID_TOKEN
            "ALREADY_CONNECTED", "CONNECTION_INACTIVE" -> OnlineFailure.Kind.LISTENING_CHANGED
            "ACCOUNT_MISMATCH" -> OnlineFailure.Kind.TOKEN_OWNER
            "INVALID_REQUEST" -> OnlineFailure.Kind.INVALID_INPUT
            else -> if (response.code == 403) OnlineFailure.Kind.FORBIDDEN else OnlineFailure.Kind.RESPONSE
        }
    }
    override suspend fun adjustLyrics(access: AccessRecord, track: String, ms: Long) = parse {
        require(referencePattern.matches(track) && ms in -30_000L..30_000L)
        val answer = JSONObject(request(address(access), "lyrics_adjustment", "PUT",
            listOf("api", "music", "tracks", track, "lyrics-adjustment"), access, JSONObject().put("adjustmentMs", ms)).text)
        val saved = answer.get("adjustmentMs")
        require((saved is Long || saved is Int) && (saved as Number).toLong() == ms)
    }
    override suspend fun lyrics(access: AccessRecord, track: String) = parse {
        require(track.length in 1..2048)
        Lyrics.parse(JSONObject(request(address(access), "lyrics", "GET",
            listOf("api", "music", "tracks", track, "lyrics"), access).text))
    }
    override suspend fun lookup(access: AccessRecord, ids: List<String>) = parse {
        require(ids.size in 1..50 && ids.all { it.length in 1..2048 })
        val body = JSONObject().put("references", org.json.JSONArray(ids))
        TrackLookup.parse(JSONObject(request(address(access), "queue_metadata", "POST",
            listOf("api", "music", "tracks", "resolve"), access, body).text), ids)
    }
    override suspend fun artwork(access: AccessRecord, key: ArtworkKey, tag: String?): ArtworkReply = parse {
        requireNotNull(request(address(access), "artwork", "GET", key.ref.path, access,
            query = if (key.ref.portrait) emptyMap() else mapOf("size" to key.size.toString()),
            imageSize = key.size, tag = tag).image)
    }
    private suspend fun library(access: AccessRecord, resource: String, id: String? = null,
        query: Map<String, String> = emptyMap()): JSONObject {
        val path = listOfNotNull("api", "library", resource, id)
        return JSONObject(request(address(access), resource, "GET", path, access, query = query).text)
    }
    private fun page(cursor: String?) = buildMap {
        put("limit", "40")
        if (cursor != null) put("cursor", cursor)
    }
    override suspend fun home(access: AccessRecord) = parse { OnlineJson.home(library(access, "home")) }
    override suspend fun recent(access: AccessRecord, cursor: String?) = parse {
        OnlineJson.songs(library(access, "activity", "recent", page(cursor) + ("limit" to "30")))
    }
    override suspend fun habits(access: AccessRecord, query: HabitQuery, cursor: String?) = parse {
        val params = page(cursor) + mapOf("kind" to query.kind.wire, "period" to query.period.wire, "limit" to "30")
        OnlineJson.habits(library(access, "habits", query = params), query)
    }
    override suspend fun stats(access: AccessRecord) = parse { OnlineJson.stats(library(access, "stats")) }
    override suspend fun artist(access: AccessRecord, id: String) = parse {
        // An old reference can legitimately resolve to the preferred variant of an artist group.
        OnlineJson.artistDetail(library(access, "artists", id))
    }
    override suspend fun artists(access: AccessRecord, cursor: String?, withAlbums: Boolean) = parse {
        val query = if (withAlbums) page(cursor) + ("withAlbums" to "true") else page(cursor)
        OnlineJson.artists(library(access, "artists", query = query))
    }
    override suspend fun songs(access: AccessRecord, cursor: String?) = parse {
        OnlineJson.songs(library(access, "tracks", query = page(cursor)))
    }
    override suspend fun favorites(access: AccessRecord, cursor: String?) = parse {
        val data = library(access, "favorites", query = page(cursor) + ("limit" to "50"))
        val songs = OnlineJson.songs(data)
        require(data.has("nextCursor") && songs.tracks.size <= 50)
        require(songs.tracks.distinctBy { it.id }.size == songs.tracks.size)
        songs.nextCursor?.let { require(it.toLong() > (cursor?.toLong() ?: 0L)) }
        // Inclusion in this account's collection is authoritative even if decoration was unavailable.
        songs.copy(tracks = songs.tracks.map { it.copy(favorite = true) })
    }
    override suspend fun setFavorite(access: AccessRecord, id: String, favorite: Boolean) = parse {
        require(referencePattern.matches(id))
        val response = JSONObject(request(address(access), "favorite", "PUT",
            listOf("api", "library", "tracks", id, "favorite"), access, JSONObject().put("favorite", favorite)).text)
        require(response.get("reference") == id && response.get("favorite") == favorite)
    }
    override suspend fun favoriteReferences(access: AccessRecord) = parse {
        val response = JSONObject(request(address(access), "favorite_selection", "GET",
            listOf("api", "library", "favorites", "download-selection"), access).text)
        val array = response.getJSONArray("references")
        if (array.length() > 5000) throw OnlineFailure(OnlineFailure.Kind.FAVORITES_LIMIT)
        List(array.length()) { array.get(it) as String }.also { ids ->
            require(ids.all(referencePattern::matches) && ids.toSet().size == ids.size)
        }
    }
    override suspend fun genres(access: AccessRecord) = parse { OnlineJson.genres(library(access, "genres")) }
    override suspend fun genre(access: AccessRecord, name: String) = parse {
        OnlineJson.genre(library(access, "genres", name, mapOf("limit" to "100"))).also { require(it.name == name) }
    }
    override suspend fun albums(access: AccessRecord, cursor: String?, year: Int?): AlbumPage = parse {
        OnlineJson.albums(JSONObject(request(address(access), "albums", "GET", listOf("api", "library", "albums"), access,
            query = buildMap {
                put("limit", "40")
                put("sort", "alphabeticalByName")
                if (cursor != null) put("cursor", cursor)
                if (year != null) put("year", year.toString())
            }).text))
    }
    override suspend fun album(access: AccessRecord, id: String): RemoteAlbum = parse {
        OnlineJson.album(JSONObject(request(address(access), "album", "GET", listOf("api", "library", "albums", id), access).text))
            .also { require(it.id == id) }
    }
    override suspend fun search(access: AccessRecord, term: String, cursor: String?): SearchPage = parse {
        require(term.length in 1..200)
        OnlineJson.search(JSONObject(request(address(access), "search", "GET", listOf("api", "music", "search"), access,
            query = buildMap { put("q", term); if (cursor != null) put("cursor", cursor) }).text))
    }
    override suspend fun artistTracks(access: AccessRecord, id: String, cursor: String?): SearchPage = parse {
        OnlineJson.search(JSONObject(request(address(access), "artist_tracks", "GET",
            listOf("api", "library", "artists", id, "tracks"), access,
            query = buildMap { put("limit", "40"); if (cursor != null) put("cursor", cursor) }).text), artistTracks = true)
    }
    override suspend fun track(access: AccessRecord, id: String): RemoteTrack = parse {
        val json = JSONObject(request(address(access), "track", "GET", listOf("api", "music", "tracks", id), access).text)
        OnlineJson.track(json).also { require(it.id == id) }
    }
    override suspend fun playlists(access: AccessRecord) = parse {
        PlaylistJson.index(JSONObject(request(address(access), "playlists", "GET", listOf("api", "playlists"), access).text))
    }
    override suspend fun playlist(access: AccessRecord, id: String, revision: Int?, offset: Int, query: String) = parse {
        require(validPlaylistId(id) && query.length <= 200 && offset in 0 until PLAYLIST_LIMIT)
        require(if (revision == null) offset == 0 else revision >= 0)
        val result = request(address(access), "playlist", "GET", listOf("api", "playlists", id), access, query = buildMap {
            put("offset", offset.toString())
            if (revision != null) put("revision", revision.toString())
            if (query.isNotEmpty()) put("q", query)
        })
        PlaylistJson.page(JSONObject(result.text), id, revision, offset, query)
    }
    override suspend fun editPlaylist(access: AccessRecord, command: PlaylistCommand) = parse {
        val result = request(address(access), "playlist_command", "POST", listOf("api", "playlists", "commands"),
            access, JSONObject(command.body))
        PlaylistJson.receipt(JSONObject(result.text), command)
    }
    private fun address(access: AccessRecord) = ServerAddress.parse(access.server, allowLabHttp)

    private fun playlistFailure(response: Response): OnlineFailure.Kind? {
        if (response.code !in setOf(400, 404, 409, 503)) return null
        val code = runCatching { JSONObject(response.peekBody(8192).string()).optString("code") }.getOrDefault("")
        return when (code) {
            "PLAYLIST_CHANGED", "INVALID_DESTINATION" -> OnlineFailure.Kind.PLAYLIST_CHANGED
            "PLAYLIST_NOT_FOUND" -> OnlineFailure.Kind.PLAYLIST_GONE
            "PLAYLIST_LIMIT" -> OnlineFailure.Kind.PLAYLIST_LIMIT
            "TRACK_UNAVAILABLE" -> OnlineFailure.Kind.PLAYLIST_UNAVAILABLE
            "QUEUE_CHANGED" -> OnlineFailure.Kind.QUEUE_CHANGED
            "QUEUE_LIMIT" -> OnlineFailure.Kind.QUEUE_LIMIT
            "INVALID_REQUEST", "INVALID_TRACK", "COMMAND_ID_REUSED" -> OnlineFailure.Kind.PLAYLIST_INVALID
            "ACCOUNT_CHANGED" -> OnlineFailure.Kind.ACCOUNT_CHANGED
            else -> if (response.code == 409) OnlineFailure.Kind.RESPONSE else null
        }
    }
    private data class Result(val text: String = "", val cookies: List<Cookie> = emptyList(),
        val image: ArtworkReply? = null, val bytes: ByteArray? = null)

    internal suspend fun downloadAsset(access: AccessRecord, row: Original, part: DownloadAsset): ByteArray? = parse {
        require(access.ownerKey() == row.owner && row.ready && referencePattern.matches(row.ref))
        val cover = part == DownloadAsset.COVER
        val path = if (cover) {
            val art = ArtworkRef.parse(row.cover)?.takeUnless { it.portrait } ?: return@parse null
            art.path
        } else listOf("api", "music", "tracks", row.ref, "lyrics")
        val response = request(address(access), if (cover) "offline_cover" else "offline_lyrics", "GET", path, access,
            query = if (cover) mapOf("size" to "640") else emptyMap(), asset = part)
        response.bytes
    }

    private fun assetBytes(response: Response, accountId: String, asset: DownloadAsset): Result {
        if (response.header("x-hirmos-account-id") != accountId) throw OnlineFailure(OnlineFailure.Kind.ACCOUNT_CHANGED)
        if (response.code == 404) return Result()
        val mime = response.body.contentType()
        val expected = when (asset) {
            DownloadAsset.COVER -> mime?.type == "image" && mime.subtype in setOf("jpeg", "png", "webp", "avif", "gif")
            DownloadAsset.LYRICS -> mime?.type == "application" && mime.subtype == "json"
        }
        if (!expected || response.code != 200 || response.body.contentLength() > asset.limit ||
            response.body.source().request(asset.limit + 1L)) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
        return Result(bytes = response.body.source().readByteArray())
    }

    private fun image(response: Response, accountId: String, size: Int): Result {
        if (response.header("x-hirmos-account-id") != accountId)
            throw OnlineFailure(OnlineFailure.Kind.ACCOUNT_CHANGED)
        if (response.code == 304) return Result(image = ArtworkReply.Unchanged)
        if (response.code == 404) return Result(image = ArtworkReply.Absent)
        val mime = response.body.contentType()
        if (response.code != 200 || mime?.type != "image" ||
            mime.subtype !in setOf("jpeg", "png", "webp", "avif", "gif") ||
            response.body.contentLength() > ArtworkReply.MAX_BYTES) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
        val source = response.body.source()
        if (source.request(ArtworkReply.MAX_BYTES + 1)) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
        val tag = response.header("etag")?.takeIf { it.length in 1..512 && it.all { c -> c.code in 32..126 } }
        return Result(image = ArtworkReply.decode(source.readByteArray(), size, tag))
    }

    private suspend fun request(server: ServerAddress, operation: String, method: String, path: List<String>,
        access: AccessRecord? = null, body: JSONObject? = null, query: Map<String, String> = emptyMap(),
        imageSize: Int? = null, tag: String? = null, asset: DownloadAsset? = null): Result {
        val url = server.path(*path.toTypedArray()).newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val accept = if (imageSize != null || asset == DownloadAsset.COVER)
            "image/webp,image/jpeg,image/png,image/avif,image/gif" else "application/json"
        val builder = Request.Builder().url(url).header("Accept", accept).header("User-Agent", HIRMOS_USER_AGENT)
        val selection = operation == "favorite_selection"
        if (operation == "offline" || selection) builder.header("x-hirmos-account-id", requireNotNull(access).session.account.id)
        if (asset != null) builder.header("Cache-Control", "no-store")
        if (tag != null) builder.header("If-None-Match", tag)
        if (access != null) {
            require(access.server == server.origin)
            val cookie = access.cookie?.let { Cookie.parse(server.url, it) }
            if (cookie == null || !cookie.matches(url) || cookie.expiresAt <= System.currentTimeMillis()) {
                if (operation != "renew") throw OnlineFailure(OnlineFailure.Kind.SESSION)
            } else builder.header("Cookie", "${cookie.name}=${cookie.value}")
        }
        when (method) {
            "GET", "DELETE" -> builder.method(method, null)
            "POST", "PUT" -> builder.method(method, (body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()))
            else -> throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
        }
        val accountRequest = path.getOrNull(1) == "account"
        if (accountRequest) builder.header("Cache-Control", "no-store")
        val request = builder.build()
        // The server stores an owner-scoped receipt for this exact commandId and body.
        val playlistRequest = path.getOrNull(1) == "playlists"
        val retryable = method == "GET" || operation == "playlist_command"
        try {
            return withContext(Dispatchers.IO) { withTimeout(15_000) {
                for (attempt in 1..2) {
                    currentCoroutineContext().ensureActive()
                    val started = System.nanoTime()
                    var outcome = "cancelled"
                    try {
                        if ((retryable || method == "PUT" || accountRequest) && !hasNetwork()) {
                            outcome = "offline"
                            throw OnlineFailure(OnlineFailure.Kind.NETWORK)
                        }
                        client.newCall(request).await().use { response ->
                            outcome = response.code.toString()
                            if (asset != null && (response.isSuccessful || response.code == 404)) {
                                return@withTimeout assetBytes(response, requireNotNull(access).session.account.id, asset)
                            }
                            if (imageSize != null && (response.isSuccessful || response.code == 304 || response.code == 404)) {
                                return@withTimeout image(response, requireNotNull(access).session.account.id, imageSize)
                            }
                            if (response.isSuccessful) {
                                if (accountRequest && response.code != (if (method == "DELETE") 204 else 200))
                                    throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
                                if (selection && response.headers("x-hirmos-account-id") != listOf(access?.session?.account?.id))
                                    throw OnlineFailure(OnlineFailure.Kind.ACCOUNT_CHANGED)
                                if (response.code == 204) return@withTimeout Result("", emptyList())
                                if (response.body.contentType()?.subtype?.contains("json") != true)
                                    throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
                                val source = response.body.source()
                                val limit = if (selection) 10_260_000L else 2_000_000L
                                if (source.request(limit + 1)) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
                                return@withTimeout Result(source.readUtf8(), Cookie.parseAll(url, response.headers))
                            }
                            val retryMs = retryAfter(response.header("Retry-After"))
                            if (accountRequest) accountFailure(response)?.let { throw OnlineFailure(it, retryMs) }
                            if (playlistRequest) playlistFailure(response)?.let { throw OnlineFailure(it, retryMs) }
                            val error = OnlineFailure(when (response.code) {
                                401 -> if (operation == "login" || operation == "renew") OnlineFailure.Kind.CREDENTIALS else OnlineFailure.Kind.SESSION
                                403 -> OnlineFailure.Kind.FORBIDDEN
                                409 -> OnlineFailure.Kind.ACCOUNT_CHANGED
                                413 -> if (selection) OnlineFailure.Kind.FAVORITES_LIMIT else OnlineFailure.Kind.RESPONSE
                                429 -> OnlineFailure.Kind.RATE_LIMIT
                                in 500..599, 408, 425 -> OnlineFailure.Kind.UNAVAILABLE
                                else -> OnlineFailure.Kind.RESPONSE
                            }, retryMs)
                            if (!retryable || attempt == 2 || !recoverable(response.code) || retryMs > 2500) throw error
                            response.close()
                            delay(maxOf(retryMs, 300L + Random.nextLong(300)))
                        }
                    } catch (error: SSLException) {
                        outcome = "tls"; throw OnlineFailure(OnlineFailure.Kind.TLS)
                    } catch (error: IOException) {
                        currentCoroutineContext().ensureActive()
                        outcome = "network"
                        if (access != null && (retryable || method == "PUT")) failedRead(access)
                        if (!retryable || attempt == 2) throw OnlineFailure(OnlineFailure.Kind.NETWORK)
                        // After a long pause several idle sockets can have expired together.
                        // Don't spend our only retry on another one. Active calls are unaffected.
                        client.connectionPool.evictAll()
                        delay(300L + Random.nextLong(300))
                    } finally {
                        Log.i("HirmosHttp", "provider=hirmos operation=$operation attempt=$attempt outcome=$outcome elapsedMs=${(System.nanoTime()-started)/1_000_000}")
                    }
                }
                throw OnlineFailure(OnlineFailure.Kind.UNAVAILABLE)
            } }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw OnlineFailure(OnlineFailure.Kind.NETWORK)
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }
        })
    }
    private suspend fun <T> parse(block: suspend () -> T): T = try { withContext(Dispatchers.IO) { block() } }
        catch (e: CancellationException) { throw e }
        catch (e: OnlineFailure) { throw e }
        catch (_: Exception) { throw OnlineFailure(OnlineFailure.Kind.RESPONSE) }

    companion object {
        fun recoverable(code: Int) = code in setOf(408, 425, 429) || code in 500..599
        fun retryAfter(value: String?, now: Long = System.currentTimeMillis()): Long {
            if (value == null) return 0
            value.trim().toLongOrNull()?.let { return it.coerceIn(0, 604800) * 1000 }
            return runCatching { (ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now).coerceIn(0, 604800000) }.getOrDefault(0)
        }
    }
}
