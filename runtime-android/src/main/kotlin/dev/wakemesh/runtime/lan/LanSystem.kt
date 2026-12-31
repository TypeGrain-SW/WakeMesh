package dev.wakemesh.runtime.lan

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow

/** A local network that this device is in. Equal while the network and the address are the same. */
interface LanNetwork {
    val address: InetAddress

    /** @throws java.io.IOException when the network is gone */
    fun bind(socket: Socket)
}

/** What the system knows about the local network (RFC section 9). */
interface LanSystem {
    /** Null while there is no local network or the owner has not allowed to use it. */
    val network: Flow<LanNetwork?>

    /** Tells the devices around that [name] listens on [port], until it is closed. [onFailed] comes from any thread. */
    fun announce(network: LanNetwork, name: String, port: Int, onFailed: () -> Unit): Closeable

    /**
     * Looks for [names] until it is closed. The calls come from any thread, [onFound] also again for the same name.
     * After [onFailed] something may stay unfound until a new search.
     */
    fun discover(
        network: LanNetwork,
        names: Set<String>,
        onFound: (name: String, address: InetSocketAddress) -> Unit,
        onFailed: () -> Unit,
    ): Closeable
}

/**
 * Name of a member in the local network. The members know the group and can compute it. For anybody else it is
 * a random word: it shows neither the owner nor the device, but it stays the same, so a stranger in this network
 * can notice that the device is here.
 */
internal fun lanName(groupId: String, deviceId: String): String =
    MessageDigest.getInstance("SHA-256").digest("WakeMesh/lan/1\u0000$groupId\u0000$deviceId".encodeToByteArray())
        .take(NAME_BYTES).joinToString("") { "%02x".format(it) }

private const val NAME_BYTES = 8
