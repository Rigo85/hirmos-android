package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.downloads.FileState
import org.hirmos.android.downloads.SavePlan
import org.hirmos.android.network.PlaylistEditor
import org.hirmos.android.network.RemoteTrack
import org.hirmos.android.online.QueueOperation

internal fun downloadLabel(state: FileState?) = when (state) {
    FileState.READY -> "Descargada"
    FileState.PAUSED -> "Descarga en pausa"
    FileState.QUEUED -> "Descarga pendiente"
    FileState.FETCHING, FileState.PUBLISHING -> "Descargando"
    FileState.FAILED -> "Error de descarga"
    FileState.REMOVING -> "Quitando descarga"
    null -> null
}

/** One stable anchor per song. Only the expanded player has a separate favorite toggle. */
@Composable
internal fun SongOptions(track: RemoteTrack, inFavorites: Boolean = false, player: Boolean = false,
    compact: Boolean = false, playerCommands: (@Composable (() -> Unit) -> Unit)? = null,
    queueCommands: (@Composable (() -> Unit) -> Unit)? = null) {
    val lists = LocalPlaylists.current
    val favorites = LocalFavorites.current
    val navigation = LocalMusicNavigation.current
    val album = track.albumId?.takeIf { it.isNotBlank() && navigation.canResolve(MusicEntity.ALBUM, it) }
    if (lists == null && favorites == null && queueCommands == null && playerCommands == null && album == null) return
    val device = LocalDownloads.current
    val shelf = device?.state?.inventory?.takeIf { it.owner == device.owner }
    val file = shelf?.songs?.get(track.id)
    val marked = favorites?.state?.isFavorite(track) == true
    val changing = favorites?.state?.changingFavorite == track.id
    val showHeart = marked && !inFavorites && !player
    val description = listOfNotNull(if (marked) "En Favoritos" else null, downloadLabel(file?.state))
    var open by remember(track.id) { mutableStateOf(false) }
    // Reserve room for status without moving the menu or turning the badges into extra buttons.
    Box(Modifier.width(48.dp).height(if (compact) 48.dp else 88.dp), contentAlignment = Alignment.Center) {
        IconButton(onClick = { open = true }, modifier = Modifier.semantics {
            if (description.isNotEmpty()) stateDescription = description.joinToString(", ")
        }) {
            Icon(MoreIcon, "Opciones de " + track.title, tint = Muted)
        }
        if (!compact) Row(Modifier.align(Alignment.BottomCenter), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (changing) CircularProgressIndicator(Modifier.size(14.dp), color = Amber, strokeWidth = 2.dp)
            else if (showHeart) Icon(FavoriteIcon, null, Modifier.size(14.dp), tint = Amber)
            if (file != null) {
                when (file.state) {
                    FileState.FAILED -> Text("!", color = MaterialTheme.colorScheme.error, fontSize = 13.sp, lineHeight = 15.sp)
                    FileState.PAUSED -> Icon(PauseIcon, null, Modifier.size(15.dp), tint = Muted)
                    else -> Icon(if (file.ready) SavedIcon else DownloadIcon, null, Modifier.size(15.dp), tint = Amber)
                }
            }
        }
        if (open) DropdownMenu(expanded = true, onDismissRequest = { open = false },
            modifier = Modifier.widthIn(max = 290.dp), containerColor = SurfaceRaised) {
            Text(track.title, fontSize = 14.sp, lineHeight = 19.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = Muted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            HorizontalDivider(color = Line)
            if (playerCommands != null) playerCommands { open = false }
            if (album != null && track.album.isBlank()) DropdownMenuItem(text = { Text("Ir al álbum") },
                enabled = navigation.enabled, onClick = { open = false; navigation.album(album, track.id) })
            if (queueCommands != null) {
                queueCommands { open = false }
                HorizontalDivider(color = Line)
            }
            if (lists != null) SongCommand("Añadir a playlist", PlaylistAddIcon, lists.enabled) {
                open = false
                lists.actions.show(PlaylistEditor.Picker(listOf(track.id), "Canción · " + track.title))
            }
            if (favorites != null && !player) {
                SongCommand(if (marked) "Quitar de Favoritos" else "Añadir a Favoritos",
                    if (marked) FavoriteIcon else HeartIcon, favorites.enabled) {
                    open = false
                    favorites.repository.setFavorite(track, !marked, favorites.state)
                }
            }
            val queue = LocalQueue.current
            if (queueCommands == null && queue != null) {
                if (queue.current == track.id) SongCommand("Ver cola", QueueIcon, queue.enabled) {
                    open = false
                    queue.show()
                } else QueueAddOptions({ open = false }) { QueueOperation.Add(listOf(track.id), it) }
            }
            if (device != null && !device.browsingLocal) {
                val plan = remember(track) { runCatching { SavePlan.track(track) }.getOrNull() }
                val canSave = device.network && device.state.enabled && shelf != null
                if (file != null) SongCommand("Ver descargas", if (file.ready) SavedIcon else DownloadIcon, true) {
                    open = false
                    device.open()
                }
                if (plan != null && (file == null || (file.ready && plan.key !in shelf.byKey))) {
                    SongCommand(if (file == null) "Descargar canción" else "Guardar también por separado",
                        DownloadIcon, canSave) {
                        open = false
                        device.save(plan)
                    }
                }
            }
        }
    }
}

@Composable
internal fun SongCommand(label: String, image: ImageVector, enabled: Boolean, action: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, leadingIcon = { Icon(image, null) },
        onClick = action, enabled = enabled)
}
