package org.hirmos.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.hirmos.android.network.Lyrics
import org.hirmos.android.HirmosApplication
import org.hirmos.android.downloads.Original
import org.hirmos.android.offline.LocalPhase
import org.hirmos.android.offline.LocalView

@UnstableApi
@Composable
internal fun LocalLoading(view: LocalView, model: PlaybackViewModel) {
    val player by model.state.collectAsStateWithLifecycle()
    HirmosTheme {
        Surface(Modifier.fillMaxSize(), color = Background) {
            Column(Modifier.safeDrawingPadding().padding(28.dp), verticalArrangement = Arrangement.Center) {
                Eyebrow("HIRMOS")
                Spacer(Modifier.height(12.dp))
                when {
                    !player.connected && !player.binding -> TextButton(onClick = model::connect) { Text("Recuperar reproductor") }
                    view.phase == LocalPhase.UNAVAILABLE -> {
                        Text(view.message.orEmpty())
                        TextButton(onClick = model::resetMode) { Text("Volver al acceso online") }
                    }
                    else -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (view.phase == LocalPhase.ENTERING)
                            Text("Abriendo descargas…", modifier = Modifier.padding(top = 14.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReportNote(owner: String, offline: Boolean = false) {
    val app = LocalContext.current.applicationContext as HirmosApplication
    val report by app.ledger.status.collectAsStateWithLifecycle()
    val info = report?.takeIf { it.owner == owner } ?: return
    val description = when {
        info.warning != null -> info.warning
        info.held > 0 -> "Hay registros de escucha que el servidor no confirmó. Pendientes ${info.pending} · En revisión ${info.held}"
        info.pending > 0 && offline -> "Las escuchas se enviarán al volver a online."
        info.pending > 0 -> "Tramos de escucha pendientes de confirmación · ${info.pending}"
        else -> return
    }
    Text(description, color = if (info.warning != null || info.held > 0) Amber else Muted,
        fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(vertical = 6.dp))
}

@UnstableApi
@Composable
internal fun OfflineScreen(app: HirmosApplication, view: LocalView, model: PlaybackViewModel) {
    val inventory = view.inventory ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player by model.state.collectAsStateWithLifecycle()
    val rejected by model.commandMessage.collectAsStateWithLifecycle()
    val current = if (player.loaded) view.queue.getOrNull(player.index) else null
    var panel by rememberSaveable { mutableStateOf<ListeningPanel?>(null) }
    var tab by rememberSaveable(inventory.owner) {
        mutableStateOf(when {
            view.entry?.single == true -> DownloadView.SONGS
            view.entry?.selectionRequest != null -> DownloadView.PLAYLISTS
            view.entry?.isAlbum == false -> DownloadView.ARTISTS
            else -> DownloadView.ALBUMS
        })
    }
    var query by rememberSaveable(inventory.owner) { mutableStateOf("") }
    var group by rememberSaveable(inventory.owner) { mutableStateOf(view.entry?.takeUnless { it.single }?.id) }
    var linked by rememberSaveable(inventory.owner) { mutableStateOf<Pair<MusicEntity, String>?>(null) }
    val focus = LocalFocusManager.current
    val library = remember(inventory) { DeviceLibrary(inventory) }
    val navigation = remember(library, focus) {
        MusicNavigation(true, canResolve = { kind, id -> library.link(kind, id) != null }) { kind, id ->
            focus.clearFocus()
            panel = null
            linked = kind to id
        }
    }
    val list = rememberLazyListState()
    var order by rememberSaveable(tab, inventory.owner) { mutableStateOf(tab.orders().first()) }
    var stage by rememberSaveable(tab, inventory.owner) { mutableStateOf(DeviceFilter.ALL) }
    val entries = remember(library, tab, query, order, stage) { library.rows(tab, query).arrange(tab, order, stage) }
    // Links open the whole local group without discarding the previous search or queue.
    val target = remember(library, linked) { linked?.let { (kind, id) -> library.link(kind, id) } }
    val detail = target ?: group?.let { id ->
        val kind = if (tab == DownloadView.ALBUMS) MusicEntity.ALBUM else MusicEntity.ARTIST
        if (tab == DownloadView.PLAYLISTS) entries.firstOrNull { it.id == id }
        else library.link(kind, id) ?: entries.firstOrNull { it.id == id }
    }
    val playlist = target == null && tab == DownloadView.PLAYLISTS
    val tracks = remember(detail, entries, tab) {
        detail?.tracks ?: if (tab == DownloadView.SONGS) entries.flatMap { it.tracks } else emptyList()
    }
    val queueIndex = remember(view.queue, view.baseOrder, view.entry) {
        LocalQueueIndex(view.queue, view.baseOrder, allowSingleShortcut = view.entry?.single == true)
    }
    val activeList = current != null && remember(queueIndex, tracks, playlist) { queueIndex.controls(tracks, playlist) }
    // Browsing another selection may arm its initial order, but must not interrupt existing audio.
    var pendingShuffle by remember(inventory.owner, tracks, view.revision) { mutableStateOf(false) }
    val shuffled = if (activeList) view.shuffled else pendingShuffle
    LaunchedEffect(tab, query, group, order, stage) { list.scrollToItem(0) }
    LaunchedEffect(lifecycle, model) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            model.connect()
            while (true) {
                model.refresh()
                delay(if (model.state.value.playing) 450 else 1300)
            }
        }
    }
    val goBack = { if (target != null) linked = null else group = null }
    BackHandler(enabled = detail != null && panel == null, onBack = goBack)
    CompositionLocalProvider(LocalMusicNavigation provides navigation) {
        Scaffold(containerColor = Background, topBar = {
            Column(Modifier.statusBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                    if (detail != null) TextButton(onClick = goBack) { Text("Volver") }
                    else Column(Modifier.padding(end = 8.dp)) {
                        Eyebrow("SIN CONEXIÓN")
                        Text("Descargas", fontWeight = FontWeight.Bold, fontSize = 21.sp)
                    }
                    if (!player.connected) TextButton(onClick = model::connect) { Text("Recuperar reproductor") }
                    else TextButton(onClick = model::requestOnline) { Text("Volver a online") }
                }
                HorizontalDivider(color = Line)
            }
        }, bottomBar = {
            if (current != null) LocalPlayerBar(current, player, model, view, panel) { panel = it }
        }) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                contentAlignment = Alignment.TopCenter) {
                val visibleList = if (target == null) list else key(linked) { rememberLazyListState() }
                LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize(), state = visibleList,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 30.dp)) {
                    val warning = view.message ?: rejected
                    if (warning != null) item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(warning, color = Amber, modifier = Modifier.weight(1f), fontSize = 14.sp)
                            IconButton(onClick = { app.offline.message(null); model.dismissError() }) {
                                Icon(CloseIcon, "Cerrar aviso", Modifier.size(18.dp))
                            }
                        }
                    }
                    if (detail == null) item {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(songCount(inventory.ready) + " · " + shortSize(inventory.bytes),
                                modifier = Modifier.weight(1f), color = Muted, fontSize = 14.sp)
                            DeviceTools(tab, order, stage) { key, phase -> order = key; stage = phase }
                        }
                        ReportNote(inventory.owner, offline = true)
                        DownloadTabs(tab, offline = true) { tab = it }
                        OutlinedTextField(query, onValueChange = { query = it.take(180) }, singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 8.dp), shape = MaterialTheme.shapes.medium,
                            colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = SurfaceColor,
                                focusedContainerColor = SurfaceColor, unfocusedBorderColor = Line),
                            leadingIcon = { Icon(Search, null, Modifier.size(18.dp), tint = Muted) },
                            placeholder = { Text("Buscar en descargas", fontSize = 14.sp, color = Muted) },
                            trailingIcon = if (query.isEmpty()) null else ({
                                IconButton(onClick = { query = "" }) { Icon(CloseIcon, "Borrar filtro") }
                            }))
                    } else item {
                        Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            detail.image?.let { OfflineCover(it, Modifier.size(84.dp)) }
                            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                                val album = if (target != null) linked?.first == MusicEntity.ALBUM else tab == DownloadView.ALBUMS
                                Eyebrow(when {
                                    target == null && tab == DownloadView.PLAYLISTS -> "PLAYLIST GUARDADA"
                                    album -> "ÁLBUM"
                                    else -> "ARTISTA"
                                })
                                Text(detail.title, fontWeight = FontWeight.Bold, fontSize = 23.sp, lineHeight = 28.sp)
                                SavedCredit(detail)
                                Text(detail.subtitle, color = Muted)
                            }
                        }
                    }
                    when {
                        inventory.ready == 0 -> item {
                            SectionTitle("Sin canciones guardadas")
                            Text("Vuelve a online para descargar música. Aquí aparecerán las pistas completas.", color = Muted)
                        }
                        detail == null && entries.isEmpty() -> item { Text("Sin resultados.", color = Muted) }
                        detail == null && tab != DownloadView.SONGS -> items(entries, key = { it.id }) { row ->
                            val active = current != null && !player.ended && queueIndex.controls(row.tracks, playlist)
                            StoredRow(row, { group = row.id }, play = if (player.connected && row.tracks.isNotEmpty())
                                ({ if (active) model.toggle() else model.playLocal(row.tracks) }) else null,
                                playing = active && player.wantsPlayback)
                        }
                        else -> {
                            if (detail != null) creditedAlbums(detail)
                            if (tracks.isNotEmpty()) item {
                                LocalPlaybackControls(
                                    enabled = player.connected, canShuffle = tracks.size in 2..5000,
                                    current = activeList && !player.ended, playing = player.wantsPlayback,
                                    shuffled = shuffled,
                                    play = {
                                        when {
                                            activeList && !player.ended -> model.toggle()
                                            activeList && view.queue.size == tracks.size -> model.select(0)
                                            else -> model.playLocal(tracks, shuffled = shuffled)
                                        }
                                    },
                                    shuffle = {
                                        if (activeList) model.shuffleLocal(tracks, !shuffled)
                                        else pendingShuffle = !pendingShuffle
                                    })
                            }
                            itemsIndexed(tracks, key = { _, track -> track.ref }) { index, track ->
                                val selected = current?.ref == track.ref
                                LocalSong(track, selected, player.wantsPlayback) {
                                    val position = queueIndex.position(track)
                                    when {
                                        selected -> model.toggle()
                                        activeList && position != null -> model.select(position)
                                        else -> model.playLocal(tracks, index, shuffled)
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
internal fun LocalSong(track: Original, selected: Boolean, playing: Boolean,
    action: String = "Ir a", choose: () -> Unit) {
    // The credit and title are sibling targets. A play action on the whole row would
    // have its centre inside the album link, including for accessibility actions.
    val select = Modifier.clickable(onClickLabel = "$action " + track.title, onClick = choose)
    SongRow(track.title, time(track.durationMs), selected, titleAction = select, leadingAction = select,
        leading = {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                OfflineCover(track, Modifier.size(40.dp))
                Icon(if (selected && playing) PauseIcon else PlayIcon, "$action " + track.title,
                    modifier = Modifier.background(Color.Black.copy(alpha = .66f), RoundedCornerShape(50)),
                    tint = if (selected) Amber else Color.White)
            }
        },
        credits = { TrackLinks(track) })
    HorizontalDivider(color = Line)
}

@Composable
internal fun OfflineCover(track: Original, modifier: Modifier, size: Int = 128) {
    val assets = (LocalContext.current.applicationContext as HirmosApplication).downloads.shelf.assets
    key(track.owner, track.fileId, size) {
        val art by produceState<android.graphics.Bitmap?>(null) {
            value = try { assets.cover(track, size) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
        }
        val bitmap = art
        if (bitmap == null) AlbumArtwork(modifier)
        else Image(bitmap.asImageBitmap(), "Portada de " + track.album,
            modifier.clip(MaterialTheme.shapes.small), contentScale = ContentScale.Crop)
    }
}

@Composable
internal fun SavedLyricsPanel(track: Original, positionMs: Long, seek: ((Long) -> Unit)?) {
    val assets = (LocalContext.current.applicationContext as HirmosApplication).downloads.shelf.assets
    key(track.owner, track.fileId) {
        var doc by remember { mutableStateOf<Lyrics?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var saving by remember { mutableStateOf(false) }
        var attempt by remember { mutableIntStateOf(0) }
        var ready by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(attempt) {
            ready = false
            error = null
            try { doc = assets.lyrics(track) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "No pudimos leer la letra guardada." }
            ready = true
        }
        val current = doc
        when {
            !ready -> PanelNotice("Cargando letra…")
            current == null && error != null -> PanelNotice(error.orEmpty()) { attempt++ }
            current == null -> PanelNotice("No hay una letra guardada para esta canción.")
            else -> LyricsWithTiming(current, positionMs, seek, "Este dispositivo", error, enabled = !saving, offline = true) { delta ->
                if (!saving) {
                    saving = true
                    val offset = if (delta == 0L) 0L else (current.adjustmentMs + delta).coerceIn(-30_000L, 30_000L)
                    scope.launch {
                        try { doc = assets.adjust(track, offset); error = null }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = "No pudimos guardar el ajuste en el dispositivo." }
                        finally { saving = false }
                    }
                }
            }
        }
    }
}

@UnstableApi
@Composable
private fun LocalPlayerBar(track: Original, player: PlaybackUiState, model: PlaybackViewModel,
    view: LocalView, panel: ListeningPanel?, show: (ListeningPanel?) -> Unit) {
    val queue = view.queue
    val level by model.level.collectAsStateWithLifecycle()
    val muted = level.percent == 0 && player.error == null
    val changeShuffle = { model.shuffleLocal(queue, !view.shuffled) }
    Surface(color = SurfaceColor) {
        Column(Modifier.navigationBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            HorizontalDivider(color = Line)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                val expand = Modifier.clickable(onClickLabel = "Abrir reproductor") { show(ListeningPanel.PLAYER) }
                Row(Modifier.weight(1f).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    OfflineCover(track, Modifier.size(48.dp).then(expand).miniCoverLabel(track.title))
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        MiniSongTitle(track.title, expand, if (muted) "Silenciado" else null)
                        TrackLinks(track, CreditLayout.BAR)
                    }
                }
                IconButton(onClick = { show(ListeningPanel.QUEUE) }) { Icon(QueueIcon, "Abrir cola local") }
                IconButton(onClick = { show(ListeningPanel.PLAYER) }) { Icon(ExpandIcon, "Abrir reproducción local") }
                PlayButton(player, model::toggle, Modifier.size(48.dp))
            }
        }
    }
    var volume by remember(panel, track.owner) { mutableStateOf(false) }
    if (panel != null) ExpandedPlayer(panel, { volume = false; show(it) },
        backToPlayer = if (volume) ({ volume = false }) else null) { largeType ->
        if (volume) {
            key(track.owner, view.revision) {
                PlayerVolume(level, { model.setVolume(track.owner, it, localRevision = view.revision) }) { volume = false }
            }
            return@ExpandedPlayer
        }
        if (panel != ListeningPanel.PLAYER && !compactHeight()) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                OfflineCover(track, Modifier.size(40.dp))
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text(track.title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TrackLinks(track, CreditLayout.BAR)
                }
                if (panel == ListeningPanel.QUEUE)
                    LocalShuffleIcon(view.shuffled, player.connected && queue.size > 1, changeShuffle)
                PlayButton(player, model::toggle, Modifier.size(48.dp))
            }
            HorizontalDivider(color = Line)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            when (panel) {
                ListeningPanel.QUEUE -> LocalQueuePanel(view, player, model::select, model::editLocal)
                ListeningPanel.LYRICS -> SavedLyricsPanel(track, player.positionMs, model::seek)
                ListeningPanel.PLAYER -> {
                    val side = minOf(328.dp, maxWidth * .8f,
                        (maxHeight * if (largeType) .25f else .43f).coerceAtLeast(112.dp))
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        OfflineCover(track, Modifier.size(side), 640)
                        Column(Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (muted) "Sin conexión · Silenciado" else "Sin conexión · " + player.status,
                                    color = Amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f))
                                PlayerOptions(null) { close ->
                                    VolumeOption { close(); volume = true }
                                }
                            }
                            Text(track.title, fontSize = 23.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(vertical = 4.dp))
                            TrackLinks(track, CreditLayout.PLAYER)
                        }
                        key(track.ref) { SeekControl(player, model::seek) }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = model::previous) { Icon(PreviousIcon, "Anterior", Modifier.size(30.dp)) }
                            PlayButton(player, model::toggle, Modifier.size(64.dp))
                            IconButton(onClick = model::next, enabled = player.canNext) {
                                Icon(NextIcon, "Siguiente", Modifier.size(30.dp))
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            LocalShuffleIcon(view.shuffled, player.connected && queue.size > 1, changeShuffle)
                            TextButton(onClick = model::cycleRepeat) {
                                Icon(RepeatIcon, null)
                                Spacer(Modifier.width(8.dp))
                                Text(when (player.repeatMode) {
                                    Player.REPEAT_MODE_ONE -> "Repetir pista · 1"
                                    Player.REPEAT_MODE_ALL -> "Repetir cola"
                                    else -> "Repetición desactivada"
                                })
                            }
                        }
                        Text("${player.index + 1} de ${queue.size} canciones", color = Muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
