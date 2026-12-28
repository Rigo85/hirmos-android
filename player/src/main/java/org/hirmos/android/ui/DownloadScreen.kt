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
internal fun DownloadScreen(modifier: Modifier, offlineVisit: Boolean) {
    val actions = LocalDownloads.current ?: return
    val state = actions.state
    val inventory = state.inventory
    var view by rememberSaveable {
        mutableStateOf(if (offlineVisit) DownloadView.ALBUMS else DownloadView.SAVES)
    }
    var filter by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<LocalSelection?>(null) }
    val library = remember(inventory) { inventory?.let(::DeviceLibrary) }
    val rows = remember(library, view, filter) { library?.rows(view, filter).orEmpty() }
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
                    RemoteWarning(actions)
                    if (view == DownloadView.SAVES && inventory != null && inventory.ready > 0) {
                        if (state.preparing) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Preparando portadas y letras…", color = Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = actions.controller::cancelAssets) { Text("Detener") }
                        } else TextButton(onClick = actions.controller::prepareAll, enabled = state.enabled && actions.network) {
                            Text("Preparar portadas y letras")
                        }
                        if (inventory.selections.any { it.info.needsCredit }) {
                            TextButton(onClick = actions.controller::updateCredits,
                                enabled = state.enabled && !state.preparing && actions.network) { Text("Actualizar fichas") }
                            Text("Completa los créditos de álbum que faltan. Se conservan los archivos y su orden.",
                                color = Muted, fontSize = 13.sp)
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
                        val playable = row.playable(view, actions.owner)
                        val play: ((Int) -> Unit)? = playable?.let { queue ->
                            { index -> actions.playOffline(inventory, queue.tracks, index, queue.group) }
                        }
                        val details = view != DownloadView.SONGS && row.tracks.size > 1
                        item(key = "row:" + row.id) {
                            DownloadRow(row, view, actions, if (details) ({ expanded = if (expanded == row.id) null else row.id }) else null,
                                expanded == row.id, play, remove = { removing = it })
                        }
                        if (details && expanded == row.id) {
                            items(row.tracks, key = { "track:" + it.ref }) { track ->
                                Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (track.ready) SavedIcon else DownloadIcon,
                                        if (track.ready) "Descargada" else "Pendiente", Modifier.size(16.dp),
                                        tint = if (track.ready) Amber else Muted)
                                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                        Text(track.title, fontSize = 14.sp)
                                        TrackLinks(track)
                                    }
                                    if (play != null && track.ready) {
                                        IconButton(onClick = { playable.indexOf(track)?.let(play) }) {
                                            Icon(PlayIcon, actions.playLabel + " · " + track.title, tint = Amber)
                                        }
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
    play: ((Int) -> Unit)?, remove: (LocalSelection) -> Unit) {
    val plan = row.saved
    val ready = row.tracks.count { it.ready }
    val complete = row.tracks.isNotEmpty() && ready == row.tracks.size
    val toggle = if (expanded) "Ocultar canciones" else "Mostrar canciones"
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        val art = if (expand == null) Modifier else Modifier.clickable(onClick = expand, onClickLabel = toggle)
        val image = row.image
        if (image != null && image.ready) OfflineCover(image, Modifier.size(48.dp).then(art))
        else CatalogArtwork(ArtworkRef.parse(image?.cover), row.title, Modifier.size(48.dp).then(art), pixels = 128)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            val album = plan?.info?.key?.takeIf { it.startsWith("album:") }?.removePrefix("album:")
            val titleLink = when (view) {
                DownloadView.ALBUMS -> Modifier.musicLink(MusicEntity.ALBUM, row.reference)
                DownloadView.ARTISTS -> Modifier.musicLink(MusicEntity.ARTIST, row.reference)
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (row.subtitle.isNotBlank()) {
                        val credit = Modifier.musicLink(MusicEntity.ARTIST, plan.info.albumArtistId)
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
        if (play != null) IconButton(onClick = { play(0) }) {
            Icon(PlayIcon, actions.playLabel + " · " + row.title, tint = Amber)
        }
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
                TextButton(enabled = actions.state.enabled && actions.network && wait == 0L, onClick = { actions.controller.resume(plan.info) }) {
                    Text(if (wait > 0) "En $wait s" else "Continuar")
                }
            } else Text(shortSize(row.tracks.filter { it.ready }.sumOf { it.bytes }), color = Muted, fontSize = 13.sp)
            TextButton(onClick = { remove(plan) }, enabled = actions.state.enabled) { Text("Quitar") }
        }
    }
    HorizontalDivider(color = Line)
}
