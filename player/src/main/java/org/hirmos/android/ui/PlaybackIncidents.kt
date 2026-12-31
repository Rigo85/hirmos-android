package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.RemoteTrack
import org.hirmos.android.online.AudioNotice
import org.hirmos.android.online.FailureStatus
import org.hirmos.android.online.OnlinePlaybackState
import java.text.DateFormat
import java.util.Date

/** Actions that belong to the renderer remain available when the track lookup itself failed. */
@Composable
internal fun PlayerOptions(track: RemoteTrack?, commands: @Composable (() -> Unit) -> Unit) {
    if (track != null) {
        SongOptions(track, player = true, compact = true, playerCommands = commands)
        return
    }
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(MoreIcon, "Opciones de reproducción", tint = Muted) }
        DropdownMenu(expanded, { expanded = false }, containerColor = SurfaceRaised) {
            commands { expanded = false }
        }
    }
}

/** Derive the note from the current state. A resolved incident must not cover the next track. */
internal fun OnlinePlaybackState.miniMessage(): String? {
    message?.let { return it }
    val current = snapshot ?: return null
    if (!connected || !hasPlayer) return null
    if (failureDelivery != null && failureDelivery != FailureStatus.PENDING)
        return "Abre el reproductor para revisar el fallo de audio."
    if (current.phase != "blocked" && current.phase != "error") return null
    val outcome = current.failures.firstOrNull { it.id == current.activeFailureId }?.outcome
    return when {
        current.failureCode == "authentication" -> "Acceso al audio rechazado. Revisa tu cuenta."
        retryWaitMs > 0L -> "El servidor pide esperar. Podrás reintentar en $retrySeconds s."
        outcome == "limit" -> "Varios fallos seguidos. Revisa las incidencias del reproductor."
        current.failureCode == "not_found" -> "No se encontró el archivo. Elige otra pista o revisa el reproductor."
        else -> "Abre el reproductor para reintentar o elige otra pista."
    }
}

private val OnlinePlaybackState.retrySeconds get() = (retryWaitMs + 999) / 1000

@Composable
internal fun FailureActions(state: OnlinePlaybackState, send: (String) -> Unit) {
    val snapshot = state.snapshot ?: return
    if (state.failureDelivery == FailureStatus.QUEUE_CHANGED)
        Text("Cambió el orden o la repetición. Confirmar el fallo podría pasar a otra canción.", color = Muted)
    if (state.failureDelivery == FailureStatus.REFUSED)
        Text("El servidor rechazó el aviso. Revisa la conexión o elige otra canción.", color = Muted)
    if (state.failureDelivery in setOf(FailureStatus.UNCERTAIN, FailureStatus.QUEUE_CHANGED))
        OutlinedButton(onClick = { send("confirm-failure") }, enabled = state.canControl && state.ownsAudio) {
            Text("Volver a confirmar")
        }
    if (snapshot.phase in setOf("error", "blocked")) {
        if (snapshot.failureCode == "authentication")
            Text("Comprueba el acceso de tu cuenta antes de reintentar.", color = Muted)
        OutlinedButton(onClick = { send("retry") }, enabled = state.canControl && state.retryWaitMs == 0L,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Amber)) {
            // The action is disabled during Retry-After, but the remaining time must stay legible.
            if (state.retryWaitMs > 0L) Text("Reintentar en ${state.retrySeconds} s", color = Muted)
            else Text("Reintentar pista")
        }
    }
}

internal fun AudioNotice.explanation(): String {
    val reason = when (code) {
        "authentication" -> "Acceso rechazado"
        "not_found" -> "No se encontró el archivo"
        "decode", "unsupported" -> "Error de formato de audio"
        "network", "offline" -> "Sin conexión"
        "timeout" -> "Se agotó la espera"
        "service_unavailable" -> "Servicio no disponible"
        else -> "Interrupción de audio"
    }
    val result = when (outcome) {
        "advanced" -> "Se pasó a la siguiente"
        "blocked" -> "Reproducción detenida"
        "limit" -> "Se alcanzó el límite de fallos"
        "end" -> "No había otra pista disponible"
        "paused" -> "Se conservó la pausa"
        else -> "Revisa la reproducción"
    }
    return "$reason · $result"
}

@Composable
internal fun IncidentHistory(state: OnlinePlaybackState, track: RemoteTrack?, send: (String) -> Unit, back: () -> Unit) {
    val snapshot = state.snapshot ?: return
    val active = snapshot.failures.find { it.id == snapshot.activeFailureId }
    val prior = snapshot.failures.asReversed().filterNot { it.id == snapshot.activeFailureId }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Incidencias recientes", fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            TextButton(onClick = back) { Text("Volver") }
        }
        if (state.failureDelivery != null) {
            Eyebrow("EN ESTE DISPOSITIVO")
            Text(if (state.failureDelivery == FailureStatus.PENDING) "Confirmando el fallo de audio…"
                else "Fallo sin confirmar")
        }
        if (active != null) {
            Eyebrow("INCIDENCIA ACTUAL")
            NoticeRow(active, track, state, date)
        }
        FailureActions(state, send)
        if (prior.isNotEmpty()) Eyebrow("ANTERIORES")
        prior.forEach { row ->
            NoticeRow(row, track, state, date)
            HorizontalDivider(color = Line)
        }
        if (snapshot.failures.isEmpty() && state.failureDelivery == null)
            Text("No hay incidencias registradas en esta sesión.", color = Muted)
    }
}

@Composable
private fun NoticeRow(item: AudioNotice, track: RemoteTrack?, state: OnlinePlaybackState, date: DateFormat) {
    val title = track?.takeIf { it.id == item.track }?.title ?: state.noticeTitles[item.track]
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title ?: "Pista no disponible", fontWeight = FontWeight.SemiBold)
        Text(item.explanation(), color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
        item.occurredAt?.let { Text(date.format(Date(it)), color = Muted, fontSize = 12.sp) }
    }
}
