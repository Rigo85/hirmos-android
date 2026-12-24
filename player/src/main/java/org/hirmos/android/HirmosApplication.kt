package org.hirmos.android

import android.app.Application
import org.hirmos.android.data.CheckpointRepository
import org.hirmos.android.data.KeystoreAccessStore
import org.hirmos.android.downloads.DownloadController
import org.hirmos.android.downloads.AssetReader
import org.hirmos.android.offline.*
import org.hirmos.android.network.HirmosHttp
import org.hirmos.android.network.OnlineRepository
import kotlinx.coroutines.*

class HirmosApplication : Application() {
    val onlinePlayback = org.hirmos.android.online.OnlinePlaybackProjection()
    val checkpoints by lazy { CheckpointRepository(this) }
    private val onlineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val http by lazy { HirmosHttp(BuildConfig.ALLOW_LAB_HTTP) }
    val online by lazy { OnlineRepository(http,
        KeystoreAccessStore(this), onlineScope, BuildConfig.ALLOW_LAB_HTTP) }
    internal val downloads by lazy { DownloadController(this, online.authenticatedAccess, onlineScope,
        assets = AssetReader(http::downloadAsset)) }
    internal val ledger by lazy { ListeningStore(OfflineLedger.open(this)) }
    internal val offline = OfflineSession()
    private val delivery by lazy { ListenDelivery(ledger, http::offline) }
    private var sending: Job? = null
    internal fun reportOnline() {
        val access = online.authenticatedAccess.value ?: return
        val previous = sending
        sending = onlineScope.launch {
            previous?.cancelAndJoin()
            delivery.deliver(access) {
                offline.state.value.phase == LocalPhase.STANDARD && online.authenticatedAccess.value === access
            }
        }
    }
    internal fun stopReports() { sending?.cancel() }
}
