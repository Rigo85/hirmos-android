package org.hirmos.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import org.hirmos.android.playback.LabCatalog

@UnstableApi
@Composable
internal fun MiniPlayer(state: PlaybackUiState, model: PlaybackViewModel, expand: () -> Unit, showQueue: () -> Unit) {
    Surface(color = SurfaceColor) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Canvas(Modifier.fillMaxWidth().height(2.dp)) {
                drawRect(Line)
                if (state.loaded) drawRect(Amber, size = size.copy(width = size.width *
                    (state.positionMs.toFloat() / state.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)))
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 52.dp).clickable(enabled = state.loaded,
                    role = Role.Button, onClickLabel = "Abrir Reproduciendo ahora", onClick = expand)
                    .semantics(mergeDescendants = true) { contentDescription = "Abrir Reproduciendo ahora" },
                    verticalAlignment = Alignment.CenterVertically) {
                    AlbumArtwork(Modifier.size(44.dp))
                    Column(Modifier.weight(1f).padding(start = 12.dp, end = 4.dp)) {
                        Text(currentTitle(state), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (state.loaded) "Audio local de prueba" else state.status, color = Muted,
                            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 3.dp))
                    }
                }
                PlayButton(state, model::toggle, Modifier.size(48.dp))
                IconButton(onClick = showQueue, modifier = Modifier.size(48.dp)) {
                    Icon(QueueIcon, "Abrir cola", tint = Muted)
                }
            }
        }
    }
}

@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NowPlaying(state: PlaybackUiState, model: PlaybackViewModel, warning: String?,
    collapse: () -> Unit, showQueue: () -> Unit, showAbout: () -> Unit, closeView: () -> Unit, connectOnline: () -> Unit) {
    Scaffold(containerColor = Background, topBar = {
        TopAppBar(title = {
            Column {
                Eyebrow("REPRODUCIENDO AHORA")
                Text("Prueba de continuidad", color = Muted, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
        }, navigationIcon = {
            IconButton(onClick = collapse, modifier = Modifier.size(48.dp)) { Icon(DownIcon, "Contraer reproductor") }
        }, actions = { PlayerMenu(showAbout, closeView, connectOnline) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Background))
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            val landscape = maxWidth > maxHeight
            val artworkSize = if (landscape) (maxHeight * .72f).coerceIn(120.dp, 240.dp)
                else minOf(maxWidth - 64.dp, maxHeight * .40f).coerceIn(120.dp, 280.dp)
            if (landscape) {
                Row(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                    AlbumArtwork(Modifier.size(artworkSize))
                    PlaybackDetails(state, model, warning, showQueue, Modifier.weight(1f))
                }
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    AlbumArtwork(Modifier.size(artworkSize))
                    Spacer(Modifier.height(28.dp))
                    PlaybackDetails(state, model, warning, showQueue, Modifier.widthIn(max = 480.dp).fillMaxWidth())
                }
            }
        }
    }
}

@UnstableApi
@Composable
private fun PlaybackDetails(state: PlaybackUiState, model: PlaybackViewModel, warning: String?,
    showQueue: () -> Unit, modifier: Modifier) {
    Column(modifier) {
        Text(currentTitle(state), fontSize = 26.sp, lineHeight = 31.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() })
        Text("Audio local de prueba", color = Muted, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
        Text(state.status, color = if (state.playing) Amber else Muted, fontSize = 12.sp,
            modifier = Modifier.padding(top = 10.dp))
        PlaybackNotice(state, warning, model::connect, Modifier.padding(top = 12.dp))
        Spacer(Modifier.height(14.dp))
        // A changed item destroys the in-flight gesture. Never seek the next item
        // with a position dragged for the previous one.
        key(state.index) { SeekControl(state, model::seek) }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = model::previous, enabled = state.loaded, modifier = Modifier.size(56.dp)) {
                Icon(PreviousIcon, "Anterior", modifier = Modifier.size(28.dp))
            }
            PlayButton(state, model::toggle, Modifier.size(64.dp))
            IconButton(onClick = model::next, enabled = state.loaded && state.canNext, modifier = Modifier.size(56.dp)) {
                Icon(NextIcon, "Siguiente", modifier = Modifier.size(28.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            val repeatLabel = when (state.repeatMode) {
                Player.REPEAT_MODE_ONE -> "Repetir pista"
                Player.REPEAT_MODE_ALL -> "Repetir cola"
                else -> "Repetición desactivada"
            }
            IconButton(onClick = model::cycleRepeat, enabled = state.loaded,
                modifier = Modifier.size(48.dp).semantics {
                    stateDescription = repeatLabel
                }) {
                Box {
                    Icon(RepeatIcon, repeatLabel, tint = if (state.repeatMode == Player.REPEAT_MODE_OFF) Muted else Amber)
                    if (state.repeatMode == Player.REPEAT_MODE_ONE)
                        Text("1", color = Amber, fontSize = 9.sp, modifier = Modifier.align(Alignment.Center))
                }
            }
            TextButton(onClick = showQueue, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(QueueIcon, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Cola", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun PlayButton(state: PlaybackUiState, toggle: () -> Unit, modifier: Modifier) {
    FilledIconButton(onClick = toggle, enabled = state.loaded, modifier = modifier,
        shape = RoundedCornerShape(14.dp), colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = Amber, contentColor = Background,
            disabledContainerColor = Amber.copy(alpha = .25f), disabledContentColor = Background)) {
        Icon(if (state.wantsPlayback) PauseIcon else PlayIcon,
            if (state.wantsPlayback) "Pausar" else "Reproducir", modifier = Modifier.size(28.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SeekControl(state: PlaybackUiState, seek: (Long) -> Unit) {
    var seeking by remember { mutableStateOf<Float?>(null) }
    val duration = state.durationMs.coerceAtLeast(1).toFloat()
    val slider = key(duration) { rememberSliderState(trackRange = 0f..duration) }
    LaunchedEffect(state.positionMs, seeking, duration) {
        slider.value = (seeking ?: state.positionMs.toFloat()).coerceIn(0f, duration)
    }
    Column {
        Slider(state = slider, enabled = state.canSeek,
            onValueChange = { seeking = it; slider.value = it },
            onValueChangeFinished = { seeking?.let { seek(it.toLong()) }; seeking = null },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                contentDescription = "Posición de reproducción"
                stateDescription = "${time(seeking?.toLong() ?: state.positionMs)} de ${time(state.durationMs)}"
            },
            thumb = { Box(Modifier.size(14.dp).background(if (state.canSeek) Amber else Muted, CircleShape)) },
            track = {
                Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                    val y = size.height / 2
                    drawLine(SurfaceRaised, Offset(0f, y), Offset(size.width, y), size.height, StrokeCap.Round)
                    drawLine(if (state.canSeek) Amber else Muted, Offset(0f, y),
                        Offset(size.width * (slider.value / duration).coerceIn(0f, 1f), y), size.height, StrokeCap.Round)
                }
            })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(time(seeking?.toLong() ?: state.positionMs), color = Muted, fontSize = 12.sp)
            Text(time(state.durationMs), color = Muted, fontSize = 12.sp)
        }
    }
}

private fun currentTitle(state: PlaybackUiState) = if (state.loaded)
    LabCatalog.titles.getOrElse(state.index) { "Elige una canción" } else "Preparando reproductor…"
internal fun time(ms: Long): String = "%d:%02d".format(ms / 60_000, (ms / 1000) % 60)
