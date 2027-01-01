package dev.wakemesh.runtime.lan

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import dev.wakemesh.runtime.pairing.localAddressOf
import dev.wakemesh.runtime.pairing.mayUseLocalNetwork
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach

/** Wi-Fi or Ethernet, and the service discovery of the system (mDNS). */
internal class AndroidLanSystem(private val context: Context, private val log: (String) -> Unit) : LanSystem {
    // Not needed for the alarms, so a refusal must not stop the start of the process.
    private val connectivity by lazy { checkNotNull(context.getSystemService(ConnectivityManager::class.java)) }
    private val nsd by lazy { checkNotNull(context.getSystemService(NsdManager::class.java)) }

    /** The callbacks only pass the news on. */
    private val direct = Executor(Runnable::run)

    private data class Place(val system: Network, override val address: InetAddress) : LanNetwork {
        override fun bind(socket: Socket) = system.bindSocket(socket)
    }

    /** The system does not tell when the owner allows the local network, so this asks. It does not wake the CPU. */
    private val isAllowed = flow {
        while (true) {
            emit(context.mayUseLocalNetwork)
            delay(PERMISSION_PERIOD_MS)
        }
    }.distinctUntilChanged()

    @Volatile
    private var hasPlace = false

    override val access: LanAccess
        get() = when {
            !context.mayUseLocalNetwork -> LanAccess.DENIED
            hasPlace -> LanAccess.READY
            else -> LanAccess.NO_NETWORK
        }

    override val network: Flow<LanNetwork?> = combine(places().onEach { hasPlace = it != null }, isAllowed) { place, allowed -> place.takeIf { allowed } }

    /** Also without internet. Never the mobile network and never a VPN. Stays in one network as long as it lasts. */
    private fun places(): Flow<Place?> = callbackFlow {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private val known = LinkedHashMap<Network, InetAddress>()

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val addresses = properties.linkAddresses.map { it.address }
                val address = listeningAddress(known[network], addresses)
                if (address == null) known.remove(network) else known[network] = address
                tell()
            }

            override fun onLost(network: Network) {
                known.remove(network)
                tell()
            }

            private fun tell() {
                val _ = trySend(known.entries.firstOrNull()?.let { Place(it.key, it.value) })
            }
        }
        send(null)
        connectivity.registerNetworkCallback(request, callback)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }.conflate()

    override fun announce(network: LanNetwork, name: String, port: Int, onFailed: () -> Unit): Closeable {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SERVICE_TYPE
            setPort(port)
            setNetwork((network as Place).system)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit

            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
                log("Not announced: $error")
                onFailed()
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, direct, listener)
        return Closeable { quietly { nsd.unregisterService(listener) } }
    }

    override fun discover(
        network: LanNetwork,
        names: Set<String>,
        onFound: (name: String, address: InetSocketAddress) -> Unit,
        onFailed: () -> Unit,
    ): Closeable {
        fun failed(what: String, error: Int) {
            log("$what: $error")
            onFailed()
        }
        // After a restart the system may still know the old service and call the new one "name (2)".
        fun plain(info: NsdServiceInfo) = info.serviceName.substringBefore(' ')
        val resolver = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Follower({ info -> addressOf(info.hostAddresses, info.port)?.let { onFound(plain(info), it) } }, { failed("Not resolved", it) })
        } else {
            OneByOne(
                { info ->
                    @Suppress("DEPRECATION")
                    addressOf(listOfNotNull(info.host), info.port)?.let { onFound(plain(info), it) }
                },
                { failed("Not resolved", it) },
            )
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit

            override fun onStartDiscoveryFailed(type: String, error: Int) = failed("No discovery", error)

            override fun onServiceFound(info: NsdServiceInfo) {
                if (plain(info) in names) resolver.add(info)
            }

            override fun onServiceLost(info: NsdServiceInfo) = resolver.remove(info.serviceName)

            override fun onDiscoveryStopped(type: String) = Unit

            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, (network as Place).system, direct, listener)
        return Closeable {
            quietly { nsd.stopServiceDiscovery(listener) }
            resolver.close()
        }
    }

    private fun addressOf(addresses: List<InetAddress>, port: Int): InetSocketAddress? =
        localAddressOf(addresses)?.let { InetSocketAddress(it, port) }

    /** The system refuses to stop what it has not started. */
    private fun quietly(stop: () -> Unit) = try {
        stop()
    } catch (_: IllegalArgumentException) {
        log("Already stopped")
    }

    /** Finds the address and the port of a service. */
    private interface Resolver : Closeable {
        fun add(info: NsdServiceInfo)

        fun remove(name: String)
    }

    /** The system tells every change of the address. */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private inner class Follower(private val onResolved: (NsdServiceInfo) -> Unit, private val onFailed: (Int) -> Unit) : Resolver {
        private val callbacks = HashMap<String, NsdManager.ServiceInfoCallback>()
        private var isClosed = false

        @Synchronized
        override fun add(info: NsdServiceInfo) {
            if (isClosed || info.serviceName in callbacks || callbacks.size >= MAX_SERVICES) return
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(error: Int) = onFailed(error)

                override fun onServiceUpdated(info: NsdServiceInfo) = onResolved(info)

                override fun onServiceLost() = Unit

                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            callbacks[info.serviceName] = callback
            nsd.registerServiceInfoCallback(info, direct, callback)
        }

        @Synchronized
        override fun remove(name: String) {
            callbacks.remove(name)?.let { quietly { nsd.unregisterServiceInfoCallback(it) } }
        }

        @Synchronized
        override fun close() {
            isClosed = true
            callbacks.keys.toList().forEach(::remove)
        }
    }

    /** Before Android 14 the system resolves only one service at a time, and only once. */
    @Suppress("DEPRECATION")
    private inner class OneByOne(private val onResolved: (NsdServiceInfo) -> Unit, private val onFailed: (Int) -> Unit) : Resolver {
        private val waiting = ArrayDeque<NsdServiceInfo>()
        private var isBusy = false
        private var isClosed = false

        @Synchronized
        override fun add(info: NsdServiceInfo) {
            if (isClosed || waiting.size >= MAX_SERVICES) return
            waiting += info
            next()
        }

        @Synchronized
        override fun remove(name: String) {
            waiting.removeAll { it.serviceName == name }
        }

        @Synchronized
        override fun close() {
            isClosed = true
            waiting.clear()
        }

        @Synchronized
        private fun next() {
            if (isBusy) return
            val info = waiting.removeFirstOrNull() ?: return
            isBusy = true
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                    if (!isEnded()) onFailed(error)
                    done()
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    if (!isEnded()) onResolved(info)
                    done()
                }
            }
            nsd.resolveService(info, direct, listener)
        }

        @Synchronized
        private fun isEnded() = isClosed

        @Synchronized
        private fun done() {
            isBusy = false
            next()
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_wakemesh._tcp"
        const val PERMISSION_PERIOD_MS = 30_000L

        /** A stranger may announce the same names again and again. */
        const val MAX_SERVICES = 8
    }
}

/**
 * Where this node listens. The [current] address stays while it is valid, because IPv6 addresses change often. But
 * the peers prefer IPv4, which may come later than IPv6 in a new network.
 */
internal fun listeningAddress(current: InetAddress?, addresses: List<InetAddress>): InetAddress? {
    val best = localAddressOf(addresses)
    return if (current in addresses && (current is Inet4Address || best !is Inet4Address)) current else best
}
