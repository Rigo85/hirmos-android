package org.hirmos.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.*

internal fun songCount(count: Int) = if (count == 1) "1 canción" else "$count canciones"
internal fun albumCount(count: Int) = if (count == 1) "1 álbum" else "$count álbumes"

internal data class CatalogPlayback(val track: String?, val playing: Boolean, val canPlay: Boolean,
    val current: RemoteTrack?, val transfer: String?, val showToggle: Boolean, val canToggle: Boolean,
    val lastPosition: Long? = null, val playlistItem: String? = null, val queue: QueueToSave? = null,
    val stopped: Boolean = false, val supportsPlayNow: Boolean = false)
internal class CatalogControls(val play: (RemoteTrack) -> Unit, val album: (String, Boolean) -> Unit,
    val favorites: (String?, Boolean) -> Unit,
    val playlist: (PlaylistSelection) -> Unit,
    val list: (SongChoice) -> Unit, val single: (String) -> Unit, val toggle: (Boolean) -> Unit, val claim: () -> Unit,
    val openPlayer: () -> Unit, val search: (String) -> Unit)
internal class CatalogActions(val repository: OnlineRepository, val enabled: Boolean,
    val playback: CatalogPlayback, val controls: CatalogControls, val navigation: MusicNavigation)

@Composable
internal fun CatalogTitle(label: String, name: String) {
    Column(Modifier.padding(top = 6.dp, bottom = 8.dp)) {
        Eyebrow(label)
        Text(name, fontWeight = FontWeight.Bold, fontSize = 32.sp, lineHeight = 36.sp, letterSpacing = (-1).sp,
            modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
internal fun SectionTitle(title: String, kicker: String? = null) {
    Column(Modifier.padding(top = 18.dp, bottom = 2.dp)) {
        if (kicker != null) Eyebrow(kicker)
        Text(title, fontSize = 23.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.5).sp)
    }
}

internal fun LazyListScope.searchResults(results: LibraryResults, actions: CatalogActions, columns: Int) {
    val page = results.page
    item { CatalogTitle("BUSCAR", "Resultados para «${results.term}»") }
    if (page.empty) item { Text("No hay resultados. Prueba con otro nombre.", color = Muted) }
    if (page.artists.isNotEmpty()) {
        item { SectionTitle("Artistas") }
        artistGrid(page.artists, actions, columns)
    }
    if (page.albums.isNotEmpty()) {
        item { SectionTitle("Álbumes") }
        albumGrid(page.albums, actions, columns)
    }
    if (page.tracks.isNotEmpty()) {
        item { SectionTitle("Canciones") }
        trackList(page.tracks, actions, "results")
    }
    if (page.nextCursor != null) item {
        MoreButton("Más resultados", actions.enabled, actions.repository::moreResults)
    }
}

@Composable
internal fun MoreButton(label: String, enabled: Boolean, click: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
        OutlinedButton(onClick = click, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
    }
}

internal enum class SongIntent(val description: String) {
    PAUSE("Pausar"), RESUME("Reanudar"), INSPECT("Abrir reproductor"), PREVIEW("Ver descarga de"), SELECT("Reproducir")
}

/** Exact library references only. A collection header can still start a new context explicitly. */
internal fun CatalogPlayback.intent(ref: String, preview: Boolean): SongIntent = when {
    !stopped && track == ref && playing && canToggle -> SongIntent.PAUSE
    preview -> SongIntent.PREVIEW
    stopped || track != ref -> SongIntent.SELECT
    canToggle -> SongIntent.RESUME
    else -> SongIntent.INSPECT
}

private val SongIntent.symbol get() = when (this) {
    SongIntent.PAUSE -> PauseIcon
    SongIntent.PREVIEW -> SavedIcon
    SongIntent.INSPECT -> ExpandIcon
    else -> PlayIcon
}

internal class SongAction(val intent: SongIntent, val enabled: Boolean, val run: () -> Unit) {
    val icon get() = intent.symbol
    val label get() = intent.description
}

@Composable
internal fun CatalogActions.songAction(track: RemoteTrack, album: String? = track.albumId,
    selectable: Boolean = true, select: () -> Unit): SongAction {
    val device = LocalDownloads.current
    val preview = album != null && device != null && (device.browsingLocal || !device.network)
    val intent = playback.intent(track.id, preview)
    return when (intent) {
        SongIntent.PAUSE, SongIntent.RESUME -> SongAction(intent, true) { controls.toggle(intent == SongIntent.PAUSE) }
        SongIntent.INSPECT -> SongAction(intent, true, controls.openPlayer)
        SongIntent.PREVIEW -> SongAction(intent, navigation.enabled) { navigation.album(requireNotNull(album), track.id) }
        SongIntent.SELECT -> SongAction(intent, selectable && playback.canPlay, select)
    }
}

internal fun LazyListScope.trackList(tracks: List<RemoteTrack>, actions: CatalogActions, section: String,
    albumId: String? = null, focus: String? = null, source: Pair<Long, SongSection>? = null,
    limit: Int = tracks.size, metrics: List<ListeningTotals>? = null) {
    val visible = tracks.subList(0, limit.coerceAtMost(tracks.size))
    itemsIndexed(visible, key = { i, track -> "$section:$i:${track.id}" }, contentType = { _, _ -> "track" }) { index, track ->
        val current = actions.playback.track == track.id
        val focused = track.id == focus
        val album = albumId ?: track.albumId
        val onAlbum = albumId != null
        val numbered = source?.second == SongSection.POPULAR || source?.second == SongSection.RECENT || metrics != null
        val action = actions.songAction(track, album) {
            when {
                onAlbum -> actions.controls.play(track.copy(albumId = albumId))
                section == "favorites" -> actions.controls.favorites(track.id, false)
                source != null -> actions.controls.list(SongChoice(source.first, source.second, index, track.id, tracks.size))
                section == "results" && actions.playback.supportsPlayNow -> actions.controls.search(track.id)
                section == "results" -> actions.controls.play(track)
                else -> actions.controls.single(track.id)
            }
        }
        val play = action.run
        val enabled = action.enabled
        val label = when {
            action.intent != SongIntent.SELECT || section != "results" -> action.label
            actions.playback.supportsPlayNow -> "Reproducir ahora"
            album != null -> "Reproducir desde"
            else -> action.label
        }
        val link = Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = play)
        SongRow(track.title, time(track.durationMs), current || focused, titleAction = link,
            modifier = Modifier.background(if (focused) MaterialTheme.colorScheme.primaryContainer else Background,
                RoundedCornerShape(8.dp)),
            position = if (onAlbum || numbered) index + 1 else null, total = tracks.size, ranked = numbered,
            leading = {
                if (!onAlbum) TrackPlayCover(track, label, enabled, current, play, action.icon)
                else IconButton(onClick = play, enabled = enabled) {
                    Icon(action.icon, "$label ${track.title}", tint = if (current) Amber else Muted)
                }
            },
            credits = { TrackLinks(track, showAlbum = !onAlbum) },
            trailing = { SongOptions(track, inFavorites = section == "favorites") },
            details = {
                metrics?.getOrNull(index)?.let { Text(it.summary(), color = Amber, fontSize = 12.sp, lineHeight = 17.sp) }
                track.versionLabel?.let { Text(it, color = Amber, fontSize = 12.sp, lineHeight = 17.sp) }
            })
        SongDivider(CatalogItemSpacing)
    }
}

@Composable
internal fun TrackNumber(position: Int, total: Int, ranked: Boolean, current: Boolean) {
    // Size the column for the entire list, even while only the first few rows are shown.
    val style = LocalTextStyle.current.copy(fontSize = 12.sp, fontFeatureSettings = "tnum")
    val digits = total.toString().length
    val measurer = rememberTextMeasurer(cacheSize = 1)
    val numberWidth = measurer.measure("0".repeat(digits), style, softWrap = false).size.width
    val gap = if (ranked) 4.dp else 0.dp
    val column = maxOf(18.dp, with(LocalDensity.current) { numberWidth.toDp() } + gap)
    Text(position.toString(), modifier = Modifier.widthIn(min = column).padding(end = gap),
        style = style, color = if (current) Amber else Muted, textAlign = TextAlign.End,
        maxLines = 1, softWrap = false)
}

@Composable
internal fun TrackPlayCover(track: RemoteTrack, label: String, enabled: Boolean, current: Boolean, play: () -> Unit,
    symbol: androidx.compose.ui.graphics.vector.ImageVector = PlayIcon) {
    Box(Modifier.size(48.dp).clickable(enabled = enabled, role = Role.Button, onClick = play),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            CatalogArtwork(track.cover, track.title, Modifier.fillMaxSize(), pixels = 128, showInitials = false)
            Icon(symbol, "$label ${track.title}",
                tint = when { !enabled -> Muted; current -> Amber; else -> Color.White },
                modifier = Modifier.background(Color.Black.copy(alpha = .66f), RoundedCornerShape(50)))
        }
    }
}

internal fun LazyListScope.albumGrid(albums: List<RemoteAlbum>, actions: CatalogActions, columns: Int,
    prefix: String = "albums", showFacts: Boolean = true) {
    items((albums.size + columns - 1) / columns, key = { "$prefix:$it" }, contentType = { prefix }) { row ->
        val start = row * columns
        val cards = albums.subList(start, minOf(start + columns, albums.size))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val style = LocalTextStyle.current.copy(fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.Bold)
            val measurer = rememberTextMeasurer()
            val gap = with(LocalDensity.current) { 14.dp.roundToPx() }
            val cell = Constraints(maxWidth = ((constraints.maxWidth - gap * (columns - 1)) / columns).coerceAtLeast(1))
            val lines = if (cards.any { measurer.measure(it.name, style, constraints = cell, maxLines = 2).lineCount > 1 }) 2 else 1
            GridRow(cards, columns) { album -> AlbumCard(album, actions, style, lines, showFacts) }
        }
    }
}

@Composable
private fun AlbumCard(album: RemoteAlbum, actions: CatalogActions, style: TextStyle,
    lines: Int, showFacts: Boolean) {
    val open = Modifier.clickable(enabled = actions.navigation.enabled, onClickLabel = "Abrir álbum") {
        actions.navigation.album(album.id)
    }
    // The cover, title and facts open the same album. A single target around
    // the artist link avoids a separate, expanded touch area for the year.
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp).then(open)) {
        CatalogArtwork(album.cover, album.name, Modifier.fillMaxWidth().aspectRatio(1f))
        Text(album.name, style = style, minLines = lines, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 9.dp))
        Text(album.artist, color = Muted, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().musicLink(MusicEntity.ARTIST, album.artistId)
                .heightIn(min = 48.dp).wrapContentHeight())
        if (showFacts) Text(listOfNotNull(album.year?.toString(), songCount(album.songCount)).joinToString(" · "), color = Muted,
            fontSize = 12.sp, lineHeight = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

internal fun LazyListScope.artistGrid(artists: List<ArtistCard>, actions: CatalogActions, columns: Int) {
    grid(artists, columns, "artists") { artist ->
        Column(Modifier.fillMaxWidth().clickable(enabled = actions.navigation.enabled, onClickLabel = "Abrir artista") {
            actions.navigation.open(MusicEntity.ARTIST, artist.id)
        }.padding(bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            CatalogArtwork(artist.cover, artist.name, Modifier.fillMaxWidth(.85f).aspectRatio(1f), artist = true)
            Text(artist.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 19.sp, maxLines = 2,
                textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
            Text(albumCount(artist.albumCount), color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

internal fun <T> LazyListScope.grid(values: List<T>, columns: Int, prefix: String, cell: @Composable (T) -> Unit) {
    items((values.size + columns - 1) / columns, key = { "$prefix:$it" }, contentType = { prefix }) { row ->
        val start = row * columns
        GridRow(values.subList(start, minOf(start + columns, values.size)), columns, cell)
    }
}

@Composable
private fun <T> GridRow(values: List<T>, columns: Int, cell: @Composable (T) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        repeat(columns) { i ->
            Box(Modifier.weight(1f)) { values.getOrNull(i)?.let { cell(it) } }
        }
    }
}
