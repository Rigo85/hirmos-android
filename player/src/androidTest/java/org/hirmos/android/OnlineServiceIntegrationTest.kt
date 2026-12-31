package org.hirmos.android

import android.content.ComponentName
import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.hirmos.android.downloads.ownerKey
import org.hirmos.android.offline.LocalPhase
import org.hirmos.android.network.*
import org.hirmos.android.online.*
import org.hirmos.android.playback.PlaybackService
import org.hirmos.android.playback.toBundle
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Existing real API + synthetic source; opt-in only, never production. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class OnlineServiceIntegrationTest {
    @Test fun actualProtocolTransferIdempotencyAndScreenOffNext() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val origin = args.getString("hirmosTestServer")
        assumeTrue("Requires explicit isolated backend", origin != null)
        require(BuildConfig.ALLOW_LAB_HTTP && ServerAddress.parse(origin!!, true).url.host == "127.0.0.1")
        val email = requireNotNull(args.getString("hirmosTestEmail")); require(email.endsWith("@example.test"))
        val app = DeviceTest.context.applicationContext as HirmosApplication
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var screen: ActivityScenario<MainActivity>? = null
        var controller: MediaController? = null
        var remote: PlaybackSocket? = null
        try {
            DeviceTest.shell("input keyevent 224"); DeviceTest.shell("wm dismiss-keyguard")
            onMain { app.online.initialize() }
            await("Account initialization") { !app.online.state.value.busy }
            // A recreated disposable database assigns a new UUID to the fixture user.
            // Retain real profiles. Only a revoked login of this exact loopback test account may be cleared.
            val initial = app.online.state.value
            if (initial.phase == AccessPhase.LOGIN && initial.account != null) {
                require(initial.server == origin && initial.account.email == email)
                onMain { app.online.logout(forgetAccount = true) }
                await("Forgot old fixture ID") { !app.online.state.value.busy && app.online.state.value.account == null }
            }
            if (app.online.state.value.phase != AccessPhase.READY) onMain {
                app.online.login(origin, email, requireNotNull(args.getString("hirmosTestPassword")))
            }
            await("Login completed") { !app.online.state.value.busy }
            assertEquals(app.online.state.value.message, AccessPhase.READY, app.online.state.value.phase)
            val access = requireNotNull(app.online.authenticatedAccess.value)
            fun tapped(action: String? = null, position: Long? = null): Bundle =
                requireNotNull(app.onlinePlayback.state.value.tap(access.ownerKey())).toBundle().apply {
                    action?.let { putString("action", it) }
                    position?.let { putLong("position", it) }
                }
            assertEquals(email, access.session.account.email)
            assertEquals(origin, access.server)
            val http = HirmosHttp(true)
            val album = http.album(access, http.albums(access, null).albums.first().id)
            assertEquals(4, album.tracks.size)
            screen = ActivityScenario.launch(MainActivity::class.java)
            controller = connect()
            command(controller, PlaybackService.CONNECT_ONLINE)
            await("Real Socket.IO connection with numeric protocol 6") { app.onlinePlayback.state.value.connected && app.onlinePlayback.state.value.snapshot != null }
            command(controller, PlaybackService.SELECT_ALBUM, Bundle().apply { putString("albumId", album.id) })
            await("Album selection") { app.onlinePlayback.state.value.snapshot?.track == album.tracks[0].id && !app.onlinePlayback.state.value.busy }
            if (!app.onlinePlayback.state.value.ownsAudio) command(controller, PlaybackService.ONLINE_CLAIM, tapped())
            await("Native audio playing") { app.onlinePlayback.state.value.playing }
            val phone = controller
            checkMediaCard(phone, album.tracks[0])

            fun engineVolume(value: Int) = Bundle().apply {
                putString("profile", access.ownerKey())
                putInt("percent", value)
                putBundle("output", requireNotNull(app.onlinePlayback.state.value.tap(access.ownerKey())).target.toBundle())
            }
            val delayedVolume = engineVolume(66)
            for (percent in listOf(36, 0, 36)) {
                command(phone, PlaybackService.SET_VOLUME, engineVolume(percent))
                await("Volume applied to local engine only") {
                    app.volume.level.value.percent == percent && kotlin.math.abs(phone.volume - percent / 100f) < .005f
                }
            }
            val initialQueue = requireNotNull(app.onlinePlayback.state.value.snapshot)
            val choice = QueueChoice(initialQueue, initialQueue.queue[2].id)
            command(controller, PlaybackService.SELECT_QUEUE_ITEM, choice.toBundle())
            await("Chose the third occurrence without replacing the queue") {
                val live = app.onlinePlayback.state.value
                live.snapshot?.anchor?.item == choice.item && live.snapshot.queue == initialQueue.queue &&
                    live.playing && !live.busy
            }
            val otherId = UUID.randomUUID().toString()
            val reduced = SnapshotReducer()
            val remoteClock = LeaseClock()
            val route = MutableStateFlow<Long?>(null)
            remote = onMain { PlaybackSocket(access, otherId, true, remoteClock, scope,
                { reduced.accept(it) }, { error("Remote socket failed: $it") }, route = route) }
            await("Second device is offline") { remote.status.value == SocketStatus.DISCONNECTED }
            val beforeConnection = requireNotNull(app.onlinePlayback.state.value.snapshot)
            // A command issued without a route must not wait for the next connection.
            val tap = async(start = CoroutineStart.UNDISPATCHED) {
                remote.deliver(PlaybackCommand.create("claim", beforeConnection))
            }
            assertNull(withTimeout(1500) { tap.await() })
            assertEquals(0L, remote.connectionId)
            route.value = 1L
            await("Second device ready") { remote.status.value == SocketStatus.CONNECTED && reduced.value != null }
            onMain { remote.queueAccepted(remote.connectionId) }
            assertEquals(beforeConnection.owner, onMain { reduced.value?.owner })
            assertTrue(app.onlinePlayback.state.value.ownsAudio)
            // A real progress report can race the second device's initial snapshot.
            // Force that interleaving instead of relying on the timing of a raw socket.
            val beforeReport = requireNotNull(onMain { reduced.value })
            assertEquals(choice.item, beforeReport.anchor.item)
            await("Progress after queue selection") {
                val live = app.onlinePlayback.state.value
                live.playing && !live.busy && (live.snapshot?.revision ?: -1L) > beforeReport.revision
            }
            val raced = requireNotNull(remote.deliver(PlaybackCommand.create("claim", beforeReport)))
            assertEquals("conflict", raced.getString("status"))
            val oldSnapshot = requireNotNull(onMain { reduced.accept(raced.getJSONObject("snapshot")) })
            assertTrue(oldSnapshot.revision > beforeReport.revision)
            assertEquals(beforeReport.session, oldSnapshot.session)
            assertEquals(beforeReport.anchor, oldSnapshot.anchor)
            assertEquals(beforeReport.queueRevision, oldSnapshot.queueRevision)
            assertEquals(beforeReport.owner, oldSnapshot.owner)
            val claim = PlaybackCommand.create("claim", oldSnapshot)
            val accepted = requireNotNull(remote.deliver(claim))
            assertEquals("accepted", accepted.getString("status"))
            val duplicate = requireNotNull(remote.deliver(claim))
            assertEquals("duplicate", duplicate.getString("status"))
            assertEquals(accepted.getJSONObject("snapshot").getLong("leaseEpoch"), duplicate.getJSONObject("snapshot").getLong("leaseEpoch"))
            // The real server also emits playback:error PLAYBACK_CONFLICT after
            // this ACK. It must not tear down a valid connection or cancel recovery.
            val stale = requireNotNull(remote.deliver(PlaybackCommand.create("claim", oldSnapshot)))
            assertEquals("conflict", stale.getString("status"))
            await("Conflict snapshot received") { reduced.value?.revision == stale.getJSONObject("snapshot").getLong("revision") }
            delay(250)
            assertEquals(SocketStatus.CONNECTED, remote.status.value)
            val refreshed = requireNotNull(remote.deliver(PlaybackCommand.create("claim", requireNotNull(onMain { reduced.value }))))
            assertEquals("accepted", refreshed.getString("status"))
            await("Transfer stopped Android audio") { !app.onlinePlayback.state.value.ownsAudio && !app.onlinePlayback.state.value.playing }
            val lateVolume = onMain { phone.sendCustomCommand(
                SessionCommand(PlaybackService.SET_VOLUME, Bundle.EMPTY), delayedVolume) }
            assertTrue(lateVolume.get(10, TimeUnit.SECONDS).resultCode < 0)
            assertEquals(36, app.volume.level.value.percent)
            await("Remote owner cleared the local media card") {
                phone.currentMediaItem == null && phone.mediaMetadata.artworkData == null && phone.mediaMetadata.title == null
            }
            command(controller, PlaybackService.SELECT_ALBUM, Bundle().apply { putString("albumId", album.id); putInt("index", 1) })
            await("Remote selection") { app.onlinePlayback.state.value.snapshot?.track == album.tracks[1].id && !app.onlinePlayback.state.value.busy }
            assertEquals(otherId, app.onlinePlayback.state.value.snapshot!!.owner)
            assertFalse(app.onlinePlayback.state.value.playing)
            val renderer = requireNotNull(app.onlinePlayback.state.value.snapshot)
            val remoteController = requireNotNull(controller)
            suspend fun controlRenderer(action: String, index: Int, status: String, seek: Long? = null) {
                val state = app.onlinePlayback.state.value
                assertNotNull(state.remote)
                assertTrue(state.canControl)
                command(remoteController, PlaybackService.ONLINE_CONTROL, tapped(action, seek))
                await("Both devices saw remote $action on the same renderer") {
                    val live = app.onlinePlayback.state.value
                    val result = live.snapshot ?: return@await false
                    !live.busy && !live.ownsAudio && !live.playing && result.revision > state.snapshot!!.revision &&
                        result.owner == otherId && result.anchor.epoch == renderer.anchor.epoch &&
                        result.status == status && result.track == album.tracks[index].id &&
                        result.queue == renderer.queue && result.queueRevision == renderer.queueRevision &&
                        (seek == null || result.position == seek) && reduced.value == result
                }
            }
            controlRenderer("pause", 1, "paused")
            controlRenderer("seek", 1, "paused", 20_000L)
            controlRenderer("play", 1, "playing")
            controlRenderer("next", 2, "playing")
            controlRenderer("previous", 1, "playing")
            // Structural edits go through MediaSession and the real server, without moving audio here.
            suspend fun edit(base: PlaybackSnapshot, operation: QueueOperation) {
                val ticket = onMain { requireNotNull(app.onlinePlayback.edits.offer(
                    access.ownerKey(), QueueEdit(base.queueBasis, operation))) }
                command(remoteController, PlaybackService.EDIT_QUEUE, Bundle().apply { putString("ticket", ticket) })
            }
            val original = requireNotNull(app.onlinePlayback.state.value.snapshot)
            val last = original.queue.last()
            fun onRemote(queue: List<QueueEntry>): Boolean {
                val live = app.onlinePlayback.state.value
                val result = live.snapshot ?: return false
                return !live.busy && !live.ownsAudio && !live.playing && result == reduced.value &&
                    result.owner == otherId && result.anchor == original.anchor && result.position == original.position &&
                    result.status == original.status && result.queue == queue && phone.currentMediaItem == null
            }
            edit(original, QueueOperation.Remove(listOf(last.id)))
            await("Both devices remove only the last occurrence and keep the renderer") {
                onRemote(original.queue.dropLast(1)) && reduced.value?.undo != null
            }
            val pruned = requireNotNull(app.onlinePlayback.state.value.snapshot)
            edit(pruned, QueueOperation.Undo(requireNotNull(pruned.undo).id))
            await("Both devices restore the original queue and keep playing remotely") {
                onRemote(original.queue) && reduced.value?.undo == null &&
                    reduced.value?.manuallyEdited == original.manuallyEdited
            }
            val restored = requireNotNull(app.onlinePlayback.state.value.snapshot)
            assertTrue(restored.queueRevision > pruned.queueRevision && pruned.queueRevision > original.queueRevision)
            val originalProfile = Bundle().apply { putString("owner", access.ownerKey()) }
            command(controller, PlaybackService.OPEN_DOWNLOADS, originalProfile)
            await("Offline selection leaves a distant renderer in charge") {
                app.offline.state.value.phase == LocalPhase.LOCAL && app.online.authenticatedAccess.value == null &&
                    reduced.value?.owner == otherId && reduced.value?.status == "playing" && !phone.isPlaying
            }
            val staleClaim = onMain { remoteController.sendCustomCommand(
                SessionCommand(PlaybackService.ONLINE_CLAIM, Bundle.EMPTY), Bundle.EMPTY) }
            assertTrue(staleClaim.get(10, TimeUnit.SECONDS).resultCode < 0)
            command(controller, PlaybackService.REQUEST_ONLINE)
            await("Revalidation follows, rather than replaces, the active renderer") {
                val live = app.onlinePlayback.state.value
                app.offline.state.value.phase == LocalPhase.STANDARD && live.connected && !live.ownsAudio &&
                    !live.playing && !live.busy && live.snapshot?.owner == otherId &&
                    live.snapshot.queueRevision == restored.queueRevision && live.snapshot.anchor.epoch == renderer.anchor.epoch
            }
            command(controller, PlaybackService.ONLINE_CLAIM, tapped())
            await("Explicit return to Android") { app.onlinePlayback.state.value.ownsAudio && app.onlinePlayback.state.value.playing && !app.onlinePlayback.state.value.busy }
            command(controller, PlaybackService.SELECT_ALBUM, Bundle().apply { putString("albumId", album.id) })
            await("First track restarted") { app.onlinePlayback.state.value.snapshot?.track == album.tracks[0].id && app.onlinePlayback.state.value.playing && !app.onlinePlayback.state.value.busy }
            command(controller, PlaybackService.ONLINE_CONTROL, tapped("seek", 178_000))
            await("Seek close to natural end") { app.onlinePlayback.state.value.positionMs >= 177_000 && !app.onlinePlayback.state.value.busy }
            screen.close(); screen = null
            onMain { controller!!.release() }; controller = null
            DeviceTest.shell("input keyevent 223")
            await("Natural next with screen off and no UI/controller", 18_000) {
                app.onlinePlayback.state.value.snapshot?.track == album.tracks[1].id && app.onlinePlayback.state.value.playing && app.onlinePlayback.state.value.positionMs > 500
            }
            assertTrue(DeviceTest.shell("dumpsys activity services ${DeviceTest.context.packageName}").contains("isForeground=true"))
            controller = connect()
            checkMediaCard(controller, album.tracks[1])
            command(controller, PlaybackService.ONLINE_REPEAT, Bundle().apply { putString("mode", "one") })
            await("Repeat one applied") { app.onlinePlayback.state.value.snapshot?.repeat == "one" && !app.onlinePlayback.state.value.busy }
            command(controller, PlaybackService.ONLINE_CONTROL, tapped("seek", 178_000))
            await("Second near end") { app.onlinePlayback.state.value.positionMs >= 177_000 && !app.onlinePlayback.state.value.busy }
            val execution = app.onlinePlayback.state.value.snapshot!!.anchor.instance
            await("Repeat one goes through server and restarts same track", 18_000) {
                val state = app.onlinePlayback.state.value
                state.snapshot?.anchor?.instance != execution && state.snapshot?.track == album.tracks[1].id && state.playing
            }
            command(controller, PlaybackService.ONLINE_CONTROL, tapped("next"))
            await("Manual next advances while repeat one remains") {
                app.onlinePlayback.state.value.snapshot?.track == album.tracks[2].id && app.onlinePlayback.state.value.playing && !app.onlinePlayback.state.value.busy
            }
            assertEquals("one", app.onlinePlayback.state.value.snapshot!!.repeat)
            command(controller, PlaybackService.ONLINE_CONTROL, tapped("pause"))
            await("Paused") { app.onlinePlayback.state.value.snapshot?.status == "paused" && !app.onlinePlayback.state.value.busy }
            checkMediaCard(controller, album.tracks[2])
            val pausedController = controller
            val start = onMain { pausedController.currentPosition }
            onMain { pausedController.seekForward() }
            await("System forward seeks ten seconds without resuming") {
                val state = app.onlinePlayback.state.value
                !state.busy && !state.playing && state.positionMs in (start + 9500)..(start + 10500)
            }
            onMain { pausedController.seekBack() }
            await("System backward returns to the paused position") {
                val state = app.onlinePlayback.state.value
                !state.busy && !state.playing && state.positionMs in (start - 500)..(start + 500)
            }
            val held = requireNotNull(app.onlinePlayback.state.value.snapshot)
            command(controller, PlaybackService.OPEN_DOWNLOADS, originalProfile)
            await("The device gives up only its own lease and preserves the paused queue") {
                val now = reduced.value
                app.offline.state.value.phase == LocalPhase.LOCAL && now != null && now.owner == null &&
                    now.status == "paused" && now.queue == held.queue && now.repeat == held.repeat
            }
            // No Activity remains to finish the transition on our behalf.
            command(controller, PlaybackService.REQUEST_ONLINE)
            await("Validated retained credentials") { app.online.authenticatedAccess.value != null }
            command(controller, PlaybackService.FINISH_RETURN)
            await("No implicit claim or playback on reconnect") {
                val live = app.onlinePlayback.state.value
                live.connected && live.snapshot?.queue == held.queue && live.snapshot.owner == null &&
                    !live.ownsAudio && !live.playing && !pausedController.isPlaying
            }
            val free = requireNotNull(app.onlinePlayback.state.value.snapshot)
            assertTrue(app.onlinePlayback.state.value.canResumeHere)
            command(controller, PlaybackService.ONLINE_CONTROL, tapped("play"))
            await("One Play resumes the confirmed occurrence on Android") {
                val live = app.onlinePlayback.state.value
                val resumed = live.snapshot ?: return@await false
                live.ownsAudio && live.playing && !live.busy && resumed.session == free.session &&
                    resumed.anchor == free.anchor.copy(epoch = free.anchor.epoch + 1) &&
                    resumed.queue == free.queue && resumed.position == free.position
            }
            command(controller, PlaybackService.ONLINE_CONTROL, tapped("pause"))
            await("Pause the test player") { !app.onlinePlayback.state.value.playing && !app.onlinePlayback.state.value.busy }
        } finally {
            onMain { remote?.close() }; scope.cancel()
            controller?.let { player -> onMain { player.release() } }
            screen?.close()
            app.stopService(android.content.Intent(app, PlaybackService::class.java))
            DeviceTest.shell("input keyevent 224"); DeviceTest.shell("wm dismiss-keyguard")
        }
    }
    private suspend fun checkMediaCard(player: MediaController, track: RemoteTrack) {
        await("Session publishes the current cover and track") {
            player.currentMediaItem?.mediaId == track.id && player.mediaMetadata.title?.toString() == track.title &&
                player.mediaMetadata.artworkData != null
        }
        onMain {
            val metadata = player.mediaMetadata
            assertEquals(track.artist, metadata.artist?.toString())
            assertEquals(track.album, metadata.albumTitle?.toString())
            assertNull(metadata.artworkUri)
            assertEquals(10_000L, player.seekBackIncrement)
            assertEquals(10_000L, player.seekForwardIncrement)
            val bytes = requireNotNull(metadata.artworkData)
            assertNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            assertArrayEquals(bytes, player.currentMediaItem!!.mediaMetadata.artworkData)
        }
    }
    private fun connect(): MediaController = DeviceTest.main { MediaController.Builder(DeviceTest.context,
        SessionToken(DeviceTest.context, ComponentName(DeviceTest.context, PlaybackService::class.java))).buildAsync() }.get(20, TimeUnit.SECONDS)
    private fun command(player: MediaController, name: String, args: Bundle = Bundle.EMPTY) {
        val future = DeviceTest.main { player.sendCustomCommand(SessionCommand(name, Bundle.EMPTY), args) }
        assertEquals(0, future.get(20, TimeUnit.SECONDS).resultCode)
    }
    private suspend fun await(message: String, timeout: Long = 15_000, condition: () -> Boolean) {
        try { withTimeout(timeout) { while (!onMain(condition)) delay(40) } }
        catch (e: TimeoutCancellationException) { throw AssertionError(message, e) }
    }
    private suspend fun <T> onMain(action: () -> T): T = withContext(Dispatchers.Main) { action() }
}
