package org.hirmos.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.hirmos.android.network.*

@Composable
internal fun PanelNotice(message: String, enabled: Boolean = true, retry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(message, color = Muted, textAlign = TextAlign.Center)
        if (retry != null) TextButton(onClick = retry, enabled = enabled) { Text("Reintentar") }
    }
}

@Composable
internal fun LyricsPanel(track: String?, positionMs: Long, repository: OnlineRepository, seek: ((Long) -> Unit)?) {
    if (track == null) {
        PanelNotice("Elige una canción para ver su letra.")
        return
    }
    key(track) {
        var lyrics by remember { mutableStateOf<Lyrics?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var retry by remember { mutableIntStateOf(0) }
        var enabled by remember { mutableStateOf(false) }
        LaunchedEffect(retry) {
            error = null
            enabled = false
            try {
                val result = repository.lyrics(track)
                if (result.temporary) error = "No pudimos consultar la letra." else lyrics = result
            } catch (failure: OnlineFailure) {
                error = failure.userMessage
                delay(failure.retryAfterMs)
            }
            enabled = true
        }
        val doc = lyrics
        when {
            error != null -> PanelNotice(error.orEmpty(), enabled) { retry++ }
            doc == null -> PanelNotice("Cargando letra…")
            doc.lines.isEmpty() -> PanelNotice("No hay letra para esta canción.")
            else -> LyricLines(doc, positionMs, seek)
        }
    }
}

@Composable
internal fun LyricLines(doc: Lyrics, positionMs: Long, seek: ((Long) -> Unit)?) {
    val list = rememberLazyListState()
    val dragging by list.interactionSource.collectIsDraggedAsState()
    var follow by remember { mutableStateOf(true) }
    val active = doc.activeLine(positionMs)
    LaunchedEffect(dragging) { if (dragging) follow = false }
    LaunchedEffect(active, follow) {
        if (follow && active >= 0) list.animateScrollToItem((active - 1).coerceAtLeast(0))
    }
    Column(Modifier.fillMaxSize()) {
        if (doc.synced && !follow) TextButton(onClick = { follow = true },
            modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Seguir letra") }
        LazyColumn(state = list, modifier = Modifier.weight(1f), contentPadding = PaddingValues(vertical = 16.dp)) {
            itemsIndexed(doc.lines) { index, line ->
                val ms = doc.seekPosition(index)
                val action = if (ms == null || seek == null || line.text.isBlank()) Modifier else
                    Modifier.clickable(role = Role.Button, onClickLabel = "Reproducir desde " + time(ms)) {
                        follow = true
                        seek(ms)
                    }.heightIn(min = 48.dp)
                val current = active == index
                val words = current && line.words.isNotEmpty() && line.words.joinToString("") { it.text } == line.text
                val lineColor = when {
                    current -> Amber
                    !doc.synced -> TextColor
                    else -> Muted
                }
                val text = buildAnnotatedString {
                    if (!words) append(line.text) else {
                        val moment = positionMs + doc.adjustmentMs
                        line.words.forEach { word ->
                            val color = if (word.startMs <= moment) Amber else TextColor
                            withStyle(SpanStyle(color = color)) { append(word.text) }
                        }
                    }
                }
                Text(text, Modifier.fillMaxWidth().then(action).wrapContentHeight().padding(vertical = 6.dp),
                    color = lineColor, fontWeight = if (doc.synced) FontWeight.Bold else FontWeight.Medium,
                    fontSize = 21.sp, lineHeight = 28.sp)
            }
        }
    }
}
