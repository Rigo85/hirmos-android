package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
    val playback by model.online.collectAsStateWithLifecycle()
    val player by model.state.collectAsStateWithLifecycle()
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
    val goBack = { if (state.album != null && !state.busy) repository.closeAlbum() else back() }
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
            if (playback.active && state.phase == AccessPhase.READY) OnlinePlayer(playback, model)
        }, topBar = {
            TopAppBar(title = { Text(if (state.phase == AccessPhase.READY) (if (state.album != null) "Álbum" else "Tu biblioteca") else "Conectar a Hirmos",
                fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }, navigationIcon = {
                TextButton(onClick = goBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Volver") }
            }, actions = { TextButton(onClick = samples) { Text("Muestras") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background))
        }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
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
                    if (album == null) item {
                        Text(state.account?.name.orEmpty(), fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold)
                        Text(state.server, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { if (state.album != null) repository.openAlbum(state.album!!.id) else repository.loadAlbums() }, enabled = available) { Text("Actualizar") }
                            TextButton(onClick = { confirmLogout = true }, enabled = !state.busy) { Text("Cerrar acceso") }
                        }
                    }
                    if (album == null) {
                        item { Text("Álbumes", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
                        if (state.libraryLoaded && state.albums.isEmpty()) item { Text("Todavía no hay álbumes disponibles.", color = Muted) }
                        items(state.albums, key = { it.id }) { row ->
                            Surface(color = SurfaceColor, shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth().clickable(enabled = available) { repository.openAlbum(row.id) }) {
                                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    AlbumArtwork(Modifier.size(56.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(row.name, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                        Text(row.artist, color = Muted, fontSize = 13.sp)
                                        Text("${row.songCount} canciones" + (row.year?.let { " · $it" } ?: ""), color = Muted, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                        if (state.nextCursor != null) item { OutlinedButton(onClick = { repository.loadAlbums(more = true) }, enabled = available) { Text("Cargar más álbumes") } }
                    } else {
                        item {
                            Text(album.name, fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold)
                            Text(album.artist, color = Muted, modifier = Modifier.padding(top = 8.dp))
                            Text("${album.songCount} canciones", color = Muted, fontSize = 13.sp)
                            Button(onClick = { model.onlineAlbum(album.id) }, enabled = playback.connected && !playback.controlsBusy,
                                modifier = Modifier.padding(top = 16.dp).heightIn(min = 48.dp)) {
                                Icon(PlayIcon, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Reproducir álbum")
                            }
                        }
                        items(album.tracks, key = { it.id }) { track ->
                            val current = playback.snapshot?.track == track.id
                            val playing = current && playback.snapshot?.status == "playing"
                            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { if (current) model.onlineControl(if (playback.snapshot?.status == "playing") "pause" else "play")
                                    else model.onlineAlbum(album.id, album.tracks.indexOf(track)) },
                                    enabled = playback.connected && (!playback.controlsBusy || playing)) {
                                    Icon(if (playing) PauseIcon else PlayIcon,
                                        if (playing) "Pausar ${track.title}" else "Reproducir ${track.title}", tint = if (current) Amber else Muted)
                                }
                                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                    Text(track.title, fontWeight = FontWeight.SemiBold, color = if (current) Amber else MaterialTheme.colorScheme.onSurface)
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
