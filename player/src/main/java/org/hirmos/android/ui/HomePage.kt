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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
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
            HomeTitle("", "Recientes", "Ver todos", actions.enabled) {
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
    albumGrid(home.added, actions, columns, "new")
    if (home.rediscover.isNotEmpty()) {
        item(key = "again-title") { HomeTitle("OTRA VUELTA", "Redescubre tu biblioteca") }
        albumGrid(home.rediscover, actions, columns, "rediscover", showFacts = false)
    } else if (home.added.isEmpty()) {
        item { Text("Todavía no hay álbumes disponibles.", color = Muted) }
    }
}

@Composable
private fun HomeTitle(label: String, title: String, link: String? = null, enabled: Boolean = true,
    onClick: () -> Unit = {}) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = if (label.isBlank()) 6.dp else 16.dp)) {
        val stacked = maxWidth / LocalDensity.current.fontScale < (if (label.isBlank()) 218.dp else 276.dp)
        val copy = @Composable { modifier: Modifier ->
            Column(modifier) {
                if (label.isNotBlank()) Eyebrow(label, maxLines = 2)
                Text(title, fontSize = 25.sp, lineHeight = 31.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = (-.6).sp, modifier = Modifier.padding(top = if (label.isBlank()) 0.dp else 6.dp).semantics { heading() })
            }
        }
        val action = @Composable {
            if (link != null) TextButton(onClick = onClick, enabled = enabled, contentPadding = PaddingValues(0.dp)) {
                Text(link, fontSize = 13.sp, color = if (enabled) Muted else Muted.copy(alpha = .5f))
            }
        }
        if (stacked) Column { copy(Modifier); action() }
        else Row(verticalAlignment = if (label.isBlank()) Alignment.CenterVertically else Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            copy(Modifier.weight(1f))
            action()
        }
    }
}

@Composable
internal fun NowCard(track: RemoteTrack, actions: CatalogActions) {
    val state = actions.playback
    if (state.lastPosition != null) {
        Surface(shape = RoundedCornerShape(16.dp), color = SurfaceRaised) {
            LastSongCard(track, state.lastPosition, Modifier.fillMaxWidth().padding(14.dp))
        }
        return
    }
    val colors = listOf(Color(0xff191711), Color(0xff17191e), Color(0xff11141a))
    Surface(shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, Line)) {
        BoxWithConstraints(Modifier.fillMaxWidth().background(Brush.linearGradient(colors))) {
            val wide = maxWidth >= 560.dp
            val scale = LocalDensity.current.fontScale
            val compact = maxWidth / scale < 260.dp
            // The same surface also appears in "On this device", without online actions.
            val options = LocalPlaylists.current != null || LocalFavorites.current != null
            val spacing = when { wide -> 28.dp; !options -> 16.dp; maxWidth < 320.dp -> 8.dp; else -> 10.dp }
            val inset = if (wide) 22.dp else 14.dp
            val end = if (options && !wide) 6.dp else inset
            val vertical = if (options && !wide) 12.dp else inset
            val side = when {
                wide -> 140.dp
                compact || (options && maxWidth < 320.dp) -> 68.dp
                options -> 84.dp
                else -> 92.dp
            }
            val remaining = maxWidth - inset - end - side - spacing
            val localBelow = !options && (compact || remaining < 108.dp || (!wide && state.transfer != null))
            // Reserve the column on the right even when playback changes.
            val textWidth = remaining - 48.dp - 4.dp
            val lowerTitle = options && !wide && textWidth / scale < 128.dp &&
                needsFullWidthTitle(track.title, textWidth)
            val wrapCredits = options && (textWidth / scale < 128.dp ||
                (!wide && needsFullWidthCredits(track, textWidth)))
            Column(Modifier.fillMaxWidth().background(Brush.radialGradient(listOf(Amber.copy(alpha = .12f), Color.Transparent),
                center = Offset(constraints.maxWidth * .12f, with(LocalDensity.current) { 75.dp.toPx() }),
                radius = constraints.maxWidth.coerceAtLeast(1) * .45f))
                .padding(start = inset, end = end, top = vertical, bottom = if (wrapCredits) 6.dp else vertical)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val albumId = track.albumId
                    val cover = Modifier.size(if (lowerTitle && state.showToggle) 92.dp else side)
                    val artwork = if (options && albumId != null) cover.semantics {
                        contentDescription = "Portada de " + track.album.ifBlank { track.title }
                    } else cover
                    CurrentCover(track, if (albumId == null) artwork else
                        artwork.clickable(enabled = actions.navigation.enabled, onClickLabel = "Abrir álbum",
                            role = if (options) Role.Button else null) {
                            actions.navigation.album(albumId, track.id)
                        })
                    if (lowerTitle) Spacer(Modifier.weight(1f))
                    else Column(Modifier.weight(1f).padding(start = spacing, end = if (options) 4.dp else 0.dp)) {
                        if (wide) Eyebrow("CONTINÚA DONDE ESTABAS")
                        val centered = options && !wide && !wrapCredits
                        Text(track.title, fontWeight = FontWeight.Bold,
                            fontSize = when { wide -> 28.sp; options -> 18.sp; else -> 19.sp },
                            lineHeight = if (wide) 32.sp else 22.sp, letterSpacing = (-.6).sp,
                            modifier = if (centered) Modifier.heightIn(min = 48.dp)
                                .wrapContentHeight(Alignment.Bottom).padding(bottom = 2.dp) else Modifier)
                        if (!wrapCredits) TrackLinks(track, if (wide) CreditLayout.HOME else CreditLayout.TRACK)
                        if (!options && !localBelow) LocalCardActions(actions, wide)
                    }
                    if (options) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        SongOptions(track, compact = true)
                        if (state.showToggle) ContinueButton(actions)
                    }
                }
                if (wrapCredits) {
                    Spacer(Modifier.height(6.dp))
                    if (lowerTitle) Text(track.title, fontWeight = FontWeight.Bold,
                        fontSize = 18.sp, lineHeight = 22.sp, letterSpacing = (-.6).sp)
                    TrackLinks(track)
                }
                if (localBelow) LocalCardActions(actions, wide)
                if (options && state.transfer != null) TransferButton(actions, state.transfer)
            }
        }
    }
}

// When text is magnified, give the title full width if it would split a word or take over the row.
@Composable
private fun needsFullWidthTitle(title: String, width: Dp): Boolean {
    val limit = with(LocalDensity.current) { width.roundToPx() }
    if (limit <= 0) return true
    val meter = rememberTextMeasurer()
    val style = LocalTextStyle.current.copy(fontWeight = FontWeight.Bold, fontSize = 18.sp,
        lineHeight = 22.sp, letterSpacing = (-.6).sp)
    return meter.measure(title, style, maxLines = 3, constraints = Constraints(maxWidth = limit)).hasVisualOverflow ||
        meter.measure(title.replace(' ', '\n'), style, softWrap = false).size.width > limit
}

// Two stacked 48 dp links leave a large gap under the artist. When the album
// cannot fit beside the artist on two lines, give both links the whole card.
@Composable
private fun needsFullWidthCredits(track: RemoteTrack, width: Dp): Boolean {
    if (track.artist.isBlank() || track.album.isBlank()) return false
    val meter = rememberTextMeasurer()
    val style = LocalTextStyle.current.copy(fontSize = 12.sp, lineHeight = 17.sp)
    val artist = meter.measure(track.artist, style, maxLines = 1).size.width
    return with(LocalDensity.current) {
        val target = 48.dp.roundToPx()
        val available = width.roundToPx() - maxOf(artist, target) - 13.dp.roundToPx()
        available < target || meter.measure(track.album, style, maxLines = 2,
            constraints = Constraints(maxWidth = available)).hasVisualOverflow
    }
}

@Composable
private fun LocalCardActions(actions: CatalogActions, wide: Boolean) {
    val state = actions.playback
    FlowRow(Modifier.fillMaxWidth().padding(top = if (wide) 16.dp else 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        if (state.showToggle) ContinueButton(actions)
        if (state.transfer != null) TransferButton(actions, state.transfer)
    }
}

@Composable
private fun TransferButton(actions: CatalogActions, label: String) {
    TextButton(onClick = actions.controls.claim, enabled = actions.playback.canPlay, contentPadding = PaddingValues(0.dp)) {
        Text(label, fontSize = 13.sp, lineHeight = 17.sp)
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
private fun <T> Carousel(values: List<T>, key: (T) -> Any, compact: Boolean = false, content: @Composable (T) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = if (maxWidth < 560.dp) {
            if (compact) (maxWidth * .78f).coerceAtLeast(220.dp).coerceAtMost(maxWidth)
            else if (values.size == 1) maxWidth else maxWidth - 18.dp
        } else if (compact) 280.dp else 348.dp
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
    val action = actions.songAction(track) { actions.controls.single(track.id) }
    Surface(shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Line), color = Color.White.copy(alpha = .018f)) {
        val accent = if (current) Modifier.background(
            Brush.horizontalGradient(listOf(Amber.copy(alpha = .13f), Amber.copy(alpha = .035f)))).drawBehind {
                drawLine(Amber, Offset.Zero, Offset(0f, size.height), strokeWidth = 6.dp.toPx())
            } else Modifier
        SongRow(track.title, time(track.durationMs).takeIf { track.durationMs > 0 }, current,
            titleAction = Modifier.clickable(enabled = action.enabled, onClickLabel = action.label, onClick = action.run),
            modifier = Modifier.then(accent).padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            leading = { TrackPlayCover(track, action.label, action.enabled, current, action.run, action.icon) },
            credits = { TrackLinks(track) },
            trailing = { SongOptions(track) })
    }
}
