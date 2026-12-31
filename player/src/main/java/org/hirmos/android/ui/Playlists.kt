package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.downloads.SavePlan
import org.hirmos.android.network.*
import org.hirmos.android.online.QueueOperation

internal val PlaylistIcon = outline("Playlist") {
    for (y in listOf(5f, 12f, 19f)) { moveTo(3f, y); lineTo(21f, y) }
}
internal val PlaylistAddIcon = outline("PlaylistAdd") {
    for (y in listOf(5f, 10f, 15f)) { moveTo(3f, y); lineTo(if (y == 5f) 20f else 12f, y) }
    moveTo(13f, 16f); lineTo(21f, 16f)
    moveTo(17f, 12f); lineTo(17f, 20f)
}

internal class PlaylistTools(val actions: PlaylistActions, val enabled: Boolean, val notice: String?)
internal val LocalPlaylists = compositionLocalOf<PlaylistTools?> { null }

@Composable
internal fun AlbumAddButton(album: RemoteAlbum) {
    val tools = LocalPlaylists.current ?: return
    if (album.tracks.isEmpty() || album.tracks.size != album.songCount) return
    var open by remember(album.id) { mutableStateOf(false) }
    Box {
        AlbumAction("Añadir a…", PlaylistAddIcon, tools.enabled) { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }, containerColor = SurfaceRaised,
            modifier = Modifier.widthIn(max = 290.dp)) {
            Text("Álbum · " + songCount(album.songCount), color = Muted,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            HorizontalDivider(color = Line)
            SongCommand("Añadir álbum a playlist", PlaylistAddIcon, tools.enabled) {
                open = false
                tools.actions.show(PlaylistEditor.Picker(album.tracks.map { it.id },
                    "Álbum · " + songCount(album.songCount) + " · " + album.name))
            }
            if (album.songCount <= 5000) QueueAddOptions({ open = false }) { placement ->
                QueueOperation.Add(album.tracks.map { it.id }, placement)
            }
        }
    }
}

private fun PlaylistSummary.caption(): String {
    val minutes = durationMs / 60_000
    val length = when {
        minutes >= 60 -> "${minutes / 60}\u00a0h ${minutes % 60}\u00a0min"
        minutes > 0 -> "$minutes\u00a0min"
        durationMs > 0 -> time(durationMs)
        else -> return songCount(count)
    }
    return songCount(count) + " · " + length
}

@Composable
internal fun PlaylistCover(list: PlaylistSummary, modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(SurfaceRaised), contentAlignment = Alignment.Center) {
        when {
            list.covers.isEmpty() -> Icon(PlaylistIcon, null, Modifier.fillMaxSize(.47f), tint = Amber)
            list.covers.size == 1 -> CatalogArtwork(list.covers.first(), list.name, Modifier.fillMaxSize(), pixels = 128)
            else -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                list.covers.take(4).chunked(2).let { columns ->
                    if (columns.size == 1) columns.first().forEach {
                        CatalogArtwork(it, list.name, Modifier.weight(1f).fillMaxHeight(), pixels = 128)
                    } else columns.forEach { covers ->
                        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            covers.forEach { CatalogArtwork(it, list.name, Modifier.weight(1f).fillMaxWidth(), pixels = 128) }
                        }
                    }
                }
            }
        }
    }
}

internal fun LazyListScope.playlistIndex(state: OnlineState, actions: CatalogActions) {
    val lists = actions.repository.lists
    item(key = "playlists-title") {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically) {
            CatalogTitle("TU COLECCIÓN", "Playlists")
            TextButton(enabled = actions.enabled, onClick = { actions.repository.loadPage(refresh = true) }) {
                Text("Actualizar")
            }
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { lists.show(PlaylistEditor.Form()) }, enabled = actions.enabled) {
                Icon(PlaylistAddIcon, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Nueva playlist")
            }
            actions.playback.queue?.let { queue ->
                TextButton(onClick = { lists.show(PlaylistEditor.Form(queue = queue)) }, enabled = actions.enabled) {
                    Text("Guardar cola")
                }
            }
        }
    }
    val index = state.playlists ?: return
    if (index.isEmpty()) item {
        Text("Crea tu primera playlist y añade canciones o álbumes desde la biblioteca.", color = Muted)
    }
    items(index, key = { it.id }) { list ->
        val copy = LocalDownloads.current?.state?.inventory?.byKey?.get(SavePlan.playlist(list.id))
        Row(Modifier.fillMaxWidth().clickable(enabled = actions.enabled, role = Role.Button,
            onClickLabel = "Abrir playlist") { lists.open(list.id) }.padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            PlaylistCover(list, Modifier.size(68.dp))
            Column(Modifier.weight(1f)) {
                Text(list.name, fontWeight = FontWeight.Bold, fontSize = 17.sp, lineHeight = 22.sp,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(list.caption(), fontSize = 14.sp, color = Muted)
                if (copy != null) Text("Guardadas · ${copy.completed}/${copy.songs.size}", fontSize = 12.sp, color = Amber)
            }
        }
    }
}

@Composable
internal fun PlaylistDetail(page: PlaylistPage, state: OnlineState, actions: CatalogActions,
    scroll: LazyListState, modifier: Modifier) {
    val lists = actions.repository.lists
    val list = page.summary
    var selected by remember(list.id, list.revision, page.query) { mutableStateOf(emptySet<String>()) }
    var selecting by remember(list.id, list.revision, page.query) { mutableStateOf(false) }
    val allowDrag = selecting && actions.enabled && page.query.isEmpty() && state.playlistDialog == null &&
        page.entries.size > 1 && selected.size < list.count
    val drag = remember(page, scroll, selected, lists, allowDrag) {
        if (allowDrag) PlaylistDrag(page, scroll, selected, lists) else null
    }
    drag?.ScrollAtEdges()
    fun finishSelection() {
        selected = emptySet()
        selecting = false
    }
    BackHandler(selecting && state.playlistDialog == null) {
        if (drag?.dragging == true) drag.cancel() else finishSelection()
    }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 800.dp).fillMaxSize().padding(horizontal = 16.dp)) {
            if (selecting) {
                FlowRow(Modifier.fillMaxWidth().background(SurfaceRaised), horizontalArrangement = Arrangement.SpaceEvenly,
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(if (selected.isEmpty()) "Seleccionar" else songCount(selected.size), fontSize = 14.sp, color = Amber)
                    TextButton(enabled = actions.enabled && selected.isNotEmpty() && selected.size < list.count, onClick = {
                        lists.show(PlaylistEditor.Arrange(list, selected, true))
                    }) { Text("Mover") }
                    TextButton(enabled = actions.enabled && selected.isNotEmpty(), onClick = {
                        lists.show(PlaylistEditor.Arrange(list, selected, false))
                    }) { Text("Quitar") }
                    IconButton(onClick = { finishSelection() }) { Icon(CloseIcon, "Cancelar selección") }
                }
            }
            LazyColumn(Modifier.fillMaxSize().then(drag?.run { Modifier.dragSurface() } ?: Modifier), state = scroll, contentPadding = PaddingValues(vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(PlaylistItemSpacing)) {
                if (state.message != null) item {
                    Text(state.message, color = Amber)
                    TextButton(enabled = actions.enabled, onClick = { lists.refresh() }) { Text("Actualizar playlist") }
                }
                if (!selecting) item(key = "heading") { PlaylistHeading(page, actions) { selecting = true } }
                if (page.entries.isEmpty()) item {
                    Text(if (page.query.isEmpty()) "Todavía no hay canciones en esta playlist."
                        else "Sin coincidencias en esta playlist.", color = Muted)
                }
                if (page.entries.isNotEmpty() && selecting) item {
                    TextButton(onClick = {
                        selected = if (selected.size == page.entries.size) emptySet() else page.entries.mapTo(linkedSetOf()) { it.id }
                    }) {
                        Text(if (selected.size == page.entries.size) "Quitar selección" else "Seleccionar las cargadas")
                    }
                }
                items(page.entries, key = { it.id }) { entry ->
                    PlaylistTrack(list, entry, actions, selecting, entry.id in selected, drag) {
                        selected = if (entry.id in selected) selected - entry.id else selected + entry.id
                    }
                }
                if (page.nextOffset != null) item {
                    MoreButton("Cargar más canciones", actions.enabled) { lists.refresh(more = true) }
                }
            }
        }
    }
}

@Composable
private fun PlaylistHeading(page: PlaylistPage, actions: CatalogActions, select: () -> Unit) {
    val list = page.summary
    val commands = actions.repository.lists
    var options by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        PlaylistCover(list, Modifier.size(64.dp))
        Column(Modifier.weight(1f)) {
            Text(list.name, fontSize = 24.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold)
            Text(list.caption(), color = Muted, fontSize = 14.sp)
        }
    }
    if (list.description.isNotBlank()) Text(list.description, Modifier.padding(bottom = 10.dp), color = Muted, fontSize = 14.sp)
    val device = LocalDownloads.current
    val inventory = device?.state?.inventory?.takeIf { it.owner == device.owner }
    val copy = inventory?.byKey?.get(SavePlan.playlist(list.id))
    if (device != null && !device.network && inventory != null && copy != null) {
        // Keep the online page visible across a brief loss of signal. A local play is
        // explicit, uses the saved order and only includes originals on this phone.
        val local = remember(copy, device.owner) {
            LocalRow(copy.info.key, copy.info.title, copy.info.subtitle, copy.songs, saved = copy)
                .playable(DownloadView.PLAYLISTS, device.owner)
        }
        if (local != null) Button(onClick = { device.playOffline(inventory, local.tracks, 0, local.group) }) {
            Icon(PlayIcon, null)
            Spacer(Modifier.width(6.dp))
            Text(device.playLabel)
        }
    } else if (list.count > 0) {
        CollectionButtons("Reproducir", actions.playback.canPlay && actions.enabled) {
            actions.controls.playlist(PlaylistSelection(list.id, list.revision, null, it))
        }
    }
    // Reserve both 48 dp targets first. On narrow screens the label can use a
    // second line without splitting the menu and download actions across rows.
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        TextButton(modifier = Modifier.weight(1f, fill = false), enabled = actions.enabled && list.count < PLAYLIST_LIMIT,
            onClick = { commands.show(PlaylistEditor.Search(list)) }) {
            Icon(PlaylistAddIcon, null, Modifier.size(19.dp))
            Spacer(Modifier.width(6.dp))
            Text("Añadir canciones", lineHeight = 19.sp)
        }
        if (device != null && list.count > 0) {
            IconButton(enabled = actions.enabled && device.state.enabled && device.network, onClick = {
                device.controller.savePlaylist(device.owner, list)
                device.open()
            }) {
                Icon(if (copy == null) DownloadIcon else SavedIcon,
                    if (copy == null) "Descargar playlist" else "Actualizar descarga de la playlist",
                    tint = if (copy == null) Muted else Amber)
            }
        }
        Box {
            IconButton(onClick = { options = true }, enabled = actions.enabled) {
                Icon(MoreIcon, "Opciones de playlist")
            }
            DropdownMenu(options, onDismissRequest = { options = false }, containerColor = SurfaceRaised) {
                if (page.entries.isNotEmpty()) DropdownMenuItem(text = { Text("Seleccionar canciones") }, onClick = {
                    options = false
                    select()
                })
                if (list.count > 0) {
                    HorizontalDivider(color = Line)
                    Text("Playlist completa · " + songCount(list.count), color = Muted, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    QueueAddOptions({ options = false }) { QueueOperation.Playlist(list.id, list.revision, it) }
                    HorizontalDivider(color = Line)
                }
                DropdownMenuItem(text = { Text("Editar datos") }, onClick = {
                    options = false
                    commands.show(PlaylistEditor.Form(list))
                })
                DropdownMenuItem(text = { Text("Duplicar") }, onClick = {
                    options = false
                    commands.show(PlaylistEditor.Form(list, duplicate = true))
                })
                DropdownMenuItem(text = { Text("Actualizar playlist") }, onClick = {
                    options = false
                    commands.refresh()
                })
                DropdownMenuItem(text = { Text("Eliminar playlist", color = MaterialTheme.colorScheme.error) }, onClick = {
                    options = false
                    commands.show(PlaylistEditor.Delete(list))
                })
            }
        }
    }
    if (copy != null) {
        val hint = if (device.network && list.count > 0) "Actualiza la copia desde aquí."
            else "La copia conserva la selección descargada."
        Text("En este dispositivo · ${copy.completed}/${copy.songs.size} guardadas. $hint",
            color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

@Composable
internal fun PlaylistField(value: String, label: String, enabled: Boolean, edit: (String) -> Unit, search: () -> Unit) {
    val focus = LocalFocusManager.current
    val perform = { focus.clearFocus(); search() }
    OutlinedTextField(value, { if (it.length <= 200) edit(it) }, modifier = Modifier.fillMaxWidth(), singleLine = true,
        enabled = enabled, label = { Text(label) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { perform() }),
        trailingIcon = { IconButton(enabled = enabled, onClick = perform) { Icon(Search, label) } })
}

@Composable
private fun PlaylistTrack(list: PlaylistSummary, row: PlaylistEntry, actions: CatalogActions,
    selecting: Boolean, checked: Boolean, drag: PlaylistDrag?, choose: () -> Unit) {
    val track = row.track
    val available = row.availability == Availability.AVAILABLE
    val current = actions.playback.track == track.id
    val action = actions.songAction(track, selectable = available && actions.enabled) {
        actions.controls.playlist(PlaylistSelection(list.id, list.revision, row.id, false))
    }
    val issue = when (row.availability) {
        Availability.MISSING -> "Fuera de la biblioteca"
        Availability.SOURCE_UNAVAILABLE -> "Fuente no disponible"
        else -> if (available) null else "Disponibilidad sin confirmar"
    }
    if (selecting) {
        Row(Modifier.fillMaxWidth().then(drag?.run { Modifier.dropIndicator(row.id) } ?: Modifier)
            .background(if (checked) SurfaceRaised else Background, RoundedCornerShape(8.dp)),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f)
                .toggleable(checked, enabled = actions.enabled, role = Role.Checkbox) { choose() }
                .semantics { contentDescription = "Seleccionar " + track.title }
                .padding(vertical = 8.dp).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Checkbox(checked, null, enabled = actions.enabled)
                Column(Modifier.weight(1f)) {
                    Text(track.title, fontWeight = FontWeight.SemiBold)
                    Text(listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · "),
                        color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
                    if (issue != null) Text(issue, color = Amber, fontSize = 13.sp)
                }
            }
            if (drag != null) drag.Handle(row)
            else Text(time(track.durationMs), color = Muted, fontSize = 12.sp)
        }
    } else {
        SongRow(track.title, time(track.durationMs), current,
            titleAction = Modifier.clickable(enabled = action.enabled, onClickLabel = action.label, onClick = action.run),
            position = row.ordinal + 1, total = list.count, ranked = true,
            leading = {
                TrackPlayCover(track, action.label, action.enabled, current, action.run, action.icon)
            },
            credits = { TrackLinks(track) },
            trailing = { if (available) SongOptions(track) },
            details = { if (issue != null) Text(issue, color = Amber, fontSize = 13.sp) })
    }
    SongDivider(PlaylistItemSpacing)
}
