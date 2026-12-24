package org.hirmos.android.online

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.EOFException
import java.io.IOException

/**
 * A progressive extractor can pause for minutes after reaching the preload target.
 * Buffer short HTTP ranges so the pause never holds an origin socket open.
 * When playback takes over mid-range, serve the prefix immediately and keep
 * streaming the rest of this response. The extractor sees one continuous file.
 */
@UnstableApi
internal class PreloadDataSource(
    private val http: HttpDataSource,
    private val speculative: (Uri) -> Boolean,
) : DataSource by http {
    private var spec: DataSpec? = null
    private var total = 0L
    private var tag: String? = null
    private var offset = 0L
    private var chunk = ByteArray(0)
    private var buffered = 0
    private var index = 0

    override fun open(dataSpec: DataSpec): Long {
        if (!speculative(dataSpec.uri)) return http.open(dataSpec)
        // A speculative seek or another protocol can always use normal playback later.
        if (dataSpec.position != 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) throw InvalidPreload()
        spec = dataSpec
        readChunk(dataSpec)
        return total
    }

    override fun getUri(): Uri? = spec?.uri ?: http.uri

    override fun read(buffer: ByteArray, start: Int, length: Int): Int {
        val original = spec ?: return http.read(buffer, start, length)
        if (length == 0) return 0
        if (offset == total) return C.RESULT_END_OF_INPUT
        if (index == chunk.size) {
            chunk = ByteArray(0)
            if (!speculative(original.uri)) {
                // The server confirmed this entry. Resume once, then leave all further
                // reads, seeks, and range retries to the ordinary streaming path.
                http.open(original.subrange(offset))
                checkRange(total - 1)
                spec = null
                return http.read(buffer, start, length)
            }
            readChunk(original)
        }
        val count = if (index < buffered) {
            val available = minOf(length, buffered - index)
            chunk.copyInto(buffer, start, index, index + available)
            available
        } else {
            // The confirmed player has caught up with a partial prefix. Drain
            // its existing range before requesting the rest at the exact offset.
            val n = http.read(buffer, start, minOf(length, chunk.size - index))
            if (n <= 0) throw EOFException()
            if (index + n == chunk.size) http.close()
            n
        }
        offset += count
        index += count
        return count
    }

    private fun readChunk(original: DataSpec) {
        if (offset >= MAX_PREFIX) throw InvalidPreload()
        val requested = if (offset == 0L) WINDOW else minOf(WINDOW, total - offset)
        var streaming = false
        try {
            http.open(original.subrange(offset, requested))
            val last = checkRange(offset + requested - 1)
            chunk = ByteArray((last + 1 - offset).toInt())
            index = 0
            buffered = 0
            while (buffered < chunk.size) {
                if (!speculative(original.uri)) {
                    streaming = true
                    return
                }
                val n = http.read(chunk, buffered, chunk.size - buffered)
                if (n <= 0) throw EOFException()
                buffered += n
            }
        } finally {
            if (!streaming) http.close()
        }
    }

    private fun checkRange(expectedLast: Long): Long {
        fun header(name: String) = http.responseHeaders.entries.firstOrNull { it.key.equals(name, true) }?.value?.singleOrNull()
        if (http.responseCode != 206) throw InvalidPreload()
        val parts = RANGE.matchEntire(header("Content-Range") ?: "")?.groupValues ?: throw InvalidPreload()
        val size = parts[3].toLongOrNull() ?: throw InvalidPreload()
        val last = minOf(size - 1, expectedLast)
        val validator = header("ETag")
        if (parts[1].toLongOrNull() != offset || parts[2].toLongOrNull() != last || size <= offset ||
            (offset > 0 && (total != size || tag != validator))) throw InvalidPreload()
        total = size
        tag = validator
        return last
    }

    override fun close() {
        spec = null
        chunk = ByteArray(0)
        offset = 0L
        total = 0L
        tag = null
        buffered = 0
        index = 0
        http.close()
    }

    internal class InvalidPreload : IOException("Cannot preload this range")

    private companion object {
        const val WINDOW = 2L * 1024 * 1024
        const val MAX_PREFIX = 3 * WINDOW
        val RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
    }
}
