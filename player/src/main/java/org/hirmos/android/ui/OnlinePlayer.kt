package org.hirmos.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import org.hirmos.android.online.OnlinePlaybackState

@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OnlinePlayer(state: OnlinePlaybackState, model: PlaybackViewModel) {
    var expanded by remember { mutableStateOf(false) }
    var dismissedReplacement by remember { mutableStateOf<Long?>(null) }
    val snapshot = state.snapshot
    val selected = snapshot?.track != null
    val wantsPlay = snapshot?.status == "playing" && state.ownsAudio
    val canAct = state.connected && !state.controlsBusy
    val status = when {
        !state.connected -> "Sin conexión al control online"
        !selected -> "Elige una canción"
        !state.ownsAudio -> "Control remoto · audio en otro dispositivo o en espera"
        state.playing -> "Reproduciendo aquí"
        snapshot.phase in setOf("error", "blocked") -> "Audio detenido"
        wantsPlay -> "Preparando audio…"
        else -> "En pausa"
    }
    val toggle = { model.onlineControl(if (wantsPlay) "pause" else "play") }
    Surface(color = SurfaceColor) {
        Column(Modifier.navigationBarsPadding()) {
            HorizontalDivider(color = Line)
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable { expanded = true }.padding(end = 8.dp)) {
                    Text(state.track?.title ?: if (selected) "Tu reproducción online" else "Elige una canción",
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (state.connected && selected && !state.ownsAudio) "Control remoto" else status,
                        color = Muted, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { expanded = true }) { Icon(QueueIcon, "Abrir reproducción online") }
                PlayButton(PlaybackUiState(loaded = selected && state.ownsAudio && (canAct || wantsPlay), wantsPlayback = wantsPlay),
                    toggle, Modifier.size(48.dp))
            }
            if (state.message != null || !state.connected || (selected && !state.ownsAudio))
                TextButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (!state.connected) "Revisar conexión" else if (!state.ownsAudio) "Reproducir aquí" else "Revisar aviso")
                }
        }
    }
    if (expanded) ModalBottomSheet(onDismissRequest = { expanded = false }, containerColor = SurfaceColor,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Eyebrow("REPRODUCCIÓN ONLINE")
            Text(state.track?.title ?: "Tu cola en Hirmos", fontSize = 24.sp, fontWeight = FontWeight.Bold)
            state.track?.let { Text(it.artist, color = Muted) }
            Text(status, color = Amber, fontSize = 13.sp)
            state.message?.let { Text(it, fontSize = 14.sp) }
            if (!state.connected) Button(onClick = model::connectOnline, enabled = !state.busy) { Text("Reconectar") }
            else if (selected && !state.ownsAudio) Button(onClick = model::claimOnline, enabled = canAct) { Text("Reproducir aquí") }
            if (snapshot != null && selected) {
                key(snapshot.anchor) { SeekControl(PlaybackUiState(positionMs = state.positionMs,
                    durationMs = state.track?.durationMs ?: 0, canSeek = canAct && state.ownsAudio && state.track != null),
                    { model.onlineControl("seek", it) }) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { model.onlineControl("previous") }, enabled = canAct) { Icon(PreviousIcon, "Anterior") }
                    PlayButton(PlaybackUiState(loaded = state.ownsAudio && (canAct || wantsPlay), wantsPlayback = wantsPlay), toggle, Modifier.size(64.dp))
                    IconButton(onClick = { model.onlineControl("next") }, enabled = canAct &&
                        (snapshot.index < snapshot.queue.lastIndex || snapshot.repeat == "all")) { Icon(NextIcon, "Siguiente") }
                }
                TextButton(onClick = model::repeatOnline, enabled = canAct) {
                    Icon(RepeatIcon, null); Spacer(Modifier.width(8.dp))
                    Text(when (snapshot.repeat) { "one" -> "Repetir pista · 1"; "all" -> "Repetir cola"; else -> "Repetición desactivada" })
                }
                if (snapshot.phase in setOf("error", "blocked")) OutlinedButton(onClick = { model.onlineControl("retry") }, enabled = canAct) { Text("Reintentar pista") }
                Text("${snapshot.index + 1} de ${snapshot.queue.size} canciones", color = Muted, fontSize = 12.sp)
            }
            TextButton(onClick = { expanded = false }, modifier = Modifier.fillMaxWidth()) { Text("Cerrar reproductor ampliado") }
        }
    }
    val replacement = state.replaceQueueRevision
    if (replacement != null && dismissedReplacement != replacement) AlertDialog(
        onDismissRequest = { dismissedReplacement = replacement }, containerColor = SurfaceColor,
        title = { Text("Reemplazar la cola") }, text = { Text("Esta cola tiene cambios manuales. Reproducir el álbum sustituirá esos cambios.") },
        confirmButton = { TextButton(onClick = { model.confirmOnlineReplacement() }) { Text("Reemplazar") } },
        dismissButton = { TextButton(onClick = { dismissedReplacement = replacement }) { Text("Conservar cola") } })
}
