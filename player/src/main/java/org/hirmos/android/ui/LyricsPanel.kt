package org.hirmos.android.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll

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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    val timing = repository.timing
    key(track, timing) {
        var lyrics by remember { mutableStateOf<Lyrics?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var retry by remember { mutableIntStateOf(0) }
        var enabled by remember { mutableStateOf(false) }
        LaunchedEffect(retry) {
            error = null
            enabled = false
            try {
                val result = timing.load(track)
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
            doc.synced -> OnlineLyrics(track, doc, timing, positionMs, seek)
            else -> LyricLines(doc, positionMs, seek)
        }
    }
}

@Composable
private fun OnlineLyrics(track: String, doc: Lyrics, timing: LyricAdjustments, positionMs: Long, seek: ((Long) -> Unit)?) {
    val adjustments by timing.state.collectAsStateWithLifecycle()
    val edit = adjustments[track]
    val shift = edit?.desired ?: doc.adjustmentMs
    val preview = remember(doc, shift) { doc.withAdjustment(shift) }
    val left = retryCountdown(edit?.retryAt ?: 0)
    val notice = when (edit?.phase) {
        SavePhase.SAVING -> "Guardando…"
        SavePhase.SAVED -> "Guardado"
        SavePhase.CHECKING -> "Comprobando el ajuste de la cuenta…"
        SavePhase.FAILED -> "No se guardó. Comprueba la conexión."
        SavePhase.CHANGED -> "El ajuste cambió en otro equipo."
        null -> null
    }
    LyricsWithTiming(preview, positionMs, seek, "Tu cuenta", notice,
        retry = if (edit?.phase in setOf(SavePhase.FAILED, SavePhase.CHANGED)) ({
            TextButton(onClick = { timing.retry(track) }, enabled = left == 0L) {
                Text(when {
                    left > 0 -> "Reintentar en $left s"
                    edit?.phase == SavePhase.CHANGED -> "Guardar mi ajuste"
                    else -> "Comprobar y reintentar"
                })
            }
        }) else null,
        enabled = edit?.phase != SavePhase.CHECKING) { timing.step(track, doc, it) }
}

@Composable
internal fun LyricsWithTiming(doc: Lyrics, positionMs: Long, seek: ((Long) -> Unit)?, scope: String,
    notice: String?, retry: (@Composable () -> Unit)? = null, enabled: Boolean, offline: Boolean = false, step: (Long) -> Unit) {
    if (!doc.synced) {
        LyricLines(doc, positionMs, seek)
        return
    }
    val compact = compactHeight()
    var open by remember(compact) { mutableStateOf(!compact && offline) }
    val value = doc.adjustmentMs
    val display = String.format(java.util.Locale.forLanguageTag("es"), "%+.1f s", value / 1000.0)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val ceiling = (maxHeight * .6f).coerceAtLeast(48.dp)
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().heightIn(max = ceiling).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally) {
                TextButton(onClick = { open = !open }) {
                    Text(if (open) "Sincronía · $scope" else if (value == 0L) "Ajustar sincronía" else "Sincronía · $display")
                    Icon(if (open) DownIcon else ExpandIcon, if (open) "Cerrar ajuste" else "Mostrar ajuste")
                }
                if (open) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceEvenly) {
                        IconButton(enabled = enabled && value > -30_000, onClick = { step(-100L) },
                            modifier = Modifier.semantics { contentDescription = "Retrasar 0,1 s" }) {
                            Text("−", fontSize = 22.sp)
                        }
                        TextButton(enabled = enabled && value != 0L, onClick = { step(0L) },
                            modifier = Modifier.weight(1f, fill = false).semantics { contentDescription = "Restablecer · $display" }) {
                            Text(display, color = Amber, textAlign = TextAlign.Center)
                        }
                        IconButton(enabled = enabled && value < 30_000, onClick = { step(100L) },
                            modifier = Modifier.semantics { contentDescription = "Adelantar 0,1 s" }) {
                            Text("+", fontSize = 22.sp)
                        }
                    }
                    Text("Cada toque ajusta 0,1 s. Toca el valor para restablecer.", color = Muted, fontSize = 13.sp,
                        lineHeight = 18.sp, textAlign = TextAlign.Center)
                }
                if (notice != null && (open || retry != null))
                    Text(notice, fontSize = 13.sp, lineHeight = 18.sp, color = if (retry != null) Amber else Muted)
                retry?.invoke()
            }
            HorizontalDivider(color = Line)
            Box(Modifier.weight(1f)) { LyricLines(doc, positionMs, seek) }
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
