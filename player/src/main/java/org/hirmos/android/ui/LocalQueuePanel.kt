package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import org.hirmos.android.downloads.Original
import org.hirmos.android.offline.*

private enum class LocalTool { SHOW, SELECT, PLACE, ADD }

@UnstableApi
@Composable
internal fun LocalQueuePanel(view: LocalView, player: PlaybackUiState,
    choose: (Int) -> Unit, edit: (LocalEdit) -> Unit) {
    val cursor = view.cursor(player.index)
    val queue = view.queue
    if (cursor == null || queue.isEmpty()) { PanelNotice("Actualizando la cola…"); return }
    val available = player.connected && !view.savingOrder
    var mode by remember(cursor) { mutableStateOf(LocalTool.SHOW) }
    var marked by remember(cursor) { mutableStateOf(emptySet<String>()) }
    var menu by remember(cursor, mode) { mutableStateOf(false) }
    var ask by remember(cursor) { mutableStateOf<LocalChange?>(null) }
    var filter by remember(cursor) { mutableStateOf("") }
    val adding = mode == LocalTool.ADD
    val placing = mode == LocalTool.PLACE
    val editing = mode != LocalTool.SHOW
    val future = queue.size - cursor.index - 1
    val options = remember(adding, view.inventory, queue) {
        if (!adding) emptyList() else {
            val present = queue.mapTo(hashSetOf()) { it.ref }
            view.inventory?.songs?.values.orEmpty().filter {
                it.ready && it.owner == cursor.owner && it.ref !in present
            }.sortedWith(compareBy({ it.title.lowercase() }, { it.artist.lowercase() }, { it.ref }))
        }
    }
    val rows = remember(adding, options, queue, filter) {
        if (!adding) queue else options.filter {
            filter.isBlank() || it.title.contains(filter, true) || it.artist.contains(filter, true) || it.album.contains(filter, true)
        }
    }
    fun end() {
        if (placing) mode = LocalTool.SELECT
        else { mode = LocalTool.SHOW; marked = emptySet(); filter = "" }
    }
    fun apply(change: LocalChange) {
        if (available) edit(LocalEdit(cursor, change))
    }
    BackHandler(editing && ask == null && !menu) { end() }
    val list = key(cursor, adding) {
        rememberLazyListState(initialFirstVisibleItemIndex = if (adding) 0 else cursor.index)
    }
    LaunchedEffect(filter, adding) { if (adding) list.scrollToItem(0) }
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (editing) IconButton(onClick = { end() }) { Icon(CloseIcon, "Cancelar edición") }
            Text(when {
                view.savingOrder -> "Guardando…"
                placing -> "Mover antes de…"
                editing -> if (marked.size == 1) "1 seleccionada" else "${marked.size} seleccionadas"
                else -> songCount(queue.size)
            }, color = Muted, fontSize = 14.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
            when {
                !editing -> TextButton(onClick = { mode = LocalTool.SELECT }, enabled = available) { Text("Editar") }
                adding -> TextButton(onClick = {
                    apply(LocalChange.Add(options.filter { it.ref in marked }.map { it.ref }))
                }, enabled = available && marked.isNotEmpty()) { Text("Añadir") }
                placing -> TextButton(onClick = { apply(LocalChange.Move(marked, null)) },
                    enabled = available && queue.takeLast(marked.size).any { it.ref !in marked }) { Text("Al final") }
                else -> Box {
                    IconButton(onClick = { menu = true }, enabled = available) {
                        Icon(MoreIcon, "Editar siguientes")
                    }
                    DropdownMenu(menu, { menu = false }, containerColor = SurfaceRaised) {
                        if (marked.isNotEmpty()) {
                            DropdownMenuItem(text = { Text("Mover") }, enabled = marked.size < future,
                                onClick = { menu = false; mode = LocalTool.PLACE })
                            DropdownMenuItem(text = { Text("Quitar de la cola") },
                                onClick = { menu = false; ask = LocalChange.Remove(marked) })
                        } else {
                            DropdownMenuItem(text = { Text("Añadir desde Descargas") }, enabled = queue.size < 5000,
                                onClick = { menu = false; mode = LocalTool.ADD })
                            DropdownMenuItem(text = { Text("Vaciar siguientes") }, enabled = future > 0,
                                onClick = { menu = false; ask = LocalChange.Clear })
                        }
                    }
                }
            }
        }
        view.message?.let { Text(it, color = Amber, fontSize = 13.sp, lineHeight = 18.sp) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
            if (adding) {
                item {
                    OutlinedTextField(filter, { filter = it.take(180) }, singleLine = true,
                        label = { Text("Buscar en descargas") }, modifier = Modifier.fillMaxWidth())
                }
                if (rows.isEmpty()) item {
                    Text(if (filter.isBlank()) "No quedan otras canciones descargadas para añadir." else "Sin resultados.",
                        color = Muted, modifier = Modifier.padding(vertical = 12.dp))
                }
            }
            itemsIndexed(rows, key = { _, row -> row.ref }) { index, row ->
                val active = !adding && index == cursor.index
                val past = !adding && index < cursor.index
                if (active || index == 0 && past || !adding && index == cursor.index + 1) {
                    Text(if (active) "Actual" else if (past) "Anteriores" else "Siguientes",
                        color = Amber, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 8.dp))
                }
                if (!editing) LocalSong(row, active, player.wantsPlayback,
                    if (active) (if (player.wantsPlayback) "Pausar" else "Reanudar") else "Ir a") { choose(index) }
                else {
                    val chosen = row.ref in marked
                    val canChoose = !active && !past && (!adding || chosen || queue.size + marked.size < 5000)
                    val touch = when {
                        !canChoose || placing && chosen -> Modifier
                        placing -> Modifier.clickable(enabled = available, role = Role.Button,
                            onClickLabel = "Mover antes de " + row.title) { apply(LocalChange.Move(marked, row.ref)) }
                        else -> Modifier.toggleable(chosen, available, Role.Checkbox) {
                            marked = if (it) marked + row.ref else marked - row.ref
                        }
                    }
                    LocalChoiceRow(row, touch, chosen, canChoose && !placing, active)
                }
            }
        }
    }
    ask?.let { question ->
        val count = if (question == LocalChange.Clear) future else marked.size
        AlertDialog(onDismissRequest = { ask = null }, containerColor = SurfaceColor,
            title = { Text(if (question == LocalChange.Clear) "¿Vaciar las siguientes?" else "¿Quitar de la cola?") },
            text = { Text("Se quitarán de la cola local ($count). La canción actual y las descargas se conservan.",
                modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { ask = null; apply(question) }, enabled = available) { Text("Quitar") } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("Cancelar") } })
    }
}

@Composable
private fun LocalChoiceRow(row: Original, modifier: Modifier, chosen: Boolean, showCheck: Boolean, active: Boolean) {
    Row(Modifier.fillMaxWidth().then(modifier).heightIn(min = 56.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (showCheck) Checkbox(chosen, onCheckedChange = null, modifier = Modifier.size(48.dp))
        Column(Modifier.weight(1f)) {
            Text(row.title, color = if (chosen || active) Amber else TextColor, fontWeight = FontWeight.SemiBold)
            Text(row.artist, color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
    HorizontalDivider(color = Line)
}
