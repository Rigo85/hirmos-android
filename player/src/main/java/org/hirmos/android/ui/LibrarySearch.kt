package org.hirmos.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.*

@Composable
internal fun LibrarySearch(query: String, change: (String) -> Unit, enabled: Boolean, submit: (String) -> Unit) {
    val focus = LocalFocusManager.current
    val allowed = enabled && query.isNotBlank() && query.length <= 200
    val search = {
        if (allowed) {
            focus.clearFocus()
            submit(query.trim())
        }
    }
    OutlinedTextField(value = query, onValueChange = { if (it.length <= 200) change(it) },
        label = { Text("Artistas, álbumes o canciones", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { search() }),
        trailingIcon = { TextButton(onClick = search, enabled = allowed) { Text("Buscar") } })
}

@Composable
internal fun LibraryAlbum(row: RemoteAlbum, available: Boolean, open: () -> Unit) {
    Surface(color = SurfaceColor, shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().clickable(enabled = available, onClick = open)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            AlbumArtwork(Modifier.size(56.dp))
            Column(Modifier.weight(1f)) {
                Text(row.name, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(row.artist, color = Muted, fontSize = 13.sp)
                Text(songCount(row.songCount) + (row.year?.let { " · $it" } ?: ""), color = Muted, fontSize = 12.sp)
            }
        }
    }
}

internal fun songCount(count: Int) = if (count == 1) "1 canción" else "$count canciones"

internal fun LazyListScope.searchResults(results: LibraryResults, available: Boolean, canPlay: Boolean,
    repository: OnlineRepository, play: (RemoteTrack) -> Unit) {
    val page = results.page
    item {
        Text(results.artist?.name ?: "Resultados para «${results.term}»", fontSize = 21.sp,
            fontWeight = FontWeight.Bold, lineHeight = 27.sp)
    }
    if (page.empty) item {
        Text(if (results.artist == null) "No hay resultados. Prueba con otro nombre."
            else "Este artista no tiene canciones en la biblioteca.", color = Muted)
    }
    if (page.tracks.isNotEmpty()) {
        item { Eyebrow("CANCIONES") }
        items(page.tracks, key = { "track:${it.id}" }) { track ->
            val album = track.albumId
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { play(track) }, enabled = canPlay) {
                    Icon(PlayIcon, if (album != null) "Reproducir desde ${track.title}" else "Reproducir ${track.title}")
                }
                val link = if (album == null) Modifier else Modifier.clickable(
                    enabled = available, onClickLabel = "Abrir en el álbum") { repository.openAlbum(album, track.id) }
                Column(Modifier.weight(1f).then(link).heightIn(min = 52.dp).padding(start = 6.dp, end = 8.dp),
                    verticalArrangement = Arrangement.Center) {
                    Text(track.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(track.artist, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (track.album.isNotBlank()) Text(track.album, color = if (album == null) Muted else Amber,
                        fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text(time(track.durationMs), fontSize = 12.sp, color = Muted)
            }
            HorizontalDivider(color = Line, modifier = Modifier.padding(top = 10.dp))
        }
    }
    if (page.artists.isNotEmpty()) {
        item { Eyebrow("ARTISTAS") }
        items(page.artists, key = { "artist:${it.id}" }) { artist ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = available) {
                repository.openArtist(artist)
            }, verticalAlignment = Alignment.CenterVertically) {
                Text(artist.name, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text("Ver canciones", color = Amber, fontSize = 13.sp)
            }
        }
    }
    if (page.albums.isNotEmpty()) {
        item { Eyebrow("ÁLBUMES") }
        items(page.albums, key = { "album:${it.id}" }) { album ->
            LibraryAlbum(album, available) { repository.openAlbum(album.id) }
        }
    }
    if (page.nextCursor != null) item {
        OutlinedButton(onClick = repository::moreResults, enabled = available) { Text("Más resultados") }
    }
}
