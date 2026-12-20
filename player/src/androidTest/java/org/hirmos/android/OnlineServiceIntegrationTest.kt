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
import org.hirmos.android.network.*
import org.hirmos.android.online.*
import org.hirmos.android.playback.PlaybackService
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
            if (app.online.state.value.phase != AccessPhase.READY) onMain {
                app.online.login(origin!!, email, requireNotNull(args.getString("hirmosTestPassword")))
            }
            await("Login completed") { !app.online.state.value.busy }
            assertEquals(app.online.state.value.message, AccessPhase.READY, app.online.state.value.phase)
            val access = requireNotNull(app.online.authenticatedAccess.value)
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
            if (!app.onlinePlayback.state.value.ownsAudio) command(controller, PlaybackService.ONLINE_CLAIM)
            await("Native audio playing") { app.onlinePlayback.state.value.playing }

            val otherId = UUID.randomUUID().toString()
            val reduced = SnapshotReducer()
            val remoteClock = LeaseClock()
            remote = onMain { PlaybackSocket(access, otherId, true, remoteClock, scope,
                { reduced.accept(it) }, { error("Remote socket failed: $it") }) }
            await("Second device ready") { remote.status.value == SocketStatus.CONNECTED && reduced.value != null }
            val oldSnapshot = requireNotNull(onMain { reduced.value })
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
            command(controller, PlaybackService.SELECT_ALBUM, Bundle().apply { putString("albumId", album.id); putInt("index", 1) })
            await("Remote selection") { app.onlinePlayback.state.value.snapshot?.track == album.tracks[1].id && !app.onlinePlayback.state.value.busy }
            assertEquals(otherId, app.onlinePlayback.state.value.snapshot!!.owner)
            assertFalse(app.onlinePlayback.state.value.playing)
            command(controller, PlaybackService.ONLINE_CLAIM)
            await("Explicit return to Android") { app.onlinePlayback.state.value.ownsAudio && app.onlinePlayback.state.value.playing && !app.onlinePlayback.state.value.busy }
            command(controller, PlaybackService.SELECT_ALBUM, Bundle().apply { putString("albumId", album.id) })
            await("First track restarted") { app.onlinePlayback.state.value.snapshot?.track == album.tracks[0].id && app.onlinePlayback.state.value.playing && !app.onlinePlayback.state.value.busy }
            command(controller, PlaybackService.ONLINE_CONTROL, Bundle().apply { putString("action", "seek"); putLong("position", 178_000) })
            await("Seek close to natural end") { app.onlinePlayback.state.value.positionMs >= 177_000 && !app.onlinePlayback.state.value.busy }
            screen.close(); screen = null
            onMain { controller!!.release() }; controller = null
            DeviceTest.shell("input keyevent 223")
            await("Natural next with screen off and no UI/controller", 18_000) {
                app.onlinePlayback.state.value.snapshot?.track == album.tracks[1].id && app.onlinePlayback.state.value.playing && app.onlinePlayback.state.value.positionMs > 500
            }
            assertTrue(DeviceTest.shell("dumpsys activity services ${DeviceTest.context.packageName}").contains("isForeground=true"))
            controller = connect()
            command(controller, PlaybackService.ONLINE_REPEAT, Bundle().apply { putString("mode", "one") })
            await("Repeat one applied") { app.onlinePlayback.state.value.snapshot?.repeat == "one" && !app.onlinePlayback.state.value.busy }
            command(controller, PlaybackService.ONLINE_CONTROL, Bundle().apply { putString("action", "seek"); putLong("position", 178_000) })
            await("Second near end") { app.onlinePlayback.state.value.positionMs >= 177_000 && !app.onlinePlayback.state.value.busy }
            val execution = app.onlinePlayback.state.value.snapshot!!.anchor.instance
            await("Repeat one goes through server and restarts same track", 18_000) {
                val state = app.onlinePlayback.state.value
                state.snapshot?.anchor?.instance != execution && state.snapshot?.track == album.tracks[1].id && state.playing
            }
            command(controller, PlaybackService.ONLINE_CONTROL, Bundle().apply { putString("action", "next") })
            await("Manual next advances while repeat one remains") {
                app.onlinePlayback.state.value.snapshot?.track == album.tracks[2].id && app.onlinePlayback.state.value.playing && !app.onlinePlayback.state.value.busy
            }
            assertEquals("one", app.onlinePlayback.state.value.snapshot!!.repeat)
            command(controller, PlaybackService.ONLINE_CONTROL, Bundle().apply { putString("action", "pause") })
            await("Paused") { app.onlinePlayback.state.value.snapshot?.status == "paused" && !app.onlinePlayback.state.value.busy }
        } finally {
            onMain { remote?.close() }; scope.cancel()
            controller?.let { player ->
                command(player, PlaybackService.LOCAL_SAMPLES)
                onMain { player.release() }
            }
            screen?.close()
            DeviceTest.shell("input keyevent 224"); DeviceTest.shell("wm dismiss-keyguard")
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
