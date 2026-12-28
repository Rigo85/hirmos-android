package org.hirmos.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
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

internal enum class CreditLayout { BAR, PLAYER, LIST, STACKED, HOME }

@Composable
internal fun TrackLinks(track: RemoteTrack, layout: CreditLayout = CreditLayout.LIST, showAlbum: Boolean = true) =
    TrackLinks(track.artist, track.artistId, if (showAlbum) track.album else "", track.albumId, layout)

@Composable
internal fun TrackLinks(track: Original, layout: CreditLayout = CreditLayout.LIST) =
    TrackLinks(track.artist, track.artistId, track.album, track.albumId, layout)

@Composable
private fun TrackLinks(artist: String, artistId: String?, album: String, albumId: String?, layout: CreditLayout) {
    val bar = layout == CreditLayout.BAR
    val expanded = layout == CreditLayout.PLAYER
    val stacked = layout == CreditLayout.STACKED
    val both = artist.isNotBlank() && album.isNotBlank()
    val size = if (expanded || layout == CreditLayout.HOME) 14.sp else 12.sp
    @Composable fun label(name: String, kind: MusicEntity, id: String?, modifier: Modifier) {
        if (name.isBlank()) return
        Text(name, color = Muted, fontSize = size, lineHeight = if (expanded) 19.sp else 17.sp,
            maxLines = if (bar) 1 else 2, overflow = TextOverflow.Ellipsis,
            textDecoration = if (expanded && !id.isNullOrBlank() && LocalMusicNavigation.current.enabled &&
                LocalMusicNavigation.current.canResolve(kind, id)) TextDecoration.Underline else null,
            modifier = modifier.musicLink(kind, id).heightIn(min = if (expanded) 44.dp else 24.dp).wrapContentHeight())
    }
    if (bar) {
        // Keep both targets on screen even with a long artist name or large text.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val part = if (both) Modifier.weight(1f, fill = false) else Modifier
            label(artist, MusicEntity.ARTIST, artistId, part)
            if (both) Text(" · ", color = Muted, fontSize = size)
            label(album, MusicEntity.ALBUM, albumId, part)
        }
    } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(if (expanded) 12.dp else 6.dp)) {
            val part = if (stacked) Modifier.fillMaxWidth() else Modifier
            label(artist, MusicEntity.ARTIST, artistId, part)
            label(if (both && !stacked) "· $album" else album, MusicEntity.ALBUM, albumId, part)
        }
    }
}
