package org.hirmos.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import org.hirmos.android.network.OnlineRepository
import org.hirmos.android.network.RemoteTrack
import org.hirmos.android.online.OnlinePlaybackState

internal enum class ListeningPanel(val label: String) { PLAYER("Sonando"), LYRICS("Letras"), QUEUE("Cola") }

internal fun transferLabel(playing: Boolean, remote: Boolean) = when {
    playing -> "Reproducir aquí"
    remote -> "Traer aquí en pausa"
    else -> "Tomar control aquí"
}

private val ExpandIcon = outline("Expand") { moveTo(6f, 15f); lineTo(12f, 9f); lineTo(18f, 15f) }

@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OnlinePlayer(state: OnlinePlaybackState, model: PlaybackViewModel, repository: OnlineRepository,
    track: RemoteTrack?, panel: ListeningPanel?, show: (ListeningPanel?) -> Unit) {
    val snapshot = state.snapshot
    val selected = snapshot?.track != null
    val wantsPlay = state.wantsPlay
    val canAct = state.connected && !state.controlsBusy
    val remote = state.remote != null
    val transferable = selected && !state.ownsAudio
    val takeHere = transferLabel(snapshot?.status == "playing", remote)
    val atEnd = snapshot != null && selected && snapshot.index == snapshot.queue.lastIndex && snapshot.repeat == "off"
    val status = when {
        state.connecting && snapshot == null -> "Conectando…"
        state.connecting -> "Recuperando conexión…"
        !state.connected -> "Sin conexión al control online"
        !selected -> "Elige una canción"
        !state.hasPlayer -> "Sin reproductor activo"
        state.needsInteraction -> "Autoriza el audio en el otro dispositivo"
        remote && snapshot.phase in setOf("error", "blocked") -> "Audio remoto detenido"
        remote && snapshot.status == "paused" -> "Control remoto · en pausa"
        remote -> "Control remoto"
        state.playing -> "Reproduciendo aquí"
        snapshot.phase in setOf("error", "blocked") -> "Audio detenido"
        wantsPlay -> "Preparando audio…"
        else -> "En pausa"
    }
    val toggle = { model.onlineControl(if (wantsPlay) "pause" else "play", remote = state.remote) }
    val playButton = PlaybackUiState(loaded = state.canToggle, wantsPlayback = wantsPlay)
    Surface(color = SurfaceColor) {
        Column {
            HorizontalDivider(color = Line)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                CatalogArtwork(track?.cover, track?.title ?: "Hirmos", Modifier.size(48.dp).clickable(onClickLabel = "Abrir reproductor") { show(ListeningPanel.PLAYER) }, pixels = 128)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f).clickable(onClickLabel = "Abrir reproductor") { show(ListeningPanel.PLAYER) }
                    .heightIn(min = 48.dp).wrapContentHeight().padding(end = 8.dp)) {
                    Text(track?.title ?: if (selected) "Tu reproducción online" else "Elige una canción",
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (track != null) Text(track.artist, color = Muted, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text((if (selected || !state.connected) status else "Hirmos") + if (atEnd && remote && state.connected) " · Fin de la cola" else "",
                        color = Muted, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { show(ListeningPanel.PLAYER) }) { Icon(ExpandIcon, "Abrir reproducción online") }
                PlayButton(playButton, toggle, Modifier.size(48.dp))
            }
            state.message?.let { Text(it, color = Muted, fontSize = 13.sp, lineHeight = 18.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            if (state.manualReconnect) TextButton(onClick = model::connectOnline, modifier = Modifier.fillMaxWidth()) {
                Text("Reconectar")
            } else if (state.connected && transferable) TextButton(onClick = model::claimOnline, enabled = canAct,
                modifier = Modifier.fillMaxWidth()) { Text(takeHere) }
        }
    }
    if (panel != null) ModalBottomSheet(onDismissRequest = { show(null) }, containerColor = SurfaceColor, dragHandle = null,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.95f).padding(horizontal = 16.dp)) {
            val largeType = LocalDensity.current.fontScale >= 1.3f
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ListeningPanel.entries.forEach { target ->
                    val chosen = panel == target
                    val weight = when (target) {
                        ListeningPanel.PLAYER -> 1.4f
                        ListeningPanel.LYRICS -> 1f
                        ListeningPanel.QUEUE -> .82f
                    }
                    Column(Modifier.weight(weight).heightIn(min = 52.dp)
                        .selectable(chosen, role = Role.Tab, onClick = { show(target) }),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(target.label, color = if (chosen) Amber else Muted, fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(vertical = 14.dp), fontSize = if (largeType) 13.sp else 14.sp,
                            lineHeight = 20.sp)
                        if (chosen) Box(Modifier.fillMaxWidth().height(2.dp).background(Amber))
                    }
                }
                IconButton(onClick = { show(null) }) { Icon(DownIcon, "Cerrar reproductor ampliado") }
            }
            HorizontalDivider(color = Line)
            if (panel != ListeningPanel.PLAYER && track != null) {
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CatalogArtwork(track.cover, track.title, Modifier.size(40.dp), pixels = 128)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(track.title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(track.artist, fontSize = 13.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (state.hasPlayer) PlayButton(playButton, toggle, Modifier.size(48.dp))
                }
                HorizontalDivider(color = Line)
            }
            state.message?.let { Text(it, fontSize = 13.sp, color = Muted, modifier = Modifier.padding(vertical = 4.dp)) }
            if (state.manualReconnect) TextButton(onClick = model::connectOnline) { Text("Reconectar") }
            else if (state.connected && transferable) TextButton(onClick = model::claimOnline, enabled = canAct) { Text(takeHere) }
            else if (state.connecting && panel != ListeningPanel.PLAYER) Text(status, color = Muted)
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val canSeek = state.canControl && track != null && track.id == snapshot?.track && track.durationMs > 0
                val seek = { ms: Long -> model.onlineControl("seek",
                    ms.coerceIn(0, track?.durationMs ?: 0), state.remote) }
                when (panel) {
                    ListeningPanel.QUEUE -> QueuePanel(snapshot, repository, canAct, model::onlineQueueItem)
                    ListeningPanel.LYRICS -> LyricsPanel(snapshot?.track, state.positionMs, repository, if (canSeek) seek else null)
                    ListeningPanel.PLAYER -> {
                        // Keep the transport controls in reach before spending the remaining space on the cover.
                        val compact = largeType && maxWidth < 500.dp
                        val coverFraction = when {
                            compact -> .24f
                            transferable -> .36f // Reserve room for the transfer action and a two-line title.
                            else -> .43f
                        }
                        val side = minOf(328.dp, maxWidth * .8f,
                            (maxHeight * coverFraction).coerceAtLeast(112.dp))
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            if (track != null) CatalogArtwork(track.cover, track.title, Modifier.size(side), pixels = 640)
                            if (!selected) {
                                Text(status, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                TextButton(onClick = { show(null) }) { Text("Volver al catálogo") }
                            } else {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(status, color = Amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    Text(track?.title ?: "Tu reproducción online", fontSize = 23.sp, lineHeight = 27.sp,
                                        fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 4.dp))
                                    if (track != null) Text(listOf(track.artist, track.album).filter { it.isNotBlank() }
                                        .joinToString(" · "), color = Muted, fontSize = 14.sp, lineHeight = 19.sp)
                                }
                                if (track != null) key(snapshot.anchor) {
                                    SeekControl(PlaybackUiState(positionMs = state.positionMs.coerceAtMost(track.durationMs),
                                        durationMs = track.durationMs, canSeek = canSeek), seek)
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { model.onlineControl("previous", remote = state.remote) }, enabled = state.canControl) {
                                        Icon(PreviousIcon, "Anterior", Modifier.size(30.dp))
                                    }
                                    PlayButton(playButton, toggle, Modifier.size(64.dp))
                                    IconButton(onClick = { model.onlineControl("next", remote = state.remote) }, enabled = state.canControl &&
                                        (snapshot.index < snapshot.queue.lastIndex || snapshot.repeat == "all")) {
                                        Icon(NextIcon, "Siguiente", Modifier.size(30.dp))
                                    }
                                }
                                TextButton(onClick = model::repeatOnline, enabled = canAct) {
                                    Icon(RepeatIcon, null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(when (snapshot.repeat) {
                                        "one" -> "Repetir pista · 1"
                                        "all" -> "Repetir cola"
                                        else -> "Repetición desactivada"
                                    })
                                }
                                if (snapshot.phase in setOf("error", "blocked")) OutlinedButton(
                                    onClick = { model.onlineControl("retry", remote = state.remote) }, enabled = state.canControl) { Text("Reintentar pista") }
                                Text("${snapshot.index + 1} de ${snapshot.queue.size} canciones" + if (atEnd) " · Fin de la cola" else "",
                                    color = Muted, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
    val replacement = state.replaceQueueRevision
    if (replacement != null) AlertDialog(
        onDismissRequest = model::keepOnlineQueue, containerColor = SurfaceColor,
        title = { Text("Reemplazar la cola") }, text = { Text("Esta cola tiene cambios manuales. Continuar sustituirá esos cambios.") },
        confirmButton = { TextButton(onClick = model::confirmOnlineReplacement, enabled = canAct) { Text("Reemplazar") } },
        dismissButton = { TextButton(onClick = model::keepOnlineQueue) { Text("Conservar cola") } })
}
