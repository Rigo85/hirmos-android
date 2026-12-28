package org.hirmos.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private fun Modifier.shuffleState(active: Boolean) = semantics {
    toggleableState = ToggleableState(active)
    stateDescription = if (active) "Activado" else "Desactivado"
}

@Composable
private fun ShuffleMark(active: Boolean, description: String? = null) {
    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
        Icon(ShuffleIcon, description, Modifier.size(20.dp))
        if (active) Box(Modifier.size(4.dp).align(Alignment.BottomCenter).background(Amber, CircleShape))
    }
}

@Composable
internal fun LocalShuffleIcon(active: Boolean, enabled: Boolean, change: () -> Unit) {
    IconToggleButton(checked = active, enabled = enabled, onCheckedChange = { change() },
        modifier = Modifier.shuffleState(active).size(48.dp),
        colors = IconButtonDefaults.iconToggleButtonColors(contentColor = Muted, checkedContentColor = Amber)) {
        ShuffleMark(active, "Aleatorio")
    }
}

@Composable
internal fun LocalPlaybackControls(
    enabled: Boolean, canShuffle: Boolean, current: Boolean, playing: Boolean, shuffled: Boolean,
    play: () -> Unit, shuffle: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val inner = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
    val pause = current && playing
    val transport = @Composable { modifier: Modifier ->
        Button(onClick = play, enabled = enabled, shape = shape, contentPadding = inner,
            modifier = modifier.heightIn(min = 48.dp)) {
            Icon(if (pause) PauseIcon else PlayIcon, null, Modifier.size(24.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (pause) "Pausar" else if (current) "Reanudar" else "Reproducir",
                fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
    val mode = @Composable { modifier: Modifier ->
        OutlinedButton(onClick = shuffle, enabled = enabled && canShuffle, shape = shape, contentPadding = inner,
            modifier = modifier.heightIn(min = 48.dp).shuffleState(shuffled),
            border = BorderStroke(1.dp, if (shuffled) Amber else Muted.copy(alpha = .5f)),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (shuffled) Amber.copy(alpha = .12f) else Background,
                contentColor = if (shuffled) Amber else TextColor)) {
            ShuffleMark(shuffled)
            Spacer(Modifier.width(6.dp))
            Text("Aleatorio", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        if (maxWidth / LocalDensity.current.fontScale < 276.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                transport(Modifier.fillMaxWidth())
                mode(Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                transport(Modifier.weight(1f))
                mode(Modifier.weight(1f))
            }
        }
    }
}
