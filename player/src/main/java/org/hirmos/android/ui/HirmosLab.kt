package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.delay
import org.hirmos.android.R
import org.hirmos.android.playback.LabCatalog

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
fun HirmosLab(model: PlaybackViewModel, closeView: () -> Unit, connectOnline: () -> Unit = {}) {
    val state by model.state.collectAsStateWithLifecycle()
    val warning by model.storageWarning.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var queue by rememberSaveable { mutableStateOf(false) }
    var about by rememberSaveable { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, model) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { model.refresh(); delay(250) }
        }
    }
    BackHandler(enabled = expanded && !queue && !about) { expanded = false }
    HirmosTheme {
        if (expanded) {
            NowPlaying(state, model, warning, collapse = { expanded = false },
                showQueue = { queue = true }, showAbout = { about = true }, closeView = closeView, connectOnline = connectOnline)
        } else {
            Scaffold(containerColor = Background, topBar = {
                TopAppBar(title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(painterResource(R.drawable.hirmos_mark), null, tint = Amber, modifier = Modifier.size(25.dp))
                        Text("Hirmos", fontWeight = FontWeight.Bold, fontSize = 22.sp)
                    }
                }, actions = {
                    if (LocalDensity.current.fontScale < 1.4f) Text("Laboratorio", color = Muted, fontSize = 11.sp)
                    PlayerMenu(showAbout = { about = true }, closeView = closeView, connectOnline = connectOnline)
                }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Background))
            }, bottomBar = {
                MiniPlayer(state, model, expand = { expanded = true }, showQueue = { queue = true })
            }) { padding ->
                LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 24.dp)) {
                    item {
                        AlbumSummary()
                        Text("2 canciones · 36 segundos", color = Muted, fontSize = 13.sp,
                            modifier = Modifier.padding(top = 20.dp, bottom = 16.dp))
                        Button(onClick = model::playAlbum, enabled = state.loaded,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Icon(PlayIcon, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Reproducir álbum", fontWeight = FontWeight.Bold)
                        }
                        PlaybackNotice(state, warning, model::connect, Modifier.padding(top = 12.dp))
                        Row(Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Canciones", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text("2", color = Muted, fontSize = 13.sp)
                        }
                    }
                    itemsIndexed(LabCatalog.titles, key = { index, _ -> LabCatalog.ids[index] }) { index, title ->
                        TrackRow(index, title, state, onClick = { model.select(index) })
                    }
                    item {
                        Text("Dos muestras para explorar el reproductor.", color = Muted, fontSize = 12.sp,
                            modifier = Modifier.padding(top = 20.dp))
                    }
                }
            }
        }
        if (queue) {
            ModalBottomSheet(onDismissRequest = { queue = false },
                sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden,
                    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
                containerColor = SurfaceColor, contentColor = TextColor) {
                LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
                    item {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Eyebrow("TU HILO")
                                Text("Cola de reproducción", fontSize = 22.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(top = 6.dp))
                            }
                            IconButton(onClick = { queue = false }, modifier = Modifier.size(48.dp)) {
                                Icon(CloseIcon, "Cerrar cola")
                            }
                        }
                        Text("2 canciones · 36 segundos", color = Muted, fontSize = 13.sp,
                            modifier = Modifier.padding(top = 8.dp, bottom = 16.dp))
                    }
                    itemsIndexed(LabCatalog.titles, key = { index, _ -> LabCatalog.ids[index] }) { index, title ->
                        TrackRow(index, title, state, onClick = { model.select(index) })
                    }
                }
            }
        }
        if (about) {
            AlertDialog(onDismissRequest = { about = false }, containerColor = SurfaceColor,
                title = { Text("Acerca de esta prueba") },
                text = { Text("Puedes escuchar las dos muestras con la pantalla apagada.\n\nPara reproducir tu música, abre Más opciones y elige Conectar a Hirmos. Inicia sesión, abre un álbum y toca Reproducir álbum o elige una canción.\n\nSi Android cierra la aplicación, al volver puedes recuperar el control con Reproducir aquí.") },
                confirmButton = { TextButton(onClick = { about = false }) { Text("Entendido") } })
        }
    }
}

@Composable
internal fun Eyebrow(text: String, maxLines: Int = 1) {
    Text(text, color = Amber, fontSize = 10.sp, letterSpacing = 1.5.sp, lineHeight = 15.sp, fontWeight = FontWeight.Bold,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun AlbumSummary() {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = LocalDensity.current.fontScale >= 1.4f && maxWidth < 500.dp
        val coverSize = if (maxWidth < 300.dp) 80.dp else 104.dp
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                AlbumArtwork(Modifier.size(88.dp))
                AlbumDescription()
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
                AlbumArtwork(Modifier.size(coverSize))
                AlbumDescription(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun AlbumDescription(modifier: Modifier = Modifier) {
    Column(modifier) {
        Eyebrow("ÁLBUM")
        Spacer(Modifier.height(8.dp))
        Text("Prueba de continuidad", fontSize = 24.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("Audio local de prueba", color = Muted, fontSize = 13.sp)
    }
}

@Composable
internal fun PlayerMenu(showAbout: () -> Unit, closeView: () -> Unit, connectOnline: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.size(48.dp)) { Icon(MoreIcon, "Más opciones") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = SurfaceRaised) {
            DropdownMenuItem(text = { Text("Conectar a Hirmos") }, onClick = { open = false; connectOnline() })
            DropdownMenuItem(text = { Text("Acerca de esta prueba") }, onClick = { open = false; showAbout() })
            DropdownMenuItem(text = { Text("Cerrar vista de prueba") }, onClick = { open = false; closeView() })
        }
    }
}

@Composable
internal fun TrackRow(index: Int, title: String, state: PlaybackUiState, onClick: () -> Unit) {
    val current = state.loaded && index == state.index
    val active = current && state.wantsPlayback
    Row(Modifier.fillMaxWidth().background(if (current) Amber.copy(alpha = .10f) else Color.Transparent, RoundedCornerShape(10.dp))
        .clickable(enabled = state.loaded, role = Role.Button, onClick = onClick)
        .semantics(mergeDescendants = true) {
            selected = current
            contentDescription = "${if (active) "Pausar" else "Reproducir"} $title"
            if (current) stateDescription = state.status
        }.heightIn(min = 76.dp).padding(start = 8.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(32.dp), contentAlignment = Alignment.Center) {
            if (current) Icon(if (active) PauseIcon else PlayIcon, null, tint = Amber, modifier = Modifier.size(20.dp))
            else Text("${index + 1}", color = Muted, fontSize = 13.sp)
        }
        Column(Modifier.weight(1f).padding(start = 8.dp, end = 12.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, color = if (current) Amber else TextColor,
                fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("Audio local de prueba", color = Muted, fontSize = 12.sp,
                modifier = Modifier.padding(top = 3.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text("0:18", color = Muted, fontSize = 12.sp)
    }
    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 48.dp))
}

@Composable
internal fun PlaybackNotice(state: PlaybackUiState, warning: String?, reconnect: () -> Unit, modifier: Modifier = Modifier) {
    if (state.error != null || warning != null || !state.connected) {
        Column(modifier.fillMaxWidth().background(SurfaceRaised, RoundedCornerShape(10.dp)).padding(12.dp)) {
            Text(state.error ?: warning ?: state.status, color = TextColor, fontSize = 13.sp)
            if (!state.connected) TextButton(onClick = reconnect) { Text("Reconectar reproductor") }
        }
    }
}
