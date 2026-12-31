package org.hirmos.android.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.hirmos.android.network.PlaylistEditor
import org.hirmos.android.network.QueueToSave
import org.hirmos.android.online.*

/** Selection and destination picking are modes inside the same paged list. */
internal class QueueEditor {
    var selected by mutableStateOf(emptySet<String>())
        private set
    var selecting by mutableStateOf(false)
        private set
    var placing by mutableStateOf(false)
        private set
    val editing get() = selecting || placing
    fun start() { selecting = true }
    fun toggle(id: String) { selected = if (id in selected) selected - id else selected + id }
    fun chooseTarget(ids: Set<String>) {
        selected = ids
        placing = true
    }
    fun back() {
        if (selecting && placing) placing = false else reset()
    }
    fun reset() {
        selected = emptySet()
        placing = false
        selecting = false
    }
}

internal data class QueueConfirmation(val edit: QueueEdit, val title: String, val explanation: String, val action: String)

private const val PICK_PROMPT = "Selecciona canciones"
private const val ACTIONS = "Acciones"
private const val UNDO = "Deshacer"
private val buttonPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)

/** Reserve the same action width before and after the first check. On a narrow display
 * keep both 48 dp targets and allow the instruction to wrap between whole words. */
@Composable
private fun QueueToolbarRow(selecting: Boolean, count: Int, undo: Boolean,
    content: @Composable RowScope.(compact: Boolean) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val meter = rememberTextMeasurer(cacheSize = 6)
        val style = LocalTextStyle.current.copy(fontSize = 14.sp,
            fontWeight = if (selecting) FontWeight.SemiBold else LocalTextStyle.current.fontWeight)
        val button = MaterialTheme.typography.labelLarge
        val compact = if (selecting || undo) {
            val countWidth = meter.measure(songCount(count), style, softWrap = false).size.width
            val label = if (selecting) maxOf(countWidth, meter.measure(PICK_PROMPT, style, softWrap = false).size.width)
                else countWidth
            val action = meter.measure(if (selecting) ACTIONS else UNDO, button, softWrap = false).size.width
            val chrome = with(density) {
                48.dp.roundToPx() + 2 * 12.dp.roundToPx() + (if (selecting) 24.dp else 6.dp).roundToPx()
            }
            label + action + chrome > constraints.maxWidth
        } else false
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            content(compact)
        }
    }
}

@Composable
internal fun QueueToolbar(snapshot: PlaybackSnapshot, editor: QueueEditor, enabled: Boolean,
    deadline: Long?, past: Int, history: Boolean, toggleHistory: () -> Unit,
    confirm: (QueueConfirmation) -> Unit, send: (QueueOperation) -> Unit, incidents: (() -> Unit)? = null) {
    val total = snapshot.queue.size
    val upcoming = total - snapshot.upcomingStart
    val lists = LocalPlaylists.current
    val undo = snapshot.undo
    val showUndo by produceState(false, undo?.id, deadline) {
        val left = (deadline ?: 0L) - SystemClock.elapsedRealtime()
        value = undo != null && left > 0
        if (value) { delay(left); value = false }
    }
    if (total == 0 && !showUndo && incidents == null) return
    var menu by remember(editor, editor.selecting, editor.placing) { mutableStateOf(false) }
    QueueToolbarRow(editor.editing, total, showUndo && undo != null) { compact ->
        if (editor.editing) {
            IconButton(onClick = editor::back) { Icon(CloseIcon, if (editor.placing) "Cancelar movimiento" else "Cancelar selección") }
            Text(when {
                editor.placing -> "Mover antes de…"
                editor.selected.isEmpty() -> PICK_PROMPT
                else -> songCount(editor.selected.size)
            }, color = Amber, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 18.sp,
                modifier = Modifier.weight(1f))
            if (!editor.placing) Box {
                val active = enabled && editor.selected.isNotEmpty()
                if (compact) {
                    IconButton(enabled = active, onClick = { menu = true }) { Icon(MoreIcon, ACTIONS) }
                } else {
                    TextButton(enabled = active, onClick = { menu = true }, contentPadding = buttonPadding) {
                        Text(ACTIONS)
                        Icon(DownIcon, null)
                    }
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = SurfaceRaised) {
                    QueueMoveActions(snapshot, editor, editor.selected, enabled, send) { menu = false }
                    DropdownMenuItem(text = { Text("Quitar seleccionadas") }, enabled = enabled, onClick = {
                        menu = false
                        send(QueueOperation.Remove(editor.selected.toList()))
                    })
                }
            }
        } else {
            val count = songCount(total)
            Text(if (compact) total.toString() else count, color = Muted, fontSize = 14.sp, lineHeight = 19.sp,
                modifier = Modifier.weight(1f).padding(start = 6.dp).then(
                    if (compact) Modifier.clearAndSetSemantics { contentDescription = count } else Modifier))
            if (showUndo && undo != null) key(undo.id) {
                TextButton(onClick = { send(QueueOperation.Undo(undo.id)) }, enabled = enabled,
                    contentPadding = buttonPadding) { Text(UNDO) }
            }
            if (total > 0 || incidents != null) Box {
                IconButton(onClick = { menu = true }) { Icon(MoreIcon, "Opciones de cola", tint = Muted) }
                DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = SurfaceRaised) {
                    if (upcoming > 0) DropdownMenuItem(text = { Text("Seleccionar siguientes") }, enabled = enabled, onClick = {
                        menu = false
                        editor.start()
                    })
                    if (past > 0 && past < total) DropdownMenuItem(text = {
                        Text(if (history) "Ocultar anteriores" else "Ver anteriores ($past)")
                    }, onClick = { menu = false; toggleHistory() })
                    if (incidents != null) DropdownMenuItem(text = { Text("Incidencias recientes") },
                        onClick = { menu = false; incidents() })
                    if (total > 0 && lists != null) DropdownMenuItem(text = { Text("Guardar como playlist") },
                        enabled = lists.enabled, onClick = {
                            menu = false
                            lists.actions.show(PlaylistEditor.Form(queue = QueueToSave(snapshot.queueRevision, snapshot.anchor.item)))
                        })
                    if (upcoming > 0) DropdownMenuItem(text = { Text("Vaciar siguientes") }, enabled = enabled, onClick = {
                        menu = false
                        confirm(QueueConfirmation(QueueEdit(snapshot.queueBasis, QueueOperation.Clear),
                            "¿Vaciar las siguientes?", "Se quitarán las canciones pendientes ($upcoming). " +
                                "Se conservan la canción actual y las anteriores.", "Vaciar siguientes"))
                    })
                }
            }
        }
    }
    HorizontalDivider(color = Line)
}

/** Choosing a destination does not submit an edit. The last row on the current page
 * is not necessarily the end of the queue. */
@Composable
private fun QueueMoveActions(snapshot: PlaybackSnapshot, editor: QueueEditor, ids: Set<String>,
    enabled: Boolean, send: (QueueOperation) -> Unit, close: () -> Unit) {
    val start = snapshot.upcomingStart
    val pending = snapshot.queue.subList(start, snapshot.queue.size)
    val first = pending.take(ids.size)
    val last = pending.takeLast(ids.size)
    if (!first.all { it.id in ids && it.priority }) {
        DropdownMenuItem(text = { Text("Mover a continuación") }, enabled = enabled,
            onClick = { close(); send(snapshot.moveNext(ids)) })
    }
    if (ids.size < pending.size) {
        DropdownMenuItem(text = { Text("Mover antes de…") }, enabled = enabled,
            onClick = { close(); editor.chooseTarget(ids) })
    }
    if (!last.all { it.id in ids && !it.priority }) {
        DropdownMenuItem(text = { Text("Mover al final") }, enabled = enabled,
            onClick = { close(); send(QueueOperation.Move(ids.toList(), null, false)) })
    }
}

@Composable
internal fun QueueRowCommands(snapshot: PlaybackSnapshot, editor: QueueEditor, item: QueueEntry, title: String,
    upcoming: Boolean, enabled: Boolean, send: (QueueOperation) -> Unit, confirm: (QueueConfirmation) -> Unit,
    close: () -> Unit) {
    if (upcoming) QueueMoveActions(snapshot, editor, setOf(item.id), enabled, send, close)
    DropdownMenuItem(text = { Text("Quitar de la cola") }, enabled = enabled, onClick = {
        close()
        val op = QueueOperation.Remove(listOf(item.id))
        if (snapshot.anchor.item != item.id) send(op)
        else confirm(QueueConfirmation(QueueEdit(snapshot.queueBasis, op), "¿Quitar la canción actual?",
            "«$title» saldrá de la cola. Si hay otra canción disponible, se pasará a ella. " +
                "Si es la última, se detendrá la reproducción. Esta acción no se puede deshacer.", "Quitar actual"))
    })
}

@Composable
internal fun MissingQueueMenu(label: String, position: Int, commands: @Composable (() -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(MoreIcon, "Opciones de la pista $position", tint = Muted) }
        DropdownMenu(open, onDismissRequest = { open = false }, containerColor = SurfaceRaised) {
            Text(label, fontSize = 14.sp, lineHeight = 19.sp, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            commands { open = false }
        }
    }
}
