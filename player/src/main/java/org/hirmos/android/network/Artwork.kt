package org.hirmos.android.network

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Only these two resources may be requested with the Hirmos session. Never follow metadata URLs. */
class ArtworkRef private constructor(val id: String, val portrait: Boolean) {
    val path get() = if (portrait) listOf("api", "library", "artists", id, "image")
        else listOf("api", "music", "covers", id)

    override fun equals(other: Any?) = other is ArtworkRef && id == other.id && portrait == other.portrait
    override fun hashCode() = 31 * id.hashCode() + portrait.hashCode()

    companion object {
        private val cover = Regex("/api/music/covers/([a-zA-Z0-9_-]{1,2048})")
        private val artist = Regex("/api/library/artists/([a-zA-Z0-9_-]{1,2048})/image")
        fun parse(value: String?): ArtworkRef? {
            if (value == null || value.length > 2100) return null
            cover.matchEntire(value)?.let { return ArtworkRef(it.groupValues[1], false) }
            artist.matchEntire(value)?.let { return ArtworkRef(it.groupValues[1], true) }
            return null
        }
    }
}

data class ArtworkKey(val ref: ArtworkRef, val size: Int) {
    init { require(size == 128 || size == 320 || size == 640) }
}
sealed interface ArtworkReply {
    data object Unchanged : ArtworkReply
    data object Absent : ArtworkReply
    class Image(val bitmap: Bitmap, val tag: String?) : ArtworkReply

    companion object {
        const val MAX_BYTES = 12L * 1024 * 1024
        fun decode(bytes: ByteArray, size: Int, tag: String?): Image {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            val w = options.outWidth
            val h = options.outHeight
            if (w <= 0 || h <= 0 || w.toLong() * h > 16_000_000 ||
                options.outMimeType !in setOf("image/jpeg", "image/png", "image/webp", "image/avif", "image/gif"))
                throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            options.inJustDecodeBounds = false
            options.inSampleSize = 1
            while (maxOf(w, h) / options.inSampleSize > size * 3 / 2) options.inSampleSize *= 2
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                ?: throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            return Image(bitmap, tag)
        }
    }
}

/** Owned by one access generation. Entries never cross account or server boundaries.
 *  Rows and the playback service share work. Only the last viewer cancels a download.
 *  The server may replace a picture under the same id, so revalidate on the next presentation. */
internal class ArtworkPool(private val scope: CoroutineScope,
    private val fetch: suspend (ArtworkKey, String?) -> ArtworkReply) {
    private val cache = object : LruCache<ArtworkKey, ArtworkReply.Image>(12 * 1024 * 1024) {
        override fun sizeOf(key: ArtworkKey, value: ArtworkReply.Image) = value.bitmap.allocationByteCount
    }
    private val permits = Semaphore(3)
    private class Pending(val deferred: Deferred<Bitmap?>, var viewers: Int = 0)
    private val loading = mutableMapOf<ArtworkKey, Pending>()
    var closed = false
        private set

    fun close() {
        closed = true
        loading.values.toList().forEach { it.deferred.cancel() }
        cache.evictAll()
    }

    fun cached(key: ArtworkKey): Bitmap? = cache.get(key)?.bitmap

    suspend fun load(key: ArtworkKey): Bitmap? = withContext(Dispatchers.Main.immediate) {
        if (closed) return@withContext null
        val request = loading.getOrPut(key) {
            Pending(scope.async(start = CoroutineStart.LAZY) {
                permits.withPermit {
                    val saved = cache.get(key)
                    try {
                        val reply = fetch(key, saved?.tag)
                        ensureActive()
                        when (reply) {
                            ArtworkReply.Absent -> { cache.remove(key); null }
                            ArtworkReply.Unchanged -> saved?.bitmap
                            is ArtworkReply.Image -> { cache.put(key, reply); reply.bitmap }
                        }
                    } catch (e: OnlineFailure) {
                        if (e.kind in setOf(OnlineFailure.Kind.NETWORK, OnlineFailure.Kind.UNAVAILABLE,
                                OnlineFailure.Kind.RATE_LIMIT, OnlineFailure.Kind.RESPONSE)) saved?.bitmap
                        else { cache.remove(key); null }
                    }
                }
            })
        }
        request.viewers++
        try { request.deferred.await() }
        finally {
            if (--request.viewers == 0) {
                loading.remove(key)
                request.deferred.cancel()
            }
        }
    }
}
