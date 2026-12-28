package org.hirmos.android.network

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume

internal enum class Health { LIVE, TEMPORARY, INVALID, TLS, UNSUPPORTED }
internal data class HealthResult(val health: Health, val retryAfterMs: Long = 0)

/** Fresh, unauthenticated connection. A stale socket, a captive portal or a redirected page cannot prove liveness. */
internal class ServerProbe(private val allowLabHttp: Boolean, private val timeoutMs: Long = 2_000) {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        // OkHttp can replay a 503 + Retry-After: 0 independently of retryOnConnectionFailure.
        .addNetworkInterceptor { chain ->
            val reply = chain.proceed(chain.request())
            if (reply.code == 503 && reply.header("Retry-After")?.toLongOrNull() == 0L)
                reply.newBuilder().removeHeader("Retry-After").build()
            else reply
        }
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    suspend fun check(origin: String): HealthResult {
        val server = try { ServerAddress.parse(origin, allowLabHttp) }
            catch (_: IllegalArgumentException) { return HealthResult(Health.INVALID) }
        val request = Request.Builder().url(server.path("health", "live"))
            .header("Accept", "application/json").header("Cache-Control", "no-cache, no-store")
            .header("User-Agent", HIRMOS_USER_AGENT).build()
        // Also bound dispatcher wait and DNS. Cancel the underlying call on timeout or a profile/route change.
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resume(HealthResult(if (e is SSLException) Health.TLS else Health.TEMPORARY))
                    }
                    override fun onResponse(call: Call, response: Response) {
                        val result = try { response.use { classify(it) } }
                            catch (_: SSLException) { HealthResult(Health.TLS) }
                            catch (_: IOException) { HealthResult(Health.TEMPORARY) }
                        continuation.resume(result)
                    }
                })
            }
        } ?: HealthResult(Health.TEMPORARY)
    }

    private fun classify(response: Response): HealthResult {
        val retry = HirmosHttp.retryAfter(response.header("Retry-After"))
        val outcome = when {
            // Some reverse proxies do not expose /health. Let actual API and session responses decide.
            response.code in setOf(401, 403, 404, 405, 429) -> Health.UNSUPPORTED
            HirmosHttp.recoverable(response.code) -> Health.TEMPORARY
            response.code != 200 -> Health.INVALID
            response.body.contentType()?.let { it.type == "application" && it.subtype == "json" } != true -> Health.INVALID
            response.body.contentLength() > 256 || response.body.source().request(257) -> Health.INVALID
            isLive(response.body.source().readUtf8()) -> Health.LIVE
            else -> Health.INVALID
        }
        return HealthResult(outcome, retry)
    }

    // Match the complete, bounded contract without compiling a pattern during app startup.
    // JSON whitespace is allowed between tokens, never within the key or the value.
    private fun isLive(body: String): Boolean {
        var remaining = body.trimStart(' ', '\t', '\r', '\n')
        for (token in listOf("{", "\"status\"", ":", "\"ok\"", "}")) {
            if (!remaining.startsWith(token)) return false
            remaining = remaining.drop(token.length).trimStart(' ', '\t', '\r', '\n')
        }
        return remaining.isEmpty()
    }
}
