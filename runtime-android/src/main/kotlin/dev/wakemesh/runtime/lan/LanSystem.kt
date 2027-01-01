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

enum class LanAccess {
    /** The owner has not allowed the application to use the local network. */
    DENIED,
    NO_NETWORK,
    READY,
}

/** What the system knows about the local network (RFC section 9). */
interface LanSystem {
    /** Null while there is no local network or the owner has not allowed to use it. */
    val network: Flow<LanNetwork?>

    /** Right now, for an answer to the owner: [network] may follow a little later. */
    val access: LanAccess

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
    digest("WakeMesh/lan/1", groupId, deviceId).take(NAME_BYTES).joinToString("") { "%02x".format(it) }

/**
 * Port where a member listens if it is free. The other members can compute it too, so they need only the address
 * where the discovery does not work. Below the ports that the system gives to others.
 */
internal fun lanPort(groupId: String, deviceId: String): Int {
    val (high, low) = digest("WakeMesh/port/1", groupId, deviceId).map { it.toInt() and 0xff }
    return FIRST_PORT + (high * 256 + low) % PORTS
}

private fun digest(purpose: String, groupId: String, deviceId: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest("$purpose\u0000$groupId\u0000$deviceId".encodeToByteArray())

private const val NAME_BYTES = 8
private const val FIRST_PORT = 20_000
private const val PORTS = 10_000
