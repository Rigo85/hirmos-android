package org.hirmos.android.offline

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import org.hirmos.android.downloads.Original
import org.hirmos.android.downloads.OriginalShelf
import org.hirmos.android.downloads.referencePattern
import java.io.IOException
import java.util.UUID

/** Only Hirmos can create a local item. Neither a caller-supplied path nor a remote fallback is accepted. */
@UnstableApi
internal class OriginalResolver : ResolvingDataSource.Resolver {
    class Missing : IOException("Missing original")
    class Unavailable : IOException("Cannot access local storage")
    private class Grant(val owner: String, val shelf: OriginalShelf, val key: String = UUID.randomUUID().toString())
    @Volatile private var grant: Grant? = null

    fun activate(owner: String, shelf: OriginalShelf) { grant = Grant(owner, shelf) }
    fun deactivate() { grant = null }
    fun item(row: Original): MediaItem {
        val access = checkNotNull(grant)
        require(row.owner == access.owner && row.ready && referencePattern.matches(row.ref))
        val metadata = MediaMetadata.Builder().setTitle(row.title).setArtist(row.artist)
            .setAlbumTitle(row.album).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()
        return MediaItem.Builder().setMediaId(row.ref).setMediaMetadata(metadata)
            .setUri(Uri.Builder().scheme(SCHEME).authority(access.key).appendPath(row.ref).build()).build()
    }

    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val access = grant
        val uri = dataSpec.uri
        if (uri.scheme != SCHEME) {
            if (access != null) throw Unavailable()
            return dataSpec
        }
        val id = uri.pathSegments.singleOrNull() ?: throw Unavailable()
        if (access == null || access.key != uri.encodedAuthority || !referencePattern.matches(id)) throw Unavailable()
        val file = try { access.shelf.localFile(access.owner, id) }
            catch (_: Exception) { throw Unavailable() }
        if (access !== grant) throw Unavailable()
        return dataSpec.withUri(Uri.fromFile(file ?: throw Missing()))
    }
    companion object { const val SCHEME = "hirmos-original" }
}
