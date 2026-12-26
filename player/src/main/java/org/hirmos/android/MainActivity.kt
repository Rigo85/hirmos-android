package org.hirmos.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.util.UnstableApi
import org.hirmos.android.ui.HirmosLab
import org.hirmos.android.ui.HirmosTheme
import org.hirmos.android.ui.PlaybackViewModel
import org.hirmos.android.ui.OnlineScreen
import org.hirmos.android.ui.OfflineScreen
import org.hirmos.android.ui.LocalLoading
import org.hirmos.android.offline.LocalPhase
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@UnstableApi
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        val model = ViewModelProvider(this)[PlaybackViewModel::class.java]
        setContent {
            var online by rememberSaveable { mutableStateOf(false) }
            val playback by model.online.collectAsStateWithLifecycle()
            val app = application as HirmosApplication
            val local by model.offline.state.collectAsStateWithLifecycle()
            // Resolve persisted mode before restoring a saved online Activity or running any network effect.
            when (local.phase) {
                LocalPhase.LOCAL -> HirmosTheme { OfflineScreen(app, local, model) }
                LocalPhase.RETURNING -> OnlineScreen(app.online, model, back = model::leaveLogin,
                    samples = {}, returning = true)
                LocalPhase.STANDARD -> if (online || playback.active) OnlineScreen(app.online, model,
                    back = { if (playback.active) finish() else online = false },
                    samples = { online = false; model.localSamples() })
                else HirmosLab(model, closeView = { finish() }, connectOnline = { online = true })
                else -> LocalLoading(local, model)
            }
        }
    }
}
