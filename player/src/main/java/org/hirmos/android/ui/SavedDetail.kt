package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.Detail
import org.hirmos.android.network.OnlineFailure
import org.hirmos.android.offline.SavedGroup

/** Browsing a device copy is read-only. Only a play action enters the independent local queue. */
@Composable
internal fun SavedDetail(link: Detail.Saved, device: DownloadActions, modifier: Modifier) {
    val inventory = device.state.inventory?.takeIf { it.owner == device.owner }
    val group = remember(inventory, link.isAlbum, link.id) {
        inventory?.linkedGroup(if (link.isAlbum) MusicEntity.ALBUM else MusicEntity.ARTIST, link.id)
    }
    val saved = if (link.isAlbum) inventory?.byKey?.get("album:" + link.id) else null
    val reason = when {
        !device.network -> "Sin red"
        link.reason == OnlineFailure.Kind.UNAVAILABLE -> "Hirmos no está disponible"
        else -> "No pudimos conectar con Hirmos"
    }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp)) {
            if (inventory == null || group == null) {
                item {
                    CatalogTitle("EN ESTE DISPOSITIVO", reason)
                    when {
                        inventory == null && device.state.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        inventory == null -> Text("No pudimos leer tus descargas.", color = Muted)
                        link.isAlbum -> Text("No hay canciones guardadas de este álbum.", color = Muted)
                        else -> Text("No hay canciones guardadas de este artista.", color = Muted)
                    }
                    TextButton(onClick = device.open) { Text("Ver descargas") }
                }
                return@LazyColumn
            }
            val tracks = group.tracks
            val entry = SavedGroup(link.id, link.isAlbum)
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OfflineCover(tracks.first(), Modifier.size(88.dp), 320)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Eyebrow(when {
                            !link.isAlbum -> "ARTISTA EN DESCARGAS"
                            saved != null && saved.completed == saved.songs.size -> "ÁLBUM GUARDADO"
                            else -> "ÁLBUM EN DESCARGAS"
                        })
                        Text(group.title, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 26.sp)
                        saved?.info?.subtitle?.takeIf { it.isNotBlank() }?.let { Text(it, color = Muted) }
                        Text(reason, color = Muted, fontSize = 13.sp)
                    }
                }
                val partial = saved != null && saved.completed < saved.songs.size
                val count = if (partial) "${saved.completed} de ${saved.songs.size} canciones guardadas"
                    else if (tracks.size == 1) "1 canción guardada" else "${tracks.size} canciones guardadas"
                Text(count, color = Muted, modifier = Modifier.padding(top = 14.dp))
                if (link.focus != null && tracks.none { it.ref == link.focus })
                    Text("La canción que elegiste no está guardada.", color = Amber)
                Button(onClick = { device.playOffline(inventory, tracks, 0, entry) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).heightIn(min = 48.dp)) {
                    Text("Reproducir sin conexión")
                }
                HorizontalDivider(color = Line)
            }
            itemsIndexed(tracks, key = { _, song -> song.ref }) { index, song ->
                LocalSong(song, song.ref == link.focus, false, "Reproducir sin conexión") {
                    device.playOffline(inventory, tracks, index, entry)
                }
            }
        }
    }
}
