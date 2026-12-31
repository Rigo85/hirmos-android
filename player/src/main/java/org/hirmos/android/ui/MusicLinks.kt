package org.hirmos.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.downloads.Original
import org.hirmos.android.network.RemoteTrack

internal enum class MusicEntity(val action: String) { ARTIST("Abrir artista"), ALBUM("Abrir álbum") }

/** The screen owns navigation. A credit never needs a playback command or a name lookup. */
internal class MusicNavigation(
    val enabled: Boolean,
    val canResolve: (MusicEntity, String) -> Boolean = { _, _ -> true },
    val focusedAlbum: ((String, String) -> Unit)? = null,
    val open: (MusicEntity, String) -> Unit,
) {
    fun album(id: String, focus: String? = null) {
        if (focus != null && focusedAlbum != null) focusedAlbum.invoke(id, focus)
        else open(MusicEntity.ALBUM, id)
    }
}
internal val LocalMusicNavigation = compositionLocalOf<MusicNavigation> { error("Missing music navigation") }

@Composable
internal fun Modifier.musicLink(entity: MusicEntity, id: String?): Modifier {
    if (id.isNullOrBlank()) return this
    val navigation = LocalMusicNavigation.current
    if (!navigation.canResolve(entity, id)) return this
    return clickable(enabled = navigation.enabled, role = Role.Button, onClickLabel = entity.action) {
        navigation.open(entity, id)
    }
}

internal enum class CreditLayout { BAR, PLAYER, TRACK, HOME }

@Composable
internal fun TrackLinks(track: RemoteTrack, layout: CreditLayout = CreditLayout.TRACK, showAlbum: Boolean = true) =
    TrackLinks(track.artist, track.artistId, if (showAlbum) track.album else "", track.albumId, layout)

@Composable
internal fun TrackLinks(track: Original, layout: CreditLayout = CreditLayout.TRACK) =
    TrackLinks(track.artist, track.artistId, track.album, track.albumId, layout)

@Composable
private fun TrackLinks(artist: String, artistId: String?, album: String, albumId: String?, layout: CreditLayout) {
    val bar = layout == CreditLayout.BAR
    val expanded = layout == CreditLayout.PLAYER
    val both = artist.isNotBlank() && album.isNotBlank()
    val size = if (expanded || layout == CreditLayout.HOME) 14.sp else 12.sp
    val line = if (expanded) 19.sp else 17.sp
    // An edition can occupy a third line without pushing two short credits apart.
    val albumLines = if (layout == CreditLayout.TRACK) 3 else 2
    @Composable fun label(name: String, kind: MusicEntity, id: String?, modifier: Modifier) {
        if (name.isBlank()) return
        Text(name, color = Muted, fontSize = size, lineHeight = line,
            maxLines = if (bar) 1 else if (kind == MusicEntity.ALBUM) albumLines else 2, overflow = TextOverflow.Ellipsis,
            textDecoration = if (expanded && !id.isNullOrBlank() && LocalMusicNavigation.current.enabled &&
                LocalMusicNavigation.current.canResolve(kind, id)) TextDecoration.Underline else null,
            modifier = modifier.musicLink(kind, id).heightIn(min = if (id.isNullOrBlank()) 20.dp else 48.dp)
                .wrapContentHeight(Alignment.Top).padding(top = 2.dp))
    }
    if (!both) {
        label(artist, MusicEntity.ARTIST, artistId, Modifier.fillMaxWidth())
        label(album, MusicEntity.ALBUM, albumId, Modifier.fillMaxWidth())
        return
    }

    // Keep the first line of both links next to the title. Measure the actual words,
    // not character counts. A line break must never strand the separator.
    val meter = rememberTextMeasurer(cacheSize = 5)
    val style = LocalTextStyle.current.copy(fontSize = size, lineHeight = line)
    Layout(content = {
        label(artist, MusicEntity.ARTIST, artistId, Modifier.widthIn(min = 48.dp))
        Box(Modifier.size(3.dp).background(Muted, CircleShape))
        label(album, MusicEntity.ALBUM, albumId, Modifier.widthIn(min = 48.dp))
    }) { items, bounds ->
        val free = bounds.copy(minWidth = 0, minHeight = 0)
        val dot = items[1].measure(free)
        val gap = if (expanded) 9.dp.roundToPx() else 5.dp.roundToPx()
        val usable = free.maxWidth - dot.width - 2 * gap
        val target = 48.dp.roundToPx()
        fun fits(value: String, width: Int, lines: Int) = !meter.measure(value, style, maxLines = lines,
            constraints = Constraints(maxWidth = width)).hasVisualOverflow
        val artistWidth = items[0].maxIntrinsicWidth(Constraints.Infinity)
        val albumWidth = items[2].maxIntrinsicWidth(Constraints.Infinity)
        val wrap = !bar && artistWidth + albumWidth > usable
        val split = creditSplit(usable, target, artistWidth, albumWidth, bar,
            if (wrap) items[0].minIntrinsicWidth(Constraints.Infinity) else target,
            if (wrap) items[2].minIntrinsicWidth(Constraints.Infinity) else target) { left, right ->
            fits(artist, left, 2) && fits(album, right, albumLines)
        }
        val first = items[0].measure(if (split == null) free else free.copy(maxWidth = split))
        val last = items[2].measure(if (split == null) free else free.copy(maxWidth = usable - split))
        val offset = first.width + 2 * gap + dot.width
        val width = if (split == null) maxOf(first.width, last.width) else offset + last.width
        val height = if (split == null) first.height + last.height else maxOf(first.height, last.height)
        layout(width, height) {
            first.placeRelative(0, 0)
            if (split == null) last.placeRelative(0, first.height)
            else {
                val middle = 2.dp.roundToPx() + line.roundToPx() / 2
                dot.placeRelative(first.width + gap, middle - dot.height / 2)
                last.placeRelative(offset, 0)
            }
        }
    }
}
