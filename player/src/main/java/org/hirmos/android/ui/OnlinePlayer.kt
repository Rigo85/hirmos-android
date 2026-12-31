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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.hirmos.android.network.OnlineRepository
import org.hirmos.android.network.RemoteTrack
import org.hirmos.android.online.FailureStatus
import org.hirmos.android.online.OnlinePlaybackState
import org.hirmos.android.online.Output
import org.hirmos.android.online.QueueChoice

// The bitmap and the placeholder should expose the same navigation action to screen readers.
internal fun Modifier.miniCoverLabel(title: String?) = semantics {
    contentDescription = title?.takeIf { it.isNotBlank() }?.let { "Abrir reproductor · $it" } ?: "Abrir reproductor"
}

internal enum class ListeningPanel(val label: String) { PLAYER("Sonando"), LYRICS("Letras"), QUEUE("Cola") }

internal fun OnlinePlaybackState.transferLabel(): String? = when (output) {
    Output.REMOTE -> if (wantsPlay) "Reproducir aquí" else "Traer aquí en pausa"
    Output.RECOVER -> "Recuperar control"
    Output.REFRESH -> "Actualizar estado"
    else -> null
}

internal val ExpandIcon = outline("Expand") { moveTo(6f, 15f); lineTo(12f, 9f); lineTo(18f, 15f) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExpandedPlayer(panel: ListeningPanel, show: (ListeningPanel?) -> Unit,
    backToPlayer: (() -> Unit)? = null, content: @Composable ColumnScope.(Boolean) -> Unit) {
    ModalBottomSheet(onDismissRequest = { show(null) }, containerColor = SurfaceColor, dragHandle = null,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = backToPlayer == null),
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        androidx.activity.compose.BackHandler(backToPlayer != null) { backToPlayer?.invoke() }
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
            LocalPlaylists.current?.notice?.let {
                Text(it, fontSize = 14.sp, lineHeight = 19.sp, color = Amber, modifier = Modifier.padding(vertical = 6.dp))
            }
            content(largeType)
        }
    }
}

@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OnlinePlayer(state: OnlinePlaybackState, model: PlaybackViewModel, repository: OnlineRepository,
    track: RemoteTrack?, lastPosition: Long?, panel: ListeningPanel?, show: (ListeningPanel?) -> Unit) {
    val device = LocalDownloads.current
    val network = device?.network != false
    if (track != null && lastPosition != null) {
        LastSongPlayer(track, lastPosition, panel,
            if (network && state.manualReconnect) model::connectOnline else null, show)
        return
    }
    val level by model.level.collectAsStateWithLifecycle()
    val snapshot = state.snapshot
    val selected = snapshot?.track != null
    val prepared = snapshot?.prepared?.takeIf { state.connected }
    val feedback by model.queueNotice.collectAsStateWithLifecycle()
    val wantsPlay = state.wantsPlay
    val canAct = state.connected && !state.controlsBusy
    val remote = state.remote != null
    val tap = state.tap(device?.owner)
    val takeHere = state.transferLabel()
    val claim = { model.claimOnline(tap) }
    val atEnd = snapshot != null && selected && snapshot.index == snapshot.queue.lastIndex && snapshot.repeat == "off"
    val status = when {
        state.failureDelivery == FailureStatus.PENDING -> if (state.connected)
            "Audio interrumpido · Confirmando" else "Audio interrumpido · Reconectando"
        state.failureDelivery == FailureStatus.QUEUE_CHANGED -> "Audio interrumpido · Cambió la cola"
        state.failureDelivery == FailureStatus.REFUSED -> "Fallo de audio · Revisa la reproducción"
        state.failureDelivery == FailureStatus.UNCERTAIN -> "No se pudo confirmar el fallo"
        !network && state.playing -> "Reproduciendo aquí · " + device.offlineReason
        !network -> device.offlineReason
        state.connecting && snapshot == null -> "Conectando…"
        state.connecting -> "Recuperando conexión…"
        !state.connected -> "Sin conexión al control online"
        prepared != null -> "Cola preparada"
        !selected -> "Elige una canción"
        state.canResumeHere -> "En pausa"
        snapshot.status == "stopped" -> "Fin de la cola"
        state.output == Output.REFRESH -> "Comprueba el dispositivo de salida"
        state.output == Output.RECOVER -> "Control pendiente de recuperar"
        !state.hasPlayer -> "Sin reproductor activo"
        state.needsInteraction -> "Autoriza el audio en el otro dispositivo"
        remote && snapshot.phase in setOf("error", "blocked") -> "Audio remoto detenido"
        remote && snapshot.status == "paused" -> "Control remoto · en pausa"
        remote -> "Control remoto"
        snapshot.phase in setOf("error", "blocked") -> "Audio detenido"
        state.ownsAudio && level.percent == 0 -> "Silenciado"
        state.playing -> "Reproduciendo aquí"
        wantsPlay -> "Preparando audio…"
        else -> "En pausa"
    }
    val toggle = {
        if (snapshot != null && prepared != null) model.onlineQueueItem(QueueChoice(snapshot, prepared.id))
        else model.onlineControl(if (wantsPlay) "pause" else "play", tap = tap)
    }
    val playButton = PlaybackUiState(loaded = state.canToggle || (prepared != null && canAct), wantsPlayback = wantsPlay)
    val vertical = if (compactHeight() || track != null) 2.dp else 9.dp
    Surface(color = SurfaceColor) {
        Column {
            HorizontalDivider(color = Line)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = vertical), verticalAlignment = Alignment.CenterVertically) {
                val expand = Modifier.clickable(onClickLabel = "Abrir reproductor") { show(ListeningPanel.PLAYER) }
                val artwork = Modifier.size(48.dp).then(expand).miniCoverLabel(track?.title)
                if (track == null) AlbumArtwork(artwork)
                else CurrentCover(track, artwork, 128)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f).heightIn(min = 48.dp).wrapContentHeight().padding(end = 8.dp)) {
                    val wrapPrompt = !selected && track == null && state.connected && LocalDensity.current.fontScale > 1.15f
                    val label = track?.title ?: if (selected) "Tu reproducción online" else if (prepared != null) status else "Elige una canción"
                    val hint = if (wrapPrompt) null else (if (selected || !state.connected) status else "Hirmos") +
                        if (atEnd && remote && state.connected) " · Fin de la cola" else ""
                    MiniSongTitle(label, expand, hint, wrapPrompt)
                    if (track != null) TrackLinks(track, CreditLayout.BAR)
                }
                IconButton(onClick = { show(ListeningPanel.PLAYER) }) { Icon(ExpandIcon, "Abrir reproducción online") }
                PlayButton(playButton, toggle, Modifier.size(48.dp))
            }
            state.miniMessage()?.let { Text(it, color = Muted, fontSize = 13.sp, lineHeight = 18.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            if (network && state.manualReconnect) TextButton(onClick = model::connectOnline, modifier = Modifier.fillMaxWidth()) {
                Text("Reconectar")
            } else if (state.connected && takeHere != null) TextButton(onClick = claim, enabled = canAct,
                modifier = Modifier.fillMaxWidth()) { Text(takeHere) }
        }
    }
    if (panel != null) {
        var incidents by remember(panel, snapshot?.session) { mutableStateOf(false) }
        var volume by remember(panel, snapshot?.session) { mutableStateOf(false) }
        ExpandedPlayer(panel, { volume = false; incidents = false; show(it) },
            backToPlayer = if (volume || incidents) ({ volume = false; incidents = false }) else null) { largeType ->
            if (volume) {
                val target = tap?.takeIf { it.output == Output.LOCAL && state.ownsAudio }
                key(target?.profile, target?.target) {
                    PlayerVolume(level, change = target?.let { local ->
                        { value -> model.setVolume(local.profile, value, local.target) }
                    }, remote = remote) { volume = false }
                }
                return@ExpandedPlayer
            }
            if (incidents && snapshot != null) {
                IncidentHistory(state, track, { model.onlineControl(it, tap = tap) }) { incidents = false }
                return@ExpandedPlayer
            }
            if (panel != ListeningPanel.PLAYER && track != null && !compactHeight()) {
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CurrentCover(track, Modifier.size(40.dp), pixels = 128)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(track.title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TrackLinks(track, CreditLayout.BAR)
                    }
                    if (state.showToggle) PlayButton(playButton, toggle, Modifier.size(48.dp))
                }
                HorizontalDivider(color = Line)
            }
            state.message?.let { Text(it, fontSize = 13.sp, color = Muted, modifier = Modifier.padding(vertical = 4.dp)) }
            if (panel != ListeningPanel.QUEUE) feedback?.takeUnless { it.problem }?.let {
                Text(it.text, color = Amber, fontSize = 14.sp, lineHeight = 19.sp, maxLines = 3,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 6.dp))
            }
            if (network && state.manualReconnect) TextButton(onClick = model::connectOnline) { Text("Reconectar") }
            else if (state.connected && takeHere != null) TextButton(onClick = claim, enabled = canAct) { Text(takeHere) }
            else if (state.connecting && panel != ListeningPanel.PLAYER) Text(status, color = Muted)
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val canSeek = state.canControl && track != null && track.id == snapshot?.track && track.durationMs > 0
                val seek = { ms: Long -> model.onlineControl("seek",
                    ms.coerceIn(0, track?.durationMs ?: 0), tap) }
                val saved = device?.original(snapshot?.track)
                when (panel) {
                    ListeningPanel.QUEUE -> if (!state.connected) PanelNotice("La cola necesita conexión al reproductor.")
                        else QueuePanel(snapshot, repository, canAct, state.undoDeadline, model::onlineQueueItem,
                            if (state.canToggle || state.controlsBusy && state.showToggle) toggle else null, wantsPlay,
                            if (snapshot?.failures?.isNotEmpty() == true || state.failureDelivery != null) ({ incidents = true }) else null)
                    ListeningPanel.LYRICS -> when {
                        network -> LyricsPanel(snapshot?.track, state.positionMs, repository, if (canSeek) seek else null)
                        saved != null -> SavedLyricsPanel(saved, state.positionMs, null)
                        else -> PanelNotice("No hay una letra guardada para esta canción.")
                    }
                    ListeningPanel.PLAYER -> {
                        // Keep the transport controls in reach before spending the remaining space on the cover.
                        val compact = largeType && maxWidth < 500.dp
                        val recovery = selected && (snapshot.phase == "blocked" || snapshot.phase == "error" ||
                            state.failureDelivery?.let { it != FailureStatus.PENDING } == true)
                        val showArt = !recovery || maxHeight >= 300.dp
                        val coverFraction = when {
                            recovery || compact -> .24f
                            takeHere != null -> .36f // Reserve room for the transfer action and a two-line title.
                            else -> .43f
                        }
                        val side = minOf(328.dp, maxWidth * .8f,
                            (maxHeight * coverFraction).coerceAtLeast(112.dp))
                        // Reveal recovery even if the user scrolled down before the failure. Keep the scroll
                        // position stable while Retry-After counts down and when ordinary progress arrives.
                        val scroll = key(recovery, snapshot?.activeFailureId) { rememberScrollState() }
                        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 6.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            if (track != null && showArt)
                                CurrentCover(track, Modifier.size(side), pixels = 640)
                            if (recovery) FailureActions(state) { model.onlineControl(it, tap = tap) }
                            if (!selected) {
                                Text(status, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                if (prepared != null) PlayButton(playButton, toggle, Modifier.size(64.dp))
                                TextButton(onClick = { show(null) }) { Text("Volver al catálogo") }
                            } else {
                                Column(Modifier.fillMaxWidth()) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(status, color = Amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.weight(1f))
                                        if (track != null) FavoriteButton(track)
                                        PlayerOptions(track) { close ->
                                            VolumeOption { close(); volume = true }
                                            DropdownMenuItem(text = { Text("Incidencias recientes") },
                                                onClick = { close(); incidents = true })
                                        }
                                    }
                                    Text(track?.title ?: "Tu reproducción online", fontSize = 23.sp, lineHeight = 27.sp,
                                        fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 4.dp))
                                    if (track != null) TrackLinks(track, CreditLayout.PLAYER)
                                }
                                if (track != null) key(snapshot.anchor) {
                                    SeekControl(PlaybackUiState(positionMs = state.positionMs.coerceAtMost(track.durationMs),
                                        durationMs = track.durationMs, canSeek = canSeek), seek)
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { model.onlineControl("previous", tap = tap) }, enabled = state.canControl) {
                                        Icon(PreviousIcon, "Anterior", Modifier.size(30.dp))
                                    }
                                    PlayButton(playButton, toggle, Modifier.size(64.dp))
                                    IconButton(onClick = { model.onlineControl("next", tap = tap) }, enabled = state.canControl &&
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
        title = { Text("Reemplazar la cola") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Esta cola tiene cambios manuales. Continuar sustituirá esos cambios.")
                if (state.canAppendInstead) TextButton(onClick = model::appendToOnlineQueue, enabled = canAct) {
                    Text("Añadir a la cola actual")
                }
            }
        },
        confirmButton = { TextButton(onClick = model::confirmOnlineReplacement, enabled = canAct) { Text("Reemplazar") } },
        dismissButton = { TextButton(onClick = model::keepOnlineQueue) { Text("Conservar cola") } })
}
