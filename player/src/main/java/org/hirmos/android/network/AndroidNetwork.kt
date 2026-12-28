package org.hirmos.android.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

private fun Network?.path(capabilities: NetworkCapabilities? = null, blocked: Boolean = false): NetworkPath {
    fun has(transport: Int) = capabilities?.hasTransport(transport) == true
    val transports = listOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR,
        NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_BLUETOOTH)
        .filter(::has).fold(0) { mask, transport -> mask or (1 shl transport) }
    return NetworkPath(this?.networkHandle, has(NetworkCapabilities.TRANSPORT_VPN),
        capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true, transports, blocked)
}

// An unavailable system API is inconclusive. Do not exclude LAN servers or Wi-Fi in airplane mode.
internal fun ConnectivityManager?.currentPath(): NetworkPath = try {
    if (this == null) NetworkPath(-1L) else activeNetwork.let { it.path(it?.let(::getNetworkCapabilities)) }
} catch (_: SecurityException) { NetworkPath(-1L) }

internal fun ConnectivityManager?.paths(): Flow<NetworkPath> = callbackFlow {
    val observer = object : ConnectivityManager.NetworkCallback() {
        private var current = NetworkPath(null)
        private var received = false

        @Synchronized fun seed(path: NetworkPath) { if (!received) sendPath(path) }

        private fun sendPath(path: NetworkPath) {
            current = path
            received = true
            trySend(path)
        }

        @Synchronized override fun onAvailable(network: Network) {
            if (current.handle != network.networkHandle) sendPath(network.path())
        }
        @Synchronized override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (current.handle == network.networkHandle) sendPath(network.path(caps, current.blocked))
        }
        @Synchronized override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (current.handle == network.networkHandle) sendPath(current.copy(blocked = blocked))
        }
        @Synchronized override fun onLost(network: Network) {
            if (!received || current.handle == network.networkHandle) sendPath(NetworkPath(null))
        }
    }
    val manager = try {
        this@paths?.also { it.registerDefaultNetworkCallback(observer) }
    } catch (_: SecurityException) { null }
    observer.seed(this@paths.currentPath())
    awaitClose { manager?.unregisterNetworkCallback(observer) }
}

/** Process-lifetime receiver, on the app context. The broadcast is only a reason to check, never a verdict. */
internal fun Context.observeRadios(changed: () -> Unit) {
    ContextCompat.registerReceiver(this, object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_AIRPLANE_MODE_CHANGED) changed()
        }
    }, IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
}
