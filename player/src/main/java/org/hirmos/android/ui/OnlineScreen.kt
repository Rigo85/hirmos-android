package org.hirmos.android.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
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
import androidx.compose.ui.platform.LocalContext
import org.hirmos.android.HirmosApplication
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
import org.hirmos.android.downloads.ownerKey
import androidx.media3.common.util.UnstableApi

@Composable
internal fun retryCountdown(retryAt: Long): Long {
    fun seconds() = ((retryAt - System.nanoTime() / 1_000_000 + 999) / 1000).coerceAtLeast(0)
    var remaining by remember(retryAt) { mutableLongStateOf(seconds()) }
    LaunchedEffect(retryAt) {
        while (remaining > 0) {
            delay(500)
            remaining = seconds()
        }
    }
    return remaining
}

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
fun OnlineScreen(repository: OnlineRepository, model: PlaybackViewModel, back: () -> Unit,
    returning: Boolean = false) {
    val state by repository.state.collectAsStateWithLifecycle()
    val app = LocalContext.current.applicationContext as HirmosApplication
    val monitor = app.reachability
    val link by monitor.state.collectAsStateWithLifecycle()
    val route = link.route
    LaunchedEffect(state.reading, state.pending?.key, returning) {
        if (state.reading && !returning) {
            delay(1_500)
            if (repository.state.value.reading) monitor.suspect()
        }
    }
    var lastRoute by remember { mutableStateOf(route) }
    LaunchedEffect(route, returning) {
        if (lastRoute != route && route != null && !returning) {
            delay(400)
            val current = repository.state.value
            if (current.phase == AccessPhase.UNREACHABLE && !current.busy &&
                current.failure in setOf(OnlineFailure.Kind.NETWORK, OnlineFailure.Kind.UNAVAILABLE))
                repository.retrySession()
        }
        lastRoute = route
    }
    val projection by model.online.collectAsStateWithLifecycle()
    val session = if (projection.snapshot != null && app.onlinePlayback.profile !=
        state.account?.let { ownerKey(state.server, it.id) }) org.hirmos.android.online.OnlinePlaybackState()
        else if (route == null) projection.copy(connected = false, remote = null) else projection
    val player by model.state.collectAsStateWithLifecycle()
    val rejected by model.commandMessage.collectAsStateWithLifecycle()
    val playback = if (player.connected) session.copy(message = session.message ?: rejected)
        else session.copy(connected = false, busy = false, ownsAudio = false, message = player.status,
            connecting = player.binding, recoverable = false)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, returning, monitor) {
        if (!returning) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { monitor.foreground() }
    }
    LaunchedEffect(lifecycle, state.phase, state.account?.id, state.server, model, route, returning) {
        if (!returning && state.phase == AccessPhase.READY) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // One fresh attempt per foreground visit after bounded transport recovery.
            // No queue operation, transfer of authority, play or retry of a previous command.
            model.connect()
            if (route == null) return@repeatOnLifecycle
            delay(400)
            model.state.first { it.connected }
            model.online.first { it.automaticReconnect }
            model.recoverOnline()
        }
    }
    LaunchedEffect(state.phase, player.connected, returning, route) {
        if (state.phase == AccessPhase.READY && player.connected) {
            if (returning) model.finishReturn()
            else if (route != null && !playback.active) model.connectOnline()
        }
    }
    var server by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    // Never SavedState, disk, telemetry or a process-recreation bundle.
    val password = remember { TextFieldState() }
    var passwordVisible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (!returning) repository.initialize() }
    LaunchedEffect(state.server, state.account) { server = state.server; email = state.account?.email.orEmpty() }
    LaunchedEffect(state.phase) {
        if (state.phase == AccessPhase.READY) { password.edit { replace(0, length, "") }; passwordVisible = false }
    }
    val remaining = retryCountdown(state.retryAt)
    val available = route != null && !state.busy && remaining == 0L
    HirmosTheme {
        if (!returning && state.phase == AccessPhase.READY) {
            key(state.server, state.account?.id) {
                CatalogScreen(state, remaining, repository, playback, model, back, link)
            }
            return@HirmosTheme
        }
        var changeProfile by remember(returning, state.server, state.account?.id) { mutableStateOf(false) }
        BackHandler(onBack = back)
        if (returning && changeProfile && !state.busy && state.phase != AccessPhase.READY) {
            AlertDialog(onDismissRequest = { changeProfile = false },
                title = { Text("¿Usar otra cuenta?") },
                text = { Text("Se pausará la música. Las descargas y escuchas pendientes quedarán guardadas para la cuenta actual.") },
                confirmButton = {
                    TextButton(onClick = { changeProfile = false; model.changeProfile() }) { Text("Cambiar de cuenta") }
                },
                dismissButton = { TextButton(onClick = { changeProfile = false }) { Text("Cancelar") } })
        }
        Scaffold(containerColor = Background, topBar = {
            TopAppBar(title = { Text(if (returning) "Volver a online" else "Conectar a Hirmos",
                fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { if (returning) TextButton(onClick = back) { Text("Volver") } },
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
                if (!returning && state.account != null && state.server.isNotBlank()) item {
                    val owner = ownerKey(state.server, requireNotNull(state.account).id)
                    OutlinedButton(onClick = { model.enterLocal(owner) }, enabled = player.connected && (!state.busy || state.validatingSession),
                        modifier = Modifier.fillMaxWidth()) { Text("Escuchar sin conexión") }
                }
                if (!returning && state.validatingSession) item {
                    Text("Comprobando tu acceso. Puedes abrir tus descargas ahora.", color = Muted)
                } else if (returning && (state.phase == AccessPhase.READY || state.busy)) item {
                    Text("Comprobando el acceso. La música local seguirá sonando hasta validar tu cuenta.", color = Muted)
                    if (!player.connected) TextButton(onClick = model::connect) { Text("Recuperar reproductor") }
                } else if (state.phase == AccessPhase.UNREACHABLE && state.account != null) {
                    item {
                        Text("Sin conexión a Hirmos", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text(if (returning) "Pulsa Volver para seguir escuchando lo guardado."
                            else "Puedes escuchar tus descargas mientras se restablece la conexión.",
                            color = Muted, modifier = Modifier.padding(vertical = 10.dp))
                        OutlinedButton(onClick = repository::retrySession, enabled = available,
                            modifier = Modifier.fillMaxWidth()) { Text("Comprobar acceso guardado") }
                        TextButton(onClick = {
                            if (returning) changeProfile = true else repository.logout(forgetAccount = true)
                        }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Usar otra cuenta") }
                    }
                } else if (state.phase != AccessPhase.INITIAL) {
                    item {
                        Text(if (state.account != null) "Renovar acceso" else "Tu música, en Hirmos", fontSize = 26.sp,
                            lineHeight = 32.sp, fontWeight = FontWeight.Bold)
                        Text(if (returning) "Renueva tu cuenta para volver a online o pulsa Volver para seguir sin conexión."
                            else "Introduce el servidor y tu cuenta de Hirmos.", color = Muted, modifier = Modifier.padding(top = 8.dp))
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
                        modifier = Modifier.fillMaxWidth().then(if (passwordVisible) Modifier else Modifier.maskedValue(password))) }
                    item {
                        RecoveryLink(server, route != null, !state.busy)
                        Button(onClick = { val entered = password.text.toString(); password.edit { replace(0, length, "") }; passwordVisible = false; repository.login(server, email, entered) },
                            enabled = available && server.isNotBlank() && email.isNotBlank() && password.text.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(if (state.account == null) "Iniciar sesión" else "Renovar acceso")
                        }
                        if (state.account != null || !returning && state.phase == AccessPhase.UNREACHABLE)
                            TextButton(onClick = {
                                if (returning) changeProfile = true else repository.logout(forgetAccount = true)
                            }, enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Usar otra cuenta") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RecoveryLink(server: String, online: Boolean, enabled: Boolean) {
    val context = LocalContext.current
    var warning by remember(server, online) { mutableStateOf<String?>(null) }
    TextButton(onClick = {
        val address = runCatching { ServerAddress.parse(server, org.hirmos.android.BuildConfig.ALLOW_LAB_HTTP) }.getOrNull()
        warning = when {
            address == null -> "Comprueba la dirección del servidor Hirmos."
            !online -> "Necesitas conexión para recuperar tu contraseña."
            else -> try {
                val browser = Intent(Intent.ACTION_VIEW, address.recoveryPage.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
                context.startActivity(browser)
                null
            } catch (_: ActivityNotFoundException) { "No se encontró un navegador disponible." }
            catch (_: SecurityException) { "No se pudo abrir la recuperación en el navegador." }
        }
    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled) {
        Text("Olvidé mi contraseña")
    }
    warning?.let { Text(it, color = Amber, modifier = Modifier.padding(bottom = 8.dp)) }
}
