package org.hirmos.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import org.hirmos.android.R
import java.util.Locale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.hirmos.android.network.*

@Composable
private fun DetailHeading(label: String, title: String, artwork: ArtworkRef?, artist: Boolean, description: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        val wide = maxWidth >= 520.dp
        val stack = !wide && LocalDensity.current.fontScale >= 1.3f
        val side = when {
            wide -> 180.dp
            stack -> 132.dp
            else -> (maxWidth * .34f).coerceAtMost(140.dp)
        }
        val copy = @Composable {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Eyebrow(label)
                Text(title, fontWeight = FontWeight.Bold, fontSize = if (wide) 32.sp else 22.sp,
                    lineHeight = if (wide) 36.sp else 26.sp, letterSpacing = (-.5).sp)
                description()
            }
        }
        if (stack) Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            CatalogArtwork(artwork, title, Modifier.size(side), artist)
            copy()
        } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            CatalogArtwork(artwork, title, Modifier.size(side), artist, if (wide) 640 else 320)
            copy()
        }
    }
}

@Composable
private fun GenreLabels(genres: List<String>, actions: CatalogActions, links: Map<String, String>? = null) {
    if (genres.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        genres.forEach { name ->
            val reference = if (links == null) name else links[name]
            val action = if (reference.isNullOrBlank()) Modifier else Modifier
                .clickable(enabled = actions.enabled, onClickLabel = "Abrir género") { actions.repository.openDetailGenre(reference) }
                .heightIn(min = 48.dp).wrapContentHeight()
            Text(name, color = Amber, fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium,
                modifier = action.background(Amber.copy(alpha = .09f), RoundedCornerShape(24.dp)).padding(horizontal = 9.dp, vertical = 3.dp))
        }
    }
}

internal val ShuffleIcon = outline("Shuffle") {
    moveTo(3f, 6f); lineTo(6f, 6f); lineTo(17f, 18f); lineTo(21f, 18f)
    moveTo(18f, 15f); lineTo(21f, 18f); lineTo(18f, 21f)
    moveTo(3f, 18f); lineTo(6f, 18f); lineTo(9f, 15f)
    moveTo(14f, 9f); lineTo(17f, 6f); lineTo(21f, 6f)
    moveTo(18f, 3f); lineTo(21f, 6f); lineTo(18f, 9f)
}

@Composable
private fun AlbumButtons(album: RemoteAlbum, actions: CatalogActions) {
    val enabled = actions.playback.canPlay && album.tracks.isNotEmpty()
    val shape = RoundedCornerShape(12.dp)
    val inner = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
    val play = @Composable { modifier: Modifier ->
        Button(onClick = { actions.controls.album(album.id, false) }, enabled = enabled, shape = shape,
            contentPadding = inner, modifier = modifier.heightIn(min = 48.dp)) {
            Icon(PlayIcon, null, Modifier.size(20.dp))
            Spacer(Modifier.width(4.dp))
            Text("Reproducir álbum", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
    val shuffle = @Composable { modifier: Modifier ->
        OutlinedButton(onClick = { actions.controls.album(album.id, true) }, enabled = enabled, shape = shape,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextColor), contentPadding = inner,
            modifier = modifier.heightIn(min = 48.dp)) {
            Icon(ShuffleIcon, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Aleatorio", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
    BoxWithConstraints(Modifier.padding(vertical = 16.dp).widthIn(max = 470.dp).fillMaxWidth()) {
        if (maxWidth / LocalDensity.current.fontScale < 281.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                play(Modifier.fillMaxWidth())
                shuffle(Modifier.fillMaxWidth())
            }
        } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            play(Modifier.weight(1.23f))
            shuffle(Modifier.weight(1f))
        }
    }
}

internal fun LazyListScope.albumDetail(detail: Detail.Album, actions: CatalogActions) {
    val album = detail.album
    item {
        DetailHeading("ÁLBUM", album.name, album.cover, false) {
            val link = Modifier.musicLink(MusicEntity.ARTIST, album.artistId).heightIn(min = 48.dp).wrapContentHeight()
            Text(album.artist, modifier = link, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                album.year?.takeIf { it in 1..9999 }?.let { year ->
                    Text(year.toString(), color = Muted, fontSize = 13.sp, lineHeight = 18.sp,
                        modifier = Modifier.clickable(enabled = actions.enabled, onClickLabel = "Ver álbumes de $year") {
                            actions.repository.openAlbumYear()
                        }.heightIn(min = 32.dp).wrapContentHeight())
                    Text(" · ", color = Muted, fontSize = 13.sp)
                }
                Text(songCount(album.songCount), color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
            }
            GenreLabels(album.genres, actions)
        }
        AlbumButtons(album, actions)
        AlbumDownload(album)
        HorizontalDivider(color = Line)
    }
    trackList(album.tracks, actions, "album", album.id, detail.focus)
}

internal class ArtistSections {
    var popular by mutableStateOf(false)
    var library by mutableStateOf(false)
}

internal fun LazyListScope.artistDetail(detail: Detail.Artist, actions: CatalogActions, columns: Int, sections: ArtistSections) {
    val info = detail.info
    val artist = info.artist
    item {
        DetailHeading("ARTISTA", artist.name, artist.cover, true) {
            Text(listOfNotNull(albumCount(artist.albumCount), info.songCount?.let(::songCount)).joinToString(" · "),
                fontSize = 13.sp, lineHeight = 18.sp, color = Muted)
            GenreLabels(info.genres, actions, info.genreLinks)
        }
    }
    if (info.popular.isNotEmpty()) {
        item { SectionTitle("Canciones populares") }
        trackList(info.popular, actions, "popular", source = detail.key to SongSection.POPULAR,
            limit = if (sections.popular) info.popular.size else 5)
        if (info.popular.size > 5) item {
            MoreButton(if (sections.popular) "Mostrar menos" else "Ver las ${info.popular.size} populares", true) {
                sections.popular = !sections.popular
            }
        }
    }
    if (info.biography != null) item {
        Column(Modifier.fillMaxWidth().padding(top = 14.dp).background(SurfaceColor, RoundedCornerShape(16.dp)).padding(18.dp)) {
            Eyebrow("ACERCA DE")
            Text(artist.name, fontWeight = FontWeight.Bold, fontSize = 19.sp, modifier = Modifier.padding(vertical = 8.dp))
            Text(info.biography, color = Muted, fontSize = 14.sp, lineHeight = 22.sp)
            info.translation?.let { translation ->
                val name = remember(translation.language) {
                    Locale.forLanguageTag(translation.language).getDisplayLanguage(Locale.forLanguageTag("es"))
                }
                Text("Traducción automática del $name", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
                CreditLink(Credit(translation.name, translation.link), translation.provider == "google-translate")
            }
            if (info.externalUrl != null) CreditLink(Credit(if (info.translation != null) "Ver original" else "Más información", info.externalUrl))
        }
    }
    if (detail.songError != null || !detail.songs?.tracks.isNullOrEmpty()) {
        item { SectionTitle("Canciones en tu biblioteca") }
        val songs = detail.songs?.tracks.orEmpty()
        trackList(songs, actions, "songs", source = detail.key to SongSection.ARTIST,
            limit = if (sections.library) songs.size else 5)
        if (songs.size > 5) item {
            MoreButton(if (sections.library) "Mostrar menos" else "Ver más canciones", true) {
                sections.library = !sections.library
            }
        }
        if (detail.songError != null) item { Text(detail.songError, color = Muted) }
        if (detail.songError != null || detail.songs?.nextCursor != null && (sections.library || songs.size <= 5)) item {
            MoreButton(if (detail.songError != null) "Reintentar" else "Cargar más canciones",
                actions.enabled, actions.repository::moreArtistSongs)
        }
    }
    item { SectionTitle("Discografía") }
    if (info.albums.isEmpty()) item { Text("No hay álbumes atribuidos a este artista en tu biblioteca.", color = Muted) }
    else albumGrid(info.albums, actions, columns)
    if (info.related.isNotEmpty()) {
        item { SectionTitle("Artistas relacionados", "PARA SEGUIR EXPLORANDO") }
        artistGrid(info.related, actions, columns)
    }
    if (info.credits.isNotEmpty()) item {
        HorizontalDivider(color = Line)
        Column(Modifier.padding(top = 16.dp)) {
            Eyebrow("FUENTES Y CRÉDITOS")
            info.credits.forEach { CreditLink(it) }
        }
    }
}

@Composable
private fun CreditLink(credit: Credit, google: Boolean = false) {
    val link = remember(credit.url) { credit.url?.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty()
    } }
    val opener = LocalUriHandler.current
    var failed by rememberSaveable { mutableStateOf(false) }
    if (link == null) Text(credit.name, color = Muted, fontSize = 13.sp)
    else TextButton(onClick = {
        try { opener.openUri(link.toString()) } catch (_: IllegalArgumentException) { failed = true }
    }) {
        if (google) Image(painterResource(R.drawable.google_translate), "Powered by Google Translate",
            modifier = Modifier.width(176.dp).height(16.dp))
        else Text(credit.name + " ↗", fontSize = 13.sp)
    }
    if (failed) Text("No se pudo abrir el enlace.", color = Muted, fontSize = 13.sp)
}
