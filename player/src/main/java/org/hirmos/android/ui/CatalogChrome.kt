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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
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
import org.hirmos.android.online.queueBasis
import org.hirmos.android.online.songKey

private val Menu = outline("Menu") {
    for (y in listOf(6f, 12f, 18f)) { moveTo(4f, y); lineTo(20f, y) }
}
internal val Back = outline("Back") {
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
    val playlist = state.detail as? Detail.Playlist
    LaunchedEffect(saved, focusSearch, playlist != null) {
        if (!saved && playlist == null && focusSearch) {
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
    LaunchedEffect(state.destination, state.section, state.loaded, state.detail, state.message, available, device, saved,
        state.settings != null) {
        if (state.settings == null && !device && !saved && available && !state.loaded && state.detail == null && state.message == null)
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
    val short = compactHeight()
    val combineBars = short && LocalWindowInfo.current.containerSize.width >= with(LocalDensity.current) { 640.dp.roundToPx() }
    val tap = playback.tap(owner)
    val controls = remember(model, tap) { CatalogControls(
        play = { track -> if (track.albumId == null) model.onlineSingle(track.id) else model.onlineAlbum(track.albumId, track.id) },
        album = { id, shuffle -> model.onlineAlbum(id, shuffle = shuffle) },
        list = model::onlineSongList,
        favorites = model::onlineFavorites,
        playlist = model::onlinePlaylist,
        single = model::onlineSingle,
        search = model::onlineSearch,
        claim = { model.claimOnline(tap) },
        openPlayer = { panel = ListeningPanel.PLAYER },
        toggle = { model.onlineControl(if (it) "pause" else "play", tap = tap) },
    ) }
    val playing = CatalogPlayback(now?.track, frozen == null && now?.status == "playing",
        network && playback.connected && !playback.controlsBusy && !readingDevice,
        reference?.track, playback.transferLabel(), playback.showToggle, playback.canToggle, frozen,
        now?.queue?.firstOrNull { it.id == now.anchor.item }?.playlistItem,
        now?.takeIf { network && playback.connected && it.queue.isNotEmpty() }?.let { QueueToSave(it.queueRevision, it.anchor.item) },
        stopped = now?.status == "stopped", supportsPlayNow = now?.supportsPlayNow == true)
    val favoriteActions = remember(state, available, repository) { FavoriteActions(state, available, repository) }
    val playlistTools = remember(repository, available, state.playlistNotice) {
        PlaylistTools(repository.lists, available, state.playlistNotice)
    }
    val queueNotice by model.queueNotice.collectAsStateWithLifecycle()
    val queueEnabled = network && playback.connected && !playback.controlsBusy
    val queueTools = remember(model, owner, now?.queueBasis, queueEnabled) {
        QueueTools(now?.queueBasis, queueEnabled, now?.track, { model.onlineQueueEdit(owner, it) }) {
            focus.clearFocus()
            keyboard?.hide()
            panel = ListeningPanel.QUEUE
        }
    }
    LaunchedEffect(queueNotice) {
        queueNotice?.takeUnless { it.problem }?.let {
            kotlinx.coroutines.delay(5_000)
            model.dismissQueueNotice(it)
        }
    }
    LaunchedEffect(state.playlistNotice) {
        if (state.playlistNotice != null) {
            kotlinx.coroutines.delay(5_000)
            repository.lists.clearNotice()
        }
    }
    CompositionLocalProvider(LocalArtwork provides art, LocalCatalogRevision provides state.catalogRevision,
        LocalQueue provides if ((readingDevice || saved) && panel == null) null else queueTools,
        LocalFavorites provides if (readingDevice || saved) null else favoriteActions,
        LocalPlaylists provides if (readingDevice || saved) null else playlistTools,
        LocalDownloads provides downloadActions, LocalMusicNavigation provides navigation) {
        Scaffold(containerColor = Background, topBar = {
            Column(Modifier.fillMaxWidth().statusBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                val gutter = if (short) 0.dp else 6.dp
                Row(Modifier.fillMaxWidth().padding(start = 2.dp, end = 14.dp, top = gutter, bottom = gutter),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        val canReturn = saved || downloadsParent != null || state.detail != null ||
                            state.destination == Destination.PLAYLISTS ||
                            state.destination == Destination.SEARCH && state.searchTerm.isNotBlank()
                        IconButton(modifier = Modifier.focusRequester(headerButton),
                            onClick = { if (canReturn) goBack() else menu = true }) {
                            if (canReturn) Icon(Back, "Volver", tint = TextColor)
                            else Icon(Menu, "Menú de Hirmos", tint = Muted)
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = SurfaceRaised) {
                            AccountMenuEntry(account.name, state.server, state.canNavigate) {
                                menu = false
                                focus.clearFocus()
                                keyboard?.hide()
                                repository.settings.open()
                            }
                            HorizontalDivider(color = Line)
                            DropdownMenuItem(text = { Text("Playlists") }, enabled = state.canNavigate,
                                leadingIcon = { Icon(PlaylistIcon, null) },
                                onClick = {
                                    menu = false
                                    focus.clearFocus()
                                    downloadsParent = null
                                    repository.navigate(Destination.PLAYLISTS, device = device)
                                })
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
                    } else if (playlist != null) {
                        key(playlist.key) {
                            val filter = rememberSaveable(saver = TextFieldState.Saver) { TextFieldState(playlist.page.query) }
                            LibrarySearch(filter, remember { FocusRequester() }, available, playlist.page.query) {
                                repository.lists.refresh(it)
                            }
                        }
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
                val mini = @Composable {
                    OnlinePlayer(playback, model, repository, playing.current, frozen, panel) { panel = it }
                }
                val destinations = @Composable {
                    fun open(destination: Destination) {
                        focus.clearFocus()
                        saved = false
                        downloadsParent = null
                        repository.navigate(destination, device = device)
                        focusSearch = destination == Destination.SEARCH && repository.state.value.detail == null
                    }
                    NavItem("Inicio", Home, !saved && state.destination == Destination.HOME) { open(Destination.HOME) }
                    NavItem("Buscar", Search, !saved && state.destination == Destination.SEARCH) { open(Destination.SEARCH) }
                    NavItem("Biblioteca", Library, !saved && (state.destination == Destination.LIBRARY ||
                        state.destination == Destination.PLAYLISTS)) { open(Destination.LIBRARY) }
                    NavItem("Favoritos", HeartIcon, !saved && state.destination == Destination.FAVORITES) { open(Destination.FAVORITES) }
                    if (showPlayer && playback.active) NavItem("Cola", QueueIcon, panel == ListeningPanel.QUEUE) {
                        focus.clearFocus()
                        keyboard?.hide()
                        panel = ListeningPanel.QUEUE
                    }
                }
                if (combineBars && showPlayer) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { mini() }
                        VerticalDivider(Modifier.height(48.dp), color = Line)
                        NavigationStrip(Modifier.weight(1f), destinations)
                    }
                } else {
                    if (showPlayer) mini()
                    HorizontalDivider(color = Line)
                    NavigationStrip(Modifier.fillMaxWidth(), destinations)
                }
            }
        }, snackbarHost = {
            val feedback = queueNotice?.takeUnless { it.problem }
            if (feedback != null && panel == null) {
                Snackbar(modifier = Modifier.padding(12.dp), containerColor = SurfaceRaised, contentColor = TextColor,
                    action = { TextButton(onClick = {
                        model.dismissQueueNotice(feedback)
                        queueTools.show()
                    }) { Text("Ver cola") } },
                    dismissAction = { IconButton(onClick = { model.dismissQueueNotice(feedback) }) { Icon(CloseIcon, "Cerrar aviso") } }) {
                    Text(feedback.text)
                }
            } else state.playlistNotice?.takeIf { panel == null }?.let {
                Snackbar(modifier = Modifier.padding(12.dp), containerColor = SurfaceRaised, contentColor = TextColor,
                    dismissAction = { IconButton(onClick = repository.lists::clearNotice) { Icon(CloseIcon, "Cerrar aviso") } }) {
                    Text(it)
                }
            }
        }) { padding ->
            CatalogBody(state, repository, stats, playing, controls, available && !readingDevice, remaining,
                Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(), saved) {
                model.enterLocal(owner)
            }
        }
        state.playlistDialog?.takeUnless { it.fromDrag && it.problem == null && state.busy }?.let {
            PlaylistDialogContent(it, repository.lists, state, available, remaining)
        }
        state.settings?.let { settings ->
            AccountScreen(settings, account, state.server, repository.settings, network, state.busy, state.reading, remaining)
        }
        queueNotice?.takeIf { it.problem }?.let {
            QueueAlert("Revisa la cola", it.text, close = { model.dismissQueueNotice(it) })
        }
        state.favoriteError?.let { explanation ->
            AlertDialog(onDismissRequest = repository::dismissFavoriteError, containerColor = SurfaceColor,
                title = { Text("No se confirmó el cambio en Favoritos") },
                text = { Text(explanation) },
                confirmButton = { TextButton(onClick = repository::dismissFavoriteError) { Text("Entendido") } })
        }
        if (logout) AlertDialog(onDismissRequest = { logout = false }, containerColor = SurfaceColor,
            title = { Text("Cerrar acceso online") }, text = { Text("Se pausarán las descargas y se detendrá el audio online de este dispositivo. Los archivos guardados se conservan y tu cola permanece en el servidor.") },
            confirmButton = { TextButton(onClick = { logout = false; repository.logout() }) { Text("Cerrar acceso") } },
            dismissButton = { TextButton(onClick = { logout = false }) { Text("Cancelar") } })
    }
}

@Composable
private fun NavigationStrip(modifier: Modifier, destinations: @Composable () -> Unit) {
    Layout(content = destinations, modifier = modifier) { items, bounds ->
        val desired = items.map { it.maxIntrinsicWidth(Constraints.Infinity) }
        val widths = navigationRows(bounds.maxWidth, desired, 48.dp.roundToPx())
        var index = 0
        val rows = widths.map { row -> row.map { items[index++].measure(Constraints.fixedWidth(it)) } }
        val heights = rows.map { row -> row.maxOfOrNull { it.height } ?: 0 }
        layout(bounds.maxWidth, heights.sum()) {
            var top = 0
            rows.forEachIndexed { i, row ->
                var left = 0
                row.forEach {
                    it.placeRelative(left, top + (heights[i] - it.height) / 2)
                    left += it.width
                }
                top += heights[i]
            }
        }
    }
}

@Composable
private fun NavItem(label: String, icon: ImageVector, active: Boolean, click: () -> Unit) {
    val color = if (active) Amber else Muted
    Column(Modifier.heightIn(min = 54.dp).selectable(active, role = Role.Tab, onClick = click)
        .padding(horizontal = 3.dp, vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(icon, null, Modifier.size(20.dp), tint = color)
        Text(label, color = color, fontSize = 11.sp, letterSpacing = 0.sp, lineHeight = 16.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LibrarySearch(input: TextFieldState, field: FocusRequester, enabled: Boolean,
    playlistQuery: String? = null, submit: (String) -> Unit) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val query = input.text.toString()
    val filtered = !playlistQuery.isNullOrBlank()
    val hint = if (playlistQuery == null) "Artistas, álbumes o canciones" else "Buscar en esta playlist"
    val allowed = enabled && (query.isNotBlank() || filtered)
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
        BasicTextField(state = input, enabled = playlistQuery == null || enabled,
            inputTransformation = InputTransformation.maxLengthReject(200),
            modifier = Modifier.weight(1f).focusRequester(field).semantics { contentDescription = hint },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = { search() }, lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = LocalTextStyle.current.copy(color = TextColor, fontSize = 14.sp),
            cursorBrush = SolidColor(Amber), decorator = { inner ->
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) BoxWithConstraints {
                        val style = LocalTextStyle.current.copy(fontSize = 13.sp)
                        val placeholder = if (playlistQuery == null) hint else "En esta playlist"
                        val compact = if (playlistQuery == null) "Música" else "Playlist"
                        val fullWidth = rememberTextMeasurer().measure(placeholder, style, softWrap = false).size.width
                        Text(if (fullWidth <= constraints.maxWidth) placeholder else compact,
                            color = Muted, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    inner()
                }
            })
        if (query.isNotEmpty() || filtered) IconButton(enabled = !filtered || enabled, onClick = {
            if (filtered) {
                focus.clearFocus(force = true)
                keyboard?.hide()
                submit("")
            } else {
                input.setTextAndPlaceCursorAtEnd("")
                field.requestFocus()
            }
        }) {
            Icon(CloseIcon, if (filtered) "Ver toda la playlist" else "Borrar búsqueda", Modifier.size(18.dp), tint = Muted)
        }
        Text("Buscar", color = if (enabled) Amber else Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clickable(enabled = enabled, role = Role.Button,
                onClickLabel = if (playlistQuery == null) "Buscar en Hirmos" else hint) {
                if (allowed) search() else field.requestFocus()
            }.heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = 12.dp))
    }
}
