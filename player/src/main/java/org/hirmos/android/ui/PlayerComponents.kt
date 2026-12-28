package org.hirmos.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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

internal fun time(ms: Long): String = "%d:%02d".format(ms / 60_000, (ms / 1000) % 60)
