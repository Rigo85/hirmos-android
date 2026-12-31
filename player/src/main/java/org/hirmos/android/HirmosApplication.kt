package org.hirmos.android

import android.app.Application
import android.net.ConnectivityManager
import android.util.Log
import org.hirmos.android.data.KeystoreAccessStore
import org.hirmos.android.downloads.DownloadController
import org.hirmos.android.downloads.AssetReader
import org.hirmos.android.offline.*
import org.hirmos.android.network.*
import kotlinx.coroutines.*

class HirmosApplication : Application() {
    val onlinePlayback = org.hirmos.android.online.OnlinePlaybackProjection()
    private val onlineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    internal val reachability: ServerReachability by lazy {
        val probe = ServerProbe(BuildConfig.ALLOW_LAB_HTTP)
        val monitor = ServerReachability(onlineScope, connectivity.currentPath(), probe::check,
            observe = { health, ms -> Log.i("HirmosHttp", "provider=hirmos operation=live outcome=$health elapsedMs=$ms") })
        onlineScope.launch { connectivity.paths().collect(monitor::change) }
        onlineScope.launch { online.authenticatedAccess.collect(monitor::bind) }
        observeRadios(monitor::radiosChanged)
        monitor
    }

    internal fun hasNetwork() = reachability.state.value.route != null
    internal val http by lazy {
        HirmosHttp(BuildConfig.ALLOW_LAB_HTTP, ::hasNetwork, failedRead = { source ->
            onlineScope.launch { reachability.suspect(source) }
        })
    }
    val online by lazy { OnlineRepository(http,
        KeystoreAccessStore(this), onlineScope, BuildConfig.ALLOW_LAB_HTTP) }
    internal val downloads by lazy { DownloadController(this, online.authenticatedAccess, onlineScope,
        assets = AssetReader(http::downloadAsset), albumReader = http::album, selectionReader = http,
        canRemove = { offline.state.value.phase == org.hirmos.android.offline.LocalPhase.STANDARD }) }
    internal val ledger by lazy { ListeningStore(OfflineLedger.open(this)) }
    internal val offline = OfflineSession()
    internal val volume = org.hirmos.android.playback.EngineVolume()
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
