package org.hirmos.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.hirmos.android.downloads.*
import org.hirmos.android.network.ArtworkRef

internal enum class DownloadView(val label: String) {
    SAVES("Transferencias"), ALBUMS("Álbumes"), ARTISTS("Artistas"), SONGS("Canciones")
}

internal data class LocalRow(val id: String, val title: String, val subtitle: String, val tracks: List<Original>,
    val saved: LocalSelection? = null)

internal fun Inventory.linkedGroup(kind: MusicEntity, id: String): LocalRow? {
    if (id.isBlank()) return null
    val albums = kind == MusicEntity.ALBUM
    val items = songs.values.filter {
        it.owner == owner && it.ready && (if (albums) it.albumId else it.artistId) == id
    }
    return if (items.isEmpty()) null else groupRow(albums, id, items)
}

private fun Inventory.groupRow(albums: Boolean, id: String?, items: List<Original>): LocalRow {
    val name = if (albums) items.first().album else items.first().artist
    // Independent requests can be older than the full album. Preserve its explicit track order.
    val order = if (albums && id != null) byKey["album:" + id]?.songs
        ?.mapIndexed { index, original -> original.ref to index }?.toMap() else null
    return LocalRow(id ?: "?", name.takeIf { id != null && it.isNotBlank() } ?: "Sin identificar",
        songCount(items.size), if (order == null) items else items.sortedBy { order[it.ref] ?: Int.MAX_VALUE })
}

internal fun Inventory.rows(view: DownloadView, term: String): List<LocalRow> {
    fun Original.matches() = term.isEmpty() || title.contains(term, true) || artist.contains(term, true) || album.contains(term, true)
    if (view == DownloadView.SAVES) return selections.filter { selection ->
        selection.info.title.contains(term, true) || selection.songs.any { it.matches() }
    }.map { LocalRow(it.info.key, it.info.title, it.info.subtitle, it.songs, it) }
    val ready = songs.values.filter { it.ready && it.matches() }
    if (view == DownloadView.SONGS) return ready.map { LocalRow(it.ref, it.title, it.artist, listOf(it)) }
        .sortedBy { it.title.lowercase() }
    val albums = view == DownloadView.ALBUMS
    return ready.groupBy { if (albums) it.albumId else it.artistId }.map { (id, items) ->
        groupRow(albums, id, items)
    }.sortedBy { it.title.lowercase() }
}

@Composable
internal fun DownloadTabs(view: DownloadView, offline: Boolean = false, onChange: (DownloadView) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tabs = DownloadView.entries.filter { !offline || it != DownloadView.SAVES }
        val columns = if (maxWidth / LocalDensity.current.fontScale >= 310.dp || offline) tabs.size else 2
        Column {
            tabs.chunked(columns).forEach { group ->
                Row {
                    group.forEach { option ->
                        val selected = view == option
                        val weight = if (columns == 2) 1f else when (option) {
                            DownloadView.SAVES -> 1.75f
                            DownloadView.SONGS -> 1.22f
                            else -> 1f
                        }
                        Column(Modifier.weight(weight).selectable(selected, role = Role.Tab) { onChange(option) }
                            .heightIn(min = 48.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom) {
                            Text(option.label, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                color = if (selected) Amber else Muted)
                            Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(2.dp)
                                .background(if (selected) Amber else Line))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DownloadScreen(modifier: Modifier) {
    val actions = LocalDownloads.current ?: return
    val state = actions.state
    val inventory = state.inventory
    var view by rememberSaveable { mutableStateOf(DownloadView.SAVES) }
    var filter by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<LocalSelection?>(null) }
    val rows = remember(inventory, view, filter) { inventory?.rows(view, filter.trim()).orEmpty() }
    val list = rememberLazyListState()
    val scroll = rememberCoroutineScope()
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(horizontal = 16.dp)) {
            if (state.scheduled) TransferStrip(actions)
            LazyColumn(Modifier.fillMaxSize(), state = list,
                contentPadding = PaddingValues(top = 14.dp, bottom = 28.dp)) {
                item {
                    Eyebrow("EN ESTE DISPOSITIVO")
                    if (inventory != null) {
                        Text(songCount(inventory.ready) + " · " + shortSize(inventory.bytes), fontSize = 22.sp,
                            fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp, bottom = 6.dp))
                    }
                    if (state.notice != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(state.notice, color = Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            IconButton(onClick = actions.controller::dismiss) {
                                Icon(CloseIcon, "Cerrar aviso", Modifier.size(17.dp), tint = Muted)
                            }
                        }
                    }
                    ReportNote(actions.owner)
                    if (view == DownloadView.SAVES && inventory != null && inventory.ready > 0) {
                        if (state.preparing) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Preparando portadas y letras…", color = Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = actions.controller::cancelAssets) { Text("Detener") }
                        } else TextButton(onClick = actions.controller::prepareAll, enabled = state.enabled) {
                            Text("Preparar portadas y letras")
                        }
                        state.assetNote?.let { Text(it, color = Muted, fontSize = 14.sp) }
                    }
                    if (inventory == null && !state.busy)
                        TextButton(onClick = actions.controller::verify) { Text("Volver a leer los archivos") }
                    if (inventory != null && inventory.selections.isEmpty()) {
                        SectionTitle("Guarda tu música")
                        Text("Usa «Descargar álbum» en una ficha o la flecha junto a una canción. Aquí podrás revisar tus archivos.",
                            color = Muted, modifier = Modifier.padding(top = 8.dp))
                    }
                }
                if (inventory != null && inventory.selections.isNotEmpty()) {
                    item {
                        DownloadTabs(view) { next ->
                            if (next != view) {
                                expanded = null
                                view = next
                                scroll.launch { list.scrollToItem(0) }
                            }
                        }
                        OutlinedTextField(filter, onValueChange = { filter = it.take(180) }, singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp), shape = MaterialTheme.shapes.medium,
                            colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = SurfaceColor,
                                focusedContainerColor = SurfaceColor, unfocusedBorderColor = Line),
                            leadingIcon = { Icon(Search, null, Modifier.size(18.dp), tint = Muted) },
                            placeholder = { Text("Buscar en descargas", fontSize = 14.sp, color = Muted) },
                            trailingIcon = if (filter.isEmpty()) null else ({
                                IconButton(onClick = { filter = "" }) { Icon(CloseIcon, "Borrar filtro") }
                            }))
                    }
                    if (rows.isEmpty()) item { Text("Sin resultados.", color = Muted) }
                    for (row in rows) {
                        val details = view != DownloadView.SONGS && row.tracks.size > 1
                        item(key = "row:" + row.id) {
                            DownloadRow(row, view, actions, if (details) ({ expanded = if (expanded == row.id) null else row.id }) else null,
                                expanded == row.id, remove = { removing = it })
                        }
                        if (details && expanded == row.id) {
                            items(row.tracks, key = { "track:" + it.ref }) { track ->
                                Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (track.ready) SavedIcon else DownloadIcon,
                                        if (track.ready) "Descargada" else "Pendiente", Modifier.size(16.dp),
                                        tint = if (track.ready) Amber else Muted)
                                    Column(Modifier.padding(start = 10.dp)) {
                                        Text(track.title, fontSize = 14.sp)
                                        TrackLinks(track)
                                    }
                                }
                            }
                        }
                    }
                }
                item { DownloadNotifications() }
            }
        }
    }
    val target = removing
    if (target != null && inventory != null) {
        val personal = target.songs.filter { inventory.memberships[it.ref] == 1 }
        val freed = personal.filter { it.ready }.sumOf { it.bytes }
        val shared = target.songs.size - personal.size
        val summary = if (freed > 0) "Se liberarán unos " + shortSize(freed) + " en este dispositivo."
            else "Se quitará esta selección del dispositivo."
        val remaining = when (shared) {
            0 -> ""
            1 -> " Se conservará una canción compartida."
            else -> " Se conservarán " + shared + " canciones compartidas."
        }
        AlertDialog(onDismissRequest = { removing = null }, containerColor = SurfaceColor,
            title = { Text("¿Quitar «" + target.info.title + "»?") },
            text = { Text(summary + remaining + " Tu biblioteca en el servidor seguirá intacta.") },
            confirmButton = { TextButton(enabled = state.enabled, onClick = {
                actions.controller.remove(target.info)
                removing = null
            }) { Text("Quitar del dispositivo") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancelar") } })
    }
}

@Composable
private fun DownloadRow(row: LocalRow, view: DownloadView, actions: DownloadActions, expand: (() -> Unit)?, expanded: Boolean,
    remove: (LocalSelection) -> Unit) {
    val plan = row.saved
    val ready = row.tracks.count { it.ready }
    val complete = ready == row.tracks.size
    val toggle = if (expanded) "Ocultar canciones" else "Mostrar canciones"
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        val art = if (expand == null) Modifier else Modifier.clickable(onClick = expand, onClickLabel = toggle)
        CatalogArtwork(ArtworkRef.parse(row.tracks.firstOrNull()?.cover), row.title, Modifier.size(48.dp).then(art), pixels = 128)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            val album = plan?.info?.key?.takeIf { it.startsWith("album:") }?.removePrefix("album:")
            val titleLink = when (view) {
                DownloadView.ALBUMS -> Modifier.musicLink(MusicEntity.ALBUM, row.tracks.firstOrNull()?.albumId)
                DownloadView.ARTISTS -> Modifier.musicLink(MusicEntity.ARTIST, row.tracks.firstOrNull()?.artistId)
                DownloadView.SAVES -> Modifier.musicLink(MusicEntity.ALBUM, album)
                DownloadView.SONGS -> Modifier
            }
            Text(row.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = titleLink.heightIn(min = 24.dp).wrapContentHeight())
            val song = row.tracks.singleOrNull()?.takeIf {
                view == DownloadView.SONGS || plan?.info?.key?.startsWith("track:") == true
            }
            if (song != null) TrackLinks(song)
            else if (album != null) {
                val navigation = LocalMusicNavigation.current
                val openArtist = navigation.openAlbumArtist
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (row.subtitle.isNotBlank()) {
                        val credit = if (album.isBlank() || openArtist == null) Modifier else Modifier.clickable(
                            enabled = navigation.enabled, role = Role.Button, onClickLabel = MusicEntity.ARTIST.action,
                        ) { openArtist(album, row.subtitle) }
                        Text(row.subtitle, color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).then(credit).heightIn(min = 24.dp).wrapContentHeight())
                        Text(" · ", color = Muted, fontSize = 13.sp)
                    }
                    Text("$ready/${row.tracks.size}", color = Muted, fontSize = 13.sp)
                }
            } else Text(row.subtitle, color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (expand != null) IconButton(onClick = expand) {
            Icon(if (expanded) ExpandIcon else DownIcon, toggle, Modifier.size(19.dp), tint = Muted)
        }
        if (complete) Icon(SavedIcon, "Descargada", Modifier.size(19.dp), tint = Amber)
    }
    if (plan != null) {
        val problem = row.tracks.firstNotNullOfOrNull { it.problem }
        val after = row.tracks.maxOfOrNull { it.retryAt } ?: 0L
        val wait by produceState(0L, after) {
            do {
                value = (after - System.currentTimeMillis() + 999).coerceAtLeast(0) / 1000
                if (value > 0) delay(1000)
            } while (value > 0)
        }
        if (problem != null) Text(problem.text, fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            if (!complete && !actions.state.scheduled) {
                TextButton(enabled = actions.state.enabled && wait == 0L, onClick = { actions.controller.resume(plan.info) }) {
                    Text(if (wait > 0) "En $wait s" else "Continuar")
                }
            } else Text(shortSize(row.tracks.filter { it.ready }.sumOf { it.bytes }), color = Muted, fontSize = 13.sp)
            TextButton(onClick = { remove(plan) }, enabled = actions.state.enabled) { Text("Quitar") }
        }
    }
    HorizontalDivider(color = Line)
}
