package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.downloads.SavePlan
import org.hirmos.android.network.*

internal class FavoriteActions(val state: OnlineState, val enabled: Boolean, val repository: OnlineRepository)
internal val LocalFavorites = compositionLocalOf<FavoriteActions?> { null }

@Composable
internal fun FavoriteButton(track: RemoteTrack) {
    val actions = LocalFavorites.current ?: return
    val state = actions.state
    val marked = state.isFavorite(track)
    val label = if (marked) "Quitar de Favoritos" else "Añadir a Favoritos"
    IconToggleButton(checked = marked, enabled = actions.enabled, onCheckedChange = { value ->
        actions.repository.setFavorite(track, value, state)
    }) {
        if (state.changingFavorite == track.id)
            CircularProgressIndicator(Modifier.size(20.dp), color = Amber, strokeWidth = 2.dp)
        else Icon(if (marked) FavoriteIcon else HeartIcon, "$label · ${track.title}",
            modifier = Modifier.size(21.dp), tint = if (marked) Amber else Muted)
    }
}

internal fun LazyListScope.favoritePage(state: OnlineState, actions: CatalogActions) {
    val page = state.favorites
    item(key = "favorites-heading") {
        CatalogTitle("TU COLECCIÓN", "Favoritos")
        val device = LocalDownloads.current
        val copy = device?.state?.inventory?.byKey?.get(SavePlan.FAVORITES)
        if (page != null && (page.tracks.isNotEmpty() || page.nextCursor != null)) {
            Text(if (page.nextCursor == null) songCount(page.tracks.size) else "Más recientes primero",
                color = Muted, fontSize = 14.sp)
            CollectionButtons("Reproducir", actions.playback.canPlay && state.changingFavorite == null) {
                actions.controls.favorites(null, it)
            }
            if (device != null) {
                TextButton(enabled = actions.enabled && device.state.enabled && device.network, onClick = {
                    device.controller.saveFavorites(device.owner)
                    device.open()
                }) {
                    Icon(DownloadIcon, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (copy == null) "Descargar Favoritos" else "Actualizar descarga",
                        fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        } else if (page != null) {
            Row(Modifier.padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(HeartIcon, null, Modifier.size(24.dp), tint = Amber)
                Spacer(Modifier.width(12.dp))
                Text("En las opciones de una canción, toca «Añadir a Favoritos».", color = Muted)
            }
        }
        if (copy != null && page != null) {
            Text("En este dispositivo · ${copy.completed}/${copy.songs.size} guardadas",
                color = Muted, fontSize = 13.sp)
            val different = remember(copy, page) {
                page.nextCursor == null && (page.tracks.size != copy.songs.size ||
                    page.tracks.indices.any { page.tracks[it].id != copy.songs[it].ref })
            }
            if (different) Text("La copia conserva la selección anterior.", color = Muted, fontSize = 13.sp)
        }
    }
    if (page == null) return
    trackList(page.tracks, actions, "favorites")
    if (page.nextCursor != null) item(key = "favorites-more") {
        MoreButton("Cargar más favoritos", actions.enabled) { actions.repository.loadPage(more = true) }
    }
}
