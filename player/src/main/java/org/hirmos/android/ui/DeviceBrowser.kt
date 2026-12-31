package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.*
import org.hirmos.android.downloads.SavePlan

@Composable
internal fun DeviceBar(state: OnlineState, device: DownloadActions, remaining: Long, savedHere: Boolean,
    pendingHere: Boolean, pin: (Boolean) -> Unit, browse: () -> Unit, online: () -> Unit) {
    val detail = state.detail
    val library = detail == null && state.destination in setOf(Destination.LIBRARY, Destination.FAVORITES, Destination.PLAYLISTS)
    val temporary = state.failure == OnlineFailure.Kind.NETWORK || state.failure == OnlineFailure.Kind.UNAVAILABLE
    val slow = state.reading && !device.browsingLocal
    if (device.network && !library && !device.browsingLocal && !temporary && !slow && remaining == 0L) return
    val link = device.link
    // Only the notice ages. No timer changes the selected page, filter or playback queue.
    val brief by produceState(true, device.network) {
        value = true
        if (!device.network) {
            kotlinx.coroutines.delay(5_000)
            value = false
        }
    }
    val count = device.state.inventory?.takeIf { it.owner == device.owner }?.ready
    FlowRow(Modifier.fillMaxWidth().background(SurfaceRaised).padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.padding(end = 8.dp, top = 4.dp, bottom = 4.dp)) {
            when {
                !device.network -> {
                    val notice = when {
                        device.browsingLocal -> device.offlineReason + " · En este dispositivo"
                        link.restoring || (brief && link.failure == null) -> "Reconectando…"
                        else -> device.offlineReason + " · Vista anterior"
                    }
                    Text(notice, fontSize = 13.sp, color = Amber)
                    if (!link.noRoute && link.failure != null && !link.restoring) {
                        val wait = retryCountdown(link.retryAt)
                        TextButton(onClick = device.checkServer, enabled = !link.checking && wait == 0L) {
                            Text(when {
                                link.checking -> "Comprobando…"
                                wait > 0 -> "Comprobar en $wait s"
                                else -> "Comprobar conexión"
                            })
                        }
                    }
                }
                library -> FilterChip(selected = state.deviceRoot, onClick = { pin(!state.deviceRoot) },
                    label = { Text("En este dispositivo", fontSize = 13.sp) })
                device.browsingLocal -> Text("En este dispositivo", color = Amber, fontSize = 13.sp)
                temporary -> Text("Sin respuesta de Hirmos", color = Muted, fontSize = 13.sp)
                slow -> Text("Consultando el catálogo…", color = Muted, fontSize = 13.sp)
            }
            if (device.browsingLocal && count != null)
                Text(songCount(count) + if (count == 1) " disponible" else " disponibles", color = Muted, fontSize = 12.sp)
            if (remaining > 0) Text("Catálogo disponible en $remaining s", color = Muted, fontSize = 12.sp)
        }
        when {
            !device.network && savedHere ->
                TextButton(onClick = browse) { Text("Ver lo guardado") }
            !device.network -> TextButton(onClick = device.open) { Text("Ver descargas") }
            slow && pendingHere -> TextButton(onClick = browse) { Text("Ver lo guardado") }
            device.browsingLocal && device.network && remaining == 0L ->
                TextButton(enabled = !state.busy, onClick = online) {
                    Text(if (detail is Detail.Saved) "Ver ficha online" else "Ver catálogo online")
                }
            (slow || temporary) && !device.browsingLocal && (detail == null || pendingHere) ->
                TextButton(onClick = browse) { Text("Ver lo guardado") }
            else -> TextButton(onClick = device.open) { Text("Ver descargas") }
        }
    }
}

@Composable
internal fun DeviceBrowser(state: OnlineState, actions: CatalogActions, device: DownloadActions, modifier: Modifier) {
    val inventory = device.state.inventory?.takeIf { it.owner == device.owner }
    val library = remember(inventory) { inventory?.let(::DeviceLibrary) }
    val home = state.destination == Destination.HOME
    val search = state.destination == Destination.SEARCH
    val favorites = state.destination == Destination.FAVORITES
    var expandedPlaylist by rememberSaveable(device.owner) { mutableStateOf<String?>(null) }
    val term = if (search) state.searchTerm else ""
    var withAlbums by rememberSaveable { mutableStateOf(false) }
    val albums = remember(library, term) { library?.rows(DownloadView.ALBUMS, term).orEmpty() }
    val artists = remember(library, term, search, withAlbums) {
        val all = library?.rows(DownloadView.ARTISTS, term).orEmpty()
        if (search || !withAlbums) all else all.filter { it.albums.isNotEmpty() }
    }
    val songs = remember(library, term) { library?.rows(DownloadView.SONGS, term).orEmpty() }
    val stats = inventory?.let { LibraryStats(albums.size, artists.size, songs.size, 0) }
    val list = key(term, withAlbums) { rememberLazyListState() }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize(), state = list,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
            if (state.destination == Destination.PLAYLISTS) {
                item { CatalogTitle("EN ESTE DISPOSITIVO", "Playlists") }
                val copies = library?.rows(DownloadView.PLAYLISTS, "").orEmpty().filter { SavePlan.personal(it.id) }
                if (copies.isEmpty()) item {
                    if (device.state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else Text("Descarga una playlist cuando tengas conexión para escucharla aquí.", color = Muted)
                }
                if (inventory != null) {
                    item { RemoteWarning(device) }
                    for (row in copies) {
                        val copy = row.playable(DownloadView.PLAYLISTS, device.owner) ?: continue
                        val expanded = expandedPlaylist == row.id
                        val play: (Int) -> Unit = { device.playOffline(inventory, copy.tracks, it, copy.group) }
                        item(key = row.id) {
                            DownloadRow(row, DownloadView.PLAYLISTS, device,
                                { expandedPlaylist = if (expanded) null else row.id }, expanded, play, remove = {})
                        }
                        if (expanded) itemsIndexed(copy.tracks, key = { _, track -> row.id + ":" + track.ref }) { i, track ->
                            LocalSong(track, false, false, device.playLabel) { play(i) }
                        }
                    }
                }
                return@LazyColumn
            } else if (favorites) {
                item { CatalogTitle("EN ESTE DISPOSITIVO", "Favoritos") }
                val row = library?.rows(DownloadView.PLAYLISTS, "")?.firstOrNull { it.id == SavePlan.FAVORITES }
                val copy = row?.playable(DownloadView.PLAYLISTS, device.owner)
                if (inventory == null || copy == null) item {
                    if (device.state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else Text("No hay una copia de Favoritos disponible. Descárgala cuando tengas conexión.", color = Muted)
                } else {
                    item {
                        Text(row.subtitle, color = Muted, fontSize = 14.sp)
                        RemoteWarning(device)
                        TextButton(onClick = { device.playOffline(inventory, copy.tracks, 0, copy.group) }) {
                            Icon(PlayIcon, null)
                            Text(device.playLabel)
                        }
                    }
                    itemsIndexed(copy.tracks, key = { _, song -> song.ref }) { index, song ->
                        LocalSong(song, false, false, device.playLabel) {
                            device.playOffline(inventory, copy.tracks, index, copy.group)
                        }
                    }
                }
                return@LazyColumn
            } else if (home) {
                actions.playback.current?.let { item { NowCard(it, actions) } }
                item {
                    SectionTitle("Música guardada", "EN ESTE DISPOSITIVO")
                    if (device.link.failure != null || device.network && actions.playback.lastPosition == null)
                        TextButton(onClick = device.open) { Text("Ver descargas") }
                }
            } else if (search) {
                item {
                    CatalogTitle("EN ESTE DISPOSITIVO",
                        if (term.isBlank()) "Busca en tus descargas" else "Resultados para «$term»")
                }
                if (term.isBlank()) return@LazyColumn
            } else {
                item { CatalogTitle("EN ESTE DISPOSITIVO", "Tu biblioteca") }
                item { LibraryTabs(state, stats, state.canNavigate, actions.repository, device = true) }
                if (state.section == LibrarySection.ARTISTS) item {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(withAlbums,
                        role = Role.Checkbox, onValueChange = { withAlbums = it }),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(withAlbums, null)
                        Text("Solo artistas con álbumes", fontSize = 14.sp, modifier = Modifier.padding(start = 10.dp))
                    }
                }
            }
            if (inventory == null) {
                item {
                    if (device.state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else Text("No pudimos leer tus descargas.", color = Muted)
                }
                return@LazyColumn
            }
            if (!home && !search && state.section == LibrarySection.GENRES) {
                item { Text("Los géneros están en el catálogo online.", color = Muted) }
                return@LazyColumn
            }
            val showAlbums = home || search || state.section == LibrarySection.ALBUMS
            val showArtists = search || !home && state.section == LibrarySection.ARTISTS
            val showSongs = search || !home && state.section == LibrarySection.TRACKS
            if (showAlbums && albums.isNotEmpty()) {
                if (search) item { SectionTitle("Álbumes") }
                storedGroups(albums, MusicEntity.ALBUM, actions)
            }
            if (showArtists && artists.isNotEmpty()) {
                if (search) item { SectionTitle("Artistas") }
                storedGroups(artists, MusicEntity.ARTIST, actions)
            }
            if (showSongs && songs.isNotEmpty()) {
                item {
                    if (search) SectionTitle("Canciones")
                    RemoteWarning(device)
                }
                items(songs, key = { "song:" + it.id }) { row ->
                    val song = row.tracks.single()
                    LocalSong(song, false, false, device.playLabel) { device.playCopy(song) }
                }
            }
            if (!(showAlbums && albums.isNotEmpty() || showArtists && artists.isNotEmpty() ||
                    showSongs && songs.isNotEmpty())) item {
                Text(if (inventory.ready == 0) "Todavía no tienes canciones descargadas."
                    else "Sin resultados en este dispositivo.", color = Muted)
            }
        }
    }
}

private fun LazyListScope.storedGroups(rows: List<LocalRow>, kind: MusicEntity,
    actions: CatalogActions) {
    items(rows, key = { kind.name + ":" + it.id }) { row ->
        StoredRow(row, {
            val id = row.reference
            if (id != null) actions.navigation.open(kind, id)
            else actions.repository.navigate(Destination.LIBRARY, LibrarySection.TRACKS, device = true)
        })
    }
}
