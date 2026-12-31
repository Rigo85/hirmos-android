package org.hirmos.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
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
private fun DetailHeading(label: String, title: String, artwork: ArtworkRef?, artist: Boolean,
    genres: List<String>, actions: CatalogActions, links: Map<String, String>? = null,
    description: @Composable () -> Unit) {
    val short = compactHeight()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = if (short) 0.dp else 8.dp)) {
        val wide = maxWidth >= 520.dp
        val stack = !wide && (maxWidth < 260.dp || LocalDensity.current.fontScale >= 1.3f)
        val side = when {
            short -> 84.dp
            wide -> 180.dp
            stack -> 132.dp
            else -> (maxWidth * .34f).coerceAtMost(140.dp)
        }
        val references = genres.map { if (links == null) it else links[it] }
        val interactive = references.any { !it.isNullOrBlank() }
        Layout(content = {
            CatalogArtwork(artwork, title, Modifier.size(side), artist,
                if (wide && !short) 640 else 320, expandPortrait = artist)
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Eyebrow(label)
                Text(title, fontWeight = FontWeight.Bold, fontSize = if (wide && !short) 32.sp else 22.sp,
                    lineHeight = if (wide && !short) 36.sp else 26.sp, letterSpacing = (-.5).sp)
                description()
            }
            genres.forEachIndexed { index, name -> GenreLabel(name, references[index], interactive, actions) }
        }) { children, bounds ->
            // Measure each child once. Both candidate layouts use the same text, touch and image sizes.
            val width = bounds.maxWidth
            val full = Constraints(maxWidth = width)
            val photo = children[0].measure(full)
            val left = if (stack) 0 else photo.width + 16.dp.roundToPx()
            val room = width - left
            val copy = children[1].measure(Constraints(maxWidth = room))
            val tags = children.drop(2).map { it.measure(full) }
            val sizes = tags.map { IntSize(it.width, it.height) }
            val gap = if (tags.isEmpty()) 0 else 5.dp.roundToPx()
            fun pack(space: Int) = genreLayout(sizes, space, 2.dp.roundToPx(), if (interactive) 0 else 6.dp.roundToPx())
            val beside = pack(room)
            val across = if (stack || tags.isEmpty()) beside else pack(width)
            val below = stack || tags.any { it.width > room } ||
                genresBelow(photo.height, copy.height, gap, beside.height, across.height)
            val block = if (below) across else beside
            val textHeight = copy.height + if (below) 0 else gap + block.height
            val header = if (stack) photo.height + 14.dp.roundToPx() + textHeight else maxOf(photo.height, textHeight)
            val top = if (stack) header - textHeight else (header - textHeight) / 2
            layout(width, header + if (below) gap + block.height else 0) {
                photo.placeRelative(0, if (stack) 0 else (header - photo.height) / 2)
                copy.placeRelative(left, top)
                val tagTop = (if (below) header else top + copy.height) + gap
                tags.forEachIndexed { i, tag ->
                    val p = block.positions[i]
                    tag.placeRelative((if (below) 0 else left) + p.x, tagTop + p.y)
                }
            }
        }
    }
}

@Composable
internal fun compactHeight(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return size.height > 0 && size.height < size.width && size.height < with(LocalDensity.current) { 480.dp.roundToPx() }
}

@Composable
private fun GenreLabel(name: String, reference: String?, interactiveGroup: Boolean, actions: CatalogActions) {
    val active = !reference.isNullOrBlank()
    // Half the minimum pill height. A percentage would bring the border
    // through the first and last lines when a long label grows taller.
    val shape = RoundedCornerShape(17.dp)
    val touch = if (reference.isNullOrBlank()) Modifier else Modifier
        .clickable(enabled = actions.enabled, role = Role.Button, onClickLabel = "Abrir género") {
            actions.repository.openDetailGenre(reference)
        }.widthIn(min = 48.dp)
    val pill = if (active) Modifier.background(Amber.copy(alpha = .09f), shape)
        .border(1.dp, Amber.copy(alpha = .5f), shape)
    else Modifier.background(SurfaceRaised, shape)
    Text(name, color = if (active) Amber else Muted, fontSize = 11.sp, lineHeight = 16.sp,
        fontWeight = FontWeight.Medium, modifier = touch
            .heightIn(min = if (interactiveGroup) 48.dp else 34.dp)
            .padding(horizontal = 2.dp, vertical = if (interactiveGroup) 3.dp else 0.dp)
            .wrapContentHeight().then(pill).heightIn(min = 34.dp)
            .padding(horizontal = 7.dp, vertical = 3.dp).wrapContentHeight().wrapContentWidth())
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
    CollectionButtons("Reproducir álbum", actions.playback.canPlay && album.tracks.isNotEmpty()) {
        actions.controls.album(album.id, it)
    }
}

@Composable
internal fun CollectionButtons(label: String, enabled: Boolean, select: (Boolean) -> Unit) {
    CollectionActions(label, enabled, enabled, play = { select(false) }, shuffle = { select(true) })
}

@Composable
internal fun AlbumAction(label: String, icon: ImageVector, enabled: Boolean, select: () -> Unit) {
    TextButton(onClick = select, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
        Icon(icon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Bold)
    }
}

internal fun LazyListScope.albumDetail(detail: Detail.Album, actions: CatalogActions) {
    val album = detail.album
    item {
        DetailHeading("ÁLBUM", album.name, album.cover, false, album.genres, actions) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically) {
                if (album.artist.isNotBlank()) Text(album.artist, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                    lineHeight = 20.sp, modifier = Modifier.musicLink(MusicEntity.ARTIST, album.artistId)
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp).wrapContentHeight())
                album.year?.takeIf { it in 1..9999 }?.let { year ->
                    Text(year.toString(), color = Muted, fontSize = 13.sp, lineHeight = 18.sp,
                        textDecoration = TextDecoration.Underline,
                        modifier = Modifier.clickable(enabled = actions.enabled, role = Role.Button,
                            onClickLabel = "Ver álbumes de $year") { actions.repository.openAlbumYear() }
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp).wrapContentSize())
                }
            }
            Text(songCount(album.songCount), color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
        }
        AlbumButtons(album, actions)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            itemVerticalAlignment = Alignment.CenterVertically) {
            AlbumDownload(album)
            AlbumAddButton(album)
        }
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
        DetailHeading("ARTISTA", artist.name, artist.cover, true, info.genres, actions, info.genreLinks) {
            Text(listOfNotNull(albumCount(artist.albumCount), info.songCount?.let(::songCount)).joinToString(" · "),
                fontSize = 13.sp, lineHeight = 18.sp, color = Muted)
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
        else Text(credit.name.trimEnd() + "\u00a0↗", fontSize = 13.sp)
    }
    if (failed) Text("No se pudo abrir el enlace.", color = Muted, fontSize = 13.sp)
}
