package dev.wakemesh.runtime.lan

import android.content.Context
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Where the members were last seen, by [lanName]. Only a hint for networks that block the discovery: the TLS key
 * proves who answers there. So a loss costs nothing but a search, and it is not a part of the state.
 */
interface PeerAddresses {
    fun find(name: String): InetAddress?

    /** A link-local address is left out: it means nothing without the interface. */
    fun save(name: String, address: InetAddress)

    /** Forgets all but [names]. */
    fun keepOnly(names: Set<String>)
}

/** In the storage that opens with the first unlock, as the group itself. */
internal class StoredPeerAddresses(context: Context) : PeerAddresses {
    private val file by lazy { context.getSharedPreferences("peer-addresses", Context.MODE_PRIVATE) }

    /** Only addresses are saved, so this never asks a name server. An IPv6 zone may be gone by now. */
    override fun find(name: String): InetAddress? = try {
        file.getString(name, null)?.let(InetAddress::getByName)
    } catch (_: UnknownHostException) {
        null
    }

    override fun save(name: String, address: InetAddress) {
        if (!address.isLinkLocalAddress) file.edit().putString(name, address.hostAddress).apply()
    }

    override fun keepOnly(names: Set<String>) {
        val old = file.all.keys - names
        if (old.isEmpty()) return
        file.edit().apply { old.forEach(::remove) }.apply()
    }
}
