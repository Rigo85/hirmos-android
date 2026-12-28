package org.hirmos.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.downloads.Original
import org.hirmos.android.network.RemoteTrack
import org.hirmos.android.offline.SavedGroup

internal fun DownloadActions.original(id: String?) =
    state.inventory?.songs?.get(id)?.takeIf { it.ready && it.owner == owner }

@Composable
internal fun CurrentCover(track: RemoteTrack, modifier: Modifier, pixels: Int = 320) {
    val device = LocalDownloads.current
    val original = device?.original(track.id)
    if (original != null && (!device.network || track.cover == null)) OfflineCover(original, modifier, pixels)
    else CatalogArtwork(track.cover, track.title, modifier, pixels = pixels)
}

internal fun DownloadActions.playCopy(song: Original) {
    val shelf = state.inventory?.takeIf { it.owner == owner } ?: return
    playOffline(shelf, listOf(song), 0, SavedGroup(song.ref, isAlbum = false, single = true))
}

@Composable
internal fun LastSongCard(track: RemoteTrack, position: Long, modifier: Modifier, expanded: Boolean = false) {
    val device = LocalDownloads.current ?: return
    val original = device.original(track.id)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Eyebrow("ÚLTIMA CANCIÓN")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CurrentCover(track, Modifier.size(76.dp).musicLink(MusicEntity.ALBUM, track.albumId))
            Column(Modifier.weight(1f)) {
                Text(track.title, fontSize = 19.sp, lineHeight = 23.sp, fontWeight = FontWeight.Bold)
                TrackLinks(track, CreditLayout.PLAYER)
            }
        }
        Text("Última posición · " + time(position) + " · Sin control en línea", color = Muted, fontSize = 13.sp)
        if (original != null) {
            RemoteWarning(device)
            Button(onClick = { device.playCopy(original) }, modifier = Modifier.fillMaxWidth()) {
                Text(device.playLabel)
            }
        } else if (!device.state.busy) {
            Text("Esta canción no está guardada en este dispositivo.", fontSize = 13.sp, color = Muted)
        }
        if (expanded || device.network) TextButton(onClick = device.open) { Text("Ver descargas") }
    }
}

/** No remote transport actions here. A new accepted snapshot restores the ordinary controls. */
@Composable
internal fun LastSongPlayer(track: RemoteTrack, position: Long, panel: ListeningPanel?,
    reconnect: (() -> Unit)?, show: (ListeningPanel?) -> Unit) {
    val device = LocalDownloads.current ?: return
    val original = device.original(track.id)
    Column(Modifier.fillMaxWidth().background(SurfaceColor)) {
        HorizontalDivider(color = Line)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val expand = Modifier.clickable(onClickLabel = "Abrir reproductor") { show(ListeningPanel.PLAYER) }
            CurrentCover(track, Modifier.size(48.dp).then(expand), 128)
            Column(Modifier.weight(1f)) {
                Text(track.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().then(expand).heightIn(min = 24.dp))
                TrackLinks(track, CreditLayout.BAR)
                Text("Última canción · " + time(position) + " · Sin control", fontSize = 12.sp, color = Muted)
            }
            IconButton(onClick = { show(ListeningPanel.PLAYER) }) { Icon(ExpandIcon, "Abrir última canción") }
            if (original != null && !device.remoteAudio) {
                FilledIconButton(onClick = { device.playCopy(original) }, modifier = Modifier.size(48.dp)) {
                    Icon(PlayIcon, device.playLabel)
                }
            }
        }
        if (reconnect != null) TextButton(onClick = reconnect, modifier = Modifier.fillMaxWidth()) { Text("Reconectar") }
    }
    if (panel != null) ExpandedPlayer(panel, show) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (panel) {
                ListeningPanel.QUEUE -> PanelNotice("Necesitamos recuperar el control para mostrar la cola en línea.")
                ListeningPanel.LYRICS -> if (original == null) PanelNotice("No hay una letra guardada para esta canción.")
                    else SavedLyricsPanel(original, position, null)
                ListeningPanel.PLAYER -> LastSongCard(track, position,
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 22.dp), expanded = true)
            }
        }
    }
}
