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
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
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
    val pause = current && playing
    CollectionActions(if (pause) "Pausar" else if (current) "Reanudar" else "Reproducir",
        enabled, canShuffle, play, shuffle, pause, shuffled)
}

// Online shuffle starts a new selection. Only the local queue exposes a persistent switch.
@Composable
internal fun CollectionActions(label: String, enabled: Boolean, canShuffle: Boolean,
    play: () -> Unit, shuffle: () -> Unit, pause: Boolean = false, shuffled: Boolean? = null) {
    val local = shuffled != null
    val shape = RoundedCornerShape(12.dp)
    val padding = 6.dp
    val inner = PaddingValues(horizontal = padding, vertical = 8.dp)
    val icon = 24.dp
    val gap = 6.dp
    val space = 8.dp
    val style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold)
    val measure = rememberTextMeasurer()
    val frame = if (local) Modifier else Modifier.widthIn(max = 470.dp)
    BoxWithConstraints(frame.fillMaxWidth().padding(vertical = if (local) 8.dp else 16.dp)) {
        // Reserve all local states so a pause can't move the control under a finger.
        val labels = if (local) listOf("Reproducir", "Pausar", "Reanudar", "Aleatorio") else listOf(label, "Aleatorio")
        val density = LocalDensity.current
        val chrome = with(density) { padding.roundToPx() * 2 + icon.roundToPx() + gap.roundToPx() }
        val half = (constraints.maxWidth - with(density) { space.roundToPx() }) / 2
        val stack = labels.any { measure.measure(it, style, softWrap = false).size.width + chrome > half }
        val textBounds = Constraints(maxWidth = ((if (stack) constraints.maxWidth else half) - chrome).coerceAtLeast(1))
        val textHeight = labels.maxOf { measure.measure(it, style, constraints = textBounds).size.height }
        val minimum = with(density) { maxOf(48.dp, textHeight.toDp() + 16.dp) }
        val buttons = @Composable { cell: Modifier ->
            val button = cell.heightIn(min = minimum)
            Button(onClick = play, enabled = enabled, shape = shape, contentPadding = inner, modifier = button) {
                Icon(if (pause) PauseIcon else PlayIcon, null, Modifier.size(icon))
                Spacer(Modifier.width(gap))
                Text(label, style = style)
            }
            OutlinedButton(onClick = shuffle, enabled = enabled && canShuffle, shape = shape, contentPadding = inner,
                modifier = if (shuffled != null) button.shuffleState(shuffled) else button,
                border = BorderStroke(1.dp, if (shuffled == true) Amber else Muted.copy(alpha = .5f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (shuffled == true) Amber.copy(alpha = .12f) else androidx.compose.ui.graphics.Color.Transparent,
                    contentColor = if (shuffled == true) Amber else TextColor)) {
                ShuffleMark(shuffled == true)
                Spacer(Modifier.width(gap))
                Text("Aleatorio", style = style)
            }
        }
        if (stack) Column(verticalArrangement = Arrangement.spacedBy(space)) { buttons(Modifier.fillMaxWidth()) }
        else Row(horizontalArrangement = Arrangement.spacedBy(space)) { buttons(Modifier.weight(1f)) }
    }
}
