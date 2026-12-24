package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
        else session.copy(connected = false, busy = false, ownsAudio = false, message = player.status,
            connecting = player.binding, recoverable = false)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, state.phase, state.account?.id, state.server, model) {
        if (state.phase == AccessPhase.READY) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // One fresh attempt per foreground visit after bounded transport recovery.
            // No queue operation, transfer of authority, play or retry of a previous command.
            model.connect()
            model.state.first { it.connected }
            model.online.first { it.automaticReconnect }
            model.recoverOnline()
        }
    }
    LaunchedEffect(state.phase, player.connected) {
        if (state.phase == AccessPhase.READY && player.connected && !playback.active) model.connectOnline()
    }
    var server by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    // Never SavedState, disk, telemetry or a process-recreation bundle.
    val password = remember { TextFieldState() }
    var passwordVisible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { repository.initialize() }
    LaunchedEffect(state.server, state.account) { server = state.server; email = state.account?.email.orEmpty() }
    LaunchedEffect(state.phase) {
        if (state.phase == AccessPhase.READY) { password.edit { replace(0, length, "") }; passwordVisible = false }
    }
    var remaining by remember { mutableLongStateOf(0) }
    LaunchedEffect(state.retryAt) {
        do {
            remaining = ((state.retryAt - System.nanoTime() / 1_000_000 + 999) / 1000).coerceAtLeast(0)
            if (remaining > 0) delay(500)
        } while (remaining > 0)
    }
    val available = !state.busy && remaining == 0L
    HirmosTheme {
        if (state.phase == AccessPhase.READY) {
            key(state.server, state.account?.id) {
                CatalogScreen(state, remaining, repository, playback, model, back, samples)
            }
            return@HirmosTheme
        }
        BackHandler(onBack = back)
        Scaffold(containerColor = Background, topBar = {
            TopAppBar(title = { Text("Conectar a Hirmos", fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { TextButton(onClick = back) { Text("Volver") } },
                actions = { TextButton(onClick = samples) { Text("Muestras") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background))
        }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                item {
                    Eyebrow("HIRMOS")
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
                if (state.phase != AccessPhase.INITIAL) {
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
    }
}
