package dev.wakemesh.runtime.pairing

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.lan.PeerAddresses
import dev.wakemesh.runtime.lan.lanName
import dev.wakemesh.runtime.security.NodeKeyStore
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.security.NodeKeysState
import dev.wakemesh.runtime.storage.StorageException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** Known networks are reported at once, so this is only for a slow system. */
private const val NETWORK_WAIT_MS = 2_000L

/** @param openKeys called at the first use, because the key store is slow and may be locked before */
internal class AndroidPairingHost(
    private val context: Context,
    private val readGroup: suspend () -> NodeGroup,
    private val writeGroup: suspend (VerifiedMembership, MembershipTrust) -> Unit,
    private val addresses: PeerAddresses,
    openKeys: () -> NodeKeyStore = { NodeKeyStore(context) },
) : PairingHost {
    private val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val store by lazy(openKeys)

    override val model: String get() = Build.MODEL

    override val mayUseNetwork: Boolean get() = context.mayUseLocalNetwork

    override suspend fun nodeGroup() = readGroup()

    override suspend fun changeGroup(membership: VerifiedMembership, trust: MembershipTrust) =
        writeGroup(membership, trust)

    override fun rememberAddress(groupId: String, deviceId: String, address: InetAddress) =
        addresses.save(lanName(groupId, deviceId), address)

    override fun keys(mayReplace: Boolean): NodeKeys {
        if (!mayReplace) return store.require()
        val state = store.load()
        if (state is NodeKeysState.Ready) return state.keys
        if (state == NodeKeysState.Locked) throw StorageException("The keys are locked")
        if (state is NodeKeysState.Unusable) store.delete()
        return store.create()
    }

    override fun localAddress(): InetAddress? = localNetwork { true }?.second

    /** The system would send it over the mobile network when the Wi-Fi has no internet. */
    override fun bindToLocalNetwork(socket: Socket, target: InetAddress) {
        val network = localNetwork { properties -> properties.routes.any { !it.isDefaultRoute && it.matches(target) } }?.first ?: throw IOException("no local network")
        network.bindSocket(socket)
    }

    override fun monotonicMs(): Long = SystemClock.elapsedRealtime()

    override fun utcMs(): Long = System.currentTimeMillis()

    override fun newId(): String = UUID.randomUUID().toString()

    /**
     * Wi-Fi or Ethernet, also without internet. Never the mobile network and never a VPN. With both connected,
     * a network that [fits] wins, and any other is only used when none does.
     */
    private fun localNetwork(fits: (LinkProperties) -> Boolean): Pair<Network, InetAddress>? {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        val found = CompletableFuture<Pair<Network, InetAddress>>()
        val other = AtomicReference<Pair<Network, InetAddress>?>(null)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val address = localAddressOf(properties.linkAddresses.map { it.address }) ?: return
                if (fits(properties)) found.complete(network to address) else other.compareAndSet(null, network to address)
            }
        }
        connectivity.registerNetworkCallback(request, callback)
        return try {
            found.get(NETWORK_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            other.get()
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }
}

/** Before Android 17 nobody has to allow it. */
internal val Context.mayUseLocalNetwork: Boolean
    get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
        checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

/** IPv4 first: the owner may have to type it. Link-local addresses need an interface name and are left out. */
internal fun localAddressOf(addresses: List<InetAddress>): InetAddress? = addresses
    .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress || it.isAnyLocalAddress || it.isMulticastAddress }
    .minByOrNull { if (it is Inet4Address) 0 else 1 }
