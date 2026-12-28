package org.hirmos.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.*

internal val LocalArtwork = staticCompositionLocalOf<ArtworkPool> { error("Missing artwork scope") }
internal val LocalCatalogRevision = compositionLocalOf { 0L }

@Composable
internal fun CatalogArtwork(ref: ArtworkRef?, name: String, modifier: Modifier, artist: Boolean = false, pixels: Int = 320) {
    val pool = LocalArtwork.current
    val revision = LocalCatalogRevision.current
    val network = LocalDownloads.current?.network != false
    Box(modifier.clip(if (artist) CircleShape else RoundedCornerShape(if (pixels == 128) 6.dp else 11.dp))
        .background(Brush.linearGradient(listOf(Color(0xff393f49), Color(0xff1b1f27)))),
        contentAlignment = Alignment.Center) {
        val picture = if (ref == null) null else key(pool, ref, pixels, revision) {
            val request = remember { ArtworkKey(ref, pixels) }
            val bitmap by produceState(pool.cached(request), network) { if (network) value = pool.load(request) }
            bitmap
        }
        if (picture != null) Image(picture.asImageBitmap(), contentDescription = null,
            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Text(name.take(2).uppercase(), color = Amber, fontWeight = FontWeight.Bold,
            fontSize = if (pixels == 128) 12.sp else 22.sp, maxLines = 1)
    }
}
