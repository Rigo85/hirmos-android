package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.hirmos.android.network.*
import org.hirmos.android.online.*

private const val PAGE_SIZE = 50

/** Only fetch the visible page. Commands use occurrence IDs, including for unavailable tracks. */
@Composable
internal fun QueuePanel(snapshot: PlaybackSnapshot?, repository: OnlineRepository, canSelect: Boolean,
    deadline: Long?, select: (QueueChoice) -> Unit, toggle: (() -> Unit)?, playing: Boolean,
    incidents: (() -> Unit)? = null) {
    if (snapshot == null) {
        PanelNotice("Esperando la cola…")
        return
    }
    val tools = LocalQueue.current
    val basis = snapshot.queueBasis
    val editor = remember(basis) { QueueEditor() }
    val total = snapshot.queue.size
    val current = remember(snapshot.queue, snapshot.anchor.item) { snapshot.index }
    val past = if (current >= 0) current else snapshot.pastCount
    val firstPending = snapshot.upcomingStart
    var history by remember(snapshot.session) { mutableStateOf(false) }
    val first = if (history || past == total) 0 else past
    val here = ((past - first).coerceAtMost((total - first - 1).coerceAtLeast(0))) / PAGE_SIZE
    var page by remember(snapshot.session, snapshot.queueRevision, first) { mutableIntStateOf(here) }
    val start = first + page * PAGE_SIZE
    val end = minOf(start + PAGE_SIZE, total)
    val enabled = canSelect && tools?.enabled == true
    var pending by remember(snapshot.session) { mutableStateOf<QueueConfirmation?>(null) }
    val confirm: (QueueConfirmation) -> Unit = { pending = it }
    val send: (QueueOperation) -> Unit = { op ->
        editor.reset()
        tools?.edit(QueueEdit(basis, op))
    }
    BackHandler(editor.editing && pending == null) { editor.back() }
    pending?.let { dialog ->
        val valid = dialog.edit.basis == basis
        QueueAlert(dialog.title, if (valid) dialog.explanation else CHANGED_QUEUE, close = { pending = null },
            confirm = if (valid) dialog.action else null, enabled = !valid || enabled) {
            pending = null
            if (valid) tools?.edit(dialog.edit)
        }
    }
    Column(Modifier.fillMaxSize()) {
        QueueToolbar(snapshot, editor, enabled, deadline, past, history, { history = !history }, confirm, send, incidents)
        if (total == 0) {
            PanelNotice("La cola está vacía.")
            return@Column
        }
        if (total - first > PAGE_SIZE) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (page > 0) page-- }, enabled = start > first) { Icon(PreviousIcon, "Página anterior") }
            if (page == here) Text("${start + 1}–$end de $total", color = Muted, style = MaterialTheme.typography.labelLarge)
            else TextButton(onClick = { page = here }) { Text(if (current >= 0) "Ir a la actual" else "Volver") }
            IconButton(onClick = { if (end < total) page++ }, enabled = end < total) { Icon(NextIcon, "Página siguiente") }
        }
        key(snapshot.session, snapshot.queueRevision, start) {
            val rows = snapshot.queue.subList(start, end)
            val list = rememberLazyListState(initialFirstVisibleItemIndex = if (here == page)
                (current - start - 1).coerceAtLeast(0) else 0)
            var result by remember { mutableStateOf<TrackLookup?>(null) }
            var error by remember { mutableStateOf<String?>(null) }
            var retry by remember { mutableIntStateOf(0) }
            var retryReady by remember { mutableStateOf(false) }
            LaunchedEffect(retry) {
                retryReady = false
                error = null
                val wait = try {
                    val ids = rows.map { it.track }.distinct()
                    val loaded = repository.lookup(ids)
                    result = loaded
                    if (ids.any { it !in loaded.found && it !in loaded.missing }) error = "Faltan datos de algunas canciones."
                    loaded.retryAfterMs
                } catch (failure: OnlineFailure) {
                    error = failure.userMessage
                    failure.retryAfterMs
                }
                delay(wait)
                retryReady = true
            }
            error?.let { message ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(message, Modifier.weight(1f), fontSize = 13.sp, color = Muted)
                    TextButton(onClick = { retry++ }, enabled = retryReady) { Text("Reintentar") }
                }
            }
            val loaded = result
            if (loaded == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(state = list, modifier = Modifier.weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
                itemsIndexed(rows, key = { _, item -> item.id }) { i, item ->
                    val index = start + i
                    val upcoming = index >= firstPending
                    val track = loaded?.found?.get(item.track)
                    val label = when {
                        track != null -> track.title
                        loaded == null && error == null -> "Cargando…"
                        loaded != null && item.track in loaded.missing -> "Fuera del catálogo"
                        else -> "Datos no disponibles"
                    }
                    val heading = when {
                        index < past && i == 0 -> "ANTERIORES"
                        !upcoming -> null
                        i == 0 || index == firstPending || item.priority != snapshot.queue[index - 1].priority ->
                            if (item.priority) "TUS SIGUIENTES" else "DESPUÉS"
                        else -> null
                    }
                    if (i == 0 && page == here && snapshot.repeat == "all") {
                        Text("Al terminar se repetirá toda la cola, incluidas las anteriores.", color = Muted,
                            fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(6.dp))
                    }
                    if (heading != null) Box(Modifier.padding(start = 6.dp, top = 14.dp, bottom = 6.dp)) { Eyebrow(heading) }
                    key(basis) {
                        QueueRow(snapshot, editor, item, index, upcoming, track, label, enabled, select, send, confirm,
                            toggle, playing)
                    }
                    if (index + 1 < end) HorizontalDivider(color = Line)
                }
            }
        }
    }
}

@Composable
private fun QueueRow(snapshot: PlaybackSnapshot, editor: QueueEditor, item: QueueEntry, index: Int, upcoming: Boolean,
    track: RemoteTrack?, label: String, enabled: Boolean, select: (QueueChoice) -> Unit,
    send: (QueueOperation) -> Unit, confirm: (QueueConfirmation) -> Unit, toggle: (() -> Unit)?, playing: Boolean) {
    val active = item.id == snapshot.anchor.item
    val checked = item.id in editor.selected
    val jump = { select(QueueChoice(snapshot, item.id)) }
    val choice = when {
        editor.editing -> Modifier
        active && toggle != null -> Modifier.clickable(enabled = enabled, role = Role.Button,
            onClickLabel = if (playing) "Pausar" else "Reanudar", onClick = toggle)
        active || track == null -> Modifier
        else -> Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = "Ir a $label", onClick = jump)
    }
    val touch = when {
        !upcoming || !editor.editing -> Modifier
        editor.placing -> if (checked) Modifier else Modifier.clickable(enabled = enabled, role = Role.Button,
            onClickLabel = "Mover antes de $label") {
            send(QueueOperation.Move(editor.selected.toList(), item.id, item.priority))
        }
        else -> Modifier.toggleable(checked, enabled, role = Role.Checkbox) { editor.toggle(item.id) }
            .semantics { contentDescription = "Seleccionar $label" }
    }
    val highlight = active || checked
    val commands: @Composable (() -> Unit) -> Unit = { close ->
        QueueRowCommands(snapshot, editor, item, label, upcoming, enabled, send, confirm, close)
    }
    SongRow(label, track?.let { time(it.durationMs) }, highlight, titleAction = choice,
        modifier = Modifier.background(if (highlight) MaterialTheme.colorScheme.primaryContainer else SurfaceColor,
            RoundedCornerShape(8.dp)).then(touch).padding(start = 4.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
        position = index + 1, total = snapshot.queue.size, ranked = true, currentEntry = active,
        leading = {
            when {
                !editor.editing && active && toggle != null -> {
                    val action = if (playing) "Pausar" else "Reanudar"
                    val symbol = if (playing) PauseIcon else PlayIcon
                    if (track != null) TrackPlayCover(track, action, enabled, true, toggle, symbol)
                    else IconButton(onClick = toggle, enabled = enabled) { Icon(symbol, "$action $label", tint = Amber) }
                }
                !editor.editing && track != null && !active ->
                    TrackPlayCover(track, "Reproducir", enabled, false, jump)
                else -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (track != null) CatalogArtwork(track.cover, label, Modifier.size(40.dp), pixels = 128)
                    else AlbumArtwork(Modifier.size(40.dp))
                }
            }
        },
        credits = {
            if (track != null) {
                if (editor.editing) Text(track.artist, color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
                else TrackLinks(track)
            }
        },
        trailing = {
            when {
                editor.editing -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (editor.placing && upcoming && !checked) Icon(QueueIcon, null, tint = Amber)
                    else if (upcoming) Checkbox(checked, onCheckedChange = null, enabled = enabled)
                }
                track != null -> SongOptions(track, queueCommands = commands)
                else -> MissingQueueMenu(label, index + 1, commands)
            }
        })
}
