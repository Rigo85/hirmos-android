package org.hirmos.android.playback

import org.junit.Assert.*
import org.junit.Test

class EngineVolumeTest {
    @Test fun muteIsReversibleLocalAndScopedToOneProfile() {
        val volume = EngineVolume()
        assertNull(volume.set("first", 0))
        assertEquals(1f, volume.bind("first"))
        assertNull(volume.set("first", -1))
        assertNull(volume.set("first", 101))
        assertEquals(.37f, volume.set("first", 37))
        assertEquals(0f, volume.set("first", volume.level.value.toggle))
        assertEquals(0f, volume.bind("first"))
        assertEquals(0f, volume.set("first", 0))
        assertEquals(.37f, volume.set("first", volume.level.value.toggle))
        volume.set("first", 0)
        assertEquals(1f, volume.bind("second"))
        assertNull(volume.set("first", 80))
        assertEquals(100, volume.level.value.audible)
        assertEquals(1f, volume.bind(null))
    }
}
