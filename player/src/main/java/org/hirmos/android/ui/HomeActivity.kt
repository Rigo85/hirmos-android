package org.hirmos.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.*
import kotlin.math.roundToLong

internal fun ListeningTotals.summary(playsFirst: Boolean = false): String {
    val duration = if (listenedMs <= 0) null else {
        val minutes = (listenedMs / 60_000.0).roundToLong().coerceAtLeast(1)
        when {
            minutes < 60 -> "$minutes min"
            minutes % 60 == 0L -> "${minutes / 60} h"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
    }
    val count = when (plays) {
        0 -> null
        1 -> "1 escucha"
        else -> "$plays escuchas"
    }
    val parts = if (playsFirst) listOfNotNull(count, duration) else listOfNotNull(duration, count)
    return parts.joinToString(" · ").ifEmpty { if (starts == 1) "1 inicio" else "$starts inicios" }
}

internal fun LazyListScope.recentPage(detail: Detail.Recent, actions: CatalogActions) {
    item {
        Column {
            CatalogTitle("TU ACTIVIDAD", "Escuchado recientemente")
            Text("Tu recorrido más reciente, desde lo último que escuchaste.", color = Muted, fontSize = 14.sp)
        }
    }
    if (detail.page.tracks.isEmpty()) item { Text("Cuando escuches música, aparecerá aquí.", color = Muted) }
    trackList(detail.page.tracks, actions, "activity", source = detail.key to SongSection.RECENT)
    if (detail.page.nextCursor != null) item {
        MoreButton("Cargar más", actions.enabled) { actions.repository.openRecent(more = true) }
    }
}

private val kinds = listOf(HabitKind.ARTISTS to "Artistas", HabitKind.ALBUMS to "Álbumes", HabitKind.TRACKS to "Canciones")
private val periods = listOf(HabitPeriod.WEEK to "7 días", HabitPeriod.MONTH to "30 días",
    HabitPeriod.YEAR to "12 meses", HabitPeriod.ALL to "Todo")

@Composable
private fun <T> Filters(options: List<Pair<T, String>>, active: T, enabled: Boolean, change: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((value, name) in options) {
            FilterChip(selected = active == value, onClick = { if (active != value) change(value) }, enabled = enabled,
                label = { Text(name, fontSize = 13.sp) },
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Amber, selectedLabelColor = Background))
        }
    }
}

internal fun LazyListScope.habitsPage(detail: Detail.Listening, actions: CatalogActions, columns: Int) {
    val page = detail.page
    val query = page.query
    val stats = page.artists.map { it.totals } + page.albums.map { it.totals } + page.tracks.map { it.totals }
    item {
        Column {
            CatalogTitle("TU ACTIVIDAD, CON CONTEXTO", "Tus hábitos")
            Text("Explora lo que realmente has escuchado por artista, álbum o canción.",
                color = Muted, fontSize = 14.sp, modifier = Modifier.padding(bottom = 14.dp))
            Filters(kinds, query.kind, actions.enabled) { actions.repository.openHabits(query.copy(kind = it)) }
            Filters(periods, query.period, actions.enabled) { actions.repository.openHabits(query.copy(period = it)) }
        }
    }
    if (stats.any { it.estimated }) item {
        Text("Parte de la actividad inicial se estimó a partir de los totales anteriores.", color = Muted, fontSize = 13.sp)
    }
    if (stats.any { it.imported > 0 }) item {
        Text("Las escuchas importadas cuentan sin añadir minutos de reproducción.", color = Muted, fontSize = 13.sp)
    }
    if (stats.isEmpty()) item { Text("No hay escuchas en este período.", color = Muted) }
    val cardColumns = (columns / 2).coerceAtLeast(1)
    when (query.kind) {
        HabitKind.ARTISTS -> grid(page.artists, cardColumns, "habitsArtists") { ArtistHabit(it, actions, detail = true) }
        HabitKind.ALBUMS -> grid(page.albums, cardColumns, "habitsAlbums") { (album, totals) ->
            HabitCard(album.name, album.cover, album.artist, totals.summary(), artist = false, enabled = actions.navigation.enabled,
                artistId = album.artistId) {
                actions.navigation.album(album.id)
            }
        }
        HabitKind.TRACKS -> trackList(page.tracks.map { it.item }, actions, "habits",
            source = detail.key to SongSection.HABITS, metrics = page.tracks.map { it.totals })
    }
    if (page.nextCursor != null) item {
        MoreButton("Cargar más", actions.enabled) { actions.repository.openHabits(query, more = true) }
    }
}

@Composable
internal fun ArtistHabit(habit: Habit<ArtistCard>, actions: CatalogActions, detail: Boolean = false) {
    val (artist, totals) = habit
    val songs = songCount(totals.trackCount) + if (!detail) "" else if (totals.trackCount == 1) " distinta" else " distintas"
    HabitCard(artist.name, artist.cover, totals.summary(playsFirst = !detail), songs, artist = true, enabled = actions.navigation.enabled) {
        actions.navigation.open(MusicEntity.ARTIST, artist.id)
    }
}

@Composable
private fun HabitCard(name: String, cover: ArtworkRef?, subtitle: String, note: String, artist: Boolean,
    enabled: Boolean, artistId: String? = null, onClick: () -> Unit) {
    val linkedArtist = !artistId.isNullOrBlank() && subtitle.isNotBlank() &&
        LocalMusicNavigation.current.canResolve(MusicEntity.ARTIST, artistId)
    Surface(shape = RoundedCornerShape(13.dp), border = BorderStroke(1.dp, Line), color = Color.White.copy(alpha = .018f)) {
        Column {
            // Keep the cover, title and totals in one target, separate from the artist.
            val entity = if (artist) MusicEntity.ARTIST else MusicEntity.ALBUM
            Row(Modifier.fillMaxWidth().heightIn(min = 88.dp)
                .clickable(enabled = enabled, onClickLabel = entity.action, onClick = onClick).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
                CatalogArtwork(cover, name, Modifier.size(68.dp).clearAndSetSemantics {}, artist = artist)
                Column(Modifier.weight(1f)) {
                    Text(name, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        fontSize = 14.sp, lineHeight = 18.sp, modifier = Modifier.fillMaxWidth())
                    if (!linkedArtist && subtitle.isNotBlank()) {
                        Text(subtitle, color = Muted, fontSize = 12.sp, lineHeight = 16.sp,
                            modifier = Modifier.heightIn(min = 24.dp).wrapContentHeight())
                    }
                    Text(note, color = Muted, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.padding(top = 3.dp))
                }
            }
            if (linkedArtist) {
                HorizontalDivider(color = Line)
                Text(subtitle, color = Amber, fontSize = 13.sp, lineHeight = 18.sp,
                    modifier = Modifier.fillMaxWidth().musicLink(MusicEntity.ARTIST, artistId)
                        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp).wrapContentHeight())
            }
        }
    }
}
