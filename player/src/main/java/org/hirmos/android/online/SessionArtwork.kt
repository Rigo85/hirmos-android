package org.hirmos.android.online

import android.graphics.Bitmap
import androidx.core.graphics.scale
import kotlinx.coroutines.*
import org.hirmos.android.network.ArtworkKey
import org.hirmos.android.network.ArtworkPool
import org.hirmos.android.network.ArtworkRef
import java.io.ByteArrayOutputStream

/** Service-owned, main-thread selection. Only compressed pixels may leave the app via MediaSession. */
internal class SessionArtwork(private val scope: CoroutineScope, private val fallback: () -> ByteArray) {
    private class Selection(val pool: ArtworkPool, val ref: ArtworkRef?) {
        var job: Job? = null
        var bytes: ByteArray? = null
    }
    private var current: Selection? = null

    fun clear() {
        val previous = current
        current = null
        previous?.job?.cancel()
    }

    fun bytesFor(pool: ArtworkPool, ref: ArtworkRef?): ByteArray? =
        current?.takeIf { it.pool === pool && !pool.closed && it.ref == ref }?.bytes

    fun select(pool: ArtworkPool, ref: ArtworkRef?, ready: () -> Unit) {
        if (pool.closed) return clear()
        if (current?.let { it.pool === pool && it.ref == ref } == true) return
        clear()
        val target = Selection(pool, ref)
        current = target
        target.job = scope.launch {
            val encoded = withContext(Dispatchers.Default) {
                val cover = optional {
                    ref?.takeUnless { it.portrait }?.let { pool.load(ArtworkKey(it, SIZE)) }?.let { encode(it) }
                }
                cover ?: optional { fallback() }
            }
            // A late response cannot restore the previous album after a skip, logout or transfer.
            if (current === target && !pool.closed && encoded != null) {
                target.bytes = encoded
                ready()
            }
        }
    }

    private inline fun optional(block: () -> ByteArray?): ByteArray? = try { block() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }

    companion object {
        private const val SIZE = 320
        fun encode(bitmap: Bitmap): ByteArray? = with(bitmap) {
            val max = maxOf(width, height)
            val image = if (max <= SIZE) this else scale(
                (width * SIZE / max).coerceAtLeast(1), (height * SIZE / max).coerceAtLeast(1), true)
            val buffer = ByteArrayOutputStream()
            if (!image.compress(Bitmap.CompressFormat.JPEG, 86, buffer) || buffer.size() !in 1..128 * 1024) null
            else buffer.toByteArray()
        }
    }
}
