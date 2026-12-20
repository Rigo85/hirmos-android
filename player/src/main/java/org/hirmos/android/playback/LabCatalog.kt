package org.hirmos.android.playback

import android.content.Context
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import org.hirmos.android.R

object LabCatalog {
    val ids = listOf("signal-a", "signal-b")
    val titles = listOf("Primera señal", "Segunda señal")
    fun items(context: Context): List<MediaItem> = listOf(R.raw.signal_a, R.raw.signal_b).mapIndexed { index, raw ->
        MediaItem.Builder().setMediaId(ids[index])
            .setUri("android.resource://${context.packageName}/$raw".toUri())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(titles[index])
                .setArtist("Audio local de prueba").setAlbumTitle("Prueba de continuidad")
                .setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()
    }
}
