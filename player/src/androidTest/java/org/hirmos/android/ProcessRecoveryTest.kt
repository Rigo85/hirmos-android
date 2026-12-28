package org.hirmos.android

import android.content.Intent
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hirmos.android.playback.PlaybackService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.runBlocking

/** Run seed and restore in separate instrumentation processes, with force-stop between them. */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class ProcessRecoveryTest {
    private val selection get() = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        .getString("selection") == "single"

    @Test fun seed() {
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("recoveryPhase") == "seed")
        if (selection) {
            // UI run starts from Last song with fourteen saved items and a single-item queue.
            TestAlbum.seed(single = true)
            return
        }
        TestAlbum.seed()
        ActivityScenario.launch(MainActivity::class.java).use {
            val player = DeviceTest.connect()
            DeviceTest.start(player, index = 1, position = 7000)
            DeviceTest.main { player.pause(); player.repeatMode = Player.REPEAT_MODE_ONE; player.seekTo(7000) }
            DeviceTest.await("Checkpoint was not committed") {
                val value = runBlocking { TestAlbum.checkpoint() }
                value?.current == "signal-b" && value.positionMs == 7000L && value.repeatMode == Player.REPEAT_MODE_ONE
            }
            DeviceTest.main { player.release() }
        }
        DeviceTest.context.stopService(Intent(DeviceTest.context, PlaybackService::class.java))
    }
    @Test fun restore() {
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("recoveryPhase") == "restore")
        if (selection) {
            try {
                val saved = runBlocking { TestAlbum.saved() }
                val point = checkNotNull(saved.current)
                assertEquals("signal-b", point.current)
                assertTrue(point.positionMs in 7001L..17999L)
                assertEquals(Player.REPEAT_MODE_ONE, point.repeatMode)
                assertFalse(saved.order.shuffled)
                val ids = ('a'..'n').map { "signal-$it" }
                assertEquals(ids, saved.order.base)
                assertEquals(listOf("signal-b") + (ids - "signal-b"), saved.order.ids)
            } finally { TestAlbum.finish() }
            return
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            val player = DeviceTest.connect()
            assertEquals("signal-b", DeviceTest.main { player.currentMediaItem?.mediaId })
            assertEquals(7000L, DeviceTest.main { player.currentPosition })
            assertEquals(Player.REPEAT_MODE_ONE, DeviceTest.main { player.repeatMode })
            assertFalse(DeviceTest.main { player.playWhenReady || player.isPlaying })
            Thread.sleep(400)
            assertEquals(7000L, DeviceTest.main { player.currentPosition })
            DeviceTest.main { player.release() }
        }
        TestAlbum.finish()
    }
}
