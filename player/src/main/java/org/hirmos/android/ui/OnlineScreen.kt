package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.hirmos.android.network.*
import androidx.media3.common.util.UnstableApi

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
fun OnlineScreen(repository: OnlineRepository, model: PlaybackViewModel, back: () -> Unit, samples: () -> Unit) {
    val state by repository.state.collectAsStateWithLifecycle()
    val session by model.online.collectAsStateWithLifecycle()
    val player by model.state.collectAsStateWithLifecycle()
    val rejected by model.commandMessage.collectAsStateWithLifecycle()
    val playback = if (player.connected) session.copy(message = session.message ?: rejected)
        else session.copy(connected = false, busy = false, ownsAudio = false, message = player.status)
    var query by remember(state.server, state.account?.id, state.phase) { mutableStateOf(state.results?.term.orEmpty()) }
    val results = state.artistResults ?: state.results
    val libraryList = rememberLazyListState()
    val resultsList = key(state.results?.term) { rememberLazyListState() }
    val artistList = key(state.artistResults?.artist?.id) { rememberLazyListState() }
    val albumList = key(state.album?.id, state.focusTrackId) {
        val focused = state.focusTrackId?.let { state.album?.startIndex(it) }
        // The status area and the album header precede the tracks.
        rememberLazyListState(initialFirstVisibleItemIndex = if (focused == null || focused < 2) 0 else focused + 2)
    }
    val list = when {
        state.album != null -> albumList
        state.artistResults != null -> artistList
        state.results != null -> resultsList
        else -> libraryList
    }
    LaunchedEffect(state.message) { if (state.message != null) list.scrollToItem(0) }
    LaunchedEffect(state.phase, player.connected) {
        if (state.phase == AccessPhase.READY && player.connected && !playback.active) model.connectOnline()
    }
    var server by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    // Never SavedState, disk, telemetry or a process-recreation bundle.
    val password = remember { TextFieldState() }
    var passwordVisible by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    var remaining by remember { mutableLongStateOf(0) }
    val goBack = {
        when {
            state.busy && (state.album != null || results != null) -> Unit
            state.album != null -> repository.closeAlbum()
            results != null -> {
                if (state.artistResults == null) query = ""
                repository.closeResults()
            }
            else -> back()
        }
    }
    BackHandler(onBack = goBack)
    LaunchedEffect(Unit) { repository.initialize() }
    LaunchedEffect(state.server, state.account) { server = state.server; email = state.account?.email.orEmpty() }
    LaunchedEffect(state.phase) {
        if (state.phase == AccessPhase.READY) { password.edit { replace(0, length, "") }; passwordVisible = false }
    }
    LaunchedEffect(state.phase, state.busy, state.libraryLoaded) {
        if (state.phase == AccessPhase.READY && !state.busy && !state.libraryLoaded && state.message == null) repository.loadAlbums()
    }
    LaunchedEffect(state.retryAt) {
        do {
            remaining = ((state.retryAt - System.nanoTime() / 1_000_000 + 999) / 1000).coerceAtLeast(0)
            if (remaining > 0) delay(500)
        } while (remaining > 0)
    }
    val available = !state.busy && remaining == 0L
    HirmosTheme {
        Scaffold(containerColor = Background, bottomBar = {
            if (playback.active && state.phase == AccessPhase.READY) key(state.server, state.account?.id) { OnlinePlayer(playback, model, repository) }
        }, topBar = {
            TopAppBar(title = { Text(if (state.phase == AccessPhase.READY) (if (state.album != null) "Álbum" else if (results != null) "Búsqueda" else "Tu biblioteca") else "Conectar a Hirmos",
                fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }, navigationIcon = {
                TextButton(onClick = goBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Volver") }
            }, actions = { TextButton(onClick = samples) { Text("Muestras") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background))
        }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                state = list, contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                item {
                    Eyebrow("HIRMOS · LABORATORIO ANDROID")
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                    state.message?.let { message ->
                        Surface(color = SurfaceRaised, shape = MaterialTheme.shapes.medium, modifier = Modifier.padding(top = 12.dp)) {
                            Column(Modifier.padding(16.dp)) {
                                Text(message, fontSize = 14.sp)
                                if (remaining > 0) Text("Disponible en $remaining s", color = Amber, modifier = Modifier.padding(top = 8.dp))
                            }
                        }
                    }
                }
                if (state.phase == AccessPhase.READY) {
                    val album = state.album
                    if (album == null && state.artistResults == null) item {
                        LibrarySearch(query, { query = it }, available) {
                            query = it
                            repository.search(it)
                        }
                    }
                    if (album == null && results == null) item {
                        Text(state.account?.name.orEmpty(), fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold)
                        Text(state.server, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { repository.loadAlbums() }, enabled = available) { Text("Actualizar") }
                            TextButton(onClick = { confirmLogout = true }, enabled = !state.busy) { Text("Cerrar acceso") }
                        }
                    }
                    if (album == null && results != null) {
                        searchResults(results, available, playback.connected && !playback.controlsBusy, repository) { track ->
                            if (track.albumId == null) model.onlineSingle(track.id)
                            else model.onlineAlbum(track.albumId, track.id)
                        }
                    } else if (album == null) {
                        item { Text("Álbumes", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
                        if (state.libraryLoaded && state.albums.isEmpty()) item { Text("Todavía no hay álbumes disponibles.", color = Muted) }
                        items(state.albums, key = { it.id }) { row ->
                            LibraryAlbum(row, available) { repository.openAlbum(row.id) }
                        }
                        if (state.nextCursor != null) item { OutlinedButton(onClick = { repository.loadAlbums(more = true) }, enabled = available) { Text("Cargar más álbumes") } }
                    } else {
                        item {
                            Text(album.name, fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold)
                            Text(album.artist, color = Muted, modifier = Modifier.padding(top = 8.dp))
                            Text(songCount(album.songCount), color = Muted, fontSize = 13.sp)
                            Button(onClick = { model.onlineAlbum(album.id) }, enabled = playback.connected && !playback.controlsBusy,
                                modifier = Modifier.padding(top = 16.dp).heightIn(min = 48.dp)) {
                                Icon(PlayIcon, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Reproducir álbum")
                            }
                        }
                        items(album.tracks, key = { it.id }) { track ->
                            val current = playback.snapshot?.track == track.id
                            val focused = state.focusTrackId == track.id
                            val playing = current && playback.snapshot?.status == "playing"
                            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp)
                                .background(if (focused) MaterialTheme.colorScheme.primaryContainer else Background, MaterialTheme.shapes.medium), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { if (current && (!focused || playing)) model.onlineControl(if (playback.snapshot?.status == "playing") "pause" else "play")
                                    else model.onlineAlbum(album.id, track.id) },
                                    enabled = playback.connected && (!playback.controlsBusy || playing)) {
                                    Icon(if (playing) PauseIcon else PlayIcon,
                                        if (playing) "Pausar ${track.title}" else "Reproducir ${track.title}", tint = if (current) Amber else Muted)
                                }
                                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                    Text(track.title, fontWeight = FontWeight.SemiBold, color = if (current || focused) Amber else MaterialTheme.colorScheme.onSurface)
                                    Text("${track.artist} · ${track.durationMs / 60000}:${((track.durationMs / 1000) % 60).toString().padStart(2, '0')}", color = Muted, fontSize = 13.sp)
                                }
                            }
                            HorizontalDivider(color = Line)
                        }
                    }
                } else if (state.phase != AccessPhase.INITIAL) {
                    item {
                        Text(if (state.account != null) "Renovar acceso" else "Tu música, en Hirmos", fontSize = 26.sp,
                            lineHeight = 32.sp, fontWeight = FontWeight.Bold)
                        Text("Introduce el servidor y tu cuenta de Hirmos.", color = Muted, modifier = Modifier.padding(top = 8.dp))
                    }
                    item { OutlinedTextField(value = server, onValueChange = { server = it }, enabled = !state.busy && state.account == null,
                        label = { Text("Servidor") }, placeholder = { Text("https://music.example.com") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth()) }
                    item { OutlinedTextField(value = email, onValueChange = { email = it }, enabled = !state.busy && state.account == null,
                        label = { Text("Correo") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth()) }
                    item { OutlinedSecureTextField(state = password, enabled = !state.busy,
                        label = { Text("Contraseña") },
                        textObfuscationMode = if (passwordVisible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                        trailingIcon = { TextButton(onClick = { passwordVisible = !passwordVisible }) { Text(if (passwordVisible) "Ocultar" else "Ver") } },
                        modifier = Modifier.fillMaxWidth()) }
                    item {
                        Button(onClick = { val entered = password.text.toString(); password.edit { replace(0, length, "") }; passwordVisible = false; repository.login(server, email, entered) },
                            enabled = available && server.isNotBlank() && email.isNotBlank() && password.text.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(if (state.account == null) "Iniciar sesión" else "Renovar acceso")
                        }
                        if (state.phase == AccessPhase.UNREACHABLE && state.account != null)
                            OutlinedButton(onClick = repository::retrySession, enabled = available, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                                Text("Comprobar acceso guardado")
                            }
                        if (state.account != null || state.phase == AccessPhase.UNREACHABLE)
                            TextButton(onClick = { repository.logout(forgetAccount = true) }, enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Usar otra cuenta") }
                    }
                }
            }
        }
        if (confirmLogout) AlertDialog(onDismissRequest = { confirmLogout = false }, containerColor = SurfaceColor,
            title = { Text("Cerrar acceso online") }, text = { Text("Se detendrá el audio online de este dispositivo. Tu cola permanece en el servidor.") },
            confirmButton = { TextButton(onClick = { confirmLogout = false; repository.logout() }) { Text("Cerrar acceso") } },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Cancelar") } })
    }
}
