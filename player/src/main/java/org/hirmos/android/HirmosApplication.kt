package org.hirmos.android

import android.app.Application
import org.hirmos.android.data.CheckpointRepository
import org.hirmos.android.data.KeystoreAccessStore
import org.hirmos.android.downloads.DownloadController
import org.hirmos.android.network.HirmosHttp
import org.hirmos.android.network.OnlineRepository
import kotlinx.coroutines.*

class HirmosApplication : Application() {
    val onlinePlayback = org.hirmos.android.online.OnlinePlaybackProjection()
    val checkpoints by lazy { CheckpointRepository(this) }
    private val onlineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val online by lazy { OnlineRepository(HirmosHttp(BuildConfig.ALLOW_LAB_HTTP),
        KeystoreAccessStore(this), onlineScope, BuildConfig.ALLOW_LAB_HTTP) }
    internal val downloads by lazy { DownloadController(this, online.authenticatedAccess, onlineScope) }
}
