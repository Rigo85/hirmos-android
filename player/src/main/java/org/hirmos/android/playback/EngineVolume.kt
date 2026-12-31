package org.hirmos.android.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class Level(val percent: Int = 100, val audible: Int = 100) {
    fun at(value: Int): Level {
        require(value in 0..100)
        return Level(value, value.takeIf { it > 0 } ?: audible)
    }
    val toggle get() = if (percent == 0) audible else 0
}

internal class EngineVolume {
    private var owner: String? = null
    private val current = MutableStateFlow(Level())
    val level = current.asStateFlow()
    fun bind(profile: String?): Float {
        if (profile == null || owner != profile) current.value = Level()
        owner = profile
        return current.value.percent / 100f
    }
    fun set(profile: String, percent: Int): Float? {
        if (profile != owner || percent !in 0..100) return null
        current.value = current.value.at(percent)
        return percent / 100f
    }
}
