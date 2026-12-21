package org.hirmos.android.network

import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

interface OnlineGateway {
    suspend fun login(server: ServerAddress, email: String, password: String, previous: AccessRecord?): AccessRecord
    suspend fun session(access: AccessRecord): SessionInfo
    suspend fun logout(access: AccessRecord)
    suspend fun albums(access: AccessRecord, cursor: String?): AlbumPage
    suspend fun album(access: AccessRecord, id: String): RemoteAlbum
    suspend fun track(access: AccessRecord, id: String): RemoteTrack
    suspend fun search(access: AccessRecord, term: String, cursor: String?): SearchPage
    suspend fun artistTracks(access: AccessRecord, id: String, cursor: String?): SearchPage
}

/** Credentials are immutable request inputs, not a process-wide cookie jar. */
class HirmosHttp(private val allowLabHttp: Boolean = false) : OnlineGateway {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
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
    override suspend fun logout(access: AccessRecord) {
        request(address(access), "logout", "POST", listOf("api", "auth", "logout"), access,
            JSONObject().put("expectedUserId", access.session.account.id))
    }
    override suspend fun albums(access: AccessRecord, cursor: String?): AlbumPage = parse {
        OnlineJson.albums(JSONObject(request(address(access), "albums", "GET", listOf("api", "library", "albums"), access,
            query = buildMap { put("limit", "40"); put("sort", "alphabeticalByName"); if (cursor != null) put("cursor", cursor) }).text))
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
    private data class Result(val text: String, val cookies: List<Cookie>)

    private suspend fun request(server: ServerAddress, operation: String, method: String, path: List<String>,
        access: AccessRecord? = null, body: JSONObject? = null, query: Map<String, String> = emptyMap()): Result {
        val url = server.path(*path.toTypedArray()).newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val builder = Request.Builder().url(url).header("Accept", "application/json").header("User-Agent", "Hirmos-Android-Lab")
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
                    val started = System.nanoTime()
                    var outcome = "cancelled"
                    try {
                        client.newCall(request).await().use { response ->
                            outcome = response.code.toString()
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
                        if (method != "GET" || attempt == 2) throw OnlineFailure(OnlineFailure.Kind.NETWORK)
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
