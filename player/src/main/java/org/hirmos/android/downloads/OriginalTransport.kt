package org.hirmos.android.downloads

import android.os.SystemClock
import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.*
import okhttp3.Cookie
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.hirmos.android.network.AccessRecord
import org.hirmos.android.network.HIRMOS_USER_AGENT
import org.hirmos.android.network.HirmosHttp
import org.hirmos.android.network.ServerAddress
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.random.Random

internal enum class Problem(val text: String) {
    ACCESS("Renueva el acceso para continuar."),
    FORBIDDEN("Esta cuenta no tiene permiso para descargar el original."),
    ACCOUNT("La cuenta de la descarga ha cambiado."),
    BUSY("El servidor está ocupado. Intenta de nuevo más tarde."),
    NETWORK("Se interrumpió la conexión."),
    UNAVAILABLE("El servidor no pudo entregar el original."),
    INVALID("El servidor no entregó un archivo completo."),
    STORAGE("Revisa el espacio disponible en el dispositivo."),
    MISSING("Falta el archivo local o no coincide con la descarga."),
    TLS("No se pudo verificar la conexión segura.")
}

internal class TransferFailure(val problem: Problem, val retryMs: Long = 0) : Exception(problem.name)
internal data class Received(val bytes: Long, val sha256: String, val type: String)
internal val referencePattern = Regex("[a-zA-Z0-9_-]{1,2048}")
internal fun ByteArray.hexDigest() = joinToString("") { "%02x".format(it.toInt() and 255) }

internal fun interface OriginalReader {
    suspend fun receive(access: AccessRecord, ref: String, part: File, progress: (Long, Long?) -> Unit): Received
}

/** The original-file API serves a complete 200 only. Never append or use a stream URL here. */
internal class OriginalTransport(private val allowLabHttp: Boolean = false) : OriginalReader {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        // Keep the retry budget in this class. A zero on a 503 can otherwise trigger an
        // immediate follow-up inside OkHttp, even before our backoff and second attempt.
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == 503 && response.header("Retry-After")?.toLongOrNull() == 0L)
                response.newBuilder().removeHeader("Retry-After").build()
            else response
        }
        .connectTimeout(7, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).callTimeout(30, TimeUnit.MINUTES).build()

    override suspend fun receive(access: AccessRecord, ref: String, part: File,
        progress: (Long, Long?) -> Unit): Received = withContext(Dispatchers.IO) {
        require(referencePattern.matches(ref))
        val origin = ServerAddress.parse(access.server, allowLabHttp)
        val url = origin.path("api", "music", "tracks", ref, "download")
        val cookie = access.cookie?.let { Cookie.parse(origin.url, it) }
        if (cookie == null || !cookie.matches(url)) throw TransferFailure(Problem.ACCESS)
        val request = Request.Builder().url(url).header("Cookie", cookie.name + "=" + cookie.value)
            .header("Accept-Encoding", "identity").header("Cache-Control", "no-store")
            .header("User-Agent", HIRMOS_USER_AGENT).build()
        val started = SystemClock.elapsedRealtime()
        for (attempt in 1..2) {
            ensureActive()
            if (minOf(cookie.expiresAt, access.session.expiresAt) <= System.currentTimeMillis())
                throw TransferFailure(Problem.ACCESS)
            val start = SystemClock.elapsedRealtime()
            val call = http.newCall(request)
            val budget = 1_800_000 - (start - started)
            if (budget <= 0) throw TransferFailure(Problem.NETWORK)
            call.timeout().deadline(budget, TimeUnit.MILLISECONDS)
            // A coroutine cancellation must also interrupt a stalled socket read. Wait for the
            // writer to finish before the caller can remove the part or start another writer.
            val cancelCall = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            var outcome = "cancelled"
            val failure = try {
                call.execute().use { response ->
                    outcome = response.code.toString()
                    if (response.code == 200) {
                        val received = stream(response, part, access.session.account.id, progress)
                        ensureActive()
                        outcome = "complete"
                        return@withContext received
                    }
                    val error = TransferFailure(when (response.code) {
                        401 -> Problem.ACCESS
                        403 -> Problem.FORBIDDEN
                        409 -> Problem.ACCOUNT
                        429 -> Problem.BUSY
                        else -> Problem.UNAVAILABLE
                    }, HirmosHttp.retryAfter(response.header("Retry-After")))
                    if (!HirmosHttp.recoverable(response.code)) throw error
                    error
                }
            } catch (_: SSLException) {
                outcome = "tls"
                throw TransferFailure(Problem.TLS)
            } catch (error: TransferFailure) {
                outcome = error.problem.name
                throw error
            } catch (_: IOException) {
                ensureActive()
                outcome = "network"
                TransferFailure(Problem.NETWORK)
            } finally {
                cancelCall.cancel()
                Log.d("HirmosTransfer", "original attempt=$attempt result=$outcome elapsedMs=" +
                    (SystemClock.elapsedRealtime() - start))
            }
            val wait = maxOf(failure.retryMs, Random.nextLong(400, 701))
            if (attempt == 2 || SystemClock.elapsedRealtime() - started + wait >= 30_000) throw failure
            delay(wait)
        }
        error("Original request exhausted")
    }

    private suspend fun stream(response: Response, part: File, owner: String,
        progress: (Long, Long?) -> Unit): Received {
        if (response.headers("x-hirmos-account-id") != listOf(owner)) throw TransferFailure(Problem.ACCOUNT)
        val mime = (response.header("Content-Type") ?: "application/octet-stream")
            .substringBefore(';').trim().lowercase()
        val length = response.header("Content-Length")
        val expected = length?.toLongOrNull()
        if (!mime.matches(Regex("audio/[a-z0-9.+-]+|application/(octet-stream|ogg)")) ||
            response.header("Content-Range") != null || response.headers("Content-Length").size > 1 ||
            !response.header("Content-Encoding").orEmpty().let { it.isEmpty() || it.equals("identity", true) } ||
            (length != null && (expected == null || expected <= 0))) throw TransferFailure(Problem.INVALID)
        val directory = requireNotNull(part.parentFile)
        // Only budget available space. Do not rely on Android reclaiming other applications' caches.
        val free = StatFs(directory.absolutePath).availableBytes
        if (expected != null && free < expected) throw TransferFailure(Problem.STORAGE)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        val source = response.body.byteStream()
        var size = 0L
        var next = 0L
        val step = maxOf(65536L, (expected ?: 0L) / 100L)
        var threshold = step
        try {
            part.outputStream().use { sink ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = try { source.read(buffer) } catch (_: IOException) {
                        currentCoroutineContext().ensureActive()
                        // A body has already been accepted. Resume only on explicit user action.
                        throw TransferFailure(Problem.NETWORK)
                    }
                    if (n < 0) break
                    size += n
                    if (expected != null && size > expected) throw TransferFailure(Problem.INVALID)
                    sink.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    val now = SystemClock.elapsedRealtime()
                    if (now >= next || size >= threshold || size == expected) {
                        progress(size, expected)
                        next = now + 250
                        threshold = (size / step + 1) * step
                    }
                }
                if (size == 0L || expected != null && size != expected) throw TransferFailure(Problem.INVALID)
                sink.fd.sync()
            }
        } catch (_: IOException) { throw TransferFailure(Problem.STORAGE) }
        return Received(size, digest.digest().hexDigest(), mime)
    }
}
