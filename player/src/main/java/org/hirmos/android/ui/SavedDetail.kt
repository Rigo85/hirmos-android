package org.hirmos.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.Detail
import org.hirmos.android.network.OnlineFailure
import org.hirmos.android.offline.SavedGroup

@Composable
internal fun StoredRow(row: LocalRow, open: () -> Unit, play: (() -> Unit)? = null, playing: Boolean = false) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        row.image?.let { OfflineCover(it, Modifier.size(54.dp)) }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(row.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(row.subtitle, color = Muted, fontSize = 13.sp)
        }
        if (play != null) IconButton(onClick = play) {
            Icon(if (playing) PauseIcon else PlayIcon, (if (playing) "Pausar " else "Reproducir ") + row.title, tint = Amber)
        }
    }
    HorizontalDivider(color = Line)
}

@Composable
internal fun SavedCredit(row: LocalRow) {
    val credit = row.albumCredit ?: return
    if (credit.subtitle.isNotBlank()) Text(credit.subtitle, color = Muted, modifier = Modifier
        .musicLink(MusicEntity.ARTIST, credit.albumArtistId).sizeIn(minWidth = 48.dp, minHeight = 48.dp).wrapContentHeight())
}

internal fun LazyListScope.creditedAlbums(group: LocalRow) {
    if (group.albums.isEmpty()) return
    item { SectionTitle("Álbumes guardados") }
    items(group.albums, key = { "album:" + it.id }) { album ->
        val navigation = LocalMusicNavigation.current
        StoredRow(album, { navigation.open(MusicEntity.ALBUM, album.id) })
    }
    if (group.tracks.isNotEmpty()) item { SectionTitle("Canciones acreditadas") }
}

@Composable
internal fun RemoteWarning(device: DownloadActions) {
    if (device.remoteAudio) Text("El otro equipo podría seguir sonando.", color = Amber, fontSize = 13.sp,
        modifier = Modifier.padding(top = 6.dp))
}

/** Browsing a device copy is read-only. Only a play action enters the independent local queue. */
@Composable
internal fun SavedDetail(link: Detail.Saved, device: DownloadActions, modifier: Modifier, list: LazyListState) {
    val inventory = device.state.inventory?.takeIf { it.owner == device.owner }
    val group = remember(inventory, link.isAlbum, link.id) {
        inventory?.linkedGroup(if (link.isAlbum) MusicEntity.ALBUM else MusicEntity.ARTIST, link.id)
    }
    val reason = when {
        !device.network -> device.offlineReason
        link.reason == null -> "En este dispositivo"
        link.reason == OnlineFailure.Kind.UNAVAILABLE -> "Hirmos no está disponible"
        else -> "No pudimos conectar con Hirmos"
    }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize(), state = list,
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
                    group.image?.let { OfflineCover(it, Modifier.size(88.dp), 320) }
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Eyebrow(when {
                            !link.isAlbum -> "ARTISTA EN DESCARGAS"
                            group.total == tracks.size -> "ÁLBUM GUARDADO"
                            else -> "ÁLBUM EN DESCARGAS"
                        })
                        Text(group.title, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 26.sp)
                        SavedCredit(group)
                        Text(reason, color = Muted, fontSize = 13.sp)
                    }
                }
                if (tracks.isNotEmpty()) {
                    Text(group.savedCount, color = Muted, modifier = Modifier.padding(top = 14.dp))
                    if (link.focus != null && tracks.none { it.ref == link.focus })
                        Text("La canción que elegiste no está guardada.", color = Amber)
                    RemoteWarning(device)
                    Button(onClick = { device.playOffline(inventory, tracks, 0, entry) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).heightIn(min = 48.dp)) {
                        Text(device.playLabel)
                    }
                }
                HorizontalDivider(color = Line)
            }
            creditedAlbums(group)
            itemsIndexed(tracks, key = { _, song -> song.ref }) { index, song ->
                LocalSong(song, song.ref == link.focus, false, device.playLabel) {
                    device.playOffline(inventory, tracks, index, entry)
                }
            }
        }
    }
}
