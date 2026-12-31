package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.hirmos.android.online.*

/** The same menu is used by the catalog, the album and the complete online playlist. */
internal class QueueTools(val basis: QueueBasis?, val enabled: Boolean, val current: String?,
    val edit: (QueueEdit) -> Unit, val show: () -> Unit)

internal val LocalQueue = compositionLocalOf<QueueTools?> { null }

private val EndIcon = outline("Append") {
    moveTo(12f, 3f); lineTo(12f, 15f)
    moveTo(7f, 10f); lineTo(12f, 15f); lineTo(17f, 10f)
    moveTo(4f, 20f); lineTo(20f, 20f)
}

@Composable
internal fun QueueAddOptions(close: () -> Unit, source: (Placement) -> QueueOperation) {
    val queue = LocalQueue.current ?: return
    // A menu opened for one order must not silently start editing the following one.
    val basis = remember { queue.basis }
    val action = remember { source }
    fun submit(placement: Placement) {
        close()
        if (basis != null) queue.edit(QueueEdit(basis, action(placement)))
    }
    val enabled = queue.enabled && basis != null
    SongCommand("Añadir a la cola", QueueIcon, enabled) { submit(Placement.QUEUE) }
    SongCommand("Reproducir a continuación", NextIcon, enabled) { submit(Placement.NEXT) }
    SongCommand("Añadir al final", EndIcon, enabled) { submit(Placement.END) }
}

@Composable
internal fun QueueAlert(title: String, message: String, close: () -> Unit, confirm: String? = null,
    enabled: Boolean = true, act: () -> Unit = close) {
    AlertDialog(onDismissRequest = close, containerColor = SurfaceColor,
        title = { Text(title) },
        text = { Text(message, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = act, enabled = enabled) { Text(confirm ?: "Entendido") } },
        dismissButton = { if (confirm != null) TextButton(onClick = close) { Text("Cancelar") } })
}
