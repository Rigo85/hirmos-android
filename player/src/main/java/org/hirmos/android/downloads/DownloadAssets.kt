package org.hirmos.android.downloads

import android.graphics.Bitmap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.hirmos.android.network.*
import org.json.JSONObject

internal enum class DownloadAsset(val suffix: String, val limit: Long) {
    COVER(".cover", 2L * 1024 * 1024), LYRICS(".lyrics.json", 1024L * 1024)
}

internal fun interface AssetReader {
    suspend fun load(access: AccessRecord, file: Original, asset: DownloadAsset): ByteArray?
}

private fun decodeLyrics(data: ByteArray): Pair<JSONObject, Lyrics> {
    require(data.size.toLong() in 1..DownloadAsset.LYRICS.limit)
    val json = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
    if (json.optString("availability") == "temporarily_unavailable") throw OnlineFailure(OnlineFailure.Kind.UNAVAILABLE)
    return json to Lyrics.parse(json, bestTiming = true)
}

internal class SavedAssets(private val shelf: OriginalShelf) {
    private val writers = Mutex()
    private val images = Semaphore(2)

    suspend fun cover(row: Original, size: Int): Bitmap? = withContext(Dispatchers.IO) {
        images.withPermit {
            val bytes = shelf.asset(row, DownloadAsset.COVER) ?: return@withPermit null
            ArtworkReply.decode(bytes, size, null).bitmap
        }
    }
    suspend fun lyrics(row: Original): Lyrics? = withContext(Dispatchers.IO) {
        val bytes = shelf.asset(row, DownloadAsset.LYRICS) ?: return@withContext null
        decodeLyrics(bytes).second.also { require(it.quality > 0) }
    }

    suspend fun adjust(row: Original, offsetMs: Long): Lyrics = withContext(Dispatchers.IO) {
        require(offsetMs in -30_000..30_000)
        val context = currentCoroutineContext()
        writers.withLock {
            val data = checkNotNull(shelf.asset(row, DownloadAsset.LYRICS))
            val (document, current) = decodeLyrics(data)
            require(current.synced)
            document.put("adjustmentMs", offsetMs)
            check(shelf.saveAsset(row, DownloadAsset.LYRICS, document.toString().toByteArray()) { context.isActive })
            Lyrics.parse(document, bestTiming = true)
        }
    }

    private suspend fun hasCover(row: Original): Boolean = try {
        cover(row, 128)?.let { it.recycle(); true } ?: false
    } catch (_: OnlineFailure) { false }
    catch (_: MalformedAsset) { false }

    private suspend fun stored(row: Original): Lyrics? = try { lyrics(row) }
        catch (_: org.json.JSONException) { null }
        catch (_: java.nio.charset.CharacterCodingException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: OnlineFailure) { null }
        catch (_: MalformedAsset) { null }

    suspend fun prepare(access: AccessRecord, row: Original, read: AssetReader, valid: () -> Boolean) {
        require(access.ownerKey() == row.owner && row.ready)
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            val allowed = { context.isActive && valid() }
            if (allowed() && ArtworkRef.parse(row.cover)?.portrait == false && !hasCover(row)) {
                val cover = read.load(access, row, DownloadAsset.COVER)
                if (cover != null && allowed()) {
                    require(cover.size.toLong() in 1L..DownloadAsset.COVER.limit)
                    ArtworkReply.decode(cover, 128, null).bitmap.recycle()
                    writers.withLock {
                        if (allowed() && !hasCover(row)) shelf.saveAsset(row, DownloadAsset.COVER, cover, allowed)
                    }
                }
            }
            if (stored(row)?.quality == 3 || !allowed()) return@withContext
            val data = read.load(access, row, DownloadAsset.LYRICS) ?: return@withContext
            if (!allowed()) return@withContext
            val (document, incoming) = decodeLyrics(data)
            if (incoming.quality == 0 || document.getString("availability") != "available") return@withContext
            writers.withLock {
                // Recheck quality and the current adjustment after network I/O.
                val current = stored(row)
                if (incoming.quality > (current?.quality ?: 0)) {
                    val bytes = if (current == null) data
                        else document.put("adjustmentMs", current.adjustmentMs).toString().toByteArray()
                    shelf.saveAsset(row, DownloadAsset.LYRICS, bytes, allowed)
                }
            }
        }
    }
}
