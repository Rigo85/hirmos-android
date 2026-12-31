package org.hirmos.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.*

@Composable
internal fun CatalogBody(state: OnlineState, repository: OnlineRepository, stats: LibraryStats?,
    playing: CatalogPlayback, controls: CatalogControls, available: Boolean, remaining: Long, modifier: Modifier,
    saved: Boolean, enterLocal: () -> Unit) {
    val lists = LibrarySection.entries.associateWith { section ->
        key(section, section == LibrarySection.ARTISTS && state.withAlbums) { rememberLazyListState() }
    }
    val home = rememberLazyListState()
    val favorites = rememberLazyListState()
    val playlists = rememberLazyListState()
    val results = key(state.searchTerm) { rememberLazyListState() }
    val details = state.history.map { detail ->
        key(detail.key) {
            val index = if (detail is Detail.Album) detail.focus?.let { detail.album.startIndex(it) } else null
            // One album heading row precedes its tracks.
            rememberLazyListState(initialFirstVisibleItemIndex = if (index == null || index < 2) 0 else index + 1) to remember { ArtistSections() }
        }
    }
    val list = details.lastOrNull()?.first ?: when (state.destination) {
        Destination.LIBRARY -> lists.getValue(state.section)
        Destination.HOME -> home
        Destination.FAVORITES -> favorites
        Destination.PLAYLISTS -> playlists
        Destination.SEARCH -> results
    }
    LaunchedEffect(state.message) {
        if (state.message != null && state.failure != OnlineFailure.Kind.NETWORK &&
            state.failure != OnlineFailure.Kind.UNAVAILABLE) list.scrollToItem(0)
    }
    val navigation = LocalMusicNavigation.current
    val actions = remember(available, playing, controls, repository, navigation) {
        CatalogActions(repository, available, playing, controls, navigation)
    }
    val downloads = rememberSaveableStateHolder()
    val device = LocalDownloads.current
    if (saved) {
        // Restoring the online transfers tab must not hide the albums on a later offline visit.
        // Keep this visit stable, including its filter, if the network changes while it is open.
        val offlineVisit = rememberSaveable { device?.network == false }
        downloads.SaveableStateProvider(if (offlineVisit) "downloads:local" else "downloads") {
            DownloadScreen(modifier, offlineVisit, enterLocal)
        }
        return
    }
    val detail = state.detail
    if (detail is Detail.Playlist) {
        key(detail.key) { PlaylistDetail(detail.page, state, actions, list, modifier) }
        return
    }
    val link = detail as? Detail.Saved
    if (device != null && link != null) {
        key(link.key) { SavedDetail(link, device, modifier, list) }
        return
    }
    if (device?.browsingLocal == true && detail == null) {
        val key = if (state.destination == Destination.LIBRARY) state.section.name else state.destination.name
        downloads.SaveableStateProvider("local:$key") { DeviceBrowser(state, actions, device, modifier) }
        return
    }
    BoxWithConstraints(modifier, contentAlignment = Alignment.TopCenter) {
        val width = maxWidth.coerceAtMost(1100.dp)
        val fontScale = LocalDensity.current.fontScale
        val horizontal = if (width >= 600.dp) 30.dp else 16.dp
        val columns = ((width - horizontal * 2 + 14.dp) / (150.dp * fontScale.coerceIn(1f, 1.2f))).toInt().coerceIn(2, 5)
        LazyColumn(Modifier.width(width).fillMaxHeight(), state = list,
            contentPadding = PaddingValues(start = horizontal, end = horizontal, top = 18.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(CatalogItemSpacing)) {
            if (state.message != null) item {
                Surface(color = SurfaceRaised, shape = MaterialTheme.shapes.medium) {
                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Text(state.message, fontSize = 14.sp)
                        if (remaining > 0) Text("Disponible en $remaining s", color = Amber)
                        if (!state.loaded) TextButton(onClick = { repository.loadPage() }, enabled = available) { Text("Reintentar") }
                    }
                }
            }
            when (val detail = state.detail) {
                is Detail.Saved, is Detail.Playlist -> Unit
                is Detail.Album -> albumDetail(detail, actions)
                is Detail.Artist -> artistDetail(detail, actions, columns, details.last().second)
                is Detail.Recent -> recentPage(detail, actions)
                is Detail.Listening -> habitsPage(detail, actions, columns)
                is Detail.Year -> {
                    item { CatalogTitle("BIBLIOTECA", "Álbumes de " + detail.year) }
                    if (detail.page.albums.isEmpty()) item { Text("No hay álbumes de este año.", color = Muted) }
                    albumGrid(detail.page.albums, actions, columns)
                    if (detail.page.nextCursor != null) item {
                        MoreButton("Cargar más álbumes", actions.enabled) { repository.openAlbumYear(more = true) }
                    }
                }
                is Detail.Style -> {
                    item { CatalogTitle("GÉNERO", detail.genre.name) }
                    if (detail.genre.albums.isNotEmpty()) {
                        item { SectionTitle("Álbumes") }
                        albumGrid(detail.genre.albums, actions, columns)
                    }
                    if (detail.genre.tracks.isNotEmpty()) {
                        item { SectionTitle("Canciones") }
                        trackList(detail.genre.tracks, actions, "genre", source = detail.key to SongSection.GENRE)
                    }
                    if (detail.genre.albums.isEmpty() && detail.genre.tracks.isEmpty())
                        item { Text("No hay música de este género en tu biblioteca.", color = Muted) }
                }
                null -> when (state.destination) {
                    Destination.HOME -> homePage(state, actions, columns)
                    Destination.FAVORITES -> favoritePage(state, actions)
                    Destination.PLAYLISTS -> playlistIndex(state, actions)
                    Destination.SEARCH -> if (state.results == null || state.results.term != state.searchTerm) item {
                        CatalogTitle("BUSCAR", "Encuentra tu música")
                        Text("Busca un artista, un álbum o una canción en la barra superior.", color = Muted)
                    } else searchResults(state.results, actions, columns)
                    Destination.LIBRARY -> {
                        item {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                itemVerticalAlignment = Alignment.CenterVertically) {
                                CatalogTitle("TU COLECCIÓN", "Tu biblioteca")
                                TextButton(enabled = state.canNavigate, onClick = {
                                    repository.navigate(Destination.PLAYLISTS, device = device?.network == false)
                                }) {
                                    Icon(PlaylistIcon, null, Modifier.size(20.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Playlists")
                                }
                            }
                        }
                        item { LibraryTabs(state, stats, state.canNavigate, repository) }
                        libraryPage(state, actions, columns)
                    }
                }
            }
        }
    }
}

@Composable
internal fun LibraryTabs(state: OnlineState, stats: LibraryStats?, available: Boolean, repository: OnlineRepository,
    device: Boolean = false) {
    val openLocal = device || LocalDownloads.current?.network == false
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val columns = if (maxWidth / scale < 286.dp) 2 else 4
        val compact = maxWidth / scale / columns < 85.dp
        val showCounts = stats != null || (!device && state.withAlbums && state.artists != null)
        Column {
            LibrarySection.entries.chunked(columns).forEach { sections ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                    for (section in sections) {
                        val (label, count) = when (section) {
                            LibrarySection.ALBUMS -> "Álbumes" to stats?.albums
                            LibrarySection.ARTISTS -> "Artistas" to if (!device && state.withAlbums) state.artists?.total else stats?.artists
                            LibrarySection.TRACKS -> "Canciones" to stats?.tracks
                            LibrarySection.GENRES -> "Géneros" to stats?.genres?.takeUnless { device }
                        }
                        val active = section == state.section
                        Column(Modifier.weight(1f).heightIn(min = 48.dp)
                            .selectable(active, available, role = Role.Tab) { repository.navigate(Destination.LIBRARY, section, openLocal) },
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Bottom) {
                            Text(label, fontWeight = FontWeight.Bold, fontSize = if (compact) 13.sp else 15.sp,
                                lineHeight = 19.sp, color = if (active) Amber else Muted)
                            if (showCounts) {
                                // Keep a count line under every label. Offline genres are unavailable, not zero.
                                val onlineOnly = device && section == LibrarySection.GENRES
                                Text(count?.toString() ?: if (onlineOnly) "—" else "",
                                    modifier = if (onlineOnly) Modifier.clearAndSetSemantics {
                                        contentDescription = "Solo en línea"
                                    } else Modifier,
                                    color = Muted, fontSize = 11.sp, lineHeight = 15.sp)
                            }
                            Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(2.dp).background(if (active) Amber else Line))
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.libraryPage(state: OnlineState, actions: CatalogActions, columns: Int) {
    val repository = actions.repository
    fun more(label: String) {
        item { MoreButton(label, actions.enabled) { repository.loadPage(more = true) } }
    }
    when (state.section) {
        LibrarySection.ALBUMS -> {
            if (state.libraryLoaded && state.albums.isEmpty()) item { Text("Todavía no hay álbumes disponibles.", color = Muted) }
            albumGrid(state.albums, actions, columns)
            if (state.nextCursor != null) more("Cargar más álbumes")
        }
        LibrarySection.ARTISTS -> {
            item {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(state.withAlbums,
                    enabled = actions.enabled, role = Role.Checkbox, onValueChange = { repository.loadPage(filter = it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(state.withAlbums, null, enabled = actions.enabled)
                    Text("Solo artistas con álbumes", fontSize = 14.sp, modifier = Modifier.padding(start = 10.dp))
                }
            }
            val page = state.artists ?: return
            if (page.artists.isEmpty()) item { Text("No hay artistas para esta selección.", color = Muted) }
            artistGrid(page.artists, actions, columns)
            if (page.nextCursor != null) more("Cargar más artistas")
        }
        LibrarySection.TRACKS -> {
            val page = state.songs ?: return
            if (page.tracks.isEmpty()) item { Text("Todavía no hay canciones.", color = Muted) }
            trackList(page.tracks, actions, "library")
            if (page.nextCursor != null) more("Cargar más canciones")
        }
        LibrarySection.GENRES -> {
            val genres = state.genres ?: return
            if (genres.isEmpty()) item { Text("Todavía no hay géneros.", color = Muted) }
            grid(genres, columns, "genres") { genre ->
                Column(Modifier.fillMaxWidth().background(SurfaceRaised, RoundedCornerShape(14.dp))
                    .clickable(enabled = actions.enabled) { repository.openGenre(genre) }.padding(14.dp)) {
                    Text(genre.name, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(albumCount(genre.albumCount), color = Amber, fontSize = 12.sp)
                    Text(songCount(genre.songCount), color = Muted, fontSize = 12.sp)
                }
            }
        }
    }
}
