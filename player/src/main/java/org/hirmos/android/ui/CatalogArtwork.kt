package org.hirmos.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.hirmos.android.network.*

internal val LocalArtwork = staticCompositionLocalOf<ArtworkPool> { error("Missing artwork scope") }
internal val LocalCatalogRevision = compositionLocalOf { 0L }

@Composable
private fun artwork(ref: ArtworkRef, pixels: Int): android.graphics.Bitmap? {
    val pool = LocalArtwork.current
    val revision = LocalCatalogRevision.current
    val network = LocalDownloads.current?.network != false
    return key(pool, ref, pixels, revision) {
        val request = remember { ArtworkKey(ref, pixels) }
        val bitmap by produceState(pool.cached(request), network) { if (network) value = pool.load(request) }
        bitmap
    }
}

@Composable
internal fun CatalogArtwork(ref: ArtworkRef?, name: String, modifier: Modifier, artist: Boolean = false,
    pixels: Int = 320, expandPortrait: Boolean = false, showInitials: Boolean = true) {
    val picture = ref?.let { artwork(it, pixels) }
    val view = if (expandPortrait && artist && ref != null && picture != null) {
        var expanded by rememberSaveable(ref.id) { mutableStateOf(false) }
        if (expanded) Dialog(onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)) {
            // The thumbnail is already the whole photo. Keep it while a larger copy is loaded, or offline.
            val full = if (pixels < 640) artwork(ref, 640) ?: picture else picture
            Column(Modifier.fillMaxSize().background(Background).safeDrawingPadding().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold, color = TextColor,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { expanded = false }) { Icon(CloseIcon, "Cerrar foto", tint = TextColor) }
                }
                Image(full.asImageBitmap(), contentDescription = "Foto de $name", contentScale = ContentScale.Fit,
                    modifier = Modifier.weight(1f).fillMaxWidth())
            }
        }
        Modifier.clickable(role = Role.Button, onClickLabel = "Ampliar foto de $name") { expanded = true }
    } else Modifier
    Box(modifier.clip(if (artist) CircleShape else RoundedCornerShape(if (pixels == 128) 6.dp else 11.dp)).then(view)
        .background(Brush.linearGradient(listOf(Color(0xff393f49), Color(0xff1b1f27)))),
        contentAlignment = Alignment.Center) {
        if (picture != null) Image(picture.asImageBitmap(), contentDescription = if (expandPortrait) "Foto de $name" else null,
            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else if (showInitials) Text(name.take(2).uppercase(), color = Amber, fontWeight = FontWeight.Bold,
            fontSize = if (pixels == 128) 12.sp else 22.sp, maxLines = 1)
    }
}
