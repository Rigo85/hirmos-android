package org.hirmos.android.ui

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.hirmos.android.downloads.*
import org.hirmos.android.network.Health
import org.hirmos.android.network.ServerLink
import org.hirmos.android.network.RemoteAlbum
import org.hirmos.android.network.RemoteTrack
import org.hirmos.android.offline.SavedGroup

internal val DownloadIcon = outline("Download") {
    moveTo(12f, 3f); lineTo(12f, 15f); moveTo(7f, 10f); lineTo(12f, 15f); lineTo(17f, 10f)
    moveTo(4f, 16f); lineTo(4f, 20f); lineTo(20f, 20f); lineTo(20f, 16f)
}
internal val SavedIcon = outline("Saved") {
    moveTo(4f, 12f); lineTo(10f, 18f); lineTo(20f, 6f)
}

internal class DownloadActions(val controller: DownloadController, val owner: String,
    val state: Downloads, val open: () -> Unit, val network: Boolean, val remoteAudio: Boolean, val browsingLocal: Boolean,
    val playOffline: (Inventory, List<Original>, Int, SavedGroup) -> Unit,
    val link: ServerLink, val checkServer: () -> Unit) {
    val offlineReason get() = if (link.noRoute) "Sin red" else when (link.failure) {
        Health.TLS -> "No se pudo verificar la conexión segura"
        Health.INVALID -> "La red no devolvió una respuesta de Hirmos"
        Health.TEMPORARY -> "Hirmos no responde"
        else -> if (link.restoring) "Comprobando conexión" else "Sin red"
    }
    val playLabel get() = if (remoteAudio) "Reproducir copia en este teléfono" else "Reproducir sin conexión"

    fun save(plan: SavePlan) {
        if (!network) return
        controller.save(owner, plan)
        open()
    }
}
internal val LocalDownloads = compositionLocalOf<DownloadActions?> { null }

@Composable
internal fun AlbumDownload(album: RemoteAlbum) {
    val actions = LocalDownloads.current ?: return
    val plan = remember(album) { runCatching { SavePlan.album(album) }.getOrNull() } ?: return
    val previous = actions.state.inventory?.byKey?.get(plan.key)
    val changed = previous != null && previous.songs.map { it.ref } != plan.songs.map { it.id }
    val complete = previous != null && !changed && previous.songs.all { it.ready }
    val start = previous == null || changed
    val label = when {
        changed -> "Actualizar descarga del álbum"
        previous == null -> "Descargar álbum"
        complete -> "Álbum descargado"
        else -> "Ver descarga · " + previous.completed + "/" + previous.songs.size
    }
    TextButton(onClick = { if (start) actions.save(plan) else actions.open() },
        enabled = !start || (actions.state.enabled && actions.network), modifier = Modifier.heightIn(min = 48.dp)) {
        Icon(if (complete) SavedIcon else DownloadIcon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
internal fun TrackDownload(track: RemoteTrack) {
    val actions = LocalDownloads.current ?: return
    val inventory = actions.state.inventory
    val original = inventory?.songs?.get(track.id)
    val independent = inventory?.byKey?.containsKey("track:" + track.id) == true
    val plan = remember(track) { runCatching { SavePlan.track(track) }.getOrNull() } ?: return
    var menu by remember(track.id) { mutableStateOf(false) }
    val label = when {
        original?.ready == true -> "Descargada · "
        original != null -> "Ver descarga de "
        else -> "Descargar "
    }
    Box {
        IconButton(enabled = (actions.state.enabled && actions.network) || original != null, onClick = {
            when {
                original == null -> actions.save(plan)
                !independent && original.ready -> menu = true
                else -> actions.open()
            }
        }) {
            Icon(if (original?.ready == true) SavedIcon else DownloadIcon, label + track.title,
                modifier = Modifier.size(19.dp), tint = if (original == null) Muted else Amber)
        }
        if (menu) DropdownMenu(expanded = true, onDismissRequest = { menu = false }, containerColor = SurfaceRaised) {
            DropdownMenuItem(text = { Text("Ver descargas") }, onClick = { menu = false; actions.open() })
            DropdownMenuItem(text = { Text("Guardar también por separado") }, enabled = actions.state.enabled && actions.network,
                onClick = { menu = false; actions.save(plan) })
        }
    }
}

@Composable
internal fun TransferStrip(actions: DownloadActions) {
    val current by actions.controller.state.collectAsStateWithLifecycle()
    val progress = current.takeIf { it.owner == actions.owner }?.progress
    val total = progress?.total
    val title = progress?.title ?: "Esperando conexión…"
    val fraction = if (total != null && total > 0) (progress.bytes.toFloat() / total).coerceIn(0f, 1f) else null
    Column(Modifier.fillMaxWidth().background(SurfaceRaised, MaterialTheme.shapes.medium)) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClick = actions.open),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(DownloadIcon, null, Modifier.size(18.dp), tint = Amber)
                Spacer(Modifier.width(9.dp))
                Text(title, Modifier.weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (fraction != null) Text(" " + (100 * fraction).toInt() + "%", color = Muted, fontSize = 12.sp)
            }
            TextButton(onClick = { actions.controller.pause() }) { Text("Pausar") }
        }
        if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth(), trackColor = Line)
        else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(), trackColor = Line)
    }
}

@Composable
internal fun DownloadNotifications() {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    var show by rememberSaveable { mutableStateOf(!context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) }
    if (!show) return
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { show = false }
    TextButton(onClick = { request.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
        Text("Activar avisos de descarga")
    }
}

@Composable
internal fun shortSize(bytes: Long): String = Formatter.formatShortFileSize(LocalContext.current, bytes)
