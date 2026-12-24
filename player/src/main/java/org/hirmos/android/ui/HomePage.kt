package org.hirmos.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.*

internal fun LazyListScope.homePage(state: OnlineState, actions: CatalogActions, columns: Int) {
    val name = state.account?.name?.trim()?.substringBefore(' ').orEmpty().ifBlank { "oyente" }
    item(key = "welcome") {
        Column(Modifier.padding(top = 6.dp, bottom = 14.dp)) {
            Eyebrow("TU MÚSICA, SIN PERDER EL HILO", maxLines = 2)
            Text("Hola, $name.", fontSize = 30.sp, lineHeight = 35.sp, letterSpacing = (-1).sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp).semantics { heading() })
            Text("Retoma lo tuyo o descubre algo distinto.", color = Muted, fontSize = 14.sp,
                lineHeight = 20.sp, modifier = Modifier.padding(top = 7.dp))
        }
    }
    actions.playback.current?.let { track ->
        item(key = "now") { NowCard(track, actions) }
    }
    val home = state.home ?: return
    if (home.recent.isNotEmpty()) {
        item(key = "activity-title") {
            HomeTitle("TU ACTIVIDAD", "Escuchado recientemente", "Ver todos", actions.enabled) {
                actions.repository.openRecent()
            }
        }
        item(key = "activity") {
            Carousel(home.recent, { it.id }) { RecentCard(it, actions) }
        }
    }
    if (home.artists.isNotEmpty()) {
        item(key = "habits-title") {
            HomeTitle("TUS HÁBITOS · ÚLTIMOS 30 DÍAS", "Tus artistas", "Ver hábitos", actions.enabled) {
                actions.repository.openHabits()
            }
        }
        item(key = "habits") {
            Carousel(home.artists, { it.item.id }, compact = true) { ArtistHabit(it, actions) }
        }
    }
    item(key = "added-title") {
        HomeTitle("RECIÉN LLEGADOS", "Añadido recientemente", "Ver biblioteca", actions.enabled) {
            actions.repository.navigate(Destination.LIBRARY, LibrarySection.ALBUMS)
        }
    }
    albumGrid(home.added, actions, columns, "new", artistLinks = true)
    if (home.rediscover.isNotEmpty()) {
        item(key = "again-title") { HomeTitle("OTRA VUELTA", "Redescubre tu biblioteca") }
        albumGrid(home.rediscover, actions, columns, "rediscover", showFacts = false, artistLinks = true)
    } else if (home.added.isEmpty()) {
        item { Text("Todavía no hay álbumes disponibles.", color = Muted) }
    }
}

@Composable
private fun HomeTitle(label: String, title: String, link: String? = null, enabled: Boolean = true,
    onClick: () -> Unit = {}) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 24.dp)) {
        val stacked = maxWidth / LocalDensity.current.fontScale < 276.dp
        val copy = @Composable { modifier: Modifier ->
            Column(modifier) {
                Eyebrow(label, maxLines = 2)
                Text(title, fontSize = 25.sp, lineHeight = 31.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = (-.6).sp, modifier = Modifier.padding(top = 6.dp).semantics { heading() })
            }
        }
        val action = @Composable {
            if (link != null) TextButton(onClick = onClick, enabled = enabled, contentPadding = PaddingValues(0.dp)) {
                Text(link, fontSize = 13.sp, color = if (enabled) Muted else Muted.copy(alpha = .5f))
            }
        }
        if (stacked) Column { copy(Modifier); action() }
        else Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            copy(Modifier.weight(1f))
            action()
        }
    }
}

@Composable
private fun NowCard(track: RemoteTrack, actions: CatalogActions) {
    val state = actions.playback
    val colors = listOf(Color(0xff191711), Color(0xff17191e), Color(0xff11141a))
    Surface(shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, Line)) {
        BoxWithConstraints(Modifier.fillMaxWidth().background(Brush.linearGradient(colors))) {
            val wide = maxWidth >= 560.dp
            val compact = maxWidth / LocalDensity.current.fontScale < 260.dp
            Row(Modifier.fillMaxWidth().background(Brush.radialGradient(listOf(Amber.copy(alpha = .12f), Color.Transparent),
                center = Offset(constraints.maxWidth * .12f, with(LocalDensity.current) { 75.dp.toPx() }),
                radius = constraints.maxWidth.coerceAtLeast(1) * .45f)).padding(if (wide) 22.dp else 14.dp),
                horizontalArrangement = Arrangement.spacedBy(if (wide) 28.dp else 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                val albumId = track.albumId
                val cover = Modifier.size(if (wide) 140.dp else if (compact) 68.dp else 92.dp)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CatalogArtwork(track.cover, track.title, if (albumId == null) cover else
                        cover.clickable(enabled = actions.enabled, onClickLabel = "Abrir álbum") {
                            actions.repository.openAlbum(albumId, track.id)
                        })
                    if (compact && state.hasPlayer) {
                        Spacer(Modifier.height(6.dp))
                        ContinueButton(actions)
                    }
                }
                Column(Modifier.weight(1f)) {
                    if (wide) Eyebrow("CONTINÚA DONDE ESTABAS")
                    Text(track.title, fontWeight = FontWeight.Bold, fontSize = if (wide) 28.sp else 19.sp,
                        lineHeight = if (wide) 32.sp else 22.sp, letterSpacing = (-.6).sp)
                    TrackLinks(track, actions, wide)
                    if (!compact || !state.ownsAudio) {
                        Row(Modifier.padding(top = if (wide) 16.dp else 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (state.hasPlayer && !compact) ContinueButton(actions)
                            if (!state.ownsAudio) TextButton(onClick = actions.controls.claim,
                                enabled = state.canPlay, contentPadding = PaddingValues(0.dp)) {
                                Text(transferLabel(state.playing, state.hasPlayer), fontSize = 13.sp, lineHeight = 17.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContinueButton(actions: CatalogActions) {
    val playing = actions.playback.playing
    val enabled = actions.playback.canToggle
    // The mobile web control is 36px. Retain a full 48dp touch target around it.
    IconButton(onClick = { actions.controls.toggle(playing) }, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Box(Modifier.size(36.dp).background(Color(0xfff1bb68).copy(alpha = if (enabled) 1f else .35f),
            RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
            Icon(if (playing) PauseIcon else PlayIcon, if (playing) "Pausar" else "Reproducir", tint = Background)
        }
    }
}

@Composable
private fun TrackLinks(track: RemoteTrack, actions: CatalogActions, wide: Boolean = false, stacked: Boolean = false) {
    val size = if (wide) 14.sp else 12.sp
    val line = if (stacked) Modifier.fillMaxWidth().heightIn(min = 24.dp).wrapContentHeight() else Modifier
    FlowRow(Modifier.padding(top = if (stacked) 0.dp else 5.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        val artist = track.artistId
        val album = track.albumId
        Text(track.artist, color = Muted, fontSize = size, lineHeight = 17.sp, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = if (artist == null) line else
                line.clickable(enabled = actions.enabled, onClickLabel = "Abrir artista") { actions.repository.openArtist(artist) })
        if (track.album.isNotBlank()) {
            Text(if (stacked) track.album else "· " + track.album, color = Muted, fontSize = size, lineHeight = 17.sp, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = if (album == null) line else
                    line.clickable(enabled = actions.enabled, onClickLabel = "Abrir álbum") { actions.repository.openAlbum(album) })
        }
    }
}

@Composable
private fun <T> Carousel(values: List<T>, key: (T) -> Any, compact: Boolean = false, content: @Composable (T) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = if (maxWidth < 560.dp) {
            (maxWidth * (if (compact) .78f else .8f)).coerceAtLeast(if (compact) 220.dp else 250.dp).coerceAtMost(maxWidth)
        } else if (compact) 280.dp else 330.dp
        val scroll = rememberLazyListState()
        LazyRow(Modifier.fillMaxWidth(), state = scroll, horizontalArrangement = Arrangement.spacedBy(10.dp),
            flingBehavior = rememberSnapFlingBehavior(scroll, SnapPosition.Start)) {
            items(values, key = key) { value -> Box(Modifier.width(width)) { content(value) } }
        }
    }
}

@Composable
private fun RecentCard(track: RemoteTrack, actions: CatalogActions) {
    val current = actions.playback.track == track.id
    val play = { actions.controls.single(track.id) }
    Surface(shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Line), color = Color.White.copy(alpha = .018f)) {
        val accent = if (current) Modifier.background(
            Brush.horizontalGradient(listOf(Amber.copy(alpha = .13f), Amber.copy(alpha = .035f)))).drawBehind {
                drawLine(Amber, Offset.Zero, Offset(0f, size.height), strokeWidth = 6.dp.toPx())
            } else Modifier
        Column(Modifier.fillMaxWidth().then(accent).padding(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(48.dp).clickable(enabled = actions.playback.canPlay, onClick = play),
                    contentAlignment = Alignment.Center) {
                    CatalogArtwork(track.cover, track.title, Modifier.fillMaxSize(), pixels = 128)
                    Icon(PlayIcon, "Reproducir ${track.title}", tint = Color.White,
                        modifier = Modifier.background(Color.Black.copy(alpha = .55f), RoundedCornerShape(50)))
                }
                Column(Modifier.weight(1f)) {
                    Text(track.title, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 21.sp, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, color = if (current) Amber else TextColor,
                        modifier = Modifier.fillMaxWidth().clickable(enabled = actions.playback.canPlay, onClick = play)
                            .heightIn(min = 44.dp))
                    TrackLinks(track, actions, stacked = true)
                }
            }
            if (track.durationMs > 0) Text(time(track.durationMs), color = Muted, fontSize = 12.sp,
                modifier = Modifier.align(Alignment.End).padding(top = 6.dp))
        }
    }
}
