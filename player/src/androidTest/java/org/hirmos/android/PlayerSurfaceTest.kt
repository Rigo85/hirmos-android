package org.hirmos.android

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import org.hirmos.android.downloads.*
import org.hirmos.android.network.*
import org.hirmos.android.offline.*
import org.hirmos.android.playback.Level
import org.hirmos.android.ui.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlayerSurfaceTest {
    @org.junit.Before fun isolatedEmulator() {
        org.junit.Assume.assumeTrue(BuildConfig.DEBUG && android.os.Build.MODEL.contains("sdk", ignoreCase = true))
        check(app.online.authenticatedAccess.value == null && app.online.state.value.account == null)
    }
    private val automation get() = DeviceTest.instrumentation.uiAutomation
    private val song = RemoteTrack("first", "Un título largo para revisar en el dispositivo",
        "Αλέξανδρος · ضيف · Invitada", 100_000, album = "Una edición muy larga (Disco uno)",
        albumId = "album", artistId = "artist")
    private val other = song.copy(id = "second", title = "Pista dos", artist = "Otra artista")
    private val toggle = AtomicReference<Boolean?>(null)
    private val navigation = MusicNavigation(true) { _, _ -> }
    private val app get() = DeviceTest.context.applicationContext as HirmosApplication
    private fun actions(current: Boolean = true, links: MusicNavigation = navigation) = CatalogActions(app.online, true,
        CatalogPlayback(song.id, current, true, song, null, true, true),
        CatalogControls({ fail("changed context") }, { _, _ -> fail("changed context") },
            { _, _ -> fail("changed context") }, { fail("changed context") },
            { fail("changed context") }, { fail("changed context") }, { toggle.set(it) }, {}, {}, { fail("changed context") }), links)

    private fun render(block: @Composable () -> Unit, check: () -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    HirmosTheme {
                        CompositionLocalProvider(LocalMusicNavigation provides navigation,
                            LocalPlaylists provides PlaylistTools(app.online.lists, true, null)) {
                            Surface(Modifier.fillMaxSize().safeDrawingPadding()) { block() }
                        }
                    }
                }
            }
            check()
        }
    }

    @Test fun recoveryChecksTheServerAndOpensOnlyTheBrowserPage() {
        val server = mutableStateOf("not a server")
        val connected = mutableStateOf(false)
        val launched = AtomicReference<android.content.Intent?>(null)
        val browser = AtomicInteger()
        render({
            val host = androidx.compose.ui.platform.LocalContext.current
            val delegate = remember(host) { object : android.content.ContextWrapper(host) {
                override fun startActivity(intent: android.content.Intent) {
                    if (browser.get() == 0) throw android.content.ActivityNotFoundException()
                    launched.set(intent)
                }
            } }
            CompositionLocalProvider(androidx.compose.ui.platform.LocalContext provides delegate) {
                Column { RecoveryLink(server.value, connected.value, true) }
            }
        }) {
            val link = "Olvidé mi contraseña"
            tap(link)
            node("Comprueba la dirección del servidor Hirmos.")
            DeviceTest.main { server.value = "https://music.example.test/" }
            DeviceTest.instrumentation.waitForIdleSync()
            tap(link)
            node("Necesitas conexión para recuperar tu contraseña.")
            DeviceTest.main { connected.value = true }
            DeviceTest.instrumentation.waitForIdleSync()
            tap(link)
            node("No se encontró un navegador disponible.")
            assertNull(launched.get())
            browser.incrementAndGet()
            tap(link)
            DeviceTest.await("The browser should handle the link") { launched.get() != null }
            val target = launched.get()
            assertEquals("https://music.example.test/recuperar", target?.dataString)
            assertEquals(android.content.Intent.ACTION_VIEW, target?.action)
            assertNull(target?.extras)
            assertTrue(target?.hasCategory(android.content.Intent.CATEGORY_BROWSABLE) == true)
            node(link)
        }
    }

    private fun nodes(): List<AccessibilityNodeInfo> = buildList {
        fun addTree(node: AccessibilityNodeInfo) {
            add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(::addTree)
        }
        automation.rootInActiveWindow?.let(::addTree)
    }

    private fun node(label: String): AccessibilityNodeInfo {
        var result: AccessibilityNodeInfo? = null
        DeviceTest.await("Missing $label") {
            result = nodes().firstOrNull { it.isVisibleToUser && (label == it.text?.toString()?.substringBefore('\n') ||
                label == it.contentDescription?.toString()) }
            result != null
        }
        return requireNotNull(result)
    }

    // Android exposes a 24 dp icon and a separate clickable ancestor. Measure the touch
    // target, keeping the glyph for non-interactive destinations such as a drop marker.
    private fun rect(label: String, requireAction: Boolean = false): Rect {
        val glyph = node(label)
        val action = generateSequence(glyph) { it.parent }.firstOrNull { it.isClickable }
        if (requireAction) assertNotNull("No touch target for $label", action)
        return Rect().also((action ?: glyph)::getBoundsInScreen)
    }
    private fun touch(down: Long, action: Int, x: Int, y: Int) {
        val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        try { assertTrue(automation.injectInputEvent(e, true)) } finally { e.recycle() }
    }

    private fun tap(label: String) {
        val rect = rect(label)
        val down = SystemClock.uptimeMillis()
        touch(down, MotionEvent.ACTION_DOWN, rect.centerX(), rect.centerY())
        touch(down, MotionEvent.ACTION_UP, rect.centerX(), rect.centerY())
    }

    @Test fun albumHabitsHaveTwoSeparateTargetsEvenWhenTheListeningCountChanges() {
        val visits = java.util.concurrent.ConcurrentLinkedQueue<Pair<MusicEntity, String>>()
        val links = MusicNavigation(true) { type, id -> visits.add(type to id) }
        val album = RemoteAlbum("record", "Una colección", "Músicos", 5, null, artistId = "band")
        val totals = mutableStateOf(ListeningTotals(0, 1, 60_000, 1, false, 0))
        val artistId = mutableStateOf(album.artistId)
        val minimum = (48 * DeviceTest.context.resources.displayMetrics.density).roundToInt()
        render({
            val row = Habit(album.copy(artistId = artistId.value), totals.value)
            val page = Habits(HabitQuery(HabitKind.ALBUMS), null, emptyList(), listOf(row), emptyList(), null)
            val controls = actions(links = links)
            CompositionLocalProvider(LocalMusicNavigation provides links) {
                LazyColumn(Modifier.fillMaxSize()) { habitsPage(Detail.Listening(1, page), controls, 1) }
            }
        }) {
            for (plays in listOf(0, 2)) {
                DeviceTest.main { totals.value = totals.value.copy(plays = plays) }
                val count = if (plays == 0) "1 min" else "1 min · 2 escuchas"
                val parent = rect(count, requireAction = true)
                val artist = rect(album.artist, requireAction = true)
                assertEquals(parent, rect(album.name, requireAction = true))
                assertFalse(Rect.intersects(parent, artist))
                assertTrue(listOf(parent, artist).all { it.width() >= minimum && it.height() >= minimum })
                tap(album.artist)
                tap(album.name)
                DeviceTest.await("Missing navigation") { visits.size >= 2 }
                assertEquals(listOf(MusicEntity.ARTIST to "band", MusicEntity.ALBUM to "record"), visits.toList())
                visits.clear()
            }
            DeviceTest.main { artistId.value = null }
            DeviceTest.await("Unknown artist must not have its own link") {
                rect(album.artist) == rect(album.name, requireAction = true)
            }
        }
    }

    @Test fun savedAlbumCreditHasRoomForSmallNamesAndOpensTheLocalArtist() {
        val opened = AtomicReference<Pair<MusicEntity, String>>()
        val credit = Selection("demo", "album:album", "Colección", "X", albumArtistId = "artist")
        val row = LocalRow("album", credit.title, "", emptyList(), albumCredit = credit)
        val links = MusicNavigation(true) { type, id -> opened.set(type to id) }
        render({
            CompositionLocalProvider(LocalMusicNavigation provides links) {
                Column { SavedCredit(row) }
            }
        }) {
            val box = rect(credit.subtitle, requireAction = true)
            val minimum = (48 * DeviceTest.context.resources.displayMetrics.density).roundToInt()
            assertTrue(box.height() >= minimum && box.width() >= minimum)
            tap(credit.subtitle)
            DeviceTest.await("Expected the saved artist") { opened.get() != null }
            assertEquals(MusicEntity.ARTIST to "artist", opened.get())
        }
    }

    @Test fun largeMatchingNamesExposeDistinctAlbumAndArtistActions() {
        val visits = java.util.concurrent.ConcurrentLinkedQueue<Pair<MusicEntity, String>>()
        val links = MusicNavigation(true) { type, id -> visits.add(type to id) }
        val name = "Un nombre largo en dos líneas"
        val album = RemoteAlbum("record", name, name, 5, null, artistId = "band")
        val row = Habit(album, ListeningTotals(24, 30, 604_000, 5, false, 0))
        val page = Habits(HabitQuery(HabitKind.ALBUMS), null, emptyList(), listOf(row), emptyList(), null)
        render({
            val controls = actions(links = links)
            val large = Density(LocalDensity.current.density, 2f)
            CompositionLocalProvider(LocalMusicNavigation provides links, LocalDensity provides large) {
                LazyColumn(Modifier.widthIn(max = 320.dp), state = rememberLazyListState(initialFirstVisibleItemIndex = 1)) {
                    habitsPage(Detail.Listening(1, page), controls, 1)
                }
            }
        }) {
            fun action(type: MusicEntity): AccessibilityNodeInfo? = nodes().singleOrNull { node ->
                node.isVisibleToUser && node.isClickable && node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_CLICK && it.label?.toString() == type.action
                }
            }
            DeviceTest.await("Album and artist must be distinguishable by action") {
                action(MusicEntity.ALBUM) != null && action(MusicEntity.ARTIST) != null
            }
            val record = requireNotNull(action(MusicEntity.ALBUM))
            val artist = requireNotNull(action(MusicEntity.ARTIST))
            assertFalse(Rect.intersects(Rect().also(record::getBoundsInScreen), Rect().also(artist::getBoundsInScreen)))
            assertTrue(record.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue(artist.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            DeviceTest.await("Missing accessibility action") { visits.size >= 2 }
            assertEquals(listOf(MusicEntity.ALBUM to "record", MusicEntity.ARTIST to "band"), visits.toList())
        }
    }

    @Test fun sameTitleAndCoverToggleOnceWithoutSelectingAContext() {
        val playing = mutableStateOf(true)
        render({
            val controls = actions(playing.value)
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                trackList(listOf(song, other), controls, "results")
            }
        }) {
            val resume = "Reanudar " + song.title
            val pause = "Pausar " + song.title
            val old = rect(pause)
            val menu = rect("Opciones de " + song.title)
            assertFalse(Rect.intersects(menu, old))
            tap(song.title)
            DeviceTest.await("title should pause audio") { toggle.get() == true }
            DeviceTest.main { playing.value = false }
            assertEquals(old, rect(resume))
            assertEquals(menu, rect("Opciones de " + song.title))
            tap(resume)
            DeviceTest.await("cover should resume") { toggle.get() == false }
        }
    }

    @Test fun onlyCompletedHandleDragCanMoveSelectedEntries() {
        val entries = List(5) { position ->
            PlaylistEntry(UUID.randomUUID().toString(), position, song.copy(id = "row$position", title = "Test $position"), Availability.AVAILABLE)
        }
        val summary = PlaylistSummary(UUID.randomUUID().toString(), "List", "", 2, entries.size, 200_000L, emptyList())
        val page = PlaylistPage(summary, entries, null)
        val state = MutableStateFlow(OnlineState(phase = AccessPhase.READY, history = listOf(Detail.Playlist(1, page))))
        val writes = AtomicInteger()
        val lists = PlaylistActions(state, HirmosHttp(true), { true }, { false }, { 1L }) { write, _ ->
            if (write) writes.incrementAndGet()
        }
        val selected = setOf(entries[2].id, entries[0].id)
        render({
            val scroll = rememberLazyListState()
            val drag = remember { PlaylistDrag(page, scroll, selected, lists) }
            drag.ScrollAtEdges()
            LazyColumn(Modifier.fillMaxSize().then(with(drag) { Modifier.dragSurface() }), state = scroll) {
                items(entries, key = { it.id }) { entry ->
                    Row(Modifier.fillMaxWidth().height(64.dp).then(with(drag) { Modifier.dropIndicator(entry.id) }),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(entry.track.title, Modifier.weight(1f))
                        drag.Handle(entry)
                    }
                }
            }
        }) {
            fun move(cancel: Boolean) {
                val start = rect("Mover selección")
                val end = rect("Mover Test 3")
                val x = start.centerX()
                val down = SystemClock.uptimeMillis()
                touch(down, MotionEvent.ACTION_DOWN, x, start.centerY())
                repeat(8) {
                    val y = start.centerY() + (end.centerY() - start.centerY()) * (it + 1) / 8
                    touch(down, MotionEvent.ACTION_MOVE, x, y)
                }
                touch(down, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, x, end.centerY())
                DeviceTest.instrumentation.waitForIdleSync()
            }
            tap("Test 1")
            move(true)
            assertEquals(0, writes.get())
            move(false)
            DeviceTest.await("One drag should commit") { writes.get() == 1 }
            assertEquals(selected, (state.value.playlistDialog!!.editor as PlaylistEditor.Arrange).ids)
        }
    }
    @Test fun queueEditingKeepsTheCurrentTrackAndRetiresStaleDialogs() {
        val files = List(5) {
            Original.from("demo", song.copy(id = "row$it", title = "Tema $it"))
                .copy(state = FileState.READY, bytes = 4096L)
        }
        val initial = LocalView(phase = LocalPhase.LOCAL,
            inventory = Inventory("demo", files.associateBy { it.ref }, emptyList()),
            queue = files.take(4), revision = 24L, executionId = "one")
        val view = mutableStateOf(initial)
        val player = PlaybackUiState(connected = true, loaded = true, index = 1)
        val command = AtomicReference<LocalEdit?>(null)
        render({
            LocalQueuePanel(view.value, player, { fail("Selection changed playback") }, { command.set(it) })
        }) {
            tap("Editar")
            tap("Tema 1")
            tap("Tema 2")
            node("1 seleccionada")
            tap("Tema 3")
            node("2 seleccionadas")
            tap("Tema 3")
            tap("Editar siguientes")
            tap("Quitar de la cola")
            node("¿Quitar de la cola?")
            DeviceTest.main { view.value = initial.copy(revision = 25L, executionId = "two") }
            node("Editar")
            assertNull(command.get())
            tap("Editar")
            tap("Editar siguientes")
            tap("Añadir desde Descargas")
            tap("Tema 4")
            tap("Añadir")
            DeviceTest.await("One new song requested") { command.get() != null }
            assertEquals(LocalEdit(view.value.cursor(1)!!, LocalChange.Add(listOf("row4"))), command.get())
        }
    }

    @Test fun transfersHasRoomAboveTheLibraryPairsAtDoubleFontSize() {
        val selected = mutableStateOf(DownloadView.SAVES)
        render({
            val zoom = Density(LocalDensity.current.density, 2f)
            CompositionLocalProvider(LocalDensity provides zoom) {
                Box(Modifier.fillMaxSize()) {
                    // The 320 dp phone reserves a 16 dp margin on each side.
                    Box(Modifier.width(288.dp)) { DownloadTabs(selected.value) { selected.value = it } }
                }
            }
        }) {
            // An already selected tab has no accessibility click action. Measure its
            // selected parent, then confirm the reverse transition when it is actionable.
            val cells = DownloadView.entries.map { tab ->
                if (tab != DownloadView.SAVES) rect(tab.label, requireAction = true)
                else {
                    val selectedNode = generateSequence(node(tab.label)) { it.parent }.first { it.isSelected }
                    Rect().also(selectedNode::getBoundsInScreen)
                }
            }
            val (first, albums, artists, lists, tracks) = cells
            assertTrue(cells.toString(), first.width() >= albums.width() + artists.width() - 1)
            assertTrue(first.bottom <= albums.top && albums.bottom <= lists.top)
            assertEquals(albums.bottom, artists.bottom)
            assertEquals(lists.bottom, tracks.bottom)
            for (a in cells.indices) for (b in 0 until a) assertFalse(Rect.intersects(cells[a], cells[b]))
            tap("Canciones")
            DeviceTest.await("Download tab not selected") { selected.value == DownloadView.SONGS }
            DeviceTest.await("Transfers should now be actionable") {
                nodes().firstOrNull { it.text?.toString() == "Transferencias" }?.parent?.isClickable == true
            }
            tap("Transferencias")
            DeviceTest.await("Could not return to transfers") { selected.value == DownloadView.SAVES }
        }
    }

    // A new warning can resize the dialog. Accessibility may expose its text one frame
    // before the clickable targets have reached their new positions. Tap exactly once.
    private fun cancelChangedRemoval() {
        val title = "Las descargas cambiaron. Cancela y revisa el nuevo resumen."
        node(title)
        var bounds: Rect? = null
        var frames = 0
        DeviceTest.await("Changed download must disable removal and allow cancel") {
            val visible = nodes().filter { it.isVisibleToUser }
            fun button(label: String) = visible.firstOrNull { it.text?.toString() == label }
                ?.let { generateSequence(it) { parent -> parent.parent }.firstOrNull { v -> v.isClickable || !v.isEnabled } }
            val cancel = button("Cancelar")
            val remove = button("Quitar del dispositivo")
            if (cancel == null || !cancel.isClickable || !cancel.isEnabled || remove == null || remove.isEnabled ||
                visible.none { it.text?.toString() == title }) {
                frames = 0
                return@await false
            }
            val target = Rect().also(cancel::getBoundsInScreen)
            frames = if (target == bounds) frames + 1 else 1
            bounds = target
            !target.isEmpty && frames >= 3
        }
        val target = requireNotNull(bounds)
        val down = SystemClock.uptimeMillis()
        touch(down, MotionEvent.ACTION_DOWN, target.centerX(), target.centerY())
        touch(down, MotionEvent.ACTION_UP, target.centerX(), target.centerY())
        node("Cambió una descarga. Vuelve a seleccionar.")
    }

    @Test fun sharedDownloadsPreviewRechecksSelectionAndAllowsCancellation() {
        val files = listOf(song, other).map { Original.from("demo", it).copy(state = FileState.READY, bytes = 6_000_000L) }
        val album = LocalSelection(Selection("demo", "album:album", "Álbum local", "Grupo", albumArtistId = "artist"), files)
        val playlist = LocalSelection(Selection("demo", "playlist:set", "Lista local", "Lista"), files.take(1))
        val initial = Inventory("demo", files.associateBy { it.ref }, listOf(album, playlist))
        val inventory = mutableStateOf(initial)
        render({
            CompositionLocalProvider(LocalDownloads provides DownloadActions(
                app.downloads, "demo", Downloads("demo", inventory.value), {}, true, false, false,
                { _, _, _, _ -> }, ServerLink(NetworkPath(1L)), {})) {
                DownloadScreen(Modifier.fillMaxSize(), false, {})
            }
        }) {
            tap("Opciones de descargas")
            tap("Ordenar y filtrar")
            tap("Título")
            tap("Completas")
            tap("Aplicar")
            tap("Opciones de descargas")
            tap("Quitar varias descargas")
            tap("Álbum local")
            tap("Revisar (1)")
            node("Se conservará una canción compartida.")
            tap("Cancelar")
            tap("Lista local")
            tap("Revisar (2)")
            node("¿Quitar 2 descargas?")
            DeviceTest.main {
                val replacement = playlist.copy(info = playlist.info.copy(requestId = UUID.randomUUID().toString()))
                inventory.value = initial.copy(selections = listOf(album, replacement))
            }
            cancelChangedRemoval()
            tap("Desmarcar todo")
            // Dismissing the warning also moves Cancel. Wait for the new targets.
            node("Revisar (0)")
            tap("Cancelar")
            node("Opciones de descargas")
            assertEquals(initial.songs, inventory.value.songs)
        }
    }

    private data class Frame(val width: Int, val height: Int, val scale: Float, val page: String) {
        val name get() = "$page-$width-$height-${(scale * 100).roundToInt()}"
    }

    /** Use genuine composables with an isolated profile. Optional snapshots are restricted to
     * a clean emulator and contain only the synthetic surface, excluding the status bar. */
    @Test fun adaptiveControlsAtPhoneWidthsAndLargeFontSizes() {
        val save = InstrumentationRegistry.getArguments().getString("layoutChecks") == "capture"
        if (save) check(BuildConfig.ALLOW_LAB_HTTP && BuildConfig.DEBUG &&
            android.os.Build.MODEL.contains("sdk", ignoreCase = true))
        val root = File(DeviceTest.context.cacheDir, "layout-checks")
        val density = AtomicReference<Float>()
        val box = AtomicReference<Pair<Frame, Rect>>()
        val frame = mutableStateOf<Frame?>(null)
        val host = AtomicReference<android.view.View>()
        val rows = listOf(song, other, other.copy(id = "third", title = "Δεύτερη δοκιμή", artist = "تجربة"))
        val local = rows.map { Original.from("demo", it).copy(state = FileState.READY, bytes = 6_000_000L) }
        val album = LocalSelection(Selection("demo", "album:album", "Edición con varias colaboraciones", "Invitadas"),
            local)
        val inventory = Inventory("demo", local.associateBy { it.ref }, listOf(album))
        val shown = listOf("songs", "home", "files", "level")
        val frames = buildList {
            for (width in listOf(320, 360, 412)) for (landscape in listOf(false, true)) {
                for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
                    for (page in shown) {
                        if (!save && (page != "songs" || scale == 1.3f || width == 412)) continue
                        add(if (landscape) Frame(width * 2, width, scale, page) else Frame(width, width * 2, scale, page))
                    }
                }
            }
        }
        render({
            host.set(androidx.compose.ui.platform.LocalView.current)
            val current = frame.value
            if (current != null) key(current) {
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopStart) {
                    val fit = minOf(constraints.maxWidth.toFloat() / current.width,
                        constraints.maxHeight.toFloat() / current.height)
                    val device = Configuration(LocalConfiguration.current).apply {
                        fontScale = current.scale
                        screenWidthDp = current.width
                        screenHeightDp = current.height
                        densityDpi = (160 * fit).roundToInt()
                        orientation = if (current.width > current.height) Configuration.ORIENTATION_LANDSCAPE
                            else Configuration.ORIENTATION_PORTRAIT
                    }
                    CompositionLocalProvider(LocalConfiguration provides device,
                        LocalDensity provides Density(fit, current.scale)) {
                        Column(Modifier.size(current.width.dp, current.height.dp).onGloballyPositioned {
                            val b = it.boundsInWindow()
                            density.set(fit)
                            box.set(current to Rect(b.left.roundToInt(), b.top.roundToInt(),
                                b.right.roundToInt(), b.bottom.roundToInt()))
                        }) {
                            val buttons = actions()
                            when (current.page) {
                                "songs" -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                                    trackList(rows, buttons, "results")
                                }
                                "home" -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                                    item { NowCard(song, buttons) }
                                }
                                "level" -> Box(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                                    PlayerVolume(Level(30, 30), {}, back = {})
                                }
                                "files" -> CompositionLocalProvider(LocalDownloads provides DownloadActions(
                                    app.downloads, "demo", Downloads("demo", inventory), {}, true, false, false,
                                    { _, _, _, _ -> }, ServerLink(NetworkPath(1L)), {})) {
                                    DownloadScreen(Modifier.fillMaxSize(), false, {})
                                }
                            }
                        }
                    }
                }
            }
        }) {
            if (save) {
                check(app.online.authenticatedAccess.value == null && app.online.state.value.account == null)
                check(root.mkdirs() || root.isDirectory)
            }
            val problems = mutableListOf<String>()
            for (current in frames) {
                DeviceTest.main { frame.value = current }
                DeviceTest.await("Frame ${current.name}") { box.get()?.first == current }
                DeviceTest.instrumentation.waitForIdleSync()
                if (save) {
                    // A layout callback and an idle main thread do not mean SurfaceFlinger has
                    // presented the new screen. Wait for its buffer and a subsequent display tick.
                    val presented = java.util.concurrent.CountDownLatch(1)
                    DeviceTest.main {
                        val view = host.get()
                        if (android.os.Build.VERSION.SDK_INT >= 29 && view.isHardwareAccelerated) {
                            view.viewTreeObserver.registerFrameCommitCallback {
                                view.postOnAnimation { presented.countDown() }
                            }
                        } else view.postOnAnimation { view.postOnAnimation { presented.countDown() } }
                        view.invalidate()
                    }
                    assertTrue(current.name, presented.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    automation.waitForIdle(80, 2000)
                }
                val b = box.get().second
                val unit = density.get()
                assertEquals(current.name, current.width.toFloat(), b.width() / unit, 1.2f)
                assertEquals(current.name, current.height.toFloat(), b.height() / unit, 1.2f)
                if (current.page == "songs") {
                    val icon = rect("Pausar " + song.title, requireAction = true)
                    val menu = rect("Opciones de " + song.title, requireAction = true)
                    if (Rect.intersects(icon, menu) || icon.left < b.left || menu.right > b.right ||
                        minOf(icon.width(), icon.height(), menu.width(), menu.height()) < 48f * unit - 2)
                        problems.add("${current.name} $icon $menu")
                }
                if (save) {
                    check(automation.rootInActiveWindow?.packageName == DeviceTest.context.packageName)
                    val screen = requireNotNull(automation.takeScreenshot())
                    val region = Bitmap.createBitmap(screen, b.left, b.top, b.width(), b.height())
                    File(root, current.name + ".png").outputStream().use {
                        check(region.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    region.recycle()
                    if (region !== screen) screen.recycle()
                }
            }
            assertTrue(problems.joinToString(), problems.isEmpty())
        }
    }

    @Test fun lyricsAndVolumeActionsAreAccessibleAndSeparate() {
        val current = mutableStateOf(0L)
        val volume = mutableStateOf(Level(37, 37))
        val audio = mutableStateOf(false)
        val doc = Lyrics.parse(JSONObject("""{"adjustmentMs":0,"availability":"available","lyrics":[
            {"synced":true,"lines":[{"text":"Prueba A","startMs":1000},{"text":"Prueba B","startMs":3000}]}]}"""))
        render({
            if (audio.value) PlayerVolume(volume.value, { volume.value = volume.value.at(it) }) { audio.value = false }
            else LyricsWithTiming(doc.withAdjustment(current.value), 500, null, "cuenta", null, enabled = true) {
                current.value = if (it == 0L) 0L else current.value + it
            }
        }) {
            tap("Ajustar sincronía")
            tap("Adelantar 0,1 s")
            DeviceTest.await("Advance the lyric") { current.value == 100L }
            tap("Retrasar 0,1 s")
            DeviceTest.await("Return to the saved timing") { current.value == 0L }
            DeviceTest.main { audio.value = true }
            tap("Silenciar")
            tap("Restaurar 37 %")
            DeviceTest.await("Restored level") { volume.value.percent == 37 }
            tap("Volumen de Hirmos en este dispositivo")
            DeviceTest.await("Middle of the slider") { volume.value.percent in 48..52 }
            assertEquals(0L, current.value)
        }
    }
}
