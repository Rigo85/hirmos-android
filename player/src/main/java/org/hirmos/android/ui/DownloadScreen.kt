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
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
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
        val density = LocalDensity.current
        val space = maxWidth / density.fontScale
        val columns = when {
            space >= 440.dp || offline && space >= 300.dp -> tabs.size
            !offline && space >= 275.dp -> 3
            else -> 2
        }
        val style = LocalTextStyle.current.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold)
        val meter = rememberTextMeasurer(cacheSize = tabs.size)
        // Preserve the familiar grouping while it fits. At large type give Transfers its own
        // line, keeping the same four library tabs together without splitting any label.
        val required = tabs.associateWith { tab ->
            with(density) {
                maxOf(48.dp.roundToPx(), meter.measure(tab.label, style, softWrap = false).size.width + 8.dp.roundToPx())
            }
        }
        fun tabWeight(tab: DownloadView, count: Int): Float = when {
            count < 3 -> 1f
            tab == DownloadView.SAVES -> 1.75f
            tab == DownloadView.SONGS -> 1.22f
            else -> 1f
        }
        fun fits(group: List<DownloadView>): Boolean {
            val weights = group.map { tabWeight(it, group.size) }
            val unit = constraints.maxWidth / weights.sum()
            return group.indices.all { unit * weights[it] >= required.getValue(group[it]) }
        }
        val normal = tabs.chunked(columns)
        val pairs = if (offline) tabs.chunked(2) else listOf(tabs.take(1)) + tabs.drop(1).chunked(2)
        val rows = if (normal.all(::fits)) normal else pairs.flatMap { group ->
            if (fits(group)) listOf(group) else group.chunked(1)
        }
        Column {
            rows.forEach { group ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                    group.forEach { option ->
                        val selected = view == option
                        Column(Modifier.weight(tabWeight(option, group.size)).selectable(selected, role = Role.Tab) { onChange(option) }
                            .heightIn(min = 48.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom) {
                            Text(option.label, style = style, textAlign = TextAlign.Center,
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
internal fun DownloadScreen(modifier: Modifier, offlineVisit: Boolean, enterLocal: () -> Unit) {
    val actions = LocalDownloads.current ?: return
    val state = actions.state
    val inventory = state.inventory
    var view by rememberSaveable {
        mutableStateOf(if (offlineVisit) DownloadView.ALBUMS else DownloadView.SAVES)
    }
    var filter by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by remember(actions.owner) { mutableStateOf<RemovalPlan?>(null) }
    var picking by remember(actions.owner) { mutableStateOf(false) }
    var order by rememberSaveable(view, actions.owner) { mutableStateOf(view.orders().first()) }
    var stage by rememberSaveable(view, actions.owner) { mutableStateOf(DeviceFilter.ALL) }
    val library = remember(inventory) { inventory?.let(::DeviceLibrary) }
    val rows = remember(library, view, filter, order, stage) {
        library?.rows(view, filter).orEmpty().arrange(view, order, stage)
    }
    val target = removing
    if (target != null) ConfirmRemoval(target, actions, { removing = null }) {
        removing = null
        picking = false
    }
    if (picking && library != null && inventory != null) {
        RemoveSelections(modifier, library, inventory, actions, { picking = false }, { removing = it })
        return
    }
    val list = rememberLazyListState()
    val scroll = rememberCoroutineScope()
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(horizontal = 16.dp)) {
            if (state.scheduled) TransferStrip(actions)
            if (state.preparingList != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Preparando ${state.preparingList}…", Modifier.weight(1f), fontSize = 14.sp)
                    TextButton(onClick = actions.controller::cancelSelection) { Text("Cancelar") }
                }
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            LazyColumn(Modifier.fillMaxSize(), state = list,
                contentPadding = PaddingValues(top = 14.dp, bottom = 28.dp)) {
                item {
                    Eyebrow("EN ESTE DISPOSITIVO")
                    if (inventory != null) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(songCount(inventory.ready) + " · " + shortSize(inventory.bytes).replace(' ', '\u00a0'),
                                fontSize = 22.sp,
                                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).padding(top = 4.dp, bottom = 6.dp))
                            if (inventory.selections.isNotEmpty()) DeviceTools(view, order, stage, { picking = true }) { key, phase ->
                                order = key
                                stage = phase
                                scroll.launch { list.scrollToItem(0) }
                            }
                        }
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = enterLocal) { Text("Escuchar sin conexión") }
                        TextButton(enabled = !state.busy && !state.scheduled, onClick = actions.controller::verify) {
                            Text("Verificar")
                        }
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
                                expanded == row.id, play, remove = { removing = inventory.removal(setOf(it.info.key)) })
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
}

@Composable
internal fun DownloadRow(row: LocalRow, view: DownloadView, actions: DownloadActions, expand: (() -> Unit)?, expanded: Boolean,
    play: ((Int) -> Unit)?, remove: (LocalSelection) -> Unit) {
    val plan = row.saved?.takeIf { view == DownloadView.SAVES }
    val ready = row.tracks.count { it.ready }
    val complete = row.tracks.isNotEmpty() && ready == (row.total ?: row.tracks.size)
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
                DownloadView.SONGS, DownloadView.PLAYLISTS -> Modifier
            }
            Text(row.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = titleLink.heightIn(min = if (titleLink === Modifier) 24.dp else 48.dp).wrapContentHeight(Alignment.Bottom))
            val song = row.tracks.singleOrNull()?.takeIf {
                view == DownloadView.SONGS || plan?.info?.key?.startsWith("track:") == true
            }
            if (song != null) {
                TrackLinks(song)
                if (view == DownloadView.SONGS) {
                    val inventory = actions.state.inventory
                    val keptBy = remember(inventory, song.ref) { inventory?.keptBy?.get(song.ref) }
                    if (!keptBy.isNullOrEmpty()) Text("Guardada en " + keptBy.joinToString(", "),
                        fontSize = 13.sp, color = Muted)
                }
            }
            else if (album != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (row.subtitle.isNotBlank()) {
                        val credit = Modifier.musicLink(MusicEntity.ARTIST, plan.info.albumArtistId)
                        Text(row.subtitle, color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).then(credit).heightIn(min = 48.dp).wrapContentHeight(Alignment.Top))
                        Text(" · ", color = Muted, fontSize = 13.sp, modifier = Modifier.align(Alignment.Top))
                    }
                    Text("$ready/${row.tracks.size}", color = Muted, fontSize = 13.sp, modifier = Modifier.align(Alignment.Top))
                }
            } else if (plan != null && SavePlan.snapshot(plan.info.key))
                Text("$ready/${row.tracks.size} guardadas", color = Muted, fontSize = 13.sp)
            else Text(row.subtitle, color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
