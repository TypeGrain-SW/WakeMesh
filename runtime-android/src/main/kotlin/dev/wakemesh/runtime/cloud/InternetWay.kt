package dev.wakemesh.runtime.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

/** The network that the system uses for new connections, also the mobile one or a VPN. Null without one. */
internal fun Context.internetWay(): Flow<Network?> = callbackFlow {
    val connectivity = checkNotNull(getSystemService(ConnectivityManager::class.java))
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val _ = trySend(network)
        }

        override fun onLost(network: Network) {
            val _ = trySend(null)
        }
    }
    send(null)
    connectivity.registerDefaultNetworkCallback(callback)
    awaitClose { connectivity.unregisterNetworkCallback(callback) }
}.conflate()
