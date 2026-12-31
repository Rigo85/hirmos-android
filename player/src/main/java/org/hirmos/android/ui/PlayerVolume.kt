package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.playback.Level
import kotlin.math.roundToInt

@Composable
internal fun VolumeOption(open: () -> Unit) {
    DropdownMenuItem(text = { Text("Volumen de Hirmos") }, onClick = open)
}

/** Render in the existing sheet. The key at the call site retires any gesture on transfer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerVolume(level: Level, change: ((Int) -> Unit)?, remote: Boolean = false, back: () -> Unit) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val value = drag ?: level.percent.toFloat()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Volumen de Hirmos", fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            TextButton(onClick = back) { Text("Volver") }
        }
        if (change == null) {
            Text(if (remote) "La música suena en otro dispositivo. Ajusta el volumen allí."
                else "El volumen estará disponible cuando reproduzcas aquí.", color = Muted)
        } else {
            Text("${value.roundToInt()} %", fontSize = 28.sp, color = Amber, fontWeight = FontWeight.Bold)
            val slider = rememberSliderState(trackRange = 0f..100f)
            LaunchedEffect(level.percent, drag) { slider.value = drag ?: level.percent.toFloat() }
            Slider(state = slider, onValueChange = { drag = it; slider.value = it },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                    contentDescription = "Volumen de Hirmos en este dispositivo"
                    stateDescription = "${value.roundToInt()} %"
                }, onValueChangeFinished = {
                    drag?.let { change(it.roundToInt()) }
                    drag = null
                })
            OutlinedButton(onClick = { change(level.toggle) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (level.percent == 0) "Restaurar ${level.audible} %" else "Silenciar")
            }
            Text("Este ajuste solo afecta a Hirmos. Los botones del teléfono cambian el volumen multimedia de Android.",
                color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}
