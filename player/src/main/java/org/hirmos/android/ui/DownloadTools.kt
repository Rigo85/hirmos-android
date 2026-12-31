package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import org.hirmos.android.downloads.*

@Composable
internal fun DeviceTools(view: DownloadView, order: DeviceOrder, filter: DeviceFilter,
    batch: (() -> Unit)? = null, apply: (DeviceOrder, DeviceFilter) -> Unit) {
    val choices = view.orders()
    val filters = view.filters()
    if (batch == null && choices.size <= 1 && filters.isEmpty()) return
    var menu by remember(view) { mutableStateOf(false) }
    var settings by remember(view) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { if (batch == null) settings = true else menu = true }) {
            Icon(MoreIcon, if (batch == null) "Ordenar y filtrar" else "Opciones de descargas",
                tint = if (filter != DeviceFilter.ALL || order != choices.first()) Amber else Muted)
        }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            if (choices.size > 1 || filters.isNotEmpty()) DropdownMenuItem(text = { Text("Ordenar y filtrar") },
                onClick = { menu = false; settings = true })
            if (batch != null) DropdownMenuItem(text = { Text("Quitar varias descargas") },
                onClick = { menu = false; batch() })
        }
    }
    if (settings) {
        var selected by remember(order) { mutableStateOf(order) }
        var show by remember(filter) { mutableStateOf(filter) }
        ToolDialog({ settings = false }) {
            SectionTitle("Ordenar")
            choices.forEach { OrderChoice(it.label, selected == it) { selected = it } }
            if (filters.isNotEmpty()) {
                SectionTitle("Mostrar")
                filters.forEach { OrderChoice(it.label, show == it) { show = it } }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { settings = false }) { Text("Cancelar") }
                Button(onClick = { settings = false; apply(selected, show) }) { Text("Aplicar") }
            }
        }
    }
}

@Composable
private fun ToolDialog(close: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close) {
        Surface(color = SurfaceColor, shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp), content = body)
        }
    }
}

@Composable
private fun OrderChoice(label: String, selected: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = choose),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null)
        Text(label, Modifier.padding(start = 12.dp))
    }
}

private fun Selection.kind() = when {
    key.startsWith("track:") -> "Canción"
    key.startsWith("album:") -> "Álbum"
    key == SavePlan.FAVORITES -> "Favoritos"
    else -> "Playlist"
}

@Composable
internal fun RemoveSelections(modifier: Modifier, library: DeviceLibrary, inventory: Inventory, actions: DownloadActions,
    exit: () -> Unit, review: (RemovalPlan) -> Unit) {
    // A replaced selection must never inherit a check from an earlier request, even after rotation.
    var checked by remember(inventory.owner) { mutableStateOf(setOf<Selection>()) }
    var text by rememberSaveable(inventory.owner) { mutableStateOf("") }
    val rows = remember(library, text) { library.rows(DownloadView.SAVES, text) }
    val affected = remember(inventory, checked) {
        if (checked.any { inventory.byKey[it.key]?.info != it }) null
        else inventory.removal(checked.mapTo(mutableSetOf()) { it.key })
    }
    val state = actions.state
    BackHandler(onBack = exit)
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(vertical = 14.dp)) {
            item {
                SectionTitle("Quitar descargas")
                Text("Elige canciones sueltas, álbumes o listas completas. El filtro conserva lo marcado.", color = Muted)
                OutlinedTextField(text, { text = it.take(180) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    label = { Text("Buscar en descargas") },
                    trailingIcon = if (text.isBlank()) null else ({
                        IconButton(onClick = { text = "" }) { Icon(CloseIcon, "Borrar filtro") }
                    }))
                if (checked.isNotEmpty() && affected == null)
                    Text("Cambió una descarga. Vuelve a seleccionar.", color = Amber)
                if (!state.enabled || state.preparing || affected?.inProgress == true)
                    Text("Espera a que termine la transferencia o la verificación.", color = Muted)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = exit) { Text("Cancelar") }
                    if (checked.isNotEmpty() && affected == null)
                        TextButton(onClick = { checked = emptySet() }) { Text("Desmarcar todo") }
                    else Button(enabled = state.enabled && !state.preparing && affected != null && !affected.inProgress,
                        onClick = { affected?.let(review) }) { Text("Revisar (${checked.size})") }
                }
                if (rows.isEmpty()) Text("Sin resultados.", color = Muted)
            }
            items(rows, key = { it.id }) { row ->
                val option = row.saved!!.info
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).toggleable(option in checked, role = Role.Checkbox) {
                    checked = if (it) checked + option else checked - option
                }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(option in checked, onCheckedChange = null)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(option.title, fontWeight = FontWeight.SemiBold)
                        Text(listOf(option.kind(), option.subtitle, songCount(row.tracks.size))
                            .filter(String::isNotBlank).joinToString(" · "), color = Muted, fontSize = 14.sp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ConfirmRemoval(plan: RemovalPlan, actions: DownloadActions, close: () -> Unit, done: () -> Unit) {
    val state = actions.state
    val actual = remember(state.inventory, plan) { state.inventory?.removal(plan.selected.keys) }
    ToolDialog(close) {
        val only = plan.selected.values.singleOrNull()
        SectionTitle(if (only == null) "¿Quitar ${plan.selected.size} descargas?" else "¿Quitar «${only.title}»?")
        if (only == null) plan.selected.values.forEach { Text("${it.kind()} · ${it.title}") }
        Spacer(Modifier.height(12.dp))
        Text(if (plan.bytes > 0) "Se liberarán unos " + shortSize(plan.bytes) + " de audio."
            else "No se liberará espacio de audio.")
        if (plan.shared > 0) {
            Text(if (plan.shared == 1) "Se conservará una canción compartida."
                else "Se conservarán ${plan.shared} canciones compartidas.")
            Text("En " + plan.keepers.joinToString(", "), color = Muted, fontSize = 14.sp)
        }
        Text("Tu biblioteca en el servidor seguirá intacta.", Modifier.padding(vertical = 10.dp), color = Muted)
        val blocked = when {
            actual != plan || actions.owner != plan.owner -> "Las descargas cambiaron. Cancela y revisa el nuevo resumen."
            !state.enabled || state.preparing || plan.inProgress -> "Espera a que termine la transferencia o la verificación."
            else -> null
        }
        if (blocked != null) Text(blocked, color = Amber)
        TextButton(onClick = close) { Text("Cancelar") }
        TextButton(enabled = blocked == null, onClick = { actions.controller.remove(plan); done() }) {
            Text("Quitar del dispositivo", color = if (blocked == null) MaterialTheme.colorScheme.error else Muted)
        }
    }
}
