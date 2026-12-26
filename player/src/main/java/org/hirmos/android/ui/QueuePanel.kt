package org.hirmos.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import kotlinx.coroutines.delay
import org.hirmos.android.network.*
import org.hirmos.android.online.PlaybackSnapshot
import org.hirmos.android.online.QueueChoice

private const val PAGE_SIZE = 50

/** Only the page in view needs metadata. Duplicate tracks retain their own selection ID. */
@Composable
internal fun QueuePanel(snapshot: PlaybackSnapshot?, repository: OnlineRepository, canSelect: Boolean,
    select: (QueueChoice) -> Unit) {
    if (snapshot == null || snapshot.queue.isEmpty()) {
        PanelNotice(if (snapshot == null) "Esperando la cola…" else "La cola está vacía.")
        return
    }
    val total = snapshot.queue.size
    val current = remember(snapshot.queue, snapshot.anchor.item) { snapshot.index }
    val here = current.coerceAtLeast(0) / PAGE_SIZE
    var page by remember(snapshot.session, snapshot.queueRevision) { mutableIntStateOf(here) }
    val start = page * PAGE_SIZE
    val end = minOf(start + PAGE_SIZE, total)
    Column(Modifier.fillMaxSize()) {
        if (total > PAGE_SIZE) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { page-- }, enabled = start > 0) { Icon(PreviousIcon, "Página anterior") }
            if (page == here) Text("${start + 1}–$end de $total", color = Muted, style = MaterialTheme.typography.labelLarge)
            else TextButton(onClick = { page = here }) { Text("Ir a la actual") }
            IconButton(onClick = { page++ }, enabled = end < total) { Icon(NextIcon, "Página siguiente") }
        }
        key(snapshot.session, snapshot.queueRevision, page) {
            val rows = snapshot.queue.subList(start, end)
            val list = rememberLazyListState(initialFirstVisibleItemIndex = if (here == page)
                (current - start - 1).coerceAtLeast(0) else 0)
            var result by remember { mutableStateOf<TrackLookup?>(null) }
            var error by remember { mutableStateOf<String?>(null) }
            var retry by remember { mutableIntStateOf(0) }
            var enabled by remember { mutableStateOf(false) }
            LaunchedEffect(retry) {
                enabled = false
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
                enabled = true
            }
            error?.let { message ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(message, Modifier.weight(1f), fontSize = 13.sp, color = Muted)
                    TextButton(onClick = { retry++ }, enabled = enabled) { Text("Reintentar") }
                }
            }
            val loaded = result
            if (loaded == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            val compact = LocalDensity.current.fontScale >= 1.3f
            LazyColumn(state = list, modifier = Modifier.weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
                itemsIndexed(rows, key = { _, item -> item.id }) { i, item ->
                    val track = loaded?.found?.get(item.track)
                    val active = item.id == snapshot.anchor.item
                    val label = when {
                        track != null -> track.title
                        loaded == null && error == null -> "Cargando…"
                        loaded != null && item.track in loaded.missing -> "Fuera del catálogo"
                        else -> "Datos no disponibles"
                    }
                    val choice = if (active || track == null) Modifier else Modifier.clickable(
                        enabled = canSelect, role = Role.Button, onClickLabel = "Ir a $label") {
                        select(QueueChoice(snapshot, item.id))
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp)
                        .background(if (active) MaterialTheme.colorScheme.primaryContainer else SurfaceColor, RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(choice.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text((start + i + 1).toString(), color = if (active) Amber else Muted, fontSize = 12.sp)
                            if (!compact && track != null) CatalogArtwork(track.cover, label, Modifier.size(40.dp), pixels = 128)
                        }
                        Column(Modifier.weight(1f)) {
                            if (active) Eyebrow("ACTUAL")
                            Text(label, fontWeight = FontWeight.SemiBold, color = if (active) Amber else TextColor,
                                maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 15.sp, lineHeight = 20.sp,
                                modifier = Modifier.fillMaxWidth().then(choice).heightIn(min = 26.dp).wrapContentHeight())
                            if (track != null) TrackLinks(track)
                        }
                        if (track != null && !compact) Text(time(track.durationMs), color = Muted, fontSize = 12.sp,
                            modifier = choice.heightIn(min = 48.dp).wrapContentHeight())
                    }
                }
            }
        }
    }
}
