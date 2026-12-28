package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.hirmos.android.HirmosApplication
import org.hirmos.android.downloads.*
import org.hirmos.android.network.*
import org.hirmos.android.online.OnlinePlaybackState
import org.hirmos.android.online.lastSong
import org.hirmos.android.online.songKey

private val Menu = outline("Menu") {
    for (y in listOf(6f, 12f, 18f)) { moveTo(4f, y); lineTo(20f, y) }
}
private val Back = outline("Back") {
    moveTo(11f, 5f); lineTo(4f, 12f); lineTo(11f, 19f); moveTo(4f, 12f); lineTo(20f, 12f)
}
private val Home = outline("Home") {
    moveTo(3f, 11f); lineTo(12f, 3f); lineTo(21f, 11f)
    moveTo(5f, 10f); lineTo(5f, 20f); lineTo(10f, 20f); lineTo(10f, 14f)
    lineTo(14f, 14f); lineTo(14f, 20f); lineTo(19f, 20f); lineTo(19f, 10f)
}
internal val Search = outline("Search") {
    moveTo(17f, 10f); arcToRelative(7f, 7f, 0f, true, true, -14f, 0f)
    arcToRelative(7f, 7f, 0f, true, true, 14f, 0f)
    moveTo(15f, 15f); lineTo(21f, 21f)
}
private val Library = outline("Library") {
    for (x in listOf(3f, 8f, 13f)) { moveTo(x, 4f); lineTo(x, 20f) }
    moveTo(16f, 5f); lineTo(21f, 19f)
}

@UnstableApi
@Composable
internal fun CatalogScreen(state: OnlineState, remaining: Long, repository: OnlineRepository,
    playback: OnlinePlaybackState, model: PlaybackViewModel, back: () -> Unit, link: ServerLink) {
    val route = link.route
    val art = repository.artworkPool
    val focus = LocalFocusManager.current
    val field = remember { FocusRequester() }
    val headerButton = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var submitted by remember { mutableIntStateOf(0) }
    // In keyboard mode clearing focus alone can focus the first editable field again.
    LaunchedEffect(submitted, state.detail?.key) {
        if (submitted > 0 || state.detail != null) {
            headerButton.requestFocus()
            keyboard?.hide()
        }
    }
    val query = rememberSaveable(saver = TextFieldState.Saver) { TextFieldState(state.searchTerm) }
    var logout by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val app = LocalContext.current.applicationContext as HirmosApplication
    val downloads = app.downloads
    val network = route != null
    val account = state.account ?: return
    val owner = remember(state.server, account.id) { ownerKey(state.server, account.id) }
    val overview by downloads.overview.collectAsStateWithLifecycle(Downloads())
    val local = overview.takeIf { it.owner == owner } ?: Downloads(owner, busy = true)
    var saved by rememberSaveable(owner) { mutableStateOf(false) }
    var downloadsParent by rememberSaveable(owner) { mutableStateOf<Long?>(null) }
    var focusSearch by remember { mutableStateOf(false) }
    LaunchedEffect(saved, focusSearch) {
        if (!saved && focusSearch) {
            field.requestFocus()
            focusSearch = false
        }
    }
    var panel by rememberSaveable { mutableStateOf<ListeningPanel?>(null) }
    val readingDevice = state.browsingSaved(network)
    val device = state.deviceRoot || !network
    val available = network && !state.busy && remaining == 0L
    val showSaved = {
        repository.cancelRead()
        focus.clearFocus()
        keyboard?.hide()
        menu = false
        panel = null
        saved = true
    }
    val goBack = {
        focus.clearFocus()
        when {
            saved -> saved = false
            !state.canNavigate -> Unit
            else -> {
                // Downloads overlays the catalogue. Restore it on the way back from a linked detail.
                val parent = downloadsParent
                if (parent != (state.detail?.key ?: 0L) && !repository.back()) back()
                if (parent == (repository.state.value.detail?.key ?: 0L)) {
                    repository.cancelRead()
                    downloadsParent = null
                    saved = true
                }
            }
        }
    }
    BackHandler(onBack = goBack)
    LaunchedEffect(network) {
        if (!network && app.reachability.state.value.route == null) repository.useDevice()
    }
    LaunchedEffect(state.destination, state.section, state.loaded, state.detail, state.message, available, device, saved) {
        if (!device && !saved && available && !state.loaded && state.detail == null && state.message == null)
            repository.loadPage()
    }
    val stats by produceState<LibraryStats?>(null, state.catalogRevision, route, device) {
        if (!device && remaining == 0L) value = repository.stats()
    }
    val inventory = local.inventory?.takeIf { it.owner == owner }
    val library = remember(inventory) { inventory?.let(::DeviceLibrary) }
    val navigation = remember(repository, owner, state.canNavigate, remaining, readingDevice, library, keyboard, focus) {
        fun open(entity: MusicEntity, id: String, song: String? = null) {
            if (!repository.state.value.canNavigate) return
            panel = null
            focusSearch = false
            focus.clearFocus()
            keyboard?.hide()
            val fromDownloads = saved
            if (saved) {
                downloadsParent = repository.state.value.detail?.key ?: 0L
                saved = false
            }
            val album = entity == MusicEntity.ALBUM
            val path = app.reachability.state.value
            if (readingDevice || remaining > 0 || path.route == null ||
                ((fromDownloads || path.checking || repository.state.value.reading) && library?.link(entity, id) != null)) {
                repository.openSaved(id, album, song)
            } else if (album) repository.openAlbum(id, song) else repository.openArtist(id)
        }
        MusicNavigation(state.canNavigate,
            focusedAlbum = { id, song -> open(MusicEntity.ALBUM, id, song) }) { entity, id -> open(entity, id) }
    }
    val now = playback.snapshot
    val key = playback.songKey(owner)
    val localTrack = playback.track?.takeIf { it.id == key?.id }
    // A preview is tied to one occurrence and cannot advance, claim or preload an online queue.
    val preview by key(owner, key, art) {
        produceState<RemoteTrack?>(null, route, playback.connected, localTrack, remaining == 0L) {
            if (key != null && network && playback.connected && localTrack == null && !playback.ownsAudio &&
                remaining == 0L && value == null) value = repository.previewTrack(key.id)
        }
    }
    val original = inventory?.songs?.get(key?.id ?: repository.lastSong?.key?.id)
        ?.takeIf { it.ready && it.owner == owner }
    val label = remember(original) { original?.let {
        RemoteTrack(it.ref, it.title, it.artist, it.durationMs, it.album, it.albumId,
            ArtworkRef.parse(it.cover), artistId = it.artistId)
    } }
    val reference = lastSong(owner, repository.lastSong, playback,
        key?.let { occurrence -> preview?.let { occurrence to it } }, label)
    SideEffect {
        if (art === repository.artworkPool && repository.state.value.phase == AccessPhase.READY)
            repository.lastSong = reference
    }
    val frozen = reference?.position?.takeIf { playback.showSavedAction }
    // An empty online player has no action without a route. In particular, an expired
    // reconnect budget must not move a saved row under a user's finger.
    val showPlayer = frozen != null || playback.active && (network || playback.ownsAudio || now?.track != null)
    LaunchedEffect(showPlayer) { if (!showPlayer) panel = null }
    val downloadActions = DownloadActions(downloads, owner, local, showSaved, network,
        reference?.remote == true, readingDevice, model::playDownloaded, link, app.reachability::retry)
    val tap = playback.tap(owner)
    val controls = remember(model, tap) { CatalogControls(
        play = { track -> if (track.albumId == null) model.onlineSingle(track.id) else model.onlineAlbum(track.albumId, track.id) },
        album = { id, shuffle -> model.onlineAlbum(id, shuffle = shuffle) },
        list = model::onlineSongList,
        single = model::onlineSingle,
        claim = { model.claimOnline(tap) },
        toggle = { model.onlineControl(if (it) "pause" else "play", tap = tap) },
    ) }
    val playing = CatalogPlayback(now?.track, frozen == null && now?.status == "playing",
        network && playback.connected && !playback.controlsBusy && !readingDevice,
        reference?.track, playback.transferLabel(), playback.showToggle, playback.canToggle, frozen)
    CompositionLocalProvider(LocalArtwork provides art, LocalCatalogRevision provides state.catalogRevision,
        LocalDownloads provides downloadActions, LocalMusicNavigation provides navigation) {
        Scaffold(containerColor = Background, topBar = {
            Column(Modifier.fillMaxWidth().statusBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                Row(Modifier.fillMaxWidth().padding(start = 2.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        val canReturn = saved || downloadsParent != null || state.detail != null ||
                            state.destination == Destination.SEARCH && state.searchTerm.isNotBlank()
                        IconButton(modifier = Modifier.focusRequester(headerButton),
                            onClick = { if (canReturn) goBack() else menu = true }) {
                            if (canReturn) Icon(Back, "Volver", tint = TextColor)
                            else Icon(Menu, "Menú de Hirmos", tint = Muted)
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = SurfaceRaised) {
                            Column(Modifier.widthIn(max = 264.dp).padding(horizontal = 16.dp, vertical = 10.dp)) {
                                Eyebrow("MI CUENTA")
                                Text(account.name, fontWeight = FontWeight.Bold)
                                Text(state.server, color = Muted, fontSize = 12.sp)
                            }
                            HorizontalDivider(color = Line)
                            DropdownMenuItem(text = { Text("Descargas") }, onClick = showSaved)
                            DropdownMenuItem(text = { Text("Escuchar sin conexión") },
                                onClick = { menu = false; model.enterLocal(owner) })
                            DropdownMenuItem(text = { Text("Actualizar") }, enabled = available && !device && state.detail == null && state.destination != Destination.SEARCH,
                                onClick = { menu = false; repository.loadPage(refresh = true) })
                            DropdownMenuItem(text = { Text("Cerrar acceso") }, enabled = !state.busy, onClick = { menu = false; logout = true })
                        }
                    }
                    if (saved) {
                        Text("Descargas", fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { model.enterLocal(owner) }) { Text("Sin conexión") }
                        TextButton(enabled = !local.busy && !local.scheduled, onClick = downloads::verify) { Text("Verificar") }
                    } else LibrarySearch(query, field, state.canNavigate) {
                        downloadsParent = null
                        if (query.text.toString() != it) query.setTextAndPlaceCursorAtEnd(it)
                        submitted++
                        repository.search(it, device = device || remaining > 0)
                    }
                }
                Box(Modifier.fillMaxWidth().height(2.dp)) {
                    HorizontalDivider(color = Line)
                    if (if (saved) local.busy else state.busy && (!device || !state.reading)) LinearProgressIndicator(Modifier.fillMaxSize())
                }
                if (!saved && local.scheduled) TransferStrip(downloadActions)
                if (!saved) {
                    val pending = state.pending
                    val current = state.detail
                    val savedHere = when (current) {
                        is Detail.Album -> library?.link(MusicEntity.ALBUM, current.album.id)
                        is Detail.Artist -> library?.link(MusicEntity.ARTIST, current.info.artist.id)
                        else -> null
                    }
                    val pendingHere = pending != null && library?.link(
                        if (pending.isAlbum) MusicEntity.ALBUM else MusicEntity.ARTIST, pending.id) != null
                    DeviceBar(state, downloadActions, remaining, savedHere != null, pendingHere,
                        pin = repository::selectDeviceRoot,
                        browse = {
                            when {
                                pendingHere -> repository.useDevice()
                                current is Detail.Artist -> repository.openSaved(current.info.artist.id, false)
                                current is Detail.Album -> repository.openSaved(current.album.id, true, current.focus)
                                current != null -> showSaved()
                                else -> repository.selectDeviceRoot(true)
                            }
                        },
                        online = {
                            val target = state.detail as? Detail.Saved
                            when {
                                target != null && target.isAlbum -> repository.openAlbum(target.id, target.focus)
                                target != null -> repository.openArtist(target.id)
                                state.detail != null -> Unit
                                state.destination == Destination.SEARCH -> repository.search(state.searchTerm)
                                else -> {
                                    repository.selectDeviceRoot(false)
                                    repository.loadPage(refresh = true)
                                }
                            }
                        })
                    if (state.detail is Detail.Saved && state.message != null) {
                        Text(state.message, color = Amber, fontSize = 13.sp, lineHeight = 18.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                    }
                }
            }
        }, bottomBar = {
            Column(Modifier.background(SurfaceColor).navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                if (showPlayer)
                    OnlinePlayer(playback, model, repository, playing.current, frozen, panel) { panel = it }
                HorizontalDivider(color = Line)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    fun open(destination: Destination) {
                        focus.clearFocus()
                        saved = false
                        downloadsParent = null
                        repository.navigate(destination, device = device)
                        focusSearch = destination == Destination.SEARCH
                    }
                    NavItem("Inicio", Home, !saved && state.destination == Destination.HOME) { open(Destination.HOME) }
                    NavItem("Buscar", Search, !saved && state.destination == Destination.SEARCH) { open(Destination.SEARCH) }
                    NavItem("Biblioteca", Library, !saved && state.destination == Destination.LIBRARY, weight = 1.24f) { open(Destination.LIBRARY) }
                    if (showPlayer && playback.active) NavItem("Cola", QueueIcon, panel == ListeningPanel.QUEUE) {
                        focus.clearFocus()
                        keyboard?.hide()
                        panel = ListeningPanel.QUEUE
                    }
                }
            }
        }) { padding ->
            CatalogBody(state, repository, stats, playing, controls, available && !readingDevice, remaining,
                Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(), saved)
        }
        if (logout) AlertDialog(onDismissRequest = { logout = false }, containerColor = SurfaceColor,
            title = { Text("Cerrar acceso online") }, text = { Text("Se pausarán las descargas y se detendrá el audio online de este dispositivo. Los archivos guardados se conservan y tu cola permanece en el servidor.") },
            confirmButton = { TextButton(onClick = { logout = false; repository.logout() }) { Text("Cerrar acceso") } },
            dismissButton = { TextButton(onClick = { logout = false }) { Text("Cancelar") } })
    }
}

@Composable
private fun RowScope.NavItem(label: String, icon: ImageVector, active: Boolean, weight: Float = 1f, click: () -> Unit) {
    val color = if (active) Amber else Muted
    Column(Modifier.weight(weight).heightIn(min = 54.dp).selectable(active, role = Role.Tab, onClick = click)
        .padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(icon, null, Modifier.size(20.dp), tint = color)
        Text(label, color = color, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LibrarySearch(input: TextFieldState, field: FocusRequester, enabled: Boolean, submit: (String) -> Unit) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val query = input.text.toString()
    val allowed = enabled && query.isNotBlank()
    val search = {
        if (allowed) {
            focus.clearFocus(force = true)
            keyboard?.hide()
            submit(query.trim())
        }
    }
    val shape = RoundedCornerShape(10.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(SurfaceColor, shape).border(1.dp, Line, shape)
        .padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Search, null, Modifier.size(17.dp), tint = Muted)
        val hint = "Artistas, álbumes o canciones"
        BasicTextField(state = input, inputTransformation = InputTransformation.maxLengthReject(200),
            modifier = Modifier.weight(1f).focusRequester(field).semantics { contentDescription = hint },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = { search() }, lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = LocalTextStyle.current.copy(color = TextColor, fontSize = 14.sp),
            cursorBrush = SolidColor(Amber), decorator = { inner ->
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text(hint, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
            })
        if (query.isNotEmpty()) IconButton(onClick = { input.setTextAndPlaceCursorAtEnd(""); field.requestFocus() }) {
            Icon(CloseIcon, "Borrar búsqueda", Modifier.size(18.dp), tint = Muted)
        }
        Text("Buscar", color = if (enabled) Amber else Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = "Buscar en Hirmos") {
                if (allowed) search() else field.requestFocus()
            }.heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = 12.dp))
    }
}
