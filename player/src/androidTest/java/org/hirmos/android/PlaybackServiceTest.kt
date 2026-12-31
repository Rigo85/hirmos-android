package org.hirmos.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hirmos.android.playback.PlaybackService
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@UnstableApi
internal object DeviceTest {
    val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val context: Context get() = instrumentation.targetContext
    fun <T> main(action: () -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync { result.set(action()) }
        return result.get()
    }
    fun await(message: String, timeout: Long = 15_000, condition: () -> Boolean) {
        val until = android.os.SystemClock.elapsedRealtime() + timeout
        while (android.os.SystemClock.elapsedRealtime() < until) {
            if (condition()) return
            Thread.sleep(80)
        }
        fail(message)
    }
    fun connect(): MediaController {
        val future = main { MediaController.Builder(context,
            SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        return future.get(20, TimeUnit.SECONDS).also { player ->
            await("Catalog did not restore") { main { player.mediaItemCount == 2 } }
        }
    }
    fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
        android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }
    fun start(player: MediaController, index: Int = 0, position: Long = 0) {
        main {
            player.pause()
            player.repeatMode = Player.REPEAT_MODE_OFF
            player.seekTo(index, position)
            player.prepare()
            player.play()
        }
        await("Audio did not start") { main { player.isPlaying } }
    }
}

@RunWith(AndroidJUnit4::class)
@UnstableApi
class PlaybackServiceTest {
    private var screen: ActivityScenario<MainActivity>? = null
    private var controller: MediaController? = null

    @Before fun open() {
        DeviceTest.shell("input keyevent 224")
        DeviceTest.shell("wm dismiss-keyguard")
        TestAlbum.seed()
        screen = ActivityScenario.launch(MainActivity::class.java)
        controller = DeviceTest.connect()
    }
    @After fun close() {
        controller?.let { player -> DeviceTest.main { player.pause(); player.release() } }
        screen?.close()
        TestAlbum.finish()
        DeviceTest.shell("input keyevent 224")
        DeviceTest.shell("wm dismiss-keyguard")
    }

    @Test fun naturalNextSurvivesDestroyedActivityNoControllersAndScreenOff() {
        val player = controller!!
        DeviceTest.start(player, position = 15_000)
        DeviceTest.await("Service did not become foreground") {
            DeviceTest.shell("dumpsys activity services ${DeviceTest.context.packageName}").contains("isForeground=true")
        }
        screen!!.close(); screen = null
        DeviceTest.main { player.release() }; controller = null
        DeviceTest.shell("input keyevent 223")
        Thread.sleep(5_000)
        val restored = DeviceTest.connect().also { controller = it }
        DeviceTest.await("Natural next stopped without an Activity") {
            DeviceTest.main { restored.currentMediaItem?.mediaId == "signal-b" && restored.isPlaying && restored.currentPosition > 500 }
        }
        val position = DeviceTest.main { restored.currentPosition }
        Thread.sleep(500)
        assertTrue(DeviceTest.main { restored.currentPosition > position + 200 })
    }

    @Test fun recreationDoesNotCreateAnotherPlayerOrResetPosition() {
        val player = controller!!
        DeviceTest.start(player, position = 5000)
        val before = DeviceTest.main { player.currentPosition }
        screen!!.recreate()
        assertTrue(DeviceTest.main { player.isPlaying && player.currentPosition >= before })
        assertEquals(2, DeviceTest.main { player.mediaItemCount })
    }

    private fun notificationOpener(player: MediaController): () -> Unit {
        val open = DeviceTest.main { requireNotNull(player.sessionActivity) }
        val received = AtomicReference<Intent>()
        screen!!.onActivity { current ->
            current.addOnNewIntentListener { received.set(it) }
        }
        return {
            received.set(null)
            open.send()
            DeviceTest.await("The original activity did not receive the session intent") { received.get() != null }
            val intent = requireNotNull(received.get())
            assertEquals(Intent.ACTION_MAIN, intent.action)
            assertTrue(intent.hasCategory(Intent.CATEGORY_LAUNCHER))
            assertEquals(MainActivity::class.java.name, intent.component?.className)
        }
    }

    @Test fun sessionNotificationReturnsToTheExistingLauncherWithoutStartingPlayback() {
        val player = controller!!
        val open = notificationOpener(player)
        val before = DeviceTest.main { player.currentMediaItem?.mediaId to player.currentPosition }
        repeat(2) {
            open()
            assertEquals(before, DeviceTest.main { player.currentMediaItem?.mediaId to player.currentPosition })
            assertFalse(DeviceTest.main { player.playWhenReady })
        }
    }

    @Test fun sessionNotificationKeepsThePlayingDownloadAndItsPosition() {
        val player = controller!!
        val open = notificationOpener(player)
        DeviceTest.start(player, index = 1, position = 4000)
        val before = DeviceTest.main { player.currentPosition }
        open()
        assertTrue(DeviceTest.main { player.isPlaying && player.currentPosition >= before })
        assertEquals("signal-b", DeviceTest.main { player.currentMediaItem?.mediaId })
        assertEquals(2, DeviceTest.main { player.mediaItemCount })
    }

    @Test fun restoredPausedTrackCanSeekWithoutStartingAudio() {
        val player = controller!!
        DeviceTest.await("Restored local source never became seekable") {
            DeviceTest.main { player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) }
        }
        assertFalse(DeviceTest.main { player.playWhenReady || player.isPlaying })
        DeviceTest.main { player.seekTo(4000) }
        DeviceTest.await("Seek on restored paused source was ignored") { DeviceTest.main { player.currentPosition == 4000L } }
        assertFalse(DeviceTest.main { player.playWhenReady || player.isPlaying })
    }

    @Test fun repeatOneRepeatsNaturallyButManualNextChangesTrack() {
        val player = controller!!
        DeviceTest.start(player)
        DeviceTest.main { player.repeatMode = Player.REPEAT_MODE_ONE; player.seekToNextMediaItem() }
        DeviceTest.await("Manual next ignored while repeat-one enabled") {
            DeviceTest.main { player.currentMediaItem?.mediaId == "signal-b" && player.isPlaying }
        }
        DeviceTest.main { player.seekTo(16_500) }
        Thread.sleep(2500)
        assertEquals("signal-b", DeviceTest.main { player.currentMediaItem?.mediaId })
        assertTrue(DeviceTest.main { player.isPlaying && player.currentPosition < 5000 })
    }

    @Test fun queueEndsWithoutRepeatAndRepeatAllWraps() {
        val player = controller!!
        DeviceTest.start(player, index = 1, position = 16_500)
        DeviceTest.await("Queue did not stop at its end") { DeviceTest.main { player.playbackState == Player.STATE_ENDED } }
        assertFalse(DeviceTest.main { player.isPlaying })
        DeviceTest.main { player.repeatMode = Player.REPEAT_MODE_ALL; player.seekTo(1, 16_500); player.play() }
        DeviceTest.await("Repeat all failed to wrap") {
            DeviceTest.main { player.currentMediaItem?.mediaId == "signal-a" && player.isPlaying }
        }
    }

    @Test fun transientFocusLossPausesAndUserPausePreventsLateResume() {
        val player = controller!!
        DeviceTest.start(player)
        val audio = DeviceTest.context.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { }.build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, DeviceTest.main { audio.requestAudioFocus(focus) })
            DeviceTest.await("Audio focus loss did not suppress playback") { DeviceTest.main { !player.isPlaying } }
            DeviceTest.main { player.pause(); audio.abandonAudioFocusRequest(focus) }
            Thread.sleep(700)
            assertFalse(DeviceTest.main { player.playWhenReady || player.isPlaying })
        } finally { DeviceTest.main { audio.abandonAudioFocusRequest(focus) } }
    }

    @Test fun simulatedNoisyOutputPausesAndControllersCannotReplaceCatalog() {
        val player = controller!!
        DeviceTest.start(player)
        assertFalse(DeviceTest.main { player.isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM) })
        assertFalse(DeviceTest.main { player.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS) })
        // Protected system event: shell UID cannot send it on current Android.
        // This test requires a dedicated root-capable AVD, not a rooted user's phone.
        val result = DeviceTest.shell("su 0 am broadcast -a android.media.AUDIO_BECOMING_NOISY -p ${DeviceTest.context.packageName} 2>&1")
        assertTrue("The emulator could not deliver the protected audio event: $result",
            result.contains("Broadcast completed") && !result.contains("Exception"))
        DeviceTest.await("Headphone disconnect did not pause") { DeviceTest.main { !player.playWhenReady } }
        assertEquals(2, DeviceTest.main { player.mediaItemCount })
    }

    @Test fun androidMediaButtonsCanAdvanceAndPause() {
        val player = controller!!
        DeviceTest.start(player)
        DeviceTest.shell("cmd media_session dispatch next")
        DeviceTest.await("Android media Next was not delivered") {
            DeviceTest.main { player.currentMediaItem?.mediaId == "signal-b" && player.isPlaying }
        }
        DeviceTest.shell("cmd media_session dispatch pause")
        DeviceTest.await("Android media Pause was not delivered") { DeviceTest.main { !player.playWhenReady } }
    }
}
