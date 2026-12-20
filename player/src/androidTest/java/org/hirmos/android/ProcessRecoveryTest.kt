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
import java.util.concurrent.TimeUnit

/** Run seed and restore in separate instrumentation processes, with force-stop between them. */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class ProcessRecoveryTest {
    @Test fun seed() {
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("recoveryPhase") == "seed")
        ActivityScenario.launch(MainActivity::class.java).use {
            val player = DeviceTest.connect()
            DeviceTest.start(player, index = 1, position = 7000)
            DeviceTest.main { player.pause(); player.repeatMode = Player.REPEAT_MODE_ONE; player.seekTo(7000) }
            val store = (DeviceTest.context.applicationContext as HirmosApplication).checkpoints
            DeviceTest.await("Checkpoint was not committed") {
                val value = store.load().get(5, TimeUnit.SECONDS)
                value.mediaId == "signal-b" && value.positionMs == 7000L && value.repeatMode == Player.REPEAT_MODE_ONE
            }
            DeviceTest.main { player.release() }
        }
        DeviceTest.context.stopService(Intent(DeviceTest.context, PlaybackService::class.java))
    }
    @Test fun restore() {
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("recoveryPhase") == "restore")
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
        DeviceTest.context.stopService(Intent(DeviceTest.context, PlaybackService::class.java))
    }
}
