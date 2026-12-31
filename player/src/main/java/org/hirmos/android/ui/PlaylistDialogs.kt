package org.hirmos.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.hirmos.android.network.*

@Composable
internal fun PlaylistDialogContent(dialog: PlaylistDialog, lists: PlaylistActions, state: OnlineState,
    enabled: Boolean, remaining: Long) {
    val editor = dialog.editor
    val writing = state.busy && !state.reading
    val title = when (editor) {
        is PlaylistEditor.Picker -> "Añadir a playlist"
        is PlaylistEditor.Search -> "Añadir canciones"
        is PlaylistEditor.Delete -> "Eliminar playlist"
        is PlaylistEditor.Arrange -> (if (editor.move) "Mover " else "Quitar ") + songCount(editor.ids.size)
        is PlaylistEditor.Form -> when {
            editor.duplicate -> "Duplicar playlist"
            editor.list != null -> "Editar datos"
            editor.queue != null -> "Guardar cola"
            else -> "Nueva playlist"
        }
    }
    val save: (PlaylistCommand) -> Unit = { lists.save(dialog, it) }
    val problem = dialog.problem
    Dialog(onDismissRequest = lists::dismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        dismissOnBackPress = !writing, dismissOnClickOutside = !writing)) {
        Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp).imePadding(),
            color = SurfaceColor, shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), fontSize = 21.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
                    IconButton(enabled = !writing, onClick = lists::dismiss) { Icon(CloseIcon, "Cerrar") }
                }
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (problem != null) Text(OnlineFailure(problem).userMessage, color = Amber, fontSize = 14.sp, lineHeight = 18.sp)
                if (remaining > 0) Text("Disponible en $remaining s", color = Muted, fontSize = 13.sp)
                when {
                    dialog.retry != null -> {
                        Text(if (dialog.created) "Playlist creada. Falta confirmar las canciones."
                            else "Falta confirmar el cambio. Puedes reintentar la misma operación.", color = Muted)
                        SubmitRow(lists, !writing, "Reintentar", enabled) { save(dialog.retry) }
                    }
                    dialog.created -> {
                        Text(if (writing) "Playlist creada. Añadiendo canciones…"
                            else "Playlist creada. Revisa su contenido antes de volver a añadir canciones.", color = Muted)
                        if (!writing) TextButton(onClick = lists::dismiss) { Text("Entendido") }
                    }
                    problem == OnlineFailure.Kind.PLAYLIST_CHANGED || problem == OnlineFailure.Kind.PLAYLIST_GONE ->
                        SubmitRow(lists, !writing, "Actualizar", enabled, submit = lists::reload)
                    problem == OnlineFailure.Kind.QUEUE_CHANGED || problem == OnlineFailure.Kind.QUEUE_LIMIT ->
                        TextButton(onClick = lists::dismiss) { Text("Entendido") }
                    else -> key(editor) {
                        when (editor) {
                            is PlaylistEditor.Form -> PlaylistForm(editor, lists, enabled, writing, save)
                            is PlaylistEditor.Picker -> PlaylistPicker(dialog, editor, lists, enabled, writing, save)
                            is PlaylistEditor.Search -> SongPicker(dialog, editor, lists, enabled, writing, save)
                            is PlaylistEditor.Delete -> {
                                Text("¿Eliminar «" + editor.list.name + "» de tu cuenta? Se conservan tu cola y las descargas.",
                                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()))
                                SubmitRow(lists, !writing, "Eliminar", enabled, destructive = true) {
                                    save(PlaylistCommand.delete(editor.list))
                                }
                            }
                            is PlaylistEditor.Arrange -> {
                                val page = (state.detail as? Detail.Playlist)?.page
                                if (page != null && page.summary == editor.list && editor.move) {
                                    MovePicker(editor, page, lists, enabled, writing, save)
                                } else if (!editor.move) {
                                    Text("Se quitarán de «" + editor.list.name + "». Seguirán en la biblioteca y en tus descargas.",
                                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()))
                                    SubmitRow(lists, !writing, "Quitar", enabled, destructive = true) {
                                        save(PlaylistCommand.remove(editor.list, editor.ids))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubmitRow(lists: PlaylistActions, dismissible: Boolean, title: String, enabled: Boolean,
    destructive: Boolean = false, submit: () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = dismissible, onClick = lists::dismiss) { Text("Cancelar") }
        Button(enabled = enabled, onClick = submit, colors = if (destructive) ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError
        ) else ButtonDefaults.buttonColors()) { Text(title) }
    }
}

@Composable
private fun ColumnScope.PlaylistForm(editor: PlaylistEditor.Form, lists: PlaylistActions, enabled: Boolean,
    writing: Boolean, save: (PlaylistCommand) -> Unit) {
    val list = editor.list
    var name by rememberSaveable { mutableStateOf(if (editor.duplicate) ("Copia de " + list?.name.orEmpty()).take(120)
        else list?.name.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(list?.description.orEmpty()) }
    var remaining by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(name, { if (it.length <= 120) name = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("Nombre") }, enabled = !writing)
        if (!editor.duplicate) {
            OutlinedTextField(description, { if (it.length <= 2000) description = it }, maxLines = 4, minLines = 2,
                modifier = Modifier.fillMaxWidth(), label = { Text("Descripción opcional") }, enabled = !writing)
        }
        if (editor.queue != null) {
            ToggleChoice(remaining, !writing, "Solo desde la canción actual") { remaining = !remaining }
            Text("La cola seguirá igual.", fontSize = 13.sp, color = Muted)
        }
        if (editor.thenAdd.isNotEmpty()) Text("Se añadirá la selección · " + songCount(editor.thenAdd.size), color = Muted)
    }
    val action = when {
        editor.duplicate -> "Duplicar"
        list != null -> "Guardar"
        editor.thenAdd.isNotEmpty() -> "Crear y añadir"
        else -> "Crear"
    }
    SubmitRow(lists, !writing, action, enabled && name.trim().length in 1..120) {
        save(when {
            editor.duplicate && list != null -> PlaylistCommand.duplicate(list, name)
            list != null -> PlaylistCommand.rename(list, name, description)
            editor.queue != null -> PlaylistCommand.fromQueue(name, description, editor.queue, remaining)
            else -> PlaylistCommand.create(name, description)
        })
    }
}

@Composable
private fun ColumnScope.PlaylistPicker(dialog: PlaylistDialog, picker: PlaylistEditor.Picker, lists: PlaylistActions,
    enabled: Boolean, writing: Boolean, save: (PlaylistCommand) -> Unit) {
    val choices = dialog.choices
    if (choices == null) {
        if (dialog.problem != null || enabled) TextButton(onClick = lists::choices, enabled = enabled) { Text("Reintentar") }
        return
    }
    if (picker.source.isNotBlank()) Text(picker.source, color = Muted, fontSize = 14.sp, lineHeight = 18.sp,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
    TextButton(enabled = enabled, onClick = { lists.show(PlaylistEditor.Form(thenAdd = picker.refs)) }) {
        Icon(PlaylistAddIcon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text("Nueva playlist")
    }
    if (choices.isNotEmpty()) {
        var filter by rememberSaveable { mutableStateOf("") }
        if (choices.size > 6) OutlinedTextField(filter, { filter = it.take(120) },
            Modifier.fillMaxWidth(), label = { Text("Buscar playlist") }, singleLine = true, enabled = !writing)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(choices.filter { it.name.contains(filter.trim(), ignoreCase = true) }, key = { it.id }) { list ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button, enabled = enabled) {
                    save(PlaylistCommand.add(list, picker.refs))
                }.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PlaylistCover(list, Modifier.size(46.dp))
                    Column(Modifier.weight(1f)) {
                        Text(list.name, maxLines = 3, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                        Text(songCount(list.count), color = Muted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.SongPicker(dialog: PlaylistDialog, search: PlaylistEditor.Search, lists: PlaylistActions,
    enabled: Boolean, writing: Boolean, save: (PlaylistCommand) -> Unit) {
    var term by rememberSaveable { mutableStateOf(dialog.matches?.term.orEmpty()) }
    var refs by remember { mutableStateOf(emptySet<String>()) }
    PlaylistField(term, "Buscar canciones", enabled, { term = it }) { lists.search(term) }
    val matches = dialog.matches?.takeIf { it.term == term.trim() }?.page
    if (matches != null) {
        if (matches.tracks.isEmpty()) Text("Sin canciones en estos resultados.", color = Muted)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(matches.tracks, key = { it.id }) { track ->
                val checked = track.id in refs
                ToggleChoice(checked, enabled && (checked || refs.size < PLAYLIST_LIMIT), track.title,
                    listOf(track.artist, track.album, time(track.durationMs)).filter { it.isNotBlank() }.joinToString(" · ")) {
                    refs = if (checked) refs - track.id else refs + track.id
                }
            }
            if (matches.nextCursor != null) item { MoreButton("Más resultados", enabled) { lists.search(term, true) } }
        }
    }
    SubmitRow(lists, !writing, if (refs.isEmpty()) "Añadir" else "Añadir (${refs.size})", refs.isNotEmpty() && enabled) {
        save(PlaylistCommand.add(search.list, refs.toList()))
    }
}

@Composable
private fun ColumnScope.MovePicker(editor: PlaylistEditor.Arrange, page: PlaylistPage, lists: PlaylistActions,
    enabled: Boolean, writing: Boolean, save: (PlaylistCommand) -> Unit) {
    var before by rememberSaveable { mutableStateOf<String?>(null) }
    val hint = when {
        page.query.isNotEmpty() -> "Se muestran los resultados del filtro. El final corresponde a la playlist completa."
        page.nextOffset != null -> "Se muestran las canciones cargadas. Para elegir otro destino, carga más canciones en la playlist."
        else -> "Elige dónde mover la selección. Se conserva el orden entre las canciones."
    }
    Text(hint, color = Muted, fontSize = 14.sp)
    LazyColumn(Modifier.weight(1f, fill = false)) {
        item { ToggleChoice(before == null, enabled, "Al final de la playlist", radio = true) { before = null } }
        items(page.entries.filterNot { it.id in editor.ids }, key = { it.id }) { entry ->
            ToggleChoice(before == entry.id, enabled, "Antes de " + (entry.ordinal + 1) + " · " + entry.track.title,
                entry.track.artist, radio = true) { before = entry.id }
        }
    }
    SubmitRow(lists, !writing, "Mover", enabled) { save(PlaylistCommand.move(editor.list, editor.ids, before)) }
}

@Composable
private fun ToggleChoice(checked: Boolean, enabled: Boolean, title: String, subtitle: String? = null,
    radio: Boolean = false, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp)
        .toggleable(checked, enabled, if (radio) Role.RadioButton else Role.Checkbox) { click() }
        .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (radio) RadioButton(checked, null, enabled = enabled) else Checkbox(checked, null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, fontSize = 13.sp, lineHeight = 17.sp, color = Muted,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}
