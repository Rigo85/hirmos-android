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

interface OnlineGateway {
    suspend fun login(server: ServerAddress, email: String, password: String, previous: AccessRecord?): AccessRecord
    suspend fun session(access: AccessRecord): SessionInfo
    suspend fun logout(access: AccessRecord)
    suspend fun lyrics(access: AccessRecord, track: String): Lyrics
    suspend fun lookup(access: AccessRecord, ids: List<String>): TrackLookup
    suspend fun artwork(access: AccessRecord, key: ArtworkKey, tag: String?): ArtworkReply
    suspend fun home(access: AccessRecord): LibraryHome
    suspend fun recent(access: AccessRecord, cursor: String?): SongPage
    suspend fun habits(access: AccessRecord, query: HabitQuery, cursor: String?): Habits
    suspend fun stats(access: AccessRecord): LibraryStats?
    suspend fun artist(access: AccessRecord, id: String): ArtistDetail
    suspend fun artists(access: AccessRecord, cursor: String?, withAlbums: Boolean): ArtistPage
    suspend fun songs(access: AccessRecord, cursor: String?): SongPage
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
        return parse {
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
    private fun address(access: AccessRecord) = ServerAddress.parse(access.server, allowLabHttp)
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
        if (operation == "offline") builder.header("x-hirmos-account-id", requireNotNull(access).session.account.id)
        if (asset != null) builder.header("Cache-Control", "no-store")
        if (tag != null) builder.header("If-None-Match", tag)
        if (access != null) {
            require(access.server == server.origin)
            val cookie = access.cookie?.let { Cookie.parse(server.url, it) }
            if (cookie == null || !cookie.matches(url) || cookie.expiresAt <= System.currentTimeMillis()) {
                if (operation != "renew") throw OnlineFailure(OnlineFailure.Kind.SESSION)
            } else builder.header("Cookie", "${cookie.name}=${cookie.value}")
        }
        if (method == "POST") builder.post((body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()))
        val request = builder.build()
        try {
            return withContext(Dispatchers.IO) { withTimeout(15_000) {
                for (attempt in 1..2) {
                    currentCoroutineContext().ensureActive()
                    val started = System.nanoTime()
                    var outcome = "cancelled"
                    try {
                        if (method == "GET" && !hasNetwork()) {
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
                                if (response.code == 204) return@withTimeout Result("", emptyList())
                                if (response.body.contentType()?.subtype?.contains("json") != true)
                                    throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
                                val source = response.body.source()
                                if (source.request(2_000_001)) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
                                return@withTimeout Result(source.readUtf8(), Cookie.parseAll(url, response.headers))
                            }
                            val retryMs = retryAfter(response.header("Retry-After"))
                            val error = OnlineFailure(when (response.code) {
                                401 -> if (operation == "login" || operation == "renew") OnlineFailure.Kind.CREDENTIALS else OnlineFailure.Kind.SESSION
                                403 -> OnlineFailure.Kind.FORBIDDEN
                                409 -> OnlineFailure.Kind.ACCOUNT_CHANGED
                                429 -> OnlineFailure.Kind.RATE_LIMIT
                                in 500..599, 408, 425 -> OnlineFailure.Kind.UNAVAILABLE
                                else -> OnlineFailure.Kind.RESPONSE
                            }, retryMs)
                            if (method != "GET" || attempt == 2 || !recoverable(response.code) || retryMs > 2500) throw error
                            response.close()
                            delay(maxOf(retryMs, 300L + Random.nextLong(300)))
                        }
                    } catch (error: SSLException) {
                        outcome = "tls"; throw OnlineFailure(OnlineFailure.Kind.TLS)
                    } catch (error: IOException) {
                        currentCoroutineContext().ensureActive()
                        outcome = "network"
                        if (access != null && method == "GET") failedRead(access)
                        if (method != "GET" || attempt == 2) throw OnlineFailure(OnlineFailure.Kind.NETWORK)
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
